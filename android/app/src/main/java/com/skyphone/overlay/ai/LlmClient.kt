package com.skyphone.overlay.ai

import org.json.JSONArray
import org.json.JSONObject

/** Одно сообщение переписки. role: system | user | assistant. */
data class ChatMessage(
    val role: String,
    val content: String,
    /** base64 PNG без префикса data: — только для user-сообщений с изображением. */
    val imageBase64Png: String? = null,
) {
    fun toOpenAiJson(): JSONObject {
        val obj = JSONObject().put("role", role)
        if (imageBase64Png.isNullOrBlank()) {
            obj.put("content", content)
        } else {
            val parts = JSONArray()
            parts.put(JSONObject().put("type", "text").put("text", content))
            parts.put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/png;base64,$imageBase64Png"))
            )
            obj.put("content", parts)
        }
        return obj
    }
}

/**
 * Бюджет промпта для всех провайдеров (0.3.13): история агента растёт на шаг
 * (system + наблюдение со снимком + ответ + результат), и без потолка длинный
 * сценарий уводил Manus в HTTP 400 «message content must be at most 5000
 * estimated tokens» (логи 21:10, промпт до 65855 симв. на шагах 5-6), а
 * снимки base64 раздували запросы остальных провайдеров.
 *
 * Правило: system-сообщение и последнее user-наблюдение сохраняются целиком;
 * промежуточная история режется с головы по сообщениям; старые картинки
 * заменяются текстовой пометкой (картинка остаётся только в последнем
 * user-сообщении). Лимиты: Manus — [MANUS_MAX_PROMPT_CHARS] (8000 симв.;
 * сервер считает estimated tokens не посимвольно: промпт 9182 симв. проходил,
 * а 11958 — уже HTTP 400 «at most 5000 estimated tokens», лог 23:39; 8000
 * даёт запас под лимит 5000), остальные
 * облачные — [DEFAULT_MAX_PROMPT_CHARS] (24000 симв.; контекст у них ≥128k
 * токенов, потолок нужен против раздувания снимками и роста истории).
 */
object PromptBudget {
    // 8000, не 12000: на устройстве промпт 11958 симв. получил HTTP 400
    // «message content must be at most 5000 estimated tokens» (лог 23:39,
    // шаг 4 «Открой Opera»), а 9182 симв. проходил — серверный счётчик
    // токенов плотнее 4 симв./токен.
    const val MANUS_MAX_PROMPT_CHARS = 8_000
    const val DEFAULT_MAX_PROMPT_CHARS = 24_000

    /** Подсчитать «вес» сообщения в символах с учётом картинки. */
    fun messageChars(m: ChatMessage): Int =
        m.content.length + (m.imageBase64Png?.length ?: 0)

    fun totalChars(history: List<ChatMessage>): Int = history.sumOf { messageChars(it) }

