package com.paranoik.minimal_wi_fi_over_radio

import android.bluetooth.BluetoothGatt
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Этапы передачи данных в рамках одной LoRa-сессии.
 */
enum class SessionTransferStatus {
    /** Сессия ожидает ввода команды от пользователя */
    IDLE,

    /** Запрос отправляется по BLE на клиентское устройство ESP32 */
    BLE_SENDING,

    /** Запрос передан на ESP32, ожидаем подтверждение (ACK_SERVER) от центрального сервера */
    WAITING_ACK,

    /** Получен ACK_SERVER от сервера, ожидаем поток пакетов RESPONSE_SERVER */
    ACK_RECEIVED,

    /** Идет активный прием и сборка пакетов (чанков) от сервера */
    RECEIVING_PACKETS,

    /** Все пакеты успешно получены и собраны, серверу отправлен FINISH_SESSION */
    COMPLETED,

    /** Произошла ошибка (ошибка BLE, таймаут ожидания ACK или ERROR_RESPONSE от сервера) */
    ERROR;

    /**
     * Возвращает true, если сессия сейчас активно передает или принимает данные.
     * Используется для блокировки кнопки настроек LoRa модуля во время обмена пакетами.
     */
    val isActiveTransfer: Boolean
        get() = this == BLE_SENDING ||
                this == WAITING_ACK ||
                this == ACK_RECEIVED ||
                this == RECEIVING_PACKETS
}

/**
 * Полное состояние конкретной LoRa-сессии для отображения в UI (MVP, Браузере или Чате).
 */
data class LoraSessionState(
    val sessionId: UInt = LoraSessionManager.DEFAULT_SESSION_ID,
    val requestPayload: String = "",
    val status: SessionTransferStatus = SessionTransferStatus.IDLE,
    val expectedResponseType: ExpectedResponseType = ExpectedResponseType.TEXT,
    val chunks: List<ResponseChunkSlot> = emptyList(),
    val wholePayload: ByteArray? = null,
    val fullCompressed: Boolean = false,
    val countChunks: UInt = 0u,
    val totalExpectedChunks: UInt? = null,
    val ackRetryAttempt: Int = 0,
    val errorMessage: String? = null,
    // Секундомер: старт запроса и момент завершения (COMPLETED/ERROR)
    val startedAtMs: Long? = null,
    val finishedAtMs: Long? = null
)

/**
 * Внутренний контекст одной сессии (хранит свой ResponseCompiler, таймеры и хеши пакетов).
 */
private class SessionContext(
    val sessionId: UInt,
    compressionHelper: CompressionHelper
) {
    val compiler = ResponseCompiler(compressionHelper)
    val sessionState = MutableStateFlow(LoraSessionState(sessionId = sessionId))
    val receivedPacketHashes = mutableSetOf<Int>()

    var lastRequestPacket: Packet? = null
    var ackRetryJob: Job? = null
    var reportTimerJob: Job? = null

    // FINISH_SESSION должен уйти ровно один раз для завершённой сессии
    var finishSessionSent: Boolean = false

    // user_id, зафиксированный на момент старта запроса в этой сессии.
    // Все пакеты сессии (запрос, отчёты, FINISH_SESSION) и фильтрация входящих
    // используют именно его, даже если пользователь обновит QR-код.
    var userId: UInt? = null

    fun cancelTimers() {
        ackRetryJob?.cancel()
        ackRetryJob = null
        reportTimerJob?.cancel()
        reportTimerJob = null
    }
}

/**
 * Менеджер управления LoRa-сессиями (до 16 параллельных сессий: session_id 0..15).
 *
 * Отвечает за:
 * - Формирование и отправку запросов MSG_REQUEST через BleConnectionManager
 * - Автоопределение типа ожидаемого ответа (TEXT, MARKDOWN, IMAGE) по payload запроса
 * - Повторную отправку MSG_REQUEST по таймеру, если от сервера не пришел ACK_SERVER или первый пакет ответа
 * - Прием входящих пакетов из BleConnectionManager и распределение их по сессиям (по полю pkt.sessionId)
 * - Периодическую отправку отчетов RECEIVED_PACKETS_REPORT о пропущенных пакетах
 * - Отправку FINISH_SESSION после полной сборки ответа
 * - Вычисление общего флага isAnyTransferActive для блокировки настроек LoRa во время приема данных
 */
