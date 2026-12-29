package com.skyphone.overlay.ui

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import androidx.core.content.edit
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.Page
import com.skyphone.overlay.input.SkyAccessibilityService
import com.skyphone.overlay.lsposed.LsposedIntegration
import com.skyphone.overlay.marks.MarkWindow
import com.skyphone.overlay.net.AuthManager
import com.skyphone.overlay.net.SkydiveApi
import com.skyphone.overlay.service.ReplyReader
import com.skyphone.overlay.service.OverlayService
import com.skyphone.overlay.service.VoiceAudio
import java.text.NumberFormat

private fun LinearLayout.section(title: String) {
    put(context.label(title, 15, context.muted).apply { gravity = Gravity.START }, 26)
}

private fun LinearLayout.row(title: String, value: String = "", glyph: Glyph? = null, open: () -> Unit) {
    with(context) {
        put(stack(false).apply {
            action(radius = 12, click = open)
            minimumHeight = dp(60)
            setPadding(0, dp(8), 0, dp(8))
            // Material-иконка пункта: золотой тинт, 24dp, слева от названия.
            if (glyph != null) {
                put(icon(glyph, null, SkyPalette.GOLD_BRIGHT), w = dp(24), h = dp(24))
                put(View(context), w = dp(10), h = 1)
            }
            put(label(title, 17).apply { gravity = Gravity.START }, w = 0, weight = 1f)
            if (value.isNotBlank()) put(label(value, 15, muted).apply {
                // Длинное значение (например, строка голоса с движком и pitch)
                // переносится в две строки вместо обрезки в треть экрана.
                maxWidth = dp(resources.configuration.screenWidthDp.coerceAtMost(500) * 2 / 5)
                gravity = Gravity.END
            }, w = WRAP_CONTENT)
            put(icon(Glyph.NEXT, null, SkyPalette.INK), w = dp(24), h = dp(24))
        })
        put(View(this).apply { setBackgroundColor(edge) }, h = 1)
    }
}

private fun MainActivity.alphaSlider(title: String, key: String, default: Int) = stack().apply {
    val initial = prefs.getInt(key, default).coerceIn(0, MarkWindow.MAX_TRANSPARENCY)
    val percentFormat = NumberFormat.getPercentInstance()
    val value = label(percentFormat.format(initial / 100.0), 15, muted)
    put(stack(false).apply {
        put(label(title, 17).apply { gravity = Gravity.START }, w = 0, weight = 1f)
        put(value, w = WRAP_CONTENT)
    }, 16)
    put(SeekBar(context).apply {
        contentDescription = title
        stateDescription = value.text
        // Dark Gold: золотой прогресс и бегунок на тёмной дорожке (стоковый
        // синий/серый на чёрном почти не виден).
        progressTintList = android.content.res.ColorStateList.valueOf(gold)
        thumbTintList = android.content.res.ColorStateList.valueOf(gold)
        progressBackgroundTintList = android.content.res.ColorStateList.valueOf(SkyPalette.SURFACE_RAISED)
        val step = 5
        max = MarkWindow.MAX_TRANSPARENCY / step
        progress = initial / step
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val percent = progress * step
                value.text = percentFormat.format(percent / 100.0)
                bar.stateDescription = value.text
                prefs.edit { putInt(key, percent) }
                MarkWindow.current?.redraw()
            }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
    }, h = dp(48))
    put(View(context).apply { setBackgroundColor(edge) }, h = 1)
}

private fun LinearLayout.field(title: String, placeholder: String, initial: String = ""): EditText {
    section(title)
    return with(context) {
        EditText(this).apply {
            hint = placeholder
            contentDescription = title
            setText(initial)
            setTextColor(ink)
            setHintTextColor(muted)
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false
            setSingleLine()
            minimumHeight = dp(56)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = shape(SkyPalette.SURFACE_RAISED, 16, border = true)
        }.also { put(it, 10) }
    }
}

