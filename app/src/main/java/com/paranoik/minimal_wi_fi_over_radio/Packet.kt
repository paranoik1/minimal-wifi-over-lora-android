package com.paranoik.minimal_wi_fi_over_radio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.experimental.and


const val MAGIC_BYTE_FIRST = 0x55.toByte()
const val MAGIC_BYTE_SECOND = 0xAA.toByte()
const val MAX_PACKET_SIZE = 230
// MAGIC(2) + user/msg(1) + session/flags(1) + pkt_id(2) + length(1) + req_id(2)
const val METADATA_PACKET_SIZE = 9
const val BYTES_AFTER_PAYLOAD = 1
// Максимальный размер payload на проводе (включая тег ChaCha20-Poly1305)
const val PACKET_PAYLOAD_LENGTH = MAX_PACKET_SIZE - METADATA_PACKET_SIZE - BYTES_AFTER_PAYLOAD

// Размер тега аутентификации ChaCha20-Poly1305
const val AEAD_TAG_SIZE = 16
// Максимальный размер открытого текста: на проводе к нему добавляется тег
const val MAX_PLAINTEXT_PAYLOAD_SIZE = PACKET_PAYLOAD_LENGTH - AEAD_TAG_SIZE

const val USER_ID_BITS = 4
const val PACKET_ID_BITS = 2 * 8
const val REQ_ID_BITS = 2 * 8

typealias CRC = UByte


enum class PacketErrorCodes(val code: Int) {
    UNKNOWN_PAYLOAD_COMMAND(0),
    UNKNOWN_MSG_TYPE(1),
    FAILED_CALL_HANDLER_PAYLOAD(2)
}


// 4 бита — 4 флага
object PacketFlags {
    // Сжат ли payload
    const val FLAG_COMPRESSED = 0x01u

    // Требуется сжать весь итоговый payload
    const val FLAG_RESPONSE_NEEDED_FULL_PAYLOAD_COMPRESSED = 0x02u

    // Последний пакет сессии
    const val FLAG_FINAL_PACKET = 0x04u

    // Пакет содержит информацию о текущей сессии
    const val FLAG_SESSION_INFO = 0x08u
}


enum class MessageType(val code: Int) {
    // Типы сообщений от клиента
    MSG_REQUEST(0),

    // Тип сообщения, в котором клиент указывает, какие пакеты он ПОЛУЧИЛ
    // (клиент не знает об общем количестве пакетов)
    // Идентификаторы пакетов перечисляются в payload
    RECEIVED_PACKETS_REPORT(1),

    // Типы сообщений от сервера
    RESPONSE_SERVER(2),
    ERROR_RESPONSE(3),

    // Сервер получил MSG_REQUEST от пользователя и обрабатывает его
    ACK_SERVER(4),

    // Отправляется клиентом — завершить текущую сессию
    FINISH_SESSION(5);

    companion object {
        fun fromRaw(code: Int): MessageType {
            return MessageType.entries.first { it.code == code }
        }
    }
}


