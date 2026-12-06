package io.github.topiautio.blemeshctl.control

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.topiautio.blemeshctl.ble.BleMeshClient
import io.github.topiautio.blemeshctl.ble.BleMeshScanner
import io.github.topiautio.blemeshctl.ble.CommandReceipt
import io.github.topiautio.blemeshctl.ble.ConnectionReceipt
import io.github.topiautio.blemeshctl.ble.MeshCredentials
import io.github.topiautio.blemeshctl.ble.StatusReading
import io.github.topiautio.blemeshctl.library.LightLibrary
import io.github.topiautio.blemeshctl.library.SharedPreferencesLibraryStorage
import io.github.topiautio.blemeshctl.protocol.AdvertisementInfo
import io.github.topiautio.blemeshctl.protocol.TelinkProtocol
import io.github.topiautio.blemeshctl.timer.ResourceTextSource
import io.github.topiautio.blemeshctl.timer.TimerHub
import io.github.topiautio.blemeshctl.timer.TimerRecord
import io.github.topiautio.blemeshctl.timer.TimerService
import io.github.topiautio.blemeshctl.timer.TimerSpec
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** [LightLink] over the real GATT client. */
class BleLink(private val client: BleMeshClient) : LightLink {
    override val connectedAddress: String?
        get() = client.connectedAddress

    override suspend fun connect(
        address: String,
        cachedInfo: AdvertisementInfo?,
        credentials: MeshCredentials,
    ): ConnectionReceipt = client.connect(address, cachedInfo, credentials)

    override suspend fun send(
        address: String,
        cachedInfo: AdvertisementInfo?,
        credentials: MeshCredentials,
        opcode: Int,
        parameters: ByteArray,
    ): CommandReceipt = client.send(address, cachedInfo, credentials, opcode, parameters)

    override suspend fun readStatus(
        address: String,
        cachedInfo: AdvertisementInfo?,
        credentials: MeshCredentials,
    ): StatusReading = client.readStatus(address, cachedInfo, credentials)

    override suspend fun disconnect() = client.disconnect()

    override fun shutdown() = client.shutdown()
}

/** [LightScanner] over the real BLE scanner. */
class BleScanner(private val scanner: BleMeshScanner) : LightScanner {
    override suspend fun scan(): List<AdvertisementInfo> = scanner.scan().map { it.info }
}

/** Bluetooth permission and adapter state on this device. */
class AndroidBluetoothAccess(private val context: Context, private val adapter: BluetoothAdapter?) : BluetoothAccess {
    override val hasAdapter: Boolean
        get() = adapter != null

    override fun isReady(): Boolean = adapter != null && hasPermission(context) && isEnabled(adapter)

    companion object {
        /** The runtime permissions BLE scanning and connecting need on this Android version. */
        fun permissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }

        fun hasPermission(context: Context): Boolean =
            permissions().all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

        fun isEnabled(adapter: BluetoothAdapter): Boolean = try {
            adapter.isEnabled
        } catch (exception: SecurityException) {
            false
        }

        fun adapter(context: Context): BluetoothAdapter? =
            context.getSystemService(BluetoothManager::class.java)?.adapter
    }
}

/** [TimerGateway] over [TimerHub] and [TimerService]. */
class ServiceTimerGateway(private val context: Context) : TimerGateway {
    private val coordinator = TimerHub.coordinator
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun lockedAddresses(): Set<String> = coordinator.lockedAddresses()

    override fun schedule(spec: TimerSpec) {
        coordinator.enqueue(spec)
        try {
            context.startForegroundService(TimerService.scheduleIntent(context))
        } catch (exception: Exception) {
            coordinator.discardPending()
            throw exception
        }
    }

    override fun observe(onChange: () -> Unit): () -> Unit {
        // The registry calls listeners on the service's threads.
        val listener: (List<TimerRecord>) -> Unit = { mainHandler.post(onChange) }
        coordinator.registry.addListener(listener)
        return { coordinator.registry.removeListener(listener) }
    }
}

