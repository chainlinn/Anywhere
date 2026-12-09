package dev.anywhere.app.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.anywhere.app.R
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.app.ui.theme.senderTone
import dev.anywhere.core.protocol.EffectiveAttention

/**
 * Curated brand catalog matching desktop Herdr / Anytime icons with hand-tuned optical
 * scale inside circular smoked-glass avatars.
 */
@Immutable
enum class AgentBrand(
    @DrawableRes val iconRes: Int,
    val label: String,
    val preservesOriginalColor: Boolean,
    val opticalScale: Float,
) {
    CLAUDE(R.drawable.ic_agent_claude, "Claude", true, 0.54f),
    CODEX(R.drawable.ic_agent_codex, "Codex", true, 0.62f),
    ANTIGRAVITY(R.drawable.ic_agent_antigravity, "Antigravity", true, 0.56f),
    GEMINI(R.drawable.ic_agent_gemini, "Gemini", true, 0.56f),
    AMP(R.drawable.ic_agent_amp, "Amp", true, 0.54f),
    PI(R.drawable.ic_agent_pi, "Pi", false, 0.70f),
    OMP(R.drawable.ic_agent_omp, "OMP", false, 0.56f),
    OPENCODE(R.drawable.ic_agent_opencode, "OpenCode", false, 0.50f),
    CURSOR(R.drawable.ic_agent_cursor, "Cursor", false, 0.56f),
    COPILOT(R.drawable.ic_agent_copilot, "Copilot", false, 0.58f),
    KIMI(R.drawable.ic_agent_kimi, "Kimi", false, 0.56f),
    GROK(R.drawable.ic_agent_grok, "Grok", false, 0.56f),
    GOOSE(R.drawable.ic_agent_goose, "Goose", false, 0.56f),
    GENERIC_AGENT(R.drawable.ic_agent_bot, "Agent", false, 0.54f),
    SHELL(R.drawable.ic_agent_shell, "Terminal", false, 0.48f),
}

private val PLAIN_SHELLS = setOf(
    "zsh", "bash", "sh", "fish", "dash", "csh", "tcsh", "ksh",
    "nu", "nushell", "pwsh", "powershell", "shell", "login", "tmux", "screen", "ssh",
)

/**
 * Resolves any `hc` `programName` (from `status.app`, `foreground.name`, or `argv[0]`)
 * into its exact [AgentBrand].
 */
fun resolveAgentBrand(programName: String, isAgent: Boolean = false): AgentBrand {
    val raw = programName.trim().lowercase()
    val norm = raw.substringAfterLast('/').removeSuffix(".exe")
    return when {
        norm == "claude" || norm.startsWith("claude-") || norm == "claudecode" || norm.contains("claude") -> AgentBrand.CLAUDE
        norm == "codex" || norm.startsWith("codex-") || norm.contains("codex") -> AgentBrand.CODEX
        norm == "antigravity" || norm == "agy" || norm.startsWith("agy-") || norm.contains("antigravity") -> AgentBrand.ANTIGRAVITY
        norm == "omp" || norm == "oh-my-pi" || norm.startsWith("omp-") -> AgentBrand.OMP
        norm == "pi" || norm == "pi-agent" || norm.startsWith("pi-") -> AgentBrand.PI
        norm == "gemini" || norm.startsWith("gemini-") -> AgentBrand.GEMINI
        norm == "opencode" || norm == "open-code" -> AgentBrand.OPENCODE
        norm == "cursor" || norm.startsWith("cursor-") -> AgentBrand.CURSOR
        norm == "copilot" || norm.contains("copilot") -> AgentBrand.COPILOT
        norm == "amp" || norm == "ampcode" -> AgentBrand.AMP
        norm == "kimi" || norm.startsWith("kimi-") -> AgentBrand.KIMI
        norm == "grok" || norm.startsWith("grok-") -> AgentBrand.GROK
        norm == "goose" || norm.startsWith("goose-") -> AgentBrand.GOOSE
        norm in PLAIN_SHELLS || norm.isEmpty() -> if (isAgent) AgentBrand.GENERIC_AGENT else AgentBrand.SHELL
        isAgent -> AgentBrand.GENERIC_AGENT
        else -> AgentBrand.SHELL
    }
}

/**
 * Apple iOS 26 × Telegram smoked-glass circular Agent Avatar:
 * - Circles represent living Agents (contrasting cleanly with squircle physical Nodes)
 * - Brand-colored glyphs float calmly on dark obsidian / warm porcelain glass (zero neon noise)
 * - Optional Apple focus halo (`selected`), live amber progress ring (`WORKING`), and optical cutout pip
 */
