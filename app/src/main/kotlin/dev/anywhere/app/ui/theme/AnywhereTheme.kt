package dev.anywhere.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import kotlin.math.roundToInt

@Immutable
data class AnywherePalette(
    val isDark: Boolean,
    val chrome: Color,
    val canvas: Color,
    val background: Color,
    val surface: Color,
    val popover: Color,
    val selected: Color,
    val border: Color,
    val foreground: Color,
    val muted: Color,
    val dim: Color,
    val accent: Color,
    val accentForeground: Color,
    val working: Color,
    val blocked: Color,
    val done: Color,
    val cyan: Color,
    val incomingBubble: Color,
    val settledBubble: Color,
    val outgoingBubble: Color,
)

fun mixColor(a: Color, b: Color, ratio: Float): Color {
    val t = ratio.coerceIn(0f, 1f)
    return Color(
        red = a.red + (b.red - a.red) * t,
        green = a.green + (b.green - a.green) * t,
        blue = a.blue + (b.blue - a.blue) * t,
        alpha = a.alpha + (b.alpha - a.alpha) * t,
    )
}

val ObsidianPalette = AnywherePalette(
    isDark = true,
    chrome = Color(0xFF090A0D),
    canvas = Color(0xFF0B0C10),
    background = Color(0xFF111317),
    surface = Color(0xFF15171D),
    popover = Color(0xFF171A22),
    selected = Color(0xFF1E222B),
    border = Color(0xFF1E212A),
    foreground = Color(0xFFDCE0E6),
    muted = Color(0xFF9A9FAA),
    dim = Color(0xFF6E7381),
    accent = Color(0xFF8FA8C8),
    accentForeground = Color(0xFF090A0D),
    working = Color(0xFFD8B370),
    blocked = Color(0xFFE06C70),
    done = Color(0xFF7AC29C),
    cyan = Color(0xFF72BCC4),
    incomingBubble = Color(0xFF191C25),
    settledBubble = Color(0xFF14161B),
    outgoingBubble = Color(0xFF394251),
)

val CoastalLinenPalette = AnywherePalette(
    isDark = false,
    chrome = Color(0xFFEFECE5),
    canvas = Color(0xFFF1EEE8),
    background = Color(0xFFFBF8F2),
    surface = Color(0xFFF6F3ED),
    popover = Color(0xFFFCFAF5),
    selected = Color(0xFFDBDAD5),
    border = Color(0xFFE6E2DA),
    foreground = Color(0xFF3D4652),
    muted = Color(0xFF656C74),
    dim = Color(0xFF84898E),
    accent = Color(0xFF208096),
    accentForeground = Color(0xFFFFFFFF),
    working = Color(0xFFAC8125),
    blocked = Color(0xFFC25547),
    done = Color(0xFF57904D),
    cyan = Color(0xFF1F7E91),
    incomingBubble = Color(0xFFFCFAF5),
    settledBubble = Color(0xFFF8F5EF),
    outgoingBubble = Color(0xFFDFEEF1),
)

private val TG_DARK_NAMES = listOf(
    Color(0xFF84ACD8),
    Color(0xFF7EC49F),
    Color(0xFFB69AD8),
    Color(0xFF72BCC4),
    Color(0xFFD9B472),
    Color(0xFFE28A8D),
)

private val TG_LIGHT_NAMES = listOf(
    Color(0xFF2D6EA3),
    Color(0xFF3D824B),
    Color(0xFF7D4F94),
    Color(0xFF1F7E91),
    Color(0xFF9B701E),
    Color(0xFFB84A42),
)

/** Deterministic Telegram-style per-speaker color calibrated for Obsidian & Coastal Linen. */
fun senderTone(key: String, isDark: Boolean): Color {
    var h = 0x811C9DC5.toInt()
    for (ch in key) {
        h = (h xor ch.code) * 0x01000193
    }
    val pal = if (isDark) TG_DARK_NAMES else TG_LIGHT_NAMES
    val idx = ((h.toLong() and 0xFFFFFFFFL) % pal.size).toInt()
    return pal[idx]
}

fun formatElapsed(ms: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (ms <= 0L) return ""
    val diffSec = ((nowMs - ms) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "刚刚"
        diffSec < 3600L -> "${diffSec / 60}m"
        diffSec < 86400L -> "${diffSec / 3600}h"
        else -> "${diffSec / 86400}d"
    }
}

fun formatClock(ts: Long): String {
    val cal = java.util.Calendar.getInstance().apply { timeInMillis = ts }
    val hh = cal.get(java.util.Calendar.HOUR_OF_DAY)
    val mm = cal.get(java.util.Calendar.MINUTE)
    return "%02d:%02d".format(hh, mm)
}

fun formatDividerTime(ts: Long): String {
    val d = java.util.Calendar.getInstance().apply { timeInMillis = ts }
    val now = java.util.Calendar.getInstance()
    val sameDay = d.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR) &&
        d.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR)
    val clock = formatClock(ts)
    return if (sameDay) clock else "${d.get(java.util.Calendar.MONTH) + 1}/${d.get(java.util.Calendar.DAY_OF_MONTH)} $clock"
}

val LocalAnywhereColors = staticCompositionLocalOf { ObsidianPalette }

@Composable
fun AnywhereTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    val palette = if (darkTheme) ObsidianPalette else CoastalLinenPalette
    val m3Scheme = if (darkTheme) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = palette.accentForeground,
            background = palette.background,
            onBackground = palette.foreground,
            surface = palette.surface,
            onSurface = palette.foreground,
            surfaceVariant = palette.popover,
            onSurfaceVariant = palette.muted,
            outline = palette.border,
            error = palette.blocked,
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = palette.accentForeground,
            background = palette.background,
            onBackground = palette.foreground,
            surface = palette.surface,
            onSurface = palette.foreground,
            surfaceVariant = palette.popover,
            onSurfaceVariant = palette.muted,
            outline = palette.border,
            error = palette.blocked,
        )
    }

    CompositionLocalProvider(LocalAnywhereColors provides palette) {
        MaterialTheme(colorScheme = m3Scheme, content = content)
    }
}
