package com.paranoik.minimal_wi_fi_over_radio

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import androidx.annotation.RequiresPermission
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Модель параметров настройки LoRa модуля для отправки по BLE в характеристику 0004.
 * Все поля строковые (пустые поля при отправке игнорируются, чтобы можно было менять
 * как все настройки сразу, так и только один конкретный параметр).
 */
data class LoraSettingsInput(
    val sf: String = "",
    val bw: String = "",
    val cr: String = "",
    val levelAirRate: String = "",
    val power: String = "",
    val freq: String = ""
) {
    /**
     * Формирует строку настроек в формате "KEY=VALUE\n", который ожидает функция
     * apply_settings_list в прошивке ESP32 (esp-client-node/main/settings_lora.cpp).
     */
    fun toBleConfigPayload(): String {
        return buildString {
            if (sf.isNotBlank()) append("SF=${sf.trim()}\n")
            if (bw.isNotBlank()) append("BW=${bw.trim()}\n")
            if (cr.isNotBlank()) append("CR=${cr.trim()}\n")
            if (levelAirRate.isNotBlank()) append("LEVEL_AIR_RATE=${levelAirRate.trim()}\n")
            if (power.isNotBlank()) append("POWER=${power.trim()}\n")
            if (freq.isNotBlank()) append("FREQ=${freq.trim()}\n")
        }
    }

    val hasAnyValue: Boolean
        get() = sf.isNotBlank() ||
                bw.isNotBlank() ||
                cr.isNotBlank() ||
                levelAirRate.isNotBlank() ||
                power.isNotBlank() ||
                freq.isNotBlank()

    /**
     * Проверяет, что все заполненные поля имеют допустимые значения
     * (например, если пользователь начал вводить SF = "1" для "10..12", но не дописал вторую цифру).
     */
    val isValid: Boolean
        get() {
            if (sf.isNotBlank()) {
                val sfNum = sf.trim().toIntOrNull()
                if (sfNum == null || sfNum !in 7..12) return false
            }
            if (cr.isNotBlank()) {
                val crNum = cr.trim().toIntOrNull()
                if (crNum == null || crNum !in 5..8) return false
            }
            return true
        }
}

/**
 * ViewModel экрана работы с клиентским устройством ESP32 (DeviceControlActivity).
 *
 * Связывает UI с синглтонами из AppContainer:
 * - BleConnectionManager (состояние BLE, подготовка GATT, RSSI, настройка LoRa модуля)
 * - LoraSessionManager (отправка команд/URL, прогресс сессии, сборка чанков ответа, блокировка настроек)
 */
class DeviceViewModel(application: Application) : AndroidViewModel(application) {

    private val container = application.appContainer
    private val bleManager = container.bleConnectionManager
    private val sessionManager = container.loraSessionManager

    // Текущее подключенное (или подключаемое) BLE устройство
    val connectedDevice: StateFlow<BluetoothDevice?> = bleManager.connectedDevice

    // Физический статус BLE соединения (STATE_DISCONNECTED, STATE_CONNECTING, STATE_CONNECTED)
    val connectionState: StateFlow<Int> = bleManager.connectionState

    // Детальный статус подготовки GATT (NotStarted, InProgress, Ready, Error)
    val gattPreparationState: StateFlow<GattPreparationState> = bleManager.gattPreparationState

    // Уровень сигнала последнего принятого LoRa-пакета (приходит от ESP32 по таймеру в 0005)
    val lastRssi: StateFlow<Int?> = bleManager.lastRssi

    // Сессия, выбранная пользователем (в MVP — основная #0)
    val selectedSessionId: StateFlow<UInt> = sessionManager.selectedSessionId

    // Состояние выбранной сессии: прогресс приема и собранные чанки
    val sessionState: StateFlow<LoraSessionState> = sessionManager.selectedSessionState

    // Флаг активной передачи/приема данных (когда true — кнопка настроек LoRa заблокирована)
    val isTransferActive: StateFlow<Boolean> = sessionManager.isAnyTransferActive

