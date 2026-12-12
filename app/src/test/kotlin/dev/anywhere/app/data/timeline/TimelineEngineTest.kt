package dev.anywhere.app.data.timeline

import dev.anywhere.app.data.SummaryEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class TimelineEngineTest {

    @Test
    fun parseTranscriptStdoutBuildsTurnsArtifactsBriefAndUnchangedShortCircuit() {
        val stdout = """
            {"ok":true,"unchanged":false,"source":"antigravity","binding":"verified","bindingReason":"agy_presence_lock","sessionId":"123e4567-e89b-12d3-a456-426614174000","sessionTitle":"v0.3.0 发布","model":"gemini-pro","updatedAt":1734000000000,"fileIdentity":{"path":"/tmp/t.jsonl","dev":1,"ino":2,"size":4096,"mtimeNs":999},"activeTool":{"name":"run_command","summary":"./gradlew assembleRelease"},"brief":{"goal":"发布 v0.3.0","now":"正在执行 R8 打包","next":"等待构建完成后签发","urgent":false,"episodeStartTs":1733999000000},"turns":[{"id":"t-0","role":"user","kind":"user","text":"开始发布 v0.3.0","fullText":"开始发布 v0.3.0","ts":1733999000000,"endTs":1733999000000,"durationSec":0,"toolsCount":0,"errorsCount":0,"tools":[]},{"id":"t-1","role":"agent","kind":"asked","text":"是否立即推送到 GitHub？","fullText":"已完成本地构建，是否立即推送到 GitHub？","ts":1733999600000,"endTs":1733999642000,"durationSec":42,"toolsCount":3,"errorsCount":0,"tools":[{"kind":"read_group","category":"read","name":"读取/检索","count":2,"status":"ok","summary":"a.kt, b.kt","items":["a.kt","b.kt"]},{"kind":"exec","category":"exec","name":"run_command","count":1,"status":"ok","summary":"./gradlew test","items":["./gradlew test"]}]}],"artifacts":[{"kind":"file","label":"TimelineEngine.kt","detail":"app/src/TimelineEngine.kt","value":"app/src/TimelineEngine.kt"},{"kind":"commit","label":"a1b2c3d","value":"a1b2c3d"}],"candidates":[{"sessionId":"123e4567","path":"/tmp/t.jsonl","label":"v0.3.0 发布","updatedAt":1734000000000}]}
        """.trimIndent()

        val ui = TimelineEngine.parseTranscriptStdout(
            globalKey = "h1::t1",
            stdout = stdout,
        )
        assertEquals("antigravity", ui.source)
        assertEquals("agy", ui.sourceBadge)
        assertEquals("exact", ui.binding)
        assertEquals(2, ui.turns.size)
        assertEquals("asked", ui.turns[1].kind)
        assertEquals(2, ui.turns[1].tools.size)
        assertEquals("读取检索 ×2", ui.turns[1].tools[0].label)
        assertEquals(2, ui.artifacts.size)
        assertEquals("run_command · ./gradlew assembleRelease", ui.activeToolSummary)
        assertNotNull(ui.brief)
        assertEquals("发布 v0.3.0", ui.brief!!.goal)

        // Incremental unchanged response preserves turns & brief cleanly
        val unchangedStdout = """
            {"ok":true,"unchanged":true,"source":"antigravity","binding":"verified","bindingReason":"agy_presence_lock","sessionId":"123e4567-e89b-12d3-a456-426614174000","fileIdentity":{"path":"/tmp/t.jsonl","dev":1,"ino":2,"size":4096,"mtimeNs":999}}
        """.trimIndent()
        val preserved = TimelineEngine.parseTranscriptStdout(
            globalKey = "h1::t1",
            stdout = unchangedStdout,
            previous = ui,
        )
        assertEquals(2, preserved.turns.size)
        assertEquals("发布 v0.3.0", preserved.brief!!.goal)
        assertFalse(preserved.isLoading)
    }

    @Test
    fun buildCompressedTimelineRowsInsertsDayHeadersAndWavyIdleBreaks() {
        val base = 1_734_000_000_000L // 2024-12-12 10:40:00 UTC
        val turns = listOf(
            TimelineTurn(id = "1", role = "user", text = "hi", tsMs = base, endTsMs = base),
            // +12 minutes -> must insert IdleBreak("12m")
            TimelineTurn(id = "2", role = "agent", text = "done", tsMs = base + 12 * 60_000L, endTsMs = base + 12 * 60_000L),
            // +2 minutes -> no break
            TimelineTurn(id = "3", role = "user", text = "next", tsMs = base + 14 * 60_000L, endTsMs = base + 14 * 60_000L),
        )
        val rows = TimelineEngine.buildCompressedTimelineRows(
            turns = turns,
            idleThresholdSec = 300,
            nowMs = base + 20 * 60_000L,
            zoneId = ZoneOffset.UTC,
        )
        assertEquals(5, rows.size)
        assertTrue(rows[0] is TimelineDisplayRow.DayHeader)
        assertEquals("今天", (rows[0] as TimelineDisplayRow.DayHeader).label)
        assertTrue(rows[1] is TimelineDisplayRow.TurnItem)
        assertTrue(rows[2] is TimelineDisplayRow.IdleBreak)
        assertEquals("12m", (rows[2] as TimelineDisplayRow.IdleBreak).label)
        assertTrue(rows[3] is TimelineDisplayRow.TurnItem)
        assertTrue(rows[4] is TimelineDisplayRow.TurnItem)
    }

    @Test
    fun summaryEngineParseBriefStdoutExtractsStructuredFields() {
        val res = SummaryEngine.parseBriefStdout(
            stdout = """{"goal":"构建 v0.3.0 空间拓扑与脉络","now":"已完成全链路接线与单测","next":"执行 R8 打包并签发版本","model":"cpa/deepseek-flash"}""",
        )
        assertTrue(res.isSuccess)
        assertEquals("构建 v0.3.0 空间拓扑与脉络", res.goal)
        assertEquals("已完成全链路接线与单测", res.now)
        assertEquals("执行 R8 打包并签发版本", res.next)
        assertEquals("cpa/deepseek-flash", res.usedModelId)
    }

    @Test
    fun buildReverseHeartbeatRowsPlacesNowAtTopAndInsertsWavyBreak() {
        val base = 1_734_000_000_000L
        val turns = listOf(
            TimelineTurn(id = "1", role = "user", text = "first", tsMs = base, endTsMs = base),
            TimelineTurn(id = "2", role = "agent", kind = "asked", text = "confirm?", tsMs = base + 12 * 60_000L, endTsMs = base + 12 * 60_000L),
        )
        val rows = TimelineEngine.buildReverseHeartbeatRows(
            turns = turns,
            targetStatus = "blocked",
            startedAtMs = base,
            nowMs = base + 13 * 60_000L,
            zoneId = ZoneOffset.UTC,
        )
        assertTrue(rows[0] is HeartbeatRow.NowAnchor)
        assertEquals(2, (rows[0] as HeartbeatRow.NowAnchor).turnsCount)
        assertTrue(rows[1] is HeartbeatRow.Segment)
        assertEquals(HeartbeatSegmentKind.BLOCKED, (rows[1] as HeartbeatRow.Segment).kind)
        assertTrue(rows.any { it is HeartbeatRow.WavyBreak && it.label == "12m" })
        val turnNodes = rows.filterIsInstance<HeartbeatRow.TurnNode>()
        assertEquals(listOf("2", "1"), turnNodes.map { it.turn.id })
    }

    @Test
    fun extractPlainScreenTailStripsAnsiAndDividerBars() {
        val tail = TimelineEngine.extractPlainScreenTail(
            rawScreen = "\u001B[32mBuilding...\u001B[0m\n──────────\n\u001B[1mReady on :8080\u001B[0m\n",
        )
        assertEquals("Ready on :8080", tail)
    }
}
