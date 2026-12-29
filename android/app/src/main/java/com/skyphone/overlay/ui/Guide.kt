package com.skyphone.overlay.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.guide(next: () -> Unit, finish: () -> Unit) = stack().apply {
    put(stack(false).apply {
        put(label("Skynet", 21, bold = true).apply { gravity = Gravity.START }, w = 0, weight = 1f)
        put(label("Позже", 16, muted).apply { action(click = finish) }, w = WRAP_CONTENT)
    })
    put(View(context), h = dp(20), weight = 1f)
    put(Brand(context, intro = true), h = dp(if (resources.configuration.screenHeightDp < 510) 136 else 218))
    put(label("Откройте и говорите", 30, bold = true), 22)
    put(label("Открывайте приложение с помощью значка, подтверждайте общий доступ — и говорите без остановки. Во время сеанса голос и экран в реальном времени отправляются в облако, а Skynet управляет телефоном через сервис специальных возможностей или Root.", 16, muted), 16)
    put(label("Нажатием на плавающую кнопку можно отдельно выключить микрофон, звук помощника или общий доступ. Меню настраивается в разделе «Плавающая кнопка и субтитры». После блокировки сквозного нажатия разблокируйте кнопку на главном экране или из уведомления.", 15, muted), 14)
    put(View(context), h = dp(32), weight = 1.6f)
    put(button("Включить голосовое управление", true, next))
}
