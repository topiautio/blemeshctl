package io.github.topiautio.blemeshctl.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.AndroidBluetoothAccess
import io.github.topiautio.blemeshctl.control.ControlHub
import io.github.topiautio.blemeshctl.control.ControlState
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.LightController
import io.github.topiautio.blemeshctl.control.SharedPreferencesControlStore
import kotlin.math.roundToInt

/**
 * Shared behaviour of every screen: theme, the shared [LightController], the Bluetooth gate,
 * and the bar at the bottom that shows the status and the running script or scene.
 *
 * Layouts include `view_activity_bar` to get the bar. Subclasses draw in [render], calling super.
 */
abstract class BaseActivity : Activity() {
    protected lateinit var controller: LightController
        private set

    private val listener: (ControlState) -> Unit = { render(it) }
    private val handler = Handler(Looper.getMainLooper())
    private val refresher = object : Runnable {
        override fun run() {
            // Connections close on their own after a while; redraw so cards do not go stale.
            controller.refresh()
            handler.postDelayed(this, REFRESH_MILLIS)
        }
    }

    private var activityBar: View? = null
    private var statusRow: View? = null
    private var statusText: TextView? = null
    private var progress: ProgressBar? = null
    private var workRow: View? = null
    private var workText: TextView? = null
    private var stopButton: Button? = null
    private var fullStatus: String? = null
    private var pureBlackApplied = false

    override fun onCreate(savedInstanceState: Bundle?) {
        // The window background and system bar colours are read when the decor is installed,
        // so the theme has to be chosen before the activity is created.
        pureBlackApplied = wantsPureBlack(SharedPreferencesControlStore(this).pureBlack)
        if (pureBlackApplied) setTheme(R.style.Theme_BleMeshCtl_PureBlack)
        super.onCreate(savedInstanceState)
        controller = ControlHub.attach(this)
    }

    override fun onRestart() {
        super.onRestart()
        // The setting may have changed on the settings screen while this one was hidden.
        applyThemeIfChanged()
    }

    override fun onContentChanged() {
        super.onContentChanged()
        activityBar = findViewById(R.id.activityBar)
        statusRow = findViewById(R.id.statusRow)
        statusText = findViewById(R.id.statusText)
        progress = findViewById(R.id.activityProgress)
        workRow = findViewById(R.id.workRow)
        workText = findViewById(R.id.workText)
        stopButton = findViewById(R.id.stopButton)
        stopButton?.setOnClickListener { controller.stopProgram() }
        statusRow?.setOnClickListener { showFullStatus() }
    }

    override fun onStart() {
        super.onStart()
        controller.addListener(listener)
        render(controller.state)
        handler.postDelayed(refresher, REFRESH_MILLIS)
    }

    override fun onStop() {
        handler.removeCallbacks(refresher)
        controller.removeListener(listener)
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        ControlHub.detach(this)
        super.onDestroy()
    }