class LoraSessionManager(
    private val bleConnectionManager: BleConnectionManager,
    private val compressionHelper: CompressionHelper,
    private val scope: CoroutineScope,
    private val credentialsProvider: () -> UserCredentials?,
    private val requestIdRepository: RequestIdRepository,
    private val packetCrypto: PacketCrypto
) {
    companion object {
        private const val TAG = "LORA_SESSION_MGR"

        const val DEFAULT_SESSION_ID: UInt = 0u
        const val MAX_SESSIONS: UInt = 16u

        // Таймаут ожидания ACK_SERVER перед повторной отправкой MSG_REQUEST
        private const val ACK_RETRY_INTERVAL_MS = 10_000L
        private const val MAX_ACK_RETRIES = 3

        // Пауза в эфире, после которой отправляется RECEIVED_PACKETS_REPORT.
        // Пока сервер шлет пакеты — отчеты не отправляются (не засоряем радиоэфир).
        private const val REPORT_SILENCE_TIMEOUT_MS = 15_000L
    }

    private val sessions = ConcurrentHashMap<UInt, SessionContext>()

    // Флаг: идет ли сейчас передача или приемка данных хотя бы в одной сессии
    // Когда true — кнопка настроек LoRa модуля блокируется
    private val _isAnyTransferActive = MutableStateFlow(false)
    val isAnyTransferActive: StateFlow<Boolean> = _isAnyTransferActive.asStateFlow()

    // Сессия, выбранная пользователем (ее прогресс показывается в уведомлении и на экране).
    // В MVP это всегда #0, но в будущем Браузере сессией может стать загрузка конкретной картинки.
    private val _selectedSessionId = MutableStateFlow(DEFAULT_SESSION_ID)
    val selectedSessionId: StateFlow<UInt> = _selectedSessionId.asStateFlow()

    /**
     * Состояние выбранной пользователем сессии. При переключении selection автоматически
     * переключается на StateFlow соответствующей сессии.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val selectedSessionState: StateFlow<LoraSessionState> = _selectedSessionId
        .flatMapLatest { sessionId -> getOrCreateSessionContext(sessionId).sessionState }
        .stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = getOrCreateSessionContext(DEFAULT_SESSION_ID).sessionState.value
        )

    init {
        // Создаем дефолтную сессию #0 (используется на главном экране MVP и для основной страницы Браузера)
        getOrCreateSessionContext(DEFAULT_SESSION_ID)

        // Подписываемся на поток входящих сырых пакетов из характеристики 0003
        scope.launch {
            bleConnectionManager.incomingRawPackets.collect { rawBytes ->
                handleIncomingRawPacket(rawBytes)
            }
        }
    }

    private fun getOrCreateSessionContext(sessionId: UInt): SessionContext {
        require(sessionId < MAX_SESSIONS) {
            "sessionId должен быть в диапазоне 0..15, получено: $sessionId"
        }
        return sessions.getOrPut(sessionId) {
            val ctx = SessionContext(sessionId, compressionHelper)
            // Слушаем изменения ResponseCompiler этой сессии, чтобы синхронно обновлять LoraSessionState
            scope.launch {
                ctx.compiler.responseState.collect { compilerState ->
                    onCompilerStateUpdated(ctx, compilerState)
                }
            }
            ctx
        }
    }

    /**
     * Возвращает реактивный поток состояния для указанной сессии (по умолчанию sessionId = 0).
     */
    fun observeSessionState(sessionId: UInt = DEFAULT_SESSION_ID): StateFlow<LoraSessionState> {
        return getOrCreateSessionContext(sessionId).sessionState.asStateFlow()
    }

    /**
     * Выбирает сессию, прогресс которой отображается на экране и в уведомлении.
     * В MVP это основная сессия #0; в будущем — сессия загрузки конкретной картинки.
     */
    fun selectSession(sessionId: UInt) {
        require(sessionId < MAX_SESSIONS) {
            "sessionId должен быть в диапазоне 0..15, получено: $sessionId"
        }
        getOrCreateSessionContext(sessionId)
        _selectedSessionId.value = sessionId
    }

    /**
     * Выделяет свободный sessionId (от 1 до 15) для фоновых задач (например, загрузки картинок в Браузере).
     */
    fun allocateFreeSessionId(): UInt {
        for (id in 1u until MAX_SESSIONS) {
            val existing = sessions[id]
            if (existing == null || !existing.sessionState.value.status.isActiveTransfer) {
                return id
            }
        }
        return 1u
    }

    /**
     * Запускает новый запрос к серверу в указанной сессии.
     *
     * @param payloadText строка запроса (команда, URL страницы или "img=https://...")
     * @param sessionId ID сессии (по умолчанию 0)
     * @param overrideResponseType если передан — принудительно задает тип ожидаемого ответа,
     *                             иначе тип определяется автоматически по payloadText
     * @param requestFullCompressed если true — просим сервер сжать весь ответ целиком
     *                             (FLAG_RESPONSE_NEEDED_FULL_PAYLOAD_COMPRESSED)
     */
    fun startRequest(
        payloadText: String,
        sessionId: UInt = DEFAULT_SESSION_ID,
        overrideResponseType: ExpectedResponseType? = null,
        requestFullCompressed: Boolean = false
    ) {
        val trimmedPayload = payloadText.trim()
        if (trimmedPayload.isEmpty()) return

        val ctx = getOrCreateSessionContext(sessionId)
        ctx.cancelTimers()
        ctx.finishSessionSent = false
        ctx.receivedPacketHashes.clear()

        val expectedType = overrideResponseType
            ?: ExpectedResponseType.detectFromPayload(trimmedPayload)
        ctx.compiler.reset(
            newExpectedType = expectedType,
            fullCompressed = requestFullCompressed
        )

        val credentials = credentialsProvider()
        if (credentials == null) {
            ctx.userId = null
            updateSessionState(ctx) {
                it.copy(
                    requestPayload = trimmedPayload,
                    expectedResponseType = expectedType,
                    fullCompressed = requestFullCompressed,
                    status = SessionTransferStatus.ERROR,
                    errorMessage = "Не отсканирован QR-код пользователя",
                    startedAtMs = System.currentTimeMillis(),
                    finishedAtMs = null
                )
            }
            return
        }

        val payloadBytes = CharsetHelper.encode(trimmedPayload)
        if (payloadBytes.size > MAX_PLAINTEXT_PAYLOAD_SIZE) {
            ctx.userId = null
            updateSessionState(ctx) {
                it.copy(
                    requestPayload = trimmedPayload,
                    expectedResponseType = expectedType,
                    fullCompressed = requestFullCompressed,
                    status = SessionTransferStatus.ERROR,
                    errorMessage = "Запрос слишком длинный (${payloadBytes.size} байт, макс. $MAX_PLAINTEXT_PAYLOAD_SIZE)"
                )
            }
            return
        }

        // Фиксируем user_id на сессии до отправки запроса
        val requestUserId = credentials.userId.toUInt()

        // Новый запрос всегда получает новый монотонный req_id
        val requestReqId = requestIdRepository.next(credentials.userId)
        if (requestReqId == null) {
            ctx.userId = null
            updateSessionState(ctx) {
                it.copy(
                    requestPayload = trimmedPayload,
                    expectedResponseType = expectedType,
                    fullCompressed = requestFullCompressed,
                    status = SessionTransferStatus.ERROR,
                    errorMessage = "Исчерпан диапазон req_id (16 бит). Перегенерируйте ключ пользователя в панели сервера"
                )
            }
            return
        }

        val requestFlags = if (requestFullCompressed) {
            PacketFlags.FLAG_RESPONSE_NEEDED_FULL_PAYLOAD_COMPRESSED
        } else {
            0u
        }

        ctx.userId = requestUserId
        val requestPacket = Packet(
            userId = requestUserId,
            msgType = MessageType.MSG_REQUEST,
            sessionId = sessionId,
            flags = requestFlags,
            pktId = 0u,
            payload = payloadBytes,
            reqId = requestReqId
        )
        ctx.lastRequestPacket = requestPacket

        updateSessionState(ctx) {
            LoraSessionState(
                sessionId = sessionId,
                requestPayload = trimmedPayload,
                status = SessionTransferStatus.BLE_SENDING,
                expectedResponseType = expectedType,
                fullCompressed = requestFullCompressed,
                totalExpectedChunks = null,
                ackRetryAttempt = 0,
                errorMessage = null,
                startedAtMs = System.currentTimeMillis(),
                finishedAtMs = null
            )
        }

        sendRequestPacketToBle(ctx, requestPacket, attempt = 0)
    }

    /**
     * Принудительно отменяет текущую активную сессию и останавливает ее таймеры.
     */
    fun cancelSession(sessionId: UInt = DEFAULT_SESSION_ID) {
        val ctx = sessions[sessionId] ?: return
        ctx.cancelTimers()
        updateSessionState(ctx) {
            it.copy(
                status = SessionTransferStatus.IDLE,
                ackRetryAttempt = 0
            )
        }
    }

    private fun sendRequestPacketToBle(
        ctx: SessionContext,
        requestPacket: Packet,
        attempt: Int
    ) {
        val encryptedPacket = try {
            packetCrypto.seal(requestPacket, PacketDirection.CLIENT_TO_SERVER)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка шифрования MSG_REQUEST: ${e.javaClass.simpleName}")
            ctx.cancelTimers()
            updateSessionState(ctx) {
                it.copy(
                    status = SessionTransferStatus.ERROR,
                    errorMessage = "Не удалось зашифровать запрос"
                )
            }
            return
        }

        bleConnectionManager.sendPacket(encryptedPacket) { gattStatus ->
            if (gattStatus != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Ошибка записи MSG_REQUEST по BLE: status=$gattStatus")
                ctx.cancelTimers()
                updateSessionState(ctx) {
                    it.copy(
                        status = SessionTransferStatus.ERROR,
                        errorMessage = "Не удалось отправить запрос по BLE (код ошибки GATT: $gattStatus)"
                    )
                }
                return@sendPacket
            }

            Log.i(TAG, "MSG_REQUEST отправлен на ESP32 (sessionId=${ctx.sessionId}, attempt=$attempt)")
            updateSessionState(ctx) {
                // Меняем статус на WAITING_ACK только если за время записи по BLE уже не пришел быстрый ответ
                if (it.status == SessionTransferStatus.BLE_SENDING || it.status == SessionTransferStatus.WAITING_ACK) {
                    it.copy(
                        status = SessionTransferStatus.WAITING_ACK,
                        ackRetryAttempt = attempt
                    )
                } else {
                    it
                }
            }

            if (attempt == 0) {
                startAckRetryTimer(ctx, requestPacket)
            }
        }
    }

    /**
     * Запускает таймер ожидания ACK_SERVER.
     * Как описано в README: если клиент не получает ACK-пакет и не получает первые ответные пакеты,
     * клиент дублирует запрос MSG_REQUEST.
     */
    private fun startAckRetryTimer(ctx: SessionContext, requestPacket: Packet) {
        ctx.ackRetryJob?.cancel()
        ctx.ackRetryJob = scope.launch {
            var retry = 1
            while (isActive && retry <= MAX_ACK_RETRIES) {
                delay(ACK_RETRY_INTERVAL_MS.milliseconds)

                val currentStatus = ctx.sessionState.value.status
                if (currentStatus != SessionTransferStatus.WAITING_ACK) {
                    // ACK или пакеты ответа уже получены — останавливаем таймер повторов
                    return@launch
                }

                Log.w(
                    TAG,
                    "ACK от сервера не получен для сессии #${ctx.sessionId}. Повторная отправка MSG_REQUEST ($retry/$MAX_ACK_RETRIES)"
                )
                sendRequestPacketToBle(ctx, requestPacket, attempt = retry)
                retry++
            }

            // Ждем еще один интервал после последней попытки
            delay(ACK_RETRY_INTERVAL_MS.milliseconds)
            if (ctx.sessionState.value.status == SessionTransferStatus.WAITING_ACK) {
                ctx.cancelTimers()
                updateSessionState(ctx) {
                    it.copy(
                        status = SessionTransferStatus.ERROR,
                        errorMessage = "Сервер не ответил на запрос (не получен ACK после ${MAX_ACK_RETRIES + 1} попыток)"
                    )
                }
            }
        }
    }

    /**
     * Watchdog отправки RECEIVED_PACKETS_REPORT.
     *
     * Отчет отправляется не по фиксированному расписанию, а только после «продолжительного молчания»
     * сервера: каждый пришедший RESPONSE_SERVER перезапускает таймер. Если пакеты перестали приходить
     * (сервер завершил отправку с потерями или застрял), через REPORT_SILENCE_TIMEOUT_MS уходит отчет
     * со списком пропущенных пакетов. Если после отчета тишина продолжается — отчет повторяется.
     */
    private fun resetMissingPacketsReportWatchdog(ctx: SessionContext) {
        ctx.reportTimerJob?.cancel()
        ctx.reportTimerJob = null

        // Если ответ уже полностью собран — отчеты больше не нужны
        if (ctx.compiler.responseState.value.isFinal) return

        ctx.reportTimerJob = scope.launch {
            while (isActive) {
                delay(REPORT_SILENCE_TIMEOUT_MS.milliseconds)

                val currentState = ctx.sessionState.value
                if (currentState.status != SessionTransferStatus.ACK_RECEIVED &&
                    currentState.status != SessionTransferStatus.RECEIVING_PACKETS
                ) {
                    return@launch
                }

                if (ctx.compiler.responseState.value.isFinal) {
                    return@launch
                }

                val sessionUserId = ctx.userId ?: return@launch

                // Проверяем, есть ли что отправлять, чтобы не расходовать req_id впустую
                val previewPackets = ctx.compiler.buildMissingPacketsReport(
                    userId = sessionUserId,
                    sessionId = ctx.sessionId
                )
                if (previewPackets.isEmpty())
                    continue

                // Каждый новый REPORT — новое логическое сообщение со своим req_id.
                // Все пакеты одного разбитого отчёта получают этот же req_id.
                val reportReqId = requestIdRepository.next(sessionUserId.toInt())
                if (reportReqId == null) {
                    Log.e(
                        TAG,
                        "Не удалось выделить req_id для RECEIVED_PACKETS_REPORT сессии #${ctx.sessionId}"
                    )
                    return@launch
                }
                val reportPackets = ctx.compiler.buildMissingPacketsReport(
                    userId = sessionUserId,
                    sessionId = ctx.sessionId,
                    reqId = reportReqId
                )

                Log.i(
                    TAG,
                    "Тишина ${REPORT_SILENCE_TIMEOUT_MS}мс. Отправка RECEIVED_PACKETS_REPORT " +
                            "для сессии #${ctx.sessionId} (reqId=$reportReqId): ${reportPackets.size} пакет(ов)"
                )

                for (reportPkt in reportPackets) {
                    try {
                        val encryptedReport = packetCrypto.seal(
                            reportPkt,
                            PacketDirection.CLIENT_TO_SERVER
                        )
                        bleConnectionManager.sendPacket(encryptedReport)
                    } catch (e: Exception) {
                        Log.e(
                            TAG,
                            "Не удалось зашифровать RECEIVED_PACKETS_REPORT для сессии #${ctx.sessionId}: " +
                                    e.javaClass.simpleName
                        )
                        return@launch
                    }
                }
            }
        }
    }

    private fun handleIncomingRawPacket(rawBytes: ByteArray) {
        val packet = try {
            Packet.fromBytes(rawBytes)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка парсинга входящего пакета (${rawBytes.size}B): ${e.message}")
            return
        }

        val ctx = sessions[packet.sessionId] ?: return
        val sessionUserId = ctx.userId
        if (sessionUserId == null) {
            Log.d(TAG, "Отброшен пакет для сессии #${ctx.sessionId}, запрос в которой ещё не отправлялся")
            return
        }

        if (packet.userId != sessionUserId) {
            Log.d(TAG, "Отброшен пакет чужого пользователя: userId=${packet.userId} (наш userId=$sessionUserId)")
            return
        }

        if (packet.reqId != ctx.lastRequestPacket?.reqId) {
            Log.d(TAG, "Отброщен пакет с некорректным reqId - replay атака или очень старый пакет")
            return
        }

        // Проверяем пакет на полный дубликат по его хешу
        val pktHash = packet.hashCode()
        synchronized(ctx.receivedPacketHashes) {
            if (!ctx.receivedPacketHashes.add(pktHash)) {
                Log.d(TAG, "Получен полный дубликат пакета $packet, отбрасываем")
                return
            }
        }

        // Проверяем тег ChaCha20-Poly1305 и расшифровываем payload.
        // Пакет с неверным тегом отбрасывается и не попадает в сборщик ответа.
        val decryptedPacket = try {
            packetCrypto.open(packet, PacketDirection.SERVER_TO_CLIENT)
        } catch (e: Exception) {
            Log.w(
                TAG,
                "Отброшен пакет сессии #${ctx.sessionId}: не прошёл проверку подлинности " +
                        "(${e.javaClass.simpleName})"
            )
            return
        }

        when (decryptedPacket.msgType) {
            MessageType.ACK_SERVER -> {
                Log.i(TAG, "Получен ACK_SERVER для сессии #${ctx.sessionId}")
                ctx.ackRetryJob?.cancel()
                ctx.ackRetryJob = null

                updateSessionState(ctx) { current ->
                    // Если мы еще не начали получать сами чанки, переводим статус в ACK_RECEIVED
                    val nextStatus = if (current.status == SessionTransferStatus.RECEIVING_PACKETS ||
                        current.status == SessionTransferStatus.COMPLETED
                    ) {
                        current.status
                    } else {
                        SessionTransferStatus.ACK_RECEIVED
                    }
                    current.copy(status = nextStatus, errorMessage = null)
                }

                resetMissingPacketsReportWatchdog(ctx)
            }

            MessageType.RESPONSE_SERVER, MessageType.ERROR_RESPONSE -> {
                Log.d(TAG, "Получен пакет для сессии #${ctx.sessionId}: $decryptedPacket")
                // Если ACK потерялся, но уже пошел поток RESPONSE_SERVER — останавливаем таймер повтора MSG_REQUEST
                ctx.ackRetryJob?.cancel()
                ctx.ackRetryJob = null

                ctx.compiler.addPacket(decryptedPacket)

                if (decryptedPacket.msgType == MessageType.RESPONSE_SERVER) {
                    // Каждый новый пакет откладывает отправку отчета: ждем паузу в эфире
                    resetMissingPacketsReportWatchdog(ctx)

                    // Отправляем FINISH_SESSION сразу после сборки всех пакетов,
                    // не дожидаясь асинхронной доставки состояния через StateFlow
                    val compilerState = ctx.compiler.responseState.value
                    if (compilerState.isFinal && compilerState.error == null) {
                        sendFinishSessionPacket(ctx)
                    }
                }
            }

            else -> {
                Log.w(TAG, "Получен пакет с неожиданным для клиента типом: ${decryptedPacket.msgType}")
            }
        }
    }

    private fun onCompilerStateUpdated(ctx: SessionContext, compilerState: ResponseState) {
        // Когда сборка еще не начата (reset) — не перезатираем статус BLE_SENDING / WAITING_ACK
        if (compilerState.countChunks == 0u && compilerState.error == null && !compilerState.isFinal) {
            return
        }

        when {
            compilerState.error != null -> {
                ctx.cancelTimers()
                updateSessionState(ctx) {
                    it.copy(
                        status = SessionTransferStatus.ERROR,
                        wholePayload = compilerState.wholePayload,
                        fullCompressed = compilerState.fullCompressed,
                        chunks = compilerState.chunks,
                        countChunks = compilerState.countChunks,
                        totalExpectedChunks = compilerState.totalExpectedChunks,
                        errorMessage = compilerState.error
                    )
                }
            }

            compilerState.isFinal -> {
                ctx.cancelTimers()
                updateSessionState(ctx) {
                    it.copy(
                        status = SessionTransferStatus.COMPLETED,
                        wholePayload = compilerState.wholePayload,
                        fullCompressed = compilerState.fullCompressed,
                        chunks = compilerState.chunks,
                        countChunks = compilerState.countChunks,
                        totalExpectedChunks = compilerState.totalExpectedChunks,
                        errorMessage = null
                    )
                }
                sendFinishSessionPacket(ctx)
            }

            else -> {
                updateSessionState(ctx) {
                    it.copy(
                        status = SessionTransferStatus.RECEIVING_PACKETS,
                        wholePayload = compilerState.wholePayload,
                        fullCompressed = compilerState.fullCompressed,
                        chunks = compilerState.chunks,
                        countChunks = compilerState.countChunks,
                        totalExpectedChunks = compilerState.totalExpectedChunks,
                        errorMessage = null
                    )
                }
            }
        }
    }

    /**
     * Отправляет серверу пакет FINISH_SESSION, чтобы сообщить, что все чанки получены.
     */
    private fun sendFinishSessionPacket(ctx: SessionContext) {
        synchronized(ctx) {
            if (ctx.finishSessionSent) {
                Log.d(TAG, "FINISH_SESSION для сессии #${ctx.sessionId} уже отправлен")
                return
            }

            val sessionUserId = ctx.userId
            if (sessionUserId == null) {
                Log.e(TAG, "Не удалось отправить FINISH_SESSION: не задан userId сессии #${ctx.sessionId}")
                return
            }

            // Каждое новое сообщение получает новый монотонный req_id.
            // Сервер отклоняет FINISH_SESSION с прежним req_id как дубликат.
            val finishReqId = requestIdRepository.next(sessionUserId.toInt())
            if (finishReqId == null) {
                Log.e(TAG, "Не удалось выделить req_id для FINISH_SESSION сессии #${ctx.sessionId}")
                return
            }
            val finishPacket = Packet(
                userId = sessionUserId,
                msgType = MessageType.FINISH_SESSION,
                sessionId = ctx.sessionId,
                flags = 0u,
                pktId = 0u,
                payload = byteArrayOf(),
                reqId = finishReqId
            )
            val encryptedFinish = try {
                packetCrypto.seal(finishPacket, PacketDirection.CLIENT_TO_SERVER)
            } catch (e: Exception) {
                Log.e(
                    TAG,
                    "Не удалось зашифровать FINISH_SESSION для сессии #${ctx.sessionId}: ${e.javaClass.simpleName}"
                )
                return
            }

            ctx.finishSessionSent = true
            Log.i(
                TAG,
                "Все пакеты сессии #${ctx.sessionId} собраны! Отправляем FINISH_SESSION серверу (reqId=$finishReqId)"
            )
            bleConnectionManager.sendPacket(encryptedFinish) { status ->
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    Log.i(TAG, "FINISH_SESSION сессии #${ctx.sessionId} записан в BLE")
                } else {
                    Log.e(TAG, "Ошибка записи FINISH_SESSION сессии #${ctx.sessionId} по BLE: status=$status")
                }
            }
        }
    }

    private fun updateSessionState(
        ctx: SessionContext,
        reducer: (LoraSessionState) -> LoraSessionState
    ) {
        var next = reducer(ctx.sessionState.value)

        // Останавливаем секундомер один раз — при переходе в COMPLETED или ERROR
        if (next.finishedAtMs == null &&
            (next.status == SessionTransferStatus.COMPLETED || next.status == SessionTransferStatus.ERROR)
        ) {
            next = next.copy(finishedAtMs = System.currentTimeMillis())
        }

        ctx.sessionState.value = next
        recalculateActiveTransferFlag()
    }

    private fun recalculateActiveTransferFlag() {
        val anyActive = sessions.values.any { it.sessionState.value.status.isActiveTransfer }
        _isAnyTransferActive.value = anyActive
    }
}

/**
 * Короткое человекочитаемое описание прогресса сессии для уведомления и UI.
 * Чистая функция без Android-зависимостей — удобно тестировать.
 */
fun LoraSessionState.progressSummary(): String = when (status) {
    SessionTransferStatus.IDLE -> "Ожидание запроса"
    SessionTransferStatus.BLE_SENDING -> "Отправка запроса..."
    SessionTransferStatus.WAITING_ACK ->
        if (ackRetryAttempt > 0) "Ожидаем ACK (повтор #$ackRetryAttempt)" else "Ожидаем ACK..."
    SessionTransferStatus.ACK_RECEIVED -> "ACK получен, ждём пакеты"
    SessionTransferStatus.RECEIVING_PACKETS ->
        totalExpectedChunks?.let { "Пакеты: $countChunks / $it" }
            ?: "Пакеты: $countChunks"
    SessionTransferStatus.COMPLETED -> "Готово: $countChunks пакетов"
    SessionTransferStatus.ERROR ->
        errorMessage?.let { "Ошибка: ${it.take(60)}" } ?: "Ошибка передачи"
}
