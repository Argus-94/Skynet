package com.skyphone.overlay.ai

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Регрессия 0.3.22 «открывает в браузере то, что не просил» (лог 23:39,
 * эпизод Opera): модель тапала tap_text/click вместо launch_app и открыла
 * сайт без просьбы владельца. LaunchGuard — чистая защита движка:
 * задача «просто открыть приложение» без названного сайта/URL/запроса
 * даёт только launch_app; лишние команды после запуска отбрасываются.
 */
class LaunchGuardTest {

    private fun cmd(type: String, extra: JSONObject = JSONObject()): JSONObject {
        val out = JSONObject(); out.put("type", type)
        val keys = extra.keys(); while (keys.hasNext()) { val k = keys.next(); out.put(k, extra.get(k)) }
        return out
    }

    private fun launch(name: String) = cmd("computer.launch_app", JSONObject().put("name", name))
    private fun tapText(text: String) = cmd("computer.tap_text", JSONObject().put("text", text))
    private fun click() = cmd("computer.click", JSONObject().put("x", 0.1).put("y", 0.2))
    private fun textCmd(text: String) = cmd("computer.text", JSONObject().put("text", text))

    @Test fun plainOpenBrowserKeepsOnlyLaunch() {
        assertTrue(LaunchGuard.isPlainOpenTask("открой браузер"))
        val g = LaunchGuard.guard("открой браузер", listOf(launch("браузер"), tapText("example.com"), click()))
        assertEquals(1, g.commands.size)
        assertEquals("computer.launch_app", g.commands[0].optString("type"))
        assertEquals(listOf("tap_text", "click"), g.blocked)
    }

    @Test fun plainOpenOperaBlocksTapsAfterLaunch() {
        // Эпизод 23:39: «Открой приложение Opera» → tap_text, tap_text, click.
        assertTrue(LaunchGuard.isPlainOpenTask("Открой приложение Opera"))
        val g = LaunchGuard.guard("Открой приложение Opera", listOf(launch("Opera"), tapText("Opera"), click()))
        assertEquals(listOf("computer.launch_app"), g.commands.map { it.optString("type") })
        assertEquals(listOf("tap_text", "click"), g.blocked)
    }

    @Test fun namedSiteIsNotPlainOpen() {
        assertFalse(LaunchGuard.isPlainOpenTask("открой браузер и сайт example.com"))
        val g = LaunchGuard.guard("открой браузер и сайт example.com", listOf(launch("браузер"), tapText("example.com")))
        assertEquals(2, g.commands.size)
        assertTrue(g.blocked.isEmpty())
    }

    @Test fun namedUrlIsNotPlainOpen() {
        assertFalse(LaunchGuard.isPlainOpenTask("открой https://example.com"))
        assertFalse(LaunchGuard.isPlainOpenTask("открой браузер, найди новости"))
    }

    @Test fun noLaunchInPlainOpenTaskBlocksPhysicalInput() {
        // 0.3.24 аудит зоны C (DEF-1): без launch_app в задаче «просто
        // открыть» физические команды блокируются — иначе модель тапала
        // tap_text/click по уже открытому экрану вместо запуска приложения
        // (эпизод лога 23:39/23:54). Раньше тест фиксировал обратное.
        val g = LaunchGuard.guard("открой браузер", listOf(tapText("Opera")))
        assertEquals(0, g.commands.size)
        assertEquals(listOf("tap_text"), g.blocked)
    }

    @Test fun openTabOrItemIsNotPlainOpen() {
        // 0.3.26 (логи 00:26–00:30 на устройстве): «открой вкладку …»,
        // «открой пункт …», «открой там где есть сообщения» — продолжение
        // работы в уже открытом приложении, а не «просто открыть». Раньше
        // guard отбрасывал tap_text/click модели, задача завершалась без
        // действий, и владелец повторял фразу 8 раз подряд.
        for (task in listOf(
            "открой вкладку Полтава teams",
            "открой вкладку там где есть сообщения",
            "открой пункт пивнично-варта",
            "открой этот раздел",
            "любую вкладку открой",
        )) {
            assertFalse(task, LaunchGuard.isPlainOpenTask(task))
            val g = LaunchGuard.guard(task, listOf(tapText("Вкладки")))
            assertEquals(task, 1, g.commands.size)
            assertTrue(task, g.blocked.isEmpty())
        }
        // Чистый plain-open при этом не ослаблен.
        assertTrue(LaunchGuard.isPlainOpenTask("открой Telegram"))
        assertTrue(LaunchGuard.isPlainOpenTask("открой браузер"))
    }

