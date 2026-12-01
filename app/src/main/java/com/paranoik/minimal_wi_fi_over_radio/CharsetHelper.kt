package com.paranoik.minimal_wi_fi_over_radio

import java.nio.ByteBuffer
import java.nio.charset.Charset
import org.apache.commons.text.StringEscapeUtils

class CharsetHelper {
    companion object {
        private val charset: Charset = Charset.forName("windows-1251")

        private fun xmlCharRefReplaceCP1251(string: String): String {
            val encoder = charset.newEncoder()
            return buildString {
                for (char in string) {
                    if (encoder.canEncode(char)) {
                        append(char)
                    } else {
                        append("&#${char.code};")
                    }
                }
            }
        }

        fun encode(textPayload: String): ByteArray {
            val escaped = xmlCharRefReplaceCP1251(textPayload)
            val byteBuffer = charset.encode(escaped)
            val bytes = ByteArray(byteBuffer.remaining())
            byteBuffer.get(bytes)
            return bytes
        }

        fun decode(payload: ByteArray): String {
            val buf = ByteBuffer.wrap(payload)
            val text = charset.decode(buf).toString()

            return StringEscapeUtils.unescapeHtml4(text)
        }
    }
}