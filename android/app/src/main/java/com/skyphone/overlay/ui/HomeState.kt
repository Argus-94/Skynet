package com.skyphone.overlay.ui

import com.skyphone.overlay.net.Credentials
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Account { MISSING, EXPIRED, READY }

enum class SessionStatus(val label: String) {
    DISCONNECTED("Не подключено"), CONNECTING("Подключение"), CONNECTED("Слушает"),
    EXECUTING("Выполняется"), ERROR("Прервано"),
}

enum class Step(val title: String, val action: String) {
    ACCOUNT("Войдите в аккаунт", "Войти через ChatGPT"),
    EXPIRED("Вход истёк", "Войти через ChatGPT"),
    MIC("Разрешить использование микрофона", "Разрешить микрофон"),
    ACCESS("Включить помощника управления", "Выбрать способ управления"),
    READY("Готов к разговору", "Включить голосовое управление"),
    CONNECTING("Подключение…", "Отменить подключение"),
    LIVE("Можно говорить", "Остановить сеанс"),
    RUNNING("Выполняется", "Остановить сеанс"),
    MUTED("Микрофон выключен", "Остановить сеанс"),
    VOICE_PAUSED("Аудиоканал занят, голос приостановлен", "Остановить сеанс"),
    RETRY("Сеанс прерван", "Подключиться снова"),
    CANCELLED("Общий доступ отменён", "Открыть общий доступ к экрану снова"),
}

fun resolveAccount(
    creds: Credentials?,
    rejected: Boolean,
    nowSec: Long = System.currentTimeMillis() / 1000,
): Account = when {
    creds == null -> Account.MISSING
    rejected -> Account.EXPIRED
    !creds.isExpired(nowSec) -> Account.READY
    !creds.refreshToken.isNullOrBlank() -> Account.READY
    else -> Account.EXPIRED
}

fun displayPlan(planType: String?): String = when (planType?.trim()?.lowercase()) {
    null, "" -> "Неизвестный тариф"
    "promax", "pro_max", "pro-max" -> "ChatGPT Pro Max"
    "pro", "prolite" -> "ChatGPT Pro"
    "plus" -> "ChatGPT Plus"
    "free" -> "ChatGPT Free"
    "go" -> "ChatGPT Go"
    "team" -> "ChatGPT Team"
    "business" -> "ChatGPT Business"
    "enterprise" -> "ChatGPT Enterprise"
    "edu", "education" -> "ChatGPT Edu"
    else -> planType.trim()
}

fun formatAccountExpiry(
    creds: Credentials,
    nowSec: Long = System.currentTimeMillis() / 1000,
    locale: Locale = Locale.getDefault(),
): String {
    if (creds.expiresAt <= 0) return "Срок действия неизвестен"
    val formatted = SimpleDateFormat("yyyy-MM-dd HH:mm", locale).format(Date(creds.expiresAt * 1000))
    return when {
        !creds.isExpired(nowSec) -> formatted
        !creds.refreshToken.isNullOrBlank() -> "$formatted · автоматическое продление перед сеансом"
        else -> "$formatted · срок истёк"
    }
}

fun nextStep(status: SessionStatus, account: Account, microphone: Boolean, access: Boolean,
             muted: Boolean, cancelled: Boolean, voicePaused: Boolean = false): Step = when {
    status == SessionStatus.CONNECTING -> Step.CONNECTING
    status.active && voicePaused -> Step.VOICE_PAUSED
    status.active && muted -> Step.MUTED
    status == SessionStatus.EXECUTING -> Step.RUNNING
    status == SessionStatus.CONNECTED -> Step.LIVE
    account == Account.MISSING -> Step.ACCOUNT
    account == Account.EXPIRED -> Step.EXPIRED
    !microphone -> Step.MIC
    !access -> Step.ACCESS
    cancelled -> Step.CANCELLED
    status == SessionStatus.ERROR -> Step.RETRY
    else -> Step.READY
}

val SessionStatus.active get() = this == SessionStatus.CONNECTED ||
    this == SessionStatus.CONNECTING || this == SessionStatus.EXECUTING
