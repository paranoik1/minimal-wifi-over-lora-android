package com.paranoik.minimal_wi_fi_over_radio

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattConnectionSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Context.BLUETOOTH_SERVICE
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.app.ActivityCompat.startActivityForResult
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import kotlin.uuid.toKotlinUuid


// data class (аналог в питоне: dataclass)
// Условие - в его первичном конструкторе (внутри круглых скобок) должна быть хотя бы одна переменная
// Вторичный конструктор - определяется в теле класса с помощью constructor с моментальным вызовом первичного конструктора
// через this(parameters)
data class InitState(
    private var isScanning: Boolean = false,
    val foundedBleDevices: List<BluetoothDevice> = listOf()
) {
    fun getIsScanning(): Boolean {
        return isScanning
    }
}

// application нужен для получения нужного Context и при этом не запрашивать Activity Context
// Передавать Activity Context в ViewModel является плохой практикой - при очистке Activity она очищает ресурсы
// и если на context будет ссылаться viewmodel (если он сохранит ссылку на него), то мусорщик не сможет удалить Activity
// И произойдет "утечка памяти", чтобы это ни было
// Утечка памяти - ситуация, когда программа удерживает в памяти ссылки на объекты, которые уже не нужны
// Из за чего сборщик мусора не может удалить объект с памяти
class InitActivityViewModel(application: Application) : AndroidViewModel(application) {
    private var _uiState = MutableStateFlow(InitState())
    val uiState = _uiState.asStateFlow()
    private val handler = Handler(Looper.getMainLooper())
    private var bluetoothManager: BluetoothManager? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    private val appContext = getApplication<Application>()
    private val scanFilters: List<ScanFilter> = listOf(
        ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
    )

    private val scanSettings = ScanSettings.Builder()
        .setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
        .setMatchMode(ScanSettings.CALLBACK_TYPE_FIRST_MATCH)
        .build()

    private val leScanCallback = object : ScanCallback() {
        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            super.onScanResult(callbackType, result)
            // Чтобы подписчик на состояние _uiState получал уведомление об изменении состояния,
            // необходимо менять value, а не просто добавлять новый элемент в список
//            _uiState.value.foundedBleDevices.add(result.device)
            Log.d("BLE_SCAN", result.device.address);
            val scanRecord = result.scanRecord ?: return
            val device = result.device ?: return
            // Иногда scanRecord.serviceUuids возвращают null, а не пустой список
            if (scanRecord.serviceUuids == null) return

            val currentDevices = _uiState.value.foundedBleDevices

            // Проверяем на дубликаты - BLE устройства "рекламируют" себя, отправляя много пакетов
            if (currentDevices.any { device.address == it.address } ) {
                Log.d(
                    "BLE_SCAN",
                    "Устройство уже в списке: ${device.name ?: "Unknown"} (${device.address})"
                )
                return
            }

            Log.i(
                "BLE_SCAN",
                "Новое устройство: ${device.name ?: "Unknown"} (${device.address})"
            )

            // + со списком аналогичен вызову add
            val newFoundedBeDevices = currentDevices + device
            _uiState.value = _uiState.value.copy(foundedBleDevices = newFoundedBeDevices)
        }

        @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
        override fun onScanFailed(errorCode: Int) {
            super.onScanFailed(errorCode)
            this@InitActivityViewModel.stopScanning()
            Log.e("BLE_SCAN", "Ошибка при сканировании: $errorCode")
        }
    }

    fun initBluetooth() {
        if (bluetoothManager != null) {
            return
        }

        bluetoothManager = appContext.getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager!!.adapter
    }

    fun isBluetoothEnabled(): Boolean {
        bluetoothAdapter?.let { return it.isEnabled }
        return false
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    fun startScanning() {
//        Для classic bluetooth
//        val isSuccess = bluetoothManager!!.adapter.startDiscovery()
//        if (!isSuccess) {
//            Log.e("ViewModelBluetooth", "Failed to start discovery")
//            return
//        }

        if (!isBluetoothEnabled())
            throw RuntimeException("Bluetooth должен быть включен перед началом startScanning")

        val bleScanner = bluetoothAdapter!!.bluetoothLeScanner
        bleScanner?.let {
            bleScanner.startScan(scanFilters, scanSettings, leScanCallback)
            handler.postDelayed({ stopScanning() }, 5000)
            // Необходимо менять value значение, чтобы StateFlow уведомлял
            // "подписчиков" о том, что значение было обновлено
            _uiState.value = _uiState.value.copy(isScanning = true, foundedBleDevices = listOf())
        }
    }

    fun isScanning(): Boolean {
        return _uiState.value.getIsScanning()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    fun stopScanning() {
        val bleScanner = bluetoothAdapter!!.bluetoothLeScanner
        bleScanner?.let {
            bleScanner.stopScan(leScanCallback)
        }
        _uiState.value = _uiState.value.copy(isScanning = false)
    }

    @SuppressLint("EmptySuperCall")
    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    override fun onCleared() {
        super.onCleared()
        stopScanning()
        Log.i("ViewModel", "OnCleared")
    }
}