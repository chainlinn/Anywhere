package dev.anywhere.app.ui.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.anywhere.app.ui.theme.AnywherePalette
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.app.ui.theme.mixColor
import dev.anywhere.core.vt.CellAttr
import dev.anywhere.core.vt.TerminalPalette
import dev.anywhere.core.vt.VtLogicalTextSnapshot
import dev.anywhere.core.vt.VtStyledRun

/**
 * Pure-Kotlin smart entity extractor for 1-tap copying from terminal snapshots.
 */
object TerminalCopyExtractor {
    private val URL_REGEX = Regex("https?://[A-Za-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+")
    private val TRAILING_URL_PUNCT = setOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '>', '"', '\'')
    private val UNIX_PATH_REGEX = Regex("(?<![A-Za-z0-9_:])((?:/[A-Za-z0-9._-]+){2,}|~/[A-Za-z0-9._/-]+|\\./[A-Za-z0-9._/-]+)")

    /**
     * Trims outer whitespace and strips symmetric Unicode box-drawing borders (`│ ... │`)
     * without ever touching real ASCII shell pipes (`|`).
     */
    fun cleanLogicalLine(raw: String): String {
        var s = raw.trim()
        if (s.startsWith('│') && s.endsWith('│') && s.length >= 2) {
            s = s.substring(1, s.length - 1).trim()
        } else if (s.startsWith('│')) {
            s = s.substring(1).trimStart()
        }
        return s
    }

    fun extractUrls(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val seen = LinkedHashSet<String>()
        for (m in URL_REGEX.findAll(text)) {
            var u = m.value
            while (u.isNotEmpty() && u.last() in TRAILING_URL_PUNCT) {
                // Keep balanced closing parens in Wikipedia/Markdown-like URLs
                if (u.last() == ')' && u.count { it == '(' } >= u.count { it == ')' }) break
                u = u.dropLast(1)
            }
            if (u.length > 10) seen.add(u)
        }
        return seen.toList()
    }

    fun extractFirstPath(line: String): String? {
        if (line.isBlank()) return null
        // Mask URLs first so we don't match the path segment of an https:// URL
        val withoutUrls = URL_REGEX.replace(line, " ")
        val match = UNIX_PATH_REGEX.find(withoutUrls) ?: return null
        val path = match.groupValues[1].trimEnd('.', ',', ';', ':', ')', ']', '}')
        return path.takeIf { it.length >= 3 }
    }
}

/**
 * Apple Smoked-Glass Editorial Copy Overlay (`< 2ms` local render, 100% verbatim fidelity):
 * - Preserves full ANSI 24-bit colors, bold/dim/italic/underline, and OSC 8 hidden hyperlinks
 * - Editorial ("精排") mode reflows hanging-indent Agent prose into crisp sans-serif typography,
 *   wraps code/diff snippets in elevated copyable cards, and softens decorative TUI box chrome
 * - Instant spring-animated toggle to Raw ("原文") ANSI monospace mode for strict tables/logs
 * - Bottom thumb-zone floating Liquid-Glass action dock for 1-tap paragraph, line, link & path copy
 */
