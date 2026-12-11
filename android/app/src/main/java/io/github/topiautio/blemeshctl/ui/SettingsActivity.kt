package io.github.topiautio.blemeshctl.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.ControlState
import io.github.topiautio.blemeshctl.intent.ExternalCommandStore
import io.github.topiautio.blemeshctl.quick.QuickActionService

/** Mesh credentials, the pure black theme, external automation intents, diagnostics and the safety note. Nothing here talks to a light. */
class SettingsActivity : BaseActivity() {
    private lateinit var meshNameInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var externalCommandStore: ExternalCommandStore
    private lateinit var externalIntentsCheckBox: CheckBox
    private lateinit var externalTokenText: TextView
    private lateinit var copyTokenButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        meshNameInput = findViewById(R.id.meshNameInput)
        passwordInput = findViewById(R.id.passwordInput)
        externalCommandStore = ExternalCommandStore.create(this)
        // Credentials are read again for every connection, and a session opened with other ones is not reused.
        meshNameInput.setText(controller.settings.meshName)
        passwordInput.setText(controller.settings.password)

        findViewById<CheckBox>(R.id.pureBlackCheckBox).apply {
            isChecked = controller.settings.pureBlack
            setOnCheckedChangeListener { _, checked ->
                controller.settings.pureBlack = checked
                // The other screens pick the theme up when they are shown again.
                applyThemeIfChanged()
            }
        }
        externalIntentsCheckBox = findViewById(R.id.externalIntentsCheckBox)
        externalTokenText = findViewById(R.id.externalTokenText)
        copyTokenButton = findViewById(R.id.copyTokenButton)
        externalIntentsCheckBox.isChecked = externalCommandStore.enabled
        externalIntentsCheckBox.setOnCheckedChangeListener { _, checked ->
            externalCommandStore.setEnabled(checked)
            renderExternalCommands()
        }
        copyTokenButton.setOnClickListener {
            val token = externalCommandStore.token ?: return@setOnClickListener
            val clipboard = getSystemService(ClipboardManager::class.java) ?: return@setOnClickListener
            clipboard.setPrimaryClip(ClipData.newPlainText("blemeshctl-token", token))
            Toast.makeText(this, R.string.settings_external_token_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.regenerateTokenButton).setOnClickListener {
            externalCommandStore.regenerateToken()
            renderExternalCommands()
        }
        renderExternalCommands()

        findViewById<View>(R.id.tileLightButton).setOnClickListener { chooseTileLight() }
        findViewById<View>(R.id.diagnosticsButton).setOnClickListener { startActivity(DiagnosticsActivity.intent(this)) }
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
    }

    private fun renderExternalCommands() {
        val token = externalCommandStore.token
        externalTokenText.text = if (token == null) {
            getString(R.string.settings_external_token_none)
        } else {
            getString(R.string.settings_external_token_label, token)
        }
        copyTokenButton.isEnabled = token != null
    }

    override fun render(state: ControlState) {
        super.render(state)
        val address = QuickActionService.quickStore(this).tileAddress
        findViewById<Button>(R.id.tileLightButton).text = getString(
            R.string.settings_tile_light,
            address?.let(controller::displayName) ?: getString(R.string.settings_tile_last_used),
        )
    }

    /** Pick the light the quick-settings tile toggles; nothing is sent to it. */
    private fun chooseTileLight() {
        val store = QuickActionService.quickStore(this)
        val lights = controller.state.lights
        val choices = listOf<String?>(null) + lights.map { it.address }
        val labels = choices.map { address ->
            address?.let(controller::displayName) ?: getString(R.string.settings_tile_last_used)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_tile)
            .setSingleChoiceItems(labels, choices.indexOf(store.tileAddress).coerceAtLeast(0)) { dialog, which ->
                store.tileAddress = choices[which]
                QuickActionService.refreshSurfaces(this)
                render(controller.state)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    override fun onPause() {
        saveCredentials()
        super.onPause()
    }

    private fun saveCredentials() {
        val name = meshNameInput.text.toString()
        val password = passwordInput.text.toString()
        if (name != controller.settings.meshName) controller.settings.meshName = name
        if (password != controller.settings.password) controller.settings.password = password
    }

    companion object {
        fun intent(context: Context): Intent = Intent(context, SettingsActivity::class.java)
    }
}
