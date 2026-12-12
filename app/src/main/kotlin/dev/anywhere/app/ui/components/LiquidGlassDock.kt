package dev.anywhere.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.anywhere.app.R
import dev.anywhere.app.data.HostConnectionPhase
import dev.anywhere.app.data.HostRuntimeSnapshot
import dev.anywhere.app.ui.spaces.inferDeviceKind
import dev.anywhere.app.ui.theme.LocalAnywhereColors

/**
 * Apple iOS 26 Liquid Glass floating pill tab bar with:
 * - Directional specular top-edge rim lighting (zero flat gray AI borders)
 * - Satin dark obsidian / frosted porcelain vertical sheen + floating ambient elevation
 * - Physical spring-driven sliding glass lens between `通知` and `节点`
 * - Detached circular Liquid Glass `+` orb with tactile spring compression
 */
@Composable
fun LiquidGlassDock(
    selectedIndex: Int, // 0 = 通知, 1 = 节点
    pendingCount: Int,
    hasUrgentPending: Boolean,
    hasOnlineHost: Boolean,
    showBottomScrim: Boolean,
    onSelectIndex: (Int) -> Unit,
    onActionClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalAnywhereColors.current

    // Optical glass materials calibrated separately for Obsidian Dark & Coastal Linen Light
    val shellFill = remember(c.isDark) {
        if (c.isDark) {
            Brush.verticalGradient(listOf(Color(0xEA20242D), Color(0xF212151B)))
        } else {
            Brush.verticalGradient(listOf(Color(0xF5FFFFFF), Color(0xEEF0EDE7)))
        }
    }
    val shellRim = remember(c.isDark) {
        if (c.isDark) {
            Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = 0.22f),
                0.35f to Color.White.copy(alpha = 0.07f),
                1.0f to Color.White.copy(alpha = 0.025f),
            )
        } else {
            Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = 0.96f),
                0.5f to Color.Black.copy(alpha = 0.06f),
                1.0f to Color.Black.copy(alpha = 0.10f),
            )
        }
    }
    val lensFill = remember(c.isDark) {
        if (c.isDark) {
            Brush.verticalGradient(listOf(Color(0xF0343A47), Color(0xF0252A34)))
        } else {
            Brush.verticalGradient(listOf(Color.White, Color(0xFFFAF8F4)))
        }
    }
    val lensRim = remember(c.isDark) {
        if (c.isDark) {
            Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = 0.24f),
                0.55f to Color.White.copy(alpha = 0.05f),
                1.0f to Color.Transparent,
            )
        } else {
            Brush.verticalGradient(
                0.0f to Color.White,
                1.0f to Color.Black.copy(alpha = 0.06f),
            )
        }
    }
    val orbFill = remember(c.isDark) {
        if (c.isDark) {
            Brush.verticalGradient(listOf(Color(0xEC262B35), Color(0xF215181F)))
        } else {
            Brush.verticalGradient(listOf(Color(0xF7FFFFFF), Color(0xF0F1EEE8)))
        }
    }

    val shadowAmbient = if (c.isDark) Color.Black.copy(alpha = 0.72f) else Color.Black.copy(alpha = 0.14f)
    val shadowSpot = if (c.isDark) Color.Black.copy(alpha = 0.88f) else Color.Black.copy(alpha = 0.20f)

    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        // Soft ambient edge fade when floating directly over scrolling content (Spaces)
        if (showBottomScrim) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(106.dp)
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color.Transparent,
                            0.45f to c.background.copy(alpha = 0.58f),
                            1.0f to c.background.copy(alpha = 0.94f),
                        ),
                    ),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 1. Floating Dual-Segment Liquid Glass Pill (`通知` | `节点`)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(56.dp)
                    .shadow(
                        elevation = 18.dp,
                        shape = CircleShape,
                        ambientColor = shadowAmbient,
                        spotColor = shadowSpot,
                    )
                    .clip(CircleShape)
                    .background(shellFill)
                    .border(0.85.dp, shellRim, CircleShape)
                    .padding(4.5.dp),
            ) {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val slotWidth = maxWidth / 2f
                    val lensOffset by animateDpAsState(
                        targetValue = if (selectedIndex == 0) 0.dp else slotWidth,
                        animationSpec = spring(
                            dampingRatio = 0.82f,
                            stiffness = 420f,
                        ),
                        label = "glass-lens-slide",
                    )

                    // Sliding Specular Glass Lens
                    Box(
                        modifier = Modifier
                            .offset(x = lensOffset)
                            .width(slotWidth)
                            .fillMaxHeight()
                            .then(
                                if (!c.isDark) {
                                    Modifier.shadow(
                                        elevation = 5.dp,
                                        shape = CircleShape,
                                        ambientColor = Color.Black.copy(alpha = 0.10f),
                                        spotColor = Color.Black.copy(alpha = 0.12f),
                                    )
                                } else {
                                    Modifier
                                },
                            )
                            .clip(CircleShape)
                            .background(lensFill)
                            .border(0.75.dp, lensRim, CircleShape),
                    )

                    // Foreground Tab Targets
                    Row(modifier = Modifier.fillMaxSize()) {
                        LiquidTabItem(
                            iconRes = R.drawable.ic_nav_notifications,
                            label = "通知",
                            selected = selectedIndex == 0,
                            badgeCount = pendingCount,
                            badgeUrgent = hasUrgentPending,
                            showOnlineDot = false,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            onClick = { onSelectIndex(0) },
                        )
                        LiquidTabItem(
                            iconRes = R.drawable.ic_nav_nodes,
                            label = "节点",
                            selected = selectedIndex == 1,
                            badgeCount = 0,
                            badgeUrgent = false,
                            showOnlineDot = hasOnlineHost,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            onClick = { onSelectIndex(1) },
                        )
                    }
                }
            }

            // 2. Detached Trailing Liquid Glass Action Orb (`+`) with Apple Spring Compression
            val orbInteraction = remember { MutableInteractionSource() }
            val orbPressed by orbInteraction.collectIsPressedAsState()
            val orbScale by animateFloatAsState(
                targetValue = if (orbPressed) 0.91f else 1f,
                animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
                label = "orb-press-scale",
            )
            Box(
                modifier = Modifier
                    .scale(orbScale)
                    .size(56.dp)
                    .shadow(
                        elevation = 18.dp,
                        shape = CircleShape,
                        ambientColor = shadowAmbient,
                        spotColor = shadowSpot,
                    )
                    .clip(CircleShape)
                    .background(orbFill)
                    .border(0.85.dp, shellRim, CircleShape)
                    .clickable(
                        interactionSource = orbInteraction,
                        indication = null,
                        onClick = onActionClick,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = "快速新建",
                    tint = c.foreground.copy(alpha = 0.92f),
                    modifier = Modifier.size(23.dp),
                )
            }
        }
    }
}

