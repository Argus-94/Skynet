package com.skyphone.overlay.ai

import com.skyphone.overlay.ui.DarkGoldThemeTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Регрессия скриншота владельца «ну а где выбор голоса?» (0.3.17):
 *
 * 1) Диалог «Голос озвучки» строился через setSingleChoiceItems +
 *    setMessage одним билдером — на устройстве пункты выбора не
 *    отрисовывались вовсе (видно только описание и «Отмена»), а тело
 *    оставалось белым. Диалог перестроен на кастомный вид: описание,
 *    три строки выбора обычными элементами приложения, строка
 *    фактического голоса, кнопка «Отмена». Здесь проверяется чистая
 *    часть: ровно три варианта с верными подписями, дефолт без
 *    настройки — Женский, и что в коде диалога нет старого паттерна.
 * 2) Плавающий null у piperPhonemizeText: при null фонемизатор
 *    переинициализируется и тот же фрагмент повторяется один раз;
 *    повторный null — отказ этой реплики (fallback), но sticky-fallback
 *    не закрепляется: следующая реплика снова пробует встроенный.
 *
 * Тесты идут на JVM: диалог проверяется по чистой функции подписей и
 * по исходному коду SettingsPage (Robolectric на aarch64 недоступен),
 * retry-логика — фейковым фонемизатором через чистую функцию повтора.
 */
class VoiceDialogAndPhonemizerTest {

    // ---------- фейковый фонемизатор для проверки retry-логики ----------
    /** Исходы вызовов фонемизации по порядку; null = отказ piperPhonemizeText. */
    private class FakePhonemizer(vararg outcomes: Boolean?) {
        private val queue = outcomes.toMutableList()
        var calls = 0
        var reinits = 0

        fun phonemize(): Boolean? {
            calls++
            return if (queue.isEmpty()) true else queue.removeAt(0)
        }

        fun reinit(): Boolean {
            reinits++
            return true
        }
    }

    /**
     * Логика повтора из BundledTts.speakBundled в чистом виде:
     * null → переинициализация → повтор того же фрагмента один раз;
     * второй null → отказ (false). Возвращает (успех, число вызовов, reinit).
     */
    private fun phonemizeWithRetry(fake: FakePhonemizer): Triple<Boolean, Int, Int> {
        var result = fake.phonemize()
        if (result == null) {
            if (fake.reinit()) result = fake.phonemize()
        }
        return Triple(result != null, fake.calls, fake.reinits)
    }

    @Test
    fun voiceDialogHasExactlyThreeOptions() {
        val labels = VoiceGenderMode.entries.map { voiceOptionLabelRu(it) }
        assertEquals(3, labels.size)
        assertEquals("Женский (встроенный)", labels[VoiceGenderMode.entries.indexOf(VoiceGenderMode.FEMALE)])
        assertEquals("Мужской (встроенный)", labels[VoiceGenderMode.entries.indexOf(VoiceGenderMode.MALE)])
        assertEquals("Авто (системный)", labels[VoiceGenderMode.entries.indexOf(VoiceGenderMode.AUTO)])
    }

    @Test
    fun voiceDialogDefaultIsFemaleWithoutSavedSetting() {
        // Без сохранённой настройки режим — Женский (встроенный irina).
        assertEquals(VoiceGenderMode.FEMALE, VoiceGenderMode.DEFAULT_MODE)
        assertEquals("Женский", VoiceGenderMode.DEFAULT_MODE.labelRu)
        // Подпись выбранного по умолчанию пункта диалога — женская встроенная.
        assertEquals("Женский (встроенный)", voiceOptionLabelRu(VoiceGenderMode.DEFAULT_MODE))
    }

