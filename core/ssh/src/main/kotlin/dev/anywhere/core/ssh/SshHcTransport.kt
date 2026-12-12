package dev.anywhere.core.ssh

import dev.anywhere.core.protocol.ByteTransport
import dev.anywhere.core.protocol.ExecResult
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.keepalive.KeepAliveRunner
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.password.PasswordUtils
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.PublicKey
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import kotlin.concurrent.thread

/**
 * Direct IP-level SSH exec transport to stock `hc connect` (NO PTY, zero server-side plugin).
 *
 * Security guarantees:
 * 1. Verifies/pins the SSH host key BEFORE any password or private key is ever transmitted.
 * 2. Hard-stops on a changed host key ([HostKeyChangedException]).
 * 3. Uses exec channel without PTY so 9-byte binary frames pass byte-cleanly.
 * 4. Keeps bounded 8 KiB stderr capture for crisp diagnostics.
 */
class SshHcTransport private constructor(
    private val ssh: SSHClient,
    private val session: Session,
    private val command: Session.Command,
    private val stderrRef: AtomicReference<String>,
) : ByteTransport {

    private val closed = AtomicBoolean(false)

    override val input: InputStream = command.inputStream
    override val output: OutputStream = command.outputStream
    override val isOpen: Boolean get() = !closed.get() && ssh.isConnected && command.isOpen

    override fun stderrPreview(): String = stderrRef.get()

    override fun enterStreamingMode() {
        runCatching { ssh.timeout = STREAMING_TIMEOUT_MS }
    }

    /**
     * Multiplexes an independent non-PTY SSH2 exec channel over the already-authenticated SSH transport.
     * Because execution is owned directly by host `sshd` (not `herdr-core`'s `machine.exec`), detached
     * `setsid()` daemons spawned here survive cleanly after the channel closes.
     */
    override fun execOnEntryHost(command: String, input: ByteArray?, timeoutMs: Long): ExecResult {
        if (closed.get() || !ssh.isConnected) {
            throw IOException("SSH transport is closed")
        }
        val startNs = System.nanoTime()
        val execSession = ssh.startSession()
        var execCmd: Session.Command? = null
        try {
            // Always wrap in POSIX `/bin/sh -c` so non-POSIX login shells (macOS `zsh` NOMATCH globs, `fish`, etc.)
            // never abort POSIX probe/bootstrap commands before they reach `python3`.
            val cmd = execSession.exec("exec /bin/sh -c ${shellQuote(command)}")
            execCmd = cmd
            val outBuf = ByteArrayOutputStream()
            val errBuf = ByteArrayOutputStream()
            val truncated = AtomicBoolean(false)

            val outThread = thread(isDaemon = true, name = "ssh-exec-out") {
                val tmp = ByteArray(8_192)
                runCatching {
                    val ins = cmd.inputStream
                    while (true) {
                        val n = ins.read(tmp)
                        if (n <= 0) break
                        if (outBuf.size() < MAX_EXEC_STDOUT_BYTES) {
                            val take = minOf(n, MAX_EXEC_STDOUT_BYTES - outBuf.size())
                            outBuf.write(tmp, 0, take)
                            if (take < n) truncated.set(true)
                        } else {
                            truncated.set(true)
                        }
                    }
                }
            }
            val errThread = thread(isDaemon = true, name = "ssh-exec-err") {
                val tmp = ByteArray(4_096)
                runCatching {
                    val ins = cmd.errorStream
                    while (true) {
                        val n = ins.read(tmp)
                        if (n <= 0) break
                        if (errBuf.size() < MAX_EXEC_STDERR_BYTES) {
                            errBuf.write(tmp, 0, minOf(n, MAX_EXEC_STDERR_BYTES - errBuf.size()))
                        }
                    }
                }
            }

            // Stream optional stdin payload (e.g. `anywhere_peer_hub.py`) and send clean SSH_MSG_CHANNEL_EOF
            val inThread = thread(isDaemon = true, name = "ssh-exec-in") {
                runCatching {
                    val os = cmd.outputStream
                    if (input != null && input.isNotEmpty()) {
                        var off = 0
                        while (off < input.size) {
                            val len = minOf(16_384, input.size - off)
                            os.write(input, off, len)
                            off += len
                        }
                        os.flush()
                    }
                    os.close()
                }
            }

            val boundMs = timeoutMs.coerceIn(1_000L, 120_000L)
            var timedOut = false
            try {
                cmd.join(boundMs, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                timedOut = true
            }
            if (cmd.isOpen) {
                timedOut = true
                runCatching { cmd.close() }
            }
            inThread.join(500L)
            outThread.join(1_500L)
            errThread.join(1_000L)

            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            return ExecResult(
                code = cmd.exitStatus,
                signal = null,
                ms = elapsedMs,
                stdout = outBuf.toString(Charsets.UTF_8.name()),
                stderr = errBuf.toString(Charsets.UTF_8.name()),
                timedOut = timedOut,
                truncated = truncated.get(),
            )
        } finally {
            runCatching { execCmd?.close() }
            runCatching { execSession.close() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { command.outputStream.close() }
        runCatching { command.close() }
        runCatching { session.close() }
        runCatching { ssh.disconnect() }
        runCatching { ssh.close() }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val HANDSHAKE_TIMEOUT_MS = 12_000
        private const val STREAMING_TIMEOUT_MS = 0 // Long-lived streaming exec channel; keepalive + RPC probe guard liveness
        private const val KEEPALIVE_SEC = 12
        private const val KEEPALIVE_MAX_MISSED = 2
        private const val MAX_STDERR_BYTES = 8_192
        private const val MAX_EXEC_STDOUT_BYTES = 1_048_576
        private const val MAX_EXEC_STDERR_BYTES = 65_536

        private val lowLatencySocketFactory = object : SocketFactory() {
            private val delegate = getDefault()

            private fun configure(s: Socket): Socket = s.apply {
                runCatching { tcpNoDelay = true }
                runCatching { keepAlive = true }
            }

            override fun createSocket(): Socket = configure(delegate.createSocket())
            override fun createSocket(host: String, port: Int): Socket = configure(delegate.createSocket(host, port))
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
                configure(delegate.createSocket(host, port, localHost, localPort))
            override fun createSocket(host: InetAddress, port: Int): Socket = configure(delegate.createSocket(host, port))
            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
                configure(delegate.createSocket(address, port, localAddress, localPort))
        }

        /** Builds a POSIX-safe non-interactive exec command that finds `hc` even when `~/.local/bin` isn't on PATH. */
        fun buildRemoteHcCommand(hcPath: String = "", sessionName: String = ""): String {
            val trimmedPath = hcPath.trim()
            val trimmedSession = sessionName.trim()
            val sessionArgs = if (trimmedSession.isNotEmpty()) {
                " --session ${shellQuote(trimmedSession)}"
            } else {
                ""
            }
            if (trimmedPath.isNotEmpty()) {
                return "exec ${shellQuote(trimmedPath)} connect$sessionArgs"
            }
            return "sh -c '" +
                "for p in herdr-core hc \"\$HOME/.local/bin/herdr-core\" \"\$HOME/.local/bin/hc\" /opt/homebrew/bin/hc /usr/local/bin/hc; do " +
                "if command -v \"\$p\" >/dev/null 2>&1; then exec \"\$p\" connect$sessionArgs; fi; " +
                "done; " +
                "echo \"hc not found in PATH or ~/.local/bin\" >&2; exit 127'"
        }

        private fun shellQuote(raw: String): String =
            "'" + raw.replace("'", "'\\''") + "'"

        /**
         * Opens a verified SSH connection to [config.host]:[config.port] and launches `hc connect`.
         * Throws [HostKeyUntrustedException] or [HostKeyChangedException] before authenticating if unverified.
         */
        @Throws(IOException::class)
        fun open(
            config: IpHostConfig,
            devicePrivateKeyPem: String = "",
            onHandleCreated: (Closeable) -> Unit = {},
        ): SshHcTransport {
            Ed25519KeyTools.ensureBouncyCastleProvider()

            val sshConfig = DefaultConfig().apply {
                keepAliveProvider = KeepAliveProvider.KEEP_ALIVE
            }
            val ssh = SSHClient(sshConfig)
            ssh.socketFactory = lowLatencySocketFactory
            ssh.connectTimeout = CONNECT_TIMEOUT_MS
            // Keep bounded timeout through KEX, auth, session start, exec & `hello` handshake
            ssh.timeout = HANDSHAKE_TIMEOUT_MS
            onHandleCreated(
                Closeable {
                    runCatching { ssh.disconnect() }
                    runCatching { ssh.close() }
                },
            )

            val hostKeyFailure = AtomicReference<IOException?>(null)
            ssh.addHostKeyVerifier(object : HostKeyVerifier {
                override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
                    val actual = Ed25519KeyTools.computeHostKeySha256(key)
                    val pinned = config.pinnedHostKeySha256?.trim()?.takeIf { it.isNotEmpty() }
                    return when {
                        pinned == null -> {
                            hostKeyFailure.set(
                                HostKeyUntrustedException(
                                    host = config.host.trim(),
                                    port = config.port,
                                    algorithm = key.algorithm,
                                    sha256Fingerprint = actual,
                                ),
                            )
                            false
                        }
                        pinned != actual -> {
                            hostKeyFailure.set(
                                HostKeyChangedException(
                                    host = config.host.trim(),
                                    port = config.port,
                                    algorithm = key.algorithm,
                                    expectedSha256 = pinned,
                                    actualSha256 = actual,
                                ),
                            )
                            false
                        }
                        else -> true
                    }
                }

                override fun findExistingAlgorithms(hostname: String, port: Int): MutableList<String> = mutableListOf()
            })

            try {
                try {
                    ssh.connect(config.host.trim(), config.port)
                } catch (e: Throwable) {
                    hostKeyFailure.get()?.let { throw it }
                    throw IOException("SSH connect failed (${config.endpointLabel}): ${e.message}", e)
                }
                hostKeyFailure.get()?.let { throw it }

                val ka = ssh.connection.keepAlive
                ka.keepAliveInterval = KEEPALIVE_SEC
                if (ka is KeepAliveRunner) {
                    ka.maxAliveCount = KEEPALIVE_MAX_MISSED
                }

                val user = config.username.trim()
                if (user.isEmpty()) throw IOException("SSH username is required")

                try {
                    when (config.authMode) {
                        SshAuthMode.PASSWORD -> {
                            ssh.authPassword(user, config.password)
                        }
                        SshAuthMode.DEVICE_KEY -> {
                            val pem = devicePrivateKeyPem.trim()
                            if (pem.isEmpty()) throw SshAuthenticationException(config.endpointLabel, "设备 Ed25519 公钥未初始化")
                            val kp = Ed25519KeyTools.tryLoadPkcs8Ed25519KeyProvider(pem)
                                ?: ssh.loadKeys(pem, null, null)
                            ssh.authPublickey(user, kp)
                        }
                        SshAuthMode.IMPORTED_KEY -> {
                            val pem = config.privateKeyPem.trim()
                            if (pem.isEmpty()) throw SshAuthenticationException(config.endpointLabel, "导入的私钥内容为空")
                            val kp = if (config.privateKeyPassphrase.isEmpty()) {
                                Ed25519KeyTools.tryLoadPkcs8Ed25519KeyProvider(pem) ?: ssh.loadKeys(pem, null, null)
                            } else {
                                val finder = PasswordUtils.createOneOff(config.privateKeyPassphrase.toCharArray())
                                ssh.loadKeys(pem, null, finder)
                            }
                            ssh.authPublickey(user, kp)
                        }
                    }
                } catch (e: SshAuthenticationException) {
                    throw e
                } catch (e: UserAuthException) {
                    val hint = when (config.authMode) {
                        SshAuthMode.PASSWORD -> "SSH 密码认证被拒绝，请核对用户名与密码"
                        SshAuthMode.DEVICE_KEY -> "设备公钥未被远端授权，请确认已写入 ~/.ssh/authorized_keys"
                        SshAuthMode.IMPORTED_KEY -> "导入私钥认证被拒绝，请检查私钥或口令"
                    }
                    throw SshAuthenticationException(config.endpointLabel, hint, e)
                }

                val session = ssh.startSession()
                // CRITICAL: Do NOT call session.allocateDefaultPTY() — binary frames require raw exec channel!
                val cmdStr = buildRemoteHcCommand(config.hcPath, config.sessionName)
                val cmd = session.exec(cmdStr)

                val stderrRef = AtomicReference("")
                thread(isDaemon = true, name = "ssh-stderr-${config.host}") {
                    val buf = ByteArray(1024)
                    val acc = StringBuilder()
                    runCatching {
                        val errStream = cmd.errorStream
                        while (true) {
                            val n = errStream.read(buf)
                            if (n <= 0) break
                            if (acc.length < MAX_STDERR_BYTES) {
                                acc.append(String(buf, 0, n, Charsets.UTF_8))
                                stderrRef.set(acc.toString().take(MAX_STDERR_BYTES))
                            }
                        }
                    }
                }

                return SshHcTransport(ssh, session, cmd, stderrRef)
            } catch (t: Throwable) {
                runCatching { ssh.disconnect() }
                runCatching { ssh.close() }
                if (t is IOException) throw t
                throw IOException("SSH setup failed (${config.endpointLabel}): ${t.message}", t)
            }
        }
    }
}