    @Test fun nonOpenTaskUnaffected() {
        assertFalse(LaunchGuard.isPlainOpenTask("нажми кнопку назад"))
        val g = LaunchGuard.guard("нажми кнопку назад", listOf(launch("браузер"), click()))
        assertEquals(2, g.commands.size)
    }

    @Test fun pastUrlFromScreenNotReused() {
        // Решение только по тексту текущей задачи: URL в прошлом шаге/на экране
        // не делает задачу «с названным сайтом».
        val g = LaunchGuard.guard("открой браузер", listOf(launch("браузер"), textCmd("https://example.com")))
        assertEquals(listOf("computer.launch_app"), g.commands.map { it.optString("type") })
        assertEquals(listOf("text"), g.blocked)
    }

    @Test fun manusPromptCeilingLeavesHeadroomUnderServerTokenLimit() {
        // Лог 23:39: промпт 11958 симв. → HTTP 400 «at most 5000 estimated tokens»;
        // 9182 проходил. Потолок снижен 12000 → 8000.
        assertEquals(8_000, PromptBudget.MANUS_MAX_PROMPT_CHARS)
        assertTrue(PromptBudget.MANUS_MAX_PROMPT_CHARS < 12_000)
    }

    @Test fun promptBudgetDropsOversizedLastPng() {
        // D1 аудита B: картинка последнего user сама превышает потолок —
        // итог после сжатия обязан уложиться в 24000 (раньше оставался
        // >maxChars, т.к. резался только текст с учётом полной длины PNG).
        val history = listOf(
            ChatMessage("system", "sys"),
            ChatMessage("user", "первый шаг"),
            ChatMessage("assistant", "хорошо"),
            ChatMessage("user", "последний шаг", imageBase64Png = "A".repeat(50_000)),
        )
        val (compact, changed) = PromptBudget.compactHistory(history, PromptBudget.DEFAULT_MAX_PROMPT_CHARS)
        assertTrue(changed)
        assertTrue(
            "итог ${PromptBudget.totalChars(compact)} > потолка",
            PromptBudget.totalChars(compact) <= PromptBudget.DEFAULT_MAX_PROMPT_CHARS,
        )
        assertTrue(compact.last().imageBase64Png.isNullOrBlank())
    }

    @Test fun fallbackLaunchAppIgnoresQuestion() {
        // D5 аудита B: знак «?» проверялся ПОСЛЕ удаления пунктуации
        // (мёртвая ветка) — вопрос мог дать launch_app.
        assertTrue(ReplyParser.fallbackLaunchApp("открываю настройки?").isEmpty())
        assertTrue(ReplyParser.fallbackLaunchApp("Что такое настройки?").isEmpty())
        // Утверждение без вопроса по-прежнему работает.
        assertEquals(1, ReplyParser.fallbackLaunchApp("открываю настройки").size)
    }

    // ---------- SearchIntent (уточнение владельца 0.3.22) ----------

    @Test fun searchQueryExtractedFromFindInInternet() {
        assertEquals("погоду в Киеве", SearchIntent.extractQuery("найди мне в интернете погоду в Киеве"))
        assertEquals("новости", SearchIntent.extractQuery("найди новости"))
        assertEquals("погоду", SearchIntent.extractQuery("поищи погоду"))
    }

    @Test fun plainOpenBrowserIsNotSearch() {
        assertEquals(null, SearchIntent.extractQuery("открой браузер"))
        assertEquals(null, SearchIntent.extractQuery("Открой приложение Opera"))
    }

    @Test fun namedSiteIsNotSearch() {
        assertEquals(null, SearchIntent.extractQuery("открой example.com"))
        assertEquals(null, SearchIntent.extractQuery("открой https://example.com"))
    }

    @Test fun searchFieldPrefersSearchHintEditable() {
        val plain = UiElementSnapshot("", "", false, com.skyphone.overlay.input.ScreenBounds(0, 0, 100, 40), editable = true, hintText = "")
        val search = UiElementSnapshot("", "Поиск", false, com.skyphone.overlay.input.ScreenBounds(0, 50, 100, 90), editable = true, hintText = "Поиск в интернете")
        assertEquals(search, SearchIntent.findSearchField(listOf(plain, search)))
        assertEquals(null, SearchIntent.findSearchField(listOf(UiElementSnapshot("текст", "", true, com.skyphone.overlay.input.ScreenBounds(0, 0, 10, 10)))))
    }

}
