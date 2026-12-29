package com.skyphone.overlay.ai

/**
 * Голосовые команды всего приложения (русский голос → действие приложения).
 *
 * Классификация без устройства: фраза либо похожа на команду управления
 * приложением («открой настройки», «проверь подключение», «останови»),
 * либо передаётся как свободная задача агенту выбранного провайдера.
 * Опасные действия (удаление ключа/модели) требуют отдельного голосового
 * подтверждения «да» после озвученного вопроса — случайное распознавание
 * удаление не выполняет.
 *
 * API-ключ голосом не диктуется и не произносится: фразы про ключ ведут
 * только к ручному вводу в поле.
 */
object VoiceCommands {

    /** Действие приложения, которое можно выполнить голосом. */
    enum class AppAction {
        /** «выполни задачу» — запустить агента с текстом из поля задачи. */
        RUN_TASK,

        /** «останови» — остановить текущий шаг агента. */
        STOP_TASK,

        /** «открой настройки провайдеров» / «настройки ИИ». */
        OPEN_PROVIDERS,

        /** «открой мастер» / «выбрать модель». */
        OPEN_ONBOARD,

        /** «включи службу» — открыть настройки спец. возможностей. */
        ENABLE_ACCESSIBILITY,

        /** «проверь подключение». */
        CHECK_CONNECTION,

        /** «сохрани» — сохранить настройки провайдера (без ключа из голоса). */
        SAVE_SETTINGS,

        /** «удали ключ» — только после подтверждения «да». */
        DELETE_KEY,

        /** «скачай модель» / «скачай Qwen …». */
        DOWNLOAD_MODEL,

        /** «озвучь ответ» — прочитать последний ответ вслух. */
        SPEAK_REPLY,

        /** «выключи озвучку» / «включи озвучку». */
        TOGGLE_SPEAK,

        /** «очисти журнал». */
        CLEAR_LOG,

        /** «скажи ещё раз» — повторить последнюю озвучку. */
        REPEAT_SPEECH,

        /** «главный экран» / «домой» (в приложении). */
        OPEN_HOME,

        /** Подтверждение «да» для опасного действия. */
        CONFIRM_YES,

        /** Отмена «нет» для опасного действия. */
        CONFIRM_NO,

        /** Фраза про API-ключ: вести к ручному вводу, ключ не диктовать/не говорить. */
        KEY_MANUAL_ONLY,

        /** Свободная задача телефону: уходит агенту с описанием экрана. */
        FREE_TASK,
    }

    /** Результат классификации: действие + (для свободной задачи) текст + провайдер из фразы. */
    data class Parsed(
        val action: AppAction,
        /** Текст свободной задачи или распознанная фраза. */
        val text: String = "",
        /** Preset id, если во фразе назван провайдер («выбери Manus»). */
        val presetId: String? = null,
        /** Нужен ли дополнительный вопрос-подтверждение перед действием. */
        val needsConfirmation: Boolean = false,
    )

    private fun norm(phrase: String): String =
        phrase.lowercase().trim().replace('ё', 'е').replace(Regex("[.,!?;:\"«»()\\[\\]{}]"), " ")

    private fun has(text: String, vararg words: String): Boolean = words.any { it in text }

    /** Пресет по русскому/английскому имени во фразе выбора провайдера. */
    fun presetIdFromPhrase(phrase: String): String? {
        val t = norm(phrase)
        return when {
            has(t, "manus", "манус", "cue", "кью") -> ProviderPresets.ID_CUE
            has(t, "openai", "оупенай", "опенай", "gpt") -> ProviderPresets.ID_OPENAI
            has(t, "anthropic", "клод", "claude", "клауд") -> ProviderPresets.ID_ANTHROPIC
            has(t, "gemini", "джемини", "гемини") -> ProviderPresets.ID_GEMINI
            has(t, "deepseek", "дипсик") -> ProviderPresets.ID_DEEPSEEK
            has(t, "openrouter", "опенроутер") -> ProviderPresets.ID_OPENROUTER
            has(t, "groq", "грок") -> ProviderPresets.ID_GROQ
            has(t, "ollama", "оллама") -> ProviderPresets.ID_OLLAMA
            has(t, "локальн", "офлайн", "оффлайн", "медипайп", "mediapipe") -> ProviderPresets.ID_LOCAL
            has(t, "свой провайдер", "свой сервер", "custom") -> ProviderPresets.ID_CUSTOM
            has(t, "chatgpt", "чатгпт", "скайдайв", "skydive") -> ProviderPresets.ID_CHATGPT_SKYDIVE
            else -> null
        }
    }

