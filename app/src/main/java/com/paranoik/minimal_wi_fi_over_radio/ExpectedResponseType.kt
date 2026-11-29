package com.paranoik.minimal_wi_fi_over_radio

/**
 * Тип ожидаемого ответа от сервера.
 * От него зависит:
 * 1) Каким образом распаковывать сжатые чанки (для MARKDOWN используется обученный словарь Zstd,
 *    для TEXT — стандартный Zstd без словаря).
 * 2) Как UI будет отображать полученные данные (рендерить Markdown, показывать обычный текст или картинку).
 */
enum class ExpectedResponseType(val displayName: String) {
    TEXT("Текст"),
    MARKDOWN("Markdown (Веб-страница)"),
    IMAGE("Изображение");

    companion object {
        private val URL_REGEX = Regex("^https?://", RegexOption.IGNORE_CASE)

        /**
         * Определяет тип ожидаемого ответа по строке запроса (payload), которую ввел пользователь.
         * Логика полностью зеркалит проверки хендлеров на сервере (orange-pi-server: src/handlers/).
         */
        fun detectFromPayload(payload: String): ExpectedResponseType {
            val trimmed = payload.trim()
            return when {
                URL_REGEX.containsMatchIn(trimmed) -> MARKDOWN
                trimmed.startsWith("img=", ignoreCase = true) -> IMAGE
                else -> TEXT
            }
        }
    }
}
