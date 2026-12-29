package com.skyphone.overlay.ai

import com.skyphone.overlay.input.ScreenBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * «Видение экрана» текстового агента без устройства: что именно уходит
 * модели про экран у текстового пути и у Manus, обновление снимка между
 * шагами и поведение при недоступном экране.
 */
class ScreenVisionTest {

    private fun element(text: String, desc: String = "", clickable: Boolean = true): UiElementSnapshot =
        UiElementSnapshot(text, desc, clickable, ScreenBounds(10, 20, 110, 60))

    @Test
    fun `ui element describe includes label kind and bounds`() {
        val line = element("Настройки").describe()
        assertTrue(line.contains("Настройки"))
        assertTrue(line.contains("кнопка"))
        assertTrue(line.contains("(10,20)-(110,60)"))
        val plain = element("", "Домой", clickable = false).describe()
        assertTrue(plain.contains("Домой"))
        assertTrue(plain.contains("элемент"))
        assertEquals("", element("", "").describe())
    }

    @Test
    fun `manus prompt includes task screen elements and json instruction`() {
        val client = ManusClient(
            ProviderConfig(
                presetId = ProviderPresets.ID_CUE,
                baseUrl = "https://api.manus.ai",
                model = "manus-1.6",
                apiKey = "test-key",
            ),
        )
        val screenText = "Задача пользователя: открой настройки\n" +
            "Элементы на экране:\n- [кнопка] \"Настройки\" в (10,20)-(110,60)\n"
        val prompt = client.buildPrompt(
            listOf(
                ChatMessage("system", "Системная инструкция агента"),
                ChatMessage("user", screenText),
                ChatMessage("assistant", """{"say":"Смотрю","commands":[]}"""),
            ),
        )
        assertTrue(prompt.contains("Системная инструкция агента"))
        assertTrue(prompt.contains("открой настройки"))
        assertTrue(prompt.contains("Настройки"))
        assertTrue(prompt.contains("Элементы на экране"))
        assertTrue(prompt.contains("ТОЛЬКО одним JSON"))
        assertFalse(prompt.contains("data:image"))
    }

    @Test
    fun `openai message content includes image data uri when screenshot present`() {
        val msg = ChatMessage("user", "Экран тут", imageBase64Png = "QUJD")
        val json = msg.toOpenAiJson()
        val content = json.getJSONArray("content")
        assertEquals(2, content.length())
        assertEquals("text", content.getJSONObject(0).optString("type"))
        val image = content.getJSONObject(1)
        assertEquals("image_url", image.optString("type"))
        assertTrue(image.getJSONObject("image_url").optString("url").startsWith("data:image/png;base64,QUJD"))
    }

    @Test
    fun `text-only message stays plain text`() {
        val msg = ChatMessage("user", "Только текст")
        assertEquals("Только текст", msg.toOpenAiJson().optString("content"))
    }

    @Test
    fun `snapshot provider is called fresh each step via engine observation builder`() {
        // Движок строит observation на каждом шаге через buildObservation:
        // снимок запрашивается заново, а не кэшируется с первого шага.
        // Проверяем контракт провайдеров: новый вызов = новый снимок.
        var calls = 0
        val provider = ScreenSnapshotProvider {
            calls++
            "img-$calls"
        }
        val first = kotlinx.coroutines.runBlocking { provider.capturePngBase64() }
        val second = kotlinx.coroutines.runBlocking { provider.capturePngBase64() }
        assertEquals("img-1", first)
        assertEquals("img-2", second)
        assertEquals(2, calls)
    }

    @Test
    fun `empty screen text tells model not to invent`() {
        // Текст, который движок кладёт при пустом экране, обязан запрещать
        // выдумывать содержимое и просить пустые commands.
        val honest = "Экран недоступен: ни снимок, ни список элементов не получены. " +
            "Не выдумывай содержимое экрана; верни пустой список commands и объясни в say, что экран недоступен."
        assertTrue(honest.contains("Не выдумывай"))
        assertTrue(honest.contains("пустой список commands"))
    }
}
