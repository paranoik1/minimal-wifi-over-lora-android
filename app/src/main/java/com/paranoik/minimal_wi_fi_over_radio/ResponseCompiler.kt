package com.paranoik.minimal_wi_fi_over_radio

import java.util.TreeMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Слот одного пакета в ответе сервера.
 * Позволяет отобразить ответ «как есть» — со всеми полученными чанками
 * и визуальными заглушками на местах еще не дошедших пакетов.
 */
sealed interface ResponseChunkSlot {
    val pktId: UInt

    /**
     * Пакет получен.
     * В обычном режиме payload уже распакован, в режиме full-compressed — это сырой (сжатый) кусок.
     */
    data class Received(
        override val pktId: UInt,
        val payload: ByteArray
    ) : ResponseChunkSlot

    /** Пакет входит в известный диапазон, но еще не был получен */
    data class Missing(
        override val pktId: UInt
    ) : ResponseChunkSlot
}

/**
 * Состояние сборки ответа сервера для конкретной сессии.
 *
 * @property chunks слоты пакетов от 0 до последнего известного pktId (включая пропуски).
 *                  Именно они являются единственным источником отображаемого контента.
 * @property wholePayload распакованный целиком ответ. Заполняется только в режиме full-compressed
 *                       и только когда все пакеты собраны (иначе отдельные куски недекодируемы).
 * @property fullCompressed true, если сервер сжал весь ответ целиком (FLAG_RESPONSE_NEEDED_FULL_PAYLOAD_COMPRESSED)
 * @property isFinal true, если получен пакет с FLAG_FINAL_PACKET и все пакеты от 0 до finalPktId собраны без пропусков
 * @property error текст ошибки, если сервер прислал ERROR_RESPONSE или произошла ошибка распаковки
 * @property countChunks количество уникальных полученных пакетов (чанков)
 * @property totalExpectedChunks общее ожидаемое количество пакетов (становится известно, когда получен пакет с FLAG_FINAL_PACKET)
 * @property expectedResponseType тип ожидаемого ответа (TEXT, MARKDOWN, IMAGE)
 */
data class ResponseState(
    val chunks: List<ResponseChunkSlot> = emptyList(),
    val wholePayload: ByteArray? = null,
    val fullCompressed: Boolean = false,
    val isFinal: Boolean = false,
    val error: String? = null,
    val countChunks: UInt = 0u,
    val totalExpectedChunks: UInt? = null,
    val expectedResponseType: ExpectedResponseType = ExpectedResponseType.TEXT
)

