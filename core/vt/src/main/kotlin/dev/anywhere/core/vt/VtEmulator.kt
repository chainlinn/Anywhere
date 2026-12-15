package dev.anywhere.core.vt

import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Lightweight immutable slice of ONLY the rows visible inside the 2D camera viewport.
 * Enables O(1) sub-pixel scrolling across 5,000+ scrollback lines without cloning the full screen.
 */
class VtViewportSlice(
    val generation: Long,
    val cols: Int,
    val screenRows: Int,
    val scrollbackSize: Int,
    val totalLines: Int,
    val firstVirtualRow: Int,
    val lines: Array<VtRow>,
    val cursorVirtualRow: Int,
    val cursorCol: Int,
    val cursorVisible: Boolean,
    val isAlternateScreen: Boolean,
    val title: String,
    val appCursorMode: Boolean,
    val bracketedPasteMode: Boolean,
    val mouseTrackingEnabled: Boolean = false,
    val mouseSgrMode: Boolean = false,
    val altScrollMode: Boolean = false,
    val images: List<VtImageViewportItem> = emptyList(),
)

/**
 * High-performance streaming VT100 / xterm / 24-bit TrueColor terminal emulator.
 *
 * Designed specifically for `herdr-core` binary attach streams:
 * - Streaming UTF-8 decoder across arbitrary 16 KiB frame boundaries
 * - Full support for `0x18` CAN + `ESC[!p` DECSTR first-paint and mid-stream repaints
 * - O(1) circular ring scrollback buffer (5,000 rows) + alternate screen (`?1049h/l`)
 * - 16 / 256 / 24-bit RGB SGR colors, wide CJK cells, scroll regions (`DECSTBM`), OSC 0/2 title
 * - Cleanly absorbs OSC 7501 & DCS/APC sequences without leaking artifacts
 */
