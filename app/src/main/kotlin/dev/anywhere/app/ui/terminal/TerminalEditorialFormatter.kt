package dev.anywhere.app.ui.terminal

import dev.anywhere.core.vt.CellAttr
import dev.anywhere.core.vt.VtLogicalLine
import dev.anywhere.core.vt.VtLogicalTextSnapshot
import dev.anywhere.core.vt.VtStyledRun

/**
 * A link discovered from either an explicit OSC 8 terminal hyperlink (e.g. invisible URL behind
 * blue Chinese text like "展开对照审查页") or a plain visible URL in terminal text.
 */
data class DetectedLink(
    val url: String,
    val label: String,
    val isOsc8: Boolean,
)

enum class CodeCardKind(val label: String) {
    CODE("代码"),
    DIFF("Diff"),
    OUTPUT("输出"),
}

sealed class EditorialBlock {
    abstract val sourceStartLine: Int
    abstract val sourceEndLine: Int
    abstract val copyableText: String

    data class Prose(
        val text: String,
        val runs: List<VtStyledRun>,
        val isHeading: Boolean = false,
        val isBullet: Boolean = false,
        override val sourceStartLine: Int,
        override val sourceEndLine: Int,
    ) : EditorialBlock() {
        override val copyableText: String get() = text
    }

    data class Prompt(
        val text: String,
        val runs: List<VtStyledRun>,
        override val sourceStartLine: Int,
        override val sourceEndLine: Int,
    ) : EditorialBlock() {
        override val copyableText: String get() = text
    }

    data class CodeBlock(
        val text: String,
        val runs: List<VtStyledRun>,
        val kind: CodeCardKind,
        val languageHint: String? = null,
        override val sourceStartLine: Int,
        override val sourceEndLine: Int,
    ) : EditorialBlock() {
        override val copyableText: String get() = text
    }

    data class Divider(
        override val sourceStartLine: Int,
        override val sourceEndLine: Int,
    ) : EditorialBlock() {
        override val copyableText: String get() = ""
    }
}

/**
 * Deterministic, `< 2ms`, zero-hallucination semantic view built directly from VT cell attributes,
 * OSC 8 hyperlinks, and terminal typography conventions (Claude Code, Codex, Gemini CLI, Pi, bash).
 */
data class EditorialDocument(
    val blocks: List<EditorialBlock>,
    val focusedBlockIndex: Int,
    val focusedParagraphText: String,
    val focusedLineText: String,
    val detectedLinks: List<DetectedLink>,
    val focusedPath: String?,
    val visibleScreenText: String,
)

object TerminalEditorialFormatter {

    private data class StyledPiece(
        val text: String,
        val runs: List<VtStyledRun>,
        val hadBoxBorder: Boolean = false,
    )

    private val RULE_CHARS = setOf(
        '─', '━', '═', '┄', '┈', '╌', '╍', '┅', '┉',
        '╭', '╮', '╰', '╯', '├', '┤', '┬', '┴', '┼', '┌', '┐', '└', '┘',
        '-', '=', '_', '·',
    )
    private val HORIZONTAL_RULE_CHARS = setOf('─', '━', '═', '┄', '┈', '╌', '╍', '┅', '┉', '-', '=', '_')
    private val BULLET_REGEX = Regex("^(\\s*)(?:([●•◦▪▸▹‣◉○\\-*+])\\s+|(\\d{1,3}[.)])\\s+)")
    private val PROMPT_REGEX = Regex("^\\s*(?:[❯›➜]|\\$)\\s+\\S.*")
    private val HEADING_MD_REGEX = Regex("^#{1,4}\\s+\\S.*")
    private val CODE_START_PREFIXES = listOf(
        "at ", "File \"", "Traceback ", "Caused by:", "error[", "error:", "ERROR ", "WARN ",
        "INFO ", "DEBUG ", "fatal:", "panic:", "Exception", "java.", "kotlin.",
        "diff --git ", "@@ ", "+++ ", "--- ",
        "import ", "package ", "fun ", "val ", "var ", "class ", "object ", "interface ", "data class ",
        "def ", "fn ", "pub ", "const ", "let ", "function ", "return ", "export ", "async ",
        "if (", "for (", "while (", "switch (", "try {", "catch (",
        "SELECT ", "INSERT ", "UPDATE ", "CREATE ",
        "git ", "npm ", "pnpm ", "yarn ", "cargo ", "gradle", "./gradlew", "adb ", "ssh ",
        "curl ", "docker ", "kubectl ", "python", "node ", "go ", "gh ", "hc ",
        "cd ", "ls ", "cat ", "rg ", "grep ", "mkdir ", "rm ", "cp ", "mv ", "chmod ", "sudo ",
    )
    private val CODE_TOKEN_SIGNALS = listOf("->", "=>", "::", "!=", "==", "&&", "||", "();", "={", " | ", "--")

