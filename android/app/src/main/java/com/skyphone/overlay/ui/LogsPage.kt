package com.skyphone.overlay.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.graphics.drawable.RippleDrawable
import androidx.core.content.FileProvider
import com.skyphone.overlay.AppLog
import com.skyphone.overlay.LogFileExporter
import com.skyphone.overlay.LogcatCapture
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.Page
import com.skyphone.overlay.ai.ApiKeyVault
import com.skyphone.overlay.ai.ProviderPresets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Экран «Логи» (0.3.7): живой вывод буфера AppLog, фильтр по уровню,
 * поиск по тексту, старт/стоп записи, сохранить в файл, поделиться,
 * копировать, очистить, подтянуть системный logcat.
 *
 * Достижим из настроек («Диагностика и тесты» → «Логи») и со страницы
 * управления телефоном текстом. Запись по умолчанию включена.
 */
private val logsScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/**
 * Состояние фильтра экрана «Логи» (0.3.23).
 *
 * Корень бага «разделы не переключаются» на живом устройстве: раньше
 * minLevel/query были локальными var внутри logsPage(), а клик по чипсу
 * звал show(Page.LOG), который пересоздаёт весь экран вызовом logsPage()
 * заново — локальные переменные сбрасывались в VERBOSE/"" до того, как
 * новый экран успевал отрисоваться. Клик срабатывал, но новый экран
 * каждый раз стартовал с «Все уровни», поэтому владельцу казалось, что
 * разделы не переключаются.
 *
 * Теперь уровень переживает пересоздание экрана (companion-состояние
 * LogFilterState), а клик перекрашивает чипы и список на месте, без
 * полной перестройки страницы (не теряются фокус поля поиска, позиция
 * скролла списка и живые слушатели). Текст поиска тоже пишется в
 * LogFilterState при каждом вводе, но при пересоздании экрана поле
 * заново не заполняется — это осознанный компромисс.
 */
object LogFilterState {
    @Volatile var minLevel: AppLog.Level = AppLog.Level.VERBOSE
    @Volatile var query: String = ""
}