class VtEmulator(
    initialCols: Int = 80,
    initialRows: Int = 24,
    private val maxScrollback: Int = DEFAULT_MAX_SCROLLBACK,
) {
    private val lock = Any()

    private var cols: Int = initialCols.coerceAtLeast(2)
    private var rows: Int = initialRows.coerceAtLeast(2)

    private var mainGrid = Array(rows) { VtRow(cols) }
    private var altGrid = Array(rows) { VtRow(cols) }

    // O(1) circular ring buffer for scrollback history
    private val sbCapacity: Int = maxScrollback.coerceAtLeast(0)
    private val sbRing: Array<VtRow?> = arrayOfNulls(sbCapacity.coerceAtLeast(1))
    private var sbHead: Int = 0
    private var sbCount: Int = 0
    private var usingAlt: Boolean = false

    private var curRow: Int = 0
    private var curCol: Int = 0
    private var pendingWrap: Boolean = false
    private var savedMainRow: Int = 0
    private var savedMainCol: Int = 0
    private var savedRow: Int = 0
    private var savedCol: Int = 0

    private var scrollTop: Int = 0
    private var scrollBottom: Int = rows - 1

    private var curFg: Int = TerminalPalette.COLOR_DEFAULT
    private var curBg: Int = TerminalPalette.COLOR_DEFAULT
    private var curUnderlineColor: Int = TerminalPalette.COLOR_DEFAULT
    private var curAttrs: Int = 0
    private var curLinkId: Int = 0
    private val hyperlinkList = ArrayList<String>(16)
    private val hyperlinkIndex = HashMap<String, Int>(16)

    // Inline image graphics state (Kitty APC, iTerm2 OSC 1337, Sixel DCS)
    private var scrolledOutTotal: Long = 0L
    private var cellWidthPx: Int = 9
    private var cellHeightPx: Int = 18
    private var imageStore = VtImageStore()
    private var lastPlaceholderRow: Int = -1
    private var lastPlaceholderCol: Int = -1

    private var cursorVisible: Boolean = true
    private var appCursorMode: Boolean = false
    private var bracketedPasteMode: Boolean = false
    private var autoWrapMode: Boolean = true
    private var mouseTrackingMask: Int = 0
    private var mouseSgrMode: Boolean = false
    private var altScrollMode: Boolean = false
    private var windowTitle: String = ""

    private var generation: Long = 1L

    // Streaming UTF-8 state
    private var utf8Cp: Int = 0
    private var utf8Remaining: Int = 0

    // Escape parser state
    private enum class ParseState {
        GROUND,
        ESC,
        ESC_INTERMEDIATE,
        CSI_ENTRY,
        OSC_STRING,
        OSC_ESC,
        APC_START,
        APC_KITTY,
        APC_KITTY_ESC,
        DCS_START,
        DCS_SIXEL,
        DCS_SIXEL_ESC,
        IGNORE_ST,
        IGNORE_ST_ESC,
    }

    private var state: ParseState = ParseState.GROUND
    private var escIntermediate: Char = '\u0000'
    private val csiBuf = StringBuilder(64)
    private val oscBytes = ByteArray(4096)
    private var oscLen: Int = 0
    private var oscLargeBuf: ByteArrayOutputStream? = null
    private var oscOverflowed: Boolean = false
    private var apcBuf: ByteArrayOutputStream? = null
    private var apcOverflowed: Boolean = false
    private val dcsParams = StringBuilder(32)
    private var dcsBuf: ByteArrayOutputStream? = null
    private var dcsOverflowed: Boolean = false

    private val grid: Array<VtRow> get() = if (usingAlt) altGrid else mainGrid

    fun setCellPixelSize(widthPx: Int, heightPx: Int) = synchronized(lock) {
        cellWidthPx = widthPx.coerceIn(4, 96)
        cellHeightPx = heightPx.coerceIn(8, 192)
    }

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): Long = synchronized(lock) {
        val end = (offset + length).coerceAtMost(bytes.size)
        for (i in offset until end) {
            processByte(bytes[i].toInt() and 0xFF)
        }
        generation++
        generation
    }

    fun resize(newCols: Int, newRows: Int): Long = synchronized(lock) {
        val c = newCols.coerceIn(2, 500)
        val r = newRows.coerceIn(2, 300)
        if (c == cols && r == rows) return generation

        mainGrid = resizeGrid(mainGrid, c, r, pushToScrollback = !usingAlt)
        altGrid = resizeGrid(altGrid, c, r, pushToScrollback = false)
        cols = c
        rows = r
        scrollTop = 0
        scrollBottom = rows - 1
        curRow = curRow.coerceIn(0, rows - 1)
        curCol = curCol.coerceIn(0, cols - 1)
        pendingWrap = false
        generation++
        generation
    }

    fun resetSoft(): Long = synchronized(lock) {
        softResetInternal()
        generation++
        generation
    }

    /** Clears grids and scrollback cleanly before feeding a fresh `terminal.attach` history replay. */
    fun resetForAttach(): Long = synchronized(lock) {
        hardResetInternal()
        generation++
        generation
    }

    /**
     * Atomically replaces this emulator's entire visible grid, scrollback, modes, hyperlinks,
     * and in-flight UTF-8/CSI parser state with a private staging emulator after a silent
     * background replay burst completes — zero flicker, zero "scroll from line 1" animation.
     *
     * Lock-order safe: snapshots [source] under its own lock first, then installs under [lock].
     */
    fun adoptFrom(source: VtEmulator): Long {
        val stateSnap = source.exportTransferState()
        return synchronized(lock) {
            cols = stateSnap.cols
            rows = stateSnap.rows
            mainGrid = stateSnap.mainGrid
            altGrid = stateSnap.altGrid
            clearScrollback()
            if (sbCapacity > 0 && stateSnap.scrollbackRows.isNotEmpty()) {
                val keepStart = (stateSnap.scrollbackRows.size - sbCapacity).coerceAtLeast(0)
                val keepCount = stateSnap.scrollbackRows.size - keepStart
                for (i in 0 until keepCount) {
                    sbRing[i] = stateSnap.scrollbackRows[keepStart + i]
                }
                sbHead = 0
                sbCount = keepCount
            }
            usingAlt = stateSnap.usingAlt
            curRow = stateSnap.curRow
            curCol = stateSnap.curCol
            pendingWrap = stateSnap.pendingWrap
            savedMainRow = stateSnap.savedMainRow
            savedMainCol = stateSnap.savedMainCol
            savedRow = stateSnap.savedRow
            savedCol = stateSnap.savedCol
            scrollTop = stateSnap.scrollTop
            scrollBottom = stateSnap.scrollBottom
            curFg = stateSnap.curFg
            curBg = stateSnap.curBg
            curUnderlineColor = stateSnap.curUnderlineColor
            curAttrs = stateSnap.curAttrs
            curLinkId = stateSnap.curLinkId
            scrolledOutTotal = stateSnap.scrolledOutTotal
            cellWidthPx = stateSnap.cellWidthPx
            cellHeightPx = stateSnap.cellHeightPx
            imageStore = stateSnap.imageStore
            lastPlaceholderRow = -1
            lastPlaceholderCol = -1
            hyperlinkList.clear()
            hyperlinkList.addAll(stateSnap.hyperlinks)
            hyperlinkIndex.clear()
            hyperlinkList.forEachIndexed { idx, uri -> hyperlinkIndex[uri] = idx + 1 }
            cursorVisible = stateSnap.cursorVisible
            appCursorMode = stateSnap.appCursorMode
            bracketedPasteMode = stateSnap.bracketedPasteMode
            autoWrapMode = stateSnap.autoWrapMode
            mouseTrackingMask = stateSnap.mouseTrackingMask
            mouseSgrMode = stateSnap.mouseSgrMode
            altScrollMode = stateSnap.altScrollMode
            windowTitle = stateSnap.windowTitle
            utf8Cp = stateSnap.utf8Cp
            utf8Remaining = stateSnap.utf8Remaining
            state = stateSnap.parseState
            escIntermediate = stateSnap.escIntermediate
            csiBuf.setLength(0)
            csiBuf.append(stateSnap.csiBufText)
            oscLen = stateSnap.oscLen.coerceIn(0, oscBytes.size)
            if (oscLen > 0) {
                System.arraycopy(stateSnap.oscSnapshot, 0, oscBytes, 0, oscLen)
            }
            oscLargeBuf = stateSnap.oscLargeSnapshot?.let { bytes ->
                ByteArrayOutputStream(bytes.size).apply { write(bytes) }
            }
            oscOverflowed = stateSnap.oscOverflowed
            apcBuf = stateSnap.apcSnapshot?.let { bytes ->
                ByteArrayOutputStream(bytes.size).apply { write(bytes) }
            }
            apcOverflowed = stateSnap.apcOverflowed
            dcsParams.setLength(0)
            dcsParams.append(stateSnap.dcsParamsText)
            dcsBuf = stateSnap.dcsSnapshot?.let { bytes ->
                ByteArrayOutputStream(bytes.size).apply { write(bytes) }
            }
            dcsOverflowed = stateSnap.dcsOverflowed
            generation++
            generation
        }
    }

    private class TransferState(
        val cols: Int,
        val rows: Int,
        val mainGrid: Array<VtRow>,
        val altGrid: Array<VtRow>,
        val scrollbackRows: Array<VtRow?>,
        val usingAlt: Boolean,
        val curRow: Int,
        val curCol: Int,
        val pendingWrap: Boolean,
        val savedMainRow: Int,
        val savedMainCol: Int,
        val savedRow: Int,
        val savedCol: Int,
        val scrollTop: Int,
        val scrollBottom: Int,
        val curFg: Int,
        val curBg: Int,
        val curUnderlineColor: Int,
        val curAttrs: Int,
        val curLinkId: Int,
        val scrolledOutTotal: Long,
        val cellWidthPx: Int,
        val cellHeightPx: Int,
        val imageStore: VtImageStore,
        val hyperlinks: List<String>,
        val cursorVisible: Boolean,
        val appCursorMode: Boolean,
        val bracketedPasteMode: Boolean,
        val autoWrapMode: Boolean,
        val mouseTrackingMask: Int,
        val mouseSgrMode: Boolean,
        val altScrollMode: Boolean,
        val windowTitle: String,
        val utf8Cp: Int,
        val utf8Remaining: Int,
        val parseState: ParseState,
        val escIntermediate: Char,
        val csiBufText: String,
        val oscSnapshot: ByteArray,
        val oscLen: Int,
        val oscLargeSnapshot: ByteArray?,
        val oscOverflowed: Boolean,
        val apcSnapshot: ByteArray?,
        val apcOverflowed: Boolean,
        val dcsParamsText: String,
        val dcsSnapshot: ByteArray?,
        val dcsOverflowed: Boolean,
    )

    private fun exportTransferState(): TransferState = synchronized(lock) {
        val sbCopy = Array<VtRow?>(sbCount) { i -> sbRing[(sbHead + i) % sbCapacity] }
        TransferState(
            cols = cols,
            rows = rows,
            mainGrid = mainGrid,
            altGrid = altGrid,
            scrollbackRows = sbCopy,
            usingAlt = usingAlt,
            curRow = curRow,
            curCol = curCol,
            pendingWrap = pendingWrap,
            savedMainRow = savedMainRow,
            savedMainCol = savedMainCol,
            savedRow = savedRow,
            savedCol = savedCol,
            scrollTop = scrollTop,
            scrollBottom = scrollBottom,
            curFg = curFg,
            curBg = curBg,
            curUnderlineColor = curUnderlineColor,
            curAttrs = curAttrs,
            curLinkId = curLinkId,
            scrolledOutTotal = scrolledOutTotal,
            cellWidthPx = cellWidthPx,
            cellHeightPx = cellHeightPx,
            imageStore = imageStore.snapshotCopy(),
            hyperlinks = ArrayList(hyperlinkList),
            cursorVisible = cursorVisible,
            appCursorMode = appCursorMode,
            bracketedPasteMode = bracketedPasteMode,
            autoWrapMode = autoWrapMode,
            mouseTrackingMask = mouseTrackingMask,
            mouseSgrMode = mouseSgrMode,
            altScrollMode = altScrollMode,
            windowTitle = windowTitle,
            utf8Cp = utf8Cp,
            utf8Remaining = utf8Remaining,
            parseState = state,
            escIntermediate = escIntermediate,
            csiBufText = csiBuf.toString(),
            oscSnapshot = oscBytes.copyOf(oscLen),
            oscLen = oscLen,
            oscLargeSnapshot = oscLargeBuf?.toByteArray(),
            oscOverflowed = oscOverflowed,
            apcSnapshot = apcBuf?.toByteArray(),
            apcOverflowed = apcOverflowed,
            dcsParamsText = dcsParams.toString(),
            dcsSnapshot = dcsBuf?.toByteArray(),
            dcsOverflowed = dcsOverflowed,
        )
    }

    fun scrollModes(): Triple<Boolean, Boolean, Boolean> = synchronized(lock) {
        Triple(usingAlt, mouseTrackingMask != 0, mouseSgrMode)
    }

    fun currentGeneration(): Long = synchronized(lock) { generation }

    fun snapshot(requestedScrollOffset: Int = 0): VtSnapshot = synchronized(lock) {
        val sbSize = if (usingAlt) 0 else sbCount
        val clampedOffset = if (usingAlt) 0 else requestedScrollOffset.coerceIn(0, sbSize)
        val activeGrid = grid
        val visible = Array(rows) { rowIdx ->
            if (clampedOffset == 0) {
                activeGrid[rowIdx].copyOf()
            } else {
                val virtualIdx = sbSize - clampedOffset + rowIdx
                if (virtualIdx < sbSize) {
                    scrollbackAt(virtualIdx).copyOf()
                } else {
                    activeGrid[virtualIdx - sbSize].copyOf()
                }
            }
        }
        VtSnapshot(
            generation = generation,
            cols = cols,
            rows = rows,
            lines = visible,
            cursorRow = curRow,
            cursorCol = curCol,
            cursorVisible = cursorVisible && clampedOffset == 0,
            isAlternateScreen = usingAlt,
            scrollbackSize = sbSize,
            scrollOffset = clampedOffset,
            title = windowTitle,
            appCursorMode = appCursorMode,
            bracketedPasteMode = bracketedPasteMode,
            mouseTrackingEnabled = mouseTrackingMask != 0,
            mouseSgrMode = mouseSgrMode,
            altScrollMode = altScrollMode,
        )
    }

    /**
     * O(1)-indexed viewport slice for sub-pixel 2D camera rendering at 120Hz.
     * Returns only `[firstRow .. firstRow + count)` cloned rows.
     */
    fun readViewport(requestedFirstVirtualRow: Int, requestedCount: Int): VtViewportSlice = synchronized(lock) {
        val sbSize = if (usingAlt) 0 else sbCount
        val total = sbSize + rows
        val start = requestedFirstVirtualRow.coerceIn(0, (total - 1).coerceAtLeast(0))
        val count = requestedCount.coerceIn(0, total - start)
        val activeGrid = grid
        val slice = Array(count) { i ->
            val vIdx = start + i
            if (vIdx < sbSize) {
                scrollbackAt(vIdx).copyOf()
            } else {
                activeGrid[(vIdx - sbSize).coerceIn(0, rows - 1)].copyOf()
            }
        }
        val visibleImages = collectViewportImages(start, count, sbSize, slice)
        VtViewportSlice(
            generation = generation,
            cols = cols,
            screenRows = rows,
            scrollbackSize = sbSize,
            totalLines = total,
            firstVirtualRow = start,
            lines = slice,
            cursorVirtualRow = sbSize + curRow,
            cursorCol = curCol,
            cursorVisible = cursorVisible,
            isAlternateScreen = usingAlt,
            title = windowTitle,
            appCursorMode = appCursorMode,
            bracketedPasteMode = bracketedPasteMode,
            mouseTrackingEnabled = mouseTrackingMask != 0,
            mouseSgrMode = mouseSgrMode,
            altScrollMode = altScrollMode,
            images = visibleImages,
        )
    }

    private fun collectViewportImages(
        firstVirtualRow: Int,
        rowCount: Int,
        sbSize: Int,
        slice: Array<VtRow>,
    ): List<VtImageViewportItem> {
        val placements = if (usingAlt) imageStore.altPlacements else imageStore.mainPlacements
        val hasVirtual = imageStore.virtualPlacements.isNotEmpty()
        if (placements.isEmpty() && !hasVirtual) return emptyList()

        val endVirtualExclusive = firstVirtualRow + rowCount
        val baseAbsRow = if (usingAlt) 0L else scrolledOutTotal - sbSize
        val out = ArrayList<VtImageViewportItem>(placements.size.coerceAtMost(8))

        for (p in placements) {
            val topVirt = (p.anchorAbsRow - baseAbsRow).toInt()
            val botVirtExclusive = topVirt + p.rows
            if (botVirtExclusive <= firstVirtualRow || topVirt >= endVirtualExclusive) continue
            val asset = imageStore.assetsByUid[p.assetUid] ?: continue
            out.add(
                VtImageViewportItem(
                    placementUid = p.placementUid,
                    asset = asset,
                    topVirtualRow = topVirt,
                    startCol = p.startCol,
                    cols = p.cols,
                    rows = p.rows,
                    cellOffsetX = p.cellOffsetX,
                    cellOffsetY = p.cellOffsetY,
                    srcX = p.srcX,
                    srcY = p.srcY,
                    srcW = p.srcW,
                    srcH = p.srcH,
                    preserveAspectRatio = p.preserveAspectRatio,
                    zIndex = p.zIndex,
                ),
            )
        }

        if (hasVirtual && slice.isNotEmpty()) {
            collectKittyUnicodePlaceholders(firstVirtualRow, slice, out)
        }

        if (out.size > 1) {
            out.sortWith(compareBy<VtImageViewportItem> { it.zIndex }.thenBy { it.placementUid })
        }
        return out
    }

    /**
     * Synthesizes viewport image items from Kitty Unicode Placeholder (`U+10EEEE`) grid cells.
     * Supports standard `fg` 24-bit image ID (+ optional 3rd diacritic MSB) and `underlineColor` placement ID.
     */
    private fun collectKittyUnicodePlaceholders(
        firstVirtualRow: Int,
        slice: Array<VtRow>,
        out: MutableList<VtImageViewportItem>,
    ) {
        data class RunKey(val imageId: Int, val placementId: Int, val virtualTopRow: Int, val startCol: Int)
        data class RunBounds(
            val vp: VtImagePlacement,
            val asset: VtImageAsset,
            var minVRow: Int,
            var maxVRow: Int,
            var minCol: Int,
            var maxCol: Int,
            var minSrcRow: Int,
            var maxSrcRow: Int,
            var minSrcCol: Int,
            var maxSrcCol: Int,
        )

        val groups = LinkedHashMap<RunKey, RunBounds>()
        for (i in slice.indices) {
            val row = slice[i]
            val kpArr = row.kittyPlaceholders ?: continue
            val vRow = firstVirtualRow + i
            var lastImgId = 0
            var lastPid = 0
            var lastSrcRow = 0
            var expectedNextSrcCol = 0

            for (c in 0 until row.cols) {
                if (row.codepoints[c] != VtKittyDiacritics.PLACEHOLDER_CP) {
                    lastImgId = 0
                    continue
                }
                val packed = kpArr[c]
                val fgRaw = row.fg[c]
                val low24 = if (fgRaw != TerminalPalette.COLOR_DEFAULT) (fgRaw and 0x00FF_FFFF) else 0
                val msb = VtKittyDiacritics.unpackMsb(packed)
                val imgId = low24 or (msb shl 24)
                if (imgId <= 0) continue

                val ucRaw = row.underlineColorAt(c)
                val pid = if (ucRaw != TerminalPalette.COLOR_DEFAULT) (ucRaw and 0x00FF_FFFF) else 0

                val rawR = VtKittyDiacritics.unpackRow(packed)
                val rawC = VtKittyDiacritics.unpackCol(packed)
                val srcRow = if (rawR != VtKittyDiacritics.UNSPECIFIED_COORD) rawR else if (imgId == lastImgId) lastSrcRow else 0
                val srcCol = if (rawC != VtKittyDiacritics.UNSPECIFIED_COORD) rawC else if (imgId == lastImgId && pid == lastPid) expectedNextSrcCol else 0

                lastImgId = imgId
                lastPid = pid
                lastSrcRow = srcRow
                expectedNextSrcCol = srcCol + 1

                val vp = imageStore.virtualPlacements[VtImageStore.virtualKey(imgId, pid)]
                    ?: imageStore.virtualPlacements[VtImageStore.virtualKey(imgId, 0)]
                    ?: continue
                val asset = imageStore.assetsByUid[vp.assetUid] ?: continue

                val anchorVRow = vRow - srcRow
                val anchorCol = c - srcCol
                val key = RunKey(imgId, pid, anchorVRow, anchorCol)
                val existing = groups[key]
                if (existing == null) {
                    groups[key] = RunBounds(
                        vp = vp,
                        asset = asset,
                        minVRow = vRow,
                        maxVRow = vRow,
                        minCol = c,
                        maxCol = c,
                        minSrcRow = srcRow,
                        maxSrcRow = srcRow,
                        minSrcCol = srcCol,
                        maxSrcCol = srcCol,
                    )
                } else {
                    if (vRow < existing.minVRow) existing.minVRow = vRow
                    if (vRow > existing.maxVRow) existing.maxVRow = vRow
                    if (c < existing.minCol) existing.minCol = c
                    if (c > existing.maxCol) existing.maxCol = c
                    if (srcRow < existing.minSrcRow) existing.minSrcRow = srcRow
                    if (srcRow > existing.maxSrcRow) existing.maxSrcRow = srcRow
                    if (srcCol < existing.minSrcCol) existing.minSrcCol = srcCol
                    if (srcCol > existing.maxSrcCol) existing.maxSrcCol = srcCol
                }
            }
        }

        for ((key, b) in groups) {
            val totalCols = b.vp.cols.coerceAtLeast(b.maxSrcCol + 1).coerceAtLeast(1)
            val totalRows = b.vp.rows.coerceAtLeast(b.maxSrcRow + 1).coerceAtLeast(1)
            val baseSrcX = b.vp.srcX
            val baseSrcY = b.vp.srcY
            val baseSrcW = if (b.vp.srcW > 0) b.vp.srcW else (b.asset.widthPx - baseSrcX).coerceAtLeast(1)
            val baseSrcH = if (b.vp.srcH > 0) b.vp.srcH else (b.asset.heightPx - baseSrcY).coerceAtLeast(1)

            val visCols = (b.maxCol - b.minCol + 1).coerceAtLeast(1)
            val visRows = (b.maxVRow - b.minVRow + 1).coerceAtLeast(1)
            val cropX = baseSrcX + (baseSrcW.toLong() * b.minSrcCol / totalCols).toInt()
            val cropY = baseSrcY + (baseSrcH.toLong() * b.minSrcRow / totalRows).toInt()
            val cropW = (baseSrcW.toLong() * visCols / totalCols).toInt().coerceAtLeast(1)
            val cropH = (baseSrcH.toLong() * visRows / totalRows).toInt().coerceAtLeast(1)

            out.add(
                VtImageViewportItem(
                    placementUid = b.vp.placementUid xor ((key.virtualTopRow.toLong() shl 20) xor key.startCol.toLong()),
                    asset = b.asset,
                    topVirtualRow = b.minVRow,
                    startCol = b.minCol,
                    cols = visCols,
                    rows = visRows,
                    srcX = cropX,
                    srcY = cropY,
                    srcW = cropW,
                    srcH = cropH,
                    preserveAspectRatio = true,
                    zIndex = b.vp.zIndex,
                ),
            )
        }
    }

    fun metrics(): Triple<Int, Int, Int> = synchronized(lock) {
        Triple(cols, rows, if (usingAlt) 0 else sbCount)
    }

    fun dumpVisibleText(): String = synchronized(lock) {
        unwrapRowRange(
            startRow = if (usingAlt) 0 else sbCount,
            endRowInclusive = (if (usingAlt) 0 else sbCount) + rows - 1,
        ).joinToString("\n") { it.text }.trimEnd()
    }

    /**
     * Extracts a frozen rich logical-line snapshot centered on [centerVirtualRow], automatically
     * unwrapping soft-wrapped rows (`VtRow.wrapped`), preserving full ANSI SGR style runs, and
     * resolving any OSC 8 hyperlinks (including the exact URI under [centerCol] if provided).
     *
     * Hard-bounded against runaway soft-wrapped output (minified JSON, binary/log dumps, huge diffs):
     * - Soft-wrap boundary expansion is capped at [MAX_WRAP_EXPAND_ROWS] rows in each direction
     * - Individual logical lines are capped at [MAX_SINGLE_LINE_CHARS] UTF-16 chars
     * - Total snapshot text is symmetrically budgeted around the focused line to [MAX_SNAPSHOT_CHARS]
     * - Total styled spans are budgeted to [MAX_SNAPSHOT_RUNS] so Compose never overflows its
     *   18-bit Constraints height ceiling (`262,142 px`) or exhausts memory.
     */
    fun extractLogicalSnapshot(
        centerVirtualRow: Int,
        centerCol: Int = -1,
        radiusRows: Int = 90,
        maxChars: Int = MAX_SNAPSHOT_CHARS,
        maxRuns: Int = MAX_SNAPSHOT_RUNS,
    ): VtLogicalTextSnapshot = synchronized(lock) {
        val sbSize = if (usingAlt) 0 else sbCount
        val total = sbSize + rows
        if (total <= 0) {
            return VtLogicalTextSnapshot(emptyList(), -1, "")
        }
        val clampedCenter = centerVirtualRow.coerceIn(0, total - 1)
        val focusedHyperlinkUri = if (centerCol >= 0) {
            val centerRow = rowAtVirtual(clampedCenter, sbSize)
            resolveHyperlink(centerRow.linkIdAt(centerCol))
        } else {
            null
        }
        val safeRadius = radiusRows.coerceIn(10, 160)
        var start = (clampedCenter - safeRadius).coerceAtLeast(0)
        var end = (clampedCenter + safeRadius).coerceAtMost(total - 1)
        var wasTruncated = start > 0 || end < total - 1

        // Expand slightly across wrapped boundaries, strictly bounded so a 10,000-row continuous
        // wrapped blob can NEVER pull the entire scrollback ring into a single Compose Text!
        var extraUp = 0
        while (start > 0 && extraUp < MAX_WRAP_EXPAND_ROWS && rowAtVirtual(start - 1, sbSize).wrapped) {
            start--
            extraUp++
        }
        if (start > 0 && rowAtVirtual(start - 1, sbSize).wrapped) wasTruncated = true

        var extraDown = 0
        while (end < total - 1 && extraDown < MAX_WRAP_EXPAND_ROWS && rowAtVirtual(end, sbSize).wrapped) {
            end++
            extraDown++
        }
        if (end < total - 1 && rowAtVirtual(end, sbSize).wrapped) wasTruncated = true

        val rawLines = unwrapRowRange(start, end, collectRuns = true)
        val allLines = ArrayList<VtLogicalLine>(rawLines.size)
        for (line in rawLines) {
            if (line.text.length > MAX_SINGLE_LINE_CHARS) {
                wasTruncated = true
                var cut = MAX_SINGLE_LINE_CHARS - 1
                if (cut > 0 && Character.isHighSurrogate(line.text[cut - 1])) cut--
                val truncatedText = line.text.substring(0, cut) + "…"
                allLines.add(
                    line.copy(
                        text = truncatedText,
                        runs = trimRunsToLength(line.runs, cut),
                    ),
                )
            } else {
                allLines.add(line)
            }
        }

        // Trim trailing blank rows after the last non-blank line while keeping focused line intact
        var lastUseful = allLines.indexOfLast { it.text.isNotEmpty() }
        val focusRawIdx = allLines.indexOfFirst { clampedCenter in it.startVirtualRow..it.endVirtualRow }
        if (focusRawIdx > lastUseful) lastUseful = focusRawIdx
        val trimmed = if (lastUseful >= 0) allLines.subList(0, lastUseful + 1) else emptyList()
        val rawFocusedIdx = if (focusRawIdx in trimmed.indices) focusRawIdx else trimmed.lastIndex

        // Symmetrically budget lines outward from the focused row so total chars stay safely below maxChars
        val charBudget = maxChars.coerceAtLeast(2_048)
        val budgeted: List<VtLogicalLine>
        val focusedIdx: Int
        if (trimmed.isEmpty()) {
            budgeted = emptyList()
            focusedIdx = -1
        } else {
            val anchor = rawFocusedIdx.coerceIn(0, trimmed.lastIndex)
            var lo = anchor
            var hi = anchor
            var usedChars = trimmed[anchor].text.length
            var stepUp = true
            while (lo > 0 || hi < trimmed.lastIndex) {
                val canUp = lo > 0 && usedChars + trimmed[lo - 1].text.length + 1 <= charBudget
                val canDown = hi < trimmed.lastIndex && usedChars + trimmed[hi + 1].text.length + 1 <= charBudget
                if (!canUp && !canDown) {
                    wasTruncated = true
                    break
                }
                if (stepUp && canUp) {
                    lo--
                    usedChars += trimmed[lo].text.length + 1
                } else if (!stepUp && canDown) {
                    hi++
                    usedChars += trimmed[hi].text.length + 1
                } else if (canUp) {
                    lo--
                    usedChars += trimmed[lo].text.length + 1
                } else {
                    hi++
                    usedChars += trimmed[hi].text.length + 1
                }
                stepUp = !stepUp
            }
            val sliced = trimmed.subList(lo, hi + 1)
            focusedIdx = anchor - lo
            budgeted = applyRunBudget(sliced, focusedIdx, maxRuns.coerceAtLeast(200))
        }

        val rawVisible = unwrapRowRange(sbSize, total - 1, collectRuns = false)
            .joinToString("\n") { it.text }
            .trimEnd()
        val visibleText = if (rawVisible.length > MAX_VISIBLE_SCREEN_CHARS) {
            rawVisible.take(MAX_VISIBLE_SCREEN_CHARS)
        } else {
            rawVisible
        }

        VtLogicalTextSnapshot(
            lines = budgeted,
            focusedLineIndex = focusedIdx,
            visibleScreenText = visibleText,
            focusedHyperlinkUri = focusedHyperlinkUri,
            wasTruncated = wasTruncated,
        )
    }

    private fun applyRunBudget(
        lines: List<VtLogicalLine>,
        focusedIdx: Int,
        maxRuns: Int,
    ): List<VtLogicalLine> {
        var totalRuns = 0
        for (l in lines) totalRuns += l.runs.size
        if (totalRuns <= maxRuns) return lines

        // Keep full ANSI styling closest to the user's long-pressed line; degrade distant noisy lines
        // while still preserving OSC 8 hyperlink spans everywhere.
        val keepFull = BooleanArray(lines.size)
        var used = 0
        val order = ArrayList<Int>(lines.size)
        val anchor = focusedIdx.coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        order.add(anchor)
        var d = 1
        while (anchor - d >= 0 || anchor + d < lines.size) {
            if (anchor + d < lines.size) order.add(anchor + d)
            if (anchor - d >= 0) order.add(anchor - d)
            d++
        }
        for (idx in order) {
            val count = lines[idx].runs.size
            if (used + count <= maxRuns) {
                keepFull[idx] = true
                used += count
            }
        }
        return lines.mapIndexed { idx, line ->
            if (keepFull[idx] || line.runs.isEmpty()) {
                line
            } else {
                val linkRuns = line.runs.filter { !it.hyperlinkUri.isNullOrBlank() }
                line.copy(runs = linkRuns)
            }
        }
    }

    private fun rowAtVirtual(virtualRow: Int, sbSize: Int): VtRow {
        return if (virtualRow < sbSize) {
            scrollbackAt(virtualRow)
        } else {
            grid[(virtualRow - sbSize).coerceIn(0, rows - 1)]
        }
    }

    private fun unwrapRowRange(startRow: Int, endRowInclusive: Int, collectRuns: Boolean = false): List<VtLogicalLine> {
        val sbSize = if (usingAlt) 0 else sbCount
        val total = sbSize + rows
        if (total <= 0 || startRow > endRowInclusive) return emptyList()
        val s = startRow.coerceIn(0, total - 1)
        val e = endRowInclusive.coerceIn(s, total - 1)
        val out = ArrayList<VtLogicalLine>((e - s + 1).coerceAtLeast(8))
        var r = s
        while (r <= e) {
            val lineStart = r
            if (!collectRuns) {
                val sb = StringBuilder(cols)
                while (true) {
                    val row = rowAtVirtual(r, sbSize)
                    if (row.wrapped && r < e) {
                        sb.append(row.toRawWidthString())
                        r++
                    } else {
                        sb.append(row.toPlainString())
                        break
                    }
                }
                out.add(VtLogicalLine(text = sb.toString().trimEnd(), startVirtualRow = lineStart, endVirtualRow = r))
            } else {
                val sb = StringBuilder(cols)
                val runs = ArrayList<VtStyledRun>(4)
                var curStart = 0
                var runFg = TerminalPalette.COLOR_DEFAULT
                var runBg = TerminalPalette.COLOR_DEFAULT
                var runAttrs = 0
                var runUri: String? = null
                var hasActiveRun = false

                while (true) {
                    val row = rowAtVirtual(r, sbSize)
                    val isWrappedIntermediate = row.wrapped && r < e
                    val limitExclusive = if (isWrappedIntermediate) {
                        row.cols
                    } else {
                        var lastNonSpace = row.cols - 1
                        while (lastNonSpace >= 0 &&
                            row.codepoints[lastNonSpace] == ' '.code &&
                            (row.attrs[lastNonSpace] and CellAttr.WIDE_CONT) == 0 &&
                            row.linkIdAt(lastNonSpace) == 0
                        ) {
                            lastNonSpace--
                        }
                        lastNonSpace + 1
                    }
                    val rowLinks = row.linkIds
                    for (col in 0 until limitExclusive) {
                        val rawAttr = row.attrs[col]
                        if ((rawAttr and CellAttr.WIDE_CONT) != 0) continue
                        val cp = row.codepoints[col]
                        if (cp == VtKittyDiacritics.PLACEHOLDER_CP || cp !in 0..0x10FFFF) continue

                        val styleAttr = rawAttr and STYLE_ATTR_MASK
                        val cellFg = row.fg[col]
                        val cellBg = row.bg[col]
                        val cellUri = if (rowLinks != null) resolveHyperlink(rowLinks[col]) else null
                        val charStart = sb.length
                        sb.appendCodePoint(cp)

                        if (!hasActiveRun) {
                            curStart = charStart
                            runFg = cellFg
                            runBg = cellBg
                            runAttrs = styleAttr
                            runUri = cellUri
                            hasActiveRun = true
                        } else if (cellFg != runFg || cellBg != runBg || styleAttr != runAttrs || cellUri != runUri) {
                            runs.add(VtStyledRun(curStart, charStart, runFg, runBg, runAttrs, runUri))
                            curStart = charStart
                            runFg = cellFg
                            runBg = cellBg
                            runAttrs = styleAttr
                            runUri = cellUri
                        }
                    }
                    if (isWrappedIntermediate) {
                        r++
                    } else {
                        break
                    }
                }
                if (hasActiveRun && sb.length > curStart) {
                    runs.add(VtStyledRun(curStart, sb.length, runFg, runBg, runAttrs, runUri))
                }
                val text = sb.toString().trimEnd()
                val trimmedRuns = trimRunsToLength(runs, text.length)
                out.add(VtLogicalLine(text = text, startVirtualRow = lineStart, endVirtualRow = r, runs = trimmedRuns))
            }
            r++
        }
        return out
    }

    private fun trimRunsToLength(runs: List<VtStyledRun>, maxLen: Int): List<VtStyledRun> {
        if (maxLen <= 0 || runs.isEmpty()) return emptyList()
        val last = runs.last()
        if (last.endChar <= maxLen) return runs
        val out = ArrayList<VtStyledRun>(runs.size)
        for (run in runs) {
            if (run.startChar >= maxLen) break
            val end = run.endChar.coerceAtMost(maxLen)
            if (end > run.startChar) {
                out.add(if (end == run.endChar) run else run.copy(endChar = end))
            }
        }
        return out
    }

    private fun internHyperlink(uri: String): Int {
        if (uri.isEmpty() || uri.length > MAX_HYPERLINK_LENGTH) return 0
        hyperlinkIndex[uri]?.let { return it }
        if (hyperlinkList.size >= MAX_HYPERLINKS) return 0
        hyperlinkList.add(uri)
        val id = hyperlinkList.size
        hyperlinkIndex[uri] = id
        return id
    }

    private fun resolveHyperlink(linkId: Int): String? {
        if (linkId <= 0 || linkId > hyperlinkList.size) return null
        return hyperlinkList[linkId - 1]
    }

    private fun scrollbackAt(index: Int): VtRow {
        if (index !in 0 until sbCount) return VtRow(cols)
        val ringIdx = (sbHead + index) % sbCapacity
        return sbRing[ringIdx] ?: VtRow(cols)
    }

    private fun clearScrollback() {
        for (i in 0 until sbCount) {
            sbRing[(sbHead + i) % sbCapacity] = null
        }
        sbHead = 0
        sbCount = 0
    }

    private fun resizeGrid(old: Array<VtRow>, newCols: Int, newRows: Int, pushToScrollback: Boolean): Array<VtRow> {
        val oldRows = old.size
        val resized = Array(newRows) { VtRow(newCols) }
        if (newRows >= oldRows) {
            for (r in 0 until oldRows) {
                old[r].resize(newCols)
                resized[r] = old[r]
            }
        } else {
            val overflow = (curRow - (newRows - 1)).coerceAtLeast(0).coerceAtMost(oldRows - newRows)
            if (pushToScrollback && overflow > 0) {
                for (r in 0 until overflow) pushScrollback(old[r].copyOf())
                scrolledOutTotal += overflow
                imageStore.pruneMainBefore(scrolledOutTotal - sbCount)
            }
            for (r in 0 until newRows) {
                val src = old[r + overflow]
                src.resize(newCols)
                resized[r] = src
            }
            if (pushToScrollback) curRow = (curRow - overflow).coerceIn(0, newRows - 1)
        }
        return resized
    }

    private fun processByte(b: Int) {
        // CAN (0x18) / SUB (0x1A) abort any half-parsed escape sequence (used by hc 0.1.16+ first-paint)
        if (b == 0x18 || b == 0x1A) {
            state = ParseState.GROUND
            utf8Remaining = 0
            csiBuf.setLength(0)
            oscLen = 0
            oscLargeBuf = null
            oscOverflowed = false
            apcBuf = null
            apcOverflowed = false
            dcsParams.setLength(0)
            dcsBuf = null
            dcsOverflowed = false
            return
        }

        if (state == ParseState.GROUND && utf8Remaining > 0) {
            if ((b and 0xC0) == 0x80) {
                utf8Cp = (utf8Cp shl 6) or (b and 0x3F)
                utf8Remaining--
                if (utf8Remaining == 0) {
                    putCodePoint(utf8Cp)
                }
                return
            } else {
                // Invalid continuation byte: emit replacement & reprocess byte
                utf8Remaining = 0
                putCodePoint(0xFFFD)
            }
        }

        when (state) {
            ParseState.GROUND -> processGround(b)
            ParseState.ESC -> processEsc(b)
            ParseState.ESC_INTERMEDIATE -> processEscIntermediate(b)
            ParseState.CSI_ENTRY -> processCsi(b)
            ParseState.OSC_STRING -> processOsc(b)
            ParseState.OSC_ESC -> {
                if (b == '\\'.code) {
                    finishOsc()
                    state = ParseState.GROUND
                } else {
                    appendOscByte(0x1B)
                    state = ParseState.OSC_STRING
                    processOsc(b)
                }
            }
            ParseState.APC_START -> {
                if (b == 'G'.code) {
                    apcBuf = ByteArrayOutputStream(2048)
                    apcOverflowed = false
                    state = ParseState.APC_KITTY
                } else if (b == 0x1B) {
                    state = ParseState.IGNORE_ST_ESC
                } else {
                    state = ParseState.IGNORE_ST
                }
            }
            ParseState.APC_KITTY -> {
                if (b == 0x1B) {
                    state = ParseState.APC_KITTY_ESC
                } else if (!apcOverflowed) {
                    val buf = apcBuf
                    if (buf != null && buf.size() < VtImageStore.MAX_STREAM_GRAPHIC_BYTES) {
                        buf.write(b)
                    } else {
                        apcOverflowed = true
                        apcBuf = null
                    }
                }
            }
            ParseState.APC_KITTY_ESC -> {
                if (b == '\\'.code) {
                    val payload = if (!apcOverflowed) apcBuf?.toByteArray() else null
                    apcBuf = null
                    apcOverflowed = false
                    state = ParseState.GROUND
                    if (payload != null) handleKittyGraphics(payload)
                } else {
                    if (!apcOverflowed) {
                        val buf = apcBuf
                        if (buf != null && buf.size() + 2 <= VtImageStore.MAX_STREAM_GRAPHIC_BYTES) {
                            buf.write(0x1B)
                            buf.write(b)
                        } else {
                            apcOverflowed = true
                            apcBuf = null
                        }
                    }
                    state = if (b == 0x1B) ParseState.APC_KITTY_ESC else ParseState.APC_KITTY
                }
            }
            ParseState.DCS_START -> {
                when {
                    b == 'q'.code -> {
                        dcsBuf = ByteArrayOutputStream(4096)
                        dcsOverflowed = false
                        state = ParseState.DCS_SIXEL
                    }
                    (b in '0'.code..'9'.code) || b == ';'.code -> {
                        if (dcsParams.length < 32) dcsParams.append(b.toChar())
                    }
                    b == 0x1B -> state = ParseState.IGNORE_ST_ESC
                    else -> {
                        dcsParams.setLength(0)
                        state = ParseState.IGNORE_ST
                    }
                }
            }
            ParseState.DCS_SIXEL -> {
                if (b == 0x1B) {
                    state = ParseState.DCS_SIXEL_ESC
                } else if (!dcsOverflowed) {
                    val buf = dcsBuf
                    if (buf != null && buf.size() < VtImageStore.MAX_STREAM_GRAPHIC_BYTES) {
                        buf.write(b)
                    } else {
                        dcsOverflowed = true
                        dcsBuf = null
                    }
                }
            }
            ParseState.DCS_SIXEL_ESC -> {
                if (b == '\\'.code) {
                    val payload = if (!dcsOverflowed) dcsBuf?.toByteArray() else null
                    val paramsStr = dcsParams.toString()
                    dcsParams.setLength(0)
                    dcsBuf = null
                    dcsOverflowed = false
                    state = ParseState.GROUND
                    if (payload != null) handleSixelGraphics(paramsStr, payload)
                } else {
                    state = if (b == 0x1B) ParseState.DCS_SIXEL_ESC else ParseState.DCS_SIXEL
                }
            }
            ParseState.IGNORE_ST -> {
                if (b == 0x1B) state = ParseState.IGNORE_ST_ESC
            }
            ParseState.IGNORE_ST_ESC -> {
                state = if (b == '\\'.code) ParseState.GROUND else ParseState.IGNORE_ST
            }
        }
    }

    private fun processGround(b: Int) {
        when {
            b == 0x1B -> {
                state = ParseState.ESC
                escIntermediate = '\u0000'
            }
            b == 0x07 -> { /* BEL */ }
            b == 0x08 -> { // BS
                pendingWrap = false
                if (curCol > 0) curCol--
            }
            b == 0x09 -> { // TAB
                pendingWrap = false
                curCol = ((curCol / 8) + 1) * 8
                if (curCol >= cols) curCol = cols - 1
            }
            b == 0x0A || b == 0x0B || b == 0x0C -> lineFeed()
            b == 0x0D -> {
                pendingWrap = false
                curCol = 0
            }
            b < 0x20 || b == 0x7F -> { /* ignore other C0 */ }
            b < 0x80 -> putCodePoint(b)
            (b and 0xE0) == 0xC0 -> {
                utf8Cp = b and 0x1F
                utf8Remaining = 1
            }
            (b and 0xF0) == 0xE0 -> {
                utf8Cp = b and 0x0F
                utf8Remaining = 2
            }
            (b and 0xF8) == 0xF0 -> {
                utf8Cp = b and 0x07
                utf8Remaining = 3
            }
            else -> putCodePoint(0xFFFD)
        }
    }

    private fun processEsc(b: Int) {
        when (b) {
            '['.code -> {
                csiBuf.setLength(0)
                state = ParseState.CSI_ENTRY
            }
            ']'.code -> {
                oscLen = 0
                oscLargeBuf = null
                oscOverflowed = false
                state = ParseState.OSC_STRING
            }
            '_'.code -> {
                state = ParseState.APC_START
            }
            'P'.code -> {
                dcsParams.setLength(0)
                state = ParseState.DCS_START
            }
            '^'.code, 'X'.code -> {
                // PM, SOS -> ignore until ST
                state = ParseState.IGNORE_ST
            }
            '7'.code -> {
                savedRow = curRow
                savedCol = curCol
                state = ParseState.GROUND
            }
            '8'.code -> {
                curRow = savedRow.coerceIn(0, rows - 1)
                curCol = savedCol.coerceIn(0, cols - 1)
                pendingWrap = false
                state = ParseState.GROUND
            }
            'D'.code -> {
                lineFeed()
                state = ParseState.GROUND
            }
            'E'.code -> {
                curCol = 0
                lineFeed()
                state = ParseState.GROUND
            }
            'M'.code -> {
                reverseIndex()
                state = ParseState.GROUND
            }
            'c'.code -> {
                hardResetInternal()
                state = ParseState.GROUND
            }
            '('.code, ')'.code, '*'.code, '+'.code, '#'.code, ' '.code -> {
                escIntermediate = b.toChar()
                state = ParseState.ESC_INTERMEDIATE
            }
            else -> state = ParseState.GROUND
        }
    }

    private fun processEscIntermediate(b: Int) {
        if (b in 0x20..0x2F) return
        state = ParseState.GROUND
    }

    private fun processCsi(b: Int) {
        when {
            b == 0x1B -> {
                state = ParseState.ESC
            }
            b in 0x00..0x1F -> {
                // Execute C0 inline inside CSI
                when (b) {
                    0x08 -> if (curCol > 0) curCol--
                    0x0A, 0x0B, 0x0C -> lineFeed()
                    0x0D -> curCol = 0
                }
            }
            b in 0x40..0x7E -> {
                executeCsi(csiBuf.toString(), b.toChar())
                csiBuf.setLength(0)
                state = ParseState.GROUND
            }
            else -> {
                if (csiBuf.length < 256) csiBuf.append(b.toChar())
            }
        }
    }

    private fun processOsc(b: Int) {
        when (b) {
            0x07 -> {
                finishOsc()
                state = ParseState.GROUND
            }
            0x1B -> state = ParseState.OSC_ESC
            else -> appendOscByte(b)
        }
    }

    private fun appendOscByte(b: Int) {
        if (oscOverflowed) return
        val large = oscLargeBuf
        if (large != null) {
            if (large.size() < VtImageStore.MAX_STREAM_GRAPHIC_BYTES) {
                large.write(b)
            } else {
                oscOverflowed = true
                oscLargeBuf = null
            }
            return
        }
        if (oscLen < oscBytes.size) {
            oscBytes[oscLen++] = b.toByte()
            // Promote ONLY iTerm2 OSC 1337 File= payloads to unbounded streaming buffer (0 alloc for normal OSC!)
            if (oscLen == ITERM2_OSC_PREFIX.size && matchesIterm2Prefix()) {
                val promoted = ByteArrayOutputStream(8192)
                promoted.write(oscBytes, 0, oscLen)
                oscLargeBuf = promoted
            }
        }
    }

    private fun matchesIterm2Prefix(): Boolean {
        for (i in ITERM2_OSC_PREFIX.indices) {
            if (oscBytes[i] != ITERM2_OSC_PREFIX[i]) return false
        }
        return true
    }

    private fun finishOsc() {
        val large = oscLargeBuf
        oscLargeBuf = null
        val overflowed = oscOverflowed
        oscOverflowed = false
        if (overflowed) {
            oscLen = 0
            return
        }
        if (large != null) {
            oscLen = 0
            val bytes = large.toByteArray()
            if (bytes.size > ITERM2_OSC_PREFIX.size) {
                handleIterm2Osc1337(bytes)
            }
            return
        }
        val raw = if (oscLen > 0) String(oscBytes, 0, oscLen, Charsets.UTF_8) else ""
        oscLen = 0
        val sep = raw.indexOf(';')
        if (sep <= 0) return
        when (raw.substring(0, sep)) {
            "0", "2" -> {
                windowTitle = raw.substring(sep + 1).trim()
            }
            "8" -> {
                // OSC 8 ; params ; URI (ST | BEL) — empty URI closes the active hyperlink
                val secondSep = raw.indexOf(';', sep + 1)
                if (secondSep >= 0) {
                    val uri = raw.substring(secondSep + 1).trim()
                    curLinkId = if (uri.isEmpty()) 0 else internHyperlink(uri)
                }
            }
        }
    }

    // ---- Terminal Image Graphics Handlers (Kitty APC / iTerm2 OSC 1337 / Sixel DCS) ----

    private fun handleKittyGraphics(raw: ByteArray) {
        if (raw.isEmpty()) return
        var semiIdx = -1
        for (i in raw.indices) {
            if (raw[i] == ';'.code.toByte()) {
                semiIdx = i
                break
            }
        }
        val ctrlStr = if (semiIdx >= 0) {
            String(raw, 0, semiIdx, Charsets.US_ASCII)
        } else {
            String(raw, 0, raw.size, Charsets.US_ASCII)
        }
        val chunkParams = parseKittyParams(ctrlStr)
        val payloadOff = if (semiIdx >= 0) semiIdx + 1 else raw.size
        val payloadLen = (raw.size - payloadOff).coerceAtLeast(0)
        val moreChunks = chunkParams["m"] == "1"

        val params: Map<String, String>
        val base64Payload: String
        val pending = imageStore.pendingKitty
        if (pending != null) {
            if (payloadLen > 0 && pending.payload.size() + payloadLen <= VtImageStore.MAX_STREAM_GRAPHIC_BYTES) {
                pending.payload.write(raw, payloadOff, payloadLen)
            }
            if (moreChunks) return
            imageStore.pendingKitty = null
            val merged = LinkedHashMap<String, String>(pending.params)
            for ((k, v) in chunkParams) {
                if (k != "m") merged.putIfAbsent(k, v)
            }
            params = merged
            base64Payload = pending.payload.toString(Charsets.US_ASCII.name())
        } else if (moreChunks) {
            val transfer = PendingKittyTransfer(LinkedHashMap(chunkParams))
            if (payloadLen > 0) transfer.payload.write(raw, payloadOff, payloadLen)
            imageStore.pendingKitty = transfer
            return
        } else {
            params = chunkParams
            base64Payload = if (payloadLen > 0) String(raw, payloadOff, payloadLen, Charsets.US_ASCII) else ""
        }

        val action = params["a"]?.firstOrNull() ?: 't'
        val imageId = params["i"]?.toIntOrNull() ?: 0
        val imageNumber = params["I"]?.toIntOrNull() ?: 0
        val placementId = params["p"]?.toIntOrNull() ?: 0

        when (action) {
            'q' -> return // Query (handled on PTY side by herdr-core)
            'd' -> {
                val dMode = params["d"]?.firstOrNull() ?: 'a'
                imageStore.deleteKitty(
                    modeChar = dMode,
                    imageId = imageId,
                    imageNumber = imageNumber,
                    placementId = placementId,
                    xParam = params["x"]?.toIntOrNull() ?: 0,
                    yParam = params["y"]?.toIntOrNull() ?: 0,
                    zParam = params["z"]?.toIntOrNull() ?: 0,
                    usingAlt = usingAlt,
                    screenTopAbsRow = scrolledOutTotal,
                    screenRows = rows,
                    curRow = curRow,
                    curCol = curCol,
                )
            }
            'p' -> {
                val asset = imageStore.resolveKittyAsset(imageId, imageNumber) ?: return
                placeKittyAsset(asset, params, placementId)
            }
            't', 'T' -> {
                val medium = params["t"]?.firstOrNull() ?: 'd'
                if (medium != 'd') return // Only direct inline payloads can traverse remote SSH/hc streams
                var decoded = VtImageStore.decodeBase64Safe(base64Payload) ?: return
                if (params["o"] == "z") {
                    decoded = VtImageStore.inflateZlibSafe(decoded) ?: return
                }
                if (decoded.isEmpty() || decoded.size > VtImageStore.MAX_SINGLE_IMAGE_BYTES) return

                val fmtCode = params["f"]?.toIntOrNull() ?: 32
                val asset: VtImageAsset = when (fmtCode) {
                    100 -> {
                        val meta = VtImageHeaderParser.inspect(decoded)
                        val w = meta?.widthPx ?: params["s"]?.toIntOrNull() ?: 0
                        val h = meta?.heightPx ?: params["v"]?.toIntOrNull() ?: 0
                        if (w <= 0 || h <= 0) return
                        VtImageAsset(
                            uid = VtImageStore.nextUid(),
                            kittyId = imageId,
                            kittyNumber = imageNumber,
                            protocol = VtImageProtocol.KITTY,
                            format = VtImageFormat.ENCODED,
                            data = decoded,
                            widthPx = w,
                            heightPx = h,
                            mimeHint = meta?.mime ?: "image/png",
                        )
                    }
                    32, 24 -> {
                        val w = params["s"]?.toIntOrNull() ?: 0
                        val h = params["v"]?.toIntOrNull() ?: 0
                        val bpp = if (fmtCode == 32) 4 else 3
                        if (w <= 0 || h <= 0 || w.toLong() * h.toLong() * bpp > decoded.size) return
                        VtImageAsset(
                            uid = VtImageStore.nextUid(),
                            kittyId = imageId,
                            kittyNumber = imageNumber,
                            protocol = VtImageProtocol.KITTY,
                            format = if (fmtCode == 32) VtImageFormat.RGBA_8888 else VtImageFormat.RGB_888,
                            data = decoded,
                            widthPx = w,
                            heightPx = h,
                            mimeHint = if (fmtCode == 32) "image/rgba" else "image/rgb",
                        )
                    }
                    else -> return
                }

                imageStore.putAsset(asset)
                if (action == 'T') {
                    placeKittyAsset(asset, params, placementId)
                }
            }
        }
    }

    private fun placeKittyAsset(asset: VtImageAsset, params: Map<String, String>, placementId: Int) {
        val isVirtual = params["U"] == "1"
        val srcX = (params["x"]?.toIntOrNull() ?: 0).coerceIn(0, (asset.widthPx - 1).coerceAtLeast(0))
        val srcY = (params["y"]?.toIntOrNull() ?: 0).coerceIn(0, (asset.heightPx - 1).coerceAtLeast(0))
        val rawSrcW = (params["w"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val rawSrcH = (params["h"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val effSrcW = if (rawSrcW > 0) rawSrcW.coerceAtMost(asset.widthPx - srcX) else (asset.widthPx - srcX).coerceAtLeast(1)
        val effSrcH = if (rawSrcH > 0) rawSrcH.coerceAtMost(asset.heightPx - srcY) else (asset.heightPx - srcY).coerceAtLeast(1)

        val reqCols = params["c"]?.toIntOrNull() ?: 0
        val reqRows = params["r"]?.toIntOrNull() ?: 0
        val (placeCols, placeRows) = VtImageStore.computeCells(
            srcW = effSrcW,
            srcH = effSrcH,
            reqCols = reqCols,
            reqRows = reqRows,
            cellW = cellWidthPx,
            cellH = cellHeightPx,
            termCols = cols,
            termRows = rows,
        )

        val anchorAbsRow = if (usingAlt) curRow.toLong() else scrolledOutTotal + curRow
        val startCol = curCol.coerceIn(0, (cols - 1).coerceAtLeast(0))
        val placement = VtImagePlacement(
            placementUid = VtImageStore.nextUid(),
            assetUid = asset.uid,
            kittyImageId = asset.kittyId,
            kittyPlacementId = placementId,
            kittyNumber = asset.kittyNumber,
            anchorAbsRow = anchorAbsRow,
            startCol = startCol,
            cols = placeCols,
            rows = placeRows,
            cellOffsetX = (params["X"]?.toIntOrNull() ?: 0).coerceAtLeast(0),
            cellOffsetY = (params["Y"]?.toIntOrNull() ?: 0).coerceAtLeast(0),
            srcX = srcX,
            srcY = srcY,
            srcW = if (rawSrcW > 0) effSrcW else 0,
            srcH = if (rawSrcH > 0) effSrcH else 0,
            preserveAspectRatio = true,
            zIndex = params["z"]?.toIntOrNull() ?: 0,
            isVirtual = isVirtual,
        )
        imageStore.addPlacement(placement, usingAlt = usingAlt)

        // Move cursor per Kitty spec unless virtual placement (U=1) or stationary flag (C=1)
        if (!isVirtual && params["C"] != "1") {
            advanceCursorAfterInlineImage(startCol = startCol, placeCols = placeCols, placeRows = placeRows)
        }
    }

    private fun handleIterm2Osc1337(raw: ByteArray) {
        // Format: 1337;File=<k=v;...>:<base64>
        var colonIdx = -1
        for (i in ITERM2_OSC_PREFIX.size until raw.size) {
            if (raw[i] == ':'.code.toByte()) {
                colonIdx = i
                break
            }
        }
        if (colonIdx < 0) return
        val argsStr = String(raw, ITERM2_OSC_PREFIX.size, colonIdx - ITERM2_OSC_PREFIX.size, Charsets.UTF_8)
        val args = HashMap<String, String>(6)
        if (argsStr.isNotEmpty()) {
            for (part in argsStr.split(';')) {
                val eq = part.indexOf('=')
                if (eq > 0) {
                    args[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
                }
            }
        }
        if (args["inline"] != "1") return

        val b64 = String(raw, colonIdx + 1, raw.size - colonIdx - 1, Charsets.US_ASCII)
        val decoded = VtImageStore.decodeBase64Safe(b64) ?: return
        if (decoded.isEmpty() || decoded.size > VtImageStore.MAX_SINGLE_IMAGE_BYTES) return
        val meta = VtImageHeaderParser.inspect(decoded) ?: return

        val reqCols = parseIterm2Dimension(args["width"], isWidth = true)
        val reqRows = parseIterm2Dimension(args["height"], isWidth = false)
        val preserveAspect = args["preserveAspectRatio"] != "0"
        val (placeCols, placeRows) = VtImageStore.computeCells(
            srcW = meta.widthPx,
            srcH = meta.heightPx,
            reqCols = reqCols,
            reqRows = reqRows,
            cellW = cellWidthPx,
            cellH = cellHeightPx,
            termCols = cols,
            termRows = rows,
        )
        val fileName = args["name"]?.takeIf { it.isNotBlank() }?.let { rawName ->
            VtImageStore.decodeBase64Safe(rawName)?.toString(Charsets.UTF_8)?.take(120)
        }
        val asset = VtImageAsset(
            uid = VtImageStore.nextUid(),
            kittyId = 0,
            kittyNumber = 0,
            protocol = VtImageProtocol.ITERM2,
            format = VtImageFormat.ENCODED,
            data = decoded,
            widthPx = meta.widthPx,
            heightPx = meta.heightPx,
            fileName = fileName,
            mimeHint = meta.mime,
        )
        imageStore.putAsset(asset)

        val startCol = curCol.coerceIn(0, (cols - 1).coerceAtLeast(0))
        val anchorAbsRow = if (usingAlt) curRow.toLong() else scrolledOutTotal + curRow
        imageStore.addPlacement(
            VtImagePlacement(
                placementUid = VtImageStore.nextUid(),
                assetUid = asset.uid,
                anchorAbsRow = anchorAbsRow,
                startCol = startCol,
                cols = placeCols,
                rows = placeRows,
                preserveAspectRatio = preserveAspect,
            ),
            usingAlt = usingAlt,
        )
        advanceCursorAfterInlineImage(startCol = startCol, placeCols = placeCols, placeRows = placeRows)
    }

    private fun handleSixelGraphics(paramsStr: String, raw: ByteArray) {
        val decoded = VtSixelDecoder.decode(paramsStr, raw) ?: return
        val asset = VtImageAsset(
            uid = VtImageStore.nextUid(),
            kittyId = 0,
            kittyNumber = 0,
            protocol = VtImageProtocol.SIXEL,
            format = VtImageFormat.RGBA_8888,
            data = decoded.rgbaBytes,
            widthPx = decoded.widthPx,
            heightPx = decoded.heightPx,
            mimeHint = "image/rgba",
        )
        imageStore.putAsset(asset)

        val (placeCols, placeRows) = VtImageStore.computeCells(
            srcW = decoded.widthPx,
            srcH = decoded.heightPx,
            reqCols = 0,
            reqRows = 0,
            cellW = cellWidthPx,
            cellH = cellHeightPx,
            termCols = cols,
            termRows = rows,
        )
        val startCol = curCol.coerceIn(0, (cols - 1).coerceAtLeast(0))
        val anchorAbsRow = if (usingAlt) curRow.toLong() else scrolledOutTotal + curRow
        imageStore.addPlacement(
            VtImagePlacement(
                placementUid = VtImageStore.nextUid(),
                assetUid = asset.uid,
                anchorAbsRow = anchorAbsRow,
                startCol = startCol,
                cols = placeCols,
                rows = placeRows,
                preserveAspectRatio = true,
            ),
            usingAlt = usingAlt,
        )
        // Standard Sixel cursor advance: move cursor to column 0 on the row below the graphic
        pendingWrap = false
        for (i in 0 until placeRows) lineFeed()
        curCol = 0
    }

    private fun advanceCursorAfterInlineImage(startCol: Int, placeCols: Int, placeRows: Int) {
        pendingWrap = false
        val down = (placeRows - 1).coerceAtLeast(0)
        for (i in 0 until down) lineFeed()
        val nextCol = startCol + placeCols
        if (nextCol >= cols) {
            curCol = (cols - 1).coerceAtLeast(0)
            pendingWrap = true
        } else {
            curCol = nextCol
        }
    }

    private fun parseKittyParams(ctrl: String): Map<String, String> {
        if (ctrl.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(8)
        var start = 0
        val len = ctrl.length
        while (start < len) {
            var end = ctrl.indexOf(',', start)
            if (end < 0) end = len
            val eq = ctrl.indexOf('=', start)
            if (eq in (start + 1) until end) {
                out[ctrl.substring(start, eq)] = ctrl.substring(eq + 1, end)
            }
            start = end + 1
        }
        return out
    }

    private fun parseIterm2Dimension(raw: String?, isWidth: Boolean): Int {
        val s = raw?.trim()?.lowercase().orEmpty()
        if (s.isEmpty() || s == "auto") return 0
        return when {
            s.endsWith("px") -> {
                val px = s.removeSuffix("px").toDoubleOrNull() ?: return 0
                val unit = (if (isWidth) cellWidthPx else cellHeightPx).coerceAtLeast(4)
                ceil(px / unit).toInt().coerceAtLeast(1)
            }
            s.endsWith("%") -> {
                val pct = s.removeSuffix("%").toDoubleOrNull() ?: return 0
                val span = if (isWidth) cols else rows
                (span * pct / 100.0).roundToInt().coerceAtLeast(1)
            }
            else -> s.toIntOrNull()?.coerceAtLeast(0) ?: 0
        }
    }

    private fun putCodePoint(cp: Int) {
        val w = CharWidth.wcwidth(cp)
        if (w == 0) {
            val dIdx = VtKittyDiacritics.indexOf(cp)
            if (dIdx >= 0 && lastPlaceholderRow == curRow && lastPlaceholderCol in 0 until cols) {
                val row = grid[lastPlaceholderRow]
                if (row.codepoints[lastPlaceholderCol] == VtKittyDiacritics.PLACEHOLDER_CP) {
                    val cur = row.kittyPlaceholderAt(lastPlaceholderCol)
                    val cnt = VtKittyDiacritics.unpackCount(cur)
                    if (cnt < 3) {
                        var pRow = VtKittyDiacritics.unpackRow(cur)
                        var pCol = VtKittyDiacritics.unpackCol(cur)
                        var pMsb = VtKittyDiacritics.unpackMsb(cur)
                        when (cnt) {
                            0 -> pRow = dIdx
                            1 -> pCol = dIdx
                            2 -> pMsb = dIdx
                        }
                        row.setKittyPlaceholder(
                            lastPlaceholderCol,
                            VtKittyDiacritics.pack(pRow, pCol, pMsb, cnt + 1),
                            row.underlineColorAt(lastPlaceholderCol),
                        )
                    }
                }
            }
            return
        }

        if (pendingWrap) {
            if (autoWrapMode) {
                grid[curRow].wrapped = true
                curCol = 0
                lineFeed()
            }
            pendingWrap = false
        }

        if (w == 2 && curCol == cols - 1) {
            if (autoWrapMode) {
                grid[curRow].setCell(curCol, ' '.code, curFg, curBg, 0)
                grid[curRow].wrapped = true
                curCol = 0
                lineFeed()
            } else {
                return
            }
        }

        val row = grid[curRow]
        val writtenCol = curCol
        // Clear orphaned half if overwriting a previous wide char
        if ((row.attrs[curCol] and CellAttr.WIDE_CONT) != 0 && curCol > 0) {
            row.setCell(curCol - 1, ' '.code, curFg, curBg, 0)
        }
        if ((row.attrs[curCol] and CellAttr.WIDE) != 0 && curCol + 1 < cols) {
            row.setCell(curCol + 1, ' '.code, curFg, curBg, 0)
        }

        if (w == 2) {
            lastPlaceholderRow = -1
            lastPlaceholderCol = -1
            row.setCell(curCol, cp, curFg, curBg, curAttrs or CellAttr.WIDE, curLinkId)
            if (curCol + 1 < cols) {
                if ((row.attrs[curCol + 1] and CellAttr.WIDE) != 0 && curCol + 2 < cols) {
                    row.setCell(curCol + 2, ' '.code, curFg, curBg, 0)
                }
                row.setCell(curCol + 1, ' '.code, curFg, curBg, curAttrs or CellAttr.WIDE_CONT, curLinkId)
            }
            if (curCol + 2 >= cols) {
                curCol = cols - 1
                pendingWrap = true
            } else {
                curCol += 2
            }
        } else {
            row.setCell(curCol, cp, curFg, curBg, curAttrs, curLinkId)
            if (cp == VtKittyDiacritics.PLACEHOLDER_CP) {
                row.setKittyPlaceholder(
                    writtenCol,
                    VtKittyDiacritics.pack(
                        VtKittyDiacritics.UNSPECIFIED_COORD,
                        VtKittyDiacritics.UNSPECIFIED_COORD,
                        0,
                        0,
                    ),
                    curUnderlineColor,
                )
                lastPlaceholderRow = curRow
                lastPlaceholderCol = writtenCol
            } else {
                lastPlaceholderRow = -1
                lastPlaceholderCol = -1
            }
            if (curCol + 1 >= cols) {
                pendingWrap = true
            } else {
                curCol++
            }
        }
    }

    private fun lineFeed() {
        pendingWrap = false
        if (curRow == scrollBottom) {
            scrollUp(1)
        } else if (curRow < rows - 1) {
            curRow++
        }
    }

    private fun reverseIndex() {
        pendingWrap = false
        if (curRow == scrollTop) {
            scrollDown(1)
        } else if (curRow > 0) {
            curRow--
        }
    }

    private fun scrollUp(lines: Int) {
        val n = lines.coerceAtLeast(1).coerceAtMost(scrollBottom - scrollTop + 1)
        val g = grid
        val recordScrollback = !usingAlt && scrollTop == 0 && scrollBottom == rows - 1
        if (recordScrollback) {
            for (i in 0 until n) pushScrollback(g[i].copyOf())
            scrolledOutTotal += n
            imageStore.pruneMainBefore(scrolledOutTotal - sbCount)
        } else {
            val base = if (usingAlt) 0L else scrolledOutTotal
            imageStore.shiftPlacementsInRegion(usingAlt, base + scrollTop, base + scrollBottom, -n)
        }
        for (r in scrollTop..(scrollBottom - n)) {
            g[r] = g[r + n]
        }
        for (r in (scrollBottom - n + 1)..scrollBottom) {
            g[r] = VtRow(cols).also { it.clear(fillBg = curBg) }
        }
    }

    private fun scrollDown(lines: Int) {
        val n = lines.coerceAtLeast(1).coerceAtMost(scrollBottom - scrollTop + 1)
        val g = grid
        val base = if (usingAlt) 0L else scrolledOutTotal
        imageStore.shiftPlacementsInRegion(usingAlt, base + scrollTop, base + scrollBottom, n)
        for (r in scrollBottom downTo (scrollTop + n)) {
            g[r] = g[r - n]
        }
        for (r in scrollTop until (scrollTop + n)) {
            g[r] = VtRow(cols).also { it.clear(fillBg = curBg) }
        }
    }

    private fun pushScrollback(row: VtRow) {
        if (sbCapacity <= 0) return
        if (sbCount < sbCapacity) {
            sbRing[(sbHead + sbCount) % sbCapacity] = row
            sbCount++
        } else {
            sbRing[sbHead] = row
            sbHead = (sbHead + 1) % sbCapacity
        }
    }

    private fun executeCsi(rawParams: String, finalChar: Char) {
        // DECSTR soft terminal reset: ESC [ ! p
        if (rawParams == "!" && finalChar == 'p') {
            softResetInternal()
            return
        }
        // Private DEC modes: ESC [ ? ... h / l
        if (rawParams.startsWith("?")) {
            if (finalChar == 'h' || finalChar == 'l') {
                val enable = finalChar == 'h'
                for (mode in parseIntParams(rawParams.substring(1))) {
                    setPrivateMode(mode, enable)
                }
            }
            return
        }
        // Ignore '>' or '=' kitty/secondary DA sequences cleanly
        if (rawParams.startsWith(">") || rawParams.startsWith("=")) return

        val params = parseIntParams(rawParams)
        fun p(idx: Int, def: Int): Int = params.getOrNull(idx)?.takeIf { it > 0 } ?: def
        fun p0(idx: Int): Int = params.getOrNull(idx) ?: 0

        when (finalChar) {
            'A' -> { pendingWrap = false; curRow = (curRow - p(0, 1)).coerceAtLeast(scrollTop) }
            'B', 'e' -> { pendingWrap = false; curRow = (curRow + p(0, 1)).coerceAtMost(scrollBottom) }
            'C', 'a' -> { pendingWrap = false; curCol = (curCol + p(0, 1)).coerceAtMost(cols - 1) }
            'D' -> { pendingWrap = false; curCol = (curCol - p(0, 1)).coerceAtLeast(0) }
            'E' -> { pendingWrap = false; curCol = 0; curRow = (curRow + p(0, 1)).coerceAtMost(scrollBottom) }
            'F' -> { pendingWrap = false; curCol = 0; curRow = (curRow - p(0, 1)).coerceAtLeast(scrollTop) }
            'G', '`' -> { pendingWrap = false; curCol = (p(0, 1) - 1).coerceIn(0, cols - 1) }
            'd' -> { pendingWrap = false; curRow = (p(0, 1) - 1).coerceIn(0, rows - 1) }
            'H', 'f' -> {
                pendingWrap = false
                curRow = (p(0, 1) - 1).coerceIn(0, rows - 1)
                curCol = (p(1, 1) - 1).coerceIn(0, cols - 1)
            }
            'J' -> eraseDisplay(p0(0))
            'K' -> eraseLine(p0(0))
            'X' -> {
                val n = p(0, 1)
                grid[curRow].clear(curCol, (curCol + n).coerceAtMost(cols), curBg)
            }
            '@' -> grid[curRow].insertChars(curCol, p(0, 1), curBg)
            'P' -> grid[curRow].deleteChars(curCol, p(0, 1), curBg)
            'L' -> if (curRow in scrollTop..scrollBottom) {
                val savedTop = scrollTop
                scrollTop = curRow
                scrollDown(p(0, 1))
                scrollTop = savedTop
            }
            'M' -> if (curRow in scrollTop..scrollBottom) {
                val savedTop = scrollTop
                scrollTop = curRow
                scrollUp(p(0, 1))
                scrollTop = savedTop
            }
            'S' -> scrollUp(p(0, 1))
            'T' -> scrollDown(p(0, 1))
            'r' -> {
                val top = (p(0, 1) - 1).coerceIn(0, rows - 1)
                val bot = (params.getOrNull(1)?.takeIf { it > 0 }?.minus(1) ?: (rows - 1)).coerceIn(0, rows - 1)
                if (top < bot) {
                    scrollTop = top
                    scrollBottom = bot
                } else {
                    scrollTop = 0
                    scrollBottom = rows - 1
                }
                curRow = 0
                curCol = 0
                pendingWrap = false
            }
            's' -> { savedRow = curRow; savedCol = curCol }
            'u' -> { curRow = savedRow.coerceIn(0, rows - 1); curCol = savedCol.coerceIn(0, cols - 1); pendingWrap = false }
            'm' -> applySgr(rawParams)
        }
    }

    private fun eraseDisplay(mode: Int) {
        val g = grid
        when (mode) {
            0 -> {
                g[curRow].clear(curCol, cols, curBg)
                for (r in (curRow + 1) until rows) g[r].clear(fillBg = curBg)
            }
            1 -> {
                for (r in 0 until curRow) g[r].clear(fillBg = curBg)
                g[curRow].clear(0, (curCol + 1).coerceAtMost(cols), curBg)
            }
            2, 3 -> {
                for (r in 0 until rows) g[r].clear(fillBg = curBg)
                imageStore.clearVisiblePlacements(usingAlt = usingAlt, screenTopAbsRow = scrolledOutTotal)
                if (mode == 3 && !usingAlt) {
                    clearScrollback()
                    imageStore.mainPlacements.clear()
                }
            }
        }
    }

    private fun eraseLine(mode: Int) {
        val row = grid[curRow]
        when (mode) {
            0 -> row.clear(curCol, cols, curBg)
            1 -> row.clear(0, (curCol + 1).coerceAtMost(cols), curBg)
            2 -> row.clear(0, cols, curBg)
        }
    }

    private fun setPrivateMode(mode: Int, enable: Boolean) {
        when (mode) {
            1 -> appCursorMode = enable
            7 -> autoWrapMode = enable
            25 -> cursorVisible = enable
            1000 -> mouseTrackingMask = if (enable) mouseTrackingMask or 1 else mouseTrackingMask and 1.inv()
            1002 -> mouseTrackingMask = if (enable) mouseTrackingMask or 2 else mouseTrackingMask and 2.inv()
            1003 -> mouseTrackingMask = if (enable) mouseTrackingMask or 4 else mouseTrackingMask and 4.inv()
            1006 -> mouseSgrMode = enable
            1007 -> altScrollMode = enable
            2004 -> bracketedPasteMode = enable
            47, 1047, 1049 -> {
                if (enable && !usingAlt) {
                    if (mode == 1049) {
                        savedMainRow = curRow
                        savedMainCol = curCol
                    }
                    usingAlt = true
                    imageStore.altPlacements.clear()
                    for (r in 0 until rows) altGrid[r].clear()
                    curRow = 0
                    curCol = 0
                    scrollTop = 0
                    scrollBottom = rows - 1
                    pendingWrap = false
                } else if (!enable && usingAlt) {
                    usingAlt = false
                    imageStore.altPlacements.clear()
                    if (mode == 1049) {
                        curRow = savedMainRow.coerceIn(0, rows - 1)
                        curCol = savedMainCol.coerceIn(0, cols - 1)
                    }
                    scrollTop = 0
                    scrollBottom = rows - 1
                    pendingWrap = false
                }
            }
            // ?9001 (win32-input-mode) and ?2026 (sync output) intentionally ignored cleanly per spec
        }
    }

    private fun applySgr(raw: String) {
        if (raw.isEmpty()) {
            curFg = TerminalPalette.COLOR_DEFAULT
            curBg = TerminalPalette.COLOR_DEFAULT
            curUnderlineColor = TerminalPalette.COLOR_DEFAULT
            curAttrs = 0
            return
        }
        val segments = raw.split(';')
        var i = 0
        while (i < segments.size) {
            val seg = segments[i]
            if (seg.contains(':')) {
                val sub = seg.split(':')
                val code = sub[0].toIntOrNull() ?: 0
                if (code == 38 || code == 48 || code == 58) {
                    val mode = sub.getOrNull(1)?.toIntOrNull()
                    if (mode == 5 && sub.size >= 3) {
                        val idx = (sub[2].toIntOrNull() ?: 0).coerceIn(0, 255)
                        assignExtendedColor(code, idx)
                    } else if (mode == 2) {
                        // ITU T.416 allows optional colorspace sub-param: `38:2:cs:r:g:b` OR `38:2:r:g:b`
                        val offset = if (sub.size >= 6) 3 else 2
                        if (sub.size >= offset + 3) {
                            val rgb = TerminalPalette.packRgb(
                                sub[offset].toIntOrNull() ?: 0,
                                sub[offset + 1].toIntOrNull() ?: 0,
                                sub[offset + 2].toIntOrNull() ?: 0,
                            )
                            assignExtendedColor(code, rgb)
                        }
                    }
                } else if (code == 4) {
                    val style = sub.getOrNull(1)?.toIntOrNull() ?: 1
                    curAttrs = if (style == 0) curAttrs and CellAttr.UNDERLINE.inv() else curAttrs or CellAttr.UNDERLINE
                }
                i++
                continue
            }
            when (val code = seg.toIntOrNull() ?: 0) {
                0 -> {
                    curFg = TerminalPalette.COLOR_DEFAULT
                    curBg = TerminalPalette.COLOR_DEFAULT
                    curUnderlineColor = TerminalPalette.COLOR_DEFAULT
                    curAttrs = 0
                }
                1 -> curAttrs = curAttrs or CellAttr.BOLD
                2 -> curAttrs = curAttrs or CellAttr.DIM
                3 -> curAttrs = curAttrs or CellAttr.ITALIC
                4 -> curAttrs = curAttrs or CellAttr.UNDERLINE
                7 -> curAttrs = curAttrs or CellAttr.INVERSE
                9 -> curAttrs = curAttrs or CellAttr.STRIKE
                22 -> curAttrs = curAttrs and (CellAttr.BOLD or CellAttr.DIM).inv()
                23 -> curAttrs = curAttrs and CellAttr.ITALIC.inv()
                24 -> curAttrs = curAttrs and CellAttr.UNDERLINE.inv()
                27 -> curAttrs = curAttrs and CellAttr.INVERSE.inv()
                29 -> curAttrs = curAttrs and CellAttr.STRIKE.inv()
                in 30..37 -> curFg = code - 30
                39 -> curFg = TerminalPalette.COLOR_DEFAULT
                in 40..47 -> curBg = code - 40
                49 -> curBg = TerminalPalette.COLOR_DEFAULT
                59 -> curUnderlineColor = TerminalPalette.COLOR_DEFAULT
                in 90..97 -> curFg = code - 90 + 8
                in 100..107 -> curBg = code - 100 + 8
                38, 48, 58 -> {
                    val mode = segments.getOrNull(i + 1)?.toIntOrNull()
                    if (mode == 5 && i + 2 < segments.size) {
                        val idx = (segments[i + 2].toIntOrNull() ?: 0).coerceIn(0, 255)
                        assignExtendedColor(code, idx)
                        i += 2
                    } else if (mode == 2 && i + 4 < segments.size) {
                        val rgb = TerminalPalette.packRgb(
                            segments[i + 2].toIntOrNull() ?: 0,
                            segments[i + 3].toIntOrNull() ?: 0,
                            segments[i + 4].toIntOrNull() ?: 0,
                        )
                        assignExtendedColor(code, rgb)
                        i += 4
                    }
                }
            }
            i++
        }
    }

    private fun assignExtendedColor(sgrCode: Int, value: Int) {
        when (sgrCode) {
            38 -> curFg = value
            48 -> curBg = value
            58 -> curUnderlineColor = value
        }
    }

    /**
     * VT420/xterm DECSTR (`ESC [ ! p`) soft reset: resets modes, attributes, and scroll margins
     * while strictly PRESERVING alternate-screen state (crucial because `hc` emits `?1049h` followed by `ESC[!p`).
     */
    private fun softResetInternal() {
        curFg = TerminalPalette.COLOR_DEFAULT
        curBg = TerminalPalette.COLOR_DEFAULT
        curUnderlineColor = TerminalPalette.COLOR_DEFAULT
        curAttrs = 0
        curLinkId = 0
        lastPlaceholderRow = -1
        lastPlaceholderCol = -1
        cursorVisible = true
        appCursorMode = false
        bracketedPasteMode = false
        autoWrapMode = true
        mouseTrackingMask = 0
        mouseSgrMode = false
        altScrollMode = false
        scrollTop = 0
        scrollBottom = rows - 1
        pendingWrap = false
    }

    private fun hardResetInternal() {
        usingAlt = false
        softResetInternal()
        hyperlinkList.clear()
        hyperlinkIndex.clear()
        imageStore.clearAll()
        scrolledOutTotal = 0L
        oscLargeBuf = null
        oscOverflowed = false
        apcBuf = null
        apcOverflowed = false
        dcsParams.setLength(0)
        dcsBuf = null
        dcsOverflowed = false
        clearScrollback()
        for (r in 0 until rows) {
            mainGrid[r].clear()
            altGrid[r].clear()
        }
        curRow = 0
        curCol = 0
    }

    private fun parseIntParams(s: String): List<Int> {
        if (s.isEmpty()) return emptyList()
        return s.split(';').map { it.toIntOrNull() ?: 0 }
    }

    companion object {
        const val DEFAULT_MAX_SCROLLBACK = 12_000
        const val MAX_WRAP_EXPAND_ROWS = 24
        const val MAX_SINGLE_LINE_CHARS = 6_000
        const val MAX_SNAPSHOT_CHARS = 20_000
        const val MAX_SNAPSHOT_RUNS = 2_000
        const val MAX_VISIBLE_SCREEN_CHARS = 24_000
        const val STYLE_ATTR_MASK = CellAttr.BOLD or CellAttr.DIM or CellAttr.ITALIC or
            CellAttr.UNDERLINE or CellAttr.INVERSE or CellAttr.STRIKE
        const val MAX_HYPERLINKS = 4096
        const val MAX_HYPERLINK_LENGTH = 2048
        private val ITERM2_OSC_PREFIX = "1337;File=".toByteArray(Charsets.US_ASCII)
    }
}
