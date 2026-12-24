package com.paranoik.minimal_wi_fi_over_radio

/**
 * Учётные данные пользователя, полученные из QR-кода административной панели сервера.
 *
 * QR-код содержит строку формата `user_id secret_key` (разделитель — пробел).
 * user_id занимает 4 бита в заголовке пакета (1..15, 0 зарезервирован протоколом).
 * secret_key — 64 HEX-символа (32 байта ключа ChaCha20-Poly1305).
 */
data class UserCredentials(
    val userId: Int,
    val secretKeyHex: String
) {
    companion object {
        const val KEY_SIZE_BYTES = 32
        const val KEY_HEX_LENGTH = KEY_SIZE_BYTES * 2

        private val HEX_REGEX = Regex("^[0-9a-fA-F]{$KEY_HEX_LENGTH}$")

        fun isValidKeyHex(value: String): Boolean = HEX_REGEX.matches(value)

        /**
         * Преобразует HEX-строку ключа в 32 байта.
         */
        fun decodeKeyHex(value: String): ByteArray {
            require(isValidKeyHex(value)) {
                "secret_key должен состоять из $KEY_HEX_LENGTH HEX-символов"
            }
            return ByteArray(KEY_SIZE_BYTES) { index ->
                value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }
    }

    init {
        require(userId in QrCredentialsParser.MIN_USER_ID..QrCredentialsParser.MAX_USER_ID) {
            "user_id должен быть в диапазоне ${QrCredentialsParser.MIN_USER_ID}..${QrCredentialsParser.MAX_USER_ID}"
        }
        require(isValidKeyHex(secretKeyHex)) {
            "secret_key должен состоять из $KEY_HEX_LENGTH HEX-символов"
        }
    }

    /**
     * Байты ключа для шифрования. Каждый вызов возвращает новую копию.
     */
    val secretKeyBytes: ByteArray
        get() = decodeKeyHex(secretKeyHex)

    /**
     * Не позволяем секретному ключу случайно попасть в лог или сообщение об ошибке
     * через автоматически сгенерированный data class toString().
     */
    override fun toString(): String =
        "UserCredentials(userId=$userId, secretKey=***)"
}

/**
 * Результат разбора содержимого QR-кода.
 */
sealed interface QrParseResult {
    data class Success(val credentials: UserCredentials) : QrParseResult
    data class Error(val message: String) : QrParseResult
}

/**
 * Парсер QR-кода вида `user_id secret_key`.
 *
 * Чистый Kotlin без Android-зависимостей, чтобы его можно было легко покрыть unit-тестами.
 */
object QrCredentialsParser {
    const val MIN_USER_ID = 1
    const val MAX_USER_ID = 15

    private val WHITESPACE_REGEX = Regex("\\s+")

    fun parse(raw: String): QrParseResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return QrParseResult.Error("QR-код пустой")
        }

        val parts = trimmed.split(WHITESPACE_REGEX)
        if (parts.size != 2) {
            return QrParseResult.Error("Неверный формат QR-кода. Ожидается: user_id secret_key")
        }

        val userId = parts[0].toIntOrNull()
            ?: return QrParseResult.Error("user_id в QR-коде должен быть числом")

        if (userId !in MIN_USER_ID..MAX_USER_ID) {
            return QrParseResult.Error("user_id должен быть от $MIN_USER_ID до $MAX_USER_ID")
        }

        val secretKeyHex = parts[1]
        if (secretKeyHex.isBlank()) {
            return QrParseResult.Error("В QR-коде отсутствует секретный ключ")
        }

        if (!UserCredentials.isValidKeyHex(secretKeyHex)) {
            return QrParseResult.Error(
                "secret_key должен состоять из ${UserCredentials.KEY_HEX_LENGTH} HEX-символов"
            )
        }

        // Приводим к нижнему регистру, чтобы одинаковый ключ хранился в одном виде
        return QrParseResult.Success(
            UserCredentials(userId, secretKeyHex.lowercase())
        )
    }
}
