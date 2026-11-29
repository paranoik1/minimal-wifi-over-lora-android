package com.paranoik.minimal_wi_fi_over_radio

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

fun decryptPayload(payload: ByteArray): ByteArray {
    return payload
}

/**
 * Состояние сборки ответа сервера для конкретной сессии.
 *
 * @property responseBytes собранные по порядку (от 0 до waitNextPktId - 1) и распакованные байты ответа
 * @property isFinal true, если получен пакет с FLAG_FINAL_PACKET и все пакеты от 0 до finalPktId собраны без пропусков
 * @property error текст ошибки, если сервер прислал ERROR_RESPONSE или произошла ошибка распаковки
 * @property countChunks количество уникальных полученных пакетов (чанков)
 * @property totalExpectedChunks общее ожидаемое количество пакетов (становится известно, когда получен пакет с FLAG_FINAL_PACKET)
 * @property expectedResponseType тип ожидаемого ответа (TEXT, MARKDOWN, IMAGE)
 */
data class ResponseState(
    val responseBytes: ByteArray = byteArrayOf(),
    val isFinal: Boolean = false,
    val error: String? = null,
    val countChunks: UInt = 0u,
    val totalExpectedChunks: UInt? = null,
    val expectedResponseType: ExpectedResponseType = ExpectedResponseType.TEXT
)

class ResponseCompiler(
    private val compressionHelper: CompressionHelper = CompressionHelper()
) {
    private val _responseState = MutableStateFlow(ResponseState())
    val responseState = _responseState.asStateFlow()

    private var waitResponseFullCompressed: Boolean = false
    private var expectedResponseType: ExpectedResponseType = ExpectedResponseType.TEXT
    private var waitNextPktId: UInt = 0u

    // ID финального пакета текущей сессии; null — финальный пакет еще не получен
    private var finalPktId: UInt? = null

    // Буфер пакетов, которые пришли раньше своей очереди (pktId > waitNextPktId)
    private val pendingChunks = ConcurrentHashMap<UInt, ByteArray>()

    // Множество всех уникальных pktId, полученных в текущей сессии
    private val receivedPacketIds = mutableSetOf<UInt>()

    // Флаг: был ли весь собранный ответ хоть раз сжат (актуально для режима waitResponseFullCompressed)
    private var isFullPayloadCompressed: Boolean = false

    fun setWaitResponseFullCompressed(value: Boolean) {
        waitResponseFullCompressed = value
    }

    fun setExpectedResponseType(type: ExpectedResponseType) {
        expectedResponseType = type
        _responseState.value = _responseState.value.copy(expectedResponseType = type)
    }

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
        waitNextPktId = 0u
        finalPktId = null
        isFullPayloadCompressed = false
        pendingChunks.clear()
        receivedPacketIds.clear()
        _responseState.value = ResponseState(
            responseBytes = byteArrayOf(),
            isFinal = false,
            error = null,
            countChunks = 0u,
            totalExpectedChunks = null,
            expectedResponseType = newExpectedType
        )
    }

    /**
     * Возвращает копию множества всех полученных pktId в текущей сессии.
     */
    @Synchronized
    fun getReceivedPacketIds(): Set<UInt> = receivedPacketIds.toSet()

    /**
     * Формирует список пакетов RECEIVED_PACKETS_REPORT для отправки серверу.
     * Если сессия уже завершена (isFinal == true) или еще не получен ни один пакет — возвращает пустой список.
     */
    @Synchronized
    fun buildMissingPacketsReport(
        userId: UInt,
        sessionId: UInt,
        maxPayloadSize: Int = PACKET_PAYLOAD_LENGTH
    ): List<Packet> {
        if (_responseState.value.isFinal) return emptyList()
        return MissingPacketsReporter.createReportPackets(
            userId = userId,
            sessionId = sessionId,
            receivedPacketIds = receivedPacketIds,
            maxPayloadSize = maxPayloadSize
        )
    }

    @Synchronized
    fun addPacket(pkt: Packet) {
        val rawPayload = decryptPayload(pkt.payload)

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
                error = "Код ошибки: ${errorPayload.decodeToString()}"
            )
            return
        }

        // Отсеиваем дубликаты по pktId
        if (receivedPacketIds.contains(pkt.pktId)) {
            return
        }

        val isCompressed = (pkt.flags and PacketFlags.FLAG_COMPRESSED) == PacketFlags.FLAG_COMPRESSED
        if (isCompressed) {
            isFullPayloadCompressed = true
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

        receivedPacketIds.add(pkt.pktId)

        if ((pkt.flags and PacketFlags.FLAG_FINAL_PACKET) == PacketFlags.FLAG_FINAL_PACKET) {
            finalPktId = pkt.pktId
        }

        val currentCountChunks = receivedPacketIds.size.toUInt()
        val totalExpected = finalPktId?.let { it + 1u }

        // Если пакет пришел не по порядку (есть пропуски перед ним) — сохраняем в буфер ожидания
        if (pkt.pktId != waitNextPktId) {
            pendingChunks[pkt.pktId] = processedChunk
            _responseState.value = _responseState.value.copy(
                countChunks = currentCountChunks,
                totalExpectedChunks = totalExpected
            )
            return
        }

        // Пакет совпал с ожидаемым waitNextPktId — присоединяем его и все последующие из буфера
        var assembledBytes = _responseState.value.responseBytes + processedChunk
        waitNextPktId++

        while (pendingChunks.containsKey(waitNextPktId)) {
            pendingChunks.remove(waitNextPktId)?.let { nextBytes ->
                assembledBytes += nextBytes
            }
            waitNextPktId++
        }

        // Сессия полностью собрана тогда, когда известен finalPktId и мы непрерывно собрали все пакеты от 0 до finalPktId
        val isFinal = finalPktId != null && waitNextPktId == (finalPktId!! + 1u)

        // Если весь ответ был сжат целиком (FLAG_RESPONSE_NEEDED_FULL_PAYLOAD_COMPRESSED),
        // распаковываем его один раз в самом конце
        if (isFinal && waitResponseFullCompressed && isFullPayloadCompressed) {
            assembledBytes = try {
                compressionHelper.decompress(assembledBytes, expectedResponseType)
            } catch (e: Exception) {
                _responseState.value = _responseState.value.copy(
                    isFinal = true,
                    countChunks = currentCountChunks,
                    totalExpectedChunks = totalExpected,
                    error = "Ошибка распаковки полного ответа: ${e.message}"
                )
                return
            }
        }

        _responseState.value = _responseState.value.copy(
            responseBytes = assembledBytes,
            isFinal = isFinal,
            countChunks = currentCountChunks,
            totalExpectedChunks = totalExpected
        )
    }
}