fun MainActivity.logsPage(): View {
    val levels = listOf(
        AppLog.Level.VERBOSE to "Все уровни",
        AppLog.Level.INFO to "Info и выше",
        AppLog.Level.WARN to "Предупреждения и ошибки",
        AppLog.Level.ERROR to "Только ошибки",
    )
    var minLevel = LogFilterState.minLevel
    var query = LogFilterState.query

    fun providerLabel(): String {
        val cfg = runCatching { ApiKeyVault.create(this).activeConfig() }.getOrNull()
        val title = cfg?.preset?.titleRu ?: cfg?.presetId?.let { ProviderPresets.byId(it)?.titleRu } ?: "не выбран"
        val model = cfg?.model?.takeIf { it.isNotBlank() } ?: ""
        return if (model.isNotEmpty()) "$title ($model)" else title
    }

    fun statusLines(): List<String> {
        val snap = permissionSnapshot(this, rootMode)
        val extended = com.skyphone.overlay.ai.PermissionStatuses.headerLinesRu(
            micGranted = snap.micGranted,
            micAppOp = if (snap.micAppOpIgnored) {
                com.skyphone.overlay.ai.PermissionStatuses.MicAppOp.IGNORED
            } else {
                com.skyphone.overlay.ai.PermissionStatuses.MicAppOp.ALLOWED
            },
            notificationsEnabled = snap.notificationsEnabled,
            overlayAllowed = snap.overlayAllowed,
            batteryOptimizationsIgnored = snap.batteryOptimizationsIgnored,
            accessibilityEnabled = snap.serviceOn,
            recognitionAvailable = snap.recognitionAvailable,
            ttsAvailable = snap.ttsRussianAvailable,
        )
        return listOf(
            "Служба специальных возможностей: ${if (snap.serviceOn) "включена (разрешено)" else "выключена"}",
            "Микрофон: ${if (snap.micGranted) "разрешён" else "не разрешён"}",
            "Распознавание речи: ${if (snap.recognitionAvailable) "доступно" else "недоступно"}",
            "Озвучка: ${if (snap.ttsRussianAvailable) "доступна" else "недоступна"}",
            "Запись логов: ${if (AppLog.recording) "включена" else "остановлена"}",
        ) + extended
    }

    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.TOP
    }

    val textView = TextView(this).apply {
        textSize = 12f
        setTextColor(ink)
        gravity = Gravity.START or Gravity.TOP
        setPadding(dp(4), dp(4), dp(4), dp(4))
        typeface = android.graphics.Typeface.MONOSPACE
    }
    val scroll = ScrollView(this).apply { addView(textView) }

    fun render() {
        val all = AppLog.snapshot()
        val filtered = AppLog.filter(all, minLevel, query)
        val shown = filtered.takeLast(400)
        val header = buildString {
            append("Запись: ${if (AppLog.recording) "включена" else "остановлена"}")
            append(" • Всего в буфере: ${all.size}")
            append(" • Показано: ${shown.size}")
            if (AppLog.droppedByLimit > 0) append(" • Отброшено по лимиту: ${AppLog.droppedByLimit}")
            append("\n\n")
        }
        textView.text = header + if (shown.isEmpty()) {
            "Записей нет. Нажмите «Системный logcat» или включите запись и повторите голосовую команду."
        } else {
            shown.joinToString("\n") { it.formatted() }
        }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    // Живое обновление: слушатель буфера + периодический перерендер на случай
    // записей с других потоков без слушателя (стоп записи и т.п.).
    val listener: (AppLog.Entry) -> Unit = { root.post { if (root.isAttachedToWindow) render() } }
    AppLog.addListener(listener)
    root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) { render() }
        override fun onViewDetachedFromWindow(v: View) { AppLog.removeListener(listener) }
    })

    fun rowOf(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        for (child in views) {
            addView(child, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
        }
    }

    val searchField = EditText(this).apply {
        contentDescription = "Поиск по логу"
        minimumHeight = dp(48)
        hint = "Поиск по логу…"
        setSingleLine()
        inputType = InputType.TYPE_CLASS_TEXT
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        textSize = 15f
        setTextColor(ink)
        setHintTextColor(muted)
        background = shape(SkyPalette.SURFACE_RAISED, 16, border = true)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setOnEditorActionListener { _, _, _ -> query = text.toString(); LogFilterState.query = query; render(); true }
        setOnKeyListener { _, _, _ -> query = text.toString(); LogFilterState.query = query; render(); false }
    }

    // Чипы уровней: клик меняет состояние фильтра и перекрашивает чипы
    // и список НА МЕСТЕ (без show(Page.LOG)): раньше show() пересоздавал
    // экран и сбрасывал локальный minLevel в VERBOSE — переключение не
    // срабатывало на устройстве.
    fun labelOf(level: AppLog.Level): String = when (level) {
        AppLog.Level.VERBOSE -> "Все уровни"
        AppLog.Level.DEBUG -> "Отладка и выше"
        AppLog.Level.INFO -> "Info и выше"
        AppLog.Level.WARN -> "Предупреждения и ошибки"
        AppLog.Level.ERROR -> "Только ошибки"
    }
    val levelButtons = LinkedHashMap<AppLog.Level, TextView>()
    fun repaintLevelButtons() {
        for ((level, view) in levelButtons) {
            val selected = minLevel == level
            view.setTextColor(if (selected) SkyPalette.ON_GOLD else ink)
            view.background = if (selected) {
                RippleDrawable(
                    android.content.res.ColorStateList.valueOf((SkyPalette.GOLD_PRESSED and 0xffffff) or 0x28000000),
                    shape(SkyPalette.GOLD, 32),
                    shape(SkyPalette.SURFACE_RAISED, 32),
                )
            } else {
                RippleDrawable(
                    android.content.res.ColorStateList.valueOf((SkyPalette.GOLD and 0xffffff) or 0x28000000),
                    shape(SkyPalette.SURFACE, 32, border = true),
                    shape(SkyPalette.SURFACE_RAISED, 32),
                )
            }
            view.isSelected = selected
            view.contentDescription = labelOf(level) + if (selected) " (выбран)" else ""
        }
    }
    fun levelButton(labelText: String, level: AppLog.Level): View {
        val view = button(labelText, primary = minLevel == level) {
            minLevel = level
            LogFilterState.minLevel = level
            repaintLevelButtons()
            render()
        }
        if (view is TextView) levelButtons[level] = view
        return view
    }

    // Шапка как на других экранах: стрелка «Назад» слева ведёт тем же путём,
    // что системная кнопка/жест «назад» (back() → предыдущая страница).
    root.put(stack(false).apply {
        put(icon(Glyph.BACK, "Назад", SkyPalette.INK) { back() }, w = dp(48), h = dp(48))
        put(label("Логи приложения", 20, bold = true).apply {
            gravity = Gravity.START
            isAccessibilityHeading = true
        }, w = 0, weight = 1f)
        put(View(this@logsPage), w = dp(48), h = dp(48))
    }, 8)
    root.put(label(
        "Сюда попадают все стадии голосового управления и агента. Если голос не сработал — откройте этот экран, повторите команду и сохраните файл ниже.",
        14, muted,
    ).apply { gravity = Gravity.START }, 4)

    // Куда ложатся файлы логов — постоянно видимой строкой под заголовком,
    // чтобы файл не приходилось искать вслепую.
    root.put(label(
        "Файлы логов: ${LogFileExporter.displayDirPath(packageName)}",
        14, ink,
    ).apply {
        gravity = Gravity.START
        setTextIsSelectable(true)
    }, 4)

    // Сообщение после «Сохранить в файл»: полный путь последнего файла.
    val savedPathLabel = label("", 14, ink).apply {
        gravity = Gravity.START
        setTextIsSelectable(true)
    }
    root.put(savedPathLabel, 2)

    root.put(buttonWithIcon(if (AppLog.recording) Glyph.STOP else Glyph.PLAY, if (AppLog.recording) "Остановить запись" else "Включить запись", true) {
        AppLog.setRecording(!AppLog.recording)
        toast(if (AppLog.recording) "Запись логов включена" else "Запись логов остановлена")
        show(Page.LOG)
    }, 12)

    root.put(rowOf(
        levelButton("Все", AppLog.Level.VERBOSE),
        levelButton("Info+", AppLog.Level.INFO),
        levelButton("Warn+", AppLog.Level.WARN),
        levelButton("Ошибки", AppLog.Level.ERROR),
    ), 10)
    repaintLevelButtons()

    root.put(searchField, 10)

    root.put(rowOf(
        buttonWithIcon(Glyph.ARTICLE, "Системный logcat") {
            logsScope.launch {
                val result = withContext(Dispatchers.IO) {
                    LogcatCapture.captureOwnProcess(android.os.Process.myPid())
                }
                AppLog.i("Logcat", result.messageRu)
                toast(result.messageRu)
                render()
            }
        },
        buttonWithIcon(Glyph.CLOSE, "Очистить") {
            AppLog.clear()
            render()
        },
    ), 10)

    root.put(rowOf(
        buttonWithIcon(Glyph.DOWNLOAD, "Сохранить в файл", true) {
            logsScope.launch {
                val file = withContext(Dispatchers.IO) {
                    LogFileExporter.exportToFile(this@logsPage, providerLabel(), statusLines())
                }
                val path = LogFileExporter.displayFilePath(file.parentFile?.absolutePath.orEmpty(), file.name)
                AppLog.i("AppLog", "Лог сохранён в файл $path")
                savedPathLabel.text = LogFileExporter.savedMessageRu(path)
                toast(LogFileExporter.savedMessageRu(path))
                render()
            }
        },
        buttonWithIcon(Glyph.SHARE, "Поделиться") {
            logsScope.launch {
                val file = withContext(Dispatchers.IO) {
                    LogFileExporter.exportToFile(this@logsPage, providerLabel(), statusLines())
                }
                shareLogFile(file)
            }
        },
    ), 10)

    root.put(buttonWithIcon(Glyph.ARTICLE, "Открыть папку логов") {
        openLogFolder()
    }, 10)

    root.put(buttonWithIcon(Glyph.TEXT, "Копировать в буфер обмена") {
        val text = AppLog.filter(AppLog.snapshot(), minLevel, query)
            .joinToString("\n") { it.formatted() }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Skynet — лог", text))
        toast("Лог скопирован (${text.length} симв.)")
    }, 10)

    root.put(scroll, 12, h = 0, weight = 1f)
    render()
    // Периодический мягкий перерендер, пока экран открыт (записи из фоновых потоков).
    val handler = Handler(Looper.getMainLooper())
    val tick = object : Runnable {
        override fun run() {
            if (root.isAttachedToWindow) {
                render()
                handler.postDelayed(this, 2500)
            }
        }
    }
    handler.postDelayed(tick, 2500)
    return root
}