class ResponseCompiler(
    private val compressionHelper: CompressionHelper
) {
    companion object {
        // Защита от битого/огромного pktId: не строим список слотов длиннее этого значения
        private const val MAX_CHUNK_SLOTS = 4096u
    }

    private val _responseState = MutableStateFlow(ResponseState())
    val responseState = _responseState.asStateFlow()

    private var waitResponseFullCompressed: Boolean = false
    private var expectedResponseType: ExpectedResponseType = ExpectedResponseType.TEXT

    // Единственное хранилище принятых чанков: pktId -> байты.
    // В обычном режиме — распакованные, в full-compressed — сырые (сжатые).
    private val receivedChunks = TreeMap<UInt, ByteArray>()

    // ID финального пакета текущей сессии; null — финальный пакет еще не получен
    private var finalPktId: UInt? = null

    // Был ли хотя бы один пакет сжат (нужно, чтобы понять, распаковывать ли wholePayload)
    private var payloadWasCompressed: Boolean = false

    /**
     * Сбрасывает состояние сборщика для новой сессии / нового запроса.
     */
    @Synchronized
    fun reset(
        newExpectedType: ExpectedResponseType = ExpectedResponseType.TEXT,
        fullCompressed: Boolean = false
    ) {
        waitResponseFullCompressed = fullCompressed
        expectedResponseType = newExpectedType
        finalPktId = null
        payloadWasCompressed = false
        receivedChunks.clear()
        _responseState.value = ResponseState(
            fullCompressed = fullCompressed,
            expectedResponseType = newExpectedType
        )
    }

    /**
     * Формирует список пакетов RECEIVED_PACKETS_REPORT для отправки серверу.
     * Если сессия уже завершена (isFinal == true) или еще не получен ни один пакет — возвращает пустой список.
     */
    @Synchronized
    fun buildMissingPacketsReport(
        userId: UInt,
        sessionId: UInt,
        reqId: UInt = 0u,
        maxPayloadSize: Int = MAX_PLAINTEXT_PAYLOAD_SIZE
    ): List<Packet> {
        if (_responseState.value.isFinal) return emptyList()
        return MissingPacketsReporter.createReportPackets(
            userId = userId,
            sessionId = sessionId,
            receivedPacketIds = receivedChunks.keys.toSet(),
            maxPayloadSize = maxPayloadSize,
            reqId = reqId
        )
    }

    /**
     * Принимает уже расшифрованный и аутентифицированный пакет от сервера.
     */
    @Synchronized
    fun addPacket(pkt: Packet) {
        val rawPayload = pkt.payload

        // Если сервер прислал пакет ошибки — сразу завершаем сборку с ошибкой
        if (pkt.msgType == MessageType.ERROR_RESPONSE) {
            val errorPayload = if ((pkt.flags and PacketFlags.FLAG_COMPRESSED) == PacketFlags.FLAG_COMPRESSED) {
                runCatching { compressionHelper.decompress(rawPayload, ExpectedResponseType.TEXT) }
                    .getOrDefault(rawPayload)
            } else {
                rawPayload
            }
            _responseState.value = _responseState.value.copy(
                isFinal = true,
                error = "Код ошибки: ${CharsetHelper.decode(errorPayload)}"
            )
            return
        }

        // Дубликат по pktId — игнорируем
        if (receivedChunks.containsKey(pkt.pktId)) {
            return
        }

        val isCompressed = (pkt.flags and PacketFlags.FLAG_COMPRESSED) == PacketFlags.FLAG_COMPRESSED
        if (isCompressed) {
            payloadWasCompressed = true
        }

        // Распаковываем отдельный чанк, если не включен режим сжатия всего ответа целиком
        val processedChunk = if (isCompressed && !waitResponseFullCompressed) {
            try {
                compressionHelper.decompress(rawPayload, expectedResponseType)
            } catch (e: Exception) {
                _responseState.value = _responseState.value.copy(
                    error = "Ошибка распаковки пакета #${pkt.pktId}: ${e.message}"
                )
                return
            }
        } else {
            rawPayload
        }

        receivedChunks[pkt.pktId] = processedChunk

        if ((pkt.flags and PacketFlags.FLAG_FINAL_PACKET) == PacketFlags.FLAG_FINAL_PACKET) {
            finalPktId = pkt.pktId
        }

        publishState()
    }

    /**
     * Пересобирает публичное состояние из единственного источника истины — receivedChunks.
     * Никаких указателей на «следующий пакет» и инкрементальной склейки байтов не нужно:
     * порядок задается ключами TreeMap, а дырки вычисляются при построении слотов.
     */
    private fun publishState() {
        val finalId = finalPktId
        val receivedCount = receivedChunks.size.toUInt()

        val isFinal = finalId != null &&
                receivedCount == finalId + 1u &&
                receivedChunks.lastKeyOrNull() == finalId

        val totalExpected = finalId?.let { it + 1u }
        val chunks = buildChunkSlots(finalId)

        var wholePayload: ByteArray? = null
        var error: String? = null

        if (isFinal && waitResponseFullCompressed && payloadWasCompressed) {
            try {
                wholePayload = compressionHelper.decompress(
                    joinAllChunks(finalId),
                    expectedResponseType
                )
            } catch (e: Exception) {
                error = "Ошибка распаковки полного ответа: ${e.message}"
            }
        }

        _responseState.value = ResponseState(
            chunks = chunks,
            wholePayload = wholePayload,
            fullCompressed = waitResponseFullCompressed,
            isFinal = isFinal,
            error = error,
            countChunks = receivedCount,
            totalExpectedChunks = totalExpected,
            expectedResponseType = expectedResponseType
        )
    }

    /**
     * Строит слоты от 0 до последнего известного pktId: полученные — Received, дырки — Missing.
     */
    private fun buildChunkSlots(finalId: UInt?): List<ResponseChunkSlot> {
        val maxKnownId = finalId
            ?: receivedChunks.lastKeyOrNull()
            ?: return emptyList()
        val lastId = minOf(maxKnownId, MAX_CHUNK_SLOTS - 1u)

        return (0u..lastId).map { id ->
            val bytes = receivedChunks[id]
            if (bytes != null) {
                ResponseChunkSlot.Received(pktId = id, payload = bytes)
            } else {
                ResponseChunkSlot.Missing(pktId = id)
            }
        }
    }

    /**
     * Склеивает сырые чанки по порядку (используется только для full-compressed режима).
     */
    private fun joinAllChunks(lastId: UInt): ByteArray {
        val totalSize = (0u..lastId).sumOf { receivedChunks[it]?.size ?: 0 }
        val result = ByteArray(totalSize)
        var offset = 0
        for (id in 0u..lastId) {
            val bytes = receivedChunks[id] ?: continue
            bytes.copyInto(result, offset)
            offset += bytes.size
        }
        return result
    }

    private fun TreeMap<UInt, ByteArray>.lastKeyOrNull(): UInt? =
        if (isEmpty()) null else lastKey()
}
