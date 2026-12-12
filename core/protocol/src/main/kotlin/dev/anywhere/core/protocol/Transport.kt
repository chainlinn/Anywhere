package dev.anywhere.core.protocol

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/**
 * Transport-agnostic raw byte pipe to `hc connect` (SSH exec channel without PTY,
 * local process pipe, or in-memory test harness).
 */
interface ByteTransport : Closeable {
    val input: InputStream
    val output: OutputStream
    val isOpen: Boolean

    /** Bounded diagnostic stderr captured so far (e.g. remote shell error or missing hc). */
    fun stderrPreview(): String = ""

    /** Switches transport from bounded handshake timeout to long-lived streaming mode after `hello`. */
    fun enterStreamingMode() {}

    /**
     * Optional direct entry-host shell exec multiplexed over the underlying SSH2 connection
     * (owned by native `sshd`, bypassing `herdr-core`'s `machine.exec` child-tree reaper so
     * detached reverse-peer hub daemons stay alive cleanly). Returns `null` if unsupported.
     */
    fun execOnEntryHost(
        command: String,
        input: ByteArray? = null,
        timeoutMs: Long = 30_000L,
    ): ExecResult? = null
}