@Composable
fun TerminalSmartCopyOverlay(
    snapshot: VtLogicalTextSnapshot,
    precomputedDoc: EditorialDocument? = null,
    vtPalette: TerminalPalette = TerminalPalette.Obsidian,
    onDismiss: () -> Unit,
    onShowToast: (String) -> Unit,
) {
    val c = LocalAnywhereColors.current
    val context = LocalContext.current
    val editorialScroll = rememberScrollState()
    val rawScroll = rememberScrollState()
    var editorialMode by remember(snapshot) { mutableStateOf(true) }

    BackHandler(onBack = onDismiss)

    val doc = remember(snapshot, precomputedDoc) {
        precomputedDoc ?: TerminalEditorialFormatter.format(snapshot)
    }
    val primaryLink = doc.detectedLinks.firstOrNull()
    val focusedBlock = doc.blocks.getOrNull(doc.focusedBlockIndex)
    val isCodeFocus = focusedBlock is EditorialBlock.CodeBlock
    val hasDistinctParagraph = doc.focusedParagraphText.isNotEmpty() &&
        doc.focusedParagraphText != doc.focusedLineText

    val focusTint = c.accent.copy(alpha = if (c.isDark) 0.10f else 0.08f)
    val rawFocusBg = c.accent.copy(alpha = if (c.isDark) 0.16f else 0.12f)
    val linkBlue = if (c.isDark) Color(0xFF8AB4F8) else Color(0xFF1A6FB5)

    var viewportHeightPx by remember { mutableIntStateOf(0) }
    var focusedBlockTopPx by remember(snapshot) { mutableStateOf<Float?>(null) }
    var rawFocusTopPx by remember(snapshot) { mutableStateOf<Float?>(null) }
    var scrolledEditorial by remember(snapshot) { mutableStateOf(false) }
    var scrolledRaw by remember(snapshot) { mutableStateOf(false) }

    LaunchedEffect(editorialMode, focusedBlockTopPx, viewportHeightPx) {
        if (editorialMode && !scrolledEditorial && viewportHeightPx > 0) {
            val topPx = focusedBlockTopPx ?: return@LaunchedEffect
            scrolledEditorial = true
            val target = (topPx - viewportHeightPx * 0.26f).toInt().coerceAtLeast(0)
            editorialScroll.scrollTo(target)
        }
    }

    LaunchedEffect(editorialMode, rawFocusTopPx, viewportHeightPx) {
        if (!editorialMode && !scrolledRaw && viewportHeightPx > 0) {
            val topPx = rawFocusTopPx ?: return@LaunchedEffect
            scrolledRaw = true
            val target = (topPx - viewportHeightPx * 0.30f).toInt().coerceAtLeast(0)
            rawScroll.scrollTo(target)
        }
    }

    fun copyAndClose(label: String, text: String, toast: String) {
        if (text.isEmpty()) return
        val safeText = if (text.length > MAX_CLIPBOARD_CHARS) text.take(MAX_CLIPBOARD_CHARS) else text
        val ok = runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(label, safeText))
        }.isSuccess
        onShowToast(if (ok) toast else "文本过长，无法写入剪贴板")
        onDismiss()
    }

    fun openUrl(url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure {
            onShowToast("无法打开链接")
        }
        onDismiss()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background.copy(alpha = if (c.isDark) 0.95f else 0.97f))
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 1. Ultra-Clean Apple Top Header: Title + [精排 | 原文] Spring Pill + Frosted Close Circle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 14.dp, top = 11.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "自由选字",
                    color = c.foreground,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp,
                    modifier = Modifier.weight(1f),
                )

                // Apple Spring-Sliding Mode Switch: [ 精排 | 原文 ]
                CopyViewModePill(
                    editorialMode = editorialMode,
                    onSelectEditorial = { editorialMode = it },
                )

                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(c.surface)
                        .border(0.75.dp, c.border, CircleShape)
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭",
                        tint = c.muted,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            HorizontalDivider(thickness = 0.6.dp, color = c.border.copy(alpha = 0.75f))

            // 2. Hero Editorial / Raw Native Selection Canvas
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onSizeChanged { viewportHeightPx = it.height },
            ) {
                if (editorialMode) {
                    SelectionContainer(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(editorialScroll),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 108.dp),
                            verticalArrangement = Arrangement.spacedBy(11.dp),
                        ) {
                            if (snapshot.wasTruncated) {
                                DisableSelection {
                                    Text(
                                        text = "内容较长 · 已聚焦长按位置附近区域",
                                        color = c.dim,
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(bottom = 2.dp),
                                    )
                                }
                            }
                            if (doc.blocks.isEmpty()) {
                                Text(
                                    text = "(当前屏幕无文本)",
                                    color = c.dim,
                                    fontSize = 14.5.sp,
                                    fontFamily = FontFamily.SansSerif,
                                )
                            } else {
                                doc.blocks.forEachIndexed { idx, block ->
                                    val isFocused = idx == doc.focusedBlockIndex
                                    val anchorMod = if (isFocused) {
                                        Modifier.onGloballyPositioned { coords ->
                                            if (focusedBlockTopPx == null) {
                                                focusedBlockTopPx = coords.positionInParent().y
                                            }
                                        }
                                    } else {
                                        Modifier
                                    }

                                    when (block) {
                                        is EditorialBlock.Divider -> {
                                            DisableSelection {
                                                HorizontalDivider(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(vertical = 3.dp),
                                                    thickness = 0.6.dp,
                                                    color = c.border.copy(alpha = 0.85f),
                                                )
                                            }
                                        }

                                        is EditorialBlock.Prompt -> {
                                            EditorialPromptCard(
                                                block = block,
                                                focused = isFocused,
                                                vtPalette = vtPalette,
                                                palette = c,
                                                linkColor = linkBlue,
                                                modifier = anchorMod,
                                            )
                                        }

                                        is EditorialBlock.CodeBlock -> {
                                            EditorialCodeCard(
                                                block = block,
                                                focused = isFocused,
                                                vtPalette = vtPalette,
                                                palette = c,
                                                linkColor = linkBlue,
                                                onCopyBlock = {
                                                    copyAndClose("Terminal Code", block.text, "已复制${block.kind.label}")
                                                },
                                                modifier = anchorMod,
                                            )
                                        }

                                        is EditorialBlock.Prose -> {
                                            EditorialProseBlock(
                                                block = block,
                                                focused = isFocused,
                                                focusTint = focusTint,
                                                vtPalette = vtPalette,
                                                palette = c,
                                                linkColor = linkBlue,
                                                modifier = anchorMod,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    RawTerminalSelectionContent(
                        snapshot = snapshot,
                        vtPalette = vtPalette,
                        palette = c,
                        rawFocusBg = rawFocusBg,
                        linkColor = linkBlue,
                        scrollState = rawScroll,
                        onFocusTopResolved = { y ->
                            if (rawFocusTopPx == null) rawFocusTopPx = y
                        },
                    )
                }
            }
        }

        // 3. Soft Bottom Gradient Scrim so scrolled text dissolves gently beneath the floating glass dock
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(84.dp)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            c.background.copy(alpha = if (c.isDark) 0.90f else 0.92f),
                        ),
                    ),
                ),
        )

        // 4. Floating Thumb-Zone Liquid-Glass Action Dock
        val dockBg = if (c.isDark) Color(0xFF1A1D26).copy(alpha = 0.94f) else c.popover.copy(alpha = 0.97f)
        val dockBorder = if (c.isDark) Color.White.copy(alpha = 0.11f) else Color.Black.copy(alpha = 0.08f)

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 12.dp, vertical = 12.dp)
                .shadow(
                    elevation = if (c.isDark) 18.dp else 10.dp,
                    shape = RoundedCornerShape(22.dp),
                    ambientColor = Color.Black.copy(alpha = 0.35f),
                    spotColor = Color.Black.copy(alpha = 0.40f),
                )
                .clip(RoundedCornerShape(22.dp))
                .background(dockBg)
                .border(0.85.dp, dockBorder, RoundedCornerShape(22.dp)),
        ) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasDistinctParagraph) {
                    item(key = "copy-block") {
                        FloatingCopyPill(
                            icon = Icons.AutoMirrored.Rounded.Notes,
                            label = if (isCodeFocus) "复制代码块" else "复制该段",
                            accent = true,
                            onClick = {
                                copyAndClose(
                                    label = "Terminal Block",
                                    text = doc.focusedParagraphText,
                                    toast = if (isCodeFocus) "已复制代码块" else "已复制该段",
                                )
                            },
                        )
                    }
                }

                if (doc.focusedLineText.isNotEmpty()) {
                    item(key = "copy-line") {
                        FloatingCopyPill(
                            icon = Icons.Rounded.ContentCopy,
                            label = "复制该行",
                            accent = !hasDistinctParagraph,
                            onClick = { copyAndClose("Terminal Line", doc.focusedLineText, "已复制该行") },
                        )
                    }
                }

                if (primaryLink != null) {
                    item(key = "open-link") {
                        val openLabel = if (primaryLink.isOsc8 && primaryLink.label.isNotBlank()) {
                            "打开 · ${primaryLink.label}"
                        } else {
                            "打开链接"
                        }
                        FloatingCopyPill(
                            icon = Icons.AutoMirrored.Rounded.OpenInNew,
                            label = openLabel,
                            accent = false,
                            tinted = linkBlue,
                            onClick = { openUrl(primaryLink.url) },
                        )
                    }
                    item(key = "copy-link") {
                        FloatingCopyPill(
                            icon = Icons.Rounded.Link,
                            label = "复制链接",
                            accent = false,
                            onClick = { copyAndClose("Terminal URL", primaryLink.url, "已复制链接") },
                        )
                    }
                }

                if (doc.focusedPath != null) {
                    item(key = "copy-path") {
                        FloatingCopyPill(
                            icon = Icons.Rounded.FolderOpen,
                            label = "复制路径",
                            accent = false,
                            onClick = { copyAndClose("File Path", doc.focusedPath, "已复制路径") },
                        )
                    }
                }

                if (doc.visibleScreenText.isNotBlank()) {
                    item(key = "copy-screen") {
                        FloatingCopyPill(
                            icon = Icons.Rounded.SelectAll,
                            label = "复制整屏",
                            accent = false,
                            onClick = { copyAndClose("Terminal Screen", doc.visibleScreenText, "已复制当前屏幕") },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EditorialProseBlock(
    block: EditorialBlock.Prose,
    focused: Boolean,
    focusTint: Color,
    vtPalette: TerminalPalette,
    palette: AnywherePalette,
    linkColor: Color,
    modifier: Modifier = Modifier,
) {
    val styled = remember(block, vtPalette, palette, linkColor) {
        buildAnnotatedString {
            append(block.text)
            // Subtly tint a leading bullet symbol (`●`, `•`, etc.) if it has default foreground
            if (block.isBullet && block.text.isNotEmpty()) {
                val firstRun = block.runs.firstOrNull()
                if (firstRun == null || firstRun.startChar > 0 || firstRun.fg == TerminalPalette.COLOR_DEFAULT) {
                    addStyle(SpanStyle(color = palette.accent), 0, 1)
                }
            }
            applyVtRuns(
                builder = this,
                baseOffset = 0,
                text = block.text,
                runs = block.runs,
                vtPalette = vtPalette,
                palette = palette,
                linkColor = linkColor,
                inlineCodeMono = true,
            )
            stylePlainUrls(this, block.text, block.runs, linkColor)
        }
    }

    val containerMod = if (focused) {
        val accentBar = palette.accent
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(focusTint)
            .drawBehind {
                drawRoundRect(
                    color = accentBar.copy(alpha = 0.85f),
                    topLeft = Offset(0f, 6.dp.toPx()),
                    size = Size(2.5.dp.toPx(), (size.height - 12.dp.toPx()).coerceAtLeast(8f)),
                    cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                )
            }
            .padding(start = 12.dp, end = 10.dp, top = 8.dp, bottom = 8.dp)
    } else {
        modifier
            .fillMaxWidth()
            .padding(top = if (block.isHeading) 4.dp else 0.dp)
    }

    Box(modifier = containerMod) {
        Text(
            text = styled,
            color = palette.foreground,
            fontFamily = FontFamily.SansSerif,
            fontSize = if (block.isHeading) 17.sp else 15.5.sp,
            fontWeight = if (block.isHeading) FontWeight.SemiBold else FontWeight.Normal,
            lineHeight = if (block.isHeading) 25.sp else 25.5.sp,
            letterSpacing = if (block.isHeading) (-0.25).sp else 0.1.sp,
        )
    }
}

@Composable
private fun EditorialPromptCard(
    block: EditorialBlock.Prompt,
    focused: Boolean,
    vtPalette: TerminalPalette,
    palette: AnywherePalette,
    linkColor: Color,
    modifier: Modifier = Modifier,
) {
    val styled = remember(block, vtPalette, palette, linkColor) {
        buildAnnotatedString {
            append(block.text)
            if (block.text.isNotEmpty()) {
                addStyle(SpanStyle(color = palette.accent, fontWeight = FontWeight.SemiBold), 0, 1)
            }
            applyVtRuns(
                builder = this,
                baseOffset = 0,
                text = block.text,
                runs = block.runs,
                vtPalette = vtPalette,
                palette = palette,
                linkColor = linkColor,
                inlineCodeMono = false,
            )
        }
    }
    val hasCjk = remember(block.text) { block.text.any { it.code in 0x4E00..0x9FFF } }
    val bg = if (focused) {
        mixColor(palette.surface, palette.accent, 0.12f)
    } else {
        palette.surface.copy(alpha = if (palette.isDark) 0.78f else 0.90f)
    }
    val border = if (focused) palette.accent.copy(alpha = 0.42f) else palette.border.copy(alpha = 0.85f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(0.75.dp, border, RoundedCornerShape(12.dp))
            .padding(horizontal = 13.dp, vertical = 9.dp),
    ) {
        Text(
            text = styled,
            color = palette.foreground,
            fontFamily = if (hasCjk) FontFamily.SansSerif else FontFamily.Monospace,
            fontSize = if (hasCjk) 14.5.sp else 13.5.sp,
            lineHeight = 21.sp,
        )
    }
}

@Composable
private fun EditorialCodeCard(
    block: EditorialBlock.CodeBlock,
    focused: Boolean,
    vtPalette: TerminalPalette,
    palette: AnywherePalette,
    linkColor: Color,
    onCopyBlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val styled = remember(block, vtPalette, palette, linkColor) {
        buildAnnotatedString {
            append(block.text)
            applyVtRuns(
                builder = this,
                baseOffset = 0,
                text = block.text,
                runs = block.runs,
                vtPalette = vtPalette,
                palette = palette,
                linkColor = linkColor,
                inlineCodeMono = false,
            )
            stylePlainUrls(this, block.text, block.runs, linkColor)
        }
    }

    val cardBg = if (palette.isDark) Color(0xFF141720) else Color(0xFFF3EFE6)
    val headerBg = if (palette.isDark) Color(0xFF191D28) else Color(0xFFECE7DC)
    val cardBorder = if (focused) {
        palette.accent.copy(alpha = 0.55f)
    } else if (palette.isDark) {
        Color.White.copy(alpha = 0.08f)
    } else {
        palette.border
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(cardBg)
            .border(if (focused) 1.dp else 0.75.dp, cardBorder, RoundedCornerShape(14.dp)),
    ) {
        // Non-selectable micro header with language/type label & instant 1-tap card copy
        DisableSelection {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(headerBg)
                    .padding(start = 12.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = block.languageHint ?: block.kind.label,
                    color = palette.dim,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.weight(1f))
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { onCopyBlock() }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = "复制代码",
                        tint = palette.muted,
                        modifier = Modifier.size(12.dp),
                    )
                    Text(
                        text = "复制",
                        color = palette.muted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = palette.border.copy(alpha = 0.7f))
        }

        Text(
            text = styled,
            color = palette.foreground,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            lineHeight = 20.sp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun CopyViewModePill(
    editorialMode: Boolean,
    onSelectEditorial: (Boolean) -> Unit,
) {
    val c = LocalAnywhereColors.current
    Box(
        modifier = Modifier
            .width(88.dp)
            .height(30.dp)
            .clip(CircleShape)
            .background(c.surface)
            .border(0.75.dp, c.border, CircleShape)
            .padding(2.5.dp),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val segW = maxWidth / 2f
            val slideX by animateDpAsState(
                targetValue = if (editorialMode) 0.dp else segW,
                animationSpec = spring(dampingRatio = 0.84f, stiffness = 460f),
                label = "copy-mode-slide",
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
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .clickable { onSelectEditorial(true) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "精排",
                        color = if (editorialMode) c.foreground else c.dim,
                        fontSize = 11.5.sp,
                        fontWeight = if (editorialMode) FontWeight.SemiBold else FontWeight.Medium,
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .clickable { onSelectEditorial(false) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "原文",
                        color = if (!editorialMode) c.foreground else c.dim,
                        fontSize = 11.5.sp,
                        fontWeight = if (!editorialMode) FontWeight.SemiBold else FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun FloatingCopyPill(
    icon: ImageVector,
    label: String,
    accent: Boolean,
    tinted: Color? = null,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val bg = when {
        accent -> c.accent
        tinted != null -> tinted.copy(alpha = if (c.isDark) 0.16f else 0.11f)
        else -> if (c.isDark) Color.White.copy(alpha = 0.07f) else c.surface
    }
    val fg = when {
        accent -> c.accentForeground
        tinted != null -> tinted
        else -> c.foreground
    }
    val border = when {
        accent -> c.accent
        tinted != null -> tinted.copy(alpha = 0.30f)
        else -> if (c.isDark) Color.White.copy(alpha = 0.08f) else c.border
    }

    Row(
        modifier = Modifier
            .height(34.dp)
            .widthIn(max = 186.dp)
            .clip(CircleShape)
            .background(bg)
            .border(0.75.dp, border, CircleShape)
            .clickable { onClick() }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, contentDescription = label, tint = fg, modifier = Modifier.size(14.5.dp))
        Text(
            text = label,
            color = fg,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun applyVtRuns(
    builder: AnnotatedString.Builder,
    baseOffset: Int,
    text: String,
    runs: List<VtStyledRun>,
    vtPalette: TerminalPalette,
    palette: AnywherePalette,
    linkColor: Color,
    inlineCodeMono: Boolean,
) {
    if (runs.isEmpty() || text.isEmpty()) return
    for (run in runs) {
        val s = run.startChar.coerceIn(0, text.length)
        val e = run.endChar.coerceIn(s, text.length)
        if (e <= s) continue

        val inverse = (run.attrs and CellAttr.INVERSE) != 0
        val rawFg = if (inverse) run.bg else run.fg
        val rawBg = if (inverse) run.fg else run.bg
        val isLink = !run.hyperlinkUri.isNullOrBlank()
        val isDim = (run.attrs and CellAttr.DIM) != 0
        val isBold = (run.attrs and CellAttr.BOLD) != 0
        val isItalic = (run.attrs and CellAttr.ITALIC) != 0
        val isUnderline = (run.attrs and CellAttr.UNDERLINE) != 0
        val isStrike = (run.attrs and CellAttr.STRIKE) != 0

        var fgColor = when {
            rawFg != TerminalPalette.COLOR_DEFAULT -> Color(vtPalette.resolveColor(rawFg, isForeground = !inverse))
            isLink -> linkColor
            inverse -> Color(vtPalette.background)
            else -> Color.Unspecified
        }
        if (isDim) {
            val base = if (fgColor == Color.Unspecified) palette.foreground else fgColor
            fgColor = base.copy(alpha = 0.56f)
        }

        val hasExplicitBg = rawBg != TerminalPalette.COLOR_DEFAULT || inverse
        val bgColor = if (hasExplicitBg) {
            Color(vtPalette.resolveColor(rawBg, isForeground = inverse))
                .copy(alpha = if (inverse) 0.85f else 0.30f)
        } else {
            Color.Unspecified
        }

        val decoration = when {
            (isUnderline || isLink) && isStrike -> TextDecoration.combine(
                listOf(TextDecoration.Underline, TextDecoration.LineThrough),
            )
            isUnderline || isLink -> TextDecoration.Underline
            isStrike -> TextDecoration.LineThrough
            else -> null
        }

        val spanFontFamily = if (inlineCodeMono && hasExplicitBg && !inverse) FontFamily.Monospace else null
        val spanFontSize = if (inlineCodeMono && hasExplicitBg && !inverse) 13.5.sp else androidx.compose.ui.unit.TextUnit.Unspecified

        if (fgColor != Color.Unspecified ||
            bgColor != Color.Unspecified ||
            isBold ||
            isItalic ||
            decoration != null ||
            spanFontFamily != null
        ) {
            builder.addStyle(
                SpanStyle(
                    color = fgColor,
                    background = bgColor,
                    fontWeight = if (isBold) FontWeight.SemiBold else null,
                    fontStyle = if (isItalic) FontStyle.Italic else null,
                    textDecoration = decoration,
                    fontFamily = spanFontFamily,
                    fontSize = spanFontSize,
                ),
                baseOffset + s,
                baseOffset + e,
            )
        }
    }
}

private const val MAX_CLIPBOARD_CHARS = 180_000
private const val RAW_CHUNK_LINE_COUNT = 40

private data class RawTextChunk(
    val annotated: AnnotatedString,
    val containsFocus: Boolean,
)

@Composable
private fun RawTerminalSelectionContent(
    snapshot: VtLogicalTextSnapshot,
    vtPalette: TerminalPalette,
    palette: AnywherePalette,
    rawFocusBg: Color,
    linkColor: Color,
    scrollState: androidx.compose.foundation.ScrollState,
    onFocusTopResolved: (Float) -> Unit,
) {
    // Built lazily ONLY when the user toggles to "原文", and split into compact 40-line Text
    // siblings inside one SelectionContainer so cross-chunk OS selection works seamlessly
    // without ever building one giant StaticLayout.
    val chunks = remember(snapshot, vtPalette, palette, rawFocusBg, linkColor) {
        if (snapshot.lines.isEmpty()) {
            listOf(RawTextChunk(AnnotatedString("(当前屏幕无文本)"), containsFocus = false))
        } else {
            val out = ArrayList<RawTextChunk>((snapshot.lines.size / RAW_CHUNK_LINE_COUNT) + 1)
            var startIdx = 0
            while (startIdx < snapshot.lines.size) {
                val endIdx = (startIdx + RAW_CHUNK_LINE_COUNT).coerceAtMost(snapshot.lines.size)
                var hasFocus = false
                val built = buildAnnotatedString {
                    for (idx in startIdx until endIdx) {
                        val line = snapshot.lines[idx]
                        val offset = length
                        append(line.text)
                        if (idx == snapshot.focusedLineIndex && line.text.isNotEmpty()) {
                            hasFocus = true
                            addStyle(SpanStyle(background = rawFocusBg), offset, offset + line.text.length)
                        }
                        applyVtRuns(
                            builder = this,
                            baseOffset = offset,
                            text = line.text,
                            runs = line.runs,
                            vtPalette = vtPalette,
                            palette = palette,
                            linkColor = linkColor,
                            inlineCodeMono = false,
                        )
                        if (idx < endIdx - 1) append('\n')
                    }
                }
                out.add(RawTextChunk(annotated = built, containsFocus = hasFocus))
                startIdx = endIdx
            }
            out
        }
    }

    SelectionContainer(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 108.dp),
        ) {
            if (snapshot.wasTruncated) {
                DisableSelection {
                    Text(
                        text = "内容较长 · 已聚焦长按位置附近区域",
                        color = palette.dim,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
            }
            chunks.forEach { chunk ->
                val mod = if (chunk.containsFocus) {
                    Modifier
                        .fillMaxWidth()
                        .onGloballyPositioned { coords ->
                            onFocusTopResolved(coords.positionInParent().y)
                        }
                } else {
                    Modifier.fillMaxWidth()
                }
                Text(
                    text = chunk.annotated,
                    color = palette.foreground,
                    fontSize = 13.5.sp,
                    lineHeight = 21.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = mod,
                )
            }
        }
    }
}

private val PLAIN_URL_STYLE_REGEX = Regex("https?://[A-Za-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+")

private fun stylePlainUrls(
    builder: AnnotatedString.Builder,
    text: String,
    runs: List<VtStyledRun>,
    linkColor: Color,
) {
    if (!text.contains("http")) return
    for (match in PLAIN_URL_STYLE_REGEX.findAll(text)) {
        val s = match.range.first
        val e = match.range.last + 1
        // Skip if already styled as an explicit OSC 8 hyperlink
        val alreadyOsc8 = runs.any { !it.hyperlinkUri.isNullOrBlank() && it.startChar <= s && it.endChar >= e }
        if (!alreadyOsc8 && e > s) {
            builder.addStyle(
                SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
                s,
                e,
            )
        }
    }
}