@Composable
private fun LiquidTabItem(
    iconRes: Int,
    label: String,
    selected: Boolean,
    badgeCount: Int,
    badgeUrgent: Boolean,
    showOnlineDot: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.95f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 500f),
        label = "tab-press-scale",
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) c.foreground else c.muted.copy(alpha = 0.72f),
        animationSpec = tween(180),
        label = "tab-tint",
    )

    Row(
        modifier = modifier
            .scale(scale)
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = label,
            tint = contentColor,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(7.dp))
        Text(
            text = label,
            color = contentColor,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            letterSpacing = (-0.2).sp,
            maxLines = 1,
        )
        if (badgeCount > 0) {
            Spacer(Modifier.width(6.dp))
            // Pure Apple borderless semantic pill (zero muddy double outline!)
            val pillBg = if (badgeUrgent) c.blocked else c.accent
            val pillFg = if (badgeUrgent) Color.White else c.accentForeground
            Box(
                modifier = Modifier
                    .height(18.dp)
                    .widthIn(min = 18.dp)
                    .clip(CircleShape)
                    .background(pillBg)
                    .padding(horizontal = 5.5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                    color = pillFg,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
        } else if (showOnlineDot) {
            Spacer(Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(5.5.dp)
                    .clip(CircleShape)
                    .background(c.done),
            )
        }
    }
}

/**
 * Compact Apple-style creation sheet summoned by the detached `+` Liquid Glass orb:
 * 1-tap new terminal on any online device (entry or federated) + add new SSH IP host.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickCreateSheet(
    hosts: List<HostRuntimeSnapshot>,
    onDismiss: () -> Unit,
    onSpawnTerminal: (hostId: String, machineName: String?) -> Unit,
    onAddHost: () -> Unit,
) {
    val c = LocalAnywhereColors.current

    data class SpawnTarget(
        val hostId: String,
        val machineName: String?,
        val title: String,
        val subtitle: String,
        val iconRes: Int,
    )

    val targets = remember(hosts) {
        buildList {
            for (h in hosts) {
                if (h.phase != HostConnectionPhase.CONNECTED) continue
                val rootTitle = h.config.label.ifBlank { h.coreName.ifBlank { h.config.host } }
                val rootKind = inferDeviceKind(true, rootTitle, h.config.host, h.coreName, false, 0)
                add(
                    SpawnTarget(
                        hostId = h.config.id,
                        machineName = null,
                        title = rootTitle,
                        subtitle = h.config.endpointLabel,
                        iconRes = rootKind.iconRes,
                    ),
                )
                for (m in h.machines) {
                    if (!m.isConnected || m.name.isBlank()) continue
                    val isRelay = m.via || m.target.contains("relay-ssh.sh") || m.target.startsWith("anytime-via ")
                    val ep = m.host.ifBlank { m.target }
                    val kind = inferDeviceKind(false, m.name, ep, m.host, isRelay, if (isRelay) 2 else 1)
                    add(
                        SpawnTarget(
                            hostId = h.config.id,
                            machineName = m.name,
                            title = m.name,
                            subtitle = if (isRelay) "借道 · $ep" else ep,
                            iconRes = kind.iconRes,
                        ),
                    )
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = c.popover,
        contentColor = c.foreground,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 18.dp, end = 18.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("快速新建", color = c.foreground, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text("一键在任意在线节点开新终端，或接入新的 SSH 节点", color = c.dim, fontSize = 11.5.sp)
            Spacer(Modifier.height(8.dp))

            if (targets.isNotEmpty()) {
                Text("新建终端", color = c.dim, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(2.dp))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp),
                ) {
                    items(targets, key = { "${it.hostId}::${it.machineName ?: "_local"}" }) { target ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    onDismiss()
                                    onSpawnTerminal(target.hostId, target.machineName)
                                }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                painter = painterResource(target.iconRes),
                                contentDescription = null,
                                tint = c.muted,
                                modifier = Modifier.size(18.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = target.title,
                                    color = c.foreground,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (target.subtitle.isNotBlank()) {
                                    Text(
                                        text = target.subtitle,
                                        color = c.dim,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(c.done),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                HorizontalDivider(thickness = 0.6.dp, color = c.border)
                Spacer(Modifier.height(4.dp))
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable {
                        onDismiss()
                        onAddHost()
                    }
                    .padding(horizontal = 8.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Icons.Rounded.Dns, contentDescription = null, tint = c.accent, modifier = Modifier.size(19.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("添加 SSH 节点", color = c.accent, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text("直连任意 IP 上的原生 hc，零服务端侵入", color = c.dim, fontSize = 11.5.sp)
                }
            }
        }
    }
}