    /**
     * Главная классификация. Порядок важен: сначала подтверждение/отмена,
     * затем ключ (никогда не диктуем), затем опасные действия с подтверждением,
     * затем явные команды приложения, иначе — свободная задача.
     */
    fun classify(phrase: String): Parsed {
        val raw = phrase.trim()
        val t = norm(raw)
        if (t.isBlank()) return Parsed(AppAction.FREE_TASK, "")

        // Подтверждение опасного действия — только короткое «да»/«нет».
        if (t == "да" || t == "да давай" || t == "подтверждаю" || t == "удаляй") {
            return Parsed(AppAction.CONFIRM_YES, raw)
        }
        if (t == "нет" || t == "не надо" || t == "отмена" || t == "стоп нет") {
            return Parsed(AppAction.CONFIRM_NO, raw)
        }

        // API-ключ: голосом не диктуем и не произносим. Любая фраза про ключ —
        // только подсказка ввести вручную.
        // Отдельное слово «ключ», а не подстрока: «включи»/«выключи» не должны срабатывать.
        val tokens = t.split(Regex("[^a-zа-я0-9-]+")).filter { it.isNotBlank() }
        val mentionsKey = tokens.any { it == "ключ" || it == "ключа" || it == "ключом" || it == "apikey" || it == "api-key" } ||
            has(t, "api ключ", "апи ключ")
        if (mentionsKey) {
            return when {
                has(t, "удали", "удалить", "сотри", "убрать") ->
                    Parsed(AppAction.DELETE_KEY, raw, needsConfirmation = true)
                has(t, "сохрани", "сохранить", "сохранён", "сохранен") ->
                    Parsed(AppAction.SAVE_SETTINGS, raw)
                else -> Parsed(AppAction.KEY_MANUAL_ONLY, raw)
            }
        }

        // Выбор провайдера голосом: «выбери Manus», «выбери локальную модель».
        val preset = presetIdFromPhrase(t)
        val chooseVerb = has(t, "выбери", "выбрать", "переключи", "поставь", "используй", "выбери модель")
        if (chooseVerb && preset != null) {
            val action = if (preset == ProviderPresets.ID_LOCAL) AppAction.OPEN_ONBOARD else AppAction.OPEN_PROVIDERS
            return Parsed(action, raw, presetId = preset)
        }

        // Длинная фраза с дополнительным действием («открой настройки и включи тёмную тему»)
        // — это задача телефону, а не команда приложения. Явные короткие команды ниже — точные.
        val wordCount = t.split(" ").filter { it.isNotBlank() }.size
        if (wordCount > 5 && has(t, " и ")) {
            return Parsed(AppAction.FREE_TASK, raw, presetId = preset)
        }
        // «Открой настройки» / «открой галерею» и т.п. — задача ТЕЛЕФОНУ (агенту),
        // а не переход на страницу провайдеров внутри приложения: владелец именно
        // так говорит и ждёт открытия системного приложения. Сюда попадают
        // только короткие фразы с глаголом открытия и приложением/экраном системы.
        if (isOpenAppTask(t)) {
            return Parsed(AppAction.FREE_TASK, raw, presetId = preset)
        }
        return when {
            has(t, "проверь подключение", "проверить подключение", "проверь связь", "проверь провайдер") ->
                Parsed(AppAction.CHECK_CONNECTION, raw, presetId = preset)
            has(t, "скачай", "скачать", "загрузи модель", "скачай модель") ->
                Parsed(AppAction.DOWNLOAD_MODEL, raw, presetId = preset)
            has(t, "включи службу", "включить службу", "специальных возможностей", "службу возможностей") ->
                Parsed(AppAction.ENABLE_ACCESSIBILITY, raw)
            has(t, "выполни задачу", "выполнить задачу", "запусти задачу", "выполни", "запусти агент") &&
                !has(t, "настройки", "подключение", "модель", "служб") ->
                Parsed(AppAction.RUN_TASK, raw)
            has(t, "останови", "остановить", "стоп агент", "прерви задачу") ->
                Parsed(AppAction.STOP_TASK, raw)
            has(t, "озвучь ответ", "озвучить ответ", "прочитай ответ", "скажи ответ") ->
                Parsed(AppAction.SPEAK_REPLY, raw)
            has(t, "выключи озвучку", "выключить озвучку", "без звука", "выключи голос") ->
                Parsed(AppAction.TOGGLE_SPEAK, raw)
            has(t, "включи озвучку", "включить озвучку") ->
                Parsed(AppAction.TOGGLE_SPEAK, raw)
            has(t, "очисти журнал", "очистить журнал", "очисти лог") ->
                Parsed(AppAction.CLEAR_LOG, raw)
            has(t, "скажи ещё раз", "скажи еще раз", "повтори", "повтори ответ") ->
                Parsed(AppAction.REPEAT_SPEECH, raw)
            has(t, "сохрани настройки", "сохранить настройки", "сохрани провайдер") ->
                Parsed(AppAction.SAVE_SETTINGS, raw)
            has(t, "настройки провайдер", "настройки ии", "ии и провайдеры", "провайдеры", "открой настройки провайдеров") ->
                Parsed(AppAction.OPEN_PROVIDERS, raw, presetId = preset)
            has(t, "выбрать модель", "открой мастер", "мастер настройки", "настройка ии") ->
                Parsed(AppAction.OPEN_ONBOARD, raw, presetId = preset)
            has(t, "управление телефоном", "текстовое управление", "открой чат", "управлять телефоном") ->
                Parsed(AppAction.OPEN_HOME, raw)
            has(t, "главный экран", "на главный", "открой главную", "домой в приложении") ->
                Parsed(AppAction.OPEN_HOME, raw)
            // Точная команда приложения — только явно про Skynet/провайдеров.
            (t == "настройки приложения" || t == "открой настройки скайфон" || t == "открой настройки провайдеров") ->
                Parsed(AppAction.OPEN_PROVIDERS, raw, presetId = preset)
            else -> Parsed(AppAction.FREE_TASK, raw, presetId = preset)
        }
    }

