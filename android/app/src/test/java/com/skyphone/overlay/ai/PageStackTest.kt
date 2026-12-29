package com.skyphone.overlay.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Системная кнопка/жест «назад» — всегда ровно один шаг назад (0.3.24):
 * стек страниц, диалог закрывается первым, корень не уходит в минус.
 *
 * 0.3.25: дыра прошлых тестов — они проверяли чистую функцию решения
 * ([backActionFor]), а на устройстве ломалась ДОСТАВКА события (голый
 * framework-колбэк без диспетчера). Поэтому здесь же — доставка через
 * настоящий [androidx.activity.OnBackPressedDispatcher]: включённый колбэк
 * получает ровно одно событие, выключенный пропускается в fallback.
 */
class PageStackTest {

    @Test fun `push previous only on real page change`() {
        val stack = PageStack()
        stack.pushPrevious("HOME", "SETTINGS", suppress = false)
        assertEquals("HOME", stack.peek())
        // Перерендер той же страницы стек не растит.
        stack.pushPrevious("SETTINGS", "SETTINGS", suppress = false)
        assertEquals(listOf("HOME"), stack.snapshot())
        // Возврат по «назад» (suppress) покинутую страницу не добавляет.
        stack.pushPrevious("SETTINGS", "HOME", suppress = true)
        assertEquals(listOf("HOME"), stack.snapshot())
        // Дубль подряд не добавляется.
        stack.pushPrevious("HOME", "SETTINGS", suppress = false)
        assertEquals(listOf("HOME"), stack.snapshot())
    }

    @Test fun `back pops exactly one step and never loops`() {
        val stack = PageStack()
        stack.pushPrevious("HOME", "SETTINGS", suppress = false)
        stack.pushPrevious("SETTINGS", "AI", suppress = false)
        stack.pushPrevious("AI", "LOG", suppress = false)
        assertEquals(listOf("HOME", "SETTINGS", "AI"), stack.snapshot())
        // Назад с LOG → AI: запись цели снимается, повторный «назад» идёт дальше.
        stack.removeTop("AI")
        assertEquals(listOf("HOME", "SETTINGS"), stack.snapshot())
        stack.removeTop("SETTINGS")
        assertEquals(listOf("HOME"), stack.snapshot())
        stack.removeTop("HOME")
        assertNull(stack.peek())
        // Корень стека пуст: removeTop не уходит в минус и не падает.
        stack.removeTop("HOME")
        assertTrue(stack.snapshot().isEmpty())
    }

    @Test fun `stack survives save and restore`() {
        val stack = PageStack()
        stack.pushPrevious("HOME", "TOOLS", suppress = false)
        stack.pushPrevious("TOOLS", "LOG", suppress = false)
        val saved = stack.snapshot()
        val restored = PageStack().apply { restore(saved) }
        assertEquals(listOf("HOME", "TOOLS"), restored.snapshot())
        assertEquals("TOOLS", restored.peek())
        restored.clear()
        assertNull(restored.peek())
    }

    @Test fun `dialog is dismissed first, page stays`() {
        // Открытый диалог: «назад» закрывает его, экран под ним не меняется —
        // даже на HOME/GUIDE и даже со стеком.
        assertEquals(
            BackAction.DismissDialog,
            backActionFor("AI", "SETTINGS", accountFromHome = false, onboarded = true, dialogOpen = true),
        )
        assertEquals(
            BackAction.DismissDialog,
            backActionFor("HOME", null, accountFromHome = false, onboarded = true, dialogOpen = true),
        )
    }

    @Test fun `back is exactly one step through every page`() {
        // LOG из Диагностики → TOOLS; из управления → предыдущий экран.
        assertEquals(
            BackAction.Navigate("TOOLS"),
            backActionFor("LOG", "TOOLS", accountFromHome = false, onboarded = true, dialogOpen = false),
        )
        assertEquals(
            BackAction.Navigate("SETTINGS"),
            backActionFor("AI", "SETTINGS", accountFromHome = false, onboarded = true, dialogOpen = false),
        )
        // Мастер из настроек → назад в настройки (шаг назад, не выход).
        assertEquals(
            BackAction.Navigate("SETTINGS"),
            backActionFor("ONBOARD", "SETTINGS", accountFromHome = false, onboarded = true, dialogOpen = false),
        )
        // Нет стека → прежнее правило экрана.
        assertEquals(
            BackAction.Show("SETTINGS"),
            backActionFor("LOG", null, accountFromHome = false, onboarded = true, dialogOpen = false),
        )
        assertEquals(
            BackAction.Show("HOME"),
            backActionFor("ONBOARD", null, accountFromHome = false, onboarded = false, dialogOpen = false),
        )
    }

    @Test fun `root and guide keep standard behaviour`() {
        // Настоящий корень: HOME без предыдущего экрана — стандартное
        // сворачивание приложения.
        assertEquals(
            BackAction.MoveTaskToBack,
            backActionFor("HOME", null, accountFromHome = false, onboarded = true, dialogOpen = false),
        )
        assertEquals(
            BackAction.FinishGuide,
            backActionFor("GUIDE", "HOME", accountFromHome = false, onboarded = true, dialogOpen = false),
        )
    }

    @Test fun `home with history steps back to previous screen`() {
        // Пришли на HOME кнопкой из SETTINGS: системный «назад» — ровно один
        // шаг назад в SETTINGS, а не сворачивание (требование владельца).
        assertEquals(
            BackAction.Navigate("SETTINGS"),
            backActionFor("HOME", "SETTINGS", accountFromHome = false, onboarded = true, dialogOpen = false),
        )
        assertEquals(
            BackAction.Navigate("ONBOARD"),
            backActionFor("HOME", "ONBOARD", accountFromHome = false, onboarded = false, dialogOpen = false),
        )
    }

    @Test fun `real dispatcher delivers exactly once to enabled callback`() {
        // Доставка, которой не хватало в 0.3.24: настоящий диспетчер AndroidX
        // зовёт включённый колбэк ровно один раз на событие (predictive и
        // классический пути внутри диспетчера сходятся в onBackPressed).
        val fallback = AtomicInteger(0)
        val dispatcher = androidx.activity.OnBackPressedDispatcher { fallback.incrementAndGet() }
        val handled = AtomicInteger(0)
        dispatcher.addCallback(object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { handled.incrementAndGet() }
        })
        dispatcher.onBackPressed()
        assertEquals(1, handled.get())
        assertEquals(0, fallback.get())
        // Событие predictive-жеста внутри диспетчера — тот же onBackPressed.
        dispatcher.onBackPressed()
        assertEquals(2, handled.get())
        assertEquals(0, fallback.get())
    }

    @Test fun `disabled callback falls through to fallback`() {
        val fallback = AtomicInteger(0)
        val dispatcher = androidx.activity.OnBackPressedDispatcher { fallback.incrementAndGet() }
        val handled = AtomicInteger(0)
        val callback = object : androidx.activity.OnBackPressedCallback(false) {
            override fun handleOnBackPressed() { handled.incrementAndGet() }
        }
        dispatcher.addCallback(callback)
        dispatcher.onBackPressed()
        assertEquals(0, handled.get())
        assertEquals(1, fallback.get())
        // Включили — событие доходит снова ровно один раз.
        callback.isEnabled = true
        dispatcher.onBackPressed()
        assertEquals(1, handled.get())
        assertEquals(1, fallback.get())
    }
}
