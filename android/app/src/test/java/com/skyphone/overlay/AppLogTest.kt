package com.skyphone.overlay

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppLogTest {

    @Before
    fun setUp() {
        AppLog.setRecording(true)
        AppLog.clear()
        AppLog.lastRedactedSecret = null
    }

    @After
    fun tearDown() {
        AppLog.lastRedactedSecret = null
        AppLog.setRecording(true)
    }

    @Test
    fun ringBufferKeepsOrderAndRespectsLimit() {
        // Запись обрезается до MAX_ENTRY_CHARS (16 КБ), поэтому для
        // превышения лимита 5 МБ нужно >320 записей — пишем 600.
        val big = "x".repeat(AppLog.MAX_ENTRY_CHARS)
        repeat(600) { i -> AppLog.i("Test", "запись-$i $big") }
        val snap = AppLog.snapshot()
        assertTrue("буфер не должен превышать лимит", snap.sumOf { it.message.length } <= AppLog.MAX_BUFFER_BYTES)
        assertTrue("дропы по лимиту зафиксированы", AppLog.droppedByLimit > 0)
        // Порядок сохранён: последняя запись — последняя в списке.
        assertTrue(snap.last().message.startsWith("запись-599"))
        assertFalse(snap.first().message.startsWith("запись-0"))
    }

    @Test
    fun recordingStopDropsEntriesAndCounts() {
        AppLog.setRecording(false)
        val before = AppLog.snapshot().size
        AppLog.i("Test", "эта запись при остановленной записи")
        assertEquals(before, AppLog.snapshot().size)
        assertTrue(AppLog.droppedWhileStopped > 0)
        AppLog.setRecording(true)
        AppLog.i("Test", "эта запись после включения")
        assertTrue(AppLog.snapshot().any { it.message.contains("после включения") })
    }

    @Test
    fun sanitizeRedactsHeadersJsonAndUrl() {
        val cases = listOf(
            "Authorization: Bearer sk-secret-token-1234567890" to "sk-secret-token-1234567890",
            "x-manus-api-key: manus-secret-key-abcdef" to "manus-secret-key-abcdef",
            "x-goog-api-key: googlesecretkey123" to "googlesecretkey123",
            "API_KEY=super-secret-value-999" to "super-secret-value-999",
            "Cookie: session=abc123secret; other=1" to "session=abc123secret",
            """{"api_key":"json-secret-value-777","model":"m"}""" to "json-secret-value-777",
            """{"access_token":"tok-secret-555","x":1}""" to "tok-secret-555",
            "https://api.example.com/v1?key=url-secret-321&model=m" to "url-secret-321",
            "https://h/?api_key=zzz-secret-111&x=1" to "zzz-secret-111",
        )
        for ((input, secret) in cases) {
            val out = AppLog.sanitize(input)
            assertFalse("секрет утёк: $input -> $out", out.contains(secret))
            assertTrue("нет метки редакции: $out", out.contains("[REDACTED"))
        }
    }

    @Test
    fun sanitizeRedactsJwtAndSavedSecret() {
        val jwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3AAAA"
        assertFalse(AppLog.sanitize("токен $jwt конец").contains(jwt))
        AppLog.lastRedactedSecret = "saved-chatgpt-token-0123456789"
        val out = AppLog.sanitize("повтор saved-chatgpt-token-0123456789 тут")
        assertFalse(out.contains("saved-chatgpt-token-0123456789"))
    }

    @Test
    fun sanitizeRedactsBareKeyAndStandaloneProviderKeys() {
        // F3 аудита F: голые key=/apiKey= вне URL, ключи Google AIza и Groq gsk_.
        val bare = "key=bare-secret-12345 end"
        assertFalse(AppLog.sanitize(bare).contains("bare-secret-12345"))
        val apiKeyEq = "apiKey=another-secret-67890 end"
        assertFalse(AppLog.sanitize(apiKeyEq).contains("another-secret-67890"))
        val gemini = "AIzaSyD1234567890abcdefghijklmnopqrstuv"
        assertFalse(AppLog.sanitize("ключ $gemini тут").contains(gemini))
        val groq = "gsk_1234567890abcdefghijklmnop"
        assertFalse(AppLog.sanitize("ключ $groq тут").contains(groq))
        // Обычные слова не режутся: «ключ» без значения остаётся.
        assertTrue(AppLog.sanitize("ключ не введён").contains("ключ не введён"))
    }

    @Test
    fun logEntryIsSanitizedAndFormatted() {
        AppLog.i("Voice", "Authorization: Bearer top-secret-123456")
        val entry = AppLog.snapshot().last { it.tag == "Voice" }
        assertFalse(entry.message.contains("top-secret-123456"))
        val line = entry.formatted()
        assertTrue(line.contains("I/Voice"))
        assertTrue(line.contains("["))
        assertTrue(line.contains("]"))
        // Дата-время в начале строки.
        assertTrue(line.take(4).matches(Regex("\\d{4}")))
    }

    @Test
    fun filterByLevelAndQuery() {
        AppLog.clear()
        AppLog.d("Voice", "отладка микрофона")
        AppLog.i("Voice", "слушание стартовало")
        AppLog.w("Speech", "ошибка распознавания код 7")
        AppLog.e("Crash", "падение с ошибкой")
        val all = AppLog.snapshot()
        assertEquals(all.size, AppLog.filter(all, AppLog.Level.VERBOSE, "").size)
        assertTrue(AppLog.filter(all, AppLog.Level.WARN, "").all { it.level.value >= AppLog.Level.WARN.value })
        assertTrue(AppLog.filter(all, AppLog.Level.VERBOSE, "микрофона").size == 1)
        assertTrue(AppLog.filter(all, AppLog.Level.VERBOSE, "Speech").size == 1)
        assertTrue(AppLog.filter(all, AppLog.Level.ERROR, "ошибка").isEmpty())
    }

    @Test
    fun longEntryIsTruncated() {
        AppLog.i("Test", "y".repeat(AppLog.MAX_ENTRY_CHARS * 3))
        val e = AppLog.snapshot().last()
        assertEquals(AppLog.MAX_ENTRY_CHARS, e.message.length)
    }

    @Test
    fun crashHandlerWritesStackToBuffer() {
        val boom = RuntimeException("тестовое падение с секретом Authorization: Bearer crash-secret-999")
        var fileText: String? = null
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        try {
            AppLog.installCrashHandler { fileText = it }
            val handler = Thread.getDefaultUncaughtExceptionHandler()
            handler?.uncaughtException(Thread("test-crash"), boom)
            val crash = AppLog.snapshot().lastOrNull { it.tag == AppLog.TAG_CRASH }
            assertTrue("стек падения в буфере", crash != null && crash.message.contains("тестовое падение"))
            assertFalse("секрет в стеке отредактирован", crash!!.message.contains("crash-secret-999"))
            assertTrue("файл падения получил текст", fileText?.contains("тестовое падение") == true)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test
    fun parseThreadtimeLogcatLine() {
        val parsed = LogcatCapture.parseThreadtimeLine(
            "12-28 15:20:23.123  1234  5678 W SpeechRecognizer: ошибка распознавания"
        )
        assertTrue(parsed != null)
        assertEquals('W', parsed!!.first)
        assertEquals("SpeechRecognizer", parsed.second)
        assertEquals("ошибка распознавания", parsed.third)
        assertEquals(null, LogcatCapture.parseThreadtimeLine("мусорная строка"))
        assertEquals(null, LogcatCapture.parseThreadtimeLine(""))
    }

    @Test
    fun exporterHeaderAndFileName() {
        val name = LogFileExporter.fileName(1_700_000_000_000L)
        assertTrue(name.startsWith("skyphone-log-"))
        assertTrue(name.endsWith(".txt"))
        assertTrue(LogFileExporter.MAX_FILE_BYTES == 10L * 1024 * 1024)
        assertTrue(AppLog.MAX_BUFFER_BYTES == 5 * 1024 * 1024)
    }

    @Test
    fun overlayLogDelegatesToAppLog() {
        OverlayLog.i("через старую обёртку")
        val e = AppLog.snapshot().last()
        assertEquals("SkyOverlay", e.tag)
        assertTrue(e.message.contains("через старую обёртку"))
        assertTrue(OverlayLog.snapshot().any { it.contains("через старую обёртку") })
    }

    @Test
    fun logFolderDisplayPathIsConstantLine() {
        assertEquals(
            "Android/data/com.skyphone.overlay.debug/files/logs/",
            LogFileExporter.displayDirPath("com.skyphone.overlay.debug"),
        )
        assertEquals(
            "Android/data/com.skyphone.overlay/files/logs/",
            LogFileExporter.displayDirPath("com.skyphone.overlay"),
        )
    }

    @Test
    fun logFileDisplayPathJoinsWithSingleSlash() {
        assertEquals(
            "/storage/emulated/0/Android/data/com.skyphone.overlay.debug/files/logs/skyphone-log-2026-12-28-153600.txt",
            LogFileExporter.displayFilePath(
                "/storage/emulated/0/Android/data/com.skyphone.overlay.debug/files/logs",
                "skyphone-log-2026-12-28-153600.txt",
            ),
        )
        // Хвостовой слеш в папке не удваивается.
        assertEquals("/a/b/f.txt", LogFileExporter.displayFilePath("/a/b/", "f.txt"))
        // Пустая папка — только имя файла.
        assertEquals("f.txt", LogFileExporter.displayFilePath("", "f.txt"))
        assertEquals("f.txt", LogFileExporter.displayFilePath("/", "f.txt"))
    }

    @Test
    fun savedMessageContainsFullPath() {
        val path = "/storage/emulated/0/Android/data/com.skyphone.overlay.debug/files/logs/skyphone-log-x.txt"
        val msg = LogFileExporter.savedMessageRu(path)
        assertEquals("Лог сохранён: $path", msg)
        assertTrue(msg.contains(path))
        assertFalse(msg.contains("\n"))
    }

    @Test
    fun logFileNameMatchesPattern() {
        val name = LogFileExporter.fileName(1_700_000_000_000L)
        assertTrue(
            "имя файла лога: $name",
            name.matches(Regex("skyphone-log-\\d{4}-\\d{2}-\\d{2}-\\d{6}\\.txt")),
        )
    }
}
