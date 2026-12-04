package io.github.topiautio.blemeshctl.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import io.github.topiautio.blemeshctl.R

/** Mesh credentials, the pure black theme, the way to diagnostics and the safety note. Nothing here talks to a light. */
class SettingsActivity : BaseActivity() {
    private lateinit var meshNameInput: EditText
    private lateinit var passwordInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        meshNameInput = findViewById(R.id.meshNameInput)
        passwordInput = findViewById(R.id.passwordInput)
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
        findViewById<View>(R.id.diagnosticsButton).setOnClickListener { startActivity(DiagnosticsActivity.intent(this)) }
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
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