    /**
     * Короткая фраза «открой/запусти <приложение или экран системы>» —
     * задача агенту (открыть системное приложение), а не команда приложения.
     * Не срабатывает на «настройки провайдеров», «настройки приложения»,
     * «настройки скайфона» — это страницы самого приложения (см. classify ниже).
     */
    fun isOpenAppTask(normalized: String): Boolean {
        val t = normalized
        if (has(t, "провайдер", "приложения", "приложение скайфон", "скайфон", "skyphone")) return false
        val openVerb = Regex("\\b(открой|открыть|открывай|запусти|запустить|запускай|перейди|идём в|пойди в|покажи|покажи мне)\\b")
        if (!openVerb.containsMatchIn(t)) return false
        val targets = listOf(
            "настройки", "настройках", "галерею", "галерея", "галереи",
            "камеру", "камера", "калькулятор", "календарь", "часы",
            "файлы", "файловый", "проводник", "телефон", "звонки",
            "сообщения", "смс", "браузер", "chrome", "карты",
            "youtube", "ютуб", "telegram", "телеграм", "whatsapp", "ватсап",
            "контакты", "заметки", "диктофон", "фотографии", "фото",
        )
        return targets.any { Regex("(^|\\s)$it(\\s|$)").containsMatchIn(t) }
    }

    /** Короткий русский ответ TTS на действие (без ключа и технических деталей). */
    fun spokenReplyRu(parsed: Parsed): String = when (parsed.action) {
        AppAction.RUN_TASK -> "Выполняю задачу."
        AppAction.STOP_TASK -> "Останавливаю."
        AppAction.OPEN_PROVIDERS -> "Открываю настройки провайдеров."
        AppAction.OPEN_ONBOARD -> "Открываю выбор модели."
        AppAction.ENABLE_ACCESSIBILITY -> "Открываю настройки специальных возможностей. Включите Skynet и нажмите разрешить."
        AppAction.CHECK_CONNECTION -> "Проверяю подключение."
        AppAction.SAVE_SETTINGS -> "Сохраняю настройки. Ключ голосом не сохраняю, только вручную в поле."
        AppAction.DELETE_KEY -> "Удалить сохранённый ключ? Скажите «да» для подтверждения или «нет» для отмены."
        AppAction.DOWNLOAD_MODEL -> "Начинаю скачивание модели. Прогресс покажу на экране."
        AppAction.SPEAK_REPLY -> "Читаю последний ответ."
        AppAction.TOGGLE_SPEAK -> "Озвучка переключена."
        AppAction.CLEAR_LOG -> "Журнал очищен."
        AppAction.REPEAT_SPEECH -> "Повторяю."
        AppAction.OPEN_HOME -> "Главный экран."
        AppAction.CONFIRM_YES -> "Подтверждено."
        AppAction.CONFIRM_NO -> "Отменено."
        AppAction.KEY_MANUAL_ONLY -> "Ключ введите вручную в поле на экране. Голосом ключ не диктуйте и я его не произношу."
        AppAction.FREE_TASK -> "Понял задачу. Выполняю."
    }

    /** Вопрос-подтверждение для опасных действий (озвучивается до действия). */
    fun confirmationQuestionRu(parsed: Parsed): String = when (parsed.action) {
        AppAction.DELETE_KEY -> "Вы точно хотите удалить сохранённый API-ключ? Скажите «да» или «нет». Ключ вслух не произносится."
        else -> "Подтвердите действие голосом: скажите «да» или «нет»."
    }

    /** Можно ли выполнять опасное действие сразу (без подтверждения)? Всегда false для DELETE_KEY. */
    fun requiresConfirmation(parsed: Parsed): Boolean =
        parsed.action == AppAction.DELETE_KEY || parsed.needsConfirmation

    /** Запрещено ли озвучивать/диктовывать ключ: всегда запрещено для KEY_MANUAL_ONLY. */
    fun mustNeverSpeakKey(parsed: Parsed): Boolean =
        parsed.action == AppAction.KEY_MANUAL_ONLY || parsed.action == AppAction.DELETE_KEY
}
