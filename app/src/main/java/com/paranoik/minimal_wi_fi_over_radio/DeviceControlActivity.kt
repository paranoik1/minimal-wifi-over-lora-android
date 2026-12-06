package com.paranoik.minimal_wi_fi_over_radio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothProfile
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.modifier.modifierLocalConsumer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.paranoik.minimal_wi_fi_over_radio.ui.theme.MinimalWiFiOverRadioTheme
import dev.jeziellago.compose.markdowntext.MarkdownText
import java.util.Locale
import kotlinx.coroutines.delay

class DeviceControlActivity : ComponentActivity() {

    private lateinit var viewModel: DeviceViewModel

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        viewModel = ViewModelProvider(this)[DeviceViewModel::class.java]

        setContent {
            MinimalWiFiOverRadioTheme {
                val connectedDevice by viewModel.connectedDevice.collectAsStateWithLifecycle()
                val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
                val gattPrepState by viewModel.gattPreparationState.collectAsStateWithLifecycle()
                val lastRssi by viewModel.lastRssi.collectAsStateWithLifecycle()
                val sessionState by viewModel.sessionState.collectAsStateWithLifecycle()
                val isTransferActive by viewModel.isTransferActive.collectAsStateWithLifecycle()
                val loraConfigStatus by viewModel.loraConfigStatusText.collectAsStateWithLifecycle()
                val isSendingLoraConfig by viewModel.isSendingLoraConfig.collectAsStateWithLifecycle()

                val deviceName = runCatching { connectedDevice?.name }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "ESP32 LoRa Node"
                val deviceAddress = connectedDevice?.address ?: ""

                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    DeviceControlScreen(
                        modifier = Modifier.padding(innerPadding),
                        deviceName = deviceName,
                        deviceAddress = deviceAddress,
                        connectionState = connectionState,
                        gattPrepState = gattPrepState,
                        lastRssi = lastRssi,
                        sessionState = sessionState,
                        isTransferActive = isTransferActive,
                        loraConfigStatus = loraConfigStatus,
                        isSendingLoraConfig = isSendingLoraConfig,
                        onNavigateBack = {
                            viewModel.disconnect()
                            finish()
                        },
                        onReconnect = {
                            viewModel.reconnect()
                        },
                        onSendCommand = { commandText, requestFullCompressed ->
                            viewModel.sendCommand(commandText, requestFullCompressed)
                        },
                        onCancelTransfer = {
                            viewModel.cancelCurrentTransfer()
                        },
                        onRequestLoraHelp = {
                            viewModel.requestLoraHelpConfig()
                        },
                        onApplyLoraSettings = { settingsInput ->
                            viewModel.sendLoraSettings(settingsInput)
                        }
                    )
                }
            }
        }
    }
}

