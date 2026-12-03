
package com.paranoik.minimal_wi_fi_over_radio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.experimental.and


const val MAGIC_BYTE_FIRST = 0x55.toByte()
const val MAGIC_BYTE_SECOND = 0xAA.toByte()
const val MAX_PACKET_SIZE = 230
const val METADATA_PACKET_SIZE = 7
const val BYTES_AFTER_PAYLOAD = 1
const val PACKET_PAYLOAD_LENGTH = MAX_PACKET_SIZE - METADATA_PACKET_SIZE - BYTES_AFTER_PAYLOAD

const val USER_ID_BITS = 4
const val PACKET_ID_BITS = 2 * 8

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

        require(payload.size <= PACKET_PAYLOAD_LENGTH) {
            "Размер полезной нагрузки не должен превышать $PACKET_PAYLOAD_LENGTH байт"
        }

        if (crc == null) {
            crc = calculateCrc()
        }
    }

    private fun toBytesWithoutCrc(): ByteArray {
        val header = (userId shl 4) or msgType.code.toUInt()
        val sessionInfo = (sessionId shl 4) or flags

        return ByteBuffer
            .allocate(METADATA_PACKET_SIZE - 2 + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(header.toByte())
            .put(sessionInfo.toByte())
            .putShort(pktId.toShort())
            .put(payload.size.toByte())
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
                "lengthPayload=${payload.size}, " +
                "crc=0x${crc?.toString(16)?.padStart(2, '0')}" +
                ")"
    }
}
