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

    private data class NotificationSnapshot(
        val deviceName: String,
        val rssi: Int?,
        val sessionId: UInt,
        val progress: String
    )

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
        val container = applicationContext.appContainer
        val bleManager = container.bleConnectionManager
        val sessionManager = container.loraSessionManager
        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        stateCollectorJob = serviceScope.launch {
            // combine создает такой flow, который будет реагировать на изменение одного из StateFlow
            // указанных в аргументах функции. Последним аргументом функции является функция
            // преобразования значений StateFlow в один объект, так как collect action
            // принимает лишь 1 аргумент и не может принять сразу несколько значений
            combine(
                bleManager.connectedDevice,
                bleManager.lastRssi,
                sessionManager.selectedSessionState,
                sessionManager.selectedSessionId
            ) { device, rssi, session, sessionId ->
                // runCatching нужен для удобной обработки ошибки (BluetoothDevice.name можно получить только с определенными правами)
                // именно поэтому мы можем здесь получить SecurityException. runCatching возвращает объект Result,
                // который может быть создан с помощью success метода (когда вызов внутри runCatching прошел успешно) или failure (когда произошла ошибка).
                // У Result есть метод getOrNull который возвращает значение, если прошел успешный вызов и Null, когда произошла ошибка
                val name = runCatching { device?.name }.getOrNull()
                    ?: device?.address
                    ?: "ESP32 LoRa"

                NotificationSnapshot(
                    deviceName = name,
                    rssi = rssi,
                    sessionId = sessionId,
                    progress = session.progressSummary()
                )
            }.collect { snapshot ->
                val updated = buildNotification(
                    deviceName = snapshot.deviceName,
                    rssi = snapshot.rssi,
                    progressText = "Сессия #${snapshot.sessionId} • ${snapshot.progress}"
                )
                notificationManager.notify(NOTIFICATION_ID, updated)
            }
        }
    }

    private fun buildNotification(
        deviceName: String,
        rssi: Int?,
        progressText: String = ""
    ): Notification {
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

        val contentParts = buildList {
            if (progressText.isNotBlank()) add(progressText)
            add(if (rssi != null) "RSSI: $rssi dBm" else "RSSI: —")
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Подключено к $deviceName")
            .setContentText(contentParts.joinToString(" • "))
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