class Packet(
    val userId: UInt,
    val msgType: MessageType,
    val sessionId: UInt,
    val flags: UInt,
    val pktId: UInt,
    val payload: ByteArray,
    val reqId: UInt = 0u,
    var crc: CRC? = null
) {
    companion object {
        private const val CRC_POLY = 0x07

        fun fromBytes(packetRaw: ByteArray): Packet {
            require(packetRaw.size >= METADATA_PACKET_SIZE + BYTES_AFTER_PAYLOAD) {
                "Недостаточно данных для чтения метаданных и CRC"
            }

            val buffer: ByteBuffer = ByteBuffer
                .wrap(packetRaw)
                .order(ByteOrder.BIG_ENDIAN)

            buffer.getShort()

            val header = buffer.get().toUByte().toUInt()
            val sessionInfo = buffer.get().toUByte().toUInt()
            val pktId = buffer.getShort().toUShort().toUInt()
            val lengthPayload = buffer.get().toUByte().toInt()
            val reqId = buffer.getShort().toUShort().toUInt()

            require(buffer.remaining() >= lengthPayload + 1) {
                "Недостаточно данных для чтения payload и CRC"
            }

            val payload = ByteArray(lengthPayload)
            buffer.get(payload)
            val crc = buffer.get().toUByte()

            val userId = header shr 4
            val msgTypeRaw = (header and 0x0Fu).toInt()
            val sessionId = sessionInfo shr 4
            val flags = sessionInfo and 0x0Fu

            return Packet(
                userId = userId,
                msgType = MessageType.fromRaw(msgTypeRaw),
                sessionId = sessionId,
                flags = flags,
                pktId = pktId,
                payload = payload,
                reqId = reqId,
                crc = crc
            )
        }

        private fun crc8(data: ByteArray): CRC {
            var crc = 0x00

            for (byte in data) {
                crc = crc xor (byte and 0xFF.toByte()).toInt()

                repeat(8) {
                    crc = if ((crc and 0x80) != 0) {
                        (crc shl 1) xor CRC_POLY
                    } else {
                        crc shl 1
                    }

                    crc = crc and 0xFF
                }
            }

            return crc.toUByte()
        }

        private fun sha256(data: ByteArray): ByteArray {
            return MessageDigest
                .getInstance("SHA-256")
                .digest(data)
        }
    }

    init {
        require(userId < (1u shl USER_ID_BITS)) {
            "userId должен помещаться в 4 бита, получено: $userId"
        }

        require(sessionId < 16u) {
            "sessionId должен помещаться в 4 бита, получено: $sessionId"
        }

        require(flags < 16u) {
            "flags должны помещаться в 4 бита, получено: $flags"
        }

        require(pktId < (1u shl PACKET_ID_BITS)) {
            "pktId должен помещаться в 16 бит, получено: $pktId"
        }

        require(reqId < (1u shl REQ_ID_BITS)) {
            "reqId должен помещаться в 16 бит, получено: $reqId"
        }

        require(payload.size <= PACKET_PAYLOAD_LENGTH) {
            "Размер полезной нагрузки не должен превышать $PACKET_PAYLOAD_LENGTH байт"
        }

        if (crc == null) {
            crc = calculateCrc()
        }
    }

    /**
     * Собирает 9-байтовый заголовок пакета: MAGIC + метаданные до req_id.
     *
     * Длина payload передаётся явно: при шифровании в заголовок должна попасть
     * длина уже зашифрованного payload, а не открытого текста из этого Packet.
     */
    fun headerBytes(lengthPayload: Int = payload.size): ByteArray {
        require(lengthPayload in 0..PACKET_PAYLOAD_LENGTH) {
            "Длина payload должна быть в диапазоне 0..$PACKET_PAYLOAD_LENGTH, получено: $lengthPayload"
        }

        val header = (userId shl 4) or msgType.code.toUInt()
        val sessionInfo = (sessionId shl 4) or flags

        return ByteBuffer
            .allocate(METADATA_PACKET_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .put(MAGIC_BYTE_FIRST)
            .put(MAGIC_BYTE_SECOND)
            .put(header.toByte())
            .put(sessionInfo.toByte())
            .putShort(pktId.toShort())
            .put(lengthPayload.toByte())
            .putShort(reqId.toShort())
            .array()
    }

    private fun toBytesWithoutCrc(): ByteArray {
        // Используем тот же заголовок, но без MAGIC: CRC считается начиная с header-байта
        val header = headerBytes()
        val payloadStart = 2

        return ByteBuffer
            .allocate(header.size - payloadStart + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(header, payloadStart, header.size - payloadStart)
            .put(payload)
            .array()
    }

    fun toBytes(): ByteArray {
        val byteArray = byteArrayOf(MAGIC_BYTE_FIRST, MAGIC_BYTE_SECOND)
        val bytes = toBytesWithoutCrc()
        val crcRaw = crc!!.toByte()
        return byteArray + bytes + crcRaw
    }

    fun calculateCrc(): CRC {
        return crc8(toBytesWithoutCrc())
    }

    override fun equals(other: Any?): Boolean {
        if (other !is Packet) {
            return false
        }

        return toBytes().contentEquals(other.toBytes())
    }

    override fun hashCode(): Int {
        return sha256(toBytes()).contentHashCode()
    }

    override fun toString(): String {
        return "Packet(" +
                "userId=$userId, " +
                "msgType=${msgType.name}, " +
                "sessionId=$sessionId, " +
                "flags=${flags.toString(2).padStart(4, '0')}, " +
                "pktId=$pktId, " +
                "reqId=$reqId, " +
                "lengthPayload=${payload.size}, " +
                "crc=0x${crc?.toString(16)?.padStart(2, '0')}" +
                ")"
    }
}
