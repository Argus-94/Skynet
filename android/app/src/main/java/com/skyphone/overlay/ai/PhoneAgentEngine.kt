package com.skyphone.overlay.ai

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.AppLog
import com.skyphone.overlay.input.CommandExecutor
import com.skyphone.overlay.input.ScreenBounds
import com.skyphone.overlay.input.SkyAccessibilityService
import com.skyphone.overlay.webrtc.RemoteCommandUpdate
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException

/**
 * Текстовый агент управления телефоном для внешних провайдеров и локальной модели.
 *
 * Цикл: задача пользователя → снимок экрана (если capturer задан) + список
 * элементов из accessibility → запрос к провайдеру → JSON-команды →
 * выполнение через существующий CommandExecutor (тот же путь, что у голосовой
 * сессии Skydive) → наблюдение результата → следующий шаг.
 *
 * Координаты модель отдаёт долями экрана 0..1 — здесь они переводятся
 * в видео-пиксели через ScreenGeometry и кладутся в те же поля,
 * которые понимает CommandExecutor (x/y в видео-пикселях, как в протоколе Skydive).
 */

data class UiElementSnapshot(
    val text: String,
    val contentDesc: String,
    val clickable: Boolean,
    val bounds: ScreenBounds,
    val editable: Boolean = false,
    val hintText: String = "",
) {
    fun describe(): String {
        val label = listOf(text, contentDesc, hintText).firstOrNull { it.isNotBlank() }?.take(120) ?: return ""
        val kind = when {
            editable -> "поле ввода"
            clickable -> "кнопка"
            else -> "элемент"
        }
        return "[$kind] \"$label\" в (${bounds.left},${bounds.top})-(${bounds.right},${bounds.bottom})"
    }
}

fun interface ScreenSnapshotProvider {
    /** PNG-снимок экрана в base64 или null, если снимок недоступен. */
    suspend fun capturePngBase64(): String?
}

fun interface UiTreeProvider {
    /** Видимые элементы текущего экрана (текст/описание/граница) или пустой список. */
    fun currentElements(): List<UiElementSnapshot>
}

object AccessibilityUiTree : UiTreeProvider {
    override fun currentElements(): List<UiElementSnapshot> {
        val service = SkyAccessibilityService.instance ?: return emptyList()
        return service.snapshotVisibleElements()
    }
}

data class AgentStepResult(
    val step: Int,
    val say: String,
    val commandsExecuted: Int,
    val finished: Boolean,
)

