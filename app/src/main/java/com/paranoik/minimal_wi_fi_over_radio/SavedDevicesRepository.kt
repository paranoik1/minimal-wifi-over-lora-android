package com.paranoik.minimal_wi_fi_over_radio

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import androidx.core.content.edit

/**
 * Модель ранее найденного / подключенного BLE-устройства ESP32.
 *
 * @property address MAC-адрес устройства (например, "AA:BB:CC:11:22:33")
 * @property name имя устройства (например, "Mini_Wi-Fi_over_LoRa")
 * @property lastConnectedTime время последнего успешного подключения (в мс) для сортировки
 */
data class SavedBleDevice(
    val address: String,
    val name: String,
    val lastConnectedTime: Long = System.currentTimeMillis()
)

/**
 * Репозиторий для сохранения и загрузки списка ранее подключенных клиентских устройств ESP32.
 * Позволяет пользователю на стартовом экране сразу выбрать знакомое устройство
 * и переподключиться к нему по MAC-адресу без повторного запуска BLE-сканирования.
 */
class SavedDevicesRepository(context: Context) {

    companion object {
        private const val PREFS_NAME = "saved_ble_devices_prefs"
        private const val KEY_DEVICES_JSON = "saved_devices_json"
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _savedDevices = MutableStateFlow(loadDevicesFromPrefs())
    val savedDevices: StateFlow<List<SavedBleDevice>> = _savedDevices.asStateFlow()

    /**
     * Сохраняет устройство или обновляет его имя и время последнего подключения,
     * перемещая его на первое место в списке.
     */
    @Synchronized
    fun saveOrUpdateDevice(address: String, name: String?) {
        val currentList = _savedDevices.value.toMutableList()
        val existingIndex = currentList.indexOfFirst { it.address.equals(address, ignoreCase = true) }

        val resolvedName = when {
            !name.isNullOrBlank() -> name
            existingIndex >= 0 -> currentList[existingIndex].name
            else -> "ESP32 LoRa Node"
        }

        val updatedDevice = SavedBleDevice(
            address = address.uppercase(),
            name = resolvedName,
            lastConnectedTime = System.currentTimeMillis()
        )

        if (existingIndex >= 0) {
            currentList.removeAt(existingIndex)
        }

        // Добавляем в начало списка (самые недавние — сверху)
        currentList.add(0, updatedDevice)

        persistDevices(currentList)
        _savedDevices.value = currentList
    }

    /**
     * Удаляет устройство из списка сохраненных по MAC-адресу.
     */
    @Synchronized
    fun removeDevice(address: String) {
        val updatedList = _savedDevices.value.filterNot {
            it.address.equals(address, ignoreCase = true)
        }
        persistDevices(updatedList)
        _savedDevices.value = updatedList
    }

    private fun loadDevicesFromPrefs(): List<SavedBleDevice> {
        val rawJson = prefs.getString(KEY_DEVICES_JSON, null) ?: return emptyList()
        return try {
            val jsonArray = JSONArray(rawJson)
            val result = mutableListOf<SavedBleDevice>()
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                val address = obj.optString("address")
                val name = obj.optString("name", "ESP32 LoRa Node")
                val timestamp = obj.optLong("lastConnectedTime", 0L)

                if (address.isNotBlank()) {
                    result.add(
                        SavedBleDevice(address, name, timestamp)
                    )
                }
            }
            result.sortedByDescending { it.lastConnectedTime }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun persistDevices(devices: List<SavedBleDevice>) {
        val jsonArray = JSONArray()
        for (device in devices) {
            val obj = JSONObject().apply {
                put("address", device.address)
                put("name", device.name)
                put("lastConnectedTime", device.lastConnectedTime)
            }
            jsonArray.put(obj)
        }
        prefs.edit {
            putString(KEY_DEVICES_JSON, jsonArray.toString())
        }
    }
}
