package com.paranoik.minimal_wi_fi_over_radio

import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Абстракция алгоритма аутентифицированного шифрования payload.
 *
 * Не знает о формате LoRa-пакета: nonce и associated data (AAD) готовит вызывающий слой.
 * Реализация должна возвращать ciphertext с добавленным тегом аутентификации в конце.
 */
interface PayloadCipher {
    val tagSize: Int

    fun encrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray
    ): ByteArray

    fun decrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextWithTag: ByteArray,
        aad: ByteArray
    ): ByteArray
}

/**
 * Пакет не прошёл проверку тега аутентификации либо его нельзя расшифровать.
 * Текст исключения не должен содержать ключ, nonce и payload.
 */
class PayloadDecryptionException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Реализация на стандартном JCE ChaCha20-Poly1305 (доступен на Android API 28+).
 *
 * Тег (16 байт) JCE добавляет к ciphertext автоматически и проверяет при расшифровке.
 */
class ChaCha20Poly1305PayloadCipher : PayloadCipher {

    companion object {
        private const val TRANSFORMATION = "ChaCha20-Poly1305"
        private const val KEY_SIZE = 32
        private const val NONCE_SIZE = 12
    }

    override val tagSize: Int = AEAD_TAG_SIZE

    override fun encrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray
    ): ByteArray {
        validateKeyAndNonce(key, nonce)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "ChaCha20"),
            IvParameterSpec(nonce)
        )
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    override fun decrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextWithTag: ByteArray,
        aad: ByteArray
    ): ByteArray {
        validateKeyAndNonce(key, nonce)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "ChaCha20"),
            IvParameterSpec(nonce)
        )
        cipher.updateAAD(aad)
        return try {
            cipher.doFinal(ciphertextWithTag)
        } catch (e: AEADBadTagException) {
            throw PayloadDecryptionException("Пакет не прошёл проверку подлинности", e)
        } catch (e: Exception) {
            throw PayloadDecryptionException("Ошибка расшифровки пакета", e)
        }
    }

    private fun validateKeyAndNonce(key: ByteArray, nonce: ByteArray) {
        require(key.size == KEY_SIZE) {
            "Ключ ChaCha20-Poly1305 должен быть размером $KEY_SIZE байт"
        }
        require(nonce.size == NONCE_SIZE) {
            "Nonce ChaCha20-Poly1305 должен быть размером $NONCE_SIZE байт"
        }
    }
}
