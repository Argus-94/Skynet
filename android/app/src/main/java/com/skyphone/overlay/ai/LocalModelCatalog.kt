package com.skyphone.overlay.ai

/**
 * Каталог офлайн-моделей для скачивания из приложения (MediaPipe LLM Inference, .task).
 *
 * В каталог включены только модели, чьи прямые ссылки проверены живыми
 * (анонимный Range-GET с Hugging Face отвечает 206) и для которых известны
 * точный размер и SHA-256 из метаданных репозитория — загрузчик сверяет оба.
 *
 * НЕ включены (репозитории закрыты для анонимного скачивания, HTTP 401):
 * Gemma 2/3 (litert-community), Llama 3.2, Phi-2/Phi-3, Qwen2.5-3B.
 * Эти модели пользователь при желании может принести своим .task-файлом
 * через ручной выбор файла — он сохранён как есть.
 */
data class CatalogModel(
    val id: String,
    val titleRu: String,
    val descriptionRu: String,
    val fileName: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val sourceRu: String,
)

object LocalModelCatalog {
    val all: List<CatalogModel> = listOf(
        CatalogModel(
            id = "qwen2.5-0.5b-it-q8",
            titleRu = "Qwen2.5 0.5B Instruct (INT8)",
            descriptionRu = "Самая лёгкая модель каталога: быстро работает даже на слабых телефонах, понимает русский. Хорошо подходит для простых задач управления.",
            fileName = "Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            url = "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            sizeBytes = 546660344L,
            sha256 = "e608953f169aeb1bd7b9155fec2559825e08453fc209b84eda3a781ed0452fd2",
            sourceRu = "Hugging Face, litert-community/Qwen2.5-0.5B-Instruct",
        ),
        CatalogModel(
            id = "qwen2.5-1.5b-it-q8-seq128",
            titleRu = "Qwen2.5 1.5B Instruct (INT8)",
            descriptionRu = "Умнее 0.5B и всё ещё помещается на большинстве телефонов. Рекомендуется как баланс качества и размера.",
            fileName = "Qwen2.5-1.5B-Instruct_seq128_q8_ekv1280.task",
            url = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_seq128_q8_ekv1280.task",
            sizeBytes = 1567364648L,
            sha256 = "8771564e61c908c2199bcaa28b0ff9c5f55afb2ae73fbe263142a067113968df",
            sourceRu = "Hugging Face, litert-community/Qwen2.5-1.5B-Instruct",
        ),
        CatalogModel(
            id = "qwen2.5-1.5b-it-q8-multiprefill",
            titleRu = "Qwen2.5 1.5B Instruct (INT8, multi-prefill)",
            descriptionRu = "Тот же размер модели, но вариант с параллельной обработкой длинного ввода — быстрее на длинных экранах и списках элементов.",
            fileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            url = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
            sizeBytes = 1597913616L,
            sha256 = "8d867a7c93a6acf2892f08e0174e2f6f351ad256b7e3cfb6d6cd9c89794b42e0",
            sourceRu = "Hugging Face, litert-community/Qwen2.5-1.5B-Instruct",
        ),
    )

    fun byId(id: String?): CatalogModel? = all.firstOrNull { it.id == id }
}