    // Ответ от ESP32 на команды конфигурации LoRa или запрос "HELP" (из характеристики 0004)
    private val _loraConfigStatusText = MutableStateFlow("")
    val loraConfigStatusText: StateFlow<String> = _loraConfigStatusText.asStateFlow()

    private val _isSendingLoraConfig = MutableStateFlow(false)
    val isSendingLoraConfig: StateFlow<Boolean> = _isSendingLoraConfig.asStateFlow()

    init {
        // Слушаем ответы от характеристики конфигурации LoRa (0004)
        viewModelScope.launch {
            bleManager.loraConfigResponses.collect { responseText ->
                _isSendingLoraConfig.value = false
                _loraConfigStatusText.value = responseText.trim()
            }
        }
    }

    /**
     * Повторное подключение к текущему устройству (при обрыве связи или ошибке инициализации GATT).
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun reconnect() {
        bleManager.reconnect()
    }

    /**
     * Отключение от устройства при выходе с экрана.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun disconnect() {
        sessionManager.cancelSession(sessionManager.selectedSessionId.value)
        bleManager.disconnect()
    }

    /**
     * Выбирает сессию, прогресс которой показывается на экране и в уведомлении.
     * В MVP используется основная сессия #0; в будущем — сессия загрузки картинки.
     */
    fun selectSession(sessionId: UInt) {
        sessionManager.selectSession(sessionId)
    }

    /**
     * Отправляет введенную пользователем команду или URL страницы в выбранной сессии.
     * Тип ожидаемого ответа (MARKDOWN для URL, TEXT для остальных команд) определяется автоматически.
     *
     * @param requestFullCompressed если true — просим сервер сжать весь ответ целиком
     */
    fun sendCommand(commandOrUrl: String, requestFullCompressed: Boolean = false) {
        sessionManager.startRequest(
            payloadText = commandOrUrl,
            sessionId = sessionManager.selectedSessionId.value,
            requestFullCompressed = requestFullCompressed
        )
    }

    /**
     * Отменяет текущую активную сессию ожидания/приема пакетов.
     */
    fun cancelCurrentTransfer() {
        sessionManager.cancelSession(sessionManager.selectedSessionId.value)
    }

    /**
     * Запрашивает у ESP32 текущие настройки LoRa модуля (отправляет команду "HELP" в 0004).
     */
    fun requestLoraHelpConfig() {
        if (isTransferActive.value) return
        _isSendingLoraConfig.value = true
        _loraConfigStatusText.value = "Запрос текущей конфигурации (HELP)..."

        bleManager.sendLoraConfiguration("HELP") { status ->
            if (status != BluetoothGatt.GATT_SUCCESS) {
                _isSendingLoraConfig.value = false
                _loraConfigStatusText.value = "Ошибка отправки HELP по BLE (код GATT: $status)"
            }
        }
    }

    /**
     * Отправляет новые настройки LoRa модуля (SF, BW, CR, LEVEL_AIR_RATE, POWER, FREQ) по BLE в 0004.
     */
    fun sendLoraSettings(settings: LoraSettingsInput) {
        if (isTransferActive.value) {
            _loraConfigStatusText.value = "Нельзя менять настройки LoRa во время приема данных!"
            return
        }

        val payload = settings.toBleConfigPayload()
        if (payload.isBlank()) {
            _loraConfigStatusText.value = "Заполните хотя бы один параметр для отправки"
            return
        }

        _isSendingLoraConfig.value = true
        _loraConfigStatusText.value = "Отправка настроек на ESP32..."

        bleManager.sendLoraConfiguration(payload) { status ->
            if (status != BluetoothGatt.GATT_SUCCESS) {
                _isSendingLoraConfig.value = false
                _loraConfigStatusText.value = "Ошибка записи настроек по BLE (код GATT: $status)"
            }
        }
    }

    fun clearLoraConfigStatus() {
        _loraConfigStatusText.value = ""
    }
}
