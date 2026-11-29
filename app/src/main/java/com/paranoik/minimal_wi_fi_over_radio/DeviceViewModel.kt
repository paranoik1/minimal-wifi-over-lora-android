package com.paranoik.minimal_wi_fi_over_radio

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothDevice.TRANSPORT_LE
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattConnectionSettings
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID


enum class StatusSending {
    BLE_SENDING, WAIT_ACK, WAIT_FINISH_SESSION, SUCCESS, ERROR, NO_SET
}

data class DeviceState(
    val connectionState: Int = BluetoothProfile.STATE_DISCONNECTED,
    val statusSendingLastCommand: StatusSending = StatusSending.NO_SET,
    val errorStatusCode: Int = 0,
)


const val PROCESS_PKT_TAG = "PROCESS_PACKET"


class DeviceViewModel (application: Application) : AndroidViewModel(application) {
    private var bluetoothGatt: BluetoothGatt? = null
    private var _deviceState = MutableStateFlow(DeviceState())
    val deviceState = _deviceState.asStateFlow()
    private val appContext = getApplication<Application>()
    val responseCompiler = ResponseCompiler(application.appContainer.compressionHelper)

//    private val _receivedPackets = MutableSharedFlow<Packet>(
//        replay = 0,
//        extraBufferCapacity = 100,
//        onBufferOverflow = BufferOverflow.DROP_OLDEST
//    )
//    val receivedPackets = _receivedPackets.asSharedFlow()
    private val receivedPacketsHashes: MutableList<Int> = mutableListOf()
    private val packetsChannel = Channel<Packet>(capacity = 200)

    private val userId = 1u;

    init {
        viewModelScope.launch(Dispatchers.Default) {
            for (pkt in packetsChannel) {
                processPacket(pkt)
                if (responseCompiler.responseState.value.isFinal)
                    _deviceState.value = _deviceState.value.copy(
                        statusSendingLastCommand = StatusSending.SUCCESS
                    )
            }
        }
    }

    private fun processPacket(pkt: Packet) {
        if (pkt.userId != userId) {
            Log.d(PROCESS_PKT_TAG, "Получен пакет другого" +
                    " пользователя, отбрасываем: userId=${pkt.userId}")
            return
        }

        if (receivedPacketsHashes.contains(pkt.hashCode())) {
            Log.d(PROCESS_PKT_TAG, "Получен дубликат, отбрасываем...")
            return
        }

        receivedPacketsHashes.add(pkt.hashCode())

        if (pkt.msgType == MessageType.ACK_SERVER) {
            Log.d(PROCESS_PKT_TAG, "Получен ACK от сервера, ожидаем получение пакетов")
            _deviceState.value = _deviceState.value.copy(
                statusSendingLastCommand = StatusSending.WAIT_FINISH_SESSION
            )
            return
        }

        Log.d(PROCESS_PKT_TAG, "Получен пакет - $pkt")

//            _receivedPackets.tryEmit(pkt)
//        receivedResponsePacketsIds.add(pkt.pktId)
        responseCompiler.addPacket(pkt)
    }

    private val bluetoothGattCallback = object : BluetoothGattCallback() {
        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            super.onMtuChanged(gatt, mtu, status)

            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d("MTU_CHANGE", "MTU $mtu")
            } else {
                Log.d("MTU_CHANGE", "Не удачное изменение MTU (${mtu}) -> $status")
            }

