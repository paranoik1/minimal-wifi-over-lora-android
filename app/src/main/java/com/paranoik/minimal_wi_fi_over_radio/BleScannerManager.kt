package com.paranoik.minimal_wi_fi_over_radio

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/**
 * Синглтон-менеджер для поиска клиентских устройств ESP32 по BLE.
 * Фильтрует эфир по нашему SERVICE_UUID и предоставляет список найденных устройств через StateFlow.
 */
class BleScannerManager(
    context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "BLE_SCANNER"
        private const val SCAN_TIMEOUT_MS = 7_000L
    }

    private val appContext = context.applicationContext
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _foundDevices = MutableStateFlow<List<BluetoothDevice>>(emptyList())
    val foundDevices: StateFlow<List<BluetoothDevice>> = _foundDevices.asStateFlow()

    private var scanTimeoutJob: Job? = null

    private val scanFilters: List<ScanFilter> = listOf(
        ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
    )

    private val scanSettings: ScanSettings = ScanSettings.Builder()
        .setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        .build()

    private val leScanCallback = object : ScanCallback() {
        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            super.onScanResult(callbackType, result)
            val device = result.device ?: return

            val currentDevices = _foundDevices.value
            if (currentDevices.any { it.address.equals(device.address, ignoreCase = true) }) {
                return
            }

            Log.i(TAG, "Найдено новое устройство: ${device.name ?: "Unknown"} (${device.address})")
            _foundDevices.value = currentDevices + device
        }

        @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
        override fun onScanFailed(errorCode: Int) {
            super.onScanFailed(errorCode)
            Log.e(TAG, "Ошибка при сканировании BLE: errorCode=$errorCode")
            stopScanning()
        }
    }

    fun isBluetoothEnabled(): Boolean {
        return bluetoothAdapter?.isEnabled == true
    }

    /**
     * Получает объект BluetoothDevice напрямую по MAC-адресу.
     * Используется для быстрого подключения к ранее сохраненным устройствам без сканирования.
     */
    fun getDeviceByAddress(address: String): BluetoothDevice? {
        return try {
            bluetoothAdapter?.getRemoteDevice(address.uppercase())
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Некорректный MAC-адрес: $address", e)
            null
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    fun startScanning() {
        if (!isBluetoothEnabled()) {
            Log.w(TAG, "Попытка начать сканирование при выключенном Bluetooth")
            return
        }
        if (_isScanning.value) return

        val scanner = bluetoothAdapter?.bluetoothLeScanner ?: return
        _foundDevices.value = emptyList()
        _isScanning.value = true

        scanner.startScan(scanFilters, scanSettings, leScanCallback)
        Log.d(TAG, "BLE сканирование запущено")

        scanTimeoutJob?.cancel()
        scanTimeoutJob = scope.launch {
            delay(SCAN_TIMEOUT_MS.milliseconds)
            stopScanning()
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    fun stopScanning() {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null

        if (!_isScanning.value) return
        _isScanning.value = false

        try {
            if (isBluetoothEnabled()) {
                bluetoothAdapter?.bluetoothLeScanner?.stopScan(leScanCallback)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ошибка при остановке сканирования: ${e.message}")
        }
        Log.d(TAG, "BLE сканирование остановлено")
    }
}
