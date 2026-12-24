package com.paranoik.minimal_wi_fi_over_radio

import com.github.luben.zstd.ZstdCompressCtx
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test


class PacketTests {
    @Test
    fun packetFromBytes() {
        // python Packet(0, 1, 1, b"Hello", MessageType.RESPONSE_SERVER, 0, req_id=0x1234)
        // Заголовок 9 байт: MAGIC + user/msg + session/flags + pkt_id + length + req_id
        val byteArray: ByteArray = "55aa1210000005123448656c6c6f44"
            .chunked(2)
            .map { it.toInt(16).toByte() }
            .toByteArray()
        val pkt = Packet.fromBytes(byteArray)

        assertEquals(1u, pkt.userId)
        assertEquals(MessageType.RESPONSE_SERVER, pkt.msgType)
        assertEquals(1u, pkt.sessionId)
        assertEquals(0u, pkt.flags)
        assertEquals(0u, pkt.pktId)
        assertEquals(0x1234u, pkt.reqId)
        assertEquals("Hello", pkt.payload.decodeToString())
        assertEquals(0x44.toUByte(), pkt.crc)
        assertArrayEquals(byteArray, pkt.toBytes())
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
        // Старый вектор содержал 7-байтовый заголовок без req_id:
        // [0..6] заголовок, [7..size-2] payload, [size-1] crc.
        val legacyBytes: ByteArray = "55-AA-12-05-00-07-97-28-B5-2F-FD-00-00-75-04-00-52-49-1A-1E-A0-A5-69-0C-1E-85-97-6E-42-7E-5B-6F-B2-84-DF-0A-98-89-BA-6C-F7-FC-FF-FF-9B-ED-FD-C0-CD-0A-C8-A8-2A-AE-8C-A7-0E-8A-7C-00-44-DB-AB-ED-A1-39-5B-B5-9D-DA-46-C6-57-55-AF-68-33-9E-8C-1F-1F-CA-9F-95-73-E7-E5-1C-F9-70-66-82-3D-F4-92-97-D9-CB-78-E1-63-B3-9B-73-C2-97-6C-34-35-0F-F8-8A-AE-0A-FA-DC-66-CE-8F-03-08-77-2E-02-0D-00-55-43-59-E6-80-50-56-3C-0D-48-65-35-54-03-9E-C5-4F-63-57-B6-92-61-EA-96-54-06-A9-32-2A-B6-26-19-31"
            .split("-")
            .map { it.toInt(16).toByte() }
            .toByteArray()
        val payload = legacyBytes.copyOfRange(7, legacyBytes.size - 1)
        val packet = Packet(
            userId = 1u,
            msgType = MessageType.RESPONSE_SERVER,
            sessionId = 0u,
            flags = PacketFlags.FLAG_COMPRESSED,
            pktId = 7u,
            payload = payload
        )
        val chunk = CompressionHelper().decompress(packet.payload, ExpectedResponseType.TEXT)
        assertTrue(chunk.decodeToString().isNotBlank())
    }

    @Test
    fun expectedResponseTypeDetectionTest() {
        assertEquals(
            ExpectedResponseType.MARKDOWN,
            ExpectedResponseType.detectFromPayload("https://habr.com/ru/articles/123/")
        )
        assertEquals(
            ExpectedResponseType.MARKDOWN,
            ExpectedResponseType.detectFromPayload("  http://example.com ")
        )
        assertEquals(
            ExpectedResponseType.IMAGE,
            ExpectedResponseType.detectFromPayload("img=https://example.com/logo.png")
        )
        assertEquals(
            ExpectedResponseType.TEXT,
            ExpectedResponseType.detectFromPayload("ping")
        )
    }

