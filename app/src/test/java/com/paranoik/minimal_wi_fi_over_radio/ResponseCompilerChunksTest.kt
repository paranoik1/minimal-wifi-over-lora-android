package com.paranoik.minimal_wi_fi_over_radio

import com.github.luben.zstd.ZstdCompressCtx
import org.junit.Assert.*
import org.junit.Test

class ResponseCompilerChunksTest {

    private fun responsePacket(
        pktId: UInt,
        text: String,
        isFinal: Boolean = false
    ): Packet = Packet(
        userId = 1u,
        msgType = MessageType.RESPONSE_SERVER,
        sessionId = 0u,
        flags = if (isFinal) PacketFlags.FLAG_FINAL_PACKET else 0u,
        pktId = pktId,
        payload = text.encodeToByteArray()
    )

    private fun compressedPacket(
        pktId: UInt,
        payload: ByteArray,
        isFinal: Boolean = false
    ): Packet = Packet(
        userId = 1u,
        msgType = MessageType.RESPONSE_SERVER,
        sessionId = 0u,
        flags = PacketFlags.FLAG_COMPRESSED or
                (if (isFinal) PacketFlags.FLAG_FINAL_PACKET else 0u),
        pktId = pktId,
        payload = payload
    )

    private fun ResponseChunkSlot.asReceivedText(): String? =
        (this as? ResponseChunkSlot.Received)?.let { CharsetHelper.decode(it.payload) }

    private fun ResponseState.joinedReceivedText(): String =
        chunks.filterIsInstance<ResponseChunkSlot.Received>()
            .joinToString(separator = "") { CharsetHelper.decode(it.payload) }

    @Test
    fun chunksWithGapsAreExposedAsSlots() {
        val compiler = ResponseCompiler(CompressionHelper())
        compiler.reset(newExpectedType = ExpectedResponseType.TEXT)

        // Пришли пакеты 0 и 2 (финальный), пакет 1 потерялся
        compiler.addPacket(responsePacket(0u, "AAA"))
        compiler.addPacket(responsePacket(2u, "CCC", isFinal = true))

        val stateWithGap = compiler.responseState.value
        assertEquals(3, stateWithGap.chunks.size)
        assertEquals(2u, stateWithGap.countChunks)
        assertEquals(3u, stateWithGap.totalExpectedChunks)
        assertFalse(stateWithGap.isFinal)

        assertEquals("AAA", stateWithGap.chunks[0].asReceivedText())
        assertTrue(stateWithGap.chunks[1] is ResponseChunkSlot.Missing)
        assertEquals(1u, stateWithGap.chunks[1].pktId)
        assertEquals("CCC", stateWithGap.chunks[2].asReceivedText())

        // Приходит потерянный пакет 1 — ответ собирается целиком
        compiler.addPacket(responsePacket(1u, "BBB"))

        val finalState = compiler.responseState.value
        assertTrue(finalState.isFinal)
        assertEquals(3u, finalState.countChunks)
        assertEquals("AAABBBCCC", finalState.joinedReceivedText())
        assertTrue(finalState.chunks.all { it is ResponseChunkSlot.Received })
    }

    @Test
    fun finalPacketFirstExposesAllMissingSlots() {
        val compiler = ResponseCompiler(CompressionHelper())
        compiler.reset(newExpectedType = ExpectedResponseType.TEXT)

        // Первым пришел финальный пакет 2 — слоты 0 и 1 должны стать Missing
        compiler.addPacket(responsePacket(2u, "CCC", isFinal = true))

        val state = compiler.responseState.value
        assertEquals(3, state.chunks.size)
        assertEquals(1u, state.countChunks)
        assertEquals(3u, state.totalExpectedChunks)
        assertFalse(state.isFinal)
        assertTrue(state.chunks[0] is ResponseChunkSlot.Missing)
        assertTrue(state.chunks[1] is ResponseChunkSlot.Missing)
        assertEquals("CCC", state.chunks[2].asReceivedText())

        compiler.addPacket(responsePacket(0u, "AAA"))
        compiler.addPacket(responsePacket(1u, "BBB"))

        val finalState = compiler.responseState.value
        assertTrue(finalState.isFinal)
        assertEquals("AAABBBCCC", finalState.joinedReceivedText())
    }

    @Test
    fun fullCompressedPayloadIsDecodedOnlyWhenAllPacketsArrive() {
        val originalText = "Полностью сжатый ответ, который режется на пакеты уже после сжатия"
        val compressed = ZstdCompressCtx().use { ctx ->
            ctx.setLevel(3)
            ctx.setContentSize(false)
            ctx.setChecksum(false)
            ctx.setDictID(false)
            ctx.compress(CharsetHelper.encode(originalText))
        }

        // Режем уже сжатый поток на два пакета
        val middle = compressed.size / 2
        val firstPart = compressed.copyOfRange(0, middle)
        val secondPart = compressed.copyOfRange(middle, compressed.size)

        val compiler = ResponseCompiler(CompressionHelper())
        compiler.reset(
            newExpectedType = ExpectedResponseType.TEXT,
            fullCompressed = true
        )

        compiler.addPacket(compressedPacket(0u, firstPart))

        val intermediate = compiler.responseState.value
        assertTrue(intermediate.fullCompressed)
        assertFalse(intermediate.isFinal)
        assertNull(intermediate.wholePayload)
        assertEquals(1u, intermediate.countChunks)
        assertEquals(1, intermediate.chunks.size)
        assertTrue(intermediate.chunks[0] is ResponseChunkSlot.Received)

        compiler.addPacket(compressedPacket(1u, secondPart, isFinal = true))

        val finalState = compiler.responseState.value
        assertTrue(finalState.isFinal)
        assertEquals(2u, finalState.countChunks)
        assertNotNull(finalState.wholePayload)
        assertEquals(originalText, CharsetHelper.decode(finalState.wholePayload!!))
        assertTrue(finalState.chunks.all { it is ResponseChunkSlot.Received })
    }

    @Test
    fun elapsedTimeFormatting() {
        assertEquals("00:00", formatElapsedTime(0))
        assertEquals("00:07", formatElapsedTime(7_400))
        assertEquals("01:05", formatElapsedTime(65_000))
        assertEquals("00:00", formatElapsedTime(-100))
    }

    @Test
    fun progressSummaryReflectsSessionStatusAndPacketCount() {
        assertEquals(
            "Пакеты: 5 / 10",
            LoraSessionState(
                status = SessionTransferStatus.RECEIVING_PACKETS,
                countChunks = 5u,
                totalExpectedChunks = 10u
            ).progressSummary()
        )
        assertEquals(
            "Пакеты: 7",
            LoraSessionState(
                status = SessionTransferStatus.RECEIVING_PACKETS,
                countChunks = 7u,
                totalExpectedChunks = null
            ).progressSummary()
        )
        assertEquals(
            "Готово: 12 пакетов",
            LoraSessionState(
                status = SessionTransferStatus.COMPLETED,
                countChunks = 12u
            ).progressSummary()
        )
        assertEquals(
            "Ожидаем ACK (повтор #2)",
            LoraSessionState(
                status = SessionTransferStatus.WAITING_ACK,
                ackRetryAttempt = 2
            ).progressSummary()
        )
    }
}
