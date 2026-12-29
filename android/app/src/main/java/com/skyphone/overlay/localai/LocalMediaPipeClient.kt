package com.skyphone.overlay.localai

import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.ai.ChatMessage
import com.skyphone.overlay.ai.LlmClient
import com.skyphone.overlay.ai.LlmException
import com.skyphone.overlay.ai.PromptBudget
import com.skyphone.overlay.ai.ReplyParser
import com.skyphone.overlay.ai.LlmReply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Офлайн-модель на устройстве через MediaPipe LLM Inference (tasks-genai).
 *
 * Модель пользователь кладёт сам (.task / .bin): файл выбирается в настройках
 * («ИИ и провайдеры» → «Локальная модель»), копируется во внутреннюю папку
 * приложения и открывается отсюда. Картинки локальная текстовая модель
 * не видит — ход с изображением превращается в текстовый с пометкой.
 *
 * Одна сессия = одна переписка: история собирается в единый промпт,
 * потому что у MediaPipe нет ролей system/user как в облачных API —
 * мы эмулируем их текстовыми маркерами, принятыми у Gemma/Phi.
 */
class LocalMediaPipeClient(
    private val modelPath: String?,
    private val systemPrompt: String,
    private val maxTokens: Int = 512,
) : LlmClient {
    override val presetId: String = "local_mediapipe"

    @Volatile private var inference: LlmInference? = null
    private val lock = Any()

    private fun ensureInference(): LlmInference {
        inference?.let { return it }
        val path = modelPath?.takeIf { it.isNotBlank() }
            ?: throw LlmException(
                "Локальная модель не выбрана. Откройте «Настройки → ИИ и провайдеры → Локальная модель» " +
                    "и выберите файл модели на устройстве."
            )
        val file = File(path)
        if (!file.exists()) {
            throw LlmException("Файл локальной модели не найден: ${file.name}. Выберите модель заново в настройках.")
        }
        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(path)
            .setMaxTokens(maxTokens)
            .build()
        val appContext = LocalAppContextHolder.context
            ?: throw LlmException("Внутренняя ошибка: не задан контекст приложения для локальной модели")
        return try {
            LlmInference.createFromOptions(appContext, options).also { inference = it }
        } catch (e: Exception) {
            OverlayLog.w("MediaPipe init failed: ${e.message}")
            throw LlmException(
                "Не удалось открыть локальную модель. Проверьте, что файл — модель MediaPipe (.task/.bin) " +
                    "и что на устройстве хватает памяти. (${e.message ?: e.javaClass.simpleName})",
                e,
            )
        }
    }

    override suspend fun chat(history: List<ChatMessage>): LlmReply = withContext(Dispatchers.Default) {
        val prompt = buildPrompt(history)
        val result = synchronized(lock) {
            val engine = ensureInference()
            val session = LlmInferenceSession.createFromOptions(
                engine,
                LlmInferenceSession.LlmInferenceSessionOptions.builder()
                    .setTemperature(0.2f)
                    .setTopK(40)
                    .build(),
            )
            try {
                session.addQueryChunk(prompt)
                session.generateResponse()
            } finally {
                session.close()
            }
        }
        if (result.isBlank()) throw LlmException("Локальная модель вернула пустой ответ")
        ReplyParser.parse(result)
    }

    fun close() {
        synchronized(lock) {
            runCatching { inference?.close() }
            inference = null
        }
    }

    private fun buildPrompt(history: List<ChatMessage>): String {
        // D2 аудита B: локальная модель раньше получала всю историю без
        // потолка — длинный сценарий переполнял контекст/память. Тот же
        // бюджет, что у облачных (24000), плюс картинки превратятся ниже в
        // текстовую пометку (текстовая модель их не видит).
        val compact = PromptBudget.compactHistory(history, PromptBudget.DEFAULT_MAX_PROMPT_CHARS).first
        val sb = StringBuilder()
        for (m in compact) {
            when (m.role) {
                "system" -> sb.append(m.content.ifBlank { systemPrompt }).append("\n\n")
                "assistant" -> sb.append("Ответ:\n").append(m.content).append("\n\n")
                else -> {
                    sb.append("Задание:\n").append(m.content)
                    if (!m.imageBase64Png.isNullOrBlank()) {
                        sb.append("\n(к этому сообщению прилагался снимок экрана; текстовая модель его не видит — опирайся на список элементов ниже)")
                    }
                    sb.append("\n\n")
                }
            }
        }
        sb.append("Ответ:\n")
        return sb.toString()
    }

    companion object {
        /** Контекст приложения для MediaPipe; выставляется из UI-слоя при выборе модели. */
        object LocalAppContextHolder {
            @Volatile var context: Context? = null
        }
    }
}