/** [ControlStore] in the app's SharedPreferences, under the keys earlier versions used. */
class SharedPreferencesControlStore(private val preferences: SharedPreferences) : ControlStore {
    constructor(context: Context) : this(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE))

    override var meshName: String
        get() = preferences.getString(KEY_MESH_NAME, null) ?: TelinkProtocol.DEFAULT_MESH_NAME
        set(value) = preferences.edit().putString(KEY_MESH_NAME, value).apply()

    override var password: String
        get() = preferences.getString(KEY_PASSWORD, null) ?: TelinkProtocol.DEFAULT_PASSWORD
        set(value) = preferences.edit().putString(KEY_PASSWORD, value).apply()

    override var colour: String
        get() = preferences.getString(KEY_COLOUR, null)
            ?.takeIf { runCatching { TelinkProtocol.parseRgb(it) }.isSuccess }
            ?: DEFAULT_COLOUR
        set(value) = preferences.edit().putString(KEY_COLOUR, value).apply()

    override var brightness: Int
        get() = preferences.getInt(KEY_BRIGHTNESS, 100).coerceIn(1, 100)
        set(value) = preferences.edit().putInt(KEY_BRIGHTNESS, value.coerceIn(1, 100)).apply()

    override var script: String?
        get() = preferences.getString(KEY_SCRIPT, null)
        set(value) = preferences.edit().putString(KEY_SCRIPT, value?.take(MAX_SCRIPT_CHARACTERS)).apply()

    override var scriptGroup: String?
        get() = preferences.getString(KEY_TARGET_GROUP, null)
        set(value) = preferences.edit().putString(KEY_TARGET_GROUP, value).apply()

    override var scriptAsText: Boolean
        get() = preferences.getBoolean(KEY_SCRIPT_AS_TEXT, false)
        set(value) = preferences.edit().putBoolean(KEY_SCRIPT_AS_TEXT, value).apply()

    override var pureBlack: Boolean
        get() = preferences.getBoolean(KEY_PURE_BLACK, false)
        set(value) = preferences.edit().putBoolean(KEY_PURE_BLACK, value).apply()

    override var askedNotifications: Boolean
        get() = preferences.getBoolean(KEY_ASKED_NOTIFICATIONS, false)
        set(value) = preferences.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, value).apply()

    override fun lastLight(): RememberedLight? {
        val address = preferences.getString(KEY_ADDRESS, null)?.uppercase(Locale.ROOT) ?: return null
        val info = if (preferences.contains(KEY_LIGHT_MESH_ADDRESS) && preferences.contains(KEY_LIGHT_COMMAND_MAC_PREFIX)) {
            AdvertisementInfo(
                address = address,
                name = preferences.getString(KEY_LIGHT_NAME, null),
                meshUuid = preferences.getInt(KEY_LIGHT_MESH_UUID, 0),
                commandMacPrefix = preferences.getLong(KEY_LIGHT_COMMAND_MAC_PREFIX, 0),
                productUuid = preferences.getInt(KEY_LIGHT_PRODUCT_UUID, 0),
                status = preferences.getInt(KEY_LIGHT_STATUS, 0),
                meshAddress = preferences.getInt(KEY_LIGHT_MESH_ADDRESS, 0),
                rssi = null,
            )
        } else {
            null
        }
        return RememberedLight(address, info)
    }

    override fun rememberLight(address: String, info: AdvertisementInfo?) {
        val editor = preferences.edit().putString(KEY_ADDRESS, address.uppercase(Locale.ROOT))
        if (info != null && info.address.equals(address, ignoreCase = true)) {
            editor
                .putInt(KEY_LIGHT_MESH_UUID, info.meshUuid)
                .putLong(KEY_LIGHT_COMMAND_MAC_PREFIX, info.commandMacPrefix)
                .putInt(KEY_LIGHT_PRODUCT_UUID, info.productUuid)
                .putInt(KEY_LIGHT_STATUS, info.status)
                .putInt(KEY_LIGHT_MESH_ADDRESS, info.meshAddress)
            if (info.name == null) editor.remove(KEY_LIGHT_NAME) else editor.putString(KEY_LIGHT_NAME, info.name)
        } else {
            // Details of another light must not be used to connect to this one.
            editor
                .remove(KEY_LIGHT_MESH_UUID)
                .remove(KEY_LIGHT_COMMAND_MAC_PREFIX)
                .remove(KEY_LIGHT_PRODUCT_UUID)
                .remove(KEY_LIGHT_STATUS)
                .remove(KEY_LIGHT_MESH_ADDRESS)
                .remove(KEY_LIGHT_NAME)
        }
        editor.apply()
    }

    companion object {
        const val PREFERENCES = "blemeshctl"
        const val MAX_SCRIPT_CHARACTERS = 262_144
        const val DEFAULT_COLOUR = "00ff00"
        private const val KEY_ADDRESS = "address"
        private const val KEY_BRIGHTNESS = "brightness"
        private const val KEY_COLOUR = "color"
        private const val KEY_LIGHT_COMMAND_MAC_PREFIX = "light_command_mac_prefix"
        private const val KEY_LIGHT_MESH_ADDRESS = "light_mesh_address"
        private const val KEY_LIGHT_MESH_UUID = "light_mesh_uuid"
        private const val KEY_LIGHT_NAME = "light_name"
        private const val KEY_LIGHT_PRODUCT_UUID = "light_product_uuid"
        private const val KEY_LIGHT_STATUS = "light_status"
        private const val KEY_MESH_NAME = "mesh_name"
        private const val KEY_PASSWORD = "password"
        private const val KEY_PURE_BLACK = "pure_black"
        private const val KEY_SCRIPT = "script"
        private const val KEY_SCRIPT_AS_TEXT = "script_as_text"
        private const val KEY_TARGET_GROUP = "target_group"
        private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
    }
}

