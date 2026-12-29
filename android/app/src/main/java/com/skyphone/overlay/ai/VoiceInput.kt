package com.skyphone.overlay.ai

import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Голосовой ввод для всех провайдеров: микрофон → распознавание речи (ru-RU) →
 * текст задачи → тот же агент-цикл выбранного провайдера → TTS-ответ.
 *
 * Голосовая Skydive-сессия ChatGPT остаётся отдельным realtime-режимом; здесь
 * обычный запрос-ответ, поэтому голос работает и с Manus (Cue), и с любым
 * облачным провайдером по ключу, и с локальной офлайн-моделью.
 */
object VoiceInput {

    const val LANGUAGE_RU = "ru-RU"

    /** Ошибка 13: язык поддерживается, но модель недоступна сейчас (не скачана). */
    const val ERROR_LANGUAGE_UNAVAILABLE_CODE = 13

    /**
     * Вариант запуска распознавания (каскад при ошибке 13, см. [RecognitionCascade]).
     * [preferOffline] — выставлен ли EXTRA_PREFER_OFFLINE в intent;
     * [onDevice] — создавать ли recognizer через createOnDeviceSpeechRecognizer.
     */
    data class RecognitionVariant(val preferOffline: Boolean, val onDevice: Boolean) {
        val labelRu: String
            get() = when {
                onDevice -> "on-device recognizer"
                preferOffline -> "обычный recognizer, EXTRA_PREFER_OFFLINE=true"
                else -> "обычный recognizer, без EXTRA_PREFER_OFFLINE"
            }
    }

    /**
     * Каскад попыток при ошибках, из которых следующий вариант часто выходит
     * рабочим: 13 (ERROR_LANGUAGE_UNAVAILABLE: язык ru-RU поддерживается, но
     * его модель сейчас недоступна — часто не скачана офлайн-модель при
     * EXTRA_PREFER_OFFLINE=true) и сетевые коды 1/2/8 (по логу устройства
     * 0.3.9 сетевой вариант №2 стабильно отдавал код 2 после
     * onReadyForSpeech, а вариант №3 ни разу не пробовался):
     * 1) текущие параметры (офлайн по возможности);
     * 2) без EXTRA_PREFER_OFFLINE (сетевой recognizer);
     * 3) on-device recognizer, если доступен.
     * Успешный вариант «липкий»: onReadyForSpeech каскад НЕ сбрасывает,
     * onResults его тоже НЕ сбрасывает (следующий запуск — с того же
     * рабочего варианта, см. [indexAfterSuccess]); сброс к №1 — только
     * при явном стоп/старт цикла (см. VoiceController.stop).
     * После исчерпания каскада дальнейшие ошибки цикл останавливают
     * (см. VoiceLoop.MAX_CONSECUTIVE_SAME_ERRORS / MAX_CONSECUTIVE_FAILURES).
     */
    object RecognitionCascade {
        val variants: List<RecognitionVariant> = listOf(
            RecognitionVariant(preferOffline = true, onDevice = false),
            RecognitionVariant(preferOffline = false, onDevice = false),
            RecognitionVariant(preferOffline = false, onDevice = true),
        )

        /** Следующий вариант после ошибки [errorCode] на варианте [index], или null. */
        fun nextAfterError(index: Int, errorCode: Int): RecognitionVariant? {
            val advancesCascade = errorCode == ERROR_LANGUAGE_UNAVAILABLE_CODE ||
                errorCode == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                errorCode == SpeechRecognizer.ERROR_NETWORK ||
                errorCode == SpeechRecognizer.ERROR_SERVER
            if (!advancesCascade) return null
            return variants.getOrNull(index + 1)
        }

        /** Индекс варианта в каскаде (0, если не найден). */
        fun indexOf(variant: RecognitionVariant): Int = variants.indexOf(variant).coerceAtLeast(0)

        /**
         * Индекс варианта для следующего запуска после успешного распознавания
         * на варианте [currentIndex]: успешный вариант «липкий» — следующий
         * запуск стартует с него же, а НЕ с варианта №1. По логу устройства
         * 0.3.12 сброс на №1 после каждого onResults давал на этом телефоне
         * гарантированную ошибку 13 (~80 мс) и паузу 1200 мс перед каждым
         * рабочим слушанием (24 запуска №1, 23 ошибки 13 за сессию).
         * Сброс к варианту №1 — только при явном стоп/старт цикла (см. stop()).
         */
        fun indexAfterSuccess(currentIndex: Int): Int =
            currentIndex.coerceIn(variants.indices)
    }

    /** Состояния кнопки микрофона на странице текстового управления. */
    enum class MicState {
        /** Микрофон свободен, можно нажать. */
        READY,

        /** Нет разрешения RECORD_AUDIO — кнопка показывает подсказку. */
        NO_PERMISSION,