    fun format(snapshot: VtLogicalTextSnapshot): EditorialDocument {
        val lines = snapshot.lines
        val focusedLineIdx = snapshot.focusedLineIndex.coerceIn(-1, lines.lastIndex)
        val focusedLineRaw = lines.getOrNull(focusedLineIdx)?.text.orEmpty()
        val focusedLineClean = TerminalCopyExtractor.cleanLogicalLine(focusedLineRaw)

        if (lines.isEmpty()) {
            return EditorialDocument(
                blocks = emptyList(),
                focusedBlockIndex = -1,
                focusedParagraphText = "",
                focusedLineText = "",
                detectedLinks = emptyList(),
                focusedPath = null,
                visibleScreenText = snapshot.visibleScreenText,
            )
        }

        val blocks = ArrayList<EditorialBlock>(lines.size / 2 + 4)
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val piece = stripOuterBoxPipes(line)
            val trimmed = piece.text.trim()

            // 1. Blank line -> skip (block spacing provides clean editorial rhythm)
            if (trimmed.isEmpty()) {
                i++
                continue
            }

            // 2. Decorative horizontal divider (`────────`, `╰───╯`, etc.)
            if (isDecorativeDivider(trimmed)) {
                // Collapse consecutive dividers cleanly
                if (blocks.lastOrNull() !is EditorialBlock.Divider) {
                    blocks.add(EditorialBlock.Divider(sourceStartLine = i, sourceEndLine = i))
                }
                i++
                continue
            }

            // 3. Explicit Markdown fenced code block (```lang ... ```)
            if (trimmed.startsWith("```")) {
                val startIdx = i
                val langHint = trimmed.removePrefix("```").trim()
                    .takeIf { it.isNotEmpty() && it.length <= 24 && !it.contains(' ') }
                val innerParts = ArrayList<StyledPiece>()
                i++
                while (i < lines.size) {
                    val innerPiece = stripOuterBoxPipes(lines[i])
                    if (innerPiece.text.trim().startsWith("```")) {
                        i++
                        break
                    }
                    innerParts.add(innerPiece)
                    i++
                }
                val endIdx = (i - 1).coerceAtLeast(startIdx)
                val dedented = dedentPieces(innerParts)
                val (codeText, codeRuns) = joinStyledParts(dedented) { _, _ -> "\n" }
                if (codeText.isNotBlank()) {
                    blocks.add(
                        EditorialBlock.CodeBlock(
                            text = codeText,
                            runs = codeRuns,
                            kind = if (langHint.equals("diff", ignoreCase = true)) CodeCardKind.DIFF else CodeCardKind.CODE,
                            languageHint = langHint,
                            sourceStartLine = startIdx,
                            sourceEndLine = endIdx,
                        ),
                    )
                }
                continue
            }

            // 4. User prompt line (`❯ ...`, `$ ...`, `➜ ...`)
            if (PROMPT_REGEX.matches(piece.text) && !piece.hadBoxBorder) {
                val trimmedPiece = trimStyledPiece(piece)
                blocks.add(
                    EditorialBlock.Prompt(
                        text = trimmedPiece.text,
                        runs = trimmedPiece.runs,
                        sourceStartLine = i,
                        sourceEndLine = i,
                    ),
                )
                i++
                continue
            }

            // 5. Diff block (explicit diff headers or consecutive +/- diff lines)
            if (isDiffStart(lines, i)) {
                val startIdx = i
                val diffParts = ArrayList<StyledPiece>()
                while (i < lines.size) {
                    val curPiece = stripOuterBoxPipes(lines[i])
                    val curTrim = curPiece.text.trim()
                    if (curTrim.isEmpty() || isDecorativeDivider(curTrim)) break
                    if (!isDiffContinuation(curPiece.text, lines[i])) break
                    diffParts.add(curPiece)
                    i++
                }
                val dedented = dedentPieces(diffParts)
                val (diffText, diffRuns) = joinStyledParts(dedented) { _, _ -> "\n" }
                blocks.add(
                    EditorialBlock.CodeBlock(
                        text = diffText,
                        runs = diffRuns,
                        kind = CodeCardKind.DIFF,
                        sourceStartLine = startIdx,
                        sourceEndLine = (i - 1).coerceAtLeast(startIdx),
                    ),
                )
                continue
            }

            // 6. Indented / code / stacktrace / TUI boxed code block
            if (isCodeBlockStart(lines, i, piece)) {
                val startIdx = i
                val codeParts = ArrayList<StyledPiece>()
                var hasStrongCode = isStrongCodeLine(piece.text)
                while (i < lines.size) {
                    val curPiece = stripOuterBoxPipes(lines[i])
                    val curTrim = curPiece.text.trim()
                    if (curTrim.isEmpty()) {
                        // Keep a single blank line inside a code block if the very next line is also code
                        val nextIdx = i + 1
                        if (nextIdx < lines.size) {
                            val nextPiece = stripOuterBoxPipes(lines[nextIdx])
                            if (nextPiece.text.isNotBlank() &&
                                !isDecorativeDivider(nextPiece.text.trim()) &&
                                isCodeLineCandidate(nextPiece.text, nextPiece.hadBoxBorder)
                            ) {
                                codeParts.add(StyledPiece("", emptyList()))
                                i++
                                continue
                            }
                        }
                        break
                    }
                    if (isDecorativeDivider(curTrim) || curTrim.startsWith("```") || PROMPT_REGEX.matches(curPiece.text)) break
                    if (!isCodeLineCandidate(curPiece.text, curPiece.hadBoxBorder)) break
                    if (isStrongCodeLine(curPiece.text)) hasStrongCode = true
                    codeParts.add(curPiece)
                    i++
                }
                while (codeParts.isNotEmpty() && codeParts.last().text.isBlank()) {
                    codeParts.removeAt(codeParts.lastIndex)
                }
                val dedented = dedentPieces(codeParts)
                val (codeText, codeRuns) = joinStyledParts(dedented) { _, _ -> "\n" }
                blocks.add(
                    EditorialBlock.CodeBlock(
                        text = codeText,
                        runs = codeRuns,
                        kind = if (hasStrongCode) CodeCardKind.CODE else CodeCardKind.OUTPUT,
                        sourceStartLine = startIdx,
                        sourceEndLine = (i - 1).coerceAtLeast(startIdx),
                    ),
                )
                continue
            }

            // 7. Prose paragraph / Agent bullet reply (with smart hanging-indent reflow!)
            val startIdx = i
            val firstTrimmed = trimStyledPiece(piece)
            val bulletMatch = BULLET_REGEX.find(piece.text)
            val isBullet = bulletMatch != null
            val firstIndent = countLeadingSpaces(piece.text)
            val isHeading = isHeadingLine(firstTrimmed, line, isBullet)

            if (isHeading) {
                // Clean optional leading `# ` markdown hash markers for cleaner display while preserving text
                val cleanHeading = stripMarkdownHeadingPrefix(firstTrimmed)
                blocks.add(
                    EditorialBlock.Prose(
                        text = cleanHeading.text,
                        runs = cleanHeading.runs,
                        isHeading = true,
                        isBullet = false,
                        sourceStartLine = startIdx,
                        sourceEndLine = startIdx,
                    ),
                )
                i++
                continue
            }

            val paraParts = ArrayList<StyledPiece>(4)
            paraParts.add(firstTrimmed)
            var lastRawText = piece.text
            i++

            while (i < lines.size) {
                val nextLine = lines[i]
                val nextPiece = stripOuterBoxPipes(nextLine)
                val nextTrim = nextPiece.text.trim()
                if (nextTrim.isEmpty()) break
                if (isDecorativeDivider(nextTrim) || nextTrim.startsWith("```")) break
                if (PROMPT_REGEX.matches(nextPiece.text)) break
                if (BULLET_REGEX.containsMatchIn(nextPiece.text)) break
                if (HEADING_MD_REGEX.matches(nextTrim)) break
                if (isDiffStart(lines, i)) break
                if (isStrongCodeLine(nextPiece.text)) break

                val nextIndent = countLeadingSpaces(nextPiece.text)
                val isHangingContinuation = isBullet && nextIndent in (firstIndent + 1)..(firstIndent + 6)
                val isSameIndentReflow = !isBullet &&
                    nextIndent in 0..(firstIndent + 2) &&
                    shouldReflowContinuation(lastRawText.trimEnd(), nextTrim)

                if (isHangingContinuation || isSameIndentReflow) {
                    paraParts.add(trimStyledPiece(nextPiece))
                    lastRawText = nextPiece.text
                    i++
                } else {
                    break
                }
            }

            val (paraText, paraRuns) = joinStyledParts(paraParts) { prev, next ->
                smartJoinSeparator(prev, next)
            }
            blocks.add(
                EditorialBlock.Prose(
                    text = paraText,
                    runs = paraRuns,
                    isHeading = false,
                    isBullet = isBullet,
                    sourceStartLine = startIdx,
                    sourceEndLine = (i - 1).coerceAtLeast(startIdx),
                ),
            )
        }

