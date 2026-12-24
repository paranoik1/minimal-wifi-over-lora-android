package com.paranoik.minimal_wi_fi_over_radio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Генератор отчетов о доставке пакетов (RECEIVED_PACKETS_REPORT).
 *
 * Формат payload согласован с orange-pi-server/src/user_session.py:
 * - В первом пакете отчета (pktId = 0):
 *     [0..1] (2 байта, Big-Endian UInt16) — max_pkt_id (наибольший полученный pkt_id).
 *     [2..N] (UTF-8 строка) — список пропущенных пакетов до max_pkt_id.
 * - В последующих пакетах отчета (pktId = 1, 2, ...), если отчет не поместился в один пакет:
 *     [0..N] (UTF-8 строка) — продолжение списка пропущенных пакетов (без дублирования max_pkt_id).
 *
 * Формат строки пропущенных пакетов:
 * - Диапазоны обозначаются через '-' (например, "1-15")
 * - Одиночные пропуски пишутся числом (например, "18")
 * - Элементы разделяются через ';' (например, "1-15;18;20-22")
 */
object MissingPacketsReporter {

    const val DELIMITER_ITEMS = ";"
    const val DELIMITER_RANGE = "-"
    const val MAX_PKT_ID_BYTES = 2

    /**
     * Находит все пропущенные pkt_id в интервале [0, maxPktId) и группирует их в строку диапазонов.
     * Например, если maxPktId = 6, а получены {0, 4, 6}, вернет listOf("1-3", "5").
     */
    private fun buildMissingRangesList(receivedPacketIds: Set<UInt>, maxPktId: UInt): List<String> {
        if (maxPktId == 0u) return emptyList()

        val ranges = mutableListOf<String>()
        var rangeStart: UInt? = null
        var prevMissing: UInt? = null

        for (id in 0u until maxPktId) {
            if (!receivedPacketIds.contains(id)) {
                if (rangeStart == null) {
                    rangeStart = id
                    prevMissing = id
                } else {
                    prevMissing = id
                }
            } else {
                if (rangeStart != null && prevMissing != null) {
                    ranges.add(formatRange(rangeStart, prevMissing))
                    rangeStart = null
                    prevMissing = null
                }
            }
        }

        // Закрываем последний диапазон, если он дошел до maxPktId - 1
        if (rangeStart != null && prevMissing != null) {
            ranges.add(formatRange(rangeStart, prevMissing))
        }

        return ranges
    }

    /**
     * Возвращает готовую строку пропущенных пакетов (например, "1-15;18;20-25").
     */
    fun formatMissingRangesString(receivedPacketIds: Set<UInt>, maxPktId: UInt): String {
        return buildMissingRangesList(receivedPacketIds, maxPktId)
            .joinToString(separator = DELIMITER_ITEMS)
    }

    /**
     * Формирует список пакетов типа RECEIVED_PACKETS_REPORT.
     *
     * Если ни одного пакета в сессии еще не получено (receivedPacketIds пуст),
     * возвращает пустой список (так как max_pkt_id еще неизвестен).
     *
     * Если список пропущенных пакетов большой, автоматически разбивает его на несколько
     * пакетов с увеличивающимся pktId (0, 1, 2...), не разрывая записи диапазонов посередине.
     */
    fun createReportPackets(
        userId: UInt,
        sessionId: UInt,
        receivedPacketIds: Set<UInt>,
        maxPayloadSize: Int = MAX_PLAINTEXT_PAYLOAD_SIZE,
        reqId: UInt = 0u
    ): List<Packet> {
        val maxPktId = receivedPacketIds.maxOrNull() ?: return emptyList()
        require(maxPayloadSize > MAX_PKT_ID_BYTES) {
            "maxPayloadSize должен быть больше $MAX_PKT_ID_BYTES байт"
        }

        val ranges = buildMissingRangesList(receivedPacketIds, maxPktId)
        val maxPktIdHeader = ByteBuffer
            .allocate(MAX_PKT_ID_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .putShort(maxPktId.toShort())
            .array()

        // Если до maxPktId пропусков нет (например, получены 0, 1, 2), но финального пакета еще не было,
        // отправляем один пакет только с 2 байтами max_pkt_id, чтобы сервер переслал пакеты > max_pkt_id.
        if (ranges.isEmpty()) {
            return listOf(
                Packet(
                    userId = userId,
                    msgType = MessageType.RECEIVED_PACKETS_REPORT,
                    sessionId = sessionId,
                    flags = 0u,
                    pktId = 0u,
                    payload = maxPktIdHeader,
                    reqId = reqId
                )
            )
        }

        val packets = mutableListOf<Packet>()
        var currentReportPktId = 0u
        var currentItems = mutableListOf<String>()
        var currentTextBytesSize = 0

        for (rangeItem in ranges) {
            val itemBytesSize = CharsetHelper.encode(rangeItem).size
            val delimiterSize = if (currentItems.isEmpty()) 0 else DELIMITER_ITEMS.length
            // В первом пакете (pktId == 0) 2 байта заняты полем max_pkt_id
            val availableTextCapacity = if (currentReportPktId == 0u) {
                maxPayloadSize - MAX_PKT_ID_BYTES
            } else {
                maxPayloadSize
            }

            if (currentItems.isNotEmpty() && currentTextBytesSize + delimiterSize + itemBytesSize > availableTextCapacity) {
                // Текущий пакет заполнен — собираем и добавляем его в список
                packets.add(
                    buildSingleReportPacket(
                        userId = userId,
                        sessionId = sessionId,
                        reportPktId = currentReportPktId,
                        maxPktIdHeader = if (currentReportPktId == 0u) maxPktIdHeader else null,
                        items = currentItems,
                        reqId = reqId
                    )
                )
                currentReportPktId++
                currentItems = mutableListOf(rangeItem)
                currentTextBytesSize = itemBytesSize
            } else {
                currentItems.add(rangeItem)
                currentTextBytesSize += delimiterSize + itemBytesSize
            }
        }

        // Добавляем оставшийся (или единственный) чанк отчета
        if (currentItems.isNotEmpty()) {
            packets.add(
                buildSingleReportPacket(
                    userId = userId,
                    sessionId = sessionId,
                    reportPktId = currentReportPktId,
                    maxPktIdHeader = if (currentReportPktId == 0u) maxPktIdHeader else null,
                    items = currentItems,
                    reqId = reqId
                )
            )
        }

        return packets
    }

    private fun buildSingleReportPacket(
        userId: UInt,
        sessionId: UInt,
        reportPktId: UInt,
        maxPktIdHeader: ByteArray?,
        items: List<String>,
        reqId: UInt
    ): Packet {
        val textBytes = CharsetHelper.encode(items.joinToString(separator = DELIMITER_ITEMS))
        val payload = if (maxPktIdHeader != null) {
            maxPktIdHeader + textBytes
        } else {
            textBytes
        }

        return Packet(
            userId = userId,
            msgType = MessageType.RECEIVED_PACKETS_REPORT,
            sessionId = sessionId,
            flags = 0u,
            pktId = reportPktId,
            payload = payload,
            reqId = reqId
        )
    }

    private fun formatRange(start: UInt, end: UInt): String {
        return if (start == end) {
            start.toString()
        } else {
            "$start$DELIMITER_RANGE$end"
        }
    }
}
