package com.paranoik.minimal_wi_fi_over_radio

import org.junit.Assert.*
import org.junit.Test

class MarkdownSanitizerTest {
    @Test
    fun markdownSanitizeImagesWithAlt() {
        val markdown = """
# Пример документа

Обычный текст до изображения.

![Кот на подоконнике](https://example.com/cat.png)

Изображение с заголовком: ![Горный пейзаж](images/mountains.jpg "Горы на рассвете")

А вот ссылка на страницу, не изображение: [Открыть сайт](https://example.com)

И текст, похожий на разметку, но без закрывающей скобки: ![Незавершённое изображение](images/broken.png

![Пустой alt](https://example.com/blank.png)
        """.trimIndent()
        val sanitized = MarkdownSanitizer.sanitize(markdown)
        assertEquals(3, sanitized.images.size)

        assertEquals("Кот на подоконнике", sanitized.images[0].alt)
        assertEquals("https://example.com/cat.png", sanitized.images[0].url)

        assertEquals("Горный пейзаж", sanitized.images[1].alt)
        assertEquals("images/mountains.jpg", sanitized.images[1].url)

        assertEquals("Пустой alt", sanitized.images[2].alt)
        assertEquals("https://example.com/blank.png", sanitized.images[2].url)
    }
}