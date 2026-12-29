package com.skyphone.overlay

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Единый логгер приложения (0.3.7): все собственные записи — сюда.
 *
 * - Кольцевой буфер в памяти с лимитом по объёму (см. [MAX_BUFFER_BYTES]),
 *   каждая запись: время, уровень, тег, поток, сообщение.
 * - Редакция секретов на уровне логгера для КАЖДОЙ записи: API-ключи,
 *   заголовки авторизации, токены, куки, ключи в JSON и в URL.
 * - Запись включена по умолчанию с момента старта процесса; кнопка
 *   «Старт/Стоп записи» на экране «Логи» только ставит/возобновляет приём.
 * - Файловый вывод — через [LogFileExporter] (экспорт, ротация 10 МБ).
 *
 * Старый [OverlayLog] остаётся тонкой обёрткой над этим логгером, чтобы
 * существующие вызовы по всему форку не переписывались.
 */
object AppLog {

    enum class Level(val letter: String, val value: Int) {
        VERBOSE("V", Log.VERBOSE),
        DEBUG("D", Log.DEBUG),
        INFO("I", Log.INFO),
        WARN("W", Log.WARN),
        ERROR("E", Log.ERROR),
    }

    data class Entry(
        val timeMs: Long,
        val level: Level,
        val tag: String,
        val threadName: String,
        val message: String,
    ) {
        fun formatted(): String = formatEntry(this)
    }

    /** Лимит кольцевого буфера в памяти: 5 МБ суммарно по записям. */
    const val MAX_BUFFER_BYTES: Int = 5 * 1024 * 1024
    /** Одна запись длиннее этого обрезается при записи. */
    const val MAX_ENTRY_CHARS: Int = 16_384

    private val entries = ArrayDeque<Entry>()
    private var bufferBytes = 0

    private val listeners = CopyOnWriteArrayList<(Entry) -> Unit>()

    /** Запись включена с момента старта процесса. */
    @Volatile
    var recording: Boolean = true
        private set

    @Volatile
    var droppedWhileStopped: Long = 0
        private set

    @Volatile
    var droppedByLimit: Long = 0
        private set

    /** Секрет из AuthManager (токен ChatGPT) — редактируется дополнительно. */
    @Volatile
    var lastRedactedSecret: String? = null

    fun setRecording(on: Boolean) {
        recording = on
        if (on) log(Level.INFO, TAG_SYSTEM, "Запись логов включена")
        else log(Level.INFO, TAG_SYSTEM, "Запись логов остановлена пользователем")
    }

    fun addListener(l: (Entry) -> Unit) { listeners.add(l) }
    fun removeListener(l: (Entry) -> Unit) { listeners.remove(l) }