class PhoneAgentEngine(
    private val client: LlmClient,
    private val config: ProviderConfig,
    private val executor: CommandExecutor,
    private val geometry: (context: Context) -> com.skyphone.overlay.capture.ScreenGeometry,
    private val snapshotProvider: ScreenSnapshotProvider? = null,
    private val uiTreeProvider: UiTreeProvider = AccessibilityUiTree,
    private val context: Context,
    private val onStatus: (String) -> Unit = {},
    private val onSay: (String) -> Unit = {},
    private val isCancelled: () -> Boolean = { false },
    // Часы движка: по умолчанию elapsedRealtime (та же шкала, что ждёт
    // CommandExecutor); в чистых JVM-тестах подставляется фейк, иначе
    // android.os.SystemClock не замокирован и матрица провайдеров падает.
    private val elapsedClock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private val history = ArrayList<ChatMessage>()
    private val counter = AtomicLong(0)

    init {
        history.add(ChatMessage("system", config.systemPrompt))
    }

    /**
     * Выполнить задачу пользователя пошагово. Возвращает последнее сообщение модели.
     * [task] — текст задачи по-русски.
     */
    suspend fun runTask(task: String): String {
        var lastSay = ""
        // 0.3.27: была ли хоть одна реально исполненная команда за всю
        // задачу (лог 004933: шаги 1–2 выполнили «Открой диалог», а шаг 3
        // с пустыми командами озвучивался как отказ). Честный финал
        // пустой задачи — только когда действий не было ВООБЩЕ.
        var executedAny = false
        var step = 0
        // Трасса по стадиям одной строкой на стадию — видна владельцу в журнале.
        AppLog.i(AppLog.TAG_AGENT, "runTask старт: задача=\"${task.take(200)}\" провайдер=${config.presetId} модель=${config.model}")
        onStatus("Услышал: $task")
        // Детерминированный поиск в браузере поверх модели (0.3.22, уточнение
        // владельца): явный «найди … в интернете» не зависит от того,
        // догадается ли модель вернуть верную команду. Запрос вписывается
        // именно тот, что назвал владелец, в поле поиска дефолтного браузера
        // (или уже открытого браузера в фокусе — без повторного запуска).
        val searchQuery = SearchIntent.extractQuery(task)
        if (searchQuery != null && !isCancelled()) {
            AppLog.i(AppLog.TAG_AGENT, "SearchIntent: явный поисковый запрос владельца, запрос=\"${searchQuery.take(120)}\"")
            val result = executeDeterministicSearch(searchQuery)
            // 0.3.23: результат детерминированного поиска озвучивается.
            // Раньше ветка делала return без onSay — вызывающий код озвучивает
            // только onSay во время runTask, поэтому «Приложение не найдено…»
            // после трёх FAIL в логе 23:54 владелец не услышал.
            onSay(result)
            AppLog.i(AppLog.TAG_AGENT, "SearchIntent: озвучен результат поиска: $result")
            return result
        }
        while (step < config.maxSteps) {
            if (isCancelled()) {
                AppLog.i(AppLog.TAG_AGENT, "runTask остановлен пользователем на шаге $step")
                onStatus("Остановлено: выполнение остановлено пользователем")
                return lastSay.ifBlank { "Выполнение остановлено" }
            }
            step++
            onStatus("Шаг $step/${config.maxSteps}: смотрю экран и спрашиваю модель…")

            val observation = buildObservation(task, step)
            history.add(observation)
            val screenInfo = observationScreenInfo(observation)
            AppLog.i(AppLog.TAG_AGENT, "Шаг $step: снятие экрана — элементов=${screenInfo.count}, картинка=${if (screenInfo.hasImage) "есть" else "нет"}, размер промпта=${observation.content.length} симв.")
            onStatus("Снял экран: ${screenInfo.count} элементов, снимок ${if (screenInfo.hasImage) "есть" else "нет"}")
            onStatus("Модель работает…")
            val chatT0 = System.currentTimeMillis()
            val reply = try {
                client.chat(history.toList())
            } catch (e: LlmException) {
                AppLog.e(AppLog.TAG_AGENT, "Шаг $step: провайдер вернул ошибку за ${System.currentTimeMillis() - chatT0}мс: ${e.message}", e)
                throw e
            } catch (e: CancellationException) {
                // Отмена пользователем (STOP_BY_USER) — не ошибка провайдера:
                // не шуметь стеком и не превращать в «Модель не ответила».
                AppLog.i(AppLog.TAG_AGENT, "Шаг $step: задача отменена пользователем во время запроса провайдера")
                onStatus("Остановлено пользователем")
                return lastSay.ifBlank { "Выполнение остановлено" }
            } catch (e: Exception) {
                AppLog.e(AppLog.TAG_AGENT, "Шаг $step: непредвиденная ошибка провайдера за ${System.currentTimeMillis() - chatT0}мс: ${e.javaClass.simpleName}: ${e.message}", e)
                throw LlmException("Модель не ответила. Проверьте интернет, адрес провайдера и ключ.", e)
            }
            AppLog.i(AppLog.TAG_AGENT, "Шаг $step: модель ответила за ${System.currentTimeMillis() - chatT0}мс, команд=${reply.commands.size}, сырой ответ=${if (reply.raw.trimStart().startsWith("{") || reply.raw.contains("\"commands\"")) "JSON" else "проза"} (длина ${reply.raw.length})")
            if (reply.text.isNotBlank()) {
                lastSay = reply.text
                onSay(reply.text)
                AppLog.i(AppLog.TAG_AGENT, "[phone-agent] step=$step say=${reply.text.take(160)}")
            }
            history.add(ChatMessage("assistant", reply.raw.ifBlank { reply.text }))

            // Защита от лишних действий: «открой приложение» без названного
            // сайта/запроса — только launch_app, без последующих тапов/ввода
            // в открывшемся приложении (эпизод Opera 23:39: модель тапала
            // вместо launch_app и открыла сайт без просьбы).
            val guarded = LaunchGuard.guard(task, reply.commands)
            if (guarded.blocked.isNotEmpty()) {
                AppLog.w(AppLog.TAG_AGENT, "LaunchGuard: задача только открыть приложение, лишние команды шага $step отброшены: ${guarded.blocked.joinToString(", ")}")
                onStatus("Не выполняю лишние действия после открытия приложения")
            }
            val effectiveCommands = guarded.commands

            if (effectiveCommands.isEmpty()) {
                // Запасной разбор: модель ответила прозой без команд, но из текста
                // следует открытие приложения — выполняем его детерминированно.
                val fallback = ReplyParser.fallbackLaunchApp(reply.text.ifBlank { reply.raw })
                AppLog.i(AppLog.TAG_AGENT, "Шаг $step: команд в ответе нет, запасной разбор прозы дал ${fallback.size} команд")
                if (fallback.isNotEmpty() && !isCancelled()) {
                    val desc = fallback.joinToString(", ") { ReplyParser.describeCommandRu(it) }
                    AppLog.i(AppLog.TAG_EXEC, "Шаг $step: выполняю запасные команды: $desc")
                    onStatus("Модель ответила без команд — выполняю: $desc")
                    val guardedFallback = LaunchGuard.guard(task, fallback)
                    if (guardedFallback.blocked.isNotEmpty()) {
                        AppLog.w(AppLog.TAG_AGENT, "LaunchGuard: запасные команды шага $step отброшены: ${guardedFallback.blocked.joinToString(", ")}")
                    }
                    val updates = guardedFallback.commands.map { cmd ->
                        RemoteCommandUpdate(
                            commandId = "agent-" + counter.incrementAndGet() + "-" + UUID.randomUUID().toString().take(8),
                            op = "command",
                            inputVideoCaptureNtpMs = null,
                            command = normalizeCoordinates(cmd),
                        )
                    }
                    val execT0 = elapsedClock()
                    val result = executor.executeBatch(updates, execT0)
                    AppLog.i(AppLog.TAG_EXEC, "Шаг $step: executeBatch (запасные команды) за ${elapsedClock() - execT0}мс, команд=${updates.size}")
                    val note = launchFailureNote(guardedFallback.commands, result.results)
                    if (note != null) {
                        onStatus(note)
                        return note
                    }
                    onStatus("Готово")
                    return lastSay.ifBlank { "Готово" }
                }
                // 0.3.26: команды модели были отброшены guard'ом (или их не
                // было вовсе) — задача НЕ выполнена. Раньше возвращался
                // lastSay («Открываю…» из ответа модели), и владелец слышал
                // обещание вместо честного «не открыл» (логи 00:26–00:30,
                // 8 повторов одной фразы). Честный финал озвучивается всегда.
                // 0.3.27: модель завершила пустым шагом УЖЕ выполненную
                // задачу («Диалог открыт», «Диалог уже закрыт») — это успех,
                // а не отказ: возвращаем её say. Отказ — только если за
                // задачу не исполнено ни одной команды (лог 004933).
                if (executedAny && guarded.blocked.isEmpty()) {
                    AppLog.i(AppLog.TAG_AGENT, "Шаг $step: пустой финальный шаг после выполненных действий — задача завершена успешно: ${reply.text.take(120)}")
                    onStatus("Готово")
                    return lastSay.ifBlank { "Готово" }
                }
                val honest = when {
                    guarded.blocked.isNotEmpty() ->
                        "Не открыл: заблокировал лишние действия (${guarded.blocked.joinToString(", ")}). Повторите, пожалуйста."
                    else -> "Не выполнил: модель не дала команд. Повторите, пожалуйста."
                }
                AppLog.w(AppLog.TAG_AGENT, "Шаг $step: задача завершена без действий — $honest")
                onStatus("Модель завершила без действий: ${reply.text.take(120)}")
                onSay(honest)
                return honest
            }
            onStatus("Модель ответила")
            val executing = effectiveCommands.joinToString(", ") { ReplyParser.describeCommandRu(it) }
            onStatus("Выполняю: $executing")

            val updates = effectiveCommands.map { cmd ->
                RemoteCommandUpdate(
                    commandId = "agent-" + counter.incrementAndGet() + "-" + UUID.randomUUID().toString().take(8),
                    op = "command",
                    inputVideoCaptureNtpMs = null,
                    command = normalizeCoordinates(cmd),
                )
            }
            val execT0 = elapsedClock()
            val result = executor.executeBatch(updates, execT0)
            AppLog.i(AppLog.TAG_EXEC, "Шаг $step: executeBatch за ${elapsedClock() - execT0}мс, команд=${updates.size}")
            if (result.results.any { it.optString("status") == "succeeded" }) executedAny = true
            val launchNote = launchFailureNote(effectiveCommands, result.results)
            if (launchNote != null) {
                onStatus(launchNote)
                onSay(launchNote)
                return launchNote
            }
            // Задача «просто открыть приложение» завершается сразу после
            // успешного запуска: модель не ходит кругами по открывшемуся
            // приложению и не открывает то, о чём не просили.
            if (LaunchGuard.isPlainOpenTask(task) && effectiveCommands.any {
                    it.optString("type") in setOf("computer.launch_app", "computer.open_app")
                }) {
                AppLog.i(AppLog.TAG_AGENT, "Шаг $step: приложение открыто по задаче «просто открыть» — задача завершена без дальнейших шагов")
                onStatus("Готово")
                return lastSay.ifBlank { "Готово" }
            }
            if (result.stopRequested || result.hangupRequested) {
                onStatus("Готово")
                return lastSay.ifBlank { "Остановлено по команде модели" }
            }
            history.add(
                ChatMessage(
                    "user",
                    "Результат команд шага $step: ${summarizeResults(result.results)}. " +
                        "Продолжай задачу или заверши пустым списком commands."
                )
            )
        }
        onStatus("Остановлено: достигнут лимит шагов (${config.maxSteps}). ${lastSay.take(120)}")
        return lastSay.ifBlank { "Не успел завершить за ${config.maxSteps} шагов" }
    }

    /** Сколько элементов экрана попало в наблюдение и есть ли снимок. */
    private data class ScreenInfo(val count: Int, val hasImage: Boolean)

    private fun observationScreenInfo(observation: ChatMessage): ScreenInfo {
        val count = Regex("(?m)^- \\[").findAll(observation.content).count()
        return ScreenInfo(count, !observation.imageBase64Png.isNullOrBlank())
    }

    /**
     * Если запуск приложения не удался (нет такого приложения / неоднозначно /
     * не запустилось) — человеческая русская строка для журнала и озвучки.
     * Иначе null. Коды executor: app_not_found / app_ambiguous / app_launch_failed.
     */
    private fun launchFailureNote(commands: List<JSONObject>, results: List<JSONObject>): String? {
        for ((i, cmd) in commands.withIndex()) {
            if (cmd.optString("type") !in setOf("computer.launch_app", "computer.open_app")) continue
            val code = results.getOrNull(i)?.optString("code").orEmpty()
            val status = results.getOrNull(i)?.optString("status").orEmpty()
            if (status == "succeeded") continue
            val app = listOf(cmd.optString("name"), cmd.optString("app"), cmd.optString("package"))
                .firstOrNull { it.isNotBlank() }.orEmpty()
            return when (code) {
                "app_not_found" -> "Приложение не найдено: ${app.ifBlank { "неизвестное" }}. Проверьте название и попробуйте ещё раз."
                "app_ambiguous" -> "Несколько приложений подходят под «$app». Уточните название."
                "app_launch_failed" -> "Не удалось открыть приложение «$app». Попробуйте ещё раз."
                else -> if (code.isNotBlank()) "Не удалось открыть приложение «$app»: $code" else null
            }
        }
        return null
    }

    /**
     * Детерминированный поиск: если браузер уже в фокусе и на экране есть
     * поле поиска (editable) — фокус + ввод запроса + Enter без запуска.
     * Иначе — запуск браузера (launch_app по умолчанию через executor)
     * и затем та же ветка поля поиска на следующем снимке дерева.
     * Возвращает человеческую строку для озвучки; неудача — честный failed
     * в статусе, а не молчаливый левый контент.
     */
    private suspend fun executeDeterministicSearch(query: String): String {
        fun cmds(list: List<JSONObject>) = list.map { cmd ->
            RemoteCommandUpdate(
                commandId = "agent-" + counter.incrementAndGet() + "-" + UUID.randomUUID().toString().take(8),
                op = "command",
                inputVideoCaptureNtpMs = null,
                command = normalizeCoordinates(cmd),
            )
        }
        fun searchField(elements: List<UiElementSnapshot>): UiElementSnapshot? =
            SearchIntent.findSearchField(elements)
        fun typeAndEnterCommands(field: UiElementSnapshot): List<JSONObject> {
            val geo = geometry(context)
            val cx = ((field.bounds.left + field.bounds.right) / 2.0 / geo.physW).toFloat()
            val cy = ((field.bounds.top + field.bounds.bottom) / 2.0 / geo.physH).toFloat()
            return listOf(
                JSONObject().put("type", "computer.click").put("x", cx.toDouble()).put("y", cy.toDouble()),
                JSONObject().put("type", "computer.text").put("text", query),
                JSONObject().put("type", "computer.press").put("key", "enter"),
            )
        }
        fun snapshot(labelText: String): List<UiElementSnapshot> {
            val elements = runCatching { uiTreeProvider.currentElements() }.getOrDefault(emptyList())
            val field = searchField(elements)
            AppLog.i(
                AppLog.TAG_AGENT,
                "SearchIntent: снимок $labelText — элементов=${elements.size}, поле поиска=" +
                    (field?.let { "найдено editable ${it.bounds.left},${it.bounds.top}" } ?: "не найдено"),
            )
            return elements
        }
        suspend fun tapField(field: UiElementSnapshot) {
            val geo = geometry(context)
            val cx = ((field.bounds.left + field.bounds.right) / 2.0 / geo.physW).toFloat()
            val cy = ((field.bounds.top + field.bounds.bottom) / 2.0 / geo.physH).toFloat()
            executor.executeBatch(
                cmds(listOf(JSONObject().put("type", "computer.click").put("x", cx.toDouble()).put("y", cy.toDouble()))),
                elapsedClock(),
            )
        }
        // Поле уже editable — ввод сразу. Иначе кликабельный поисковый элемент
        // (omnibox Opera до тапа не-editable) → тап → переснимок → editable.
        suspend fun fieldAfterTap(elements: List<UiElementSnapshot>): UiElementSnapshot? {
            searchField(elements)?.let { return it }
            val tappable = SearchIntent.findSearchFieldCandidate(elements) ?: return null
            AppLog.i(AppLog.TAG_AGENT, "SearchIntent: editable-поля нет, тапаю кликабельный поисковый элемент и переснимаю дерево")
            tapField(tappable)
            val after = snapshot("после тапа по поисковому элементу")
            return searchField(after)
        }
        suspend fun typeInto(field: UiElementSnapshot, where: String): String {
            val list = typeAndEnterCommands(field)
            val res = executor.executeBatch(cmds(list), elapsedClock())
            val ok = res.results.all { it.optString("status") == "succeeded" }
            AppLog.i(AppLog.TAG_AGENT, "SearchIntent: ввод $where ok=$ok")
            return if (ok) "Ищу: $query" else "Не удалось ввести запрос в поле поиска браузера"
        }

        val before = snapshot("до запуска (открыт ли браузер)")
        val fieldNow = fieldAfterTap(before)
        if (fieldNow != null) {
            onStatus("Браузер уже открыт — вписываю запрос в поле поиска")
            return typeInto(fieldNow, "в уже открытом браузере")
        }
        onStatus("Открываю браузер и ищу: $query")
        // «браузер» без явного имени: AppLauncher резолвит системный
        // дефолтный браузер (0.3.23), а не только Chrome/Firefox.
        val launchCmd = JSONObject().put("type", "computer.launch_app").put("name", "браузер")
        val launchRes = executor.executeBatch(cmds(listOf(launchCmd)), elapsedClock())
        val launchNote = launchFailureNote(listOf(launchCmd), launchRes.results)
        if (launchNote != null) {
            onStatus(launchNote)
            return launchNote
        }
        // После запуска снимок дерева заново: omnibox/поле поиска нового браузера.
        val after = snapshot("после запуска браузера")
        val field = fieldAfterTap(after)
        if (field == null) {
            AppLog.w(AppLog.TAG_AGENT, "SearchIntent: поле поиска не найдено на экране после запуска браузера")
            onStatus("Браузер открыт, но поле поиска не найдено — запрос не введён")
            return "Браузер открыт, но поле поиска не найдено"
        }
        return typeInto(field, "после запуска браузера")
    }

    private suspend fun buildObservation(task: String, step: Int): ChatMessage {
        val geo = geometry(context)
        val elements = runCatching { uiTreeProvider.currentElements() }.getOrDefault(emptyList())
        val image = snapshotProvider?.let { runCatching { it.capturePngBase64() }.getOrNull() }
        val sb = StringBuilder()
        sb.append("Задача пользователя: ").append(task).append("\n")
        sb.append("Шаг: ").append(step).append(" из ").append(config.maxSteps).append("\n")
        sb.append("Экран: ${geo.physW}x${geo.physH} px, поворот ${geo.rotation}. Координаты ссылайся долями 0..1.\n")
        if (elements.isNotEmpty()) {
            sb.append("Элементы на экране:\n")
            for (el in elements.take(40)) {
                val line = el.describe()
                if (line.isNotBlank()) sb.append("- ").append(line).append("\n")
            }
            if (elements.size > 40) {
                sb.append("…ещё ").append(elements.size - 40).append(" элементов не показаны (список обрезан под бюджет промпта).\n")
            }
            if (image.isNullOrBlank()) {
                sb.append("Снимок экрана недоступен: опирайся только на список элементов выше.\n")
            }
        } else {
            if (!image.isNullOrBlank()) {
                sb.append("Список элементов недоступен: опирайся на снимок экрана, прикреплённый к этому сообщению.\n")
            } else {
                // Ни дерева, ни снимка: честно говорим модели не выдумывать экран.
                // Пользователю это покажет движок отдельным статусом ниже.
                sb.append("Экран недоступен: ни снимок, ни список элементов не получены. Не выдумывай содержимое экрана; верни пустой список commands и объясни в say, что экран недоступен.\n")
            }
        }
        sb.append("Верни JSON: {\"say\":\"...\",\"commands\":[...]}. Команды: computer.click{x,y}, computer.long_press{x,y}, computer.scroll{x,y,x2,y2}, computer.text{text}, computer.tap_text{text}, computer.launch_app{name}, computer.back, computer.home, computer.stop.")
        sb.append(" Если пользователь просит просто открыть приложение (например «открой Opera» или «открой браузер») — верни ровно одну команду computer.launch_app{name} с названием приложения и НЕ добавляй после неё click/tap_text/text: не открывай никаких сайтов, ссылок и поисковых запросов, которых пользователь не называл. Страницу или поиск открывай только если пользователь сам назвал конкретный сайт или запрос.")
        return ChatMessage("user", sb.toString(), imageBase64Png = image)
    }

    /**
     * Модель отдаёт координаты долями 0..1 (x/y/x2/y2 в [0,1]) или уже пикселями (>1).
     * CommandExecutor ждёт пиксели в полях x/y — приводим доли к пикселям.
     */
    private fun normalizeCoordinates(cmd: JSONObject): JSONObject {
        val out = JSONObject(cmd.toString())
        val geo = geometry(context)
        // CommandExecutor работает в ВИДЕО-пикселях (как протокол Skydive):
        // clamp к videoW/videoH и потом сам переводит в физические пиксели.
        // Поэтому доли 0..1 переводим именно в видео-размер, а значения >1
        // считаем уже видео-пикселями.
        fun conv(key: String, maxPx: Int) {
            if (!out.has(key)) return
            val v = out.optDouble(key, Double.NaN)
            if (v.isNaN()) return
            val px = if (v in 0.0..1.0) v * maxPx else v
            out.put(key, px.coerceIn(0.0, (maxPx - 1).toDouble()))
        }
        conv("x", geo.videoW)
        conv("y", geo.videoH)
        conv("x2", geo.videoW)
        conv("y2", geo.videoH)
        // Некоторые модели пишут центр как cx/cy — поддерживаем.
        if (!out.has("x") && out.has("cx")) {
            val v = out.optDouble("cx")
            out.put("x", if (v in 0.0..1.0) v * geo.videoW else v)
        }
        if (!out.has("y") && out.has("cy")) {
            val v = out.optDouble("cy")
            out.put("y", if (v in 0.0..1.0) v * geo.videoH else v)
        }
        // computer.scroll в CommandExecutor понимает dx/dy (сдвиг в видео-пикселях),
        // а модели часто пишут x1/y1 -> x2/y2. Переводим: старт в x/y, сдвиг = старт - конец
        // (скролл вверх пальцем = контент вверх = dy отрицательный в терминах жеста... executor
        // строит жест от старта к (старт-dx, старт-dy), поэтому dx = x - x2, dy = y - y2).
        if (out.optString("type") == "computer.scroll" && out.has("x2") && out.has("y2")) {
            val x1 = out.optDouble("x", Double.NaN)
            val y1 = out.optDouble("y", Double.NaN)
            val x2 = out.optDouble("x2")
            val y2 = out.optDouble("y2")
            if (!x1.isNaN() && !y1.isNaN()) {
                if (!out.has("dx")) out.put("dx", x1 - x2)
                if (!out.has("dy")) out.put("dy", y1 - y2)
            }
        }
        return out
    }

    private fun summarizeResults(results: List<JSONObject>): String =
        results.joinToString("; ") { r ->
            val id = r.optString("command_id")
            val status = r.optString("status")
            val code = r.optString("code")
            if (code.isNotBlank()) "$id=$status($code)" else "$id=$status"
        }.ifBlank { "нет команд" }


    companion object {
        fun bitmapToBase64Png(bitmap: Bitmap, maxEdge: Int = 720): String? {
            return runCatching {
                val scaled = if (maxOf(bitmap.width, bitmap.height) > maxEdge) {
                    val scale = maxEdge.toFloat() / maxOf(bitmap.width, bitmap.height)
                    Bitmap.createScaledBitmap(
                        bitmap,
                        (bitmap.width * scale).toInt().coerceAtLeast(1),
                        (bitmap.height * scale).toInt().coerceAtLeast(1),
                        true,
                    )
                } else bitmap
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.PNG, 90, out)
                if (scaled !== bitmap) scaled.recycle()
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            }.getOrNull()
        }
    }
}