private fun MainActivity.shareLogFile(file: java.io.File) {
    runCatching {
        val uri: Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Лог приложения Skynet")
            putExtra(Intent.EXTRA_TEXT, "Лог приложения Skynet (${file.name}). Файл: ${file.name}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        // 0.3.26: грант нужен и на самом chooser — иначе на Android 13
        // выбранное приложение получает intent без права чтения content-URI
        // (дословно в logcat устройства 00:30:58: SecurityException
        // "requires the provider be exported, or grantUriPermission()").
        val chooser = Intent.createChooser(intent, "Поделиться файлом лога")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // 0.3.27 (хвост лога 004933, 00:49:31.954): флаг гранта на chooser
        // на этом устройстве НЕ дошёл до читателя — повторный
        // SecurityException «requires the provider be exported, or
        // grantUriPermission()». Даём явный грант приложениям, которые
        // умеют читать наш FileProvider (queryIntentActivities по SEND +
        // grantUriPermission каждому пакету) — прямой API, без флагов.
        runCatching {
            val resolve = packageManager.queryIntentActivities(intent, 0)
            resolve.forEach { info ->
                info.activityInfo?.packageName?.let { pkg ->
                    grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            AppLog.i("AppLog", "Экран «Логи»: явный грант чтения выдан приложениям: ${resolve.size}")
        }
        startActivity(chooser)
        AppLog.i("AppLog", "Экран «Логи»: открыт выбор приложения для отправки файла ${file.name}")
    }.onFailure {
        toast("Не удалось поделиться файлом. Сохраните его кнопкой «Сохранить в файл».")
        AppLog.w("AppLog", "Шаринг файла лога не удался: ${it.javaClass.simpleName}")
    }
}

/**
 * Открыть папку логов системным файловым менеджером.
 * Сначала — прямой intent на папку (ACTION_VIEW по дереву файлов),
 * затем — общий выбор приложения для папки; если ничего не подошло —
 * честное сообщение с путём (файл можно открыть из любого файлового менеджера).
 */
private fun MainActivity.openLogFolder() {
    val dir = LogFileExporter.logDir(this)
    val dirPath = LogFileExporter.displayDirPath(packageName)
    // F2 аудита F: Uri.fromFile (file://) запрещён при targetSdk 36
    // (FileUriExposedException) — кнопка раньше обычно заканчивалась тостом.
    // Папка логов — external-files/logs, она уже объявлена в file_paths.xml
    // как external-files-path "logs": даём content-URI через FileProvider.
    val folderUri = runCatching {
        FileProvider.getUriForFile(this, "$packageName.fileprovider", dir)
    }.getOrNull()
    val candidates = listOf(
        Intent(Intent.ACTION_VIEW).apply {
            if (folderUri != null) data = folderUri
            type = "resource/folder"
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        },
        Intent(Intent.ACTION_VIEW).apply {
            if (folderUri != null) data = folderUri
            type = "*/*"
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        },
    )
    for (intent in candidates) {
        val opened = runCatching { startActivity(intent) }.isSuccess
        if (opened) {
            AppLog.i("AppLog", "Экран «Логи»: открыта папка логов ${dir.absolutePath}")
            return
        }
    }
    val chooser = runCatching {
        startActivity(
            Intent.createChooser(candidates.first(), "Открыть папку логов")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess
    if (chooser) {
        AppLog.i("AppLog", "Экран «Логи»: выбор приложения для папки логов ${dir.absolutePath}")
        return
    }
    toast("Не удалось открыть папку автоматически. Папка логов: $dirPath")
    AppLog.w("AppLog", "Экран «Логи»: папку логов открыть не удалось, путь: ${dir.absolutePath}")
}
