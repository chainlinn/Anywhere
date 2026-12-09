package dev.anywhere.core.vt

import java.nio.charset.StandardCharsets

enum class SpecialKey {
    ESC, TAB, SHIFT_TAB, ENTER, BACKSPACE, DELETE,
    UP, DOWN, LEFT, RIGHT, HOME, END, PAGE_UP, PAGE_DOWN,
    CTRL_C, CTRL_D, CTRL_L, CTRL_Z,
}

object VtKeyEncoder {
    fun encodeSpecial(key: SpecialKey, appCursor: Boolean = false): ByteArray {
        val seq = when (key) {
            SpecialKey.ESC -> "\u001B"
            SpecialKey.TAB -> "\t"
            SpecialKey.SHIFT_TAB -> "\u001B[Z"
            SpecialKey.ENTER -> "\r"
            SpecialKey.BACKSPACE -> "\u007F"
            SpecialKey.DELETE -> "\u001B[3~"
            SpecialKey.UP -> if (appCursor) "\u001BOA" else "\u001B[A"
            SpecialKey.DOWN -> if (appCursor) "\u001BOB" else "\u001B[B"
            SpecialKey.RIGHT -> if (appCursor) "\u001BOC" else "\u001B[C"
            SpecialKey.LEFT -> if (appCursor) "\u001BOD" else "\u001B[D"
            SpecialKey.HOME -> if (appCursor) "\u001BOH" else "\u001B[H"
            SpecialKey.END -> if (appCursor) "\u001BOF" else "\u001B[F"
            SpecialKey.PAGE_UP -> "\u001B[5~"
            SpecialKey.PAGE_DOWN -> "\u001B[6~"
            SpecialKey.CTRL_C -> "\u0003"
            SpecialKey.CTRL_D -> "\u0004"
            SpecialKey.CTRL_L -> "\u000C"
            SpecialKey.CTRL_Z -> "\u001A"
        }
        return seq.toByteArray(StandardCharsets.UTF_8)
    }

    /** Encodes a typed string, applying sticky Ctrl modifier if active on a single ASCII char. */
    fun encodeText(text: String, ctrlHeld: Boolean = false, bracketedPaste: Boolean = false): ByteArray {
        if (text.isEmpty()) return ByteArray(0)
        if (ctrlHeld && text.length == 1) {
            val ch = text[0].uppercaseChar()
            if (ch in 'A'..'Z') {
                return byteArrayOf((ch.code - 'A'.code + 1).toByte())
            }
            if (ch == '[') return byteArrayOf(0x1B)
            if (ch == '\\') return byteArrayOf(0x1C)
            if (ch == ']') return byteArrayOf(0x1D)
        }
        val normalized = text.replace("\n", "\r")
        if (bracketedPaste && text.length > 1) {
            return "\u001B[200~$normalized\u001B[201~".toByteArray(StandardCharsets.UTF_8)
        }
        return normalized.toByteArray(StandardCharsets.UTF_8)
    }
}