/**
 * Чистая защита открытия приложений от лишних действий модели.
 *
 * Задача вида «открой браузер / открой Opera» без названного сайта, URL
 * или поискового запроса = только launch_app. Любые click/tap_text/text/
 * scroll после запуска в том же шаге отбрасываются и логируются движком
 * как blocked (без секретов). Если владелец сам назвал сайт/URL/запрос —
 * ограничение не применяется. URL из экрана или прошлых шагов никогда не
 * переиспользуется: решение принимается только по тексту текущей задачи.
 */
object LaunchGuard {
    data class Guarded(val commands: List<JSONObject>, val blocked: List<String>)

    private val URL_HINT = Regex("(https?://|www\\.|\\b[a-z0-9-]+\\.(com|ru|net|org|io|dev|app|ua|kz|by)\\b|сайт\\s+\\S+|страниц\\w*\\s+\\S+|найди|поиск|запрос)", RegexOption.IGNORE_CASE)

    // 0.3.26 (логи 00:26–00:30 на устройстве): «открой вкладку …», «открой
    // пункт …», «открой этот раздел», «открой там где …» — это НЕ «просто
    // открыть приложение»: владелец просит открыть элемент уже открытого
    // приложения. Раньше такие фразы попадали в plain-open, guard отбрасывал
    // tap_text/click модели, задача завершалась без единого действия, а
    // владелец слышал «Открываю…» и повторял фразу 8 раз подряд.
    private val CONTINUATION_HINT = Regex(
        "(вкладк\\w*|пункт\\w*|раздел\\w*|страниц\\w*|меню|там\\s+где|этот\\s+раздел|сообщени\\w*|чат\\w*|диалог\\w*)",
        RegexOption.IGNORE_CASE,
    )

