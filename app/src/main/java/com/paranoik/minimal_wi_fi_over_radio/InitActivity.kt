package com.paranoik.minimal_wi_fi_over_radio

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.paranoik.minimal_wi_fi_over_radio.databinding.ActivityInitBinding
import kotlinx.coroutines.launch

class InitActivity : ComponentActivity() {
//    private lateinit var binding: ActivityInitBinding
    // Более явный вариант (при обращении к lateinit переменным, которые не были проинициализированы, может вернуться ошибка)
    // В этом случае ошибка тоже вернется, однако она будет конкретнее
    // В добавок можно управлять жизненным циклом этой переменной (обнулять ее в OnDestroy, чтобы не засорять память)
    // Но не критично будто бы использовать lateinit, так как там ошибка тоже вполне понятная выскакивает
    private lateinit var viewModel: InitActivityViewModel

    private val bluetoothEnableActivity = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            startScanning()
            return@registerForActivityResult
        }

        Toast.makeText(
            this,
            "Необходимо включить bluetooth для поиска устройства",
            Toast.LENGTH_LONG
        ).show()
    }

    private val requiredPermissions: Array<String> = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT
    )

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val missingPermissions = getMissingPermissions()
        val text = when {
            missingPermissions.isEmpty() ->
                "Все разрешения получены, Нажмите на кнопку еще раз"
            else ->
                "Были выданы не все разрешения, выдайте все, " +
                        "чтобы приложение могло начать работать"
        }

        Toast.makeText(
            this, text, Toast.LENGTH_LONG
        ).show()
    }

    private var _binding: ActivityInitBinding? = null
    private val binding
        get() = _binding ?: throw IllegalStateException("Binding for ActivityInitBinding must not be null")

    // Для поиска устройств классического Bluetooth нужно использовать BroadcastReceiver
//    private val receiver = object : BroadcastReceiver() {
//
//        @SuppressLint("MissingPermission")
//        override fun onReceive(context: Context, intent: Intent) {
//            val action: String? = intent.action
//            if (action != BluetoothDevice.ACTION_FOUND) return
//
//            // Discovery has found a device. Get the BluetoothDevice
//            // object and its info from the Intent.
//            val device: BluetoothDevice? =
//                intent.getParcelableExtra(
//                    BluetoothDevice.EXTRA_DEVICE,
////                    BluetoothDevice::class.java
//                )
//
//            if (device == null) return
//
//            Log.i("BLUETOOTH", device.name + ": " + device.address)
//            addBluetoothDeviceToUi(device.name, device.address, device.type)
//        }
//    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super. onCreate(savedInstanceState)
        Log.i("!!!", "onCreate")
        // Подход с помощью ViewBinding
        _binding = ActivityInitBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // setContentView(R.layout.activity_init)

        enableEdgeToEdge()
        // Отступы, чтобы не было перекрытий
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        viewModel = ViewModelProvider(this)[InitActivityViewModel::class.java]

        val uiStateFlow = viewModel.uiState
        viewModel.initBluetooth()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                uiStateFlow.collect { uiState ->
                    updateScanningButton()
                    updateDeviceList(uiState.foundedBleDevices)
                }
            }
        }

        binding.testUI.setOnClickListener {
            Toast
                .makeText(this, "UI работает", Toast.LENGTH_SHORT)
                .show()
        }

//        BroadcastReceiver нужно зарегистрироваться и применить нужные фильтры
//        val filter = IntentFilter().apply {
//            addAction(BluetoothDevice.ACTION_FOUND)
//        }
//        registerReceiver(
//            receiver,
//            filter,
//            Context.RECEIVER_EXPORTED
//        )
    }

    @SuppressLint("MissingPermission") // Разрешения проверяются перед вызовом
    private fun updateDeviceList(devices: List<BluetoothDevice>) {
        // Очищаем контейнер перед перерисовкой
        binding.devicesContainer.removeAllViews()

        if (devices.isEmpty()) {
            val emptyView = TextView(this).apply {
                text = "Устройства не найдены"
                setPadding(16, 16, 16, 16)
            }
            binding.devicesContainer.addView(emptyView)
            return
        }

        for (device in devices) {
            val nameView = TextView(this).apply {
                text = device.name ?: "Unknown Device"
                textSize = 16f
                setPadding(16, 8, 16, 0)
            }

            val addressView = TextView(this).apply {
                text = device.address
                textSize = 12f
                setPadding(16, 0, 16, 16)
            }

            val layout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL // Вертикально выглядит аккуратнее
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(16, 8, 16, 8)
                }
                setBackgroundResource(android.R.drawable.list_selector_background) // Эффект нажатия
                isClickable = true
                isFocusable = true

                addView(nameView)
                addView(addressView)

                // Обработчик клика для будущего подключения
                setOnClickListener {
                    Toast.makeText(
                        this@InitActivity,
                        "Выбрано: ${device.name ?: device.address}",
                        Toast.LENGTH_SHORT
                    ).show()
                    viewModel.stopScanning()
                    // Переключение Activity
                    val intent = Intent(this@InitActivity, DeviceControlActivity::class.java).apply {
                        putExtra("device", device)
                    }
                    startActivity(intent)
                }
            }

            binding.devicesContainer.addView(layout)
        }
    }

    fun hasPermission(permission: String): Boolean {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    fun getMissingPermissions(): Array<String> {
        val missingPermissions: MutableList<String> = mutableListOf()

        for (permission in requiredPermissions) {
            if (!hasPermission(permission)) {
                missingPermissions.add(permission)
            }
        }

        return missingPermissions.toTypedArray()
    }

    fun updateScanningButton() {
        with(binding) {
            val isScanning = viewModel.isScanning()

            startScanBLE.isEnabled = !isScanning

            startScanBLE.text = when {
                isScanning -> getString(R.string.scanning_buton)
                else -> getString(R.string.start_scan_button)
            }

            // Есть Color ENUM, который предоставляет стандартная библиотека android.graphics (цвета имеют тип Int)
            // А есть Color Enum от androidx.composable - там тип Color
            val colorBtn = if (isScanning) android.graphics.Color.GRAY else android.graphics.Color.WHITE
            startScanBLE.setTextColor(colorBtn)

            startScanBLE.setOnClickListener { clickScanButton() }
        }
    }

    fun clickScanButton() {
        val missingPermissions = getMissingPermissions()
        if (missingPermissions.isNotEmpty()) {
            requestPermissionLauncher.launch(missingPermissions)
            return
        }

        if (!viewModel.isBluetoothEnabled()) {
            val intent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            bluetoothEnableActivity.launch(intent)
            return
        }

        startScanning()
    }

    @SuppressLint("MissingPermission")
    fun startScanning() {
        viewModel.startScanning()
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.d("InitActivity", "OnDestroy()")
        _binding = null
//        Удаляем BroadcastReceiver
//        try {
//            unregisterReceiver(receiver)
//        } catch (e: Exception) {
//            Log.e("InitActivity", "Error unregistering receiver", e)
//        }
    }
}