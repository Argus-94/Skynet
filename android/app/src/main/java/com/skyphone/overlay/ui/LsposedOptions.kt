package com.skyphone.overlay.ui

import android.app.AlertDialog
import com.skyphone.overlay.MainActivity

internal fun MainActivity.showLsposedOptions() {
    skyDialogBuilder(this).setTitle("Усиление через LSPosed")
        .setMessage(
            "Включите «Skynet» в менеджере LSPosed с современным Xposed API (101 и выше)," +
                "оставьте рекомендованную область «Системная среда» и перезагрузите телефон. После включения режима Root можно будет делиться защищёнными страницами и выполнять нажатия." +
                "\n\nВо время общего доступа к экрану защищённые страницы также могут отправляться в ChatGPT." +
                "\n\nЕсли уже установлен модуль с теми же возможностями, можно не использовать встроенное усиление LSPosed в «Skynet»。",
        )
        .setPositiveButton("Понятно", null)
        .showSky()
}
