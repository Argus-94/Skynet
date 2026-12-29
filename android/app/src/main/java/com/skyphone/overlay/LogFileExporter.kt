package com.skyphone.overlay

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Экспорт лога в файл (0.3.7): шапка с версией/средой без секретов,
 * ротация по размеру 10 МБ, файл в папке внешних файлов приложения.
 */
object LogFileExporter {

    /** Лимит одного файла лога: 10 МБ. */
    const val MAX_FILE_BYTES: Long = 10L * 1024 * 1024

    fun logDir(context: Context): File {
        val dir = context.getExternalFilesDir("logs") ?: File(context.filesDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun fileName(nowMs: Long = System.currentTimeMillis()): String {
        val ts = SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(Date(nowMs))
        return "skyphone-log-$ts.txt"
    }

    /**
     * Короткий путь папки логов относительно корня хранилища — одна строка,
     * которую экран «Логи» показывает постоянно, чтобы владелец сразу знал,
     * куда лёг файл: `Android/data/<package>/files/logs/`.
     * Чистая функция для тестов.
     */
    fun displayDirPath(packageName: String): String =
        "Android/data/$packageName/files/logs/"

    /**
     * Полный абсолютный путь файла для сообщения после «Сохранить в файл»:
     * `<dir>/<name>`, одной строкой. Чистая функция для тестов.
     */
    fun displayFilePath(dirAbsolutePath: String, fileName: String): String {
        val dir = dirAbsolutePath.trimEnd('/')
        return if (dir.isEmpty()) fileName else "$dir/$fileName"
    }

    /** Сообщение после сохранения файла лога (полный путь, одной строкой). */
    fun savedMessageRu(filePath: String): String =
        "Лог сохранён: $filePath"

    /** Шапка экспорта: версия, устройство, провайдер (без ключа), статусы по факту. */
    fun header(context: Context, providerLabel: String, statuses: List<String>): String {
        val version = runCatching {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            "${pi.versionName} (код ${pi.longVersionCode})"
        }.getOrDefault("неизвестно")
        val sb = StringBuilder()
        sb.append("=== Skynet: файл лога ===\n")
        sb.append("Экспорт: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())).append("\n")
        sb.append("Версия приложения: ").append(version).append("\n")
        sb.append("Устройство: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n")
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("Провайдер: ").append(providerLabel).append("\n")
        sb.append("Голос озвучки: ").append(runCatching { com.skyphone.overlay.ai.TtsSpeaker.voiceStatusRu(context) }.getOrDefault("режим Женский (по умолчанию)")).append("\n")
        for (s in statuses) sb.append("Статус: ").append(s).append("\n")
        sb.append("Записей в буфере: ").append(AppLog.snapshot().size)
            .append(", отброшено по лимиту: ").append(AppLog.droppedByLimit)
            .append(", отброшено при остановленной записи: ").append(AppLog.droppedWhileStopped).append("\n")
        sb.append("Примечание: API-ключи и заголовки авторизации отредактированы.\n")
        sb.append("===========================\n\n")
        return sb.toString()
    }

    /**
     * Записать текущий буфер в файл с ротацией: если файл с таким именем уже
     * есть и полон, добавляется суффикс -2, -3... Запись идёт постранично,
     * суммарный размер не превышает [MAX_FILE_BYTES] на файл.
     */
    fun exportToFile(context: Context, providerLabel: String, statuses: List<String>): File {
        val dir = logDir(context)
        var file = File(dir, fileName())
        var n = 1
        while (file.exists() && file.length() >= MAX_FILE_BYTES) {
            n++
            file = File(dir, fileName().removeSuffix(".txt") + "-$n.txt")
        }
        val text = header(context, providerLabel, statuses) +
            AppLog.snapshotLines().joinToString("\n")
        file.writeText(text, Charsets.UTF_8)
        return file
    }

    /** Записать текст падения (UncaughtExceptionHandler) в отдельный файл. */
    fun writeCrashFile(context: Context, stackText: String): File? = runCatching {
        val dir = logDir(context)
        val file = File(dir, "skyphone-crash-${fileName().removePrefix("skyphone-log-")}")
        file.writeText(
            header(context, "—", emptyList()) + "\n" + AppLog.sanitize(stackText),
            Charsets.UTF_8,
        )
        file
    }.getOrNull()

    /** Текущий файл для шаринга: последний экспортированный или свежий экспорт. */
    fun latestLogFile(context: Context): File? =
        logDir(context).listFiles { f -> f.name.startsWith("skyphone-log-") && f.extension == "txt" }
            ?.maxByOrNull { it.lastModified() }
}