    @Test
    fun missingPacketsReportFormattingAndChunkingTest() {
        // Предположим, maxPktId = 20, получены только 0, 16, 17, 19, 20.
        // Значит пропущены: 1-15 и 18 -> ожидаем строку "1-15;18"
        val received = setOf(0u, 16u, 17u, 19u, 20u)
        val formatted = MissingPacketsReporter.formatMissingRangesString(received, maxPktId = 20u)
        assertEquals("1-15;18", formatted)

        val packets = MissingPacketsReporter.createReportPackets(
            userId = 1u,
            sessionId = 2u,
            receivedPacketIds = received
        )
        assertEquals(1, packets.size)
        val reportPkt = packets[0]
        assertEquals(MessageType.RECEIVED_PACKETS_REPORT, reportPkt.msgType)
        assertEquals(0u, reportPkt.pktId)

        // Первые 2 байта в первом пакете — max_pkt_id (20) в Big-Endian
        val unpackedMaxId = ByteBuffer.wrap(reportPkt.payload, 0, 2)
            .order(ByteOrder.BIG_ENDIAN)
            .short
            .toUShort()
            .toUInt()
        assertEquals(20u, unpackedMaxId)

        val missingStr = reportPkt.payload.copyOfRange(2, reportPkt.payload.size).decodeToString()
        assertEquals("1-15;18", missingStr)

        // Проверим разбивку на несколько пакетов при маленьком лимите maxPayloadSize (например, 10 байт)
        // В 1-м пакете 2 байта под max_pkt_id и 8 байт под текст, во 2-м и далее — все 10 байт под текст.
        val sparseReceived = setOf(0u, 2u, 4u, 6u, 8u, 10u, 12u, 14u, 16u) // пропущены: 1;3;5;7;9;11;13;15
        val chunkedPackets = MissingPacketsReporter.createReportPackets(
            userId = 1u,
            sessionId = 0u,
            receivedPacketIds = sparseReceived,
            maxPayloadSize = 10
        )
        assertTrue("Отчет должен разбиться минимум на 2 пакета", chunkedPackets.size >= 2)
        assertEquals(0u, chunkedPackets[0].pktId)
        assertEquals(1u, chunkedPackets[1].pktId)

        // Склеим обратно как это делает сервер (_index = 2 if pkt_id == 0 else 0)
        val reconstructedItems = chunkedPackets.mapIndexed { idx, pkt ->
            val startIdx = if (idx == 0) 2 else 0
            pkt.payload.copyOfRange(startIdx, pkt.payload.size).decodeToString()
        }.joinToString(";")
        assertEquals("1;3;5;7;9;11;13;15", reconstructedItems)
    }

    @Test
    fun markdownDictionaryDecompressionAndCompilerOutOfOrderTest() {
        val dictFile = File("src/main/res/raw/markdown.zdict")
        assertTrue("Файл словаря должен существовать", dictFile.exists())
        val dictBytes = dictFile.readBytes()

        val compressionHelper = CompressionHelper(dictBytes)
        val compiler = ResponseCompiler(compressionHelper)
        compiler.reset(newExpectedType = ExpectedResponseType.MARKDOWN)

        val chunk0Text = "# Заголовок статьи\n\nПривет из **Minimal Wi-Fi over LoRa**! "
        val chunk1Text = "Это второй чанк с [ссылкой](https://example.com) и списком:\n- Пункт 1\n- Пункт 2"

        // Сожмем оба чанка со словарем точно так же, как сервер
        val compressed0 = ZstdCompressCtx().use { ctx ->
            ctx.setLevel(3)
            ctx.loadDict(dictBytes)
            ctx.setContentSize(false)
            ctx.setChecksum(false)
            ctx.setDictID(false)
            ctx.compress(CharsetHelper.encode(chunk0Text))
        }
        val compressed1 = ZstdCompressCtx().use { ctx ->
            ctx.setLevel(3)
            ctx.loadDict(dictBytes)
            ctx.setContentSize(false)
            ctx.setChecksum(false)
            ctx.setDictID(false)
            ctx.compress(CharsetHelper.encode(chunk1Text))
        }

        val pkt0 = Packet(
            userId = 1u,
            msgType = MessageType.RESPONSE_SERVER,
            sessionId = 0u,
            flags = PacketFlags.FLAG_COMPRESSED,
            pktId = 0u,
            payload = compressed0
        )
        val pkt1Final = Packet(
            userId = 1u,
            msgType = MessageType.RESPONSE_SERVER,
            sessionId = 0u,
            flags = PacketFlags.FLAG_COMPRESSED or PacketFlags.FLAG_FINAL_PACKET,
            pktId = 1u,
            payload = compressed1
        )

        // Сначала приходит пакет #1 (не по порядку!)
        compiler.addPacket(pkt1Final)
        assertFalse(compiler.responseState.value.isFinal)
        assertEquals(1u, compiler.responseState.value.countChunks)
        assertEquals(2u, compiler.responseState.value.totalExpectedChunks)

        // Проверим, что генератор отчетов видит пропуск пакета #0
        val report = compiler.buildMissingPacketsReport(userId = 1u, sessionId = 0u)
        assertEquals(1, report.size)
        assertEquals("0", CharsetHelper.decode(report[0].payload.copyOfRange(2, report[0].payload.size)))

        // Теперь доходит потерянный пакет #0
        compiler.addPacket(pkt0)
        assertTrue(compiler.responseState.value.isFinal)
        val assembledText = compiler.responseState.value.chunks
            .filterIsInstance<ResponseChunkSlot.Received>()
            .joinToString(separator = "") { CharsetHelper.decode(it.payload) }
        assertEquals(chunk0Text + chunk1Text, assembledText)
    }

    @Test
    fun charsetHelperEncodeDecode() {
        val firstText = "код − + в статье & lol '∑'"
        val raw = CharsetHelper.encode(firstText)
        // Проверим, что в конце массива нет лишних нулевых байтов (0x00) от буфера ByteBuffer
        assertFalse("Массив не должен заканчиваться на 0x00", raw.last() == 0.toByte())
        val text = CharsetHelper.decode(raw)
        assertEquals(firstText, text)
    }
}