@Composable
fun DeviceControlScreen(
    modifier: Modifier = Modifier,
    deviceName: String,
    deviceAddress: String,
    connectionState: Int,
    gattPrepState: GattPreparationState,
    lastRssi: Int?,
    sessionState: LoraSessionState,
    isTransferActive: Boolean,
    loraConfigStatus: String,
    isSendingLoraConfig: Boolean,
    onNavigateBack: () -> Unit,
    onReconnect: () -> Unit,
    onSendCommand: (String, Boolean) -> Unit,
    onCancelTransfer: () -> Unit,
    onRequestLoraHelp: () -> Unit,
    onApplyLoraSettings: (LoraSettingsInput) -> Unit
) {
    var showSettingsDialog by rememberSaveable { mutableStateOf(false) }
    var isResponseMaximized by rememberSaveable { mutableStateOf(false) }
    val isGattReady = connectionState == BluetoothProfile.STATE_CONNECTED &&
            gattPrepState is GattPreparationState.Ready

    // Кнопка настроек активна только когда GATT готов И НЕ идет прием/передача данных
    val isSettingsButtonEnabled = isGattReady && !isTransferActive

    // Если во время открытого окна настроек вдруг началась передача данных — закрываем окно
    LaunchedEffect(isTransferActive) {
        if (isTransferActive && showSettingsDialog) {
            showSettingsDialog = false
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        // 1. Верхняя панель: Назад, Имя устройства, RSSI и кнопка Настроек LoRa
        TopDeviceHeader(
            deviceName = deviceName,
            deviceAddress = deviceAddress,
            lastRssi = lastRssi,
            isSettingsEnabled = isSettingsButtonEnabled,
            onNavigateBack = onNavigateBack,
            onOpenSettings = { showSettingsDialog = true }
        )

        Spacer(modifier = Modifier.height(12.dp))

        // 2. Статус BLE соединения и подготовки GATT характеристик
        ConnectionStatusSection(
            connectionState = connectionState,
            gattPrepState = gattPrepState,
            onReconnect = onReconnect
        )

        // 3. Панель ввода команды / URL (доступна, когда GATT готов)
        if (isGattReady) {
            CommandInputCard(
                isTransferActive = isTransferActive,
                onSendCommand = onSendCommand,
                onCancelTransfer = onCancelTransfer
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        // 4. Индикатор прогресса сессии (Ожидаем ACK -> Получен ACK -> Получаем пакеты)
        if (sessionState.status != SessionTransferStatus.IDLE) {
            SessionProgressBanner(sessionState = sessionState)
            Spacer(modifier = Modifier.height(12.dp))
        }

        // 5. Нижнее поле отображения полученных пакетов (чанков) от сервера
        ServerResponseSection(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            sessionState = sessionState,
            isMaximized = false,
            onToggleMaximize = { isResponseMaximized = true }
        )
    }

    // Полноэкранный просмотр ответа сервера (кнопка Maximize в шапке панели)
    if (isResponseMaximized) {
        Dialog(
            onDismissRequest = { isResponseMaximized = false },
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false
            )
        ) {
            Surface(modifier = Modifier.fillMaxSize()) {
                ServerResponseSection(
                    modifier = Modifier
                        .fillMaxSize()
                        .safeDrawingPadding()
                        .padding(12.dp),
                    sessionState = sessionState,
                    isMaximized = true,
                    onToggleMaximize = { isResponseMaximized = false }
                )
            }
        }
    }

    // Модальное окно настроек LoRa модуля
    if (showSettingsDialog) {
        LoraSettingsDialog(
            statusLog = loraConfigStatus,
            isSending = isSendingLoraConfig,
            onDismiss = { showSettingsDialog = false },
            onRequestHelp = onRequestLoraHelp,
            onApplySettings = onApplyLoraSettings
        )
    }
}

@Composable
private fun TopDeviceHeader(
    deviceName: String,
    deviceAddress: String,
    lastRssi: Int?,
    isSettingsEnabled: Boolean,
    onNavigateBack: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onNavigateBack) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Назад к списку устройств",
                tint = MaterialTheme.colorScheme.primary
            )
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = deviceName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (deviceAddress.isNotBlank()) {
                Text(
                    text = deviceAddress,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Плашка с уровнем сигнала последнего пакета (RSSI)
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.primaryContainer
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.SignalCellularAlt,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = if (lastRssi != null) "RSSI: $lastRssi dBm" else "RSSI: —",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }

        Spacer(modifier = Modifier.width(6.dp))

        // Кнопка настроек LoRa (заблокирована во время приема данных)
        IconButton(
            onClick = onOpenSettings,
            enabled = isSettingsEnabled
        ) {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = "Настройки LoRa модуля",
                tint = if (isSettingsEnabled) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
                }
            )
        }
    }
}

