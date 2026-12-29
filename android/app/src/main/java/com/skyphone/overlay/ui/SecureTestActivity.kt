package com.skyphone.overlay.ui

import android.app.Activity
import android.os.Bundle

class SecureTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Защита окна от снимков намеренно не устанавливается: страница должна попадать на снимок.
        window.decorView.setBackgroundColor(SkyPalette.BACKGROUND)
        setContentView(android.widget.ScrollView(this).apply {
            setBackgroundColor(SkyPalette.BACKGROUND)
            isFillViewport = true
            addView(stack().apply {
                setPadding(dp(24), dp(48), dp(24), dp(48))
                put(label("Проверка снимка экрана", 26, bold = true))
                put(label("Защита от снимков отключена. Эта страница должна быть видна на сохранённом снимке экрана.", 16, muted), 16)
                put(button("Сохранить текущий экран", true) { confirmSnapshot() }, 24)
                put(button("Назад") { finish() }, 12)
            })
        })
    }
}
