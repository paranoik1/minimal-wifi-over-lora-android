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

    @Test
    fun decompressChunkTest() {
        val bytes: ByteArray = "12-05-00-07-97-28-B5-2F-FD-00-00-75-04-00-52-49-1A-1E-A0-A5-69-0C-1E-85-97-6E-42-7E-5B-6F-B2-84-DF-0A-98-89-BA-6C-F7-FC-FF-FF-9B-ED-FD-C0-CD-0A-C8-A8-2A-AE-8C-A7-0E-8A-7C-00-44-DB-AB-ED-A1-39-5B-B5-9D-DA-46-C6-57-55-AF-68-33-9E-8C-1F-1F-CA-9F-95-73-E7-E5-1C-F9-70-66-82-3D-F4-92-97-D9-CB-78-E1-63-B3-9B-73-C2-97-6C-34-35-0F-F8-8A-AE-0A-FA-DC-66-CE-8F-03-08-77-2E-02-0D-00-55-43-59-E6-80-50-56-3C-0D-48-65-35-54-03-9E-C5-4F-63-57-B6-92-61-EA-96-54-06-A9-32-2A-B6-26-19-31"
            .split("-")
            .map { it.toInt(16).toByte() }
            .toByteArray()
        val packet = Packet.fromBytes(bytes)
        println(packet)
        val chunk = decompressChunk(packet.payload)
        println(chunk.decodeToString())
    }
}