/**
 * Holds the one [LightController] that every screen, and the quick-action service, shares.
 *
 * Screens attach in `onCreate` and detach in `onDestroy`; the quick-action service attaches for
 * each tile or widget action. The controller, and with it every connection and running script,
 * ends when the last holder detaches for good; a screen recreated after a configuration change
 * keeps it. Call on the main thread.
 */
object ControlHub {
    private var controller: LightController? = null
    private var scope: CoroutineScope? = null
    private var attached = 0

    /** The shared controller if a screen or the service holds it, without creating one. */
    val current: LightController?
        get() = controller

    fun attach(activity: Activity): LightController = attach(activity as Context)

    fun detach(activity: Activity) = detach(activity.isChangingConfigurations)

    fun attach(context: Context): LightController {
        attached++
        return controller ?: create(context.applicationContext).also { controller = it }
    }

    /** Let go of the controller; [keep] is true when the holder comes straight back. */
    fun detach(keep: Boolean = false) {
        attached = (attached - 1).coerceAtLeast(0)
        if (attached > 0 || keep) return
        controller?.shutdown()
        scope?.cancel()
        controller = null
        scope = null
    }

    private fun create(context: Context): LightController {
        val adapter = AndroidBluetoothAccess.adapter(context)
        val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = controllerScope
        return LightController(
            scope = controllerScope,
            settings = SharedPreferencesControlStore(context),
            library = LightLibrary(SharedPreferencesLibraryStorage(context)),
            bluetooth = AndroidBluetoothAccess(context, adapter),
            scanner = adapter?.let { BleScanner(BleMeshScanner(it)) },
            mainLink = adapter?.let { BleLink(BleMeshClient(context, it)) },
            newLink = { BleLink(BleMeshClient(context, checkNotNull(adapter))) },
            timers = ServiceTimerGateway(context),
            texts = ResourceTextSource(context),
        )
    }
}