    fun isPlainOpenTask(task: String): Boolean {
        val t = task.lowercase()
        val opens = listOf("открой", "открыть", "запусти", "запустить", "open", "launch")
            .any { it in t }
        if (!opens) return false
        if (URL_HINT.containsMatchIn(task)) return false
        if (CONTINUATION_HINT.containsMatchIn(task)) return false
        // «открой браузер и сайт example.com» — назван сайт, не plain.
        return true
    }

    fun guard(task: String, commands: List<JSONObject>): Guarded {
        if (!isPlainOpenTask(task)) return Guarded(commands, emptyList())
        val launchIdx = commands.indexOfFirst {
            it.optString("type") in setOf("computer.launch_app", "computer.open_app")
        }
        // 0.3.24 (аудит зоны C, DEF-1): plain-open задача БЕЗ launch-команды
        // модели — раньше guard пропускал всё, и tap/click модели мог открыть
        // сайт/нажать элемент вместо единственного запуска. Теперь без
        // launch блокируются все физические действия ввода.
        if (launchIdx < 0) {
            val kept = ArrayList<JSONObject>()
            val blocked = ArrayList<String>()
            for (cmd in commands) {
                val type = cmd.optString("type")
                if (type in BLOCKED_AFTER_LAUNCH) {
                    blocked.add(type.removePrefix("computer."))
                } else {
                    kept.add(cmd)
                }
            }
            return Guarded(kept, blocked)
        }
        val kept = ArrayList<JSONObject>()
        val blocked = ArrayList<String>()
        commands.forEachIndexed { i, cmd ->
            val type = cmd.optString("type")
            if (i > launchIdx && type in BLOCKED_AFTER_LAUNCH) {
                blocked.add(type.removePrefix("computer."))
            } else {
                kept.add(cmd)
            }
        }
        return Guarded(kept, blocked)
    }

