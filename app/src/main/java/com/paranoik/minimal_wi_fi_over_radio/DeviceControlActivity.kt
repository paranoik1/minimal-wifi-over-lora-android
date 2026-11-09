package com.paranoik.minimal_wi_fi_over_radio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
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
import androidx.compose.material3.Button
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.paranoik.minimal_wi_fi_over_radio.ui.theme.MinimalWiFiOverRadioTheme
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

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

        val responseCompiler = ResponseCompile()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.receivedPackets.collect { pkt ->
                    val responseState = responseCompiler.addPacket(pkt)
                    updateUIResponseState(responseState)
                }
            }
        }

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

    private fun updateUIResponseState(responseState: ResponseState) {

    }
}

@Composable
@SuppressLint("MissingPermission")
fun ControlPage(device: BluetoothDevice) {
    val deviceName = device.name ?: "Unknown"

    Header(deviceName)
    ControlMenu(device)
}

@Composable
@SuppressLint("MissingPermission")
fun ControlMenu(device: BluetoothDevice, viewModel: DeviceViewModel = viewModel()) {
    // Старый способ - продолжает собирать данные когда экран скрыт
//    val connectionState by viewModel.connectionState.collectAsState()
    val context = LocalContext.current
    val deviceState by viewModel.deviceState.collectAsStateWithLifecycle()
    var commandText by remember { mutableStateOf("") }

    when(deviceState.connectionState) {
        BluetoothProfile.STATE_CONNECTING -> {
            Text("Подключение...")
        }

        BluetoothProfile.STATE_CONNECTED -> {
            Column() {
                Text("Подключение установлено")
                TextField(
                    value = commandText,
                    onValueChange = {
                        commandText = it
                    },
                    label = { Text("Команда") }
                )
                Button(
                    onClick = {
                        viewModel.sendCommand(commandText)
                        commandText = ""
                    },
                    enabled = commandText.isNotBlank()
                ) {
                    Text("Отправить")
                }
            }
        }

        BluetoothProfile.STATE_DISCONNECTED -> {
            Column {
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

@Preview(showBackground = true)
@Composable
fun GreetingPreview() {
    MinimalWiFiOverRadioTheme {
        Header("Minimal_Wi-Fi_over_Radio")
    }
}