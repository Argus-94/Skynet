package com.skyphone.overlay.ui

import android.app.AlertDialog
import android.view.Gravity
import android.view.View
import android.widget.ScrollView
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.Page
import com.skyphone.overlay.R
import com.skyphone.overlay.marks.MarkWindow

/** Work on a local copy. Back, Cancel or leaving the activity discards all changes. */
internal fun MainActivity.editDockMenu() {
    // 0.3.24: диалог уже показан (в т.ч. другим путём) — второй экземпляр
    // не создаём; системный «назад» закрывает этот диалог через back().
    if (dockDialog?.isShowing == true) return
    var draft = DockStyle.menu(prefs)
    val summary = label("", 14, muted).apply {
        gravity = Gravity.START
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val list = stack()
    // Строка-выбор как в диалогах приложения: filled-маркер ровно 24dp
    // (CENTER_INSIDE в icon()), а не стоковый CheckBox с системным знаком.
    fun check(title: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        var state = checked
        lateinit var marker: View
        return stack(false).apply {
            minimumHeight = dp(48)
            marker = icon(if (state) Glyph.CHECK else Glyph.CLOSE, null,
                if (state) SkyPalette.GOLD_BRIGHT else SkyPalette.MUTED)
            action(radius = 12) {
                state = !state
                marker = icon(if (state) Glyph.CHECK else Glyph.CLOSE, null,
                    if (state) SkyPalette.GOLD_BRIGHT else SkyPalette.MUTED)
                removeViewAt(0)
                addView(marker, 0, android.view.ViewGroup.LayoutParams(dp(24), dp(24)))
                onChange(state)
            }
            put(marker, w = dp(24), h = dp(24))
            put(View(context), w = dp(10), h = 1)
            put(label(title, 16, ink).apply { gravity = Gravity.START }, w = 0, weight = 1f)
        }
    }
    fun render(next: DockMenu) {
        draft = next
        val order = listOf("Свернуть") + draft.visible.map { it.title } + "Остановить"
        summary.text = getString(R.string.dock_selection, draft.count, order.joinToString(" › "))
        list.removeAllViews()
        for (item in draft.order) {
            val selected = item in draft.enabled
            val index = draft.visible.indexOf(item)
            fun arrow(delta: Int, enabled: Boolean) =
                label(if (delta < 0) "↑" else "↓", 21).apply {
                    contentDescription = (if (delta < 0) "Переместить вверх" else "Переместить вниз") + item.title
                    action(radius = 16) { render(draft.move(item, delta)) }
                    isEnabled = enabled
                    alpha = if (enabled) 1f else .20f
                }
            list.put(stack(false).apply {
                put(check(item.title, selected) { render(draft.select(item, it)) }, w = 0, weight = 1f)
                put(arrow(-1, index > 0), w = dp(48))
                put(arrow(1, selected && index < draft.visible.lastIndex), w = dp(48))
            })
        }
        list.put(View(this).apply { setBackgroundColor(edge) }, h = 1)
        list.put(check("Показывать длительность сеанса", draft.timer) { draft = draft.copy(timer = it) })
        list.put(check("Показывать подписи под значками", draft.labels) { draft = draft.copy(labels = it) })
    }
    val body = stack().apply {
        setPadding(dp(20), dp(10), dp(20), dp(4))
        put(summary)
        put(stack(false).apply {
            for ((title, preset) in listOf("Минимум" to DockMenu.MINIMAL, "По умолчанию" to DockMenu.DEFAULT, "Все" to DockMenu.ALL)) {
                put(label(title, 15, bold = true).apply {
                    action(soft, radius = 16) { render(preset) }
                }, w = 0, weight = 1f)
            }
        }, 12)
        put(list, 6)
        put(label("Стрелками изменяйте порядок. «Свернуть» и «Остановить» всегда доступны. Скрытие кнопок не меняет состояние микрофона или звука помощника.",
            14, muted).apply { gravity = Gravity.START }, 6)
    }
    render(draft)
    dockDialog = skyDialogBuilder(this)
        .setTitle("Настроить плавающее меню")
        .setView(ScrollView(this).apply { addView(body) })
        .setNegativeButton("Отмена", null)
        .setPositiveButton("Применить") { _, _ ->
            DockStyle.saveMenu(prefs, draft)
            MarkWindow.current?.redraw()
            show(Page.MARKS)
        }.setOnDismissListener { dockDialog = null }
        .showSky()
}
