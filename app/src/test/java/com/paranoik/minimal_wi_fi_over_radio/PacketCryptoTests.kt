package com.paranoik.minimal_wi_fi_over_radio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Векторы сгенерированы серверным SecurityManager из orange-pi-server/src/security.py.
 */
class PacketCryptoTests {

    companion object {
        private const val KEY_HEX =
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"

        // Packet(0, user=1, session=2, b"ping", MSG_REQUEST, flags=0, req_id=0x1234), direction=0
        private const val CLIENT_NONCE_HEX = "010200000000123414000000"
        private const val CLIENT_AAD_HEX = "55aa10200000141234"
        private const val CLIENT_PAYLOAD_HEX = "3aaa3a1f5dd51d1fdac565c4d30bd2e1adbebd72"
        private const val CLIENT_WIRE_HEX = "55aa102000001412343aaa3a1f5dd51d1fdac565c4d30bd2e1adbebd7200"

        // Packet(pkt=3, user=1, session=2, [0,1,2,255], RESPONSE_SERVER, FINAL, req_id=0x1234), direction=1
        private const val SERVER_NONCE_HEX = "010202010003123414040000"
        private const val SERVER_AAD_HEX = "55aa12240003141234"
        private const val SERVER_PLAIN_HEX = "000102ff"
        private const val SERVER_PAYLOAD_HEX = "fb7a1842b5a92bb0baa3bb7be8e851a5623d8f51"
        private const val SERVER_WIRE_HEX = "55aa12240003141234fb7a1842b5a92bb0baa3bb7be8e851a5623d8f5129"
    }

    private val keyBytes: ByteArray = UserCredentials.decodeKeyHex(KEY_HEX)
    private val crypto = PacketCrypto(keyProvider = { keyBytes })

    private fun hexToBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun nonceMatchesServerVectorForBothDirections() {
        val clientNonce = PacketCrypto.buildNonce(
            userId = 1u,
            sessionId = 2u,
            msgType = MessageType.MSG_REQUEST,
            direction = PacketDirection.CLIENT_TO_SERVER,
            pktId = 0u,
            reqId = 0x1234u,
            lengthPayload = 20,
            flags = 0u
        )
        val serverNonce = PacketCrypto.buildNonce(
            userId = 1u,
            sessionId = 2u,
            msgType = MessageType.RESPONSE_SERVER,
            direction = PacketDirection.SERVER_TO_CLIENT,
            pktId = 3u,
            reqId = 0x1234u,
            lengthPayload = 20,
            flags = PacketFlags.FLAG_FINAL_PACKET
        )

        assertEquals(CLIENT_NONCE_HEX, bytesToHex(clientNonce))
        assertEquals(SERVER_NONCE_HEX, bytesToHex(serverNonce))
    }

    @Test
    fun headerMatchesServerVector() {
        val packet = Packet(
            userId = 1u,
            msgType = MessageType.MSG_REQUEST,
            sessionId = 2u,
            flags = 0u,
            pktId = 0u,
            payload = "ping".encodeToByteArray(),
            reqId = 0x1234u
        )
        // Длина передаётся явно — это длина шифротекста (4 байта + 16 байт тега)
        val header = packet.headerBytes(lengthPayload = 20)

        assertEquals(CLIENT_AAD_HEX, bytesToHex(header))
        assertEquals(
            bytesToHex(packet.headerBytes()),
            bytesToHex(packet.toBytes().copyOfRange(0, METADATA_PACKET_SIZE))
        )
    }

    @Test
    fun sealMatchesServerVectorAndDoesNotMutateOriginalPacket() {
        val original = Packet(
            userId = 1u,
            msgType = MessageType.MSG_REQUEST,
            sessionId = 2u,
            flags = 0u,
            pktId = 0u,
            payload = "ping".encodeToByteArray(),
            reqId = 0x1234u
        )

        val sealed = crypto.seal(original, PacketDirection.CLIENT_TO_SERVER)

        assertEquals(CLIENT_PAYLOAD_HEX, bytesToHex(sealed.payload))
        assertEquals(CLIENT_WIRE_HEX, bytesToHex(sealed.toBytes()))
        assertEquals("ping", original.payload.decodeToString())
    }