@Composable
fun AgentAvatar(
    programName: String,
    identityKey: String,
    isAgent: Boolean = true,
    attention: EffectiveAttention = EffectiveAttention.IDLE,
    size: Dp = 40.dp,
    selected: Boolean = false,
    cutoutColor: Color = LocalAnywhereColors.current.background,
    showStatusPip: Boolean = true,
    showWorkingRing: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val c = LocalAnywhereColors.current
    val brand = remember(programName, isAgent) { resolveAgentBrand(programName, isAgent) }
    val tone = remember(identityKey, c.isDark) { senderTone(identityKey, c.isDark) }

    val isBlocked = attention == EffectiveAttention.BLOCKED || attention == EffectiveAttention.ERROR
    val isWorking = attention == EffectiveAttention.WORKING
    val isDone = attention == EffectiveAttention.DONE

    val fill = remember(c.isDark, selected) {
        if (c.isDark) {
            if (selected) {
                Brush.verticalGradient(listOf(Color(0xFF2B3240), Color(0xFF1D222D)))
            } else {
                Brush.verticalGradient(listOf(Color(0xFF212631), Color(0xFF161A22)))
            }
        } else {
            if (selected) {
                Brush.verticalGradient(listOf(Color(0xFFFFFFFF), Color(0xFFEBE7DE)))
            } else {
                Brush.verticalGradient(listOf(Color(0xFFFCF9F4), Color(0xFFF0ECE4)))
            }
        }
    }

    val rim = remember(c.isDark, selected, isBlocked) {
        when {
            isBlocked -> Brush.verticalGradient(
                listOf(c.blocked.copy(alpha = 0.52f), c.blocked.copy(alpha = 0.24f)),
            )
            c.isDark -> Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = if (selected) 0.24f else 0.16f),
                0.5f to Color.White.copy(alpha = 0.06f),
                1.0f to Color.White.copy(alpha = 0.02f),
            )
            else -> Brush.verticalGradient(
                0.0f to Color.White,
                1.0f to Color.Black.copy(alpha = if (selected) 0.12f else 0.09f),
            )
        }
    }

    val glyphTint = when {
        brand.preservesOriginalColor -> Color.Unspecified
        brand == AgentBrand.SHELL -> if (selected) c.foreground else c.muted
        brand == AgentBrand.GENERIC_AGENT -> tone
        else -> c.foreground.copy(alpha = if (selected) 0.98f else 0.88f)
    }

    val ringPadding = if (selected || (isWorking && showWorkingRing)) 2.5.dp else 0.dp
    val innerSize = (size - ringPadding * 2).coerceAtLeast(16.dp)
    val glyphSize = innerSize * brand.opticalScale

    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        // Outer Apple Focus Halo (selected) or delicate Working Orbit Ring
        if (selected) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .border(1.75.dp, c.accent, CircleShape),
            )
        } else if (isWorking && showWorkingRing) {
            CircularProgressIndicator(
                modifier = Modifier.fillMaxSize(),
                strokeWidth = 1.6.dp,
                color = c.working,
                trackColor = c.working.copy(alpha = if (c.isDark) 0.16f else 0.14f),
            )
        }

        // Core Smoked-Glass Circular Jewel
        Box(
            modifier = Modifier
                .size(innerSize)
                .clip(CircleShape)
                .background(fill)
                .border(0.75.dp, rim, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(brand.iconRes),
                contentDescription = brand.label,
                tint = glyphTint,
                modifier = Modifier.size(glyphSize),
            )
        }

        // Optical Cutout Status Pip (Blocked / Done, or Working when outer ring is disabled)
        val pipColor = when {
            !showStatusPip -> null
            isBlocked -> c.blocked
            isDone -> c.done
            isWorking && !showWorkingRing -> c.working
            else -> null
        }
        if (pipColor != null) {
            val pipSize = (size * 0.26f).coerceIn(7.5.dp, 11.dp)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(pipSize)
                    .clip(CircleShape)
                    .background(pipColor)
                    .border(1.7.dp, cutoutColor, CircleShape),
            )
        }
    }
}

/**
 * Bare inline Agent vector icon (zero box/card chrome) for compact chips & flat tree rows.
 */
@Composable
fun AgentBrandGlyph(
    programName: String,
    isAgent: Boolean = false,
    size: Dp = 15.dp,
    monochromeTint: Color = LocalAnywhereColors.current.muted,
    modifier: Modifier = Modifier,
) {
    val brand = remember(programName, isAgent) { resolveAgentBrand(programName, isAgent) }
    Icon(
        painter = painterResource(brand.iconRes),
        contentDescription = brand.label,
        tint = if (brand.preservesOriginalColor) Color.Unspecified else monochromeTint,
        modifier = modifier.size(size),
    )
}

/**
 * Compact overlapping mini avatar cluster for drafting footer or summary indicators.
 */
@Composable
fun AgentAvatarCluster(
    items: List<Pair<String, String>>, // (programName, identityKey)
    avatarSize: Dp = 20.dp,
    cutoutColor: Color = LocalAnywhereColors.current.canvas,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val visible = items.take(3)
    val overlap = avatarSize * 0.30f
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(-overlap),
    ) {
        visible.forEach { (prog, key) ->
            Box(
                modifier = Modifier
                    .size(avatarSize + 2.dp)
                    .clip(CircleShape)
                    .background(cutoutColor),
                contentAlignment = Alignment.Center,
            ) {
                AgentAvatar(
                    programName = prog,
                    identityKey = key,
                    isAgent = true,
                    attention = EffectiveAttention.IDLE,
                    size = avatarSize,
                    cutoutColor = cutoutColor,
                    showStatusPip = false,
                    showWorkingRing = false,
                )
            }
        }
    }
}
