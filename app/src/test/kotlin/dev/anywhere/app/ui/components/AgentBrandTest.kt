package dev.anywhere.app.ui.components

import dev.anywhere.core.protocol.AgentStatus
import dev.anywhere.core.protocol.ForegroundInfo
import dev.anywhere.core.protocol.TerminalRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentBrandTest {

    @Test
    fun resolvesAllKnownAgentBrandsAndFallbacks() {
        assertEquals(AgentBrand.CLAUDE, resolveAgentBrand("claude"))
        assertEquals(AgentBrand.CLAUDE, resolveAgentBrand("claude-code"))
        assertEquals(AgentBrand.CODEX, resolveAgentBrand("codex"))
        assertEquals(AgentBrand.ANTIGRAVITY, resolveAgentBrand("antigravity"))
        assertEquals(AgentBrand.ANTIGRAVITY, resolveAgentBrand("agy"))
        assertEquals(AgentBrand.PI, resolveAgentBrand("pi"))
        assertEquals(AgentBrand.OMP, resolveAgentBrand("oh-my-pi"))
        assertEquals(AgentBrand.GEMINI, resolveAgentBrand("gemini-cli"))
        assertEquals(AgentBrand.OPENCODE, resolveAgentBrand("opencode"))
        assertEquals(AgentBrand.CURSOR, resolveAgentBrand("cursor-agent"))
        assertEquals(AgentBrand.COPILOT, resolveAgentBrand("gh-copilot"))
        assertEquals(AgentBrand.AMP, resolveAgentBrand("amp"))
        assertEquals(AgentBrand.KIMI, resolveAgentBrand("kimi"))
        assertEquals(AgentBrand.GROK, resolveAgentBrand("grok"))
        assertEquals(AgentBrand.GOOSE, resolveAgentBrand("goose"))
        assertEquals(AgentBrand.SHELL, resolveAgentBrand("zsh", isAgent = false))
        assertEquals(AgentBrand.GENERIC_AGENT, resolveAgentBrand("custom-bot", isAgent = true))
        assertEquals(AgentBrand.SHELL, resolveAgentBrand("vim", isAgent = false))
    }

    @Test
    fun detectsRealAgentBehindRuntimeWrappersAndRecords() {
        val claudeSemver = TerminalRecord(
            address = "t1",
            foreground = ForegroundInfo(
                name = "2.1.49",
                argv = listOf("/Users/dev/.local/share/claude/versions/2.1.49"),
            ),
        )
        assertEquals("claude", claudeSemver.programName)
        assertTrue(claudeSemver.isAgent)

        val piViaNode = TerminalRecord(
            address = "t2",
            foreground = ForegroundInfo(
                name = "node",
                argv = listOf("node", "/usr/local/lib/node_modules/@mariozechner/pi-coding-agent/dist/cli.js"),
            ),
        )
        assertEquals("pi", piViaNode.programName)
        assertTrue(piViaNode.isAgent)

        val idleWithRecord = TerminalRecord(
            address = "t3",
            records = mapOf("codex" to AgentStatus(state = "idle", app = "codex")),
            foreground = ForegroundInfo(name = "node"),
        )
        assertEquals("codex", idleWithRecord.programName)
        assertTrue(idleWithRecord.isAgent)

        val plainShell = TerminalRecord(
            address = "t4",
            foreground = ForegroundInfo(name = "zsh", argv = listOf("-zsh")),
        )
        assertEquals("zsh", plainShell.programName)
        assertEquals(AgentBrand.SHELL, resolveAgentBrand(plainShell.programName, plainShell.isAgent))
    }
}
