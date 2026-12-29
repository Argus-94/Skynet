package com.skyphone.overlay.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiHeadersTest {

    private fun assertAscii(value: String, what: String) {
        assertTrue("$what must be ASCII: $value", value.all { it.code in 0..127 })
    }

    @Test fun openRouterHeadersAreAsciiOnly() {
        val config = ProviderConfig(
            presetId = ProviderPresets.ID_OPENROUTER,
            baseUrl = "https://openrouter.ai/api/v1",
            model = "openai/gpt-4o-mini",
            apiKey = "test-key",
        )
        val client = OpenAiCompatibleClient(config)
        val request = client.buildRequest(listOf(ChatMessage("user", "привет")))
        val title = request.header("X-Title")
        assertEquals("Skynet", title)
        assertAscii(title.orEmpty(), "X-Title")
        val referer = request.header("HTTP-Referer").orEmpty()
        assertAscii(referer, "HTTP-Referer")
        val ua = request.header("User-Agent").orEmpty()
        assertAscii(ua, "User-Agent")
        val auth = request.header("Authorization").orEmpty()
        assertAscii(auth, "Authorization")
        // Ни один заголовок не содержит кириллицы.
        for ((name, value) in request.headers.toMultimap()) {
            for (v in value) assertAscii(v, name)
        }
    }

    @Test fun nonOpenRouterHasNoXTtleButUserAgentIsAscii() {
        val config = ProviderConfig(
            presetId = ProviderPresets.ID_OPENAI,
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-4o-mini",
            apiKey = "test-key",
        )
        val request = OpenAiCompatibleClient(config)
            .buildRequest(listOf(ChatMessage("user", "hi")))
        assertEquals(null, request.header("X-Title"))
        assertAscii(request.header("User-Agent").orEmpty(), "User-Agent")
    }
}
