package dev.anywhere.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SummaryEngineTest {

    @Test
    fun parseModelsJsonStripsKeysAndFormatsCleanTags() {
        val raw = """
            {
              "providers": {
                "magpie": {
                  "api": "openai-completions",
                  "apiKey": "sk-secret-must-never-leak",
                  "baseUrl": "http://127.0.0.1:3425/v1",
                  "models": [
                    { "id": "cpa/gpt-6.2-sol", "api": "anthropic-messages", "reasoning": true },
                    { "id": "cpa/deepseek-flash", "api": "anthropic-messages", "reasoning": true },
                    { "id": "llama-cpp/qwen4-fp8", "reasoning": false },
                    { "id": "remote-magpie/santu-vllm/qwen4-fp8" }
                  ]
                },
                "cpa": {
                  "api": "anthropic-messages",
                  "apiKey": "another-secret",
                  "baseUrl": "https://example.invalid",
                  "models": [
                    { "id": "deepseek-flash", "reasoning": true }
                  ]
                }
              }
            }
        """.trimIndent()

        val parsed = SummaryEngine.parseModelsJson(raw, "host-1", null, "santudemac-mini")
        assertEquals(5, parsed.size)

        assertEquals("gpt-6.2-sol", parsed[0].displayName)
        assertEquals("cpa", parsed[0].providerTag)
        assertEquals("anthropic-messages", parsed[0].api)
        assertTrue(parsed[0].reasoning)

        assertEquals("qwen4-fp8", parsed[2].displayName)
        assertEquals("local", parsed[2].providerTag)
        assertEquals("openai-completions", parsed[2].api)

        assertEquals("qwen4-fp8", parsed[3].displayName)
        assertEquals("santu-vllm", parsed[3].providerTag)

        assertEquals("deepseek-flash", parsed[4].displayName)
        assertEquals("cpa", parsed[4].providerTag)

        // Verify no API key leaks into toString/fields
        parsed.forEach { opt ->
            assertFalse(opt.toString().contains("sk-secret"))
            assertFalse(opt.toString().contains("another-secret"))
        }
    }

    @Test
    fun pickDefaultModelPrefersDirectHostFastModelAndHonorsSavedSelection() {
        val models = listOf(
            RemoteModelOption("h1::company::magpie::cpa/deepseek-flash", "cpa/deepseek-flash", "magpie", "deepseek-flash", "cpa", "anthropic-messages", true, "h1", "company", "company"),
            RemoteModelOption("h1::_local::magpie::cpa/gpt-6.2-astra", "cpa/gpt-6.2-astra", "magpie", "gpt-6.2-astra", "cpa", "anthropic-messages", true, "h1", null, "santudemac-mini"),
            RemoteModelOption("h1::_local::magpie::cpa/deepseek-flash", "cpa/deepseek-flash", "magpie", "deepseek-flash", "cpa", "anthropic-messages", true, "h1", null, "santudemac-mini"),
        )

        val autoPicked = SummaryEngine.pickDefaultModel(models, savedKey = null)
        assertNotNull(autoPicked)
        assertEquals("h1::_local::magpie::cpa/deepseek-flash", autoPicked!!.key)

        val savedPicked = SummaryEngine.pickDefaultModel(models, savedKey = "h1::company::magpie::cpa/deepseek-flash")
        assertEquals("h1::company::magpie::cpa/deepseek-flash", savedPicked!!.key)
    }

    @Test
    fun parseSummaryStdoutExtractsCardSummaryCleanly() {
        val card = SummaryEngine.parseSummaryStdout(
            stdout = """{"summary":"Gradle 打包与测试全部通过","model":"cpa/deepseek-flash"}""",
        )
        assertTrue(card.isSuccess)
        assertEquals("Gradle 打包与测试全部通过", card.summary)
        assertEquals("cpa/deepseek-flash", card.usedModelId)
    }

    @Test
    fun inlinePythonScriptHasNoUnintendedKotlinDollarInterpolation() {
        val script = SummaryEngine.INLINE_SUMMARIZER_PY
        assertTrue(script.contains("def main():"))
        assertTrue(script.contains("PROMPT_CARD"))
        assertTrue(script.contains("PROMPT_BRIEF"))
        assertFalse(script.contains("PROMPT_CHAT"))
        assertFalse(script.contains("null"))
    }
}
