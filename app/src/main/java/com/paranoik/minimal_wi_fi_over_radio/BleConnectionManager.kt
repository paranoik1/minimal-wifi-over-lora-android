package com.paranoik.minimal_wi_fi_over_radio

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothDevice.TRANSPORT_LE
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattConnectionSettings
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresPermission
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * Состояние подготовки GATT-соединения после физического подключения к ESP32.
 *
 * Позволяет отслеживать каждый этап инициализации (поиск сервисов, подписка на характеристики,
 * установка MTU) и фиксировать точную причину и код ошибки, если на каком-то этапе произошел сбой.
 */
sealed interface GattPreparationState {
    /** Устройство еще не подключено, подготовка не начиналась */
    data object NotStarted : GattPreparationState

    /** Идет процесс настройки GATT (например, поиск сервисов, запись CCCD или смена MTU) */
    data class InProgress(val stepDescription: String) : GattPreparationState

    /** Все характеристики настроены и MTU изменен — устройство полностью готово к работе */
    data object Ready : GattPreparationState

    /** Во время подготовки GATT произошла ошибка */
    data class Error(
        val stepDescription: String,
        val gattStatus: Int? = null,
        val message: String
    ) : GattPreparationState
}

/**
 * Очередные GATT-операции.
 * В Android BLE стек не позволяет выполнять две операции записи/чтения/MTU параллельно:
 * каждую следующую операцию можно вызывать только после получения callback от предыдущей.
 */
private sealed interface GattOperation {
    data class EnableNotification(
        val characteristicUuid: UUID,
        val stepName: String
    ) : GattOperation

    data class RequestMtu(val mtu: Int) : GattOperation

    data class WriteCharacteristic(
        val characteristicUuid: UUID,
        val data: ByteArray,
        val onResult: ((status: Int) -> Unit)? = null
    ) : GattOperation
}

/**
 * Менеджер управления BLE-соединением с клиентским устройством ESP32.
 *
 * Отвечает за:
 * - Подключение/отключение к выбранному BluetoothDevice
 * - Последовательную инициализацию GATT (подписка на Notify характеристик 0003, 0004, 0005 + смена MTU 250)
 * - Фиксацию состояния подготовки и возможных ошибок в gattPreparationState
 * - Прием входящих LoRa-пакетов (0003), ответов конфигурации LoRa (0004) и периодического RSSI (0005)
 * - Отправку сформированных пакетов (0002) и команд настройки LoRa (0004) через очередь GATT
 */
