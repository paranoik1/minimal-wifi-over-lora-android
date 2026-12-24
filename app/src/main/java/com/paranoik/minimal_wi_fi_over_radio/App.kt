package com.paranoik.minimal_wi_fi_over_radio

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Контейнер зависимостей уровня всего приложения (DI Container).
 *
 * Живет внутри класса App (Application) на протяжении всего времени работы процесса приложения.
 * Все синглтоны (репозиторий сохраненных устройств, BLE сканер, BLE менеджер подключений,
 * менеджер LoRa-сессий) хранятся здесь, чтобы не зависеть от жизненного цикла экранов (Activity).
 */
class AppContainer(context: Context) {

    private val appContext: Context = context.applicationContext

    /**
     * Общий CoroutineScope приложения для фоновых задач (очередь GATT, таймеры отчетов сессий).
     * SupervisorJob гарантирует, что ошибка в одной дочерней корутине не отменит остальные.
     */
    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Помощник распаковки Zstd с предзагруженным словарем markdown_response_dict.
     */
    val compressionHelper: CompressionHelper by lazy {
        CompressionHelper.fromContext(appContext)
    }

    /**
     * Защищённое хранилище учётных данных пользователя (user_id и secret_key из QR-кода).
     */
    val credentialsRepository: CredentialsRepository by lazy {
        CredentialsRepository(appContext)
    }

    /**
     * Хранилище монотонно растущих req_id для каждого пользователя.
     */
    val requestIdRepository: RequestIdRepository by lazy {
        RequestIdRepository(appContext)
    }

    /**
     * Шифрование и аутентификация payload пакетов ChaCha20-Poly1305.
     * Ключ берётся из текущих учётных данных, полученных из QR-кода.
     */
    val packetCrypto: PacketCrypto by lazy {
        PacketCrypto(
            keyProvider = { credentialsRepository.credentials.value?.secretKeyBytes }
        )
    }

    /**
     * Хранилище ранее подключенных клиентских устройств ESP32.
     */
    val savedDevicesRepository: SavedDevicesRepository by lazy {
        SavedDevicesRepository(appContext)
    }

    /**
     * Менеджер сканирования BLE-устройств по SERVICE_UUID.
     */
    val bleScannerManager: BleScannerManager by lazy {
        BleScannerManager(appContext, applicationScope)
    }

    /**
     * Менеджер управления активным BLE-подключением и очередью GATT-операций.
     */
    val bleConnectionManager: BleConnectionManager by lazy {
        BleConnectionManager(
            context = appContext,
            scope = applicationScope,
            savedDevicesRepository = savedDevicesRepository
        )
    }

    /**
     * Менеджер управления LoRa-сессиями, сборкой пакетов, таймерами ACK и RECEIVED_PACKETS_REPORT.
     */
    val loraSessionManager: LoraSessionManager by lazy {
        LoraSessionManager(
            bleConnectionManager = bleConnectionManager,
            compressionHelper = compressionHelper,
            scope = applicationScope,
            // user_id берём из данных QR-кода, сохранённых при онбординге
            credentialsProvider = { credentialsRepository.credentials.value },
            requestIdRepository = requestIdRepository,
            packetCrypto = packetCrypto
        )
    }
}


/**
 * Главный класс приложения, который создается ОС Android один раз при старте процесса.
 * Хранит в себе AppContainer со всеми синглтонами.
 */
class App : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(applicationContext)
    }
}

/**
 * Удобное свойство-расширение (Extension Property), позволяющее из любого Context
 * (Activity, Service, AndroidViewModel) обратиться к контейнеру через `context.appContainer`.
 */
val Context.appContainer: AppContainer
    get() = (applicationContext as App).container