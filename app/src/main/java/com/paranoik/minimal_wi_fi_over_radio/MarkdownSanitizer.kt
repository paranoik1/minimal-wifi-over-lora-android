package com.paranoik.minimal_wi_fi_over_radio

import android.util.Log


data class MarkdownImage(val alt: String, val url: String)


data class SanitizedMarkdown(
    val markdownText: String,
    val images: List<MarkdownImage>
)

object MarkdownSanitizer {
    private val imageMarkdownRegex = Regex("""!\[([^]]*)]\(([^)\s]+)(?:\s+"[^"]*")?\)""")

    fun sanitize(markdown: String): SanitizedMarkdown {
        val images = mutableListOf<MarkdownImage>()

        var counter = 0
        val sanitized = imageMarkdownRegex.replace(markdown) {
            val alt = it.groups[1]?.value
            val url = it.groups[2]?.value
            if (alt != null && url != null) {
                images.add(MarkdownImage(alt, url))
            } else {
                Log.i("s", "alt = $alt, url = $url, it = ${it.value}")
            }
            counter++

            "[ Изображение - ${alt ?: "#$counter"} ]"
        }

        return SanitizedMarkdown(sanitized, images)
    }
}