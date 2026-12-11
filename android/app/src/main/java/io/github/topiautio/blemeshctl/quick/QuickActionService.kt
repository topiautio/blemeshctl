package io.github.topiautio.blemeshctl.quick

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.service.quicksettings.TileService
import android.util.Log
import io.github.topiautio.blemeshctl.MainActivity
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.ControlHub
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.QuickAction
import io.github.topiautio.blemeshctl.control.QuickOutcome
import io.github.topiautio.blemeshctl.control.SharedPreferencesControlStore
import io.github.topiautio.blemeshctl.library.LightLibrary
import io.github.topiautio.blemeshctl.library.SharedPreferencesLibraryStorage
import io.github.topiautio.blemeshctl.timer.ResourceTextSource
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Runs one tile or widget action in the foreground, through the controller the screens share.
 *
 * Sharing the controller means an open app connection to the light is reused rather than
 * competing with a second one. When no screen is open, the controller (and its connection) is
 * closed again as soon as the action ends, so the light is free for other devices. The service
 * stops itself when no action is left.
 */
class QuickActionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var store: QuickStore
    private lateinit var texts: QuickTexts
    private var active = 0
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        store = quickStore(this)
        texts = quickTexts(this)
        createChannels()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_EXTERNAL) {
            return startExternalCommand(intent)
        }
        val source = intent?.getStringExtra(EXTRA_SOURCE)
        val kind = intent?.getStringExtra(EXTRA_KIND)?.let { name -> QuickKind.entries.firstOrNull { it.name == name } }
        val action = if (source != null && kind != null) {
            QuickRequests.resolve(source, kind, store, SharedPreferencesControlStore(this).lastLight()?.address)
        } else {
            null
        }
        val targetName = action?.target?.let(::displayName) ?: getString(R.string.app_name)
        // startForegroundService() requires this within seconds, so it comes before anything else.
        if (!enterForeground(targetName)) {
            if (source != null && kind != null) finish(source, kind, null, QuickOutcome.NOT_READY, null, null, targetName)
            stopIfIdle()
            return START_NOT_STICKY
        }
        if (source == null || kind == null) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        if (action == null) {
            finish(source, kind, null, QuickOutcome.MISSING, null, null, targetName)
            stopIfIdle()
            return START_NOT_STICKY
        }
        // A second tap while the first is still running is ignored rather than queued.
        if (!QuickRuns.start(source)) return START_NOT_STICKY
        active++
        refreshSurfaces(this)
        val scene = (action as? QuickAction.ApplyScene)?.scene
        val controller = ControlHub.attach(this)
        scope.launch {
            try {
                val result = try {
                    controller.runQuickAction(action)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    Log.w(TAG, "quick action failed", exception)
                    null
                }
                finish(
                    source,
                    kind,
                    scene,
                    result?.outcome ?: QuickOutcome.FAILED,
                    result?.reported?.isOn,
                    result?.detail,
                    targetName,
                )
            } finally {
                ControlHub.detach()
                QuickRuns.finish(source)
                active--
                refreshSurfaces(this@QuickActionService)
                stopIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    private fun startExternalCommand(intent: Intent): Int {
        val parsed = parseExternalCommand(intent)
        val action = parsed?.first
        val description = parsed?.second ?: getString(R.string.app_name)
        val targetName = action?.target?.let(::displayName) ?: getString(R.string.app_name)
        if (!enterForeground(targetName)) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        if (action == null) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        if (!QuickRuns.start(EXTERNAL_SOURCE)) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        active++
        val controller = ControlHub.attach(this)
        scope.launch {
            try {
                val result = try {
                    controller.runQuickAction(action)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    Log.w(TAG, "external command failed", exception)
                    null
                }
                val outcome = result?.outcome ?: QuickOutcome.FAILED
                texts.failureMessageForLabel(
                    description,
                    outcome,
                    System.currentTimeMillis(),
                    result?.detail,
                    targetName,
                )?.let(::postFailure)
            } finally {
                ControlHub.detach()
                QuickRuns.finish(EXTERNAL_SOURCE)
                active--
                stopIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun finish(
        source: String,
        kind: QuickKind,
        scene: String?,
        outcome: QuickOutcome,
        reportedOn: Boolean?,
        detail: String?,
        targetName: String,
    ) {
        val record = QuickRecord(kind, outcome, System.currentTimeMillis(), reportedOn, detail)
        store.saveResult(source, record)
        texts.failureMessage(record, targetName, scene)?.let(::postFailure)
        refreshSurfaces(this)
    }

    private fun stopIfIdle() {
        if (active > 0) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    private fun displayName(target: ControlTarget): String = when (target) {
        is ControlTarget.Light -> LightLibrary(SharedPreferencesLibraryStorage(this)).displayName(target.address)
        is ControlTarget.Group -> target.name
    }

    /** False when Android refuses the foreground service, typically for a missing Bluetooth permission. */
    private fun enterForeground(target: String): Boolean {
        val notification = Notification.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_stat_timer)
            .setContentTitle(getString(R.string.quick_notification_running, target))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openAppIntent())
            .build()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(ONGOING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(ONGOING_ID, notification)
            }
            true
        } catch (exception: Exception) {
            Log.w(TAG, "could not start foreground service", exception)
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun postFailure(message: String) {
        val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!canNotify) return
        val notification = Notification.Builder(this, CHANNEL_RESULT)
            .setSmallIcon(R.drawable.ic_stat_timer)
            .setContentTitle(getString(R.string.quick_notification_title))
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        getSystemService(NotificationManager::class.java).notify(RESULT_ID, notification)
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ONGOING, getString(R.string.quick_channel_running), NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_RESULT, getString(R.string.quick_channel_result), NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    companion object {
        private const val TAG = "QuickActionService"
        private const val ACTION_EXTERNAL = "io.github.topiautio.blemeshctl.internal.EXTERNAL_ACTION"
        private const val EXTERNAL_SOURCE = "external"
        private const val EXTRA_SOURCE = "source"
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_TARGET_KIND = "target_kind"
        private const val EXTRA_TARGET_VALUE = "target_value"
        private const val EXTRA_ACTION_TYPE = "action_type"
        private const val EXTRA_RED = "red"
        private const val EXTRA_GREEN = "green"
        private const val EXTRA_BLUE = "blue"
        private const val EXTRA_BRIGHTNESS = "brightness"
        private const val EXTRA_SCENE = "scene"
        private const val EXTRA_DESCRIPTION = "description"
        private const val CHANNEL_ONGOING = "quick_running"
        private const val CHANNEL_RESULT = "quick_result"
        private const val ONGOING_ID = 3
        private const val RESULT_ID = 4

        fun intent(context: Context, source: String, kind: QuickKind): Intent =
            Intent(context, QuickActionService::class.java)
                .putExtra(EXTRA_SOURCE, source)
                .putExtra(EXTRA_KIND, kind.name)
                // Distinct data keeps one widget's buttons from sharing a PendingIntent.
                .setData(android.net.Uri.parse("blemeshctl-quick://$source/${kind.name}"))

        /** Build an internal intent carrying a pre-authorized external command from receiver/NFC activity. */
        fun externalIntent(context: Context, action: QuickAction, description: String): Intent {
            val intent = Intent(context, QuickActionService::class.java)
                .setAction(ACTION_EXTERNAL)
                .putExtra(EXTRA_DESCRIPTION, description)
            when (val target = action.target) {
                is ControlTarget.Light -> {
                    intent.putExtra(EXTRA_TARGET_KIND, "light")
                    intent.putExtra(EXTRA_TARGET_VALUE, target.address)
                }
                is ControlTarget.Group -> {
                    intent.putExtra(EXTRA_TARGET_KIND, "group")
                    intent.putExtra(EXTRA_TARGET_VALUE, target.name)
                }
            }
            when (action) {
                is QuickAction.Power -> {
                    intent.putExtra(EXTRA_ACTION_TYPE, if (action.on) "on" else "off")
                }
                is QuickAction.Toggle -> {
                    intent.putExtra(EXTRA_ACTION_TYPE, "toggle")
                }
                is QuickAction.Colour -> {
                    intent.putExtra(EXTRA_ACTION_TYPE, "color")
                    intent.putExtra(EXTRA_RED, action.red)
                    intent.putExtra(EXTRA_GREEN, action.green)
                    intent.putExtra(EXTRA_BLUE, action.blue)
                    intent.putExtra(EXTRA_BRIGHTNESS, action.brightness)
                }
                is QuickAction.White -> {
                    intent.putExtra(EXTRA_ACTION_TYPE, "white")
                    intent.putExtra(EXTRA_BRIGHTNESS, action.brightness)
                }
                is QuickAction.ApplyScene -> {
                    intent.putExtra(EXTRA_ACTION_TYPE, "scene")
                    intent.putExtra(EXTRA_SCENE, action.scene)
                }
            }
            return intent
        }

        private fun parseExternalCommand(intent: Intent): Pair<QuickAction, String>? {
            val targetKind = intent.getStringExtra(EXTRA_TARGET_KIND)
            val targetValue = intent.getStringExtra(EXTRA_TARGET_VALUE) ?: return null
            val target: ControlTarget = when (targetKind) {
                "light" -> ControlTarget.Light(targetValue)
                "group" -> ControlTarget.Group(targetValue)
                else -> return null
            }
            val action: QuickAction = when (intent.getStringExtra(EXTRA_ACTION_TYPE)) {
                "on" -> QuickAction.Power(target, on = true)
                "off" -> QuickAction.Power(target, on = false)
                "toggle" -> (target as? ControlTarget.Light)?.let { QuickAction.Toggle(it) } ?: return null
                "color" -> {
                    val red = intent.getIntExtra(EXTRA_RED, -1)
                    val green = intent.getIntExtra(EXTRA_GREEN, -1)
                    val blue = intent.getIntExtra(EXTRA_BLUE, -1)
                    val brightness = intent.getIntExtra(EXTRA_BRIGHTNESS, -1)
                    if (red !in 0..255 || green !in 0..255 || blue !in 0..255 || brightness !in 1..100) return null
                    QuickAction.Colour(target, red, green, blue, brightness)
                }
                "white" -> {
                    val brightness = intent.getIntExtra(EXTRA_BRIGHTNESS, -1)
                    if (brightness !in 1..100) return null
                    QuickAction.White(target, brightness)
                }
                "scene" -> {
                    val scene = intent.getStringExtra(EXTRA_SCENE)?.takeIf { it.isNotEmpty() } ?: return null
                    QuickAction.ApplyScene(target, scene)
                }
                else -> return null
            }
            val description = intent.getStringExtra(EXTRA_DESCRIPTION) ?: action.toString()
            return action to description
        }

        fun quickStore(context: Context): QuickStore =
            QuickStore(SharedPreferencesLibraryStorage(context, QUICK_PREFERENCES))

        fun quickTexts(context: Context): QuickTexts = QuickTexts(ResourceTextSource(context)) { millis ->
            DateTimeFormatter.ofPattern("H.mm").format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
        }

        /** Redraw the tile and every widget from the stored results. */
        fun refreshSurfaces(context: Context) {
            runCatching {
                TileService.requestListeningState(context, ComponentName(context, QuickTileService::class.java))
            }
            QuickTileService.renderIfListening()
            QuickWidgetProvider.updateAll(context)
        }

        private const val QUICK_PREFERENCES = "blemeshctl_quick"
    }
}

/** Sources with an action running now; in memory, so a killed process leaves nothing stuck. */
object QuickRuns {
    private val running = HashSet<String>()

    @Synchronized
    fun start(source: String): Boolean = running.add(source)

    @Synchronized
    fun finish(source: String) {
        running.remove(source)
    }

    @Synchronized
    fun isRunning(source: String): Boolean = source in running
}
