package com.skyphone.overlay

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Совместимая обёртка над единым [AppLog] (0.3.7): все существующие вызовы
 * `OverlayLog.i/w/e(...)` по форку идут в общий кольцевой буфер с редакцией
 * секретов. Новые места логирования зовут [AppLog] напрямую с тегом.
 */
object OverlayLog {
    private const val TAG = "SkyOverlay"

    var lastRedactedSecret: String?
        get() = AppLog.lastRedactedSecret
        set(value) { AppLog.lastRedactedSecret = value }

    fun sanitize(msg: String): String = AppLog.sanitize(msg)

    fun i(msg: String) = AppLog.i(TAG, msg)

    fun w(msg: String) = AppLog.w(TAG, msg)

    fun e(msg: String, t: Throwable? = null) = AppLog.e(TAG, msg, t)

    // Совместимость со старыми слушателями строк (если где-то остались):
    // переводятся на AppLog-слушателей с форматированием.
    private val stringListeners = CopyOnWriteArrayList<(String) -> Unit>()
    @Volatile private var bridged = false

    private fun ensureBridge() {
        if (bridged) return
        synchronized(this) {
            if (bridged) return
            AppLog.addListener { entry ->
                val line = entry.formatted()
                for (l in stringListeners) runCatching { l(line) }
            }
            bridged = true
        }
    }

    fun addListener(l: (String) -> Unit) {
        ensureBridge()
        stringListeners.add(l)
    }

    fun removeListener(l: (String) -> Unit) {
        stringListeners.remove(l)
    }

    fun snapshot(): List<String> = AppLog.snapshotLines()
}