        // Remove leading/trailing decorative dividers for crisp framing
        while (blocks.firstOrNull() is EditorialBlock.Divider) blocks.removeAt(0)
        while (blocks.lastOrNull() is EditorialBlock.Divider) blocks.removeAt(blocks.lastIndex)

        // Split oversized CodeBlock / Prose blocks into safe visual chunks so no single Text or
        // rounded card can ever strain Android StaticLayout or Compose's 262,142px Constraints cap.
        val safeBlocks = splitOversizedBlocks(blocks)

        val focusedBlockIdx = findFocusedBlockIndex(safeBlocks, focusedLineIdx)
        val focusedBlock = safeBlocks.getOrNull(focusedBlockIdx)
        val focusedParagraphText = focusedBlock?.copyableText?.takeIf { it.isNotBlank() } ?: focusedLineClean

        val detectedLinks = collectPrioritizedLinks(
            snapshot = snapshot,
            focusedLineIdx = focusedLineIdx,
            focusedBlock = focusedBlock,
            focusedLineClean = focusedLineClean,
            focusedParagraphText = focusedParagraphText,
        )
        val focusedPath = TerminalCopyExtractor.extractFirstPath(focusedLineClean)
            ?: TerminalCopyExtractor.extractFirstPath(focusedParagraphText)

