package com.paranoik.minimal_wi_fi_over_radio

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import androidx.annotation.RequiresPermission
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.StateFlow

/**
 * ViewModel стартового экрана выбора и поиска клиентского устройства ESP32.
 *
 * Не хранит в себе низкоуровневых BLE-объектов, а делегирует всю работу
 * синглтонам из AppContainer:
 * - BleScannerManager (сканирование эфира по SERVICE_UUID)
 * - SavedDevicesRepository (список ранее подключенных ESP32)
 * - BleConnectionManager (инициация подключения к выбранному устройству)
 */
class InitActivityViewModel(application: Application) : AndroidViewModel(application) {

    private val container = application.appContainer
    private val scannerManager = container.bleScannerManager
    private val savedDevicesRepo = container.savedDevicesRepository
    private val connectionManager = container.bleConnectionManager
    private val credentialsRepo = container.credentialsRepository

    // Учётные данные из QR-кода: null означает, что нужен онбординг со сканированием
    val credentials: StateFlow<UserCredentials?> = credentialsRepo.credentials

    // Состояние активного сканирования
    val isScanning: StateFlow<Boolean> = scannerManager.isScanning

    // Устройства, найденные в радиоэфире в ходе текущего сканирования
    val foundDevices: StateFlow<List<BluetoothDevice>> = scannerManager.foundDevices

    // Ранее подключенные устройства из локального хранилища
    val savedDevices: StateFlow<List<SavedBleDevice>> = savedDevicesRepo.savedDevices

    fun isBluetoothEnabled(): Boolean {
        return scannerManager.isBluetoothEnabled()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    fun startScanning() {
        scannerManager.startScanning()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    fun stopScanning() {
        scannerManager.stopScanning()
    }

    /**
     * Удаляет устройство из списка ранее сохраненных.
     */
    fun removeSavedDevice(address: String) {
        savedDevicesRepo.removeDevice(address)
    }

    /**
     * Вызывается при выборе устройства из списка найденных в эфире.
     * Останавливает сканирование и запускает подключение в BleConnectionManager.
     */
    @RequiresPermission(allOf = [Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT])
    fun connectToScannedDevice(device: BluetoothDevice) {
        scannerManager.stopScanning()
        connectionManager.connectToDevice(device)
    }

    /**
     * Вызывается при выборе ранее сохраненного устройства.
     * Получает BluetoothDevice напрямую по MAC-адресу без сканирования и запускает подключение.
     * Возвращает BluetoothDevice, если адрес валиден, или null в случае ошибки.
     */
    @RequiresPermission(allOf = [Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT])
    fun connectToSavedDevice(savedDevice: SavedBleDevice): BluetoothDevice? {
        scannerManager.stopScanning()
        val device = scannerManager.getDeviceByAddress(savedDevice.address) ?: return null
        connectionManager.connectToDevice(device)
        return device
    }
}
