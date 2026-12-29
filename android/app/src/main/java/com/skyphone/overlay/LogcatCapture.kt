package com.skyphone.overlay

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Захват системного logcat своего процесса (0.3.7): `logcat -d -v threadtime`
 * без root и без опасных разрешений. На современных Android приложению
 * виден только собственный буфер — это и нужно: свои логи + логи библиотек
 * процесса. Если буфер пуст/недоступен — честная строка в UI и в лог.
 *
 * Слияние без дублей: строки, уже присутствующие в буфере AppLog как
 * `время уровень/тег сообщение`, не добавляются повторно (сверка по
 * нормализованному тексту сообщения).
 */
object LogcatCapture {

    data class Result(
        val added: Int,
        val available: Boolean,
        val messageRu: String,
    )

    private val threadtime = Regex(
        """^(\d{2}-\d{2})\s+(\d{2}:\d{2}:\d{2}\.\d{3})\s+(\d+)\s+(\d+)\s+([VDIWEF])\s+([^:]+):\s?(.*)$""",
    )

    /** Распарсить строку `logcat -v threadtime`; null — не подходит под формат. */
    fun parseThreadtimeLine(line: String): Triple<Char, String, String>? {
        val m = threadtime.find(line.trim()) ?: return null
        val level = m.groupValues[5].firstOrNull() ?: return null
        val tag = m.groupValues[6].trim()
        val message = m.groupValues[7]
        return Triple(level, tag, message)
    }

    private fun levelOf(letter: Char): AppLog.Level = when (letter) {
        'V' -> AppLog.Level.VERBOSE
        'D' -> AppLog.Level.DEBUG
        'I' -> AppLog.Level.INFO
        'W' -> AppLog.Level.WARN
        else -> AppLog.Level.ERROR
    }

    /** Нормализованный ключ сообщения для дедупликации с собственным буфером. */
    fun dedupeKey(message: String): String =
        AppLog.sanitize(message).trim().take(240)

    /**
     * Прочитать буфер logcat своего процесса и слить в AppLog.
     * Вызывать в фоне (IO). [pid] — pid текущего процесса.
     */
    fun captureOwnProcess(pid: Int, timeoutSec: Long = 8): Result {
        val existingKeys = AppLog.snapshot().map { dedupeKey(it.message) }.toHashSet()
        var added = 0
        var readAny = false
        try {
            val process = ProcessBuilder(
                "logcat", "-d", "-v", "threadtime", "--pid=$pid",
            ).redirectErrorStream(true).start()
            val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                AppLog.w("Logcat", "Системный logcat: чтение превысило ${timeoutSec} с, прервано")
                return Result(0, false, "Системный logcat не успел прочитаться за ${timeoutSec} с.")
            }
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val raw = line ?: continue
                    readAny = true
                    val parsed = parseThreadtimeLine(raw) ?: continue
                    val (letter, tag, message) = parsed
                    if (message.isBlank()) continue
                    val key = dedupeKey(message)
                    if (key in existingKeys) continue
                    AppLog.log(levelOf(letter), "logcat:$tag", message)
                    existingKeys.add(key)
                    added++
                }
            }
        } catch (e: Exception) {
            AppLog.w("Logcat", "Системный logcat недоступен: ${e.javaClass.simpleName}")
            return Result(0, false, "Системный logcat недоступен на этом устройстве (${e.javaClass.simpleName}). В файле — собственные логи приложения.")
        }
        return if (readAny) {
            Result(added, true, if (added > 0) "Добавлено из системного logcat: $added записей." else "Системный logcat прочитан, новых записей нет.")
        } else {
            Result(0, false, "Системный logcat пуст для этого процесса. В файле — собственные логи приложения.")
        }
    }
}
