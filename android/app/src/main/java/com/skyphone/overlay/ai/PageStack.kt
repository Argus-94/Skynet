package com.skyphone.overlay.ai

/**
 * Чистый стек навигации приложения (0.3.24): предыдущие страницы в порядке
 * посещения. Системная кнопка/жест «назад» и экранная стрелка BACK в шапке
 * идут одним путём через [backActionFor]: всегда ровно один шаг назад по
 * этому стеку, а не по захардкоженным правилам текущего экрана.
 *
 * Стек — список имён страниц (строки, как в [backTargetFor]): его можно
 * сохранять в savedInstanceState и восстанавливать после пересоздания
 * активити, иначе «назад» после поворота/пересоздания уходил не туда.
 */
class PageStack {
    private val history = mutableListOf<String>()

    /** Верх стека (предыдущая страница) без мутации; null — стек пуст. */
    fun peek(): String? = history.lastOrNull()

    /**
     * Запомнить покидаемую страницу [from] при реальной смене экрана на [to].
     * Не добавляет: тот же экран (перерендер), переход по «назад»
     * ([suppress] — иначе стек зациклит возврат), дубль подряд.
     */
    fun pushPrevious(from: String, to: String, suppress: Boolean) {
        if (suppress || from == to) return
        if (history.lastOrNull() != from) history.add(from)
    }

    /** Снять все записи сверху, равные [target]: повторный «назад» не зациклится. */
    fun removeTop(target: String) {
        while (history.isNotEmpty() && history.last() == target) {
            history.removeAt(history.lastIndex)
        }
    }

    /** Снимок стека для savedInstanceState. */
    fun snapshot(): List<String> = history.toList()

    /** Восстановление стека после пересоздания активити. */
    fun restore(saved: List<String>) {
        history.clear()
        history.addAll(saved)
    }

    fun clear() = history.clear()
}

/** Что делает системный «назад» в текущем состоянии (чистое решение). */
sealed interface BackAction {
    /** Открыт диалог: назад закрывает сначала его, экран под ним остаётся. */
    data object DismissDialog : BackAction

    /** Шаг назад по стеку страниц: снять цель со стека и показать её. */
    data class Navigate(val target: String) : BackAction

    /** Стека нет: прежнее правило экрана (см. [backTargetFor]). */
    data class Show(val target: String) : BackAction

    /** Экран знакомства: завершить знакомство. */
    data object FinishGuide : BackAction

    /** Главный экран (корень стека): стандартное сворачивание приложения. */
    data object MoveTaskToBack : BackAction
}

/**
 * Единое решение для системного «назад» и экранной стрелки BACK.
 *
 * Порядок: открытый диалог закрывается первым (экран не меняется) →
 * GUIDE завершает знакомство → предыдущая страница из стека (ровно один шаг
 * назад, включая HOME с непустым стеком: пришёл на HOME из SETTINGS кнопкой —
 * «назад» возвращает в SETTINGS) → прежнее правило экрана из [backTargetFor] →
 * сворачивание только на настоящем корне (HOME без предыдущего экрана).
 */
fun backActionFor(
    current: String,
    previous: String?,
    accountFromHome: Boolean,
    onboarded: Boolean,
    dialogOpen: Boolean,
): BackAction {
    if (dialogOpen) return BackAction.DismissDialog
    if (current == "GUIDE") return BackAction.FinishGuide
    // HOME — корень приложения: предыдущий экран в стеке (например, пришли
    // на HOME кнопкой из SETTINGS/мастера) ведёт ровно один шаг назад туда;
    // сворачивание допустимо только когда предыдущего экрана нет.
    if (current == "HOME" && previous.isNullOrBlank()) return BackAction.MoveTaskToBack
    if (current == "HOME") {
        // backTargetFor для HOME возвращает null (корень без правила) — шаг
        // назад здесь это предыдущий экран из стека как есть.
        return BackAction.Navigate(previous!!)
    }
    val target = backTargetFor(current, previous, accountFromHome, onboarded)
        ?: return BackAction.MoveTaskToBack
    return if (!previous.isNullOrBlank() && previous != current) {
        BackAction.Navigate(target)
    } else {
        BackAction.Show(target)
    }
}
