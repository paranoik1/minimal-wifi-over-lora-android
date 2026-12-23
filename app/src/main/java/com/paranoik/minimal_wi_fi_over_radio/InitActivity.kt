package com.paranoik.minimal_wi_fi_over_radio

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.BluetoothSearching
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.paranoik.minimal_wi_fi_over_radio.ui.theme.MinimalWiFiOverRadioTheme

class InitActivity : ComponentActivity() {
    private lateinit var viewModel: InitActivityViewModel

    // Действие, которое нужно выполнить сразу после включения Bluetooth или выдачи разрешений
    private var pendingBluetoothAction: (() -> Unit)? = null

    // Сканер QR-кода сам сохраняет учётные данные в CredentialsRepository,
    // поэтому сюда возвращается только результат RESULT_OK без секрета в Intent.
    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            Toast.makeText(
                this,
                "Данные пользователя сохранены",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val bluetoothEnableLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            pendingBluetoothAction?.invoke()
            pendingBluetoothAction = null
        } else {
            Toast.makeText(
                this,
                "Для работы с ESP32 необходимо включить Bluetooth",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val requiredPermissions: Array<String>
        get() = buildList {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // Для BLE критичны именно BLUETOOTH_SCAN и BLUETOOTH_CONNECT
        if (hasBlePermissions()) {
            ensureBluetoothEnabledAndRun {
                pendingBluetoothAction?.invoke()
                pendingBluetoothAction = null
            }
        } else {
            Toast.makeText(
                this,
                "Выдайте разрешения Bluetooth, чтобы приложение могло находить и подключать ESP32",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        viewModel = ViewModelProvider(this)[InitActivityViewModel::class.java]

        setContent {
            MinimalWiFiOverRadioTheme {
                // Старый способ - продолжает собирать данные когда экран скрыт
                // viewModel.isScanning.collectAsState()
                // collectAsStateWithLifecycle продолжает получать обновления только в
                // определенном состоянии жизненного цикла activity (по умолчанию State.STARTED)
                // Отписывается, когда экран находится в любом другом состоянии (Resume, Destroy)
                val credentials by viewModel.credentials.collectAsStateWithLifecycle()
                val isScanning by viewModel.isScanning.collectAsStateWithLifecycle()
                val foundDevices by viewModel.foundDevices.collectAsStateWithLifecycle()
                val savedDevices by viewModel.savedDevices.collectAsStateWithLifecycle()

                if (credentials == null) {
                    // Пока нет учётных данных из QR-кода, не показываем экран BLE
                    // и не запрашиваем Bluetooth-разрешения.
                    QrOnboardingScreen(
                        modifier = Modifier.fillMaxSize(),
                        onScanQr = { openQrScanner() }
                    )
                } else {
                    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                        InitScreen(
                            modifier = Modifier.padding(innerPadding),
                            isScanning = isScanning,
                            savedDevices = savedDevices,
                            foundDevices = foundDevices,
                            onScanQr = { openQrScanner() },
                            onToggleScan = {
                                if (isScanning) {
                                    stopScanningSafely()
                                } else {
                                    checkPermissionsAndRun { startScanningSafely() }
                                }
                            },
                            onSelectSavedDevice = { savedDevice ->
                                checkPermissionsAndRun {
                                    connectToSavedAndNavigate(savedDevice)
                                }
                            },
                            onRemoveSavedDevice = { address ->
                                viewModel.removeSavedDevice(address)
                            },
                            onSelectFoundDevice = { device ->
                                checkPermissionsAndRun {
                                    connectToScannedAndNavigate(device)
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    private fun hasBlePermissions(): Boolean {
        val hasScan = checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        val hasConnect = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        return hasScan && hasConnect
    }

    private fun getMissingPermissions(): Array<String> {
        return requiredPermissions.filter { perm ->
            checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
    }

    /**
     * Проверяет наличие разрешений и включенный Bluetooth, после чего выполняет action.
     */
    private fun checkPermissionsAndRun(action: () -> Unit) {
        if (!hasBlePermissions()) {
            pendingBluetoothAction = action
            requestPermissionLauncher.launch(getMissingPermissions())
            return
        }
        ensureBluetoothEnabledAndRun(action)
    }

    private fun ensureBluetoothEnabledAndRun(action: () -> Unit) {
        if (!viewModel.isBluetoothEnabled()) {
            pendingBluetoothAction = action
            val enableBtIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            bluetoothEnableLauncher.launch(enableBtIntent)
            return
        }
        action()
    }

    @SuppressLint("MissingPermission")
    private fun startScanningSafely() {
        viewModel.startScanning()
    }

    @SuppressLint("MissingPermission")
    private fun stopScanningSafely() {
        if (hasBlePermissions()) {
            viewModel.stopScanning()
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToScannedAndNavigate(device: BluetoothDevice) {
        viewModel.connectToScannedDevice(device)
        navigateToControlActivity()
    }

    @SuppressLint("MissingPermission")
    private fun connectToSavedAndNavigate(savedDevice: SavedBleDevice) {
        val device = viewModel.connectToSavedDevice(savedDevice)
        if (device == null) {
            Toast.makeText(
                this,
                "Не удалось получить устройство по адресу ${savedDevice.address}",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        navigateToControlActivity()
    }

    private fun navigateToControlActivity() {
        val intent = Intent(this, DeviceControlActivity::class.java)
        startActivity(intent)
    }

    private fun openQrScanner() {
        qrScanLauncher.launch(Intent(this, QrScanActivity::class.java))
    }
}

/**
 * Экран первого запуска: пока у пользователя нет учётных данных из QR-кода,
 * вместо выбора ESP32 показываем онбординг со сканированием.
 */
@Composable
private fun QrOnboardingScreen(
    modifier: Modifier = Modifier,
    onScanQr: () -> Unit
) {
    Column(
        modifier = modifier
            .systemBarsPadding()
            .padding(horizontal = 28.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.size(112.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Default.QrCodeScanner,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(56.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(24.dp))

        Text(
            text = "Регистрация в сети",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(12.dp))

        Text(
            text = "Отсканируйте QR-код из административной панели сервера. " +
                    "Он содержит ваш user_id и секретный ключ.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = "Ключ хранится в защищённом хранилище устройства и никуда не отправляется.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(32.dp))

        Button(
            onClick = onScanQr,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(12.dp)
        ) {
            Icon(
                imageVector = Icons.Default.QrCodeScanner,
                contentDescription = null,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = "Сканировать QR-код",
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
@SuppressLint("MissingPermission")
fun InitScreen(
    modifier: Modifier = Modifier,
    isScanning: Boolean,
    savedDevices: List<SavedBleDevice>,
    foundDevices: List<BluetoothDevice>,
    onScanQr: () -> Unit,
    onToggleScan: () -> Unit,
    onSelectSavedDevice: (SavedBleDevice) -> Unit,
    onRemoveSavedDevice: (String) -> Unit,
    onSelectFoundDevice: (BluetoothDevice) -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        // Заголовок экрана и кнопка повторного сканирования QR-кода
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Minimal Wi-Fi over LoRa",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Подключение к клиентскому устройству ESP32",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            FilledTonalIconButton(
                onClick = onScanQr,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.QrCodeScanner,
                    contentDescription = "Сканировать QR-код повторно"
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Кнопка запуска / остановки BLE-сканирования
        if (isScanning) {
            OutlinedButton(
                onClick = onToggleScan,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "Поиск устройств... (Нажмите, чтобы остановить)",
                    fontWeight = FontWeight.Medium
                )
            }
        } else {
            Button(
                onClick = onToggleScan,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.BluetoothSearching,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "Найти устройства ESP32",
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        Spacer(modifier = Modifier.height(24.dp))

        // Список сохраненных и найденных устройств
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(bottom = 24.dp)
        ) {
            // Секция 1: Ранее подключенные устройства
            if (savedDevices.isNotEmpty()) {
                item {
                    SectionHeader(title = "РАНЕЕ ПОДКЛЮЧЕННЫЕ")
                }

                items(
                    items = savedDevices,
                    key = { "saved_${it.address}" }
                ) { saved ->
                    SavedDeviceCard(
                        device = saved,
                        onClick = { onSelectSavedDevice(saved) },
                        onDelete = { onRemoveSavedDevice(saved.address) }
                    )
                }

                item {
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }

            // Секция 2: Найденные в эфире устройства
            item {
                SectionHeader(title = "НАЙДЕННЫЕ В ЭФИРЕ")
            }

            if (foundDevices.isEmpty()) {
                item {
                    EmptyFoundDevicesPlaceholder(isScanning = isScanning)
                }
            } else {
                items(
                    items = foundDevices,
                    key = { "found_${it.address}" }
                ) { device ->
                    val deviceName = runCatching { device.name }.getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?: "ESP32 LoRa Node"

                    FoundDeviceCard(
                        name = deviceName,
                        address = device.address,
                        onClick = { onSelectFoundDevice(device) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(vertical = 4.dp)
    )
}

@Composable
private fun SavedDeviceCard(
    device: SavedBleDevice,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.History,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = device.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = device.address,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Default.DeleteOutline,
                    contentDescription = "Удалить из сохраненных",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun FoundDeviceCard(
    name: String,
    address: String,
    onClick: () -> Unit
) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Bluetooth,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = address,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
            ) {
                Text(
                    text = "Подключить",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun EmptyFoundDevicesPlaceholder(isScanning: Boolean) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 24.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = if (isScanning) {
                "Сканирование радиоэфира BLE..."
            } else {
                "Устройства не найдены. Нажмите кнопку выше для поиска ESP32."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