        return EditorialDocument(
            blocks = safeBlocks,
            focusedBlockIndex = focusedBlockIdx,
            focusedParagraphText = focusedParagraphText,
            focusedLineText = focusedLineClean,
            detectedLinks = detectedLinks,
            focusedPath = focusedPath?.takeIf { it != focusedLineClean && it != focusedParagraphText },
            visibleScreenText = snapshot.visibleScreenText,
        )
    }

    private const val MAX_BLOCK_CHARS = 3_600
    private const val MAX_CODE_BLOCK_LINES = 50

    private fun splitOversizedBlocks(blocks: List<EditorialBlock>): List<EditorialBlock> {
        val out = ArrayList<EditorialBlock>(blocks.size)
        for (block in blocks) {
            when (block) {
                is EditorialBlock.CodeBlock -> {
                    val lineBreaks = block.text.count { it == '\n' }
                    if (block.text.length <= MAX_BLOCK_CHARS && lineBreaks < MAX_CODE_BLOCK_LINES) {
                        out.add(block)
                    } else {
                        splitStyledTextIntoChunks(
                            text = block.text,
                            runs = block.runs,
                            maxChars = MAX_BLOCK_CHARS,
                            maxLines = MAX_CODE_BLOCK_LINES,
                        ).forEachIndexed { idx, (chunkText, chunkRuns) ->
                            out.add(
                                block.copy(
                                    text = chunkText,
                                    runs = chunkRuns,
                                    languageHint = if (idx == 0) block.languageHint else null,
                                ),
                            )
                        }
                    }
                }
                is EditorialBlock.Prose -> {
                    if (block.text.length <= MAX_BLOCK_CHARS) {
                        out.add(block)
                    } else {
                        splitStyledTextIntoChunks(
                            text = block.text,
                            runs = block.runs,
                            maxChars = MAX_BLOCK_CHARS,
                            maxLines = Int.MAX_VALUE,
                        ).forEachIndexed { idx, (chunkText, chunkRuns) ->
                            out.add(
                                block.copy(
                                    text = chunkText,
                                    runs = chunkRuns,
                                    isHeading = idx == 0 && block.isHeading,
                                    isBullet = idx == 0 && block.isBullet,
                                ),
                            )
                        }
                    }
                }
                else -> out.add(block)
            }
        }
        return out
    }

    private fun splitStyledTextIntoChunks(
        text: String,
        runs: List<VtStyledRun>,
        maxChars: Int,
        maxLines: Int,
    ): List<Pair<String, List<VtStyledRun>>> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, List<VtStyledRun>>>()
        var pos = 0
        val n = text.length
        while (pos < n) {
            var end = (pos + maxChars).coerceAtMost(n)
            // Respect maxLines if splitting multiline code
            if (maxLines < Int.MAX_VALUE) {
                var linesSeen = 0
                var scan = pos
                while (scan < end) {
                    if (text[scan] == '\n') {
                        linesSeen++
                        if (linesSeen >= maxLines) {
                            end = scan
                            break
                        }
                    }
                    scan++
                }
            }
            // Prefer breaking on a clean newline or whitespace boundary when not at end of string
            if (end < n) {
                val nl = text.lastIndexOf('\n', end - 1)
                if (nl > pos + maxChars / 3) {
                    end = nl
                } else {
                    val sp = text.lastIndexOf(' ', end - 1)
                    if (sp > pos + maxChars / 2) end = sp
                }
                if (end > pos && Character.isHighSurrogate(text[end - 1])) end--
            }
            if (end <= pos) end = (pos + maxChars).coerceAtMost(n)
            val sliceText = text.substring(pos, end)
            val sliceRuns = if (runs.isEmpty()) {
                emptyList()
            } else {
                val shifted = ArrayList<VtStyledRun>()
                for (r in runs) {
                    if (r.endChar <= pos) continue
                    if (r.startChar >= end) break
                    val rs = r.startChar.coerceAtLeast(pos) - pos
                    val re = r.endChar.coerceAtMost(end) - pos
                    if (re > rs) shifted.add(r.copy(startChar = rs, endChar = re))
                }
                shifted
            }
            out.add(sliceText to sliceRuns)
            pos = end
            if (pos < n && text[pos] == '\n') pos++
        }
        return out
    }

    private fun findFocusedBlockIndex(blocks: List<EditorialBlock>, focusedLineIdx: Int): Int {
        if (blocks.isEmpty() || focusedLineIdx < 0) return -1
        val exact = blocks.indexOfFirst {
            it !is EditorialBlock.Divider && focusedLineIdx in it.sourceStartLine..it.sourceEndLine
        }
        if (exact >= 0) return exact
        // Nearest non-divider block if user long-pressed a blank line or divider
        var bestIdx = -1
        var bestDist = Int.MAX_VALUE
        blocks.forEachIndexed { idx, block ->
            if (block is EditorialBlock.Divider) return@forEachIndexed
            val dist = when {
                focusedLineIdx < block.sourceStartLine -> block.sourceStartLine - focusedLineIdx
                focusedLineIdx > block.sourceEndLine -> focusedLineIdx - block.sourceEndLine
                else -> 0
            }
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = idx
            }
        }
        return bestIdx
    }

    private fun collectPrioritizedLinks(
        snapshot: VtLogicalTextSnapshot,
        focusedLineIdx: Int,
        focusedBlock: EditorialBlock?,
        focusedLineClean: String,
        focusedParagraphText: String,
    ): List<DetectedLink> {
        val ordered = LinkedHashMap<String, DetectedLink>()

        fun addLink(url: String, label: String?, isOsc8: Boolean) {
            val cleanUrl = url.trim()
            if (cleanUrl.length < 4) return
            val existing = ordered[cleanUrl]
            val resolvedLabel = label?.trim()?.takeIf { it.isNotEmpty() } ?: hostOrTail(cleanUrl)
            if (existing == null) {
                ordered[cleanUrl] = DetectedLink(cleanUrl, resolvedLabel, isOsc8)
            } else if (!existing.isOsc8 && isOsc8) {
                ordered[cleanUrl] = DetectedLink(cleanUrl, resolvedLabel, true)
            }
        }

        fun collectOsc8FromLine(line: VtLogicalLine, onlyUri: String? = null) {
            for (run in line.runs) {
                val uri = run.hyperlinkUri ?: continue
                if (onlyUri != null && uri != onlyUri) continue
                val safeStart = run.startChar.coerceIn(0, line.text.length)
                val safeEnd = run.endChar.coerceIn(safeStart, line.text.length)
                val visible = line.text.substring(safeStart, safeEnd).trim()
                addLink(uri, visible.ifEmpty { null }, isOsc8 = true)
            }
        }

        // Priority 1: Exact OSC 8 link directly under the user's finger
        val fingerUri = snapshot.focusedHyperlinkUri
        val focusedLine = snapshot.lines.getOrNull(focusedLineIdx)
        if (!fingerUri.isNullOrBlank()) {
            if (focusedLine != null) collectOsc8FromLine(focusedLine, onlyUri = fingerUri)
            if (!ordered.containsKey(fingerUri)) addLink(fingerUri, null, isOsc8 = true)
        }

        // Priority 2: Other OSC 8 links on the focused line
        if (focusedLine != null) collectOsc8FromLine(focusedLine)

        // Priority 3: OSC 8 links inside the focused paragraph/block
        if (focusedBlock != null) {
            for (idx in focusedBlock.sourceStartLine..focusedBlock.sourceEndLine) {
                snapshot.lines.getOrNull(idx)?.let { collectOsc8FromLine(it) }
            }
        }

        // Priority 4: Plain visible URLs on focused line -> focused paragraph
        for (url in TerminalCopyExtractor.extractUrls(focusedLineClean)) {
            addLink(url, null, isOsc8 = false)
        }
        for (url in TerminalCopyExtractor.extractUrls(focusedParagraphText)) {
            addLink(url, null, isOsc8 = false)
        }

        // Priority 5: Remaining OSC 8 links and visible URLs anywhere in the snapshot
        for (line in snapshot.lines) collectOsc8FromLine(line)
        for (url in TerminalCopyExtractor.extractUrls(snapshot.visibleScreenText)) {
            addLink(url, null, isOsc8 = false)
        }

        return ordered.values.toList()
    }

    private fun hostOrTail(url: String): String {
        val afterScheme = url.substringAfter("://", url)
        val host = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        return host.removePrefix("www.").ifBlank { url.take(24) }
    }

    private fun isDecorativeDivider(trimmed: String): Boolean {
        val compact = trimmed.filter { !it.isWhitespace() }
        if (compact.length < 5) return false
        var horizCount = 0
        for (ch in compact) {
            if (ch !in RULE_CHARS) return false
            if (ch in HORIZONTAL_RULE_CHARS) horizCount++
        }
        return horizCount >= 4
    }

    private fun stripOuterBoxPipes(line: VtLogicalLine): StyledPiece {
        val text = line.text
        if (text.isEmpty()) return StyledPiece("", emptyList(), false)
        var start = 0
        var end = text.length
        while (start < end && text[start] == ' ') start++
        while (end > start && text[end - 1] == ' ') end--
        if (start >= end) return StyledPiece("", emptyList(), false)

        val first = text[start]
        val last = text[end - 1]
        val isLeftBox = first == '│' || first == '┃' || first == '║'
        val isRightBox = last == '│' || last == '┃' || last == '║'

        if (isLeftBox && isRightBox && end - start >= 2) {
            var innerStart = start + 1
            var innerEnd = end - 1
            if (innerStart < innerEnd && text[innerStart] == ' ') innerStart++
            while (innerEnd > innerStart && text[innerEnd - 1] == ' ') innerEnd--
            return sliceLine(line, innerStart, innerEnd, hadBoxBorder = true)
        }
        if (isLeftBox) {
            var innerStart = start + 1
            if (innerStart < end && text[innerStart] == ' ') innerStart++
            return sliceLine(line, innerStart, end, hadBoxBorder = true)
        }
        return StyledPiece(text, line.runs, hadBoxBorder = false)
    }

    private fun sliceLine(line: VtLogicalLine, start: Int, endExclusive: Int, hadBoxBorder: Boolean): StyledPiece {
        val s = start.coerceIn(0, line.text.length)
        val e = endExclusive.coerceIn(s, line.text.length)
        val slicedText = line.text.substring(s, e)
        if (line.runs.isEmpty() || slicedText.isEmpty()) {
            return StyledPiece(slicedText, emptyList(), hadBoxBorder)
        }
        val out = ArrayList<VtStyledRun>(line.runs.size)
        for (run in line.runs) {
            val rs = run.startChar.coerceAtLeast(s)
            val re = run.endChar.coerceAtMost(e)
            if (re > rs) {
                out.add(run.copy(startChar = rs - s, endChar = re - s))
            }
        }
        return StyledPiece(slicedText, out, hadBoxBorder)
    }

    private fun trimStyledPiece(piece: StyledPiece): StyledPiece {
        val text = piece.text
        var s = 0
        var e = text.length
        while (s < e && text[s].isWhitespace()) s++
        while (e > s && text[e - 1].isWhitespace()) e--
        if (s == 0 && e == text.length) return piece
        val sub = text.substring(s, e)
        val shifted = ArrayList<VtStyledRun>(piece.runs.size)
        for (run in piece.runs) {
            val rs = run.startChar.coerceAtLeast(s)
            val re = run.endChar.coerceAtMost(e)
            if (re > rs) shifted.add(run.copy(startChar = rs - s, endChar = re - s))
        }
        return StyledPiece(sub, shifted, piece.hadBoxBorder)
    }

    private fun stripMarkdownHeadingPrefix(piece: StyledPiece): StyledPiece {
        val match = Regex("^#{1,4}\\s+").find(piece.text) ?: return piece
        val cut = match.range.last + 1
        val sub = piece.text.substring(cut)
        val shifted = ArrayList<VtStyledRun>(piece.runs.size)
        for (run in piece.runs) {
            val rs = run.startChar.coerceAtLeast(cut)
            val re = run.endChar.coerceAtMost(piece.text.length)
            if (re > rs) shifted.add(run.copy(startChar = rs - cut, endChar = re - cut))
        }
        return StyledPiece(sub, shifted, piece.hadBoxBorder)
    }

    private fun dedentPieces(parts: List<StyledPiece>): List<StyledPiece> {
        var minIndent = Int.MAX_VALUE
        for (p in parts) {
            if (p.text.isBlank()) continue
            val lead = countLeadingSpaces(p.text)
            if (lead < minIndent) minIndent = lead
        }
        if (minIndent <= 0 || minIndent == Int.MAX_VALUE) return parts
        return parts.map { p ->
            if (p.text.isBlank()) {
                p
            } else {
                val cut = minIndent.coerceAtMost(p.text.length)
                val sub = p.text.substring(cut)
                val shifted = ArrayList<VtStyledRun>(p.runs.size)
                for (run in p.runs) {
                    val rs = run.startChar.coerceAtLeast(cut)
                    val re = run.endChar.coerceAtMost(p.text.length)
                    if (re > rs) shifted.add(run.copy(startChar = rs - cut, endChar = re - cut))
                }
                StyledPiece(sub, shifted, p.hadBoxBorder)
            }
        }
    }

    private fun joinStyledParts(
        parts: List<StyledPiece>,
        separatorOf: (prev: String, next: String) -> String,
    ): Pair<String, List<VtStyledRun>> {
        if (parts.isEmpty()) return "" to emptyList()
        if (parts.size == 1) return parts[0].text to parts[0].runs

        val sb = StringBuilder(parts.sumOf { it.text.length } + parts.size)
        val mergedRuns = ArrayList<VtStyledRun>(parts.sumOf { it.runs.size }.coerceAtLeast(4))
        var prevText = ""

        for ((idx, part) in parts.withIndex()) {
            if (idx > 0) {
                val sep = separatorOf(prevText, part.text)
                if (sep.isNotEmpty()) sb.append(sep)
            }
            val offset = sb.length
            sb.append(part.text)
            for (run in part.runs) {
                val s = offset + run.startChar
                val e = offset + run.endChar
                val last = mergedRuns.lastOrNull()
                if (last != null &&
                    last.endChar == s &&
                    last.fg == run.fg &&
                    last.bg == run.bg &&
                    last.attrs == run.attrs &&
                    last.hyperlinkUri == run.hyperlinkUri
                ) {
                    mergedRuns[mergedRuns.lastIndex] = last.copy(endChar = e)
                } else if (e > s) {
                    mergedRuns.add(run.copy(startChar = s, endChar = e))
                }
            }
            prevText = part.text
        }
        return sb.toString() to mergedRuns
    }

    private fun isDiffStart(lines: List<VtLogicalLine>, index: Int): Boolean {
        val text = stripOuterBoxPipes(lines[index]).text.trimStart()
        if (text.startsWith("diff --git ") || text.startsWith("@@ ") || text.startsWith("+++ ") || text.startsWith("--- ")) {
            return true
        }
        if (isExplicitDiffDeltaLine(text)) {
            // Require at least 2 adjacent diff delta/context lines so a single `+foo` isn't misclassified
            val nextText = lines.getOrNull(index + 1)?.let { stripOuterBoxPipes(it).text.trimStart() }.orEmpty()
            return isExplicitDiffDeltaLine(nextText) || nextText.startsWith("@@ ")
        }
        return false
    }

    private fun isExplicitDiffDeltaLine(trimmedStart: String): Boolean {
        if (trimmedStart.length < 2) return false
        val first = trimmedStart[0]
        if (first != '+' && first != '-') return false
        // Reject markdown bullets (`- text`, `+ text`) when not preceded by diff header
        if (trimmedStart[1] == ' ') return false
        return true
    }

    private fun isDiffContinuation(text: String, rawLine: VtLogicalLine): Boolean {
        val t = text.trimStart()
        if (t.startsWith("diff --git ") || t.startsWith("@@ ") || t.startsWith("+++ ") || t.startsWith("--- ")) return true
        if (t.startsWith('+') || t.startsWith('-')) return true
        // Allow context lines inside a diff if indented/code-like and not a Chinese sentence
        return cjkRatio(t) < 0.25f && (text.startsWith(' ') || rawLine.runs.any { it.fg != -1 })
    }

    private fun isCodeBlockStart(lines: List<VtLogicalLine>, index: Int, piece: StyledPiece): Boolean {
        val text = piece.text
        if (isStrongCodeLine(text)) return true
        // Boxed non-CJK panel or multi-line indented code
        if (piece.hadBoxBorder && cjkRatio(text) < 0.25f && text.trim().length >= 4) return true
        if (countLeadingSpaces(text) >= 4 && cjkRatio(text) < 0.25f) {
            val next = lines.getOrNull(index + 1)?.let { stripOuterBoxPipes(it) }
            if (next != null && next.text.isNotBlank() && isCodeLineCandidate(next.text, next.hadBoxBorder)) {
                return true
            }
        }
        return false
    }

    private fun isCodeLineCandidate(text: String, hadBoxBorder: Boolean): Boolean {
        val trim = text.trim()
        if (trim.isEmpty()) return false
        if (BULLET_REGEX.containsMatchIn(text)) return false
        if (isStrongCodeLine(text)) return true
        if (hadBoxBorder && cjkRatio(trim) < 0.30f) return true
        if (countLeadingSpaces(text) >= 2 && cjkRatio(trim) < 0.25f) return true
        if (trim == "{" || trim == "}" || trim == "]" || trim == ");" || trim == "},") return true
        return false
    }

    private fun isStrongCodeLine(text: String): Boolean {
        val trim = text.trim()
        if (trim.isEmpty()) return false
        if (BULLET_REGEX.containsMatchIn(text)) return false
        if (CODE_START_PREFIXES.any { trim.startsWith(it) }) return true
        if (trim.startsWith('{') || trim.startsWith('}') || trim.startsWith("[\"") || trim.startsWith("</")) return true
        // Dense ASCII code syntax with very low CJK prose ratio
        if (cjkRatio(trim) < 0.15f && trim.length >= 6) {
            if (CODE_TOKEN_SIGNALS.any { trim.contains(it) }) return true
            if (trim.startsWith('"') && trim.contains("\":")) return true
        }
        return false
    }

    private fun isHeadingLine(piece: StyledPiece, rawLine: VtLogicalLine, isBullet: Boolean): Boolean {
        val t = piece.text
        if (t.isEmpty() || isBullet) return false
        if (HEADING_MD_REGEX.matches(t)) return true
        if (t.length <= 36 && !t.endsWith('。') && !t.endsWith('.') && rawLine.runs.isNotEmpty()) {
            // Every non-blank styled run on the line is bold
            val meaningful = rawLine.runs.filter { run ->
                val s = run.startChar.coerceIn(0, rawLine.text.length)
                val e = run.endChar.coerceIn(s, rawLine.text.length)
                rawLine.text.substring(s, e).isNotBlank()
            }
            if (meaningful.isNotEmpty() && meaningful.all { (it.attrs and CellAttr.BOLD) != 0 }) {
                return true
            }
        }
        return false
    }

    private fun shouldReflowContinuation(prevTrimmedEnd: String, nextTrimmed: String): Boolean {
        if (prevTrimmedEnd.isEmpty() || nextTrimmed.isEmpty()) return false
        val last = prevTrimmedEnd.last()
        // Never merge short labels or obvious key:value endings
        if (displayWidth(prevTrimmedEnd) < 22) return false
        if (last == ':' || last == '：') return false
        // If previous line ended mid-sentence (no terminal punctuation), reflow smoothly
        if (last !in setOf('。', '！', '？', '.', '!', '?')) return true
        return false
    }

    private fun smartJoinSeparator(prev: String, next: String): String {
        if (prev.isEmpty() || next.isEmpty()) return ""
        val a = prev.last()
        val b = next.first()
        return if (isCjkOrFullwidth(a) || isCjkOrFullwidth(b)) "" else " "
    }

    private fun isCjkOrFullwidth(ch: Char): Boolean {
        val cp = ch.code
        return cp in 0x2E80..0x9FFF ||
            cp in 0xF900..0xFAFF ||
            cp in 0xFE30..0xFE4F ||
            cp in 0xFF00..0xFFEF ||
            ch in "「」『』【】（）《》〈〉，。！？；：、—"
    }

    private fun cjkRatio(text: String): Float {
        var cjk = 0
        var total = 0
        for (ch in text) {
            if (ch.isWhitespace()) continue
            total++
            if (isCjkOrFullwidth(ch)) cjk++
        }
        return if (total == 0) 0f else cjk.toFloat() / total.toFloat()
    }

    private fun displayWidth(text: String): Int {
        var w = 0
        for (ch in text) {
            w += if (isCjkOrFullwidth(ch)) 2 else 1
        }
        return w
    }

    private fun countLeadingSpaces(text: String): Int {
        var i = 0
        while (i < text.length && text[i] == ' ') i++
        return i
    }
}
