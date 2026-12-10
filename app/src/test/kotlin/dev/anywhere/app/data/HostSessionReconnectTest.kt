package dev.anywhere.app.data

import dev.anywhere.core.protocol.ByteTransport
import dev.anywhere.core.protocol.CoreClient
import dev.anywhere.core.protocol.FrameEncoder
import dev.anywhere.core.protocol.FrameKind
import dev.anywhere.core.protocol.FrameReader
import dev.anywhere.core.ssh.IpHostConfig
import dev.anywhere.core.ssh.SshAuthenticationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class HostSessionReconnectTest {

    private fun sampleConfig() = IpHostConfig(
        id = "h-test",
        label = "test-box",
        host = "10.0.0.2",
        username = "dev",
        pinnedHostKeySha256 = "SHA256:dummy",
    )

    @Test
    fun permanentSshAuthFailureHardPausesWithoutLooping() = runBlocking {
        val attempts = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val session = HostSession(
                initialConfig = sampleConfig(),
                devicePrivateKeyPem = { "" },
                parentScope = scope,
                onStatusTransition = { _, _, _, _ -> },
                transportFactory = { cfg, _, _ ->
                    attempts.incrementAndGet()
                    throw SshAuthenticationException(cfg.endpointLabel, "SSH 密码认证被拒绝")
                },
                initialBackoffMs = 50L,
                maxBackoffMs = 100L,
            )
            session.start()
            delay(300L)
            assertEquals(1, attempts.get())
            assertTrue(session.isHardPaused())
            assertEquals(HostConnectionPhase.ERROR, session.snapshot.value.phase)
            // System nudge must NOT bypass hard-paused auth failure (protects against fail2ban)
            session.nudgeFromSystem(isNetworkAvailable = true, probeLiveSocket = true, resetBackoff = true)
            delay(180L)
            assertEquals(1, attempts.get())
            session.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun missingHcRemoteErrorHardPausesWithFriendlyMessage() = runBlocking {
        val attempts = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val session = HostSession(
                initialConfig = sampleConfig(),
                devicePrivateKeyPem = { "" },
                parentScope = scope,
                onStatusTransition = { _, _, _, _ -> },
                transportFactory = { _, _, _ ->
                    attempts.incrementAndGet()
                    throw IOException("Connection closed before hello reply (hc not found in PATH or ~/.local/bin)")
                },
                initialBackoffMs = 50L,
            )
            session.start()
            delay(250L)
            assertEquals(1, attempts.get())
            assertTrue(session.isHardPaused())
            assertTrue(session.snapshot.value.lastError.orEmpty().contains("远端未找到 hc"))
            session.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun systemNetworkNudgeBreaksLongBackoffImmediately() = runBlocking {
        val attempts = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val session = HostSession(
                initialConfig = sampleConfig(),
                devicePrivateKeyPem = { "" },
                parentScope = scope,
                onStatusTransition = { _, _, _, _ -> },
                transportFactory = { _, _, _ ->
                    attempts.incrementAndGet()
                    throw IOException("Network unreachable")
                },
                initialBackoffMs = 30_000L, // Very long backoff to prove nudge wakes immediately
                maxBackoffMs = 30_000L,
            )
            session.start()
            waitUntil(1_500L) { attempts.get() == 1 && session.snapshot.value.phase == HostConnectionPhase.ERROR }
            assertFalse(session.isHardPaused())

            val t0 = System.currentTimeMillis()
            session.nudgeFromSystem(isNetworkAvailable = true, probeLiveSocket = true, resetBackoff = true)
            waitUntil(1_500L) { attempts.get() >= 2 }
            val elapsed = System.currentTimeMillis() - t0
            assertTrue("Expected instant wake under 1000ms, took ${elapsed}ms", elapsed < 1_000L)
            session.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun hangingHelloHandshakeTimesOutCleanlyViaWatchdog() {
        val closed = AtomicBoolean(false)
        val silentIn = PipedInputStream(4096)
        val silentOutWriter = PipedOutputStream(silentIn) // Never writes hello reply!
        val sinkIn = PipedInputStream(4096)
        val sinkOut = PipedOutputStream(sinkIn)

        val transport = object : ByteTransport {
            override val input: InputStream = silentIn
            override val output: OutputStream = sinkOut
            override val isOpen: Boolean get() = !closed.get()
            override fun close() {
                if (closed.compareAndSet(false, true)) {
                    runCatching { silentOutWriter.close() }
                    runCatching { silentIn.close() }
                    runCatching { sinkOut.close() }
                    runCatching { sinkIn.close() }
                }
            }
        }

        val t0 = System.currentTimeMillis()
        var thrown: IOException? = null
        try {
            CoreClient.connect(transport, handshakeTimeoutMs = 250L)
        } catch (e: IOException) {
            thrown = e
        }
        val elapsed = System.currentTimeMillis() - t0
        assertTrue("Expected watchdog IOException", thrown != null)
        assertTrue("Expected timeout message, got: ${thrown?.message}", thrown?.message.orEmpty().contains("握手超时"))
        assertTrue("Expected fast timeout < 2s, got ${elapsed}ms", elapsed < 2_000L)
    }

    @Test
    fun zombieSocketIsReapedByActiveHeartbeatAndAutoReconnects() = runBlocking {
        val attempts = AtomicInteger(0)
        val connectedCallbacks = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val transports = mutableListOf<FakeHcTransport>()
        try {
            val session = HostSession(
                initialConfig = sampleConfig(),
                devicePrivateKeyPem = { "" },
                parentScope = scope,
                onStatusTransition = { _, _, _, _ -> },
                onClientConnected = { _, _ -> connectedCallbacks.incrementAndGet() },
                transportFactory = { _, _, _ ->
                    val n = attempts.incrementAndGet()
                    // 1st connection ignores `server.status` (simulates silent half-open NAT zombie!)
                    // 2nd connection replies normally and stays healthy
                    FakeHcTransport(dropServerStatus = (n == 1)).also { transports.add(it) }
                },
                initialBackoffMs = 60L,
                maxBackoffMs = 120L,
                heartbeatIntervalMs = 80L,
                heartbeatProbeTimeoutMs = 120L,
            )
            session.start()

            // First connection should come up, get reaped after 2 missed status probes, then reconnect!
            waitUntil(8_000L) { connectedCallbacks.get() >= 2 && session.snapshot.value.phase == HostConnectionPhase.CONNECTED }
            assertTrue("Expected >= 2 connection attempts, got ${attempts.get()}", attempts.get() >= 2)
            assertEquals(HostConnectionPhase.CONNECTED, session.snapshot.value.phase)
            session.stop()
        } finally {
            transports.forEach { runCatching { it.close() } }
            scope.cancel()
        }
    }

    @Test
    fun activeInboundStreamTrafficPreventsHeartbeatFalseZombieReap() = runBlocking {
        val attempts = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val transports = mutableListOf<FakeHcTransport>()
        try {
            val session = HostSession(
                initialConfig = sampleConfig(),
                devicePrivateKeyPem = { "" },
                parentScope = scope,
                onStatusTransition = { _, _, _, _ -> },
                transportFactory = { _, _, _ ->
                    attempts.incrementAndGet()
                    // Drops server.status (simulating HOL queue delay behind weak-network attach burst),
                    // while continuously streaming inbound frames on channel 1!
                    FakeHcTransport(dropServerStatus = true, emitPeriodicStreamFrames = true)
                        .also { transports.add(it) }
                },
                initialBackoffMs = 50L,
                maxBackoffMs = 100L,
                heartbeatIntervalMs = 60L,
                heartbeatProbeTimeoutMs = 100L,
            )
            session.start()
            waitUntil(3_000L) { session.snapshot.value.phase == HostConnectionPhase.CONNECTED }
            // Wait well past 4 missed heartbeat intervals — must NOT false-reap because wire is active!
            delay(520L)
            assertEquals("Active streaming wire must not trigger false zombie reconnect", 1, attempts.get())
            assertEquals(HostConnectionPhase.CONNECTED, session.snapshot.value.phase)
            session.stop()
        } finally {
            transports.forEach { runCatching { it.close() } }
            scope.cancel()
        }
    }

    private suspend fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(20L)
        }
        assertTrue("Timed out waiting for condition after ${timeoutMs}ms", predicate())
    }

    /** Minimal in-memory `herdr-core` Gen-1 framed server harness for deterministic reconnect testing. */
    private class FakeHcTransport(
        private val dropServerStatus: Boolean,
        private val emitPeriodicStreamFrames: Boolean = false,
    ) : ByteTransport {
        private val closed = AtomicBoolean(false)
        private val writeLock = Any()
        private val c2sIn = PipedInputStream(65_536)
        private val c2sOut = PipedOutputStream(c2sIn)
        private val s2cIn = PipedInputStream(65_536)
        private val s2cOut = PipedOutputStream(s2cIn)
        private val json = Json { ignoreUnknownKeys = true }

        override val input: InputStream = s2cIn
        override val output: OutputStream = c2sOut
        override val isOpen: Boolean get() = !closed.get()

        init {
            thread(isDaemon = true, name = "fake-hc-server") {
                runCatching {
                    val reader = FrameReader(c2sIn)
                    // 1. Plain hello line
                    reader.readHelloLine()
                    val helloReply = """{"jsonrpc":"2.0","id":0,"result":{"generation":1,"framed":true,"name":"fake-core","version":"0.1.23","methods":["hello","events.subscribe","terminal.list","terminal.get","terminal.attach","doc.get","machine.list","server.status"],"features":["framed","attach","events","status"]}}""" + "\n"
                    synchronized(writeLock) {
                        s2cOut.write(helloReply.toByteArray(StandardCharsets.UTF_8))
                        s2cOut.flush()
                    }

                    // 2. Framed JSON-RPC loop
                    while (!closed.get()) {
                        val frame = reader.readFrame() ?: break
                        if (frame.channel != 0 || frame.kind != FrameKind.DATA) continue
                        val req = json.parseToJsonElement(String(frame.payload, StandardCharsets.UTF_8)).jsonObject
                        val id = req["id"]?.jsonPrimitive?.longOrNull ?: continue
                        val method = req["method"]?.jsonPrimitive?.content ?: continue
                        if (method == "server.status" && dropServerStatus) {
                            // Silently drop to simulate half-open zombie TCP socket OR HOL congestion
                            continue
                        }
                        val resultJson = when (method) {
                            "events.subscribe" -> """{"channel":1,"seq":1,"terminals":[]}"""
                            "machine.list" -> """{"machines":[]}"""
                            "doc.get" -> """{"name":"herdr-app","version":1,"doc":{}}"""
                            "server.status" -> """{"ok":true}"""
                            else -> """{}"""
                        }
                        val resp = """{"jsonrpc":"2.0","id":$id,"result":$resultJson}"""
                        synchronized(writeLock) {
                            s2cOut.write(FrameEncoder.encodeData(0, resp.toByteArray(StandardCharsets.UTF_8)))
                            s2cOut.flush()
                        }
                        if (method == "events.subscribe" && emitPeriodicStreamFrames) {
                            thread(isDaemon = true, name = "fake-hc-stream") {
                                runCatching {
                                    var seq = 2L
                                    while (!closed.get()) {
                                        Thread.sleep(30L)
                                        val ev = """{"event":"heartbeat","seq":${seq++}}""" + "\n"
                                        synchronized(writeLock) {
                                            s2cOut.write(FrameEncoder.encodeData(1, ev.toByteArray(StandardCharsets.UTF_8)))
                                            s2cOut.flush()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { c2sOut.close() }
                runCatching { c2sIn.close() }
                runCatching { s2cOut.close() }
                runCatching { s2cIn.close() }
            }
        }
    }
}
