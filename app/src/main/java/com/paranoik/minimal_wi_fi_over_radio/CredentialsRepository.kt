package com.paranoik.minimal_wi_fi_over_radio

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * Защищённое хранилище учётных данных пользователя (user_id + secret_key из QR-кода).
 *
 * Как устроено:
 * - AES-256-GCM ключ создаётся в Android Keystore и не может быть извлечён из устройства;
 * - в приватном SharedPreferences лежит только шифротекст (версия формата + IV + ciphertext);
 * - user_id и secret_key шифруются одной записью, чтобы их нельзя было подменить по отдельности;
 * - при повреждении данных или потере ключа Keystore запись очищается, и приложение снова
 *   просит отсканировать QR-код (отката к открытому тексту нет).
 */
class CredentialsRepository(context: Context) {

    companion object {
        private const val TAG = "CREDENTIALS_REPO"
        private const val PREFS_NAME = "lora_credentials_prefs"
        private const val KEY_BLOB = "credentials_blob"

        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "minimal_wi_fi_over_lora_credentials_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val BLOB_VERSION = 1

        private val AAD = "minimal_wi_fi_over_lora:credentials:v1".toByteArray(Charsets.UTF_8)

        // Максимально допустимый размер IV, чтобы не пытаться расшифровать явно мусорные данные
        private const val MAX_IV_SIZE = 32
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _credentials = MutableStateFlow(loadCredentials())
    val credentials: StateFlow<UserCredentials?> = _credentials.asStateFlow()

    /**
     * Шифрует и сохраняет учётные данные. Возвращает false, если сохранить не удалось
     * (например, Keystore недоступен). Секрет при этом не логируется.
     */
    @Synchronized
    fun save(credentials: UserCredentials): Boolean {
        return try {
            val plaintext = JSONObject()
                .put("user_id", credentials.userId)
                .put("secret_key", credentials.secretKeyHex)
                .toString()
                .toByteArray(Charsets.UTF_8)

            val blob = encrypt(plaintext)
            val committed = prefs.edit().putString(KEY_BLOB, blob).commit()
            if (!committed) {
                throw IllegalStateException("Не удалось записать данные в SharedPreferences")
            }
            _credentials.value = credentials
            true
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось сохранить учётные данные: ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * Удаляет сохранённые учётные данные (используется, например, при повреждении записи).
     */
    @Synchronized
    fun clear() {
        prefs.edit(commit = true) { remove(KEY_BLOB) }
        _credentials.value = null
    }

    private fun loadCredentials(): UserCredentials? {
        val blob = prefs.getString(KEY_BLOB, null) ?: return null
        return try {
            val plaintext = decrypt(blob)
            parsePlaintext(plaintext)
        } catch (e: Exception) {
            // Ключ мог быть потерян после восстановления из бэкапа или данные повреждены.
            // В этом случае безопаснее попросить пользователя отсканировать QR заново.
            Log.w(TAG, "Сохранённые учётные данные не расшифрованы: ${e.javaClass.simpleName}")
            prefs.edit(commit = true) { remove(KEY_BLOB) }
            null
        }
    }

    private fun parsePlaintext(plaintext: String): UserCredentials {
        val json = JSONObject(plaintext)
        val userId = json.optInt("user_id", -1)
        val secretKey = json.optString("secret_key", "")
        if (userId == -1 || secretKey.isBlank()) {
            throw IllegalArgumentException("Некорректное содержимое учётных данных")
        }
        return UserCredentials(userId, secretKey)
    }

    private fun encrypt(plaintext: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        cipher.updateAAD(AAD)

        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)

        val out = ByteArrayOutputStream()
        out.write(BLOB_VERSION)
        out.write(iv.size)
        out.write(iv)
        out.write(ciphertext)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun decrypt(blob: String): String {
        val bytes = Base64.decode(blob, Base64.NO_WRAP)
        if (bytes.size < 3) {
            throw IllegalArgumentException("Слишком короткая запись")
        }

        var offset = 0
        val version = bytes[offset++].toInt() and 0xFF
        if (version != BLOB_VERSION) {
            throw IllegalArgumentException("Неизвестная версия формата: $version")
        }

        val ivSize = bytes[offset++].toInt() and 0xFF
        if (ivSize !in 1..MAX_IV_SIZE || offset + ivSize >= bytes.size) {
            throw IllegalArgumentException("Некорректный размер IV")
        }

        val iv = bytes.copyOfRange(offset, offset + ivSize)
        offset += ivSize
        val ciphertext = bytes.copyOfRange(offset, bytes.size)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(AAD)
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        if (existing != null) {
            return existing
        }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return keyGenerator.generateKey()
    }
}
