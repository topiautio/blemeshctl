package io.github.topiautio.blemeshctl.control

import io.github.topiautio.blemeshctl.ble.CommandReceipt
import io.github.topiautio.blemeshctl.ble.ConnectionReceipt
import io.github.topiautio.blemeshctl.ble.MeshCredentials
import io.github.topiautio.blemeshctl.ble.StatusReading
import io.github.topiautio.blemeshctl.protocol.AdvertisementInfo
import io.github.topiautio.blemeshctl.timer.TimerSpec

/**
 * One authenticated connection to one light at a time.
 *
 * [BleLink] wraps the real [io.github.topiautio.blemeshctl.ble.BleMeshClient]; tests use fakes.
 */
interface LightLink {
    /** The address of the open connection, or null when there is none. */
    val connectedAddress: String?

    suspend fun connect(address: String, cachedInfo: AdvertisementInfo?, credentials: MeshCredentials): ConnectionReceipt

    suspend fun send(
        address: String,
        cachedInfo: AdvertisementInfo?,
        credentials: MeshCredentials,
        opcode: Int,
        parameters: ByteArray,
    ): CommandReceipt

    /** Ask the light what it is showing; a null status means it did not answer. */
    suspend fun readStatus(address: String, cachedInfo: AdvertisementInfo?, credentials: MeshCredentials): StatusReading

    suspend fun disconnect()

    /** Close the connection for good; the link is not used again. */
    fun shutdown()
}

/** Finds advertising lights, for about eight seconds. */
interface LightScanner {
    suspend fun scan(): List<AdvertisementInfo>
}

/** Whether the app may use Bluetooth right now. */
interface BluetoothAccess {
    /** False on a device without a Bluetooth adapter. */
    val hasAdapter: Boolean

    /** The permission is granted and the adapter is switched on. */
    fun isReady(): Boolean
}

/** The timer service, as the controller sees it. */
interface TimerGateway {
    /** Upper-case addresses of lights that a queued or running timer holds. */
    fun lockedAddresses(): Set<String>

    /** Queue [spec] and start the timer service; nothing stays queued when this throws. */
    fun schedule(spec: TimerSpec)

    /** Call [onChange] on the main thread whenever a timer changes; the result unsubscribes. */
    fun observe(onChange: () -> Unit): () -> Unit
}

/** A light remembered between launches, with its last advertisement when one was seen. */
data class RememberedLight(val address: String, val info: AdvertisementInfo?)

/** Settings that outlive the process. The app keeps them in SharedPreferences under the old keys. */
interface ControlStore {
    var meshName: String
    var password: String

    /** The colour wheel's colour as `rrggbb`. */
    var colour: String

    /** Brightness for colour and white commands, 1–100. */
    var brightness: Int

    var script: String?

    /** The group the script editor runs on, or null for the last used light. */
    var scriptGroup: String?

    /** Whether the script editor shows text rather than blocks. */
    var scriptAsText: Boolean

    var pureBlack: Boolean
    var askedNotifications: Boolean

    fun lastLight(): RememberedLight?

    fun rememberLight(address: String, info: AdvertisementInfo?)
}
