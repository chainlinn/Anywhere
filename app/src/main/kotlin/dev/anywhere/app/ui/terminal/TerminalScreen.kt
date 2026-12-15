package dev.anywhere.app.ui.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.KeyboardReturn
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.KeyboardHide
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.ZoomOutMap
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.res.ResourcesCompat
import dev.anywhere.app.R
import dev.anywhere.app.data.ActiveTerminalUi
import dev.anywhere.app.data.timeline.TerminalTimelineUi
import dev.anywhere.app.ui.hosts.AppleGlassDialog
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.core.vt.CellAttr
import dev.anywhere.core.vt.SpecialKey
import dev.anywhere.core.vt.TerminalPalette
import dev.anywhere.core.vt.VtImageAsset
import dev.anywhere.core.vt.VtImageViewportItem
import dev.anywhere.core.vt.VtKittyDiacritics
import dev.anywhere.core.vt.VtLogicalTextSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

private data class RenderedImageHit(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val asset: VtImageAsset,
)

private class FontFamilyCache(
    val regular: Typeface,
    val bold: Typeface,
    val italic: Typeface,
    val boldItalic: Typeface,
) {
    fun pick(attr: Int): Typeface {
        val b = (attr and CellAttr.BOLD) != 0
        val i = (attr and CellAttr.ITALIC) != 0
        return when {
            b && i -> boldItalic
            b -> bold
            i -> italic
            else -> regular
        }
    }
}

/**
 * 120Hz Hardware-Accelerated Dual-Mode VT Terminal:
 * 1. **适配 (Fit Phone)**: Sends `RESIZE + FOCUS 1` so remote TUI reflows cleanly to phone width;
 *    vertical inertial scrollback + debounced pinch font resize; hands size back cleanly on exit.
 * 2. **宽屏 (Desktop Wide 2D Camera)**: Non-intrusive `resumed=true` full desktop width with
 *    free 2D pan + inertial fling, centroid-anchored pinch zoom (panorama fit ↔ 1.8x),
 *    double-tap spring zoom toggle, and smart bottom-left auto-anchor so the live prompt is always visible.
 */
