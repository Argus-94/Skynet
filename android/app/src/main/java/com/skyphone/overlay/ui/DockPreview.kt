package com.skyphone.overlay.ui

import android.app.Dialog
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.core.view.WindowCompat
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.marks.MarkWindow
import com.skyphone.overlay.service.OverlayService

/**
 * The real overlay on a disposable test page. No session, connection, microphone or playback.
 * Полноэкранное тестовое окно (не AlertDialog): skyDialogBuilder неприменим,
 * тема приложения задана напрямую через Theme_SkyphoneOverlay.
 */
@android.annotation.SuppressLint("SetTextI18n")
internal fun MainActivity.previewDock() {
    if (dockDialog != null || OverlayService.status.active || MarkWindow.current != null) return
    val dialog = Dialog(this, com.skyphone.overlay.R.style.Theme_SkyphoneOverlay)
    dockDialog = dialog
    var quiet = prefs.getBoolean(DockStyle.SILENT, false)
    var micOff = false
    var locked = false
    var window: MarkWindow? = null
    var hits = 0
    val count = label("Нижний слой получил 0 нажатий", 21, bold = true)
    val info = label("", 15, muted)
    fun update() {
        info.text = listOf(if (locked) "Нажатия проходят сквозь" else "Плавающая кнопка нажимается", if (micOff) "Микрофон выключен (имитация)" else "Микрофон включён (имитация)",
            if (quiet) "Помощник без звука" else "Помощник со звуком").joinToString(" · ")
    }
    val pad = FrameLayout(this).apply {
        setBackgroundColor(soft)
        isClickable = true
        setOnClickListener { count.text = "Нижний слой получил: нажатий " + (++hits) + "" }
        setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(dp(16) + bars.left, bars.top + dp(14), dp(16) + bars.right, bars.bottom + dp(14))
            insets
        }
    }
    pad.addView(stack().apply {
        put(stack(false).apply {
            put(icon(Glyph.BACK, "Отменить позицию и выйти", SkyPalette.INK) { dialog.dismiss() }, w = dp(48), h = dp(48))
            put(label("Предпросмотр плавающей кнопки", 19, bold = true).apply { gravity = Gravity.START }, w = 0, weight = 1f)
            put(label("Сохранить позицию", 15, bold = true).apply {
                action(SkyPalette.GOLD) { window?.controls?.savePreview(); dialog.dismiss() }
                setTextColor(SkyPalette.ON_GOLD)
                setPadding(dp(16), 0, dp(16), 0)
            }, w = dp(98))
        })
        put(label("Только предпросмотр: без общего доступа, записи и звука", 14, muted), 10)
    }, FrameLayout.LayoutParams(MATCH_PARENT, -2, Gravity.TOP))
    pad.addView(stack().apply {
        put(count)
        put(info, 10)
        put(label("Попробуйте нажать сквозь субтитры или, после блокировки, за плавающей кнопкой.", 14, muted), 12)
        put(button("Разблокировать плавающую кнопку") {
            locked = false
            window?.controls?.setLocked(false)
            update()
        }, 22, dp(184))
    }, FrameLayout.LayoutParams(MATCH_PARENT, -2, Gravity.CENTER))
    dialog.setContentView(pad)
    dialog.window?.let { WindowCompat.setDecorFitsSystemWindows(it, false) }
    dialog.window?.setLayout(MATCH_PARENT, MATCH_PARENT)
    dialog.setOnDismissListener {
        window?.close()
        window = null
        dockDialog = null
        if (!isFinishing && !isDestroyed && !isChangingConfigurations) show(com.skyphone.overlay.Page.MARKS)
    }
    dialog.show()
    window = MarkWindow.open(this, DockCommands(
        stop = { dialog.dismiss() },
        microphone = {
            micOff = it
            window?.controls?.setMic(DockMic(it))
            update()
        },
        speaker = {
            quiet = it
            window?.controls?.setSpeakerSilent(it)
            update()
        },
        lock = {
            locked = true
            window?.controls?.setLocked(true, explain = false)
            update()
        },
    ))
    val controls = window?.controls
    if (controls == null) {
        dialog.dismiss()
        toast("Разрешите отображение поверх других приложений и повторите")
        return
    }
    controls.beginPreview()
    controls.setCaption("Две строки субтитров, кнопки снизу не перекрыты\nНажмите плавающую кнопку, чтобы попробовать меню")
    controls.setSpeakerSilent(quiet)
    controls.startTimer(SystemClock.elapsedRealtime())
    update()
}