    fun v(tag: String, msg: String) = log(Level.VERBOSE, tag, msg)
    fun d(tag: String, msg: String) = log(Level.DEBUG, tag, msg)
    fun i(tag: String, msg: String) = log(Level.INFO, tag, msg)
    fun w(tag: String, msg: String, t: Throwable? = null) = log(Level.WARN, tag, msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = log(Level.ERROR, tag, msg, t)

    /** Запись для старых вызовов OverlayLog без тега. */
    fun log(level: Level, tag: String, msg: String, t: Throwable? = null) {
        val safeTag = tag.ifBlank { TAG_DEFAULT }
        val thread = Thread.currentThread().name ?: "?"
        val full = buildString {
            append(msg)
            if (t != null) {
                append(" | ")
                append(t.javaClass.name)
                t.message?.let { append(": ").append(it) }
                // Стек — только для ERROR и только короткий: файл не раздуваем.
                if (level == Level.ERROR) {
                    t.stackTraceToString().lineSequence().take(12).forEach { append("\n    ").append(it) }
                }
            }
        }
        val entry = Entry(
            timeMs = System.currentTimeMillis(),
            level = level,
            tag = safeTag,
            threadName = thread,
            message = sanitize(full).take(MAX_ENTRY_CHARS),
        )
        // В системный logcat — всегда (даже при остановленной записи в приложении,
        // чтобы по adb было видно, что запись остановлена).
        runCatching { Log.println(level.value, safeTag, entry.message) }
        if (!recording) {
            synchronized(entries) { droppedWhileStopped++ }
            return
        }
        synchronized(entries) {
            val size = entryBytes(entry)
            entries.addLast(entry)
            bufferBytes += size
            while (entries.isNotEmpty() && bufferBytes > MAX_BUFFER_BYTES) {
                bufferBytes -= entryBytes(entries.removeFirst())
                droppedByLimit++
            }
        }
        for (l in listeners) runCatching { l(entry) }
    }

    // F4 аудита F: размер — в UTF-8 байтах, а не символах: кириллица в
    // UTF-8 вдвое тяжелее, и лимит 5 МиБ мог превыситься на русских логах.
    private fun entryBytes(e: Entry): Int =
        e.message.toByteArray(Charsets.UTF_8).size +
            e.tag.toByteArray(Charsets.UTF_8).size +
            e.threadName.toByteArray(Charsets.UTF_8).size + 32

    fun snapshot(): List<Entry> = synchronized(entries) { entries.toList() }

    fun snapshotLines(): List<String> = snapshot().map { it.formatted() }

    /** Очистить буфер (кнопка «Очистить» на экране «Логи»). */
    fun clear() {
        synchronized(entries) {
            entries.clear()
            bufferBytes = 0
            droppedWhileStopped = 0
            droppedByLimit = 0
        }
        log(Level.INFO, TAG_SYSTEM, "Лог очищен пользователем")
    }

    /** Фильтр по уровню (не ниже min) и поиску по тексту/тегу. */
    fun filter(entries: List<Entry>, minLevel: Level, query: String): List<Entry> {
        val q = query.trim().lowercase()
        return entries.filter { e ->
            e.level.value >= minLevel.value &&
                (q.isEmpty() || e.message.lowercase().contains(q) || e.tag.lowercase().contains(q))
        }
    }

    /** Формат одной строки лога: `2026-12-28 15:20:23.123 I/VoiceLoop [main] сообщение`. */
    fun formatEntry(e: Entry): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(e.timeMs))
        return "$ts ${e.level.letter}/${e.tag} [${e.threadName}] ${e.message}"
    }

    /**
     * Редакция секретов. Покрывает: Bearer-токены, заголовки Authorization /
     * API_KEY / x-manus-api-key / x-goog-api-key / Cookie (в т.ч. `ключ: значение`),
     * JSON-поля ("api_key": "...", "access_token": "..." и т.п.), URL-параметры
     * (?key=..., &apikey=...), JWT, а также сохранённый секрет AuthManager.
     * Вызывается для каждой записи, включая захваченный logcat и исключения.
     */
    fun sanitize(msg: String): String {
        var out = msg
        lastRedactedSecret?.takeIf { it.length >= 16 }?.let { secret ->
            if (out.contains(secret)) out = out.replace(secret, "[REDACTED]")
        }
        // Заголовки вида "Authorization: Bearer xxx" / "x-manus-api-key: xxx" / "Cookie: ..."
        out = out.replace(
            Regex("(?i)\\b(authorization|api[_-]?key|x-manus-api-key|x-goog-api-key|cookie|set-cookie)\\b\\s*[:=]\\s*(?:Bearer\\s+|Basic\\s+)?[^\\s,;\"'\\]]+"),
            "$1: [REDACTED]",
        )
        out = out.replace(Regex("Bearer\\s+[A-Za-z0-9._~+/=-]+"), "Bearer [REDACTED]")
        out = out.replace(Regex("Basic\\s+[A-Za-z0-9+/=]+"), "Basic [REDACTED]")
        // JSON-поля с секретами
        out = out.replace(
            Regex("(?i)\"(api[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|authorization|cookie|password|secret|token)\"\\s*:\\s*\"[^\"]*\""),
            "\"$1\": \"[REDACTED]\"",
        )
        // URL-параметры с ключами: ?key=..., &api_key=..., ?access_token=...
        out = out.replace(
            Regex("(?i)([?&](api[_-]?key|apikey|key|access[_-]?token|token|password)=)[^&\\s\"']+"),
            "$1[REDACTED]",
        )
        // Standalone-ключи вида sk-... (OpenAI-совместимые провайдеры)
        out = out.replace(Regex("sk-[A-Za-z0-9_-]{16,}"), "[REDACTED]")
        // F3 аудита F: голые пары key=/apiKey= вне URL и заголовков.
        out = out.replace(
            Regex("(?i)\\b(api[_-]?key|apikey|key)\\s*=\\s*[^\\s,;\"'\\]]+"),
            "$1=[REDACTED]",
        )
        // Standalone-ключи Google AIza... и Groq gsk_...
        out = out.replace(Regex("AIza[0-9A-Za-z_-]{20,}"), "[REDACTED]")
        out = out.replace(Regex("gsk_[A-Za-z0-9_-]{16,}"), "[REDACTED]")
        // JWT
        out = out.replace(Regex("eyJ[A-Za-z0-9_-]{20,}\\.[A-Za-z0-9_-]{20,}\\.[A-Za-z0-9_-]+"), "[REDACTED_JWT]")
        return out
    }

    /** Установить глобальный обработчик непойманных исключений: стек — в буфер и в файл. */
    fun installCrashHandler(onCrashFile: ((String) -> Unit)? = null) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val text = "Непойманное исключение в потоке ${thread.name}: ${throwable.stackTraceToString()}"
                log(Level.ERROR, TAG_CRASH, text, throwable)
                onCrashFile?.invoke(sanitize(text))
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    const val TAG_DEFAULT = "Skyphone"
    const val TAG_SYSTEM = "AppLog"
    const val TAG_CRASH = "Crash"
    const val TAG_VOICE = "Voice"
    const val TAG_AGENT = "Agent"
    const val TAG_PROVIDER = "Provider"
    const val TAG_EXEC = "Exec"
    const val TAG_TTS = "TTS"
    const val TAG_RECOG = "Speech"
}
