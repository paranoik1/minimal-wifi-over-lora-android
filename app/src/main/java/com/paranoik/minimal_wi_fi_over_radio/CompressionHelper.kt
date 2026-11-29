package com.paranoik.minimal_wi_fi_over_radio

import android.content.Context
import com.github.luben.zstd.ZstdInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Помощник для распаковки Zstd-сжатых данных от сервера.
 *
 * Поддерживает:
 * - Обычное сжатие без словаря (для ExpectedResponseType.TEXT)
 * - Сжатие с обученным словарем markdown_response_dict (для ExpectedResponseType.MARKDOWN)
 * - Пакеты, внутри которых сервер склеил несколько Zstd-фреймов подряд.
 */
class CompressionHelper(
    private val markdownDictBytes: ByteArray? = null
) {
    companion object {
        /**
         * Создает CompressionHelper, загружая словарь из ресурсов Android (res/raw/markdown_response_dict.dict).
         */
        fun fromContext(context: Context): CompressionHelper {
            val dictBytes = context.resources
                .openRawResource(R.raw.markdown_response_dict)
                .use { it.readBytes() }
            return CompressionHelper(dictBytes)
        }
    }

    /**
     * Распаковывает один или несколько склеенных Zstd-фреймов.
     *
     * @param compressedData сжатый массив байтов из Packet.payload
     * @param responseType ожидаемый тип ответа (определяет, нужен ли словарь)
     */
    fun decompress(
        compressedData: ByteArray,
        responseType: ExpectedResponseType = ExpectedResponseType.TEXT
    ): ByteArray {
        if (compressedData.isEmpty()) return byteArrayOf()

        ByteArrayInputStream(compressedData).use { byteIn ->
            ZstdInputStream(byteIn).use { zstdStream ->
                // Если ожидаем MARKDOWN и словарь загружен — применяем его для декомпрессии
                if (responseType == ExpectedResponseType.MARKDOWN && markdownDictBytes != null) {
                    zstdStream.setDict(markdownDictBytes)
                }

                ByteArrayOutputStream().use { output ->
                    zstdStream.copyTo(output)
                    return output.toByteArray()
                }
            }
        }
    }
}