            val success = gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            if (success) {
                Log.d("BLE_GATT", "Успешная смена приоритета подключения")
            } else {
                Log.e("BLE_GATT", "Произошла Ошибка при смене приоритета подключения")
            }
        }

        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        override fun onDescriptorWrite(
            gatt: BluetoothGatt?,
            descriptor: BluetoothGattDescriptor?,
            status: Int
        ) {
            super.onDescriptorWrite(gatt, descriptor, status)

            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.d("DESCRIPTOR_WRITE", "Не удалось включить notify -> $status")
            }
            // Запрашиваем нужный MTU
            gatt?.requestMtu(250)
        }

        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            super.onConnectionStateChange(gatt, status, newState)

            _deviceState.value = _deviceState.value.copy(
                connectionState = newState
            )

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    // Получаем сервисы BLE GATT
                    // (результат операции получаем в callback onServicesDiscovered)
                    gatt?.discoverServices()
                    Log.d(
                        "BLE_CONN",
                        "Успешное подключение, запрос на получение сервисов"
                    )
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.d(
                        "BLE_CONN",
                        "Устройство отключено... Освобождаем ресурсы"
                    )
                    gatt?.close()
                    bluetoothGatt = null
                }
                else -> {
                    Log.d("BLE_CONN", "Непонятное состояние: $newState")
                }
            }
        }

        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            super.onServicesDiscovered(gatt, status)
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.d("BLE_GATT", "Ошибка обнаружения сервисов: $status")
                return
            }

            Log.d("BLE_GATT", "Сервисы успешно найдены")
            val service = gatt?.getService(SERVICE_UUID)
            val characteristic = service?.getCharacteristic(CHARACTERISTIC_NOTIFY_UUID)
                ?: throw RuntimeException(
                    "Не найдена характеристика для получения уведомлений"
                )

            // Подписываемся на уведомление характеристики
            gatt.setCharacteristicNotification(characteristic, true)

            val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
            val cccd = characteristic.getDescriptor(cccdUuid)
            if (cccd == null) {
                Log.e("BLE_GATT", "CCCD не найден в характеристике уведомлений")
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            Log.d("Change", "Пакет: ${value.size}B")
            super.onCharacteristicChanged(gatt, characteristic, value)
            val pkt = Packet.fromBytes(value)
            packetsChannel.trySend(pkt)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?,
            status: Int
        ) {
            super.onCharacteristicWrite(gatt, characteristic, status)

            if (status != BluetoothGatt.GATT_SUCCESS) {
                _deviceState.value = _deviceState.value.copy(
                    statusSendingLastCommand = StatusSending.ERROR,
                    errorStatusCode = status
                )
                return
            }

            Log.d("GAT_WRITE", "Успешная запись характеристики")
            _deviceState.value = _deviceState.value.copy(
                statusSendingLastCommand = StatusSending.WAIT_ACK,
                errorStatusCode = 0
            )
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun connectToDevice(device: BluetoothDevice) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN) {
            @Suppress("DEPRECATION")
            bluetoothGatt = device.connectGatt(appContext, false, bluetoothGattCallback)
            return
        }

        val connectionSettings = BluetoothGattConnectionSettings.Builder().apply {
            setAutoConnectEnabled(false)
            // Подключаться по BLE
            setTransport(TRANSPORT_LE)
        }.build()
        // Executor нужен для того, чтобы была возможность запустить callback в отдельном потоке
        bluetoothGatt = device.connectGatt(
            connectionSettings,
            appContext.mainExecutor,
            bluetoothGattCallback
        )
    }

    @RequiresPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
    fun sendCommand(command: String) {
        _deviceState.value = _deviceState.value.copy(
            statusSendingLastCommand = StatusSending.BLE_SENDING
        )
        val packet = createMsgRequestPacket(command.toByteArray())
        sendPacketToDevice(packet)
    }

    @SuppressLint("MissingPermission")
    private fun sendPacketToDevice(packet: Packet) {
        val pktRaw = packet.toBytes()

        bluetoothGatt?.let {
            val service = bluetoothGatt?.getService(SERVICE_UUID)
            val characteristic = service?.getCharacteristic(CHARACTERISTIC_COMMAND_UUID)
                ?: throw RuntimeException("Не найдена характеристика для отправки команд")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // writeType - позволяет задать поведение после заполнения характеристики
                // получать или не получать ответ, или включить подпись доверия (WRITE_TYPE_SIGNED)
                bluetoothGatt?.writeCharacteristic(
                    characteristic,
                    pktRaw,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                return
            }

            @Suppress("DEPRECATION")
            characteristic.value = pktRaw
            @Suppress("DEPRECATION")
            bluetoothGatt?.writeCharacteristic(characteristic)
        }
    }

    private fun createMsgRequestPacket(payload: ByteArray): Packet {
//        val ecnryptPayload
        return Packet(
            userId,
            MessageType.MSG_REQUEST,
            0u,
            0u,
            0u,
            payload
        )
    }
}