@Composable
fun TerminalScreen(
    terminal: ActiveTerminalUi,
    frameTickState: State<Long>,
    darkTheme: Boolean,
    fontSp: Float,
    onBack: () -> Unit,
    onSendText: (String, Boolean) -> Unit,
    onSendSpecialKey: (SpecialKey) -> Unit,
    onSendImages: (List<Uri>) -> Unit = {},
    onCancelImageUpload: () -> Unit = {},
    onSendMouseWheel: (up: Boolean, col: Int, row: Int) -> Unit,
    onResize: (Int, Int) -> Unit,
    onSetFitMode: (Boolean, Int, Int) -> Unit,
    onCellMetricsChanged: (cellWidthPx: Int, cellHeightPx: Int) -> Unit = { _, _ -> },
    onFontSpChange: (Float) -> Unit,
    onLoadMoreHistory: () -> Unit = {},
    onInterrupt: () -> Unit,
    onKill: () -> Unit,
    onShowToast: (String) -> Unit,
    timelineState: TerminalTimelineUi? = null,
    hasAiModel: Boolean = false,
    onOpenTimeline: () -> Unit = {},
    onRefreshTimeline: (Boolean) -> Unit = {},
    onPinTimelineSession: (String?) -> Unit = {},
) {
    val c = LocalAnywhereColors.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val vtPalette = if (darkTheme) TerminalPalette.Obsidian else TerminalPalette.CoastalLinen

    // Pre-load bundled JetBrains Mono once (ZERO Typeface.create() allocations in draw loop!)
    val fonts = remember(context) {
        val reg = ResourcesCompat.getFont(context, R.font.jetbrains_mono_regular) ?: Typeface.MONOSPACE
        val bold = ResourcesCompat.getFont(context, R.font.jetbrains_mono_bold) ?: Typeface.create(reg, Typeface.BOLD)
        val italic = ResourcesCompat.getFont(context, R.font.jetbrains_mono_italic) ?: Typeface.create(reg, Typeface.ITALIC)
        val bi = ResourcesCompat.getFont(context, R.font.jetbrains_mono_bold_italic) ?: Typeface.create(reg, Typeface.BOLD_ITALIC)
        FontFamilyCache(reg, bold, italic, bi)
    }

    var inputText by remember { mutableStateOf("") }
    var inputDockVisible by remember { mutableStateOf(true) }
    var dpadOpen by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }
    var confirmKillOpen by remember { mutableStateOf(false) }
    var timelineOpen by remember(terminal.globalKey) { mutableStateOf(terminal.openTimelineOnLaunch) }
    var copyOverlayPayload by remember(terminal.globalKey) {
        mutableStateOf<Pair<VtLogicalTextSnapshot, EditorialDocument>?>(null)
    }
    var copyExtractJob by remember(terminal.globalKey) { mutableStateOf<Job?>(null) }
    var inspectedImageAsset by remember(terminal.globalKey) { mutableStateOf<VtImageAsset?>(null) }
    var pendingImageTapJob by remember(terminal.globalKey) { mutableStateOf<Job?>(null) }
    val imageCache = remember(terminal.globalKey) { TerminalImageCache() }
    DisposableEffect(imageCache) {
        onDispose { imageCache.clear() }
    }
    val bitmapDecodeTick = remember(terminal.globalKey) { mutableLongStateOf(0L) }
    val renderedImageHits = remember(terminal.globalKey) { ArrayList<RenderedImageHit>(8) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    // 2D Camera state (read inside Canvas DrawScope -> ZERO recompositions on pan/zoom/stream!)
    val camX = remember(terminal.globalKey) { Animatable(0f) }
    val scrollFromBottomPx = remember(terminal.globalKey) { Animatable(0f) }
    val wideScale = remember(terminal.globalKey) { Animatable(1f) }
    val indicatorAlpha = remember(terminal.globalKey) { Animatable(0f) }
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 4),
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch { scrollFromBottomPx.snapTo(0f) }
            onSendImages(uris)
        }
    }
    var lastTapMs by remember { mutableLongStateOf(0L) }
    var lastTapX by remember { mutableFloatStateOf(0f) }
    var fadeIndicatorJob by remember { mutableStateOf<Job?>(null) }
    var resizeDebounceJob by remember { mutableStateOf<Job?>(null) }
    var wheelFlingJob by remember(terminal.globalKey) { mutableStateOf<Job?>(null) }

    // Reusable native Paints (ZERO per-frame allocation)
    val asciiPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            isLinearText = true
        }
    }
    val cjkPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            isLinearText = true
        }
    }
    val bgPaint = remember { Paint().apply { style = Paint.Style.FILL } }
    val cursorPaint = remember { Paint().apply { style = Paint.Style.FILL } }
    val linkUnderlinePaint = remember { Paint().apply { style = Paint.Style.FILL } }
    val imagePaint = remember { Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG) }
    val imgPlaceholderFillPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }
    val imgPlaceholderStrokePaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
        }
    }
    val imgSrcRect = remember { Rect() }
    val imgDstRect = remember { RectF() }
    val runBuilder = remember { StringBuilder(256) }

    // Base cell metrics at scale = 1.0 (from real JetBrains Mono!)
    val padHPx = with(density) { 8.dp.toPx() }
    val padVPx = with(density) { 5.dp.toPx() }
    val baseFontPx = with(density) { fontSp.sp.toPx() }
    val baseMetrics = remember(baseFontPx, fonts) {
        val probe = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = fonts.regular
            textSize = baseFontPx
        }
        val cellW = probe.measureText("M").coerceAtLeast(6f)
        val fm = probe.fontMetrics
        val rawH = fm.descent - fm.ascent
        val cellH = (rawH * 1.20f).coerceAtLeast(12f)
        val baseline = -fm.ascent + (cellH - rawH) * 0.5f
        FloatArray(3).apply {
            this[0] = cellW
            this[1] = cellH
            this[2] = baseline
        }
    }
    val baseCellW = baseMetrics[0]
    val baseCellH = baseMetrics[1]
    val baseBaseline = baseMetrics[2]

    val viewportW = (canvasSize.width - padHPx * 2f).coerceAtLeast(1f)
    val viewportH = (canvasSize.height - padVPx * 2f).coerceAtLeast(1f)

    val phoneCols = remember(viewportW, baseCellW) {
        floor(viewportW / baseCellW).toInt().coerceIn(32, 200)
    }
    val phoneRows = remember(viewportH, baseCellH) {
        floor(viewportH / baseCellH).toInt().coerceIn(12, 95)
    }

    // Sync real logical cell pixel dimensions to VtEmulator & herdr-core DisplayFacts for crisp image aspect ratios
    val logicalCellW = (baseCellW / density.density).roundToInt().coerceIn(5, 48)
    val logicalCellH = (baseCellH / density.density).roundToInt().coerceIn(10, 96)
    LaunchedEffect(terminal.globalKey, logicalCellW, logicalCellH, terminal.fitPhoneMode, terminal.isConnected) {
        terminal.emulator.setCellPixelSize(logicalCellW, logicalCellH)
        onCellMetricsChanged(logicalCellW, logicalCellH)
    }

    // Trigger debounced RESIZE whenever phone viewport dimensions or fontSp settle in `适配` mode
    LaunchedEffect(phoneCols, phoneRows, terminal.fitPhoneMode, terminal.isConnected) {
        if (terminal.fitPhoneMode && terminal.isConnected && canvasSize.width > 0) {
            delay(80L)
            onResize(phoneCols, phoneRows)
        }
    }

    // Reset horizontal pan & scale smoothly whenever mode toggles
    LaunchedEffect(terminal.fitPhoneMode) {
        camX.snapTo(0f)
        scrollFromBottomPx.snapTo(0f)
        wideScale.snapTo(1f)
    }

    fun pokeScrollIndicators() {
        fadeIndicatorJob?.cancel()
        fadeIndicatorJob = scope.launch {
            indicatorAlpha.snapTo(1f)
            delay(850L)
            indicatorAlpha.animateTo(0f, spring(stiffness = 220f))
        }
    }

    fun computeMinWideScale(cols: Int): Float {
        if (cols <= 0 || viewportW <= 1f) return 0.45f
        return (viewportW / (cols * baseCellW)).coerceIn(0.32f, 1.0f)
    }

    // derivedStateOf barriers: ONLY recompose when cols×rows string or threshold boolean ACTUALLY changes!
    val dimText by remember(terminal.globalKey) {
        derivedStateOf {
            @Suppress("UNUSED_VARIABLE")
            val t = frameTickState.value
            val (cols, rows, _) = terminal.emulator.metrics()
            "${cols}×${rows}"
        }
    }
    val showJumpBottom by remember(baseCellH, terminal.globalKey) {
        derivedStateOf { scrollFromBottomPx.value > baseCellH * 1.6f }
    }
    val showLoadMoreHistoryTop by remember(
        terminal.globalKey,
        terminal.canLoadMoreHistory,
        terminal.isConnected,
        terminal.isSyncingReplay,
        terminal.isConnecting,
        terminal.errorMessage,
        terminal.fitPhoneMode,
        baseCellH,
        viewportH,
    ) {
        derivedStateOf {
            if (!terminal.canLoadMoreHistory ||
                !terminal.isConnected ||
                terminal.isSyncingReplay ||
                terminal.isConnecting ||
                !terminal.errorMessage.isNullOrBlank()
            ) {
                return@derivedStateOf false
            }
            @Suppress("UNUSED_VARIABLE")
            val t = frameTickState.value
            val (_, rows, sbCount) = terminal.emulator.metrics()
            if (sbCount <= 0) return@derivedStateOf false
            val effScale = if (terminal.fitPhoneMode) 1f else wideScale.value
            val cellH = (baseCellH * effScale).coerceAtLeast(1f)
            val maxScrollBottom = ((sbCount + rows) * cellH - viewportH).coerceAtLeast(0f)
            maxScrollBottom > cellH * 2f && scrollFromBottomPx.value >= maxScrollBottom - cellH * 1.5f
        }
    }

    fun openCopyOverlayAsync(centerVirtualRow: Int, centerCol: Int = -1) {
        copyExtractJob?.cancel()
        copyExtractJob = scope.launch {
            val result = runCatching {
                withContext(Dispatchers.Default) {
                    val snap = terminal.emulator.extractLogicalSnapshot(
                        centerVirtualRow = centerVirtualRow,
                        centerCol = centerCol,
                    )
                    val doc = TerminalEditorialFormatter.format(snap)
                    snap to doc
                }
            }
            result.onSuccess { payload ->
                copyOverlayPayload = payload
            }.onFailure {
                onShowToast("内容过长，请尝试复制当前屏幕")
            }
        }
    }
    val statusColor = when (terminal.statusWord) {
        "blocked", "error" -> c.blocked
        "working" -> c.working
        "done" -> c.done
        else -> c.dim
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        // 1. Minimal Spacious Obsidian Header: Back + Title + [适配 | 宽屏] Segmented Pill + Overflow Menu
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(c.background)
                .padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .clickable { onBack() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = c.foreground, modifier = Modifier.size(20.dp))
            }

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(statusColor))
                    Text(
                        text = terminal.title,
                        color = c.foreground,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "${terminal.subtitle} · $dimText",
                    color = c.dim,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Apple Spring-Sliding 2-State Mode Toggle Pill: [ 适配 | 宽屏 ]
            Box(
                modifier = Modifier
                    .width(94.dp)
                    .height(30.dp)
                    .clip(CircleShape)
                    .background(c.surface)
                    .border(0.75.dp, c.border, CircleShape)
                    .padding(2.5.dp),
            ) {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val segW = maxWidth / 2f
                    val slideX by animateDpAsState(
                        targetValue = if (terminal.fitPhoneMode) 0.dp else segW,
                        animationSpec = spring(dampingRatio = 0.84f, stiffness = 460f),
                        label = "term-mode-slide",
                    )
                    Box(
                        modifier = Modifier
                            .offset(x = slideX)
                            .width(segW)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(if (c.isDark) c.selected else Color.White)
                            .border(
                                0.6.dp,
                                if (c.isDark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.06f),
                                CircleShape,
                            ),
                    )
                    Row(modifier = Modifier.fillMaxSize()) {
                        ModeSegmentChip(
                            label = "适配",
                            selected = terminal.fitPhoneMode,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            onClick = { onSetFitMode(true, phoneCols, phoneRows) },
                        )
                        ModeSegmentChip(
                            label = "宽屏",
                            selected = !terminal.fitPhoneMode,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            onClick = { onSetFitMode(false, phoneCols, phoneRows) },
                        )
                    }
                }
            }

            // Single crisp Timeline (脉络) entry button
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(if (timelineOpen) c.accent.copy(alpha = 0.16f) else c.surface)
                    .border(
                        0.75.dp,
                        if (timelineOpen) c.accent.copy(alpha = 0.55f) else c.border,
                        CircleShape,
                    )
                    .clickable {
                        dpadOpen = false
                        timelineOpen = true
                        onOpenTimeline()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_timeline),
                    contentDescription = "会话脉络",
                    tint = if (timelineOpen) c.accent else c.muted,
                    modifier = Modifier.size(16.dp),
                )
            }

            // Single clean overflow menu (keeps header spacious & prevents accidental Kill!)
            Box {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .clickable { menuExpanded = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = "更多操作", tint = c.muted, modifier = Modifier.size(19.dp))
                }

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    containerColor = c.popover,
                ) {
                    if (!terminal.fitPhoneMode) {
                        DropdownMenuItem(
                            text = { Text("全景适应宽屏 / 100%", color = c.foreground, fontSize = 13.sp) },
                            leadingIcon = { Icon(Icons.Rounded.ZoomOutMap, null, tint = c.accent, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                menuExpanded = false
                                val (cols, _, _) = terminal.emulator.metrics()
                                val fitS = computeMinWideScale(cols)
                                val targetS = if (abs(wideScale.value - fitS) < 0.05f) 1f else fitS
                                scope.launch {
                                    wideScale.animateTo(targetS, spring(stiffness = 380f))
                                    if (targetS == fitS) camX.animateTo(0f, spring(stiffness = 380f))
                                }
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(if (inputDockVisible) "隐藏底部输入栏" else "显示底部输入栏", color = c.foreground, fontSize = 13.sp) },
                        leadingIcon = {
                            Icon(
                                if (inputDockVisible) Icons.Rounded.KeyboardHide else Icons.Rounded.Keyboard,
                                null,
                                tint = c.muted,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            inputDockVisible = !inputDockVisible
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("中断当前任务 (^C)", color = c.working, fontSize = 13.sp) },
                        leadingIcon = { Icon(Icons.Rounded.StopCircle, null, tint = c.working, modifier = Modifier.size(18.dp)) },
                        onClick = {
                            menuExpanded = false
                            onInterrupt()
                        },
                    )
                    if (terminal.canLoadMoreHistory && terminal.isConnected && !terminal.isSyncingReplay) {
                        DropdownMenuItem(
                            text = { Text("加载更早历史", color = c.foreground, fontSize = 13.sp) },
                            leadingIcon = { Icon(Icons.Rounded.History, null, tint = c.accent, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                menuExpanded = false
                                onLoadMoreHistory()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("自由选字 / 复制", color = c.foreground, fontSize = 13.sp) },
                        leadingIcon = { Icon(Icons.Rounded.SelectAll, null, tint = c.accent, modifier = Modifier.size(18.dp)) },
                        onClick = {
                            menuExpanded = false
                            val (_, rows, sbCount) = terminal.emulator.metrics()
                            val effScale = if (terminal.fitPhoneMode) 1f else wideScale.value
                            val cellH = (baseCellH * effScale).coerceAtLeast(1f)
                            val totalLines = sbCount + rows
                            val totalContentH = totalLines * cellH
                            val maxScrollBottom = (totalContentH - viewportH).coerceAtLeast(0f)
                            val clampedScroll = scrollFromBottomPx.value.coerceIn(0f, maxScrollBottom)
                            val bottomVirtualRow = floor((totalContentH - clampedScroll - cellH * 0.5f) / cellH)
                                .toInt()
                                .coerceIn(0, (totalLines - 1).coerceAtLeast(0))
                            openCopyOverlayAsync(centerVirtualRow = bottomVirtualRow)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("复制当前屏幕文本", color = c.foreground, fontSize = 13.sp) },
                        leadingIcon = { Icon(Icons.Rounded.ContentCopy, null, tint = c.muted, modifier = Modifier.size(18.dp)) },
                        onClick = {
                            menuExpanded = false
                            scope.launch {
                                val text = withContext(Dispatchers.Default) {
                                    terminal.emulator.dumpVisibleText().take(180_000)
                                }
                                val copied = runCatching {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("Terminal Screen", text))
                                }.isSuccess
                                onShowToast(if (copied) "已复制当前屏幕" else "复制失败")
                            }
                        },
                    )
                    HorizontalDivider(color = c.border)
                    DropdownMenuItem(
                        text = { Text("结束终端进程 (Kill)", color = c.blocked, fontSize = 13.sp) },
                        leadingIcon = { Icon(Icons.Rounded.DeleteForever, null, tint = c.blocked, modifier = Modifier.size(18.dp)) },
                        onClick = {
                            menuExpanded = false
                            confirmKillOpen = true
                        },
                    )
                }
            }
        }
        HorizontalDivider(thickness = 0.8.dp, color = c.border)

        // 2. 120Hz Hardware-Accelerated Viewport-Culled 2D Camera Canvas
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(vtPalette.background))
                .onSizeChanged { canvasSize = it }
                .pointerInput(terminal.globalKey, terminal.fitPhoneMode, baseCellW, baseCellH, viewportW, viewportH) {
                    val decay = exponentialDecay<Float>(frictionMultiplier = 2.2f)
                    val wheelStepPx = with(density) { 18.dp.toPx() }.coerceAtLeast(16f)
                    val longPressSlopPx = with(density) { 8.dp.toPx() }

                    fun pointerCell(pos: Offset, cols: Int, rows: Int, effScale: Float): Pair<Int, Int> {
                        val c = (floor(((pos.x - padHPx) + (if (terminal.fitPhoneMode) 0f else camX.value)) / (baseCellW * effScale)).toInt() + 1)
                            .coerceIn(1, cols.coerceAtLeast(1))
                        val r = (floor((pos.y - padVPx) / (baseCellH * effScale)).toInt() + 1)
                            .coerceIn(1, rows.coerceAtLeast(1))
                        return c to r
                    }

                    awaitEachGesture {
                        val firstDown = awaitFirstDown(requireUnconsumed = false)
                        if (dpadOpen) dpadOpen = false
                        wheelFlingJob?.cancel()
                        val downTime = System.currentTimeMillis()
                        val downPos = firstDown.position
                        var lastPos = downPos
                        var moved = false
                        var multiTouched = false
                        var longPressTriggered = false
                        var wheelCarryPx = 0f
                        var localScrollY = scrollFromBottomPx.value
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(firstDown.uptimeMillis, downPos)

                        scope.launch {
                            camX.stop()
                            scrollFromBottomPx.stop()
                        }

                        // Zero-overhead stationary long-press (~360ms): opens Smart Copy Overlay anchored to exact row
                        val longPressJob = scope.launch {
                            delay(360L)
                            if (!moved && !multiTouched) {
                                longPressTriggered = true
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                val (cCols, r, sb) = terminal.emulator.metrics()
                                val effScale = if (terminal.fitPhoneMode) 1f else wideScale.value
                                val cellW = (baseCellW * effScale).coerceAtLeast(1f)
                                val cellH = (baseCellH * effScale).coerceAtLeast(1f)
                                val curCamX = if (terminal.fitPhoneMode) 0f else camX.value
                                val hitCol = floor((curCamX + (downPos.x - padHPx).coerceAtLeast(0f)) / cellW)
                                    .toInt()
                                    .coerceIn(0, (cCols - 1).coerceAtLeast(0))
                                val totalLines = sb + r
                                val totalContentH = totalLines * cellH
                                val maxScrollBottom = (totalContentH - viewportH).coerceAtLeast(0f)
                                val clampedScroll = scrollFromBottomPx.value.coerceIn(0f, maxScrollBottom)
                                val topVirtualY = (totalContentH - viewportH - clampedScroll).coerceAtLeast(0f)
                                val hitRow = floor((topVirtualY + (downPos.y - padVPx).coerceAtLeast(0f)) / cellH)
                                    .toInt()
                                    .coerceIn(0, (totalLines - 1).coerceAtLeast(0))
                                openCopyOverlayAsync(
                                    centerVirtualRow = hitRow,
                                    centerCol = hitCol,
                                )
                            }
                        }

                        var currentFont = fontSp
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                if (longPressTriggered) {
                                    event.changes.forEach { it.consume() }
                                    if (event.changes.none { it.pressed }) break
                                    continue
                                }
                                val active = event.changes.filter { it.pressed }
                                if (active.isEmpty()) break

                                val (cols, rows, sbCount) = terminal.emulator.metrics()
                                val totalLines = sbCount + rows

                                if (active.size >= 2) {
                                    longPressJob.cancel()
                                    multiTouched = true
                                    moved = true
                                    val zoom = event.calculateZoom()
                                    val pan = event.calculatePan()
                                    val centroid = event.calculateCentroid(useCurrent = true)

                                    if (!terminal.fitPhoneMode) {
                                        // Desktop Wide Mode: Centroid-anchored smooth 2D zoom (Panorama <-> 1.85x)
                                        val minS = computeMinWideScale(cols)
                                        val oldS = wideScale.value
                                        val newS = (oldS * zoom).coerceIn(minS, 1.85f)
                                        val ratio = newS / oldS
                                        val focalX = (centroid.x - padHPx).coerceAtLeast(0f)
                                        val maxX = (cols * baseCellW * newS - viewportW).coerceAtLeast(0f)
                                        val nextX = ((camX.value + focalX) * ratio - focalX - pan.x).coerceIn(0f, maxX)

                                        val maxY = (totalLines * baseCellH * newS - viewportH).coerceAtLeast(0f)
                                        val nextScroll = (localScrollY * ratio + pan.y).coerceIn(0f, maxY)
                                        localScrollY = nextScroll

                                        scope.launch {
                                            wideScale.snapTo(newS)
                                            camX.snapTo(nextX)
                                            scrollFromBottomPx.snapTo(nextScroll)
                                        }
                                        pokeScrollIndicators()
                                    } else if (abs(zoom - 1f) > 0.01f) {
                                        // Fit Phone Mode: Live font size pinch + debounced single RESIZE
                                        currentFont = (currentFont * zoom).coerceIn(9.5f, 20f)
                                        onFontSpChange(currentFont)
                                        resizeDebounceJob?.cancel()
                                        resizeDebounceJob = scope.launch {
                                            delay(140L)
                                            onResize(phoneCols, phoneRows)
                                        }
                                    }
                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                } else {
                                    val change = active.first()
                                    lastPos = change.position
                                    val delta = change.position - change.previousPosition
                                    if (!moved && hypot(change.position.x - downPos.x, change.position.y - downPos.y) > longPressSlopPx) {
                                        longPressJob.cancel()
                                    }
                                    if (abs(delta.x) > 1.5f || abs(delta.y) > 1.5f) {
                                        if (hypot(change.position.x - downPos.x, change.position.y - downPos.y) > longPressSlopPx * 0.65f) {
                                            moved = true
                                            longPressJob.cancel()
                                        }
                                    }
                                    if (moved && !multiTouched) {
                                        velocityTracker.addPosition(change.uptimeMillis, change.position)
                                        val effScale = if (terminal.fitPhoneMode) 1f else wideScale.value
                                        val maxX = if (terminal.fitPhoneMode) 0f else (cols * baseCellW * effScale - viewportW).coerceAtLeast(0f)
                                        val maxY = (totalLines * baseCellH * effScale - viewportH).coerceAtLeast(0f)

                                        val nextX = (camX.value - delta.x).coerceIn(0f, maxX)
                                        val rawNextScroll = localScrollY + delta.y
                                        val clampedNextScroll = rawNextScroll.coerceIn(0f, maxY)
                                        val overflowY = rawNextScroll - clampedNextScroll
                                        localScrollY = clampedNextScroll

                                        scope.launch {
                                            if (!terminal.fitPhoneMode) camX.snapTo(nextX)
                                            scrollFromBottomPx.snapTo(clampedNextScroll)
                                        }

                                        // Seamless overflow scroll -> SGR Mouse Wheel for alt-screen TUIs (Claude Code, Pi, tmux, vim)
                                        val (usingAlt, mouseTracking, _) = terminal.emulator.scrollModes()
                                        val remoteScrollable = usingAlt || mouseTracking
                                        if (remoteScrollable && abs(overflowY) > 0.01f && abs(delta.y) >= abs(delta.x) * 0.65f) {
                                            wheelCarryPx += overflowY
                                            val (pCol, pRow) = pointerCell(change.position, cols, rows, effScale)
                                            while (wheelCarryPx >= wheelStepPx) {
                                                wheelCarryPx -= wheelStepPx
                                                onSendMouseWheel(true, pCol, pRow)
                                            }
                                            while (wheelCarryPx <= -wheelStepPx) {
                                                wheelCarryPx += wheelStepPx
                                                onSendMouseWheel(false, pCol, pRow)
                                            }
                                        }
                                        pokeScrollIndicators()
                                        change.consume()
                                    }
                                }
                            }
                        } finally {
                            longPressJob.cancel()
                        }

                        if (longPressTriggered) return@awaitEachGesture

                        // On finger up: inertial fling OR remote wheel coasting OR double-tap smart zoom toggle OR tap-to-inspect image!
                        if (!moved && !multiTouched) {
                            val now = System.currentTimeMillis()
                            if (now - lastTapMs < 290L && abs(downPos.x - lastTapX) < 120f) {
                                pendingImageTapJob?.cancel()
                                pendingImageTapJob = null
                                lastTapMs = 0L
                                if (!terminal.fitPhoneMode) {
                                    val (cols, _, _) = terminal.emulator.metrics()
                                    val fitS = computeMinWideScale(cols)
                                    val goingTo100 = abs(wideScale.value - fitS) < 0.06f
                                    val targetS = if (goingTo100) 1f else fitS
                                    val maxX = (cols * baseCellW * targetS - viewportW).coerceAtLeast(0f)
                                    val targetX = if (goingTo100) {
                                        ((downPos.x / fitS) - viewportW * 0.5f).coerceIn(0f, maxX)
                                    } else {
                                        0f
                                    }
                                    scope.launch {
                                        launch { wideScale.animateTo(targetS, spring(dampingRatio = 0.82f, stiffness = 420f)) }
                                        launch { camX.animateTo(targetX, spring(dampingRatio = 0.82f, stiffness = 420f)) }
                                    }
                                    pokeScrollIndicators()
                                } else if (abs(fontSp - 13f) > 0.5f) {
                                    onFontSpChange(13f)
                                }
                            } else {
                                lastTapMs = downTime
                                lastTapX = downPos.x
                                // Hit-test inline terminal images (top-most z-order first) -> open full-screen zoomable lightbox
                                val hitImage = renderedImageHits.lastOrNull { hit ->
                                    downPos.x in hit.left..hit.right && downPos.y in hit.top..hit.bottom
                                }
                                if (hitImage != null) {
                                    pendingImageTapJob?.cancel()
                                    if (terminal.fitPhoneMode) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        inspectedImageAsset = hitImage.asset
                                    } else {
                                        pendingImageTapJob = scope.launch {
                                            delay(240L)
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            inspectedImageAsset = hitImage.asset
                                        }
                                    }
                                }
                            }
                        } else if (moved && !multiTouched) {
                            val v = velocityTracker.calculateVelocity()
                            val (cols, rows, sbCount) = terminal.emulator.metrics()
                            val effScale = if (terminal.fitPhoneMode) 1f else wideScale.value
                            val maxX = if (terminal.fitPhoneMode) 0f else (cols * baseCellW * effScale - viewportW).coerceAtLeast(0f)
                            val maxY = ((sbCount + rows) * baseCellH * effScale - viewportH).coerceAtLeast(0f)
                            val (usingAlt, mouseTracking, _) = terminal.emulator.scrollModes()
                            val remoteScrollable = usingAlt || mouseTracking

                            if (!terminal.fitPhoneMode && abs(v.x) > 80f) {
                                scope.launch {
                                    camX.updateBounds(lowerBound = 0f, upperBound = maxX)
                                    camX.animateDecay(-v.x, decay)
                                }
                            }

                            val pushingTopRemote = remoteScrollable && v.y > 260f && localScrollY >= maxY - 2f
                            val pushingBottomRemote = remoteScrollable && v.y < -260f && localScrollY <= 2f
                            if ((pushingTopRemote || pushingBottomRemote) && abs(v.y) >= abs(v.x) * 0.85f) {
                                val wheelUp = pushingTopRemote
                                val ticks = ((abs(v.y) - 200f) / 360f).toInt().coerceIn(2, 14)
                                val (pCol, pRow) = pointerCell(lastPos, cols, rows, effScale)
                                wheelFlingJob = scope.launch {
                                    for (i in 0 until ticks) {
                                        onSendMouseWheel(wheelUp, pCol, pRow)
                                        val stepDelay = (18L + i * 3L).coerceAtMost(55L)
                                        delay(stepDelay)
                                    }
                                }
                            } else if (abs(v.y) > 80f) {
                                scope.launch {
                                    scrollFromBottomPx.updateBounds(lowerBound = 0f, upperBound = maxY)
                                    scrollFromBottomPx.animateDecay(v.y, decay)
                                }
                            }
                        }
                    }
                },
        ) {
            // Draw-Only 120Hz Viewport-Culled Canvas (ZERO Compose Recomposition on PTY bytes or pan!)
            Canvas(modifier = Modifier.fillMaxSize()) {
                // Subscribe DrawScope directly to incoming VT bytes, decoded bitmaps & camera states
                @Suppress("UNUSED_VARIABLE")
                val tick = frameTickState.value
                @Suppress("UNUSED_VARIABLE")
                val imgTick = bitmapDecodeTick.longValue
                val effScale = if (terminal.fitPhoneMode) 1f else wideScale.value
                val curCamX = if (terminal.fitPhoneMode) 0f else camX.value
                val curScrollBottom = scrollFromBottomPx.value
                val indAlpha = indicatorAlpha.value

                val drawW = (size.width - padHPx * 2f).coerceAtLeast(1f)
                val drawH = (size.height - padVPx * 2f).coerceAtLeast(1f)
                val cellW = baseCellW * effScale
                val cellH = baseCellH * effScale
                val baseline = baseBaseline * effScale
                val scaledFontPx = baseFontPx * effScale

                val (cols, screenRows, sbCount) = terminal.emulator.metrics()
                val totalLines = sbCount + screenRows
                val totalContentH = totalLines * cellH
                val maxScrollBottom = (totalContentH - drawH).coerceAtLeast(0f)
                val clampedScroll = curScrollBottom.coerceIn(0f, maxScrollBottom)
                val topVirtualY = (totalContentH - drawH - clampedScroll).coerceAtLeast(0f)

                val firstVirtualRow = floor(topVirtualY / cellH).toInt().coerceAtLeast(0)
                val visibleRowCount = ceil(drawH / cellH).toInt() + 2
                val slice = terminal.emulator.readViewport(firstVirtualRow, visibleRowCount)

                val firstCol = floor(curCamX / cellW).toInt().coerceAtLeast(0)
                val lastColExclusive = (ceil((curCamX + drawW) / cellW).toInt() + 1).coerceAtMost(slice.cols)
                val subPixelY = -(topVirtualY - slice.firstVirtualRow * cellH)

                asciiPaint.textSize = scaledFontPx
                // 6% optical boost on CJK balances NotoSansCJK visually against JetBrains Mono's tall x-height
                cjkPaint.textSize = scaledFontPx * 1.06f
                cursorPaint.color = vtPalette.cursor
                cursorPaint.alpha = 210

                drawIntoCanvas { canvas ->
                    val nc = canvas.nativeCanvas
                    nc.save()
                    nc.clipRect(padHPx, padVPx, size.width - padHPx, size.height - padVPx)

                    renderedImageHits.clear()
                    val placeholderFillArgb = if (darkTheme) 0xFF1A1E26.toInt() else 0xFFEEE8DC.toInt()
                    val placeholderBorderArgb = if (darkTheme) 0xFF2D3442.toInt() else 0xFFD5CCB9.toInt()
                    val hasInlineImages = slice.images.isNotEmpty()

                    fun drawInlineImage(item: VtImageViewportItem) {
                        val boxLeft = padHPx + item.startCol * cellW + item.cellOffsetX * effScale - curCamX
                        val boxTop = padVPx + subPixelY + (item.topVirtualRow - slice.firstVirtualRow) * cellH + item.cellOffsetY * effScale
                        val boxW = (item.cols * cellW).coerceAtLeast(1f)
                        val boxH = (item.rows * cellH).coerceAtLeast(1f)
                        if (boxLeft + boxW < padHPx || boxLeft > size.width - padHPx ||
                            boxTop + boxH < padVPx || boxTop > size.height - padVPx
                        ) {
                            return
                        }

                        val asset = item.asset
                        val rawSrcX = item.srcX.coerceIn(0, (asset.widthPx - 1).coerceAtLeast(0))
                        val rawSrcY = item.srcY.coerceIn(0, (asset.heightPx - 1).coerceAtLeast(0))
                        val rawSrcW = if (item.srcW > 0) item.srcW.coerceAtMost(asset.widthPx - rawSrcX) else (asset.widthPx - rawSrcX).coerceAtLeast(1)
                        val rawSrcH = if (item.srcH > 0) item.srcH.coerceAtMost(asset.heightPx - rawSrcY) else (asset.heightPx - rawSrcY).coerceAtLeast(1)

                        val drawWBox: Float
                        val drawHBox: Float
                        if (item.preserveAspectRatio && rawSrcW > 0 && rawSrcH > 0) {
                            val fitRatio = minOf(boxW / rawSrcW.toFloat(), boxH / rawSrcH.toFloat())
                            drawWBox = (rawSrcW * fitRatio).coerceAtLeast(1f)
                            drawHBox = (rawSrcH * fitRatio).coerceAtLeast(1f)
                        } else {
                            drawWBox = boxW
                            drawHBox = boxH
                        }
                        imgDstRect.set(boxLeft, boxTop, boxLeft + drawWBox, boxTop + drawHBox)
                        renderedImageHits.add(
                            RenderedImageHit(
                                left = imgDstRect.left,
                                top = imgDstRect.top,
                                right = imgDstRect.right,
                                bottom = imgDstRect.bottom,
                                asset = asset,
                            ),
                        )

                        val entry = imageCache.getOrDecodeAsync(asset, scope) {
                            bitmapDecodeTick.longValue++
                        }
                        if (entry != null && !entry.bitmap.isRecycled) {
                            val bmp = entry.bitmap
                            val sx = (rawSrcX * entry.scaleX).roundToInt().coerceIn(0, (bmp.width - 1).coerceAtLeast(0))
                            val sy = (rawSrcY * entry.scaleY).roundToInt().coerceIn(0, (bmp.height - 1).coerceAtLeast(0))
                            val sw = (rawSrcW * entry.scaleX).roundToInt().coerceIn(1, (bmp.width - sx).coerceAtLeast(1))
                            val sh = (rawSrcH * entry.scaleY).roundToInt().coerceIn(1, (bmp.height - sy).coerceAtLeast(1))
                            imgSrcRect.set(sx, sy, sx + sw, sy + sh)
                            nc.drawBitmap(bmp, imgSrcRect, imgDstRect, imagePaint)
                        } else {
                            imgPlaceholderFillPaint.color = placeholderFillArgb
                            imgPlaceholderStrokePaint.color = placeholderBorderArgb
                            val radius = (6f * effScale).coerceIn(3f, 10f)
                            nc.drawRoundRect(imgDstRect, radius, radius, imgPlaceholderFillPaint)
                            nc.drawRoundRect(imgDstRect, radius, radius, imgPlaceholderStrokePaint)
                        }
                    }

                    // Pass 1: Background-layered images (Kitty z < 0)
                    if (hasInlineImages) {
                        for (img in slice.images) {
                            if (img.zIndex < 0) drawInlineImage(img)
                        }
                    }

                    // Pass 2: Terminal text grid (skipping literal Kitty U+10EEEE placeholder glyphs)
                    for (i in slice.lines.indices) {
                        val row = slice.lines[i]
                        val topY = padVPx + subPixelY + i * cellH
                        if (topY + cellH < padVPx || topY > size.height - padVPx) continue
                        val baseY = topY + baseline

                        // Step back 1 col if firstCol lands on the right half of a wide CJK glyph
                        var col = firstCol
                        if (col > 0 && col < row.cols && (row.attrs[col] and CellAttr.WIDE_CONT) != 0) {
                            col--
                        }
                        val rowLimit = minOf(row.cols, lastColExclusive)
                        val rowLinks = row.linkIds
                        val linkLineY = (baseY + (cellH - baseline) * 0.42f).coerceAtMost(topY + cellH - 1.2f)
                        val linkLineH = (1.15f * effScale).coerceIn(1f, 2.2f)

                        while (col < rowLimit) {
                            val attr = row.attrs[col]
                            if ((attr and CellAttr.WIDE_CONT) != 0) {
                                col++
                                continue
                            }

                            val inverse = (attr and CellAttr.INVERSE) != 0
                            val rawFg = if (inverse) row.bg[col] else row.fg[col]
                            val rawBg = if (inverse) row.fg[col] else row.bg[col]
                            val fgArgb = vtPalette.resolveColor(rawFg, isForeground = !inverse)
                            val bgArgb = vtPalette.resolveColor(rawBg, isForeground = inverse)
                            val isWide = (attr and CellAttr.WIDE) != 0
                            val isLinked = rowLinks != null && rowLinks[col] != 0

                            if (isWide) {
                                val x = padHPx + col * cellW - curCamX
                                val slotW = cellW * 2f
                                if (bgArgb != vtPalette.background) {
                                    bgPaint.color = bgArgb
                                    nc.drawRect(x, topY, x + slotW, topY + cellH, bgPaint)
                                }
                                applyPaintStyle(cjkPaint, fonts.pick(attr), fgArgb, attr)
                                val ch = String(Character.toChars(row.codepoints[col]))
                                // Center wide glyph optically inside its 2-cell slot -> zero "散沙" gaps!
                                val glyphW = cjkPaint.measureText(ch)
                                val dx = ((slotW - glyphW) * 0.5f).coerceAtLeast(0f)
                                nc.drawText(ch, x + dx, baseY, cjkPaint)
                                if (isLinked && (attr and CellAttr.UNDERLINE) == 0) {
                                    linkUnderlinePaint.color = fgArgb
                                    linkUnderlinePaint.alpha = 112
                                    nc.drawRect(x, linkLineY, x + slotW, linkLineY + linkLineH, linkUnderlinePaint)
                                }
                                col += 2
                                continue
                            }

                            // Batch contiguous single-width ASCII/symbol cells sharing (fg, bg, attrs, link)
                            val startCol = col
                            runBuilder.setLength(0)
                            while (col < rowLimit) {
                                val a = row.attrs[col]
                                if ((a and (CellAttr.WIDE or CellAttr.WIDE_CONT)) != 0) break
                                if (a != attr || row.fg[col] != row.fg[startCol] || row.bg[col] != row.bg[startCol]) break
                                if (rowLinks != null && (rowLinks[col] != 0) != isLinked) break
                                val cp = row.codepoints[col]
                                runBuilder.appendCodePoint(if (cp == VtKittyDiacritics.PLACEHOLDER_CP) ' '.code else cp)
                                col++
                            }
                            val runCount = col - startCol
                            val x = padHPx + startCol * cellW - curCamX
                            if (bgArgb != vtPalette.background) {
                                bgPaint.color = bgArgb
                                nc.drawRect(x, topY, x + runCount * cellW, topY + cellH, bgPaint)
                            }
                            var hasInk = (attr and (CellAttr.UNDERLINE or CellAttr.STRIKE)) != 0
                            if (!hasInk) {
                                for (k in 0 until runBuilder.length) {
                                    if (runBuilder[k] != ' ') {
                                        hasInk = true
                                        break
                                    }
                                }
                            }
                            if (hasInk) {
                                applyPaintStyle(asciiPaint, fonts.pick(attr), fgArgb, attr)
                                nc.drawText(runBuilder, 0, runBuilder.length, x, baseY, asciiPaint)
                            }
                            if (isLinked && (attr and CellAttr.UNDERLINE) == 0 && hasInk) {
                                linkUnderlinePaint.color = fgArgb
                                linkUnderlinePaint.alpha = 112
                                nc.drawRect(x, linkLineY, x + runCount * cellW, linkLineY + linkLineH, linkUnderlinePaint)
                            }
                        }
                    }

                    // Pass 3: Foreground inline images (Kitty z >= 0, iTerm2 OSC 1337, Sixel)
                    if (hasInlineImages) {
                        for (img in slice.images) {
                            if (img.zIndex >= 0) drawInlineImage(img)
                        }
                    }

                    // Pass 4: Crisp Live Cursor Block (when visible in camera viewport)
                    if (slice.cursorVisible &&
                        slice.cursorVirtualRow >= slice.firstVirtualRow &&
                        slice.cursorVirtualRow < slice.firstVirtualRow + slice.lines.size
                    ) {
                        val relRow = slice.cursorVirtualRow - slice.firstVirtualRow
                        val cx = padHPx + slice.cursorCol * cellW - curCamX
                        val cy = padVPx + subPixelY + relRow * cellH
                        nc.drawRect(cx, cy + 1f, cx + cellW, cy + cellH - 1f, cursorPaint)
                    }

                    nc.restore()
                }

                // Auto-fading ultra-thin 2.5dp 2D Viewport Edge Indicators (visible only while panning/zooming)
                if (indAlpha > 0.02f) {
                    val thumbColor = c.accent.copy(alpha = 0.55f * indAlpha)
                    val contentW = cols * cellW
                    if (!terminal.fitPhoneMode && contentW > drawW + 2f) {
                        val trackW = size.width - 28f
                        val ratioW = (drawW / contentW).coerceIn(0.10f, 1f)
                        val thumbW = trackW * ratioW
                        val fracX = (curCamX / (contentW - drawW)).coerceIn(0f, 1f)
                        val left = 14f + (trackW - thumbW) * fracX
                        drawRoundRect(
                            color = thumbColor,
                            topLeft = Offset(left, size.height - 9f),
                            size = Size(thumbW, 4.5f),
                            cornerRadius = CornerRadius(3f, 3f),
                        )
                    }
                    if (totalContentH > drawH + 2f) {
                        val trackH = size.height - 28f
                        val ratioH = (drawH / totalContentH).coerceIn(0.08f, 1f)
                        val thumbH = trackH * ratioH
                        val fracY = (topVirtualY / (totalContentH - drawH)).coerceIn(0f, 1f)
                        val top = 14f + (trackH - thumbH) * fracY
                        drawRoundRect(
                            color = thumbColor,
                            topLeft = Offset(size.width - 9f, top),
                            size = Size(4.5f, thumbH),
                            cornerRadius = CornerRadius(3f, 3f),
                        )
                    }
                }
            }

            // Connecting / Silent Replay Sync / Error Status Pill
            if (terminal.isConnecting || terminal.isSyncingReplay || !terminal.errorMessage.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 10.dp)
                        .clip(CircleShape)
                        .background(c.popover.copy(alpha = 0.94f))
                        .border(0.8.dp, c.border, CircleShape)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    if (terminal.isConnecting || terminal.isSyncingReplay) {
                        CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.6.dp, color = c.accent)
                        Text(
                            text = terminal.errorMessage?.takeIf { it.isNotBlank() }
                                ?: if (terminal.isSyncingReplay && terminal.isConnected) "正在同步最新画面…" else "正在连接终端流…",
                            color = c.foreground,
                            fontSize = 11.5.sp,
                        )
                    } else {
                        Text(terminal.errorMessage.orEmpty(), color = c.blocked, fontSize = 11.5.sp)
                    }
                }
            } else {
                // On-demand deeper history pill when user reaches top of scrollback
                androidx.compose.animation.AnimatedVisibility(
                    visible = showLoadMoreHistoryTop,
                    enter = fadeIn(tween(140)),
                    exit = fadeOut(tween(120)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 10.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(c.popover.copy(alpha = 0.94f))
                            .border(0.8.dp, c.accent.copy(alpha = 0.42f), CircleShape)
                            .clickable { onLoadMoreHistory() }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = "加载更早历史",
                            tint = c.accent,
                            modifier = Modifier.size(13.5.dp),
                        )
                        Text(
                            text = "加载更早历史",
                            color = c.accent,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }

            // Quiet bottom-right floating pills: Scroll-to-Bottom & Restore Input Dock
            Row(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AnimatedVisibility(
                    visible = showJumpBottom,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(c.accent)
                            .clickable {
                                scope.launch { scrollFromBottomPx.animateTo(0f, spring(stiffness = 420f)) }
                            }
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                    ) {
                        Text("到底部 ↓", color = c.accentForeground, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                if (!inputDockVisible) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(c.popover.copy(alpha = 0.92f))
                            .border(0.8.dp, c.border, CircleShape)
                            .clickable { inputDockVisible = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.Keyboard, contentDescription = "展开输入栏", tint = c.foreground, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }

        // 3. Minimal Everyday Shortcut Bar + Spacious Hero Multi-Line Input Composer
        AnimatedVisibility(visible = inputDockVisible) {
            fun fireSpecial(key: SpecialKey, closeDpad: Boolean = true) {
                if (closeDpad && dpadOpen) dpadOpen = false
                scope.launch { scrollFromBottomPx.snapTo(0f) }
                onSendSpecialKey(key)
            }

            fun submitHeroInput() {
                if (dpadOpen) dpadOpen = false
                val payload = inputText
                inputText = ""
                scope.launch {
                    scrollFromBottomPx.snapTo(0f)
                    if (payload.isNotEmpty()) {
                        onSendText(payload, false)
                        if (payload.length > 1) delay(40L)
                    }
                    onSendSpecialKey(SpecialKey.ENTER)
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(c.chrome),
            ) {
                HorizontalDivider(thickness = 0.6.dp, color = c.border)

                // Compact live image upload progress strip with instant cancel
                val upload = terminal.imageUpload
                androidx.compose.animation.AnimatedVisibility(visible = upload != null) {
                    upload?.let { u ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(c.surface.copy(alpha = 0.72f))
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Image,
                                    contentDescription = null,
                                    tint = c.accent,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = buildString {
                                        append(u.stageLabel)
                                        if (u.fileName.isNotBlank()) {
                                            append(" ")
                                            append(u.fileName)
                                        }
                                        if (u.sizeBytes > 0L) {
                                            append(" (")
                                            append(TerminalImageSender.formatCompactBytes(u.sizeBytes))
                                            append(")")
                                        }
                                    },
                                    color = c.foreground,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (u.progress != null) {
                                    Text(
                                        text = "${(u.progress * 100f).roundToInt()}%",
                                        color = c.accent,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                                Text(
                                    text = "取消",
                                    color = c.blocked,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { onCancelImageUpload() }
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                            if (u.progress != null) {
                                LinearProgressIndicator(
                                    progress = { u.progress.coerceIn(0f, 1f) },
                                    color = c.accent,
                                    trackColor = c.border,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(2.5.dp)
                                        .clip(CircleShape),
                                )
                            } else {
                                LinearProgressIndicator(
                                    color = c.accent,
                                    trackColor = c.border,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(2.5.dp)
                                        .clip(CircleShape),
                                )
                            }
                        }
                    }
                }

                // Minimalist everyday bar: Esc | [Tab · ⇧Tab] | ^C | 图片  <-->  Tap-to-Open 4-Way D-Pad
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, top = 7.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ExtraKeyCap("Esc") { fireSpecial(SpecialKey.ESC) }
                    PairedTabKeyCap(
                        onTab = { fireSpecial(SpecialKey.TAB) },
                        onShiftTab = { fireSpecial(SpecialKey.SHIFT_TAB) },
                    )
                    ExtraKeyCap("^C", danger = true) { fireSpecial(SpecialKey.CTRL_C) }
                    val canPickImage = terminal.isConnected && terminal.imageUpload == null
                    Row(
                        modifier = Modifier
                            .height(31.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (terminal.imageUpload != null) c.accent.copy(alpha = 0.14f) else c.surface)
                            .border(
                                0.7.dp,
                                if (terminal.imageUpload != null) c.accent.copy(alpha = 0.45f) else c.border,
                                RoundedCornerShape(9.dp),
                            )
                            .clickable(enabled = canPickImage) {
                                if (dpadOpen) dpadOpen = false
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            }
                            .padding(horizontal = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (terminal.imageUpload != null) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                strokeWidth = 1.6.dp,
                                color = c.accent,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Image,
                                contentDescription = "发送图片",
                                tint = if (canPickImage) c.foreground.copy(alpha = 0.88f) else c.dim,
                                modifier = Modifier.size(14.5.dp),
                            )
                        }
                        Text(
                            text = if (terminal.imageUpload != null) "上传中" else "图片",
                            color = when {
                                terminal.imageUpload != null -> c.accent
                                canPickImage -> c.foreground.copy(alpha = 0.88f)
                                else -> c.dim
                            },
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    DirectionalPadPopoverKey(
                        expanded = dpadOpen,
                        onToggle = { dpadOpen = !dpadOpen },
                        onDismiss = { dpadOpen = false },
                        onDirection = { dir -> fireSpecial(dir, closeDpad = false) },
                    )
                }

                // Hero Spacious Auto-Growing Composer + Bottom-Anchored Primary Send/Enter Action
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 52.dp, max = 148.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (c.isDark) c.surface else c.background)
                            .border(
                                width = 0.9.dp,
                                color = if (inputText.isNotEmpty()) c.accent.copy(alpha = 0.55f) else c.border,
                                shape = RoundedCornerShape(16.dp),
                            )
                            .padding(horizontal = 14.dp, vertical = 13.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (inputText.isEmpty()) {
                            Text(
                                text = "输入指令或对话内容…",
                                color = c.dim,
                                fontSize = 15.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = inputText,
                            onValueChange = {
                                if (dpadOpen) dpadOpen = false
                                inputText = it
                            },
                            singleLine = false,
                            maxLines = 5,
                            textStyle = TextStyle(
                                color = c.foreground,
                                fontSize = 15.sp,
                                lineHeight = 22.sp,
                            ),
                            cursorBrush = SolidColor(c.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(15.dp))
                            .background(if (inputText.isNotEmpty()) c.accent else c.surface)
                            .border(
                                width = 0.8.dp,
                                color = if (inputText.isNotEmpty()) c.accent else c.border,
                                shape = RoundedCornerShape(15.dp),
                            )
                            .clickable { submitHeroInput() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (inputText.isNotEmpty()) Icons.AutoMirrored.Rounded.Send else Icons.AutoMirrored.Rounded.KeyboardReturn,
                            contentDescription = if (inputText.isNotEmpty()) "发送到终端" else "发送回车",
                            tint = if (inputText.isNotEmpty()) c.accentForeground else c.foreground,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }

    // Zero-overhead Apple Smoked-Glass Smart Copy Overlay (triggered on stationary long-press or overflow menu)
    AnimatedVisibility(
        visible = copyOverlayPayload != null,
        enter = fadeIn(tween(150)),
        exit = fadeOut(tween(120)),
    ) {
        copyOverlayPayload?.let { (snap, doc) ->
            TerminalSmartCopyOverlay(
                snapshot = snap,
                precomputedDoc = doc,
                vtPalette = vtPalette,
                onDismiss = { copyOverlayPayload = null },
                onShowToast = onShowToast,
            )
        }
    }

    // Full-Screen Zoomable Inline Image Lightbox (Tap any rendered Kitty / iTerm2 / Sixel image)
    androidx.compose.animation.AnimatedVisibility(
        visible = inspectedImageAsset != null,
        enter = fadeIn(tween(150)) + scaleIn(tween(170), initialScale = 0.96f),
        exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.96f),
    ) {
        inspectedImageAsset?.let { asset ->
            TerminalImageLightbox(
                asset = asset,
                imageCache = imageCache,
                onDismiss = { inspectedImageAsset = null },
                onShowToast = onShowToast,
            )
        }
    }

    androidx.compose.animation.AnimatedVisibility(
        visible = timelineOpen,
        enter = fadeIn(tween(160)),
        exit = fadeOut(tween(120)),
    ) {
        TerminalTimelineOverlay(
            terminalTitle = terminal.title,
            targetStatus = terminal.statusWord ?: "idle",
            timeline = timelineState,
            hasAiModel = hasAiModel,
            onClose = { timelineOpen = false },
            onRefresh = onRefreshTimeline,
            onPinSession = onPinTimelineSession,
            onShowToast = onShowToast,
        )
    }
    }

    // Apple Liquid Glass safety confirmation dialog for Kill Process
    if (confirmKillOpen) {
        AppleGlassDialog(onDismissRequest = { confirmKillOpen = false }) {
            Text("确认结束进程？", color = c.blocked, fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold)
            Text(
                text = "将向远端终端 ${terminal.title} (${terminal.address}) 发送终止信号，正在运行的任务会立即停止。",
                color = c.muted,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
            Spacer(Modifier.height(2.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .clip(CircleShape)
                        .background(c.surface)
                        .border(0.75.dp, c.border, CircleShape)
                        .clickable { confirmKillOpen = false },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("取消", color = c.muted, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                }
                Box(
                    modifier = Modifier
                        .weight(1.2f)
                        .height(40.dp)
                        .clip(CircleShape)
                        .background(c.blocked)
                        .clickable {
                            confirmKillOpen = false
                            onKill()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("确认结束", color = Color.White, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun ModeSegmentChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Box(
        modifier = modifier
            .clip(CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) c.foreground else c.dim,
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
private fun ExtraKeyCap(
    label: String,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val haptic = LocalHapticFeedback.current
    val bg = if (danger) c.blocked.copy(alpha = 0.13f) else c.surface
    val fg = if (danger) c.blocked else c.foreground.copy(alpha = 0.90f)
    Box(
        modifier = Modifier
            .height(31.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(bg)
            .border(0.7.dp, if (danger) c.blocked.copy(alpha = 0.28f) else c.border, RoundedCornerShape(9.dp))
            .clickable {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
        )
    }
}

/**
 * Unified Apple-style paired twin keycap `[ Tab | ⇧Tab ]` for 1-tap autocomplete & agent mode cycling.
 */
@Composable
private fun PairedTabKeyCap(
    onTab: () -> Unit,
    onShiftTab: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .height(31.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(c.surface)
            .border(0.7.dp, c.border, RoundedCornerShape(9.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onTab()
                }
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Tab",
                color = c.foreground.copy(alpha = 0.90f),
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            )
        }
        Box(
            modifier = Modifier
                .width(0.7.dp)
                .height(15.dp)
                .background(c.border),
        )
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onShiftTab()
                }
                .padding(horizontal = 9.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "⇧Tab",
                color = c.muted,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

/**
 * Single compact 4-way trigger button that pops open an Apple Liquid Glass cross D-Pad
 * directly above it (non-focusable so the soft keyboard never collapses):
 * - Tap the keycap once -> displays four large, unmistakable ↑ ↓ ← → buttons
 * - Supports rapid multi-taps AND hold-to-repeat on each arrow button
 * - Dismisses via center `×`, re-tapping the trigger, typing, or touching the terminal canvas
 */
@Composable
private fun DirectionalPadPopoverKey(
    expanded: Boolean,
    onToggle: () -> Unit,
    onDismiss: () -> Unit,
    onDirection: (SpecialKey) -> Unit,
) {
    val c = LocalAnywhereColors.current
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val popupOffsetY = with(density) { (-162).dp.toPx().roundToInt() }

    val glassFill = remember(c.isDark) {
        if (c.isDark) {
            Brush.verticalGradient(listOf(Color(0xF5252B36), Color(0xF8151921)))
        } else {
            Brush.verticalGradient(listOf(Color(0xFCFFFFFF), Color(0xF6F1EDE6)))
        }
    }
    val glassRim = remember(c.isDark) {
        if (c.isDark) {
            Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.24f), Color.White.copy(alpha = 0.05f)))
        } else {
            Brush.verticalGradient(listOf(Color.White, Color.Black.copy(alpha = 0.11f)))
        }
    }

    Box {
        // Compact 4-way trigger keycap on the minimal shortcut row
        Box(
            modifier = Modifier
                .width(56.dp)
                .height(31.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(if (expanded) c.accent.copy(alpha = 0.16f) else c.surface)
                .border(
                    width = 0.8.dp,
                    color = if (expanded) c.accent.copy(alpha = 0.65f) else c.border,
                    shape = RoundedCornerShape(9.dp),
                )
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggle()
                },
            contentAlignment = Alignment.Center,
        ) {
            val ink = if (expanded) c.accent else c.muted.copy(alpha = 0.86f)
            val centerDot = if (expanded) c.accent.copy(alpha = 0.7f) else c.dim.copy(alpha = 0.45f)

            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = size.width * 0.5f
                val cy = size.height * 0.5f
                val sw = 1.55.dp.toPx()
                val arm = 3.1.dp.toPx()
                val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

                drawCircle(color = centerDot, radius = 1.5.dp.toPx(), center = Offset(cx, cy))

                val upY = cy - 7.8.dp.toPx()
                drawPath(
                    path = Path().apply {
                        moveTo(cx - arm, upY + arm * 0.72f)
                        lineTo(cx, upY)
                        lineTo(cx + arm, upY + arm * 0.72f)
                    },
                    color = ink,
                    style = stroke,
                )

                val downY = cy + 7.8.dp.toPx()
                drawPath(
                    path = Path().apply {
                        moveTo(cx - arm, downY - arm * 0.72f)
                        lineTo(cx, downY)
                        lineTo(cx + arm, downY - arm * 0.72f)
                    },
                    color = ink,
                    style = stroke,
                )

                val leftX = cx - 14.dp.toPx()
                drawPath(
                    path = Path().apply {
                        moveTo(leftX + arm * 0.72f, cy - arm)
                        lineTo(leftX, cy)
                        lineTo(leftX + arm * 0.72f, cy + arm)
                    },
                    color = ink,
                    style = stroke,
                )

                val rightX = cx + 14.dp.toPx()
                drawPath(
                    path = Path().apply {
                        moveTo(rightX - arm * 0.72f, cy - arm)
                        lineTo(rightX, cy)
                        lineTo(rightX - arm * 0.72f, cy + arm)
                    },
                    color = ink,
                    style = stroke,
                )
            }
        }

        // Apple Liquid Glass 4-Way Cross D-Pad Popover (focusable = false -> keeps IME open!)
        if (expanded) {
            Popup(
                alignment = Alignment.TopEnd,
                offset = IntOffset(0, popupOffsetY),
                onDismissRequest = onDismiss,
                properties = PopupProperties(focusable = false),
            ) {
                AnimatedVisibility(
                    visible = true,
                    enter = fadeIn(tween(110)) + scaleIn(spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 560f), initialScale = 0.90f),
                    exit = fadeOut(tween(80)) + scaleOut(tween(80), targetScale = 0.92f),
                ) {
                    val shape = RoundedCornerShape(22.dp)
                    Column(
                        modifier = Modifier
                            .shadow(
                                elevation = 18.dp,
                                shape = shape,
                                ambientColor = Color.Black.copy(alpha = if (c.isDark) 0.72f else 0.16f),
                                spotColor = Color.Black.copy(alpha = if (c.isDark) 0.85f else 0.22f),
                            )
                            .clip(shape)
                            .background(glassFill)
                            .border(0.9.dp, glassRim, shape)
                            .padding(9.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        // Top: UP
                        DpadArrowButton(
                            icon = Icons.Rounded.KeyboardArrowUp,
                            description = "上",
                            onTrigger = { onDirection(SpecialKey.UP) },
                        )

                        // Middle: LEFT · CLOSE · RIGHT
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DpadArrowButton(
                                icon = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                                description = "左",
                                onTrigger = { onDirection(SpecialKey.LEFT) },
                            )
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(c.foreground.copy(alpha = if (c.isDark) 0.06f else 0.05f))
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onDismiss()
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "收起方向键",
                                    tint = c.dim,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            DpadArrowButton(
                                icon = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                description = "右",
                                onTrigger = { onDirection(SpecialKey.RIGHT) },
                            )
                        }

                        // Bottom: DOWN
                        DpadArrowButton(
                            icon = Icons.Rounded.KeyboardArrowDown,
                            description = "下",
                            onTrigger = { onDirection(SpecialKey.DOWN) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Large, tactile arrow keycap inside the D-Pad popover supporting instant tap & hold-to-repeat.
 */
@Composable
private fun DpadArrowButton(
    icon: ImageVector,
    description: String,
    onTrigger: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .width(48.dp)
            .height(42.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(
                if (pressed) {
                    c.accent.copy(alpha = if (c.isDark) 0.26f else 0.18f)
                } else {
                    c.foreground.copy(alpha = if (c.isDark) 0.08f else 0.06f)
                },
            )
            .border(
                width = 0.75.dp,
                color = if (pressed) c.accent.copy(alpha = 0.65f) else c.foreground.copy(alpha = if (c.isDark) 0.10f else 0.08f),
                shape = RoundedCornerShape(13.dp),
            )
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    pressed = true
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onTrigger()
                    val repeatJob = scope.launch {
                        delay(330L)
                        while (true) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onTrigger()
                            delay(105L)
                        }
                    }
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val change = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                        }
                    } finally {
                        repeatJob.cancel()
                        pressed = false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = if (pressed) c.accent else c.foreground,
            modifier = Modifier.size(24.dp),
        )
    }
}

private fun applyPaintStyle(paint: Paint, tf: Typeface, fgArgb: Int, attr: Int) {
    if (paint.typeface !== tf) paint.typeface = tf
    paint.color = fgArgb
    paint.alpha = if ((attr and CellAttr.DIM) != 0) 155 else 255
    paint.isUnderlineText = (attr and CellAttr.UNDERLINE) != 0
    paint.isStrikeThruText = (attr and CellAttr.STRIKE) != 0
}
