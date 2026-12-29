package com.skyphone.overlay.ai

import okhttp3.Request
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Аудит заголовков: ни один служебный заголовок любого провайдера не должен
 * содержать не-ASCII (кириллицу «Skynet» и т.п.) — HTTP-заголовки это запрещают,
 * а OpenRouter на этом падает с «Unexpected char 0x421…».
 */
class AllProvidersHeadersTest {

    private fun assertAllAscii(request: Request) {
        for ((name, values) in request.headers.toMultimap()) {
            for (value in values) {
                assertTrue(
                    "Заголовок $name должен быть только ASCII: $value",
                    value.all { it.code in 0..127 },
                )
            }
        }
    }

    private fun openAiConfig(presetId: String, baseUrl: String, model: String) = ProviderConfig(
        presetId = presetId,
        baseUrl = baseUrl,
        model = model,
        apiKey = "test-key",
    )

    @Test fun openAiCompatiblePresetsHaveAsciiHeadersOnly() {
        val cases = listOf(
            ProviderPresets.ID_OPENAI to ("https://api.openai.com/v1" to "gpt-4o-mini"),
            ProviderPresets.ID_DEEPSEEK to ("https://api.deepseek.com" to "deepseek-flash"),
            ProviderPresets.ID_OPENROUTER to ("https://openrouter.ai/api/v1" to "openai/gpt-4o-mini"),
            ProviderPresets.ID_GROQ to ("https://api.groq.com/openai/v1" to "openai/gpt-oss-120b"),
            ProviderPresets.ID_OLLAMA to ("http://127.0.0.1:11434/v1" to "llama3.1"),
            ProviderPresets.ID_CUSTOM to ("https://example.com/v1" to "my-model"),
        )
        for ((presetId, pair) in cases) {
            val (baseUrl, model) = pair
            val request = OpenAiCompatibleClient(openAiConfig(presetId, baseUrl, model))
                .buildRequest(listOf(ChatMessage("user", "hi")))
            assertAllAscii(request)
        }
    }

    @Test fun openRouterTitleIsAsciiSkynet() {
        val request = OpenAiCompatibleClient(
            openAiConfig(ProviderPresets.ID_OPENROUTER, "https://openrouter.ai/api/v1", "openai/gpt-4o-mini")
        ).buildRequest(listOf(ChatMessage("user", "hi")))
        assertTrue(request.header("X-Title") == "Skynet")
    }

    @Test fun ollamaSendsNoAuthorizationWhenKeyBlank() {
        val config = ProviderConfig(
            presetId = ProviderPresets.ID_OLLAMA,
            baseUrl = "http://127.0.0.1:11434/v1",
            model = "llama3.1",
            apiKey = null,
        )
        val request = OpenAiCompatibleClient(config)
            .buildRequest(listOf(ChatMessage("user", "hi")))
        assertTrue(request.header("Authorization") == null)
        assertAllAscii(request)
    }
}
