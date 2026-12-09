package dev.anywhere.core.protocol

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * Exact `herdr-core` generation-1 binary framed wire codec.
 *
 * Frame layout (9-byte header, little-endian):
 *   [0..3] channel: u32 LE  (0 = JSON-RPC control, >=1 = event / terminal stream)
 *   [4]    kind:    u8      (0=DATA, 1=CREDIT, 2=CLOSE, 3=RESIZE, 4=FOCUS, 5=FACTS)
 *   [5..8] length:  u32 LE  (0..16_777_216)
 *   [9..]  payload: bytes[length]
 */
object FrameKind {
    const val DATA: Byte = 0
    const val CREDIT: Byte = 1
    const val CLOSE: Byte = 2
    const val RESIZE: Byte = 3
    const val FOCUS: Byte = 4
    const val FACTS: Byte = 5
}

object WireLimits {
    const val HEADER_BYTES = 9
    const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024
    const val INITIAL_STREAM_WINDOW = 262_144
    const val EVENT_CREDIT_BOOST = 1_048_576
    const val CREDIT_BATCH_THRESHOLD = 32_768
    const val MAX_INPUT_FRAME_BYTES = 64 * 1024
}

data class WireFrame(
    val channel: Int,
    val kind: Byte,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WireFrame) return false
        return channel == other.channel && kind == other.kind && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = channel
        result = 31 * result + kind
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/**
 * Shares one underlying [BufferedInputStream] across the initial plain-mode `hello`
 * line and all subsequent binary frames so trailing bytes in the first read are NEVER lost.
 */
class FrameReader(rawInput: InputStream) {
    private val input = BufferedInputStream(rawInput, 65_536)
    private val header = ByteArray(WireLimits.HEADER_BYTES)

    /**
     * Reads the single `\n`-terminated UTF-8 plain JSON line returned for `hello`.
     * Rejects non-JSON stdout banners (e.g. remote MOTD in `.bashrc`).
     */
    @Throws(IOException::class)
    fun readHelloLine(maxBytes: Int = 1_048_576): String {
        val out = ByteArrayOutputStream(512)
        while (true) {
            val b = input.read()
            if (b == -1) {
                if (out.size() == 0) throw EOFException("Connection closed before hello reply")
                break
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                out.write(b)
                if (out.size() > maxBytes) {
                    throw IOException("Hello reply exceeded $maxBytes bytes")
                }
            }
        }
        val line = out.toString(StandardCharsets.UTF_8)
        val trimmed = line.trimStart()
        if (!trimmed.startsWith("{")) {
            val snippet = trimmed.take(120)
            throw IOException("Remote stdout printed non-JSON text before hello (check MOTD/.bashrc): $snippet")
        }
        return trimmed
    }

    /** Returns null on clean EOF, throws [IOException] on corrupt/oversized frame. */
    @Throws(IOException::class)
    fun readFrame(): WireFrame? {
        val first = input.read()
        if (first == -1) return null
        header[0] = first.toByte()
        readExact(header, 1, WireLimits.HEADER_BYTES - 1)

        val channel = readLe32(header, 0)
        val kind = header[4]
        val length = readLe32(header, 5)
        if (length < 0 || length > WireLimits.MAX_PAYLOAD_BYTES) {
            throw IOException("Corrupt frame length: $length (max ${WireLimits.MAX_PAYLOAD_BYTES})")
        }
        val payload = if (length == 0) EMPTY_BYTES else ByteArray(length).also {
            readExact(it, 0, length)
        }
        return WireFrame(channel, kind, payload)
    }

    private fun readExact(buf: ByteArray, offset: Int, len: Int) {
        var pos = offset
        var remaining = len
        while (remaining > 0) {
            val n = input.read(buf, pos, remaining)
            if (n < 0) throw EOFException("Truncated frame: expected $len bytes, got ${len - remaining}")
            pos += n
            remaining -= n
        }
    }

    companion object {
        private val EMPTY_BYTES = ByteArray(0)

        fun readLe32(buf: ByteArray, offset: Int): Int =
            (buf[offset].toInt() and 0xFF) or
                ((buf[offset + 1].toInt() and 0xFF) shl 8) or
                ((buf[offset + 2].toInt() and 0xFF) shl 16) or
                ((buf[offset + 3].toInt() and 0xFF) shl 24)
    }
}

object FrameEncoder {
    fun encode(channel: Int, kind: Byte, payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(WireLimits.HEADER_BYTES + payload.size)
        writeLe32(out, 0, channel)
        out[4] = kind
        writeLe32(out, 5, payload.size)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, WireLimits.HEADER_BYTES, payload.size)
        }
        return out
    }

    fun encodeData(channel: Int, bytes: ByteArray): ByteArray =
        encode(channel, FrameKind.DATA, bytes)

    fun encodeCredit(channel: Int, consumedBytes: Int): ByteArray {
        val p = ByteArray(4)
        writeLe32(p, 0, consumedBytes)
        return encode(channel, FrameKind.CREDIT, p)
    }

    fun encodeClose(channel: Int): ByteArray =
        encode(channel, FrameKind.CLOSE)

    fun encodeResize(channel: Int, cols: Int, rows: Int): ByteArray {
        val c = cols.coerceIn(1, 65535)
        val r = rows.coerceIn(1, 65535)
        val p = byteArrayOf(
            (c and 0xFF).toByte(),
            ((c ushr 8) and 0xFF).toByte(),
            (r and 0xFF).toByte(),
            ((r ushr 8) and 0xFF).toByte(),
        )
        return encode(channel, FrameKind.RESIZE, p)
    }

    fun encodeFocus(channel: Int, focused: Boolean): ByteArray =
        encode(channel, FrameKind.FOCUS, byteArrayOf(if (focused) 1 else 0))

    fun encodeFacts(channel: Int, jsonUtf8: ByteArray): ByteArray =
        encode(channel, FrameKind.FACTS, jsonUtf8)

    private fun writeLe32(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