fun MainActivity.settingsPage(page: Page) = stack().apply {
    gravity = Gravity.TOP
    val title = when (page) {
        Page.MARKS -> "Плавающая кнопка и субтитры"
        Page.ACCOUNT -> "Аккаунт"
        Page.NETWORK -> "Сеть"
        Page.TOOLS -> "Диагностика и тесты"
        Page.LOG -> "Последние логи"
        else -> "Настройки"
    }
    put(stack(false).apply {
        put(icon(Glyph.BACK, "Назад", SkyPalette.INK) { back() }, w = dp(48), h = dp(48))
        put(label(title, 20, bold = true).apply { isAccessibilityHeading = true }, w = 0, weight = 1f)
        put(View(context), w = dp(48), h = dp(48))
    })
    val accountLabel = when (account) {
        Account.MISSING -> "Вход не выполнен"
        Account.EXPIRED -> "Вход истёк"
        Account.READY -> "Вход выполнен"
    }
    fun toggle(title: String, key: String, hint: String? = null, default: Boolean = true, glyph: Glyph? = null, onChange: () -> Unit = {}) {
        // Одна строка: [иконка] название ............ свитч. Свитч НЕ отдельной
        // строкой под названием (баг на скрине 0.3.15: пустая полоса между
        // заголовком и свитчом). Пояснение hint — под строкой на всю ширину.
        put(stack(false).apply {
            minimumHeight = dp(56)
            if (glyph != null) {
                put(icon(glyph, null, SkyPalette.GOLD_BRIGHT), w = dp(24), h = dp(24))
                put(View(context), w = dp(10), h = 1)
            }
            put(label(title, 17).apply { gravity = Gravity.START }, w = 0, weight = 1f)
            // Явный WRAP_CONTENT обязателен: put() по умолчанию даёт
            // w=MATCH_PARENT, что в ГОРИЗОНТАЛЬНОМ стеке съедает всю ширину
            // и вытесняет свитч/иконку за края экрана (дефект 0.3.18:
            // строка «Без звука у помощника» развалена, свитч срезан справа).
            put(android.widget.Switch(context).apply {
                contentDescription = title
                // Dark Gold Switch: единый стиль Design.kt (StateListDrawable
                // сам переключается по checked, перекраска не нужна).
                // Порядок важен: сначала стиль, потом isChecked из prefs
                // (skyphone_prefs, тот же файл, что читает OverlayService и
                // DockPreview), слушатель — последним, чтобы программная
                // установка не писала значение обратно и не инвертировала его.
                styleDarkGoldSwitch()
                isChecked = prefs.getBoolean(key, default)
                minimumHeight = dp(48)
                setOnCheckedChangeListener { _, checked ->
                    prefs.edit { putBoolean(key, checked) }
                    onChange()
                }
            }, w = android.view.ViewGroup.LayoutParams.WRAP_CONTENT, h = android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        if (hint != null) put(label(hint, 14, muted).apply {
            gravity = Gravity.START
            setPadding(0, 0, 0, dp(12))
        })
        put(View(context).apply { setBackgroundColor(edge) }, h = 1)
    }
    when (page) {
        Page.SETTINGS -> {
            section("Предпочтения")
            val aiVault = com.skyphone.overlay.ai.ApiKeyVault.create(this@settingsPage)
            val aiActive = aiVault.activeConfig()
            // Единый источник истины с главным экраном (HomeMode): GPT-пункты
            // настроек видны только при выбранном ChatGPT/Skydive. При Cue/Manus,
            // любом API-провайдере или локальной модели строки «Аккаунт»,
            // «Озвучивание ответов», «Совместимость с медиа» и «Область общего
            // доступа» отсутствуют — они работают только внутри Skydive-сессии.
            val setLocalPath = com.skyphone.overlay.ai.ApiKeyVault.plainPrefs(this@settingsPage)
                .getString("local_model_path", null)
            val setHasLocal = !setLocalPath.isNullOrBlank() && java.io.File(setLocalPath).exists()
            val setHasKey = aiActive.apiKey?.isNotBlank() == true ||
                aiVault.hasApiKey(aiActive.presetId)
            val setMode = com.skyphone.overlay.ai.homeMode(
                presetId = aiActive.presetId,
                hasUsableApiKey = setHasKey,
                hasLocalModel = setHasLocal,
                chatGptAccountReady = account == Account.READY,
            )
            val setVis = com.skyphone.overlay.ai.settingsVisibility(setMode)
            if (setVis.showAccountRow) {
                row("Аккаунт", accountLabel, Glyph.ACCOUNT) { show(Page.ACCOUNT) }
            }
            if (setVis.showReadout) {
                val readout = prefs.getBoolean(ReplyReader.ENABLED, false)
                row("Озвучивание ответов", if (readout) "Включено" else "Выключено", Glyph.VOLUME) {
                    skyDialogBuilder(this@settingsPage).setTitle("Озвучивание ответов")
                        .setMessage("Если облачная озвучка недоступна, финальные субтитры будут озвучены установленным на телефоне офлайн-голосом (предпочтительно русским). Требуется включить текстовые ответы. Если подходящего голоса нет, будут показаны только субтитры — загрузка автоматически не выполняется. Если звук плохо слышен, проверьте громкость помощника.")
                        .setNegativeButton("Отмена", null)
                        .setPositiveButton(if (readout) "Выключить озвучивание" else "Включить озвучивание") { _, _ ->
                            prefs.edit { putBoolean(ReplyReader.ENABLED, !readout) }
                            show(page)
                        }.showSky()
                }
            }
            // Голос озвучки — вне GPT-гейта: настройка нужна любому провайдеру.
            // По умолчанию (нет сохранённой настройки) — встроенный женский голос.
            val voiceMode = com.skyphone.overlay.ai.TtsSpeaker.loadMode(this@settingsPage)
            // Строка голоса: режим · фактически применённый движок. При fallback
            // на системный TTS рядом — короткая причина стадии отказа встроенного
            // синтеза (BundledTts.lastFailureRu), чтобы на скриншоте было видно,
            // почему не встроенный женский голос.
            val bundledFail = com.skyphone.overlay.ai.BundledTts.lastFailureRu
            val appliedVoice = com.skyphone.overlay.ai.TtsSpeaker.lastAppliedVoiceName
            val voiceFact = when {
                appliedVoice != null && appliedVoice.startsWith("system") && bundledFail != null ->
                    "$appliedVoice · встроенный недоступен: $bundledFail"
                appliedVoice != null -> appliedVoice
                voiceMode == com.skyphone.overlay.ai.VoiceGenderMode.AUTO -> "системный голос"
                else -> "встроенный Piper"
            }
            row("Голос озвучки", "${voiceMode.labelRu} · $voiceFact", Glyph.GRAPHIC_EQ) {
                // Диалог выбора голоса — кастомный вид (НЕ setSingleChoiceItems+
                // setMessage: на скриншотах владельца пункты выбора не отрисовывались
                // вовсе, а тело оставалось белым). Здесь пункты — обычные строки
                // приложения: они обязаны быть видны в любой теме и на любом телефоне.
                val ctx = this@settingsPage
                val modes = com.skyphone.overlay.ai.VoiceGenderMode.entries
                val selected = voiceMode
                var voiceDialog: android.app.AlertDialog? = null
                val body = stack().apply {
                    setPadding(dp(20), dp(4), dp(20), dp(4))
                    put(label("Женский и мужской голоса встроены в приложение (Piper, офлайн, без интернета). Авто — системный голос телефона. По умолчанию — женский встроенный голос.", 15, muted).apply {
                        gravity = Gravity.START
                    }, 10)
                    for (mode in modes) {
                        val isSel = mode == selected
                        put(stack(false).apply {
                            minimumHeight = dp(52)
                            action(radius = 12) {
                                com.skyphone.overlay.ai.TtsSpeaker.saveMode(ctx, mode)
                                voiceDialog?.dismiss()
                                show(page)
                            }
                            put(icon(if (isSel) Glyph.CHECK else Glyph.CLOSE, null,
                                if (isSel) SkyPalette.GOLD_BRIGHT else SkyPalette.MUTED), w = dp(24), h = dp(24))
                            put(View(context), w = dp(10), h = 1)
                            put(label(com.skyphone.overlay.ai.voiceOptionLabelRu(mode), 17,
                                if (isSel) ink else muted).apply { gravity = Gravity.START }, w = 0, weight = 1f)
                        }, 4)
                    }
                    // Фактически используемый голос / причина fallback — под выбором.
                    put(label("Сейчас звучит: $voiceFact", 14, muted).apply {
                        gravity = Gravity.START
                    }, 10)
                }
                // Диалог без системных кнопок: закрытие — выбором пункта или
                // системной кнопкой «назад»/тапом вне (cancelable по умолчанию).
                voiceDialog = skyDialogBuilder(ctx).setTitle("Голос озвучки")
                    .setView(body)
                    .setNegativeButton("Отмена", null)
                    .showSky()
            }
            row("ИИ и провайдеры", com.skyphone.overlay.ai.ProviderPresets.byId(aiActive.presetId)?.titleRu ?: "", Glyph.SMART_TOY) {
                show(Page.AI)
            }
            row("Выбрать модель", "", Glyph.PSYCHOLOGY) { show(Page.ONBOARD) }
            row("Голосовое управление", if (OverlayService.status.active) "Вернуться к сеансу" else "Включить", Glyph.MIC) {
                show(Page.HOME)
                if (!OverlayService.status.active) beginVoice()
            }
            if (setVis.showMediaCoexist) {
                // Явный WRAP_CONTENT: put() по умолчанию MATCH_PARENT.
                put(android.widget.Switch(context).apply {
                    text = "Совместимость с медиа"
                    textSize = 17f
                    setTextColor(ink)
                    styleDarkGoldSwitch()
                    minimumHeight = dp(60)
                    isChecked = prefs.getBoolean(VoiceAudio.MEDIA_COEXIST, false)
                    setOnCheckedChangeListener { _, enabled ->
                        prefs.edit { putBoolean(VoiceAudio.MEDIA_COEXIST, enabled) }
                    }
                }, w = android.view.ViewGroup.LayoutParams.WRAP_CONTENT, h = android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                put(label("Продолжать принимать команды во время воспроизведения видео или музыки. При обнаружении звонка общий доступ будет остановлен. Вступает в силу при следующем сеансе.", 14, muted)
                    .apply { gravity = Gravity.START; setPadding(0, 0, 0, dp(12)) })
                put(View(context).apply { setBackgroundColor(edge) }, h = 1)
            }
            row("Режим Root", when {
                checkingRoot -> "Проверка…"
                rootMode -> "Включено"
                else -> "Выключено"
            }, Glyph.ROOT) { toggleRootMode() }
            if (rootMode) {
                row("Расширение LSPosed", if (LsposedIntegration.service.value != null) "Подключено" else "Необязательно", Glyph.EXTENSION) {
                    showLsposedOptions()
                }
            }
            if (setVis.showSharingScope && Build.VERSION.SDK_INT >= 34) {
                val single = prefs.getBoolean("single_app", false)
                row("Область общего доступа", if (single) "Спрашивать каждый раз" else "Весь экран", Glyph.SHARE) {
                    prefs.edit().putBoolean("single_app", !single).apply()
                    show(page)
                }
            }
            toggle("Без звука у помощника", DockStyle.SILENT,
                "Выключить звук помощника, сохранив микрофон, субтитры и звук других приложений.", default = false, glyph = Glyph.VOLUME_OFF) {
                OverlayService.instance?.setSpeakerSilent(prefs.getBoolean(DockStyle.SILENT, false))
            }
            row("Плавающая кнопка и субтитры", if (!Settings.canDrawOverlays(context)) "Требуется разрешение"
                else if (prefs.getBoolean(SessionOverlay.ENABLED, true) || prefs.getBoolean("marks_text", true) ||
                    prefs.getBoolean("marks_shapes", true)) "Включено" else "Выключено", Glyph.PIP) {
                show(Page.MARKS)
            }
            row("Повторить знакомство", "", Glyph.REPLAY) { startGuide() }
            section("Системные разрешения")
            row("Микрофон", if (hasMic()) "Разрешено" else "Не разрешено", Glyph.MIC) {
                open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
            row("Сервис специальных возможностей", when {
                rootMode -> "Не требуется"
                com.skyphone.overlay.ui.isSkyAccessibilityEnabledInSystem(this@settingsPage) -> "Подключено"
                else -> "Не подключено"
            }, Glyph.ACCESSIBILITY) {
                open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            row("Уведомления", if (OverlayService.notificationsVisible(context)) "Включено" else "Выключено", Glyph.NOTIFICATIONS) {
                open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }
            section("Дополнительно")
            row("Сеть", "", Glyph.WIFI) { show(Page.NETWORK) }
            row("Диагностика и тесты", "", Glyph.SCIENCE) { show(Page.TOOLS) }
        }
        Page.ACCOUNT -> {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            put(Brand(context), 44, dp(72), dp(72))
            val inProgress = signIn.waiting || signIn.exchanging
            val creds = AuthManager.load(this@settingsPage)
            val title = when {
                inProgress -> "Войти через ChatGPT"
                account == Account.READY -> "Выполнен вход через ChatGPT"
                account == Account.EXPIRED -> "Вход недействителен"
                else -> "Войти через ChatGPT"
            }
            put(label(title, 25, bold = true), 22)
            if (account == Account.READY && creds != null) {
                val summary = listOf(
                    "Электронная почта: ${creds.email?.takeIf { it.isNotBlank() } ?: "Не указана"}",
                    "Тариф: ${displayPlan(creds.planType)}",
                    "Срок действия: ${formatAccountExpiry(creds)}",
                ).joinToString("\n")
                put(label(summary, 16), 18)
            }
            val description = when {
                signIn.exchanging -> "Завершение входа…"
                signIn.message.isNotEmpty() -> signIn.message
                signIn.refreshing -> "Обновление состояния входа…"
                signIn.waiting && signIn.loopbackActive ->
                    "Завершите авторизацию ChatGPT в браузере — после этого вы вернётесь автоматически. Если браузер не вернулся в приложение, скопируйте полную ссылку из адресной строки и вставьте её ниже вручную."
                signIn.waiting ->
                    "Завершите авторизацию в браузере, затем скопируйте полную ссылку из адресной строки (или параметры code=...&state=...) и вставьте её ниже."
                account == Account.READY -> "Учётные данные зашифрованы системным ключом и сохранены на устройстве; их можно использовать для голосовых сеансов в реальном времени."
                account == Account.EXPIRED -> "Учётные данные для входа истекли или недействительны. Выполните вход снова."
                else -> "Войдите в ChatGPT прямо через браузер телефона — компьютер не нужен. После авторизации можно начать голосовой сеанс в реальном времени."
            }
            put(label(description, 16, muted), 18)
            if (inProgress) {
                if (signIn.waiting && !signIn.exchanging) {
                    put(button("Открыть страницу авторизации снова", true) {
                        signIn.start(this@settingsPage, selectAccount = account == Account.READY)
                        show(Page.ACCOUNT)
                    }, 24)
                    val callbackInput = field(
                        "Вставьте ссылку обратного вызова вручную (необязательно)",
                        "http://localhost:1455/auth/callback?code=...&state=...",
                    )
                    put(button("Отправить ссылку обратного вызова") {
                        val pasted = callbackInput.text.toString()
                        callbackInput.text.clear()
                        signIn.submitManual(pasted)
                    }, 12)
                }
                put(button("Отменить вход") {
                    signIn.cancel()
                    show(Page.ACCOUNT)
                }, 12)
            } else if (account == Account.READY) {
                put(button(if (OverlayService.status.active) "Вернуться к сеансу" else "Начать голосовое управление", true) {
                    show(Page.HOME)
                    if (!OverlayService.status.active) beginVoice()
                }, 24)
                put(button("Сменить аккаунт") {
                    signIn.start(this@settingsPage, selectAccount = true)
                    show(Page.ACCOUNT)
                }, 12)
                put(button("Выйти") { confirmLogout() }, 12)
            } else {
                put(button("Войти через ChatGPT", true) {
                    signIn.start(this@settingsPage)
                    show(Page.ACCOUNT)
                }, 24)
                put(button("Сменить аккаунт") {
                    signIn.start(this@settingsPage, selectAccount = true)
                    show(Page.ACCOUNT)
                }, 12)
                if (account == Account.EXPIRED) {
                    put(button("Выйти") { confirmLogout() }, 12)
                }
            }
        }
        Page.NETWORK -> {
            val proxy = field("HTTP-прокси (необязательно)", "Оставьте пустым для использования системной сети", prefs.getString("http_proxy", "").orEmpty())
            put(label("Используется только для HTTPS-соединений; аудио- и видеотрафик через прокси не направляется.", 16, muted), 18)
            fun save(value: String) {
                prefs.edit().putString("http_proxy", value).apply()
                toast(if (value.isEmpty()) "Использование системной сети восстановлено" else "Сохранено; вступит в силу при следующем подключении")
                back()
            }
            put(button("Сохранить", true) {
                val value = proxy.text.toString().trim()
                if (SkydiveApi.validProxy(value)) save(value)
                else {
                    proxy.error = "Введите корректный адрес HTTP-прокси, например 127.0.0.1:7890"
                    proxy.requestFocus()
                }
            }, 30)
            put(button("Удалить прокси") { save("") }, 12)
        }
        Page.MARKS -> {
            val service = OverlayService.instance
            if (service?.overlayVisible == true) {
                row(if (service.overlayLocked) "Разблокировать плавающую кнопку" else "Заблокировать сквозное нажатие", "", Glyph.LOCK) {
                    service.setOverlayLocked(!service.overlayLocked)
                    show(Page.MARKS)
                }
            } else if (!OverlayService.status.active && Settings.canDrawOverlays(context)) {
                row("Предпросмотр плавающей кнопки и субтитров", "Без общего доступа", Glyph.PIP) { previewDock() }
            }
            row("Плавающее окно", if (Settings.canDrawOverlays(context)) "Разрешено" else "Включить", Glyph.PIP) {
                openOverlaySettings()
            }
            section("Отображаемое содержимое")
            fun markToggle(title: String, key: String, glyph: Glyph) = toggle(title, key, glyph = glyph) {
                if (key != SessionOverlay.ENABLED) MarkWindow.current?.clear()
                OverlayService.instance?.refreshOverlay()
                if (key == SessionOverlay.ENABLED) show(Page.MARKS)
            }
            markToggle("Плавающая кнопка сеанса", SessionOverlay.ENABLED, Glyph.PIP)
            markToggle("Текстовые ответы", "marks_text", Glyph.TEXT)
            markToggle("Выделение и подсветка", "marks_shapes", Glyph.HIGHLIGHT)
            fun choice(title: String, key: String, values: IntArray, labels: Array<String>, default: Int, glyph: Glyph) {
                val index = values.indexOf(prefs.getInt(key, default)).coerceAtLeast(0)
                row(title, labels[index], glyph) {
                    // Кастомные строки вместо setSingleChoiceItems (тот же класс
                    // бага, что у диалога голоса: пункты могут не отрисоваться).
                    val ctx = this@settingsPage
                    var choiceDialog: android.app.AlertDialog? = null
                    val body = stack().apply {
                        setPadding(dp(20), dp(4), dp(20), dp(4))
                        for (i in labels.indices) {
                            val isSel = i == index
                            put(stack(false).apply {
                                minimumHeight = dp(52)
                                action(radius = 12) {
                                    prefs.edit { putInt(key, values[i]) }
                                    MarkWindow.current?.redraw()
                                    choiceDialog?.dismiss()
                                    show(Page.MARKS)
                                }
                                put(icon(if (isSel) Glyph.CHECK else Glyph.CLOSE, null,
                                    if (isSel) SkyPalette.GOLD_BRIGHT else SkyPalette.MUTED), w = dp(24), h = dp(24))
                                put(View(context), w = dp(10), h = 1)
                                put(label(labels[i], 17, if (isSel) ink else muted).apply {
                                    gravity = Gravity.START
                                }, w = 0, weight = 1f)
                            }, 4)
                        }
                    }
                    choiceDialog = skyDialogBuilder(ctx).setTitle(title)
                        .setView(body)
                        .setNegativeButton("Отмена", null)
                        .showSky()
                }
            }
            row("Настроить меню плавающей кнопки", DockStyle.menu(prefs).count + " пунктов", Glyph.MENU) { editDockMenu() }
            if (prefs.getBoolean(SessionOverlay.ENABLED, true)) {
                section("Плавающая кнопка")
                val ids = DockStyle.names.indices.toList().toIntArray()
                choice("Цвет", DockStyle.THEME, ids, DockStyle.names, 0, Glyph.PALETTE)
                choice("Форма", DockStyle.SHAPE, intArrayOf(0, 1), arrayOf("Круглая", "Скруглённый квадрат"), 0, Glyph.SHAPE)
                choice("Размер плавающей кнопки", DockStyle.DIAMETER, intArrayOf(30, 36, 42),
                    arrayOf("Мини", "Маленькая", "Большая"), 36, Glyph.RESIZE)
                put(alphaSlider("Прозрачность плавающей кнопки", DockStyle.ALPHA, 15))
                choice("Сворачивать бездействующую", DockStyle.TIMEOUT, intArrayOf(3, 5, 10), arrayOf("3 сек.", "5 сек.", "10 сек."), 5, Glyph.TIMER)
                row("Сбросить положение кнопки и субтитров", "", Glyph.RESET) {
                    DockStyle.reset(prefs)
                    MarkWindow.current?.redraw()
                    show(Page.MARKS)
                }
                put(label("Нажмите, чтобы развернуть; перетащите кнопку или область сворачивания, чтобы изменить положение. Выключение микрофона отключает ввод только в текущем сеансе, а выключение звука — только помощника. После блокировки сквозного нажатия разблокируйте кнопку на главном экране или из уведомления.", 14, muted)
                    .apply { gravity = Gravity.START }, 8)
                section("Субтитры")
                choice("Положение субтитров", SessionOverlay.CAPTION_MODE,
                    intArrayOf(SessionOverlay.BOTTOM, SessionOverlay.TOP, SessionOverlay.FULL, SessionOverlay.CUSTOM),
                    arrayOf("Две строки снизу", "Две строки сверху", "Весь текст при разворачивании", "Пользовательское положение"), SessionOverlay.BOTTOM, Glyph.SUBTITLES)
                choice("Цвет субтитров", DockStyle.CAPTION_THEME, intArrayOf(-1) + ids, arrayOf("Как у плавающей кнопки") + DockStyle.names, -1, Glyph.PALETTE)
                put(label("Субтитры по умолчанию пропускают нажатия. Разверните их, нажмите «Переместить субтитры», перетащите пример в нужное место и отпустите для сохранения. Положение запоминается отдельно для книжной и альбомной ориентации.", 14, muted)
                    .apply { gravity = Gravity.START }, 8)
            }
            choice("Размер текста", "marks_size", intArrayOf(14, 16, 19), arrayOf("Маленький", "Стандартный", "Большой"), 16, Glyph.TEXT)
            put(alphaSlider("Прозрачность субтитров", MarkWindow.REPLY_TRANSPARENCY, 0))
            choice("Время отображения", "marks_seconds", intArrayOf(0, 5, 15, 30), arrayOf("Автоматически", "5 сек.", "15 сек.", "30 сек."), 0, Glyph.TIMER)
        }
        Page.TOOLS -> {
            section("Общий доступ к экрану")
            row("Сохранить текущий экран", "", Glyph.CAMERA) { confirmSnapshot() }
            row("Проверка снимка экрана", "", Glyph.SCIENCE) { open(Intent(context, SecureTestActivity::class.java)) }
            section(if (rootMode) "Ввод через Root" else "Специальные возможности")
            val input = field("Проверка ввода", "Тестовый текст появится здесь")
            input.inputType = InputType.TYPE_CLASS_TEXT
            if (rootMode) row("Проверить долгое нажатие, смахивание и масштабирование двумя пальцами", "", Glyph.TOUCH) { testInput(input, gestures = true) }
            row(if (rootMode) "Нажмите и введите「Привет, Skynet»" else "Введите «Привет, Skynet»", "", Glyph.TOUCH) { testInput(input) }
            row("Последние логи", "", Glyph.ARTICLE) { show(Page.LOG) }
        }
        Page.LOG -> put(label(OverlayLog.snapshot().takeLast(40).reversed().joinToString("\n\n")
            .ifBlank { "Записей нет" }, 15, muted).apply { gravity = Gravity.START }, 22)
        else -> error("Unexpected settings page")
    }
}

private fun MainActivity.confirmLogout() {
    skyDialogBuilder(this).setTitle("Выйти?")
        .setMessage("Текущий сеанс будет завершён, а сохранённые на устройстве учётные данные и ключ шифрования удалены. Для повторного использования потребуется войти снова.")
        .setNegativeButton("Отмена", null)
        .setPositiveButton("Выйти") { _, _ ->
            OverlayService.instance?.stopSession("logout")
            val cleared = signIn.logout()
            OverlayService.accountReplaced()
            refreshAccount()
            show(Page.ACCOUNT)
            toast(if (cleared) "Вы вышли из аккаунта" else "Не удалось выйти. Повторите попытку")
        }.showSky()
}

fun android.app.Activity.confirmSnapshot() {
    if (!OverlayService.status.active) {
        android.widget.Toast.makeText(this, "Сначала начните общий доступ к экрану", android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    skyDialogBuilder(this).setTitle("Сохранить экран на устройстве?")
        .setMessage("Убедитесь, что на экране нет конфиденциальной информации.")
        .setPositiveButton("Сохранить") { _, _ -> OverlayService.instance?.saveCaptureSnapshot("manual") }
        .setNegativeButton("Отмена", null).showSky()
}