    private fun srcFile(relative: String): File {
        val candidates = listOf(
            File("src/main/java/com/skyphone/overlay/$relative"),
            File("app/src/main/java/com/skyphone/overlay/$relative"),
            File("android/app/src/main/java/com/skyphone/overlay/$relative"),
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("файл не найден: $relative")
    }

    @Test
    fun voiceDialogBuiltAsCustomViewNotSingleChoiceWithMessage() {
        val settings = srcFile("ui/SettingsPage.kt").readText()
        // Диалог голоса: кастомный вид со строками выбора, НЕ setSingleChoiceItems.
        val voiceBlock = settings.substringAfter("row(\"Голос озвучки\"")
            .substringBefore("row(\"ИИ и провайдеры\"")
        assertTrue("диалог голоса — кастомный вид", ".setView(body)" in voiceBlock)
        assertTrue("диалог голоса через skyDialogBuilder", "skyDialogBuilder(ctx)" in voiceBlock)
        // Старого ВЫЗОВА setSingleChoiceItems у голоса нет (упоминание в комментарии допустимо).
        val voiceCalls = voiceBlock.lines().filter {
            it.contains("setSingleChoiceItems(") && !it.trimStart().startsWith("//")
        }
        assertTrue("нет старого setSingleChoiceItems у голоса: $voiceCalls", voiceCalls.isEmpty())
        assertTrue("нет старого setMessage у голоса", ".setMessage(" !in voiceBlock)
        // Три пункта строятся циклом по режимам с подписями чистой функции.
        assertTrue("пункты по режимам", "for (mode in modes)" in voiceBlock)
        assertTrue("подписи voiceOptionLabelRu", "voiceOptionLabelRu(mode)" in voiceBlock)
        // Выбранный пункт отмечен галочкой, остальные — крестиком приглушённо.
        assertTrue("маркер выбранного filled CHECK (ic_check)", "Glyph.CHECK" in voiceBlock && "R.drawable.ic_check" in srcFile("ui/Design.kt").readText())
        // Кнопка «Отмена» на месте, выбор пункта закрывает диалог и сохраняет.
        assertTrue("кнопка Отмена", "setNegativeButton(\"Отмена\", null)" in voiceBlock)
        assertTrue("выбор сохраняет режим", "saveMode(ctx, mode)" in voiceBlock)
        assertTrue("выбор закрывает диалог", "voiceDialog?.dismiss()" in voiceBlock)
        // Под выбором — фактически используемый голос.
        assertTrue("фактический голос под выбором", "Сейчас звучит:" in voiceBlock)
    }

    @Test
    fun noSingleChoiceDialogsLeftInUi() {
        // Класс бага «пункты не отрисованы»: ни одного setSingleChoiceItems
        // в пользовательском UI больше нет (голос, провайдер, choice марок
        // перестроены на кастомные строки).
        for (rel in listOf("ui/SettingsPage.kt", "ui/AiPages.kt", "ui/LogsPage.kt", "ui/Guide.kt")) {
            val code = srcFile(rel).readText()
            // Комментарии с упоминанием старого имени допустимы, вызовы — нет.
            val calls = code.lines().filter {
                it.contains("setSingleChoiceItems(") && !it.trimStart().startsWith("//")
            }
            assertTrue("$rel: вызовов setSingleChoiceItems быть не должно: $calls", calls.isEmpty())
        }
        // Все диалоги приложения — через skyDialogBuilder (тёмная тема).
        for (rel in listOf("ui/SettingsPage.kt", "ui/AiPages.kt")) {
            val code = srcFile(rel).readText()
            val raw = code.lines().filter {
                it.contains("AlertDialog.Builder(") && !it.trimStart().startsWith("//")
            }
            assertTrue("$rel: прямых AlertDialog.Builder быть не должно: $raw", raw.isEmpty())
        }
    }

    @Test
    fun dialogThemeIsDarkForVoiceDialog() {
        // Тёмное тело диалога голоса гарантируется DarkGoldThemeTest
        // (Theme.Material.Dialog.Alert без Light, фон #17171D); здесь —
        // что диалог голоса действительно идёт через skyDialogBuilder.
        val settings = srcFile("ui/SettingsPage.kt").readText()
        val voiceBlock = settings.substringAfter("row(\"Голос озвучки\"")
            .substringBefore("row(\"ИИ и провайдеры\"")
        assertTrue("skyDialogBuilder + showSky", "showSky()" in voiceBlock)
        // Белого фона в коде диалога быть не должно.
        assertFalse("белого в диалоге голоса", "#FFFFFF" in voiceBlock)
    }

    @Test
    fun phonemizerNullRetriesAfterReinitThenSucceeds() {
        // Первый вызов null → переинициализация → повтор успешен.
        val fake = FakePhonemizer(null, true)
        val (ok, calls, reinits) = phonemizeWithRetry(fake)
        assertTrue("повтор после reinit успешен", ok)
        assertEquals(2, calls)
        assertEquals(1, reinits)
    }

    @Test
    fun phonemizerDoubleNullFailsThisUtteranceOnly() {
        // null дважды → отказ этой реплики (fallback на системный TTS),
        // но sticky не закрепляется: следующая реплика пробует снова.
        val fake = FakePhonemizer(null, null, true)
        val (okFirst, _, _) = phonemizeWithRetry(fake)
        assertFalse("двойной null — отказ реплики", okFirst)
        // Следующая реплика: фонемизатор снова вызывается с нуля и успешен.
        val (okSecond, calls, _) = phonemizeWithRetry(fake)
        assertTrue("следующая реплика пробует встроенный снова", okSecond)
        assertEquals(3, calls)
    }

    @Test
    fun phonemizerSuccessNeedsNoRetry() {
        val fake = FakePhonemizer(true)
        val (ok, calls, reinits) = phonemizeWithRetry(fake)
        assertTrue(ok)
        assertEquals(1, calls)
        assertEquals(0, reinits)
    }

    @Test
    fun bundledTtsHasPhonemizerRetryAndNoStickyOnPhonemize() {
        val code = srcFile("ai/BundledTts.kt").readText()
        // Retry: null → reinitializePhonemizer → повтор того же фрагмента.
        assertTrue("retry после null", "reinitializePhonemizer(context)" in code)
        assertTrue("повтор того же фрагмента", "result = piperPhonemizeText(chunk" in code)
        // Сброс phonemizerReady внутри переинициализации.
        val reinitBody = code.substringAfter("fun reinitializePhonemizer")
            .substringBefore("private fun checkAssets")
        assertTrue("сброс готовности", "phonemizerReady = false" in reinitBody)
        assertTrue("повторный init", "ensurePhonemizer(context)" in reinitBody)
        // Sticky failedVoice выставляется только на CREATE_TTS, не на PHONEMIZE:
        // помечаем все вхождения failedVoice = voice и проверяем контекст.
        val stickyLines = code.lines().withIndex().filter { (_, l) ->
            l.contains("failedVoice = voice")
        }
        assertTrue("sticky есть только после CREATE_TTS", stickyLines.isNotEmpty())
        for ((idx, _) in stickyLines) {
            val contextBefore = code.lines().subList(maxOf(0, idx - 6), idx + 1).joinToString("\n")
            assertTrue(
                "failedVoice только после CREATE_TTS (строка ${idx + 1})",
                "CREATE_TTS" in contextBefore,
            )
        }
        // Причина повторного отказа по-прежнему пишется в lastFailureRu
        // (0.3.22: вызов многострочный, со строкой Stage.PHONEMIZE).
        assertTrue("диагностика стадии", "Stage.PHONEMIZE" in code && "noteFailure(" in code)
    }

    @Test
    fun phonemizerInitRcSuccessIsNonNegativeAndVoiceIsRu() {
        // Регрессия 0.3.22 по логу 23:39: piperPhonemizeInitialize возвращает
        // sample rate (22050) при успехе, а повторные вызовы через call_once
        // внутри нативной библиотеки — 0. Проверка rc != 0 ошибочно считала
        // успешный первый init отказом. Отказ — только rc < 0.
        val code = srcFile("ai/BundledTts.kt").readText()
        assertTrue("rc<0 отказ", "if (rc < 0)" in code)
        assertFalse("старого rc!=0 быть не должно", "if (rc != 0)" in code)
        // Голос espeak — короткое имя "ru" (android-demo библиотеки), не "ru-RU":
        // SetVoiceByName("ru-RU") отклонялся на устройстве, каждый вызов
        // piperPhonemizeText возвращал null, встроенный женский голос молчал.
        assertEquals("ru", BundledTts.PHONEMIZER_VOICE_RU)
        val calls = code.lines().filter {
            it.contains("piperPhonemizeText(") && !it.trimStart().startsWith("//") && !it.contains("*")
        }
        assertTrue("вызовы через PHONEMIZER_VOICE_RU: $calls", calls.isNotEmpty() && calls.all { "PHONEMIZER_VOICE_RU" in it })
        assertFalse("голого ru-RU в вызовах быть не должно", calls.any { "\"ru-RU\"" in it })
    }

    @Test
    fun chunkTextKeepsOrdinaryPhrasesIntact() {
        // Санитизация текста не применяется: обычные фразы фонемизируются как есть.
        // chunkText склеивает короткие предложения в один фрагмент до лимита
        // MAX_CHUNK_CHARS — при маленьком лимите каждое предложение отдельно.
        val chunks = BundledTts.chunkText("Открой настройки и включи тёмную тему. Скажи, когда будет готово.", maxChars = 40)
        assertEquals(2, chunks.size)
        assertEquals("Открой настройки и включи тёмную тему.", chunks[0])
        assertEquals("Скажи, когда будет готово.", chunks[1])
        // Короткая реплика — один фрагмент без изменений.
        assertEquals(listOf("Привет, Skynet"), BundledTts.chunkText("Привет, Skynet"))
    }

    @Test
    fun darkGoldThemeStillCoversDialogs() {
        // Связка с основным тестом темы: тёмная тема диалогов на месте.
        val t = DarkGoldThemeTest()
        t.themeResourcesAreSingleDarkGold()
        t.noDayNightResourceBranches()
    }
}
