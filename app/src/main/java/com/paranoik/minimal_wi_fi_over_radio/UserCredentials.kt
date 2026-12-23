package com.paranoik.minimal_wi_fi_over_radio

/**
 * Учётные данные пользователя, полученные из QR-кода административной панели сервера.
 *
 * QR-код содержит строку формата `user_id secret_key` (разделитель — пробел).
 * user_id занимает 4 бита в заголовке пакета (1..15, 0 зарезервирован протоколом),
 * secret_key пока только хранится на устройстве и будет использоваться для шифрования payload.
 */
data class UserCredentials(
    val userId: Int,
    val secretKeyHex: String
) {
    init {
        require(userId in QrCredentialsParser.MIN_USER_ID..QrCredentialsParser.MAX_USER_ID) {
            "user_id должен быть в диапазоне ${QrCredentialsParser.MIN_USER_ID}..${QrCredentialsParser.MAX_USER_ID}"
        }
        require(secretKeyHex.isNotBlank()) {
            "secret_key не должен быть пустым"
        }
    }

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

        val secretKey = parts[1]
        if (secretKey.isBlank()) {
            return QrParseResult.Error("В QR-коде отсутствует секретный ключ")
        }

        return QrParseResult.Success(UserCredentials(userId, secretKey))
    }
}