    @Test
    fun openDecryptsServerVector() {
        val incoming = Packet.fromBytes(hexToBytes(SERVER_WIRE_HEX))

        val opened = crypto.open(incoming, PacketDirection.SERVER_TO_CLIENT)

        assertEquals(SERVER_PLAIN_HEX, bytesToHex(opened.payload))
        assertEquals(0x1234u, opened.reqId)
        assertEquals(3u, opened.pktId)
        assertEquals(MessageType.RESPONSE_SERVER, opened.msgType)
    }

    @Test
    fun roundTripSupportsEmptyAndMaxPlaintextPayloads() {
        val emptyPacket = Packet(
            userId = 1u,
            msgType = MessageType.FINISH_SESSION,
            sessionId = 2u,
            flags = 0u,
            pktId = 0u,
            payload = byteArrayOf(),
            reqId = 7u
        )
        val sealedEmpty = crypto.seal(emptyPacket, PacketDirection.CLIENT_TO_SERVER)
        assertEquals(AEAD_TAG_SIZE, sealedEmpty.payload.size)
        assertArrayEquals(byteArrayOf(), crypto.open(sealedEmpty, PacketDirection.CLIENT_TO_SERVER).payload)

        val maxPlaintext = ByteArray(MAX_PLAINTEXT_PAYLOAD_SIZE) { (it % 251).toByte() }
        val maxPacket = Packet(
            userId = 1u,
            msgType = MessageType.RESPONSE_SERVER,
            sessionId = 3u,
            flags = PacketFlags.FLAG_FINAL_PACKET,
            pktId = 65535u,
            payload = maxPlaintext,
            reqId = 65535u
        )
        val sealedMax = crypto.seal(maxPacket, PacketDirection.SERVER_TO_CLIENT)
        assertEquals(PACKET_PAYLOAD_LENGTH, sealedMax.payload.size)
        assertArrayEquals(
            maxPlaintext,
            crypto.open(sealedMax, PacketDirection.SERVER_TO_CLIENT).payload
        )
    }

    @Test
    fun sealRejectsPayloadLargerThanMaxPlaintext() {
        val tooLarge = Packet(
            userId = 1u,
            msgType = MessageType.MSG_REQUEST,
            sessionId = 0u,
            flags = 0u,
            pktId = 0u,
            payload = ByteArray(MAX_PLAINTEXT_PAYLOAD_SIZE + 1),
            reqId = 1u
        )

        assertThrows(PacketCryptoException::class.java) {
            crypto.seal(tooLarge, PacketDirection.CLIENT_TO_SERVER)
        }
    }

    @Test
    fun openRejectsTamperedTagWrongDirectionAndWrongKey() {
        val sealed = crypto.seal(
            Packet(
                userId = 1u,
                msgType = MessageType.RESPONSE_SERVER,
                sessionId = 2u,
                flags = 0u,
                pktId = 0u,
                payload = "Hello".encodeToByteArray(),
                reqId = 5u
            ),
            PacketDirection.SERVER_TO_CLIENT
        )

        val tamperedPayload = sealed.payload.copyOf().also {
            it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
        }
        val tampered = Packet.fromBytes(
            Packet(
                userId = sealed.userId,
                msgType = sealed.msgType,
                sessionId = sealed.sessionId,
                flags = sealed.flags,
                pktId = sealed.pktId,
                payload = tamperedPayload,
                reqId = sealed.reqId
            ).toBytes()
        )

        assertThrows(PacketCryptoException::class.java) {
            crypto.open(tampered, PacketDirection.SERVER_TO_CLIENT)
        }
        assertThrows(PacketCryptoException::class.java) {
            crypto.open(sealed, PacketDirection.CLIENT_TO_SERVER)
        }

        val wrongKeyCrypto = PacketCrypto(keyProvider = { ByteArray(32) { 0x7f } })
        assertThrows(PacketCryptoException::class.java) {
            wrongKeyCrypto.open(sealed, PacketDirection.SERVER_TO_CLIENT)
        }
    }

    @Test
    fun missingPacketsReportKeepsRequestReqIdAndMaxPlaintextSize() {
        val receivedIds = setOf(0u) + (2..300 step 2).map { it.toUInt() }
        val reports = MissingPacketsReporter.createReportPackets(
            userId = 1u,
            sessionId = 0u,
            receivedPacketIds = receivedIds,
            reqId = 0x1234u
        )

        assertTrue(reports.size >= 2)
        assertTrue(reports.all { it.reqId == 0x1234u })
        assertTrue(reports.all { it.payload.size <= MAX_PLAINTEXT_PAYLOAD_SIZE })
    }
}