    /** Draw [state]. Called whenever it changes while the screen is started. */
    protected open fun render(state: ControlState) {
        val runningProgram = state.work?.takeIf { it.program }
        if (runningProgram != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val bar = activityBar ?: return
        val status = state.status
        fullStatus = status?.text
        statusText?.text = status?.text.orEmpty()
        statusText?.setTextColor(getColor(if (status?.error == true) R.color.warning_text else R.color.text_primary))
        statusRow?.visibility = if (status != null) View.VISIBLE else View.GONE
        progress?.visibility = if (state.busy || state.connecting.isNotEmpty()) View.VISIBLE else View.INVISIBLE
        val stoppable = runningProgram ?: state.work?.takeIf { state.canSupersede }
        workRow?.visibility = if (stoppable != null) View.VISIBLE else View.GONE
        if (stoppable != null) {
            workText?.text = getString(R.string.work_running, stoppable.title, controller.displayName(stoppable.target))
        }
        bar.visibility = if (status != null || stoppable != null) View.VISIBLE else View.GONE
    }

    /**
     * Check the permission and the adapter before Bluetooth work, asking the system for what is
     * missing. Returns true when the work can start; otherwise [onBluetoothReady] follows once the
     * user has granted the permission or switched Bluetooth on.
     */
    @SuppressLint("MissingPermission")
    protected fun ensureBluetooth(): Boolean {
        val adapter = AndroidBluetoothAccess.adapter(this)
        if (adapter == null) {
            controller.postStatus(getString(R.string.bluetooth_no_adapter))
            return false
        }
        if (!AndroidBluetoothAccess.hasPermission(this)) {
            controller.postStatus(getString(R.string.bluetooth_permission_missing))
            requestBluetoothPermission()
            return false
        }
        if (!AndroidBluetoothAccess.isEnabled(adapter)) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQUEST_ENABLE_BLUETOOTH)
                controller.postStatus(getString(R.string.bluetooth_enable))
            } catch (exception: Exception) {
                controller.showError(exception)
            }
            return false
        }
        return true
    }

    /** No blocking work is running and Bluetooth can be used; otherwise say why. */
    protected fun readyToSend(target: ControlTarget? = null): Boolean {
        val blocked = if (target != null) controller.state.isLockedFor(target) else controller.state.busy
        if (blocked) {
            controller.postStatus(getString(R.string.timer_busy))
            return false
        }
        return ensureBluetooth()
    }

    protected fun requestBluetoothPermission() {
        requestPermissions(AndroidBluetoothAccess.permissions(), REQUEST_BLUETOOTH_PERMISSIONS)
    }

    /** The permission was granted or Bluetooth was switched on from this screen. */
    protected open fun onBluetoothReady() = Unit

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_BLUETOOTH_PERMISSIONS) return
        if (AndroidBluetoothAccess.hasPermission(this)) {
            controller.postStatus(getString(R.string.bluetooth_permission_granted))
            onBluetoothReady()
        } else {
            controller.postStatus(getString(R.string.bluetooth_permission_denied))
        }
    }

    @Deprecated("Deprecated by Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_ENABLE_BLUETOOTH && resultCode == RESULT_OK) {
            controller.postStatus(getString(R.string.bluetooth_enabled))
            onBluetoothReady()
        }
    }

    /** Draw the screen again when the pure black setting no longer matches the theme it was drawn with. */
    protected fun applyThemeIfChanged() {
        // The shared controller outlives the recreation, so connections and running work carry on.
        if (wantsPureBlack(controller.settings.pureBlack) != pureBlackApplied) recreate()
    }

    /** Notifications were asked for once and refused, so timers run without them. */
    protected fun notificationsHidden(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            controller.settings.askedNotifications

    /** A small rounded colour sample with an outline, so white stays visible on a white card. */
    protected fun swatch(rgb: Int, radiusDp: Int): GradientDrawable = swatchDrawable(this, rgb, radiusDp)

    /** Colour the [part] of [text] that tells the connection status. */
    protected fun toned(part: String, text: String, tone: ControlTexts.Tone): CharSequence {
        val colour = when (tone) {
            ControlTexts.Tone.GOOD -> R.color.accent
            ControlTexts.Tone.WARNING -> R.color.warning_text
            ControlTexts.Tone.NEUTRAL -> return text
        }
        val start = text.indexOf(part)
        if (start < 0) return text
        return SpannableString(text).apply {
            setSpan(ForegroundColorSpan(getColor(colour)), start, start + part.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    protected fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun showFullStatus() {
        val text = fullStatus ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.status_title)
            .setMessage(text)
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun wantsPureBlack(setting: Boolean): Boolean = setting && isNightMode()

    private fun isNightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    companion object {
        const val REQUEST_BLUETOOTH_PERMISSIONS = 100
        const val REQUEST_ENABLE_BLUETOOTH = 101
        const val REQUEST_OPEN_SCRIPT = 102
        const val REQUEST_NOTIFICATIONS = 103
        const val REQUEST_PICK_PHOTO = 104
        const val REQUEST_TAKE_PHOTO = 105
        private const val REFRESH_MILLIS = 15_000L
    }
}
