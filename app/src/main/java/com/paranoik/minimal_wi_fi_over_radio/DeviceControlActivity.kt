package com.paranoik.minimal_wi_fi_over_radio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.paranoik.minimal_wi_fi_over_radio.ui.theme.MinimalWiFiOverRadioTheme

class DeviceControlActivity : ComponentActivity() {
    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val bluetoothDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra("device", BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra("device")
        }

        if (bluetoothDevice == null)
            throw RuntimeException("bluetoothDevice не должен быть null")

        val viewModel = ViewModelProvider(this)[DeviceViewModel::class.java]
        viewModel.connectToDevice(bluetoothDevice)

        setContent {
            MinimalWiFiOverRadioTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    Column(Modifier.padding(innerPadding)) {
                        ControlPage(
                            device = bluetoothDevice
                        )
                    }
                }
            }
        }
    }
}

@Composable
@SuppressLint("MissingPermission")
fun ControlPage(device: BluetoothDevice) {
    val deviceName = device.name ?: "Unknown"

    Header(deviceName)
    ControlMenu(device)
    Row(Modifier.width(10.dp).background(color = Color.Black)) {}
    ResponseContent()
}

@Composable
fun ResponseContent(viewModel: DeviceViewModel = viewModel()) {
    val responseState by viewModel.responseCompiler.responseState.collectAsStateWithLifecycle()

    responseState.error?.let { error ->
        Text(text = error, color = Color.Red)
    }

    val response = responseState.responseBytes.decodeToString()
    if (response.isNotBlank()) {
        Text(text = response)
    }
}

@Composable
@SuppressLint("MissingPermission")
fun SendCommandButton(
    deviceState: DeviceState,
    commandText: String,
    onCommandSent: () -> Unit,
    viewModel: DeviceViewModel = viewModel()
) {
    var isEnabled: Boolean = false
    var buttonText: String = ""

    when (deviceState.statusSendingLastCommand) {
        StatusSending.BLE_SENDING, StatusSending.WAIT_ACK -> {
            isEnabled = false
            buttonText = "Ожидаем подтверждение"
        }

        StatusSending.WAIT_FINISH_SESSION -> {
            isEnabled = false
            buttonText = "Получаем пакеты"
        }

        StatusSending.SUCCESS, StatusSending.NO_SET, StatusSending.ERROR -> {
            isEnabled = true
            buttonText = "Отправить"
        }
    }

    Button(
        onClick = {
            viewModel.sendCommand(commandText)
            onCommandSent()
        },
        enabled = commandText.isNotBlank() && isEnabled
    ) {
        Text(buttonText)
    }
}


@Composable
@SuppressLint("MissingPermission")
fun ControlMenu(device: BluetoothDevice, viewModel: DeviceViewModel = viewModel()) {
    // Старый способ - продолжает собирать данные когда экран скрыт
//    val connectionState by viewModel.connectionState.collectAsState()
    val deviceState by viewModel.deviceState.collectAsStateWithLifecycle()
    var commandText by remember { mutableStateOf("") }

    Column {
        when(deviceState.connectionState) {
            BluetoothProfile.STATE_CONNECTING -> {
                Text("Подключение...")
            }

            BluetoothProfile.STATE_CONNECTED -> {
                Text("Подключение установлено")
                TextField(
                    value = commandText,
                    onValueChange = {
                        commandText = it
                    },
                    label = { Text("Команда") }
                )
                SendCommandButton(
                    deviceState,
                    commandText,
                    { commandText = "" },
                    viewModel = viewModel
                )
            }

            BluetoothProfile.STATE_DISCONNECTED -> {
                Text("Устройство отключено...")
                Button(
                    onClick = {
                        viewModel.connectToDevice(device)
                    }
                ) {
                    Text("Подключиться повторно")
                }
            }
        }
    }
}

@Composable
fun Header(deviceName: String) {
    Row(
        Modifier.background(Color.Gray)
    ) {
        Text(deviceName)
    }
}
