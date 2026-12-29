package com.skyphone.overlay.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.InputMethod
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import com.skyphone.overlay.OverlayLog
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import java.util.concurrent.Executors
import kotlin.math.abs

// Once a continuing stroke is submitted, wait for its callback and lift even
// if the session is cancelled. Bound both waits in case Android loses a callback.
internal suspend fun completeScrollStroke(
    durationMs: Long,
    move: suspend () -> Boolean,
    release: suspend () -> Boolean,
): Boolean {
    currentCoroutineContext().ensureActive()
    return withContext(NonCancellable) {
        val moved = withTimeoutOrNull(durationMs + 500L) { move() }
        // A rejected or system-cancelled move has no pointer to continue.
        if (moved == false) return@withContext false
        val lifted = withTimeoutOrNull(600L) { release() }
        moved == true && lifted == true
    }
}

class SkyAccessibilityService : AccessibilityService(), InputBackend {

    private data class TextTarget(
        val packageName: String?,
        val viewId: String?,
        val bounds: ScreenBounds,
        val atMs: Long,
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var lastTextTarget: TextTarget? = null

    /** Лог отказа снимка один раз за подключение (в логах 21:10 было 66 одинаковых). */
    @Volatile
    private var screenshotFailLogged = false

    /** IME привязан через bindInput (логкат ругался «bindInput must be paired with unbindInput»). */
    private val imeBound = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Гарантировать доступный InputMethod перед currentInputConnection.
     * В SDK 36 отдельного bindInput() у сервиса нет: InputMethod создаётся
     * переопределением onCreateInputMethod() и доступен через getInputMethod();
     * сам InputMethod привязывается системой при старте ввода. Поэтому здесь
     * только проверяем, что inputMethod существует (создан лениво через
     * onCreateInputMethod ниже), и помечаем состояние для onUnbind/onDestroy.
     */
    private fun ensureImeBound() {
        if (imeBound.get()) return
        runCatching { inputMethod }
            .onSuccess { imeBound.set(true) }
            .onFailure { OverlayLog.w("inputMethod недоступен: ${it.message}") }
    }

    private fun unbindImeIfBound() {
        // Отдельного unbindInput() в SDK 36 нет: InputMethod живёт вместе с
        // сервисом и отвязывается системой в onUnbind/onDestroy. Здесь только
        // сбрасываем флаг состояния.
        imeBound.set(false)
    }

    /** InputMethod сервиса (создаётся системой через этот колбэк). */
    override fun onCreateInputMethod(): InputMethod = super.onCreateInputMethod()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        screenshotFailLogged = false
        OverlayLog.i("AccessibilityService connected (canPerformGestures=true)")
        onConnectionChanged?.invoke(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastFocusedPackage = event?.packageName?.toString() ?: lastFocusedPackage
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastTextTarget = null
        }
    }

