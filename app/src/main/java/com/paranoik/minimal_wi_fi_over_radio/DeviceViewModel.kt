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
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor


enum class StatusSending {
    SENDING, SUCCESS, ERROR, NO_SET
}

data class DeviceState(
    val connectionState: Int = BluetoothProfile.STATE_DISCONNECTED,
    val statusSendingLastCommand: StatusSending = StatusSending.NO_SET,
    val errorStatusCode: Int = 0,
)


class DeviceViewModel (application: Application) : AndroidViewModel(application) {
    private var bluetoothGatt: BluetoothGatt? = null
    private var _deviceState = MutableStateFlow(DeviceState())
    val deviceState = _deviceState.asStateFlow()
    private val appContext = getApplication<Application>()

    private val _receivedPackets = MutableSharedFlow<Packet>(
        replay = 0,
        extraBufferCapacity = 50,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val receivedPackets = _receivedPackets.asSharedFlow()

    private val userId = 1u;

    private val bluetoothGattCallback = object : BluetoothGattCallback() {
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
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            super.onCharacteristicChanged(gatt, characteristic, value)
            val pkt = Packet.fromBytes(value)
            if (pkt.userId != userId) {
                Log.d("NOTIFY_BLE", "Получен пакет другого" +
                        " пользователя, отбрасываем: userId=${pkt.userId}")
                return
            }
            _receivedPackets.tryEmit(pkt)
            Log.d("NOTIFY_BLE", "Сообщение: ${pkt.msgType.name}")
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
                statusSendingLastCommand = StatusSending.SUCCESS,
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
            statusSendingLastCommand = StatusSending.SENDING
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
        }
    }

    private fun createMsgRequestPacket(payload: ByteArray): Packet {
//        val ecnryptPayload
        return Packet(
            1u,
            MessageType.MSG_REQUEST,
            0u,
            0u,
            0u,
            payload
        )
    }
}