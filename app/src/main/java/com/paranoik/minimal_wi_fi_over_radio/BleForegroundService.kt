package com.paranoik.minimal_wi_fi_over_radio

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Foreground Service для удержания BLE-соединения и работы таймеров LoRa-сессий в фоновом режиме.
 *
 * Когда пользователь сворачивает приложение или блокирует экран телефона во время долгой
 * загрузки страницы по LoRa, этот сервис предотвращает заморозку процесса со стороны ОС Android.
 */
class BleForegroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "ble_lora_connection_channel"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, BleForegroundService::class.java)
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, BleForegroundService::class.java)
            try {
                context.stopService(intent)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateCollectorJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val initialNotification = buildNotification(
            deviceName = "ESP32 LoRa",
            rssi = null
        )

        startForeground(
            NOTIFICATION_ID,
            initialNotification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        )

        observeBleState()
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun observeBleState() {
        if (stateCollectorJob != null) return
        val bleManager = applicationContext.appContainer.bleConnectionManager
        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        stateCollectorJob = serviceScope.launch {
            // combine создает такой flow, который будет реагировать на изменение одного из StateFlow
            // указанных в аргументах функции. Последним аргументов функции является функция
            // преобразования двух значений StateFlow в пару (tuple) - это нужно, так как collect action
            // принимает лишь 1 аргумент и не может принять сразу два значения
            combine(
                bleManager.connectedDevice,
                bleManager.lastRssi
            ) { device, rssi ->
                // runCatching нужен для удобной обработки ошибки (BluetoothDevice.name можно плучить только с определенным правами)
                // именно поэтому мы можем здесь получить SecurityException. runCatchin возвращает объект Result,
                // который может быть создан с помощью success метода (когда вызов внутри runCatching прошел успешно) или failure (когда произошла ошибка).
                // У Result есть метод getOrNull который возвращает значение, если прошел успешный вызов и Null, когда произошла ошибка
                val name = runCatching { device?.name }.getOrNull()
                    ?: device?.address
                    ?: "ESP32 LoRa"
                name to rssi
            }.collect { (deviceName, rssi) ->
                val updated = buildNotification(deviceName = deviceName, rssi = rssi)
                notificationManager.notify(NOTIFICATION_ID, updated)
            }
        }
    }

    private fun buildNotification(deviceName: String, rssi: Int?): Notification {
        // intent, который будет вызван при нажатии на строку уведомления
        // в данном случае откроется Activity экран DeviceControlActivity
        val openAppIntent = Intent(this, DeviceControlActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val rssiText = if (rssi != null) "RSSI: $rssi dBm" else "Ожидание пакетов..."

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Подключено к $deviceName")
            .setContentText("LoRa канал активен • $rssiText")
            .setOngoing(true) // Не может быть удалено пользователем со шторки (свайпом в право)
            .setOnlyAlertOnce(true) // не издавать звуков и вибраций (только при первом появлении)
            .setContentIntent(pendingIntent) // intent, который будет вызван при нажатии на строку уведомления
            // показать уведомление сразу после старта Foreground Service
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "BLE соединение с ESP32 LoRa",
            NotificationManager.IMPORTANCE_LOW // без звука и вибраций
        ).apply {
            description = "Отображает статус активного подключения к клиентскому модулю ESP32"
            setShowBadge(false)
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        stateCollectorJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