    /**
     * Сжать историю под [maxChars]: system и последнее user-сообщение целиком,
     * старые картинки → текст «[снимок шага N недоступен в этой истории]»,
     * середина режется с головы. Возвращает (сжатая история, было ли сжатие).
     */
    fun compactHistory(history: List<ChatMessage>, maxChars: Int): Pair<List<ChatMessage>, Boolean> {
        if (history.isEmpty() || totalChars(history) <= maxChars) return history to false
        val systemIdx = history.indexOfFirst { it.role == "system" }
        val lastUserIdx = history.indexOfLast { it.role == "user" }
        // Старые картинки убираем всегда при сжатии (последняя остаётся).
        val stripped = history.mapIndexed { idx, m ->
            if (idx != lastUserIdx && !m.imageBase64Png.isNullOrBlank()) {
                m.copy(
                    content = (m.content + "\n[снимок этого шага был в исходной истории и здесь опущен]").trim(),
                    imageBase64Png = null,
                )
            } else m
        }
        if (totalChars(stripped) <= maxChars) return stripped to true
        // Режем середину с головы, сохраняя system и последнее user.
        val keep = ArrayList<ChatMessage>()
        var budget = maxChars
        val tail = ArrayList<ChatMessage>()
        // Последнее user-сообщение — обязательно целиком.
        if (lastUserIdx >= 0) {
            val last = stripped[lastUserIdx]
            tail.add(last)
            budget -= messageChars(last)
        }
        // Идём с конца к началу (кроме system и последнего user), пока влезает.
        for (i in stripped.indices.reversed()) {
            if (i == lastUserIdx || i == systemIdx) continue
            val m = stripped[i]
            val c = messageChars(m)
            if (budget - c < 0) continue
            budget -= c
            tail.add(0, m)
        }
        if (systemIdx >= 0) keep.add(stripped[systemIdx])
        keep.addAll(tail)
        // Если даже system+последнее не влезают: сначала сбрасываем картинку
        // ПОСЛЕДНЕГО user (D1 аудита B: oversized PNG сам по себе может
        // превышать потолок, а раньше ветка оставляла его целиком и резала
        // только текст с учётом полной длины картинки — при head<=0 итог
        // оставался >maxChars). Затем режем текст последнего user.
        if (totalChars(keep) > maxChars && lastUserIdx >= 0) {
            val lastPos = keep.indexOfLast { it === stripped[lastUserIdx] }
            var base = keep.toMutableList()
            if (lastPos >= 0 && !base[lastPos].imageBase64Png.isNullOrBlank()) {
                val m = base[lastPos]
                base[lastPos] = m.copy(
                    content = (m.content + "\n[снимок этого шага был в исходной истории и здесь опущен]").trim(),
                    imageBase64Png = null,
                )
            }
            if (totalChars(base) > maxChars && lastPos >= 0) {
                val m = base[lastPos]
                val head = (maxChars - (totalChars(base) - messageChars(m))).coerceAtLeast(0)
                base[lastPos] = m.copy(content = if (head > 0) m.content.takeLast(head) else "")
            }
            return base to true
        }
        return keep to true
    }
}

/** Ответ модели: текст для пользователя + сырой JSON команд (если модель их вернула). */
data class LlmReply(
    val text: String,
    val commands: List<JSONObject> = emptyList(),
    /** Полный сырой ответ модели (для отладки в логах, без ключей). */
    val raw: String = "",
)

class LlmException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Единый интерфейс всех провайдеров. Реализации:
 * OpenAiCompatibleClient, AnthropicClient, GeminiClient, LocalMediaPipeClient.
 */
interface LlmClient {
    val presetId: String

    /** Один ход переписки. [history] уже содержит system-сообщение первым. */
    suspend fun chat(history: List<ChatMessage>): LlmReply

    /** Проверка доступности провайдера без полноценного хода (короткий запрос). */
    suspend fun ping(): Boolean = try {
        chat(listOf(ChatMessage("user", "Ответь одним словом: готово")))
        true
    } catch (e: Exception) {
        false
    }
}

object LlmClientFactory {
    fun create(
        config: ProviderConfig,
        localModelPath: String? = null,
        onTaskStage: ((String) -> Unit)? = null,
    ): LlmClient = when {
        config.presetId == ProviderPresets.ID_CUE || config.kind == ProviderKind.MANUS -> ManusClient(config, onTaskStage = onTaskStage)
        else -> when (config.kind) {
        ProviderKind.ANTHROPIC -> AnthropicClient(config)
        ProviderKind.GEMINI -> GeminiClient(config)
        ProviderKind.LOCAL_OFFLINE -> com.skyphone.overlay.localai.LocalMediaPipeClient(
            modelPath = localModelPath,
            systemPrompt = config.systemPrompt,
        )
        ProviderKind.OPENAI_COMPATIBLE -> OpenAiCompatibleClient(config)
        ProviderKind.MANUS -> ManusClient(config, onTaskStage = onTaskStage)
        }
    }
}

