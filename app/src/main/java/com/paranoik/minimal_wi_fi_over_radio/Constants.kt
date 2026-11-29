package com.paranoik.minimal_wi_fi_over_radio

import java.util.UUID

// Основной BLE сервис ESP32
val SERVICE_UUID: UUID = UUID.fromString("550e8400-e29b-41d4-a716-446655440001")

// Характеристика для отправки пакетов от клиента (Write)
val CHARACTERISTIC_COMMAND_UUID: UUID = UUID.fromString("550e8400-e29b-41d4-a716-446655440002")

// Характеристика для получения ответных пакетов от сервера (Notify | Read)
val CHARACTERISTIC_NOTIFY_UUID: UUID = UUID.fromString("550e8400-e29b-41d4-a716-446655440003")

// Характеристика для настройки параметров LoRa модуля и запроса HELP (Write | Read | Notify)
val CHARACTERISTIC_LORA_CONFIG_UUID: UUID = UUID.fromString("550e8400-e29b-41d4-a716-446655440004")

// Характеристика для периодического получения RSSI последнего пакета (Notify | Read)
val CHARACTERISTIC_RSSI_NOTIFY_UUID: UUID = UUID.fromString("550e8400-e29b-41d4-a716-446655440005")

// Стандартный дескриптор Client Characteristic Configuration (CCCD) для включения Notify
val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
