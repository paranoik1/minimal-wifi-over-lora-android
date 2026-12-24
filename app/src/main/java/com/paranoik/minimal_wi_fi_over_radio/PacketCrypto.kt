package com.paranoik.minimal_wi_fi_over_radio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Направление пакета в nonce. Должно совпадать с серверным SecurityManager._get_nonce:
 * 0 — пакет от клиента на сервер, 1 — пакет от сервера клиенту.
 */
enum class PacketDirection(val code: Int) {
    CLIENT_TO_SERVER(0),
    SERVER_TO_CLIENT(1)
}

/**
 * Ошибка шифрования/расшифровки пакета на уровне протокола.
 */
class PacketCryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Привязка AEAD-шифрования к формату LoRa-пакета.
 *
 * Nonce и AAD вычисляются из заголовка пакета по тем же правилам, что на сервере:
 * - nonce (12 байт, Big-Endian): user_id, session_id, msg_type, direction,
 *   pkt_id, req_id, length_payload, flags, 0;
 * - AAD (9 байт): MAGIC + заголовок пакета до req_id включительно;
 * - length_payload в nonce и AAD — длина уже зашифрованного payload (открытый текст + тег).
 *
 * Ключ берётся через keyProvider при каждой операции, чтобы смена QR-кода
 * автоматически применялась без пересоздания менеджера сессий.
 */
class PacketCrypto(
    private val payloadCipher: PayloadCipher = ChaCha20Poly1305PayloadCipher(),
    private val keyProvider: () -> ByteArray?
) {
    companion object {
        const val NONCE_SIZE = 12

        /**
         * Собирает 12-байтовый nonce в точном соответствии с struct.pack(">BBBBHHBBH", ...).
         */
        fun buildNonce(
            userId: UInt,
            sessionId: UInt,
            msgType: MessageType,
            direction: PacketDirection,
            pktId: UInt,
            reqId: UInt,
            lengthPayload: Int,
            flags: UInt
        ): ByteArray {
            return ByteBuffer
                .allocate(NONCE_SIZE)
                .order(ByteOrder.BIG_ENDIAN)
                .put(userId.toByte())
                .put(sessionId.toByte())
                .put(msgType.code.toByte())
                .put(direction.code.toByte())
                .putShort(pktId.toShort())
                .putShort(reqId.toShort())
                .put(lengthPayload.toByte())
                .put(flags.toByte())
                .putShort(0)
                .array()
        }
    }

    /**
     * Шифрует payload пакета и возвращает новый Packet с ciphertext + тегом.
     * Исходный пакет не изменяется и может использоваться для повторной отправки.
     */
    fun seal(packet: Packet, direction: PacketDirection): Packet {
        val key = requireKey()
        val encryptedLength = packet.payload.size + payloadCipher.tagSize
        if (encryptedLength > PACKET_PAYLOAD_LENGTH) {
            throw PacketCryptoException(
                "Зашифрованный payload (${encryptedLength} байт) превышает $PACKET_PAYLOAD_LENGTH байт"
            )
        }

        val header = packet.headerBytes(lengthPayload = encryptedLength)
        val nonce = buildNonce(
            userId = packet.userId,
            sessionId = packet.sessionId,
            msgType = packet.msgType,
            direction = direction,
            pktId = packet.pktId,
            reqId = packet.reqId,
            lengthPayload = encryptedLength,
            flags = packet.flags
        )

        val encryptedPayload = try {
            payloadCipher.encrypt(
                key = key,
                nonce = nonce,
                plaintext = packet.payload,
                aad = header
            )
        } catch (e: Exception) {
            throw PacketCryptoException("Не удалось зашифровать payload пакета", e)
        }

        return Packet(
            userId = packet.userId,
            msgType = packet.msgType,
            sessionId = packet.sessionId,
            flags = packet.flags,
            pktId = packet.pktId,
            payload = encryptedPayload,
            reqId = packet.reqId
        )
    }

    /**
     * Проверяет тег и расшифровывает payload входящего пакета.
     * При ошибке выбрасывает PacketCryptoException — такой пакет нужно отбросить.
     */
    fun open(packet: Packet, direction: PacketDirection): Packet {
        val key = requireKey()
        if (packet.payload.size < payloadCipher.tagSize) {
            throw PacketCryptoException("Зашифрованный payload короче тега аутентификации")
        }

        val header = packet.headerBytes(lengthPayload = packet.payload.size)
        val nonce = buildNonce(
            userId = packet.userId,
            sessionId = packet.sessionId,
            msgType = packet.msgType,
            direction = direction,
            pktId = packet.pktId,
            reqId = packet.reqId,
            lengthPayload = packet.payload.size,
            flags = packet.flags
        )

        val plaintext = try {
            payloadCipher.decrypt(
                key = key,
                nonce = nonce,
                ciphertextWithTag = packet.payload,
                aad = header
            )
        } catch (e: PayloadDecryptionException) {
            throw PacketCryptoException("Пакет не прошёл проверку подлинности", e)
        } catch (e: Exception) {
            throw PacketCryptoException("Не удалось расшифровать payload пакета", e)
        }

        return Packet(
            userId = packet.userId,
            msgType = packet.msgType,
            sessionId = packet.sessionId,
            flags = packet.flags,
            pktId = packet.pktId,
            payload = plaintext,
            reqId = packet.reqId
        )
    }

    private fun requireKey(): ByteArray {
        return keyProvider()
            ?: throw PacketCryptoException("Нет ключа шифрования: не отсканирован QR-код пользователя")
    }
}