@Composable
private fun ConnectionStatusSection(
    connectionState: Int,
    gattPrepState: GattPreparationState,
    onReconnect: () -> Unit
) {
    when {
        connectionState == BluetoothProfile.STATE_CONNECTING -> {
            StatusInfoCard(
                text = "Установка BLE соединения с ESP32...",
                isLoading = true
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        connectionState == BluetoothProfile.STATE_DISCONNECTED -> {
            val errorDetail = (gattPrepState as? GattPreparationState.Error)?.message
            DisconnectedOrErrorCard(
                title = "Устройство отключено",
                subtitle = errorDetail ?: "Соединение с клиентским модулем ESP32 потеряно",
                onReconnect = onReconnect
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        connectionState == BluetoothProfile.STATE_CONNECTED -> {
            when (gattPrepState) {
                is GattPreparationState.NotStarted,
                is GattPreparationState.InProgress -> {
                    val step = (gattPrepState as? GattPreparationState.InProgress)?.stepDescription
                        ?: "Подготовка GATT характеристик..."
                    StatusInfoCard(
                        text = step,
                        isLoading = true
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }

                is GattPreparationState.Error -> {
                    DisconnectedOrErrorCard(
                        title = "Ошибка инициализации BLE (${gattPrepState.stepDescription})",
                        subtitle = gattPrepState.message,
                        onReconnect = onReconnect
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }

                is GattPreparationState.Ready -> {
                    // Когда все готово — не загромождаем экран лишними баннерами
                }
            }
        }
    }
}

@Composable
private fun StatusInfoCard(
    text: String,
    isLoading: Boolean
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(12.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun DisconnectedOrErrorCard(
    title: String,
    subtitle: String,
    onReconnect: () -> Unit
) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = onReconnect,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.align(Alignment.End)
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Подключиться повторно")
            }
        }
    }
}

@Composable
private fun CommandInputCard(
    isTransferActive: Boolean,
    onSendCommand: (String, Boolean) -> Unit,
    onCancelTransfer: () -> Unit
) {
    var inputText by rememberSaveable { mutableStateOf("") }
    var requestFullCompressed by rememberSaveable { mutableStateOf(false) }

    // Автоматически определяем ожидаемый тип ответа по тому, что вводит пользователь
    val previewResponseType = remember(inputText) {
        if (inputText.isBlank()) null else ExpectedResponseType.detectFromPayload(inputText)
    }

    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp)
        ) {
            OutlinedTextField(
                value = inputText,
                onValueChange = { inputText = it },
                enabled = !isTransferActive,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Команда или URL страницы (payload)") },
                placeholder = { Text("Например: https://example.com или ping") },
                singleLine = true,
                shape = RoundedCornerShape(10.dp)
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Опция запроса FULL_COMPRESSED_RESPONSE:
            // сервер сожмет весь ответ целиком перед нарезкой на чанки
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(
                    checked = requestFullCompressed,
                    onCheckedChange = { requestFullCompressed = it },
                    enabled = !isTransferActive
                )
                Column {
                    Text(
                        text = "Full compressed response",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "Сжать весь ответ целиком перед отправкой чанками",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Подсказка автоопределенного типа ответа
                val badgeText = when (previewResponseType) {
                    ExpectedResponseType.MARKDOWN -> "Ожидаем: Markdown"
                    ExpectedResponseType.IMAGE -> "Ожидаем: Изображение"
                    ExpectedResponseType.TEXT -> "Ожидаем: Обычный текст"
                    null -> "Введите URL или команду"
                }
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (previewResponseType == ExpectedResponseType.MARKDOWN) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )

                if (isTransferActive) {
                    OutlinedButton(
                        onClick = onCancelTransfer,
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Cancel,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Отмена")
                    }
                } else {
                    Button(
                        onClick = {
                            onSendCommand(inputText, requestFullCompressed)
                        },
                        enabled = inputText.isNotBlank(),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Отправить")
                    }
                }
            }
        }
    }
}

/**
 * Секундомер сессии: тикает раз в секунду, пока идет передача/прием,
 * и замирает после COMPLETED/ERROR (finishedAtMs выставляется менеджером сессий).
 */
@Composable
private fun rememberSessionElapsedMs(state: LoraSessionState): Long? {
    val startedAt = state.startedAtMs ?: return null
    val finishedAt = state.finishedAtMs
    if (finishedAt != null) {
        return (finishedAt - startedAt).coerceAtLeast(0)
    }

    if (!state.status.isActiveTransfer) {
        return (System.currentTimeMillis() - startedAt).coerceAtLeast(0)
    }

    val elapsedMs by produceState(
        initialValue = (System.currentTimeMillis() - startedAt).coerceAtLeast(0),
        key1 = startedAt,
        key2 = state.status
    ) {
        while (true) {
            value = (System.currentTimeMillis() - startedAt).coerceAtLeast(0)
            delay(1_000)
        }
    }
    return elapsedMs
}

/** Форматирует прошедшее время как mm:ss */
internal fun formatElapsedTime(elapsedMs: Long): String {
    val totalSeconds = elapsedMs.coerceAtLeast(0) / 1_000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

@Composable
private fun SessionProgressBanner(sessionState: LoraSessionState) {
    val statusText = when (sessionState.status) {
        SessionTransferStatus.IDLE -> ""
        SessionTransferStatus.BLE_SENDING -> "Отправка запроса на ESP32 по BLE..."
        SessionTransferStatus.WAITING_ACK -> {
            if (sessionState.ackRetryAttempt > 0) {
                "Ожидаем ACK от сервера (повтор #${sessionState.ackRetryAttempt})..."
            } else {
                "Ожидаем ACK от сервера..."
            }
        }
        SessionTransferStatus.ACK_RECEIVED -> "Получен ACK от сервера! Ожидаем пакеты..."
        SessionTransferStatus.RECEIVING_PACKETS -> {
            val total = sessionState.totalExpectedChunks
            if (total != null) {
                "Получаем пакеты: ${sessionState.countChunks} из $total"
            } else {
                "Получаем пакеты: получено ${sessionState.countChunks} чанков"
            }
        }
        SessionTransferStatus.COMPLETED -> {
            "Прием завершен • Получено пакетов: ${sessionState.countChunks}"
        }
        SessionTransferStatus.ERROR -> {
            sessionState.errorMessage ?: "Ошибка во время выполнения запроса"
        }
    }

    val isError = sessionState.status == SessionTransferStatus.ERROR
    val isCompleted = sessionState.status == SessionTransferStatus.COMPLETED

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = when {
                isError -> MaterialTheme.colorScheme.errorContainer
                isCompleted -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                else -> MaterialTheme.colorScheme.surfaceVariant
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    isError -> {
                        Icon(
                            imageVector = Icons.Default.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    isCompleted -> {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    else -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isError) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
            }

            // Показываем полосу прогресса во время активного ожидания/приема пакетов
            if (sessionState.status.isActiveTransfer) {
                Spacer(modifier = Modifier.height(8.dp))
                val total = sessionState.totalExpectedChunks
                if (total != null && total > 0u) {
                    val progress =
                        (sessionState.countChunks.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun ServerResponseSection(
    modifier: Modifier = Modifier,
    sessionState: LoraSessionState,
    isMaximized: Boolean,
    onToggleMaximize: () -> Unit
) {
    // Контент ответа:
    // - wholePayload != null => сервер сжал ответ целиком, и он уже полностью распакован
    // - fullCompressed без wholePayload => отдельные сжатые куски недекодируемы, ждём полную сборку
    // - иначе собираем из слотов, подставляя заглушки на местах неполученных пакетов
    val displayText = remember(sessionState.chunks, sessionState.wholePayload, sessionState.fullCompressed) {
        when {
            sessionState.wholePayload != null -> CharsetHelper.decode(sessionState.wholePayload)
            sessionState.fullCompressed -> ""
            else -> buildString {
                for (slot in sessionState.chunks) {
                    when (slot) {
                        is ResponseChunkSlot.Received -> append(CharsetHelper.decode(slot.payload))
                        is ResponseChunkSlot.Missing ->
                            append("\n\n─── ⏳ пакет #${slot.pktId} не получен ───\n\n")
                    }
                }
            }
        }
    }

    // Если мы ожидаем от сервера полностью сжатый ответ (а не отдельно каждый чанк), то нет смысла считать missingChunksCount,
    // Так как эта переменная служит лишь для отображения статистики в Surface (в шапке секции с ответом от сервера)
    val missingChunksCount = remember(sessionState.chunks, sessionState.fullCompressed) {
        if (sessionState.fullCompressed) {
            0
        } else {
            sessionState.chunks.count { it is ResponseChunkSlot.Missing }
        }
    }

    val receivedBytesCount = remember(sessionState.chunks, sessionState.wholePayload) {
        sessionState.wholePayload?.size
            ?: sessionState.chunks.sumOf { (it as? ResponseChunkSlot.Received)?.payload?.size ?: 0 }
    }

    val sanitizedMarkdown = remember(displayText, sessionState.expectedResponseType) {
        if (displayText.isNotBlank() && sessionState.expectedResponseType == ExpectedResponseType.MARKDOWN) {
            MarkdownSanitizer.sanitize(displayText).markdownText
        } else ""
    }
    val scrollState = rememberScrollState()

    OutlinedCard(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Шапка окна ответа
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "ОТВЕТ СЕРВЕРА",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    val elapsedMs = rememberSessionElapsedMs(sessionState)
                    if (elapsedMs != null) {
                        Text(
                            text = "⏱ ${formatElapsedTime(elapsedMs)}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        if (missingChunksCount > 0) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.errorContainer
                            ) {
                                Text(
                                    text = "Пропуски: $missingChunksCount",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                        ) {
                            Text(
                                text = sessionState.expectedResponseType.displayName,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "$receivedBytesCount Б",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    IconButton(
                        onClick = onToggleMaximize,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = if (isMaximized) {
                                Icons.Default.FullscreenExit
                            } else {
                                Icons.Default.Fullscreen
                            },
                            contentDescription = if (isMaximized) {
                                "Свернуть ответ"
                            } else {
                                "Развернуть ответ на весь экран"
                            },
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Тело ответа с поддержкой прокрутки и выделения текста
            if (displayText.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val emptyText = when {
                        sessionState.fullCompressed && sessionState.wholePayload == null &&
                                sessionState.chunks.isNotEmpty() -> {
                            val total = sessionState.totalExpectedChunks
                            "Ответ сжат целиком. Получено ${sessionState.countChunks}" +
                                    (total?.let { " из $it" } ?: "") +
                                    " пакетов — содержимое появится после полной сборки"
                        }
                        else -> "Здесь будут отображаться полученные пакеты (чанки) от сервера"
                    }
                    Text(
                        text = emptyText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                SelectionContainer {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(scrollState)
                            .padding(14.dp)
                    ) {
                        if (sessionState.expectedResponseType == ExpectedResponseType.MARKDOWN) {
                            MarkdownText(
                                markdown = sanitizedMarkdown,
                                modifier = Modifier.fillMaxWidth(),
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    color = MaterialTheme.colorScheme.onSurface
                                ),
                                onLinkClicked = {
                                    Log.i("ControlActivity", "Link: $it")
                                }
                            )
                        } else {
                            Text(
                                text = displayText,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LoraSettingsDialog(
    statusLog: String,
    isSending: Boolean,
    onDismiss: () -> Unit,
    onRequestHelp: () -> Unit,
    onApplySettings: (LoraSettingsInput) -> Unit
) {
    var sf by rememberSaveable { mutableStateOf("") }
    var bw by rememberSaveable { mutableStateOf("") }
    var cr by rememberSaveable { mutableStateOf("") }
    var levelAirRate by rememberSaveable { mutableStateOf("") }
    var power by rememberSaveable { mutableStateOf("") }
    var freq by rememberSaveable { mutableStateOf("") }

    val currentInput = LoraSettingsInput(
        sf = sf,
        bw = bw,
        cr = cr,
        levelAirRate = levelAirRate,
        power = power,
        freq = freq
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Настройки LoRa модуля",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Заполните параметры, которые необходимо изменить на ESP32 (пустые поля не отправляются):",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val isSfIncomplete = sf.isNotBlank() && sf.toIntOrNull() !in 7..12
                    OutlinedTextField(
                        value = sf,
                        onValueChange = { input ->
                            // Разрешаем пустую строку, промежуточную '1' (для ввода 10, 11, 12) и числа 7..12
                            if (input.isEmpty() || input == "1") {
                                sf = input
                            } else {
                                val num = input.toIntOrNull()
                                if (num != null && num in 7..12) {
                                    sf = input
                                }
                            }
                        },
                        isError = isSfIncomplete,
                        label = { Text("SF (7..12)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = bw,
                        onValueChange = { bw = it },
                        label = { Text("BW (кГц)") },
                        placeholder = { Text("125.0") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = cr,
                        onValueChange = {
                            val num = it.toIntOrNull()
                            if (num == null)
                                cr = ""
                            else if (num in 5 .. 8)
                                cr = it
                        },
                        label = { Text("CR (5..8)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = levelAirRate,
                        onValueChange = { levelAirRate = it },
                        label = { Text("Air Rate Lvl") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = power,
                        onValueChange = { power = it },
                        label = { Text("Power (dBm)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = freq,
                        onValueChange = { freq = it },
                        label = { Text("Freq (МГц)") },
                        placeholder = { Text("433.0") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                }

                OutlinedButton(
                    onClick = onRequestHelp,
                    enabled = !isSending,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Запросить текущие настройки (HELP)")
                }

                if (statusLog.isNotBlank()) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp, max = 140.dp),
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Text(
                            text = statusLog,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier
                                .padding(10.dp)
                                .verticalScroll(rememberScrollState())
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onApplySettings(currentInput) },
                enabled = !isSending && currentInput.hasAnyValue && currentInput.isValid
            ) {
                Text("Применить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Закрыть")
            }
        }
    )
}