    /** Физические действия ввода, запрещённые plain-open задаче после запуска. */
    private val BLOCKED_AFTER_LAUNCH = setOf(
        "computer.click", "computer.long_press", "computer.text",
        "computer.type", "computer.tap_text", "computer.scroll",
        "computer.swipe", "computer.pinch",
    )
}

/**
 * Чистый разбор явного поискового интента из фразы владельца.
 *
 * «найди мне в интернете погоду в Киеве» → запрос «погода в Киеве».
 * «найди …» / «поищи …» / «напиши в поиске …» — тоже поиск.
 * «открой браузер» без запроса на поиск — НЕ поиск (только запуск).
 * «открой example.com» — НЕ поиск (конкретный адрес, ветка LaunchGuard).
 * Запрос берётся только из фразы владельца; URL/текст с экрана и прошлых
 * шагов никогда не подставляется.
 */
object SearchIntent {
    private val QUERY_PREFIXES = listOf(
        "найди мне в интернете", "найди в интернете", "поищи в интернете", "поиск в интернете",
        "найди мне", "найди", "поищи", "найти", "поискать",
        "напиши в поиске", "введи в поиске", "напиши в строке поиска", "введи в строке поиска",
        "в строке поиска", "в поиске",
    )

    fun extractQuery(task: String): String? {
        val raw = task.trim()
        if (raw.isEmpty()) return null
        val lower = raw.lowercase()
        // 0.3.24 (аудит зоны C, DEF-3): URL-проверка применяется ТОЛЬКО к
        // хвосту после поискового префикса, а не ко всей фразе. Раньше
        // «найди в интернете example.com» целиком отменялся как адрес и
        // уходил модели — теперь домен внутри явного поиска остаётся запросом.
        // Без префикса адрес по-прежнему не поиск (null ниже).
        for (prefix in QUERY_PREFIXES) {
            val idx = lower.indexOf(prefix)
            if (idx >= 0) {
                var q = raw.substring(idx + prefix.length).trim()
                q = q.removePrefix(":").removePrefix(",").trim().trim('"', '«', '»')
                // «найди мне в интернете погоду в Киеве» — хвост после префикса.
                if (q.isNotBlank()) return q.take(300)
            }
        }
        return null
    }

