package io.github.topiautio.blemeshctl.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.AndroidBluetoothAccess
import io.github.topiautio.blemeshctl.control.ControlState
import io.github.topiautio.blemeshctl.timer.ResourceTextSource
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Diagnostiikka: why a light cannot be reached. Shows the adapter, permission and Bluetooth state,
 * each light's connection, its signal from the latest scan, and the latest error. Nothing here
 * sends anything to a light; **Skannaa** only listens for advertisements.
 */
class DiagnosticsActivity : BaseActivity() {
    private lateinit var sections: LinearLayout
    private lateinit var report: DiagnosticsReport
    private var plainText = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostics)
        sections = findViewById(R.id.sections)
        val texts = ResourceTextSource(this)
        report = DiagnosticsReport(texts, ControlTexts(texts), ::clockTime)
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<View>(R.id.scanButton).setOnClickListener { if (readyToSend()) controller.scan() }
        findViewById<View>(R.id.copyButton).setOnClickListener { copyReport() }
    }

    override fun onBluetoothReady() {
        controller.scan()
    }

    override fun render(state: ControlState) {
        super.render(state)
        val built = report.build(state, environment())
        plainText = report.plainText(built)
        findViewById<View>(R.id.scanButton).isEnabled = !state.busy
        sections.removeAllViews()
        for (section in built) {
            sections.addView(
                TextView(this).apply {
                    text = section.title
                    setTextAppearance(R.style.TextAppearance_BleMeshCtl_Section)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isAccessibilityHeading = true
                    setPadding(dp(4), dp(20), dp(4), dp(4))
                },
            )
            sections.addView(
                TextView(this).apply {
                    text = section.lines.joinToString("\n")
                    setTextAppearance(R.style.TextAppearance_BleMeshCtl)
                    setTextIsSelectable(true)
                    setPadding(dp(4), 0, dp(4), 0)
                },
            )
        }
    }

    private fun environment(): DiagnosticsEnvironment {
        val adapter = AndroidBluetoothAccess.adapter(this)
        val permission = AndroidBluetoothAccess.hasPermission(this)
        return DiagnosticsEnvironment(
            hasAdapter = adapter != null,
            permissionGranted = permission,
            bluetoothOn = adapter != null && permission && AndroidBluetoothAccess.isEnabled(adapter),
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            appVersion = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?",
        )
    }

    private fun copyReport() {
        getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(getString(R.string.diagnostics_title), plainText))
        // Android 13 and newer confirm a copy themselves.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, R.string.diagnostics_copied, Toast.LENGTH_SHORT).show()
        }
    }

    private fun clockTime(millis: Long): String =
        DateTimeFormatter.ofPattern("H.mm.ss").format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))

    companion object {
        fun intent(context: Context): Intent = Intent(context, DiagnosticsActivity::class.java)
    }
}