    override fun onInterrupt() {
        OverlayLog.w("AccessibilityService onInterrupt")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        unbindImeIfBound()
        if (instance === this) instance = null
        lastTextTarget = null
        OverlayLog.w("AccessibilityService unbound")
        onConnectionChanged?.invoke(false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        unbindImeIfBound()
        if (instance === this) instance = null
        lastTextTarget = null
        onConnectionChanged?.invoke(false)
        super.onDestroy()
    }

    /**
     * Снимок видимых элементов активного окна для текстового ИИ-агента
     * (внешние провайдеры и локальная модель). Только текст/описания и границы —
     * без самих узлов, поэтому ничего ресайклить снаружи не нужно.
     */
    fun snapshotVisibleElements(limit: Int = 80): List<com.skyphone.overlay.ai.UiElementSnapshot> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = ArrayList<com.skyphone.overlay.ai.UiElementSnapshot>()
        fun walk(node: AccessibilityNodeInfo) {
            if (out.size >= limit) return
            // Поля ввода пароля в снимок дерева не попадают: ни текстом,
            // ни описанием. Модель видит только пометку, что поле есть.
            if (node.isPassword) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (!rect.isEmpty && node.isVisibleToUser) {
                    out.add(
                        com.skyphone.overlay.ai.UiElementSnapshot(
                            text = "",
                            contentDesc = "поле пароля",
                            clickable = node.isClickable,
                            bounds = ScreenBounds(rect.left, rect.top, rect.right, rect.bottom),
                        )
                    )
                }
                return
            }
            if (node.isVisibleToUser) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val hint = if (android.os.Build.VERSION.SDK_INT >= 28) node.hintText?.toString()?.trim().orEmpty() else ""
                if (!rect.isEmpty && (text.isNotEmpty() || desc.isNotEmpty() || node.isEditable || hint.isNotEmpty())) {
                    out.add(
                        com.skyphone.overlay.ai.UiElementSnapshot(
                            text = text,
                            contentDesc = desc,
                            clickable = node.isClickable,
                            bounds = ScreenBounds(rect.left, rect.top, rect.right, rect.bottom),
                            editable = node.isEditable,
                            hintText = hint,
                        )
                    )
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try {
                    walk(child)
                } finally {
                    recycle(child)
                }
            }
        }
        try {
            walk(root)
        } catch (t: Throwable) {
            OverlayLog.w("snapshotVisibleElements failed: ${t.message}")
        } finally {
            recycle(root)
        }
        return out
    }

    /**
     * Снимок экрана для текстового ИИ-агента (base64 PNG) или null, если
     * система снимок не отдала. Используется AccessibilityService.takeScreenshot
     * (API 30+, у проекта minSdk 33). Аппаратный буфер копируется в программный
     * Bitmap, уменьшенный движком агента при кодировании.
     */
    suspend fun capturePngBase64(): String? = withContext(kotlinx.coroutines.Dispatchers.Default) {
        // Без CAPABILITY_CAN_TAKE_SCREENSHOT takeScreenshot заведомо откажет
        // («Services don't have the capability...» ×66 в логах 21:10): не дёргаем
        // систему впустую и не спамим одинаковыми ошибками в лог.
        val canShot = runCatching {
            (serviceInfo?.capabilities ?: 0) and android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT != 0
        }.getOrDefault(false)
        if (!canShot) {
            if (!screenshotFailLogged) {
                screenshotFailLogged = true
                OverlayLog.w("capturePngBase64: снимок недоступен — у службы нет CAPABILITY_CAN_TAKE_SCREENSHOT (дальше без повторов в логе)")
                com.skyphone.overlay.AppLog.w(com.skyphone.overlay.AppLog.TAG_EXEC, "Снимок экрана недоступен: нет CAPABILITY_CAN_TAKE_SCREENSHOT, агент работает по текстовому списку")
            }
            return@withContext null
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val hardware: Bitmap = withTimeoutOrNull(4_000L) {
                suspendCancellableCoroutine { cont ->
                    try {
                        takeScreenshot(
                            Display.DEFAULT_DISPLAY,
                            executor,
                            object : AccessibilityService.TakeScreenshotCallback {
                                override fun onSuccess(screenshot: ScreenshotResult) {
                                    if (cont.isActive) cont.resume(screenshot)
                                }
                                override fun onFailure(errorCode: Int) {
                                    if (cont.isActive) cont.resumeWith(Result.failure(IllegalStateException("takeScreenshot failed: $errorCode")))
                                }
                            },
                        )
                    } catch (e: Exception) {
                        if (cont.isActive) cont.resumeWith(Result.failure(e))
                    }
                }
            }?.let { result ->
                val buffer = result.hardwareBuffer
                val bmp = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                buffer.close()
                bmp
            } ?: return@withContext null
            try {
                com.skyphone.overlay.ai.PhoneAgentEngine.bitmapToBase64Png(hardware)
            } finally {
                hardware.recycle()
            }
        } catch (t: Throwable) {
            if (!screenshotFailLogged) {
                screenshotFailLogged = true
                OverlayLog.w("capturePngBase64 failed: ${t.message}")
                com.skyphone.overlay.AppLog.w(com.skyphone.overlay.AppLog.TAG_EXEC, "Снимок экрана не удался: ${t.message} (дальше без повторов в логе)")
            }
            null
        } finally {
            executor.shutdownNow()
        }
    }

    override suspend fun tap(x: Float, y: Float, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchStrokes(listOf(stroke), "tap(${x.toInt()},${y.toInt()},${durationMs}ms)")
    }

    override suspend fun tapText(query: String, avoid: ScreenBounds?): String {
        if (query.isBlank()) return InputStatus.ELEMENT_NOT_FOUND
        val root = rootInActiveWindow ?: return InputStatus.NO_INPUT_TARGET
        val collected = ArrayList<Pair<UiCandidate, AccessibilityNodeInfo>>()
        try {
            collectCandidates(root, collected)
            val best = selectCandidate(collected.map { it.first }, query) ?: return InputStatus.ELEMENT_NOT_FOUND
            val node = collected.first { it.first === best }.second
            val cx = (best.bounds.left + best.bounds.right) / 2f
            val cy = (best.bounds.top + best.bounds.bottom) / 2f
            if (avoid?.contains(cx, cy) == true) return InputStatus.IGNORED_OVERLAY
            if (clickNodeOrAncestor(node)) return InputStatus.NODE_ACTION_CLICK
            return if (tap(cx, cy, 60L)) InputStatus.NODE_BOUNDS_TAP else InputStatus.UNHANDLED
        } finally {
            for ((_, node) in collected) recycle(node)
        }
    }

    private fun collectCandidates(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<UiCandidate, AccessibilityNodeInfo>>,
    ) {
        if (!node.isVisibleToUser) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val viewId = node.viewIdResourceName?.trim().orEmpty()
        if (!rect.isEmpty && (node.isClickable || text.isNotEmpty() || desc.isNotEmpty() || viewId.isNotEmpty())) {
            val candidate = UiCandidate(
                text = text,
                contentDesc = desc,
                viewId = viewId,
                clickable = node.isClickable,
                enabled = node.isEnabled,
                bounds = ScreenBounds(rect.left, rect.top, rect.right, rect.bottom),
            )
            @Suppress("DEPRECATION")
            out.add(candidate to AccessibilityNodeInfo.obtain(node))
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collectCandidates(child, out)
            } finally {
                recycle(child)
            }
        }
    }

    private fun clickNodeOrAncestor(start: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = start
        var owned = false
        try {
            while (current != null) {
                if (current.isClickable && current.isEnabled && current.isVisibleToUser &&
                    runCatching { current.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                ) {
                    return true
                }
                val parent = current.parent
                if (owned) recycle(current)
                current = parent
                owned = true
            }
            return false
        } finally {
            if (owned && current != null) recycle(current)
        }
    }

    override fun keyboardTop(): Float? = runCatching {
        inputMethodTop(windows.orEmpty().map { window ->
            val rect = Rect()
            window.getBoundsInScreen(rect)
            WindowRect(window.type, rect.top, rect.bottom)
        })
    }.getOrNull()

    override suspend fun swipe(points: List<Pair<Float, Float>>, durationMs: Long): Boolean {
        if (points.isEmpty()) return false
        val path = Path().apply {
            moveTo(points.first().first, points.first().second)
            for (i in 1 until points.size) lineTo(points[i].first, points[i].second)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchStrokes(listOf(stroke), "swipe(pts=${points.size},${durationMs}ms)")
    }

    // Accessibility paths run at constant velocity. Continue the same finger
    // at the endpoint so Android sees a stationary release instead of a fling.
    override suspend fun scroll(points: List<Pair<Float, Float>>, durationMs: Long): Boolean {
        if (points.size < 2) return false
        val path = Path().apply {
            moveTo(points.first().first, points.first().second)
            for (i in 1 until points.size) lineTo(points[i].first, points[i].second)
        }
        val move = GestureDescription.StrokeDescription(path, 0L, durationMs, true)
        val end = points.last()
        val rest = Path().apply { moveTo(end.first, end.second) }
        val up = move.continueStroke(rest, 0L, 85L, false)
        return completeScrollStroke(
            durationMs,
            move = { dispatchStrokes(listOf(move), "scroll.move") },
            release = { dispatchStrokes(listOf(up), "scroll.release") },
        )
    }

    override suspend fun pinch(cx: Float, cy: Float, startHalfSpan: Float, endHalfSpan: Float, durationMs: Long): Boolean {
        val steps = 10
        val p1 = Path()
        val p2 = Path()
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val span = startHalfSpan + (endHalfSpan - startHalfSpan) * t
            val x1 = cx - span
            val x2 = cx + span
            if (i == 0) {
                p1.moveTo(x1, cy)
                p2.moveTo(x2, cy)
            } else {
                p1.lineTo(x1, cy)
                p2.lineTo(x2, cy)
            }
        }
        val s1 = GestureDescription.StrokeDescription(p1, 0L, durationMs)
        val s2 = GestureDescription.StrokeDescription(p2, 0L, durationMs)
        return dispatchStrokes(listOf(s1, s2), "pinch(span=${startHalfSpan.toInt()}->${endHalfSpan.toInt()})")
    }

    suspend fun continuousStrokeTest(x: Float, y: Float): Boolean {
        val p1 = Path().apply {
            moveTo(x, y)
            lineTo(x + 40f, y - 160f)
        }
        val first = GestureDescription.StrokeDescription(p1, 0L, 160L, true)
        val ok1 = dispatchStrokes(listOf(first), "continueStroke.part1")
        if (!ok1) return false
        val p2 = Path().apply {
            moveTo(x + 40f, y - 160f)
            lineTo(x + 120f, y - 320f)
        }
        val second = first.continueStroke(p2, 0L, 160L, false)
        return dispatchStrokes(listOf(second), "continueStroke.part2")
    }

    private suspend fun dispatchStrokes(strokes: List<GestureDescription.StrokeDescription>, label: String): Boolean {
        val builder = GestureDescription.Builder()
        for (s in strokes) builder.addStroke(s)
        val gesture = builder.build()
        val t0 = SystemClock.elapsedRealtime()
        val ok = suspendCancellableCoroutine { cont ->
            val accepted = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                mainHandler,
            )
            if (!accepted && cont.isActive) {
                cont.resume(false)
            }
        }
        val elapsed = SystemClock.elapsedRealtime() - t0
        OverlayLog.i("dispatchGesture $label -> completed=$ok in ${elapsed}ms")
        return ok
    }

    override suspend fun globalBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    override suspend fun globalHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    override suspend fun globalRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    override suspend fun globalNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    override suspend fun typeText(text: String): String {
        if (text.isEmpty()) return InputStatus.EMPTY
        ensureImeBound()
        runCatching {
            val ic = inputMethod?.currentInputConnection
            if (ic != null) {
                ic.commitText(text, 1, null)
                lastTextTarget = null
                return InputStatus.IME_COMMIT_TEXT
            }
        }.onFailure {
            OverlayLog.w("commitText failed")
        }

        val focused = findEditableFocus(rootInActiveWindow)
        if (focused != null) {
            val ok = setNodeText(focused, text)
            if (ok) rememberTextTarget(focused)
            recycle(focused)
            if (ok) return InputStatus.ACTION_SET_TEXT
        }

        val target = focusedOrEditable(rootInActiveWindow)
        if (target != null) {
            val pasted = runCatching {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("skyphone", text))
                target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }.onFailure {
                OverlayLog.w("clipboard paste failed")
            }.getOrDefault(false)
            if (pasted) rememberTextTarget(target)
            recycle(target)
            if (pasted) return InputStatus.CLIPBOARD_PASTE
        }
        return InputStatus.NO_INPUT_TARGET
    }

    override suspend fun pressEnter(): String {
        ensureImeBound()
        val im = runCatching { inputMethod }.getOrNull()
        val ic = runCatching { im?.currentInputConnection }.getOrNull()
        val options = runCatching { im?.currentInputEditorInfo?.imeOptions ?: 0 }.getOrDefault(0)
        return dispatchEnter(
            hasImeConnection = ic != null,
            imeAction = options and EditorInfo.IME_MASK_ACTION,
            imeNoEnterAction = (options and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0,
            performImeAction = { action ->
                runCatching { ic?.performEditorAction(action); true }.getOrDefault(false)
            },
            sendImeEnter = { sendImeKey(ic, KeyEvent.KEYCODE_ENTER) },
            findNodeTarget = { withKeyTarget(::nodeEnterTarget) },
        ).also { status ->
            if (status != InputStatus.NO_INPUT_TARGET && status != InputStatus.UNHANDLED) {
                lastTextTarget = null
            }
        }
    }

    override suspend fun pressKeyCode(keyCode: Int): Boolean {
        ensureImeBound()
        return sendImeKey(inputMethod?.currentInputConnection, keyCode)
    }

    override suspend fun backspace(): String {
        ensureImeBound()
        val ic = inputMethod?.currentInputConnection
        if (ic != null) {
            if (runCatching { ic.deleteSurroundingText(1, 0); true }.getOrDefault(false)) {
                return InputStatus.IME_DELETE
            }
            if (sendImeKey(ic, KeyEvent.KEYCODE_DEL)) return InputStatus.IME_KEYEVENT
        }
        return withKeyTarget { node ->
            if (node.isPassword) return@withKeyTarget InputStatus.UNHANDLED
            val current = node.text?.toString().orEmpty()
            if (current.isEmpty()) return@withKeyTarget InputStatus.NODE_EMPTY
            if (setNodeText(node, dropLastCodePoint(current))) InputStatus.NODE_SET_TEXT else InputStatus.UNHANDLED
        } ?: if (ic != null) InputStatus.UNHANDLED else InputStatus.NO_INPUT_TARGET
    }

    override suspend fun performHotkey(chord: String): String {
        ensureImeBound()
        val ic = runCatching { inputMethod?.currentInputConnection }.getOrNull()
        val root = rootInActiveWindow
        val target = root?.let(::resolveKeyTarget)
        try {
            if (target != null && (!target.isEditable || !target.isEnabled || !target.isVisibleToUser || target.isPassword)) {
                return InputStatus.UNHANDLED
            }
            if (ic == null && target == null) return InputStatus.NO_INPUT_TARGET
            when (chord) {
                "ctrl+a" -> {
                    if (ic != null && runCatching { ic.performContextMenuAction(android.R.id.selectAll); true }.getOrDefault(false)) {
                        return InputStatus.IME_CONTEXT_MENU
                    }
                    if (target != null) {
                        val len = target.text?.length ?: 0
                        if (len > 0) {
                            val args = Bundle().apply {
                                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                            }
                            if (runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args) }.getOrDefault(false)) {
                                return InputStatus.NODE_CONTEXT_MENU
                            }
                        }
                    }
                    if (sendImeKeyWithMeta(ic, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)) return InputStatus.IME_KEYEVENT
                }
                "ctrl+c", "ctrl+x", "ctrl+v" -> {
                    val (menuId, nodeAction, keyCode) = when (chord) {
                        "ctrl+c" -> Triple(android.R.id.copy, AccessibilityNodeInfo.ACTION_COPY, KeyEvent.KEYCODE_C)
                        "ctrl+x" -> Triple(android.R.id.cut, AccessibilityNodeInfo.ACTION_CUT, KeyEvent.KEYCODE_X)
                        else -> Triple(android.R.id.paste, AccessibilityNodeInfo.ACTION_PASTE, KeyEvent.KEYCODE_V)
                    }
                    if (ic != null && runCatching { ic.performContextMenuAction(menuId); true }.getOrDefault(false)) {
                        return InputStatus.IME_CONTEXT_MENU
                    }
                    if (target != null && runCatching { target.performAction(nodeAction) }.getOrDefault(false)) {
                        return InputStatus.NODE_CONTEXT_MENU
                    }
                    if (sendImeKeyWithMeta(ic, keyCode, KeyEvent.META_CTRL_ON)) return InputStatus.IME_KEYEVENT
                }
                "ctrl+z", "ctrl+shift+z" -> {
                    val meta = KeyEvent.META_CTRL_ON or (if (chord == "ctrl+shift+z") KeyEvent.META_SHIFT_ON else 0)
                    if (sendImeKeyWithMeta(ic, KeyEvent.KEYCODE_Z, meta)) return InputStatus.IME_KEYEVENT
                }
            }
            return InputStatus.UNHANDLED
        } finally {
            if (target != null) recycle(target)
        }
    }

    private fun sendImeKey(ic: InputMethod.AccessibilityInputConnection?, keyCode: Int): Boolean {
        if (ic == null) return false
        return runCatching {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            true
        }.getOrDefault(false)
    }

    private fun sendImeKeyWithMeta(ic: InputMethod.AccessibilityInputConnection?, keyCode: Int, meta: Int): Boolean {
        if (ic == null) return false
        return runCatching {
            val now = SystemClock.uptimeMillis()
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta))
            true
        }.getOrDefault(false)
    }

    private fun setNodeText(node: AccessibilityNodeInfo, text: CharSequence): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }
            .getOrDefault(false)
    }

    private fun nodeEnterTarget(node: AccessibilityNodeInfo): NodeEnterTarget {
        val actions = node.actionList
        val hasImeEnter = actions.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id }
        val hasSetText = actions.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        return NodeEnterTarget(
            supportsImeEnter = hasImeEnter,
            isMultiLine = node.isMultiLine,
            isPassword = node.isPassword,
            performImeEnter = {
                runCatching { node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) }
                    .getOrDefault(false)
            },
            insertNewline = {
                hasSetText && setNodeText(node, node.text?.toString().orEmpty() + "\n")
            },
        )
    }

    private inline fun <T> withKeyTarget(block: (AccessibilityNodeInfo) -> T): T? {
        val root = rootInActiveWindow ?: return null
        val target = resolveKeyTarget(root) ?: return null
        return try {
            if (target.isEditable && target.isEnabled && target.isVisibleToUser) block(target) else null
        } finally {
            recycle(target)
        }
    }

    private fun resolveKeyTarget(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null) {
            if (focused.isEditable) return focused
            recycle(focused)
        }
        val recent = lastTextTarget ?: return null
        if (SystemClock.elapsedRealtime() - recent.atMs > RECENT_TEXT_TARGET_MS) return null
        if (recent.packageName != null && root.packageName?.toString() != recent.packageName) return null
        return findMatchingEditable(root, recent)
    }

    private fun rememberTextTarget(node: AccessibilityNodeInfo) {
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        lastTextTarget = TextTarget(
            packageName = node.packageName?.toString(),
            viewId = node.viewIdResourceName,
            bounds = ScreenBounds(rect.left, rect.top, rect.right, rect.bottom),
            atMs = SystemClock.elapsedRealtime(),
        )
    }

    private fun findMatchingEditable(node: AccessibilityNodeInfo, target: TextTarget): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val matches = if (target.viewId != null) {
                node.viewIdResourceName == target.viewId
            } else {
                abs(rect.left - target.bounds.left) <= 24 && abs(rect.top - target.bounds.top) <= 24 &&
                    abs(rect.right - target.bounds.right) <= 24 && abs(rect.bottom - target.bounds.bottom) <= 24
            }
            if (matches) {
                @Suppress("DEPRECATION")
                return AccessibilityNodeInfo.obtain(node)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findMatchingEditable(child, target)
            recycle(child)
            if (found != null) return found
        }
        return null
    }

    private fun findEditableFocus(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) return focused
        if (focused != null) recycle(focused)
        return findFirstEditable(root)
    }

    private fun focusedOrEditable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(root)
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) {
            @Suppress("DEPRECATION")
            return AccessibilityNodeInfo.obtain(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child)
            recycle(child)
            if (found != null) return found
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun recycle(node: AccessibilityNodeInfo) {
        node.recycle()
    }

    companion object {
        private const val RECENT_TEXT_TARGET_MS = 3_000L

        @Volatile
        var instance: SkyAccessibilityService? = null
            private set

        @Volatile
        var lastFocusedPackage: String? = null
            private set

        @Volatile
        var onConnectionChanged: ((Boolean) -> Unit)? = null

        internal fun containsComponent(enabledList: String?, expectedComponent: String, masterEnabled: Boolean): Boolean {
            if (!masterEnabled || enabledList.isNullOrEmpty()) return false
            return enabledList.split(':').any { it.equals(expectedComponent, ignoreCase = true) }
        }

        fun isEnabledInSettings(context: Context): Boolean {
            val resolver = context.contentResolver
            val master = Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            val expected = ComponentName(context, SkyAccessibilityService::class.java).flattenToString()
            return containsComponent(enabled, expected, master)
        }
    }
}
