package io.github.topiautio.blemeshctl.quick

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.SharedPreferencesControlStore
import io.github.topiautio.blemeshctl.library.LightLibrary
import io.github.topiautio.blemeshctl.library.SharedPreferencesLibraryStorage
import io.github.topiautio.blemeshctl.ui.SettingsActivity
import java.lang.ref.WeakReference

/**
 * The quick-settings tile: a tap reads the chosen light's state, sends the opposite, and reads
 * it again. The tile is drawn as on only when the light itself reported on after that; otherwise
 * it stays neutral and its subtitle says what happened and when.
 */
class QuickTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        listening = WeakReference(this)
        render()
    }

    override fun onStopListening() {
        if (listening?.get() === this) listening = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (address() == null) {
            openApp(SettingsActivity.intent(this))
            return
        }
        val intent = QuickActionService.intent(this, QuickStore.TILE_SOURCE, QuickKind.TOGGLE)
        try {
            startForegroundService(intent)
        } catch (exception: IllegalStateException) {
            // Android 12 and newer may refuse a foreground service started from the background;
            // a short-lived activity may start it instead.
            Log.w(TAG, "starting the service from the tile was refused; using an activity", exception)
            openApp(QuickLaunchActivity.intent(this, intent))
        }
        render()
    }

    private fun address(): String? =
        QuickActionService.quickStore(this).tileAddress ?: SharedPreferencesControlStore(this).lastLight()?.address

    private fun render() {
        val tile = qsTile ?: return
        val texts = QuickActionService.quickTexts(this)
        val address = address()
        val record = QuickActionService.quickStore(this).result(QuickStore.TILE_SOURCE)
        val running = QuickRuns.isRunning(QuickStore.TILE_SOURCE)
        tile.label = address?.let { LightLibrary(SharedPreferencesLibraryStorage(this)).displayName(it) }
            ?: getString(R.string.quick_tile_label)
        val subtitle = texts.tileSubtitle(record, running, address != null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = subtitle
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) tile.stateDescription = subtitle
        tile.state = if (texts.tileActive(record, running)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        private const val TAG = "QuickTileService"

        /** The tile while its panel is open; requestListeningState() does not redraw it then. */
        @Volatile
        private var listening: WeakReference<QuickTileService>? = null

        /** Redraw the tile now if its panel is open; otherwise it is drawn when the panel opens. */
        fun renderIfListening() {
            Handler(Looper.getMainLooper()).post { listening?.get()?.render() }
        }
    }
}