/**
 * Извлечение JSON-объекта {say, commands} из свободного текста модели.
 * Модели часто оборачивают JSON в ```json … ``` или пишут текст вокруг —
 * поэтому ищем первую сбалансированную {...} и парсим её; если не нашлось,
 * весь текст считаем репликой «say» без команд.
 *
 * Усиление под реальные форматы провайдеров (особенно Manus Cue, который
 * отвечает обычным текстом, а не JSON):
 *  1) JSON ищем сначала в markdown-код-блоках ```json … ``` / ``` … ```,
 *     затем — первая сбалансированная {...} в любом месте текста;
 *  2) частые поломки JSON чиним безопасно: одинарные кавычки → двойные,
 *     trailing comma перед } или ] убираем, голые ключи без кавычек кавычим;
 *  3) понимаем альтернативные ключи: say/text/message/reply/response,
 *     commands/actions/steps, у команды — type/action/command/op/name;
 *  4) если JSON есть, но «say» пустой — текстом для пользователя берём текст
 *     вокруг JSON (префикс/постфикс), а не теряем реплику модели;
 *  5) если команд нет вовсе, но из текста следует явное открытие приложения
 *     («открою Настройки», «Открываю галерею», «Сейчас открою камеру») —
 *     детерминированный запасной разбор даёт computer.launch_app с русским
 *     алиасом из таблицы [APP_OPEN_ALIASES]. Вопросы и обсуждения
 *     («что такое настройки») запасной разбор не трогает.
 */