class BleConnectionManager(
    context: Context,
    private val scope: CoroutineScope,
    private val savedDevicesRepository: SavedDevicesRepository
) {
    companion object {
        private const val TAG = "BLE_MANAGER"
        // 3 байта занимает ATT (Opcode и Attribute Handle) - нужен для ble
        private const val TARGET_MTU = 253
        private const val GATT_OP_TIMEOUT_MS = 4_000L
        private const val STATUS_TIMEOUT = -1
    }

    private val appContext = context.applicationContext
    private var bluetoothGatt: BluetoothGatt? = null

    private val _connectionState = MutableStateFlow(BluetoothProfile.STATE_DISCONNECTED)
    val connectionState: StateFlow<Int> = _connectionState.asStateFlow()

    // Детальное состояние подготовки GATT (NotStarted -> InProgress -> Ready / Error)
    private val _gattPreparationState =
        MutableStateFlow<GattPreparationState>(GattPreparationState.NotStarted)
    val gattPreparationState: StateFlow<GattPreparationState> = _gattPreparationState.asStateFlow()

    private val _connectedDevice = MutableStateFlow<BluetoothDevice?>(null)
    val connectedDevice: StateFlow<BluetoothDevice?> = _connectedDevice.asStateFlow()

    // Последнее полученное по BLE значение RSSI (из характеристики 0005)
    private val _lastRssi = MutableStateFlow<Int?>(null)
    val lastRssi: StateFlow<Int?> = _lastRssi.asStateFlow()

    // Поток сырых байтов входящих пакетов от сервера (из характеристики 0003)
    private val _incomingRawPackets = MutableSharedFlow<ByteArray>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingRawPackets: SharedFlow<ByteArray> = _incomingRawPackets.asSharedFlow()

    // Поток ответов от ESP32 при настройке LoRa модуля или запросе HELP (из характеристики 0004)
    private val _loraConfigResponses = MutableSharedFlow<String>(
        replay = 1,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val loraConfigResponses: SharedFlow<String> = _loraConfigResponses.asSharedFlow()

    // Канал и сигнал завершения для строго последовательного выполнения GATT-операций
    // Channel отличается от SharedFlow тем, что он не отправляет всем подписчикам данные, он распределяет между ними куски,
    // То есть, подписчики не будут получать одинаковые данные (в отличие от SharedFlow)
    // Channel можно закрыть с помощью close и цикл подписчика спокойно завершится
    private val gattOperationChannel = Channel<GattOperation>(capacity = Channel.UNLIMITED)
    // Volatile указывает, что данная переменная может меняться в разных потоках,
    // поэтому ее значение необходимо каждый раз читать из памяти (а не из кэша)
    @Volatile
    // CompletableDeferred - класс, позволяющий приостанавливать какую то корутину (CompletableDeferred.await),
    // пока другая корутина не вызовет complete(T)
    // Таким образом мы обеспечиваем последовательность выполнения гатт операций (тормозим корутину до тех пор,
    // пока гатт кэлбек не вызовет complete
    private var pendingOperationCompletion: CompletableDeferred<Int>? = null

    init {
        // Фоновая корутина-воркер, которая достает GATT-операции из очереди по одной
        // и ждет срабатывания соответствующего callback перед запуском следующей
        scope.launch {
            for (operation in gattOperationChannel) {
                executeGattOperationSequentially(operation)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun executeGattOperationSequentially(operation: GattOperation) {
        val gatt = bluetoothGatt
        if (gatt == null || _connectionState.value != BluetoothProfile.STATE_CONNECTED) {
            if (operation is GattOperation.WriteCharacteristic) {
                operation.onResult?.invoke(BluetoothGatt.GATT_FAILURE)
            }
            return
        }

        // Если на предыдущем шаге инициализации уже произошла ошибка, пропускаем оставшиеся шаги инициализации
        if (_gattPreparationState.value is GattPreparationState.Error &&
            (operation is GattOperation.EnableNotification || operation is GattOperation.RequestMtu)
        ) {
            return
        }

        val completion = CompletableDeferred<Int>()
        pendingOperationCompletion = completion

        val started: Boolean = when (operation) {
            is GattOperation.EnableNotification -> {
                _gattPreparationState.value = GattPreparationState.InProgress(operation.stepName)
                startEnableNotification(gatt, operation.characteristicUuid, operation.stepName)
            }
            is GattOperation.RequestMtu -> {
                val step = "Запрос MTU ($TARGET_MTU байт)"
                _gattPreparationState.value = GattPreparationState.InProgress(step)
                Log.d(TAG, step)
                val reqStarted = gatt.requestMtu(operation.mtu)
                if (!reqStarted) {
                    _gattPreparationState.value = GattPreparationState.Error(
                        stepDescription = step,
                        message = "Не удалось отправить запрос смены MTU"
                    )
                }
                reqStarted
            }
            is GattOperation.WriteCharacteristic -> {
                startWriteCharacteristic(gatt, operation.characteristicUuid, operation.data)
            }
        }

        if (!started) {
            Log.e(TAG, "Не удалось инициировать GATT-операцию: $operation")
            pendingOperationCompletion = null
            if (operation is GattOperation.WriteCharacteristic) {
                operation.onResult?.invoke(BluetoothGatt.GATT_FAILURE)
            }
            return
        }

        val status = withTimeoutOrNull(GATT_OP_TIMEOUT_MS.milliseconds) {
            completion.await()
        } ?: STATUS_TIMEOUT

        pendingOperationCompletion = null

        when (operation) {
            is GattOperation.EnableNotification -> {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    val reason = if (status == STATUS_TIMEOUT) {
                        "Превышено время ожидания ответа от устройства"
                    } else {
                        "Код ошибки GATT: $status"
                    }
                    _gattPreparationState.value = GattPreparationState.Error(
                        stepDescription = operation.stepName,
                        gattStatus = status,
                        message = "Не удалось подписаться на уведомления ($reason)"
                    )
                }
            }
            is GattOperation.RequestMtu -> {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    val reason = if (status == STATUS_TIMEOUT) {
                        "Превышено время ожидания смены MTU"
                    } else {
                        "Код ошибки GATT: $status"
                    }
                    _gattPreparationState.value = GattPreparationState.Error(
                        stepDescription = "Запрос MTU ($TARGET_MTU байт)",
                        gattStatus = status,
                        message = "Ошибка согласования размера пакета MTU ($reason)"
                    )
                } else {
                    // Заключительный шаг инициализации прошел успешно!
                    _gattPreparationState.value = GattPreparationState.Ready
                    gatt.device?.let { device ->
                        savedDevicesRepository.saveOrUpdateDevice(
                            address = device.address,
                            name = device.name
                        )
                        BleForegroundService.start(appContext)
                    }
                }
            }
            is GattOperation.WriteCharacteristic -> {
                operation.onResult?.invoke(status)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startEnableNotification(
        gatt: BluetoothGatt,
        characteristicUuid: UUID,
        stepName: String
    ): Boolean {
        val service = gatt.getService(SERVICE_UUID)
        if (service == null) {
            _gattPreparationState.value = GattPreparationState.Error(
                stepDescription = stepName,
                message = "Сервис $SERVICE_UUID не найден на устройстве"
            )
            return false
        }

        val characteristic = service.getCharacteristic(characteristicUuid)
        if (characteristic == null) {
            Log.e(TAG, "Характеристика $characteristicUuid не найдена в сервисе ESP32")
            _gattPreparationState.value = GattPreparationState.Error(
                stepDescription = stepName,
                message = "Характеристика $characteristicUuid отсутствует на ESP32"
            )
            return false
        }

        val localSuccess = gatt.setCharacteristicNotification(characteristic, true)
        if (!localSuccess) {
            Log.e(TAG, "setCharacteristicNotification вернул false для $characteristicUuid")
            _gattPreparationState.value = GattPreparationState.Error(
                stepDescription = stepName,
                message = "Не удалось включить локальные уведомления для $characteristicUuid"
            )
            return false
        }

        val cccd = characteristic.getDescriptor(CCCD_UUID)
        if (cccd == null) {
            Log.e(TAG, "Дескриптор CCCD не найден для $characteristicUuid")
            _gattPreparationState.value = GattPreparationState.Error(
                stepDescription = stepName,
                message = "Дескриптор CCCD (0x2902) не найден у характеристики $characteristicUuid"
            )
            return false
        }

        val writeStarted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(
                cccd,
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(cccd)
        }

        if (!writeStarted) {
            _gattPreparationState.value = GattPreparationState.Error(
                stepDescription = stepName,
                message = "Не удалось отправить запись в дескриптор CCCD"
            )
        }

        return writeStarted
    }

    @SuppressLint("MissingPermission")
    private fun startWriteCharacteristic(
        gatt: BluetoothGatt,
        characteristicUuid: UUID,
        data: ByteArray
    ): Boolean {
        val service = gatt.getService(SERVICE_UUID) ?: return false
        val characteristic = service.getCharacteristic(characteristicUuid)
        if (characteristic == null) {
            Log.e(TAG, "Характеристика $characteristicUuid не найдена для записи")
            return false
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                data,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = data
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    private val bluetoothGattCallback = object : BluetoothGattCallback() {

        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            super.onConnectionStateChange(gatt, status, newState)
            _connectionState.value = newState

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.i(TAG, "Подключено к GATT серверу, запрашиваем discoverServices()")
                    _gattPreparationState.value =
                        GattPreparationState.InProgress("Поиск BLE сервисов ESP32...")
                    val discoverStarted = gatt?.discoverServices() ?: false
                    if (!discoverStarted) {
                        _gattPreparationState.value = GattPreparationState.Error(
                            stepDescription = "Поиск BLE сервисов ESP32",
                            gattStatus = status,
                            message = "Не удалось запустить discoverServices()"
                        )
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.i(TAG, "Устройство отключено (status=$status). Освобождаем ресурсы GATT")
                    _lastRssi.value = null
                    pendingOperationCompletion?.complete(BluetoothGatt.GATT_FAILURE)

                    if (status != BluetoothGatt.GATT_SUCCESS &&
                        _gattPreparationState.value is GattPreparationState.InProgress
                    ) {
                        val currentStep =
                            (_gattPreparationState.value as GattPreparationState.InProgress).stepDescription
                        _gattPreparationState.value = GattPreparationState.Error(
                            stepDescription = currentStep,
                            gattStatus = status,
                            message = "Соединение разорвано во время инициализации (код $status)"
                        )
                    } else if (_gattPreparationState.value !is GattPreparationState.Error) {
                        _gattPreparationState.value = GattPreparationState.NotStarted
                    }

                    gatt?.close()
                    if (bluetoothGatt === gatt) {
                        bluetoothGatt = null
                    }
                    BleForegroundService.stop(appContext)
                }
            }
        }

        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            super.onServicesDiscovered(gatt, status)
            if (status != BluetoothGatt.GATT_SUCCESS || gatt == null) {
                Log.e(TAG, "Ошибка обнаружения сервисов: status=$status")
                _gattPreparationState.value = GattPreparationState.Error(
                    stepDescription = "Поиск BLE сервисов ESP32",
                    gattStatus = status,
                    message = "Не удалось получить список сервисов GATT (код $status)"
                )
                return
            }

            if (gatt.getService(SERVICE_UUID) == null) {
                Log.e(TAG, "На устройстве отсутствует целевой сервис $SERVICE_UUID")
                _gattPreparationState.value = GattPreparationState.Error(
                    stepDescription = "Проверка сервиса LoRa",
                    message = "На устройстве не найден сервис Minimal Wi-Fi over LoRa ($SERVICE_UUID)"
                )
                return
            }

            Log.i(TAG, "Сервисы обнаружены. Ставим в очередь подписку на характеристики и смену MTU")

            // Ставим в очередь все операции инициализации — они выполнятся строго друг за другом
            gattOperationChannel.trySend(
                GattOperation.EnableNotification(
                    characteristicUuid = CHARACTERISTIC_NOTIFY_UUID,
                    stepName = "Подписка на прием пакетов (0003)"
                )
            )
            gattOperationChannel.trySend(
                GattOperation.EnableNotification(
                    characteristicUuid = CHARACTERISTIC_LORA_CONFIG_UUID,
                    stepName = "Подписка на конфигурацию LoRa (0004)"
                )
            )
            gattOperationChannel.trySend(
                GattOperation.EnableNotification(
                    characteristicUuid = CHARACTERISTIC_RSSI_NOTIFY_UUID,
                    stepName = "Подписка на уведомления RSSI (0005)"
                )
            )
            gattOperationChannel.trySend(GattOperation.RequestMtu(TARGET_MTU))
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt?,
            descriptor: BluetoothGattDescriptor?,
            status: Int
        ) {
            super.onDescriptorWrite(gatt, descriptor, status)
            val chrUuid = descriptor?.characteristic?.uuid
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "Успешно включены уведомления (CCCD) для характеристики: $chrUuid")
            } else {
                Log.e(TAG, "Ошибка записи дескриптора CCCD для $chrUuid: status=$status")
            }
            pendingOperationCompletion?.complete(status)
        }

        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            super.onMtuChanged(gatt, mtu, status)
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.i(TAG, "MTU успешно изменен на $mtu")
            } else {
                Log.w(TAG, "Не удалось изменить MTU ($mtu), status=$status")
            }

            val prioritySuccess = gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            Log.d(TAG, "Установка CONNECTION_PRIORITY_HIGH: $prioritySuccess")

            pendingOperationCompletion?.complete(status)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            super.onCharacteristicChanged(gatt, characteristic, value)
            handleCharacteristicNotification(characteristic.uuid, value)
        }

        @Deprecated("Deprecated in API 33, kept for API 32 compatibility")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            handleCharacteristicNotification(characteristic.uuid, value)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?,
            status: Int
        ) {
            super.onCharacteristicWrite(gatt, characteristic, status)
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "Успешная запись в характеристику ${characteristic?.uuid}")
            } else {
                Log.e(TAG, "Ошибка записи в характеристику ${characteristic?.uuid}: status=$status")
            }
            pendingOperationCompletion?.complete(status)
        }
    }

    private fun handleCharacteristicNotification(uuid: UUID, value: ByteArray) {
        when (uuid) {
            CHARACTERISTIC_NOTIFY_UUID -> {
                Log.d(TAG, "Получен пакет из 0003: ${value.size} байт")
                _incomingRawPackets.tryEmit(value)
            }
            CHARACTERISTIC_RSSI_NOTIFY_UUID -> {
                val rssiStr = value.decodeToString().trim()
                val rssiValue = rssiStr.toIntOrNull()
                Log.d(TAG, "Получен RSSI из 0005: $rssiStr")
                if (rssiValue != null) {
                    _lastRssi.value = rssiValue
                }
            }
            CHARACTERISTIC_LORA_CONFIG_UUID -> {
                val configMsg = value.decodeToString()
                Log.i(TAG, "Получен ответ конфигурации LoRa из 0004:\n$configMsg")
                _loraConfigResponses.tryEmit(configMsg)
            }
        }
    }

    /**
     * Подключается к выбранному BLE-устройству ESP32.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun connectToDevice(device: BluetoothDevice) {
        // Если уже подключены к другому или тому же GATT — сначала аккуратно закрываем старое соединение
        if (bluetoothGatt != null) {
            try {
                bluetoothGatt?.disconnect()
                bluetoothGatt?.close()
            } catch (_: Exception) {
            }
            bluetoothGatt = null
        }

        _connectedDevice.value = device
        _connectionState.value = BluetoothProfile.STATE_CONNECTING
        _gattPreparationState.value =
            GattPreparationState.InProgress("Установка BLE-соединения с устройством...")

        bluetoothGatt = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN) {
            @Suppress("DEPRECATION")
            device.connectGatt(appContext, false, bluetoothGattCallback, TRANSPORT_LE)
        } else {
            val connectionSettings = BluetoothGattConnectionSettings.Builder().apply {
                setAutoConnectEnabled(false)
                setTransport(TRANSPORT_LE)
            }.build()
            device.connectGatt(
                connectionSettings,
                appContext.mainExecutor,
                bluetoothGattCallback
            )
        }
    }

    /**
     * Переподключается к последнему выбранному устройству.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun reconnect() {
        val device = _connectedDevice.value ?: return
        connectToDevice(device)
    }

    /**
     * Отключается от текущего BLE-устройства и останавливает Foreground Service.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun disconnect() {
        _gattPreparationState.value = GattPreparationState.NotStarted
        _lastRssi.value = null
        try {
            bluetoothGatt?.disconnect()
            bluetoothGatt?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Ошибка при закрытии GATT: ${e.message}")
        } finally {
            bluetoothGatt = null
            _connectionState.value = BluetoothProfile.STATE_DISCONNECTED
            BleForegroundService.stop(appContext)
        }
    }

    /**
     * Ставит пакет в очередь на отправку в характеристику 0002 (CHARACTERISTIC_COMMAND_UUID).
     */
    fun sendPacket(packet: Packet, onResult: ((status: Int) -> Unit)? = null) {
        gattOperationChannel.trySend(
            GattOperation.WriteCharacteristic(
                characteristicUuid = CHARACTERISTIC_COMMAND_UUID,
                data = packet.toBytes(),
                onResult = onResult
            )
        )
    }

    /**
     * Отправляет строку настроек LoRa (или команду "HELP") в характеристику 0004 (CHARACTERISTIC_LORA_CONFIG_UUID).
     */
    fun sendLoraConfiguration(configText: String, onResult: ((status: Int) -> Unit)? = null) {
        gattOperationChannel.trySend(
            GattOperation.WriteCharacteristic(
                characteristicUuid = CHARACTERISTIC_LORA_CONFIG_UUID,
                data = configText.encodeToByteArray(),
                onResult = onResult
            )
        )
    }
}