        /** Распознавание недоступно на устройстве / произошла ошибка. */
        UNAVAILABLE,

        /** Слушаем: «Слушаю… скажите команду». */
        LISTENING,

        /** Идёт шаг агента — микрофон не активен. */
        BUSY,
    }

    /**
     * Длительности конца фразы для коротких русских голосовых команд (мс).
     * Без этих extras система использует свои дефолты, и короткая команда
     * ждёт лишнюю тишину после последнего слова (по логу 0.3.12 сессии
     * распознавания длились медианно ~4,2 с при коротких фразах владельца).
     * Значения подобраны под короткие команды («открой настройки»):
     * не режут на полуслове, но и не держат микрофон секундами после фразы.
     * Часть recognizer-сервисов эти extras игнорирует — тогда действуют
     * их дефолты; значения в любом случае фиксируются здесь и в логе запуска.
     */
    const val POSSIBLY_COMPLETE_SILENCE_MS = 700L
    const val COMPLETE_SILENCE_MS = 1200L

    /**
     * Intent распознавания: русский язык, свободная форма речи.
     * [preferOffline] выставляется только в первом варианте каскада:
     * на устройствах без скачанной офлайн-модели ru-RU EXTRA_PREFER_OFFLINE=true
     * даёт ошибку 13 (ERROR_LANGUAGE_UNAVAILABLE) на каждой попытке.
     */
    fun buildRecognitionIntent(preferOffline: Boolean = true): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE_RU)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, LANGUAGE_RU)
            if (preferOffline) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Скажите команду по-русски")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Конец фразы под короткие команды: раньше короткая фраза ждала
            // системную тишину конца фразы лишние секунды.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, POSSIBLY_COMPLETE_SILENCE_MS)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, COMPLETE_SILENCE_MS)
        }

    /** Лучший результат распознавания → текст задачи (или пусто). */
    fun bestResultText(results: ArrayList<String>?): String =
        results?.firstOrNull()?.trim().orEmpty()

    /** Текст задачи после голосового ввода: распознанный текст вставляется в поле. */
    fun taskTextFromVoice(currentFieldText: String, recognized: String): String {
        val clean = recognized.trim()
        if (clean.isEmpty()) return currentFieldText
        val existing = currentFieldText.trim()
        return if (existing.isEmpty()) clean else "$existing $clean"
    }

    /**
     * Человеческое русское объяснение ошибки распознавания.
     * Код 13 (ERROR_LANGUAGE_UNAVAILABLE, API 31+): запрошенный язык
     * поддерживается, но сейчас недоступен (например, не скачана модель).
     */
    fun errorMessageRu(errorCode: Int): String = when (errorCode) {
        ERROR_LANGUAGE_UNAVAILABLE_CODE ->
            "Язык ru-RU поддерживается, но его модель распознавания сейчас недоступна на этом телефоне (ошибка 13). Попробуем другой способ распознавания."
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        SpeechRecognizer.ERROR_NETWORK -> "Нет сети для распознавания. Проверьте интернет и нажмите кнопку голоса ещё раз."
        SpeechRecognizer.ERROR_AUDIO -> "Не удалось записать звук. Проверьте микрофон и разрешение."
        SpeechRecognizer.ERROR_SERVER -> "Сервис распознавания временно недоступен. Попробуйте ещё раз через несколько секунд."
        SpeechRecognizer.ERROR_CLIENT -> "Распознавание прервано. Попробуйте ещё раз."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Не расслышал команду. Нажмите микрофон и скажите ещё раз."
        SpeechRecognizer.ERROR_NO_MATCH -> "Не разобрал речь. Скажите команду ещё раз."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Распознавание занято. Подождите секунду и попробуйте ещё раз."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Нет разрешения на микрофон. Разрешите его в настройках приложения."
        else -> "Распознавание недоступно на этом устройстве. Скажите команду ещё раз после паузы."
    }

    /** Честный статус после серии одинаковых ошибок распознавания подряд. */
    fun repeatedErrorStatusRu(errorCode: Int): String =
        "Распознавание речи на этом телефоне недоступно (ошибка $errorCode). Проверьте интернет и разрешение микрофона, затем нажмите кнопку голоса ещё раз."

    /**
     * Текст для озвучки финального ответа агента: берём say-текст шага,
     * обрезаем до разумной длины. Пустой ответ озвучивать нечего.
     */
    fun speechTextForReply(replyText: String, maxChars: Int = 500): String {
        val clean = replyText.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return ""
        return if (clean.length <= maxChars) clean else clean.take(maxChars).trimEnd() + "…"
    }

    /** Распаковать результаты из Bundle/onResults в список строк. */
    fun resultsFromBundle(bundle: Bundle?): ArrayList<String>? =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
}
