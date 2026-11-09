package com.paranoik.minimal_wi_fi_over_radio

import org.junit.Test

import org.junit.Assert.*
import kotlin.toUByte

/**
 * Example local unit test, which will execute on the development machine (host).
 *
 * See [testing documentation](http://d.android.com/tools/testing).
 */
class PacketTests {
    @Test
    fun packetFromBytes() {
        // python object - Packet(0, 1, 1, b"Hello", MessageType.RESPONSE_SERVER, 0) && crc == 188
        val byteArray: ByteArray =
            byteArrayOf(0x12, 0x10, 0x00, 0x00, 0x05, 0x48, 0x65, 0x6c, 0x6c, 0x6f, 0xbc.toByte())
        val pkt = Packet.fromBytes(byteArray)

        assertEquals(pkt.userId, 1u)
        assertEquals(pkt.msgType, MessageType.RESPONSE_SERVER)
        assertEquals(pkt.sessionId, 1u)
        assertEquals(pkt.flags, 0u)
        assertEquals(pkt.pktId, 0u)
        assertEquals(pkt.sessionId, 1u)
        assertEquals(pkt.crc, 188.toUByte())
    }

    @Test
    fun packetEquals() {
        val packet = Packet(
            0u,
            MessageType.RESPONSE_SERVER,
            1u,
            PacketFlags.FLAG_COMPRESSED,
            0u,
            "Hello".encodeToByteArray()
        )
        val raw = packet.toBytes()
        val pkt = Packet.fromBytes(raw)

        assertEquals(pkt, packet)
    }
}