    /**
     * Кликабельный поисковый элемент, который ещё не editable (omnibox
     * Opera/Chromium до тапа — не EditText): по нему тапаем, после тапа
     * поле обычно становится editable. Приоритет — подсказки поиска.
     */
    fun findSearchFieldCandidate(elements: List<UiElementSnapshot>): UiElementSnapshot? {
        val hints = listOf("поиск", "search", "искать", "адрес", "url", "гугл", "яндекс", "браузер")
        val clickable = elements.filter { it.clickable && !it.editable }
        return clickable.firstOrNull { el ->
            val hay = listOf(el.text, el.contentDesc, el.hintText).joinToString(" ").lowercase()
            hints.any { it in hay }
        }
    }

    /** Поле поиска на экране: editable с поисковыми подсказками/текстом, иначе любое видимое editable. */
    fun findSearchField(elements: List<UiElementSnapshot>): UiElementSnapshot? {
        val editables = elements.filter { it.editable }
        if (editables.isEmpty()) return null
        val hints = listOf("поиск", "search", "искать", "адрес", "url", "гугл", "яндекс", "браузер")
        return editables.firstOrNull { el ->
            val hay = listOf(el.text, el.contentDesc, el.hintText).joinToString(" ").lowercase()
            hints.any { it in hay }
        } ?: editables.firstOrNull()
    }
}