object ReplyParser {
    fun parse(raw: String): LlmReply {
        val trimmed = raw.trim()
        val candidates = jsonCandidates(trimmed)
        for (jsonText in candidates) {
            val obj = parseJsonLenient(jsonText) ?: continue
            val say = firstNonBlank(
                obj.optString("say"), obj.optString("text"),
                obj.optString("message"), obj.optString("reply"),
                obj.optString("response"),
            )
            val commands = ArrayList<JSONObject>()
            val arr = obj.optJSONArray("commands")
                ?: obj.optJSONArray("actions") ?: obj.optJSONArray("steps")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    // Нормализуем: некоторые модели пишут {"action":"click",...} без префикса computer.
                    commands.add(normalizeCommand(item))
                }
            }
            if (say.isNotBlank() || commands.isNotEmpty()) {
                val around = textAroundJson(trimmed, jsonText)
                val finalSay = say.ifBlank { around }.ifBlank { trimmed }
                return LlmReply(text = finalSay, commands = commands, raw = raw)
            }
        }
        // Командного JSON нет. Запасной разбор: явное открытие приложения
        // из обычного текста модели (типичный ответ Manus прозой).
        val fallback = fallbackLaunchApp(trimmed)
        return LlmReply(text = trimmed, commands = fallback, raw = raw)
    }

    fun normalizeCommand(item: JSONObject): JSONObject {
        val out = JSONObject(item.toString())
        var type = out.optString("type")
        if (type.isBlank()) {
            type = firstNonBlank(
                out.optString("action"), out.optString("command"),
                out.optString("op"), out.optString("name"),
            )
            if (type.isNotBlank()) out.put("type", type)
        }
        if (type.isNotBlank() && !type.startsWith("computer.")) {
            // CommandExecutor понимает именно computer.stop / computer.hangup —
            // голые "stop"/"hangup" от моделей приводим к ним же.
            out.put("type", "computer.$type")
        }
        if (out.optString("type") == "computer.click" && !out.has("x") && out.has("cx")) {
            out.put("x", out.optDouble("cx")).put("y", out.optDouble("cy"))
        }
        // launch_app: поле с названием приложения может называться по-разному.
        if (out.optString("type") == "computer.launch_app" && appNameOf(out).isBlank()) {
            val alt = firstNonBlank(
                out.optString("app_name"), out.optString("application"),
                out.optString("target"), out.optString("package_name"),
            )
            if (alt.isNotBlank()) out.put("name", alt)
        }
        return out
    }

    private fun firstNonBlank(vararg values: String): String =
        values.firstOrNull { it.isNotBlank() }.orEmpty()

    private fun appNameOf(cmd: JSONObject): String = firstNonBlank(
        cmd.optString("app"), cmd.optString("package"), cmd.optString("name"),
    )

    /**
     * Кандидаты JSON-подстрок в порядке приоритета: сначала содержимое
     * markdown-код-блоков, затем первая сбалансированная {...} в тексте.
     */
    fun jsonCandidates(text: String): List<String> {
        val out = ArrayList<String>()
        val fence = Regex("```(?:json)?\\s*\\n?(.*?)```", RegexOption.DOT_MATCHES_ALL)
        for (m in fence.findAll(text)) {
            val block = m.groupValues[1].trim()
            extractJsonObject(block)?.let { if (it !in out) out.add(it) }
            if (block.startsWith("{") && block !in out) out.add(block)
        }
        extractJsonObject(text)?.let { if (it !in out) out.add(it) }
        return out
    }

    /** Текст вокруг JSON-подстроки (префикс + постфикс), без самого JSON. */
    fun textAroundJson(text: String, jsonText: String): String {
        val idx = text.indexOf(jsonText)
        if (idx < 0) return ""
        val before = text.substring(0, idx)
        val after = text.substring(idx + jsonText.length)
        return (before + "\n" + after)
            .replace(Regex("```(?:json)?"), "")
            .trim().trim('`', ' ', '\n')
    }

    /**
     * Распарсить JSON мягко: сначала как есть, затем после безопасного ремонта
     * частых поломок моделей (одинарные кавычки, trailing comma, голые ключи).
     */
    fun parseJsonLenient(text: String): JSONObject? {
        runCatching { JSONObject(text) }.getOrNull()?.let { return it }
        val repaired = repairJson(text)
        if (repaired != text) runCatching { JSONObject(repaired) }.getOrNull()?.let { return it }
        return null
    }

    /** Безопасный ремонт: только синтаксис, значения не трогаем. */
    fun repairJson(text: String): String {
        var s = text
        // Одинарные кавычки вокруг ключей/строк → двойные (если внутри нет двойных).
        s = Regex("'([^'\"\\\\]*)'").replace(s) { "'" + it.groupValues[1].replace("\"", "'") + "'" }
            .replace("'", "\"")
        // Голые ключи {say: ...} / ,commands: → в кавычках.
        s = Regex("([{,])\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*:").replace(s) { "${it.groupValues[1]}\"${it.groupValues[2]}\":" }
        // Trailing comma перед закрывающей скобкой.
        s = Regex(",\\s*([}\\]])").replace(s) { it.groupValues[1] }
        return s
    }

    /** Первая сбалансированная JSON-объект-скобка, игнорируя строки. */
    fun extractJsonObject(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
        }
        return null
    }

    /**
     * Русские алиасы приложений для запасного разбора: фраза модели →
     * значение поля name у computer.launch_app (дальше резолвит AppLauncher:
     * «настройки» → системные настройки, «галерея» → по имени/пакету и т.д.).
     * Ключи — нормализованные фразы после глагола открытия.
     */
    val APP_OPEN_ALIASES: List<Pair<String, String>> = listOf(
        "настройки" to "настройки",
        "settings" to "настройки",
        "галерея" to "галерея",
        "галерею" to "галерея",
        "фотографии" to "галерея",
        "фотографий" to "галерея",
        "фото" to "галерея",
        "камера" to "камера",
        "камеру" to "камера",
        "калькулятор" to "калькулятор",
        "калькуляторa" to "калькулятор",
        "календарь" to "календарь",
        "календарьa" to "календарь",
        "часы" to "часы",
        "будильник" to "часы",
        "файлы" to "файлы",
        "файловый менеджер" to "файлы",
        "проводник" to "файлы",
        "телефон" to "телефон",
        "звонки" to "телефон",
        "сообщения" to "сообщения",
        "смс" to "сообщения",
        "браузер" to "браузер",
        "chrome" to "браузер",
        "карты" to "карты",
        "youtube" to "youtube",
        "ютуб" to "youtube",
        "telegram" to "telegram",
        "телеграм" to "telegram",
        "whatsapp" to "whatsapp",
        "ватсап" to "whatsapp",
        "контакты" to "контакты",
        "заметки" to "заметки",
        "диктофон" to "диктофон",
    )

    /** Глаголы открытия (императив/первое лицо/настоящее) в ответе модели. */
    private val OPEN_VERBS = listOf(
        "открою", "открываю", "открыть", "открой", "открываем", "открываю сейчас",
        "запускаю", "запущу", "запустить", "запусти", "запускаем",
        "перехожу в", "перейду в", "перейти в", "перейдите в",
        "открываю приложение", "открываю настройки",
    )

    /**
     * Запасной разбор простого открытия приложения из обычного текста.
     * Срабатывает только на явном подтверждении действия («открою …»,
     * «открываю …», «запускаю …», «перехожу в …») и известном алиасе.
     * Вопросы («что такое настройки?») и обсуждения не трогает.
     * Возвращает список из одной команды launch_app или пустой список.
     */
    fun fallbackLaunchApp(text: String): List<JSONObject> {
        // D5 аудита B: знак вопроса проверяем ДО удаления пунктуации —
        // раньше replace("[.,!?…]"," ") стирал "?", и проверка
        // norm.contains("?") была мёртвой веткой («открываю настройки?» мог
        // дать launch_app вместо вопроса).
        if (text.contains('?')) return emptyList()
        val norm = text.lowercase().replace('ё', 'е')
            .replace(Regex("[.,!?;:\"«»()\\[\\]{}]"), " ")
        // Вопросы без знака: «что такое настройки», «расскажи про галерею».
        if (Regex("\\b(что|как|почему|зачем|расскажи|объясни|опиши)\\b").containsMatchIn(norm) &&
            OPEN_VERBS.none { it in norm }
        ) return emptyList()
        val verb = OPEN_VERBS.firstOrNull { Regex("(^|\\s)$it(\\s|$)").containsMatchIn(norm) }
            ?: return emptyList()
        val afterVerb = norm.substring(norm.indexOf(verb) + verb.length).trim()
        // Алиас ищем по границе слова в начале хвоста после глагола.
        val alias = APP_OPEN_ALIASES
            .sortedByDescending { it.first.length }
            .firstOrNull { (phrase, _) ->
                afterVerb == phrase || afterVerb.startsWith("$phrase ") || afterVerb.startsWith("$phrase.")
            } ?: return emptyList()
        val cmd = JSONObject()
            .put("type", "computer.launch_app")
            .put("name", alias.second)
        return listOf(cmd)
    }

    /** Человеческое описание команды для журнала (без сырого JSON). */
    fun describeCommandRu(cmd: JSONObject): String {
        val type = cmd.optString("type").removePrefix("computer.")
        val app = firstNonBlank(cmd.optString("name"), cmd.optString("app"), cmd.optString("package"))
        return when (type) {
            "launch_app", "open_app" -> if (app.isNotBlank()) "открыть приложение «$app»" else "открыть приложение"
            "click" -> "нажать на экран"
            "long_press" -> "долгое нажатие"
            "scroll" -> "прокрутить экран"
            "text", "type" -> "ввести текст"
            "tap_text" -> "нажать по тексту на экране"
            "back" -> "назад"
            "home" -> "домой"
            "stop" -> "остановить"
            "hangup" -> "завершить сессию"
            "wait" -> "подождать"
            "sleep" -> "подождать"
            else -> if (type.isBlank()) "команда" else "команда $type"
        }
    }
}
