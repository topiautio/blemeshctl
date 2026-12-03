package io.github.topiautio.blemeshctl.ui

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Spinner
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.ControlState
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.SharedPreferencesControlStore
import io.github.topiautio.blemeshctl.script.BleMeshScript
import io.github.topiautio.blemeshctl.script.ScriptException
import java.io.Reader

/**
 * The `.blemesh` editor. A script is validated in full before anything is sent, and runs on the
 * light or group chosen here while the app is open; the bar at the bottom stops it.
 */
class ScriptActivity : BaseActivity() {
    /** The examples bundled as assets. */
    enum class Example(val asset: String, val label: Int) {
        RGB("rgb-cycle.blemesh", R.string.rgb_example),
        RAINBOW("rainbow.blemesh", R.string.rainbow_example),
    }

    private lateinit var dialogs: LibraryDialogs
    private lateinit var targets: List<ControlTarget>
    private lateinit var targetSpinner: Spinner
    private lateinit var editor: EditText
    private lateinit var runButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_script)
        dialogs = LibraryDialogs(this, controller)
        targetSpinner = findViewById(R.id.targetSpinner)
        editor = findViewById(R.id.scriptEditor)
        runButton = findViewById(R.id.runButton)

        setUpTargets(controller.state)
        editor.setText(controller.settings.script ?: getString(R.string.default_script))
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<View>(R.id.menuButton).setOnClickListener(::showMenu)
        runButton.setOnClickListener { run() }
        // Only a fresh screen acts on its request; a recreated one already did.
        if (savedInstanceState == null) handleRequest(intent)
    }

    override fun onStart() {
        super.onStart()
        selectedTarget()?.let(controller::prepare)
    }

    override fun onPause() {
        saveScript()
        super.onPause()
    }

    override fun render(state: ControlState) {
        super.render(state)
        runButton.isEnabled = !state.busy && targets.isNotEmpty()
    }

    @Deprecated("Deprecated by Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_OPEN_SCRIPT && resultCode == RESULT_OK) readScriptFile(data)
    }

    /** Groups first, then lights; the script's group, or else the last light used, is chosen. */
    private fun setUpTargets(state: ControlState) {
        targets = state.groups.map { ControlTarget.Group(it.name) } + state.lights.map { ControlTarget.Light(it.address) }
        targetSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            targets.map { target ->
                when (target) {
                    is ControlTarget.Group -> getString(R.string.timer_target_group, target.name)
                    is ControlTarget.Light -> controller.displayName(target.address)
                }
            },
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        val wanted = controller.settings.scriptGroup?.let { ControlTarget.Group(it) }
            ?: state.lastUsed?.let { ControlTarget.Light(it) }
        targets.indexOfFirst { it.key == wanted?.key }.takeIf { it >= 0 }?.let { targetSpinner.setSelection(it) }
        val none = targets.isEmpty()
        targetSpinner.visibility = if (none) View.GONE else View.VISIBLE
        findViewById<View>(R.id.noTargetsText).visibility = if (none) View.VISIBLE else View.GONE
        targetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val target = targets.getOrNull(position) ?: return
                controller.settings.scriptGroup = (target as? ControlTarget.Group)?.name
                // A light is connected ahead of time, so the script starts without waiting.
                controller.prepare(target)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun selectedTarget(): ControlTarget? = targets.getOrNull(targetSpinner.selectedItemPosition)

    private fun handleRequest(request: Intent) {
        request.getStringExtra(EXTRA_EXAMPLE)?.let { name ->
            Example.entries.firstOrNull { it.name == name }?.let(::loadExample)
        }
        request.getStringExtra(EXTRA_SCENE)?.let { name ->
            controller.scene(name)?.let { scene -> offer(scene.script, getString(R.string.scene_opened_in_editor, scene.name)) }
        }
        if (request.getBooleanExtra(EXTRA_OPEN_FILE, false)) openFile()
    }

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            for (example in Example.entries) {
                menu.add(getString(R.string.load_example, getString(example.label))).setOnMenuItemClickListener {
                    loadExample(example)
                    true
                }
            }
            menu.add(R.string.open_script_file).setOnMenuItemClickListener {
                openFile()
                true
            }
            menu.add(R.string.save_as_scene).setOnMenuItemClickListener {
                dialogs.saveScene(listOf(LibraryDialogs.SceneOption(getString(R.string.scene_option_script)) { editor.text.toString() }))
                true
            }
        }.show()
    }

    private fun run() {
        val target = selectedTarget() ?: return
        val program = try {
            // The whole script is checked before the first command is sent.
            BleMeshScript.parse(editor.text.toString(), "editor.blemesh")
        } catch (exception: ScriptException) {
            controller.showError(exception)
            return
        }
        if (controller.state.busy) {
            controller.postStatus(getString(R.string.timer_busy))
            return
        }
        if (!ensureBluetooth()) return
        saveScript()
        controller.runScript(target, program)
    }

    private fun loadExample(example: Example) {
        val text = try {
            assets.open(example.asset).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (exception: Exception) {
            controller.showError(exception)
            return
        }
        offer(text, getString(R.string.example_loaded, getString(example.label)))
    }

    private fun openFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_OPEN_SCRIPT)
        } catch (exception: ActivityNotFoundException) {
            controller.showError(exception)
        }
    }

    private fun readScriptFile(data: Intent?) {
        val uri = data?.data ?: return
        val text = try {
            contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use(::readLimited)
        } catch (exception: Exception) {
            controller.showError(exception)
            return
        }
        when {
            text == null -> controller.postStatus(getString(R.string.script_file_unreadable))
            text.length > MAX -> controller.postStatus(resources.getQuantityString(R.plurals.script_file_too_large, MAX, MAX))
            else -> offer(text, getString(R.string.script_file_opened))
        }
    }

    /** Read at most one character past the limit, so a huge file is refused without loading it all. */
    private fun readLimited(reader: Reader): String {
        val buffer = CharArray(MAX + 1)
        var length = 0
        while (length < buffer.size) {
            val read = reader.read(buffer, length, buffer.size - length)
            if (read < 0) break
            length += read
        }
        return String(buffer, 0, length)
    }

    /** Put [text] in the editor, asking first when that would throw away a script of the user's own. */
    private fun offer(text: String, status: String) {
        val current = editor.text.toString()
        val replace = {
            editor.setText(text)
            saveScript()
            controller.postStatus(status)
        }
        if (current.isBlank() || current == text || current == getString(R.string.default_script)) {
            replace()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.replace_script_title)
            .setMessage(R.string.replace_script_message)
            .setPositiveButton(R.string.replace) { _, _ -> replace() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun saveScript() {
        controller.settings.script = editor.text.toString()
    }

    companion object {
        private const val EXTRA_EXAMPLE = "io.github.topiautio.blemeshctl.extra.EXAMPLE"
        private const val EXTRA_SCENE = "io.github.topiautio.blemeshctl.extra.SCENE"
        private const val EXTRA_OPEN_FILE = "io.github.topiautio.blemeshctl.extra.OPEN_FILE"
        private const val MAX = SharedPreferencesControlStore.MAX_SCRIPT_CHARACTERS

        /** The editor with its saved script; [example] or [scene] is offered in its place, or a file with [openFile]. */
        fun intent(context: Context, example: Example? = null, scene: String? = null, openFile: Boolean = false): Intent =
            Intent(context, ScriptActivity::class.java).apply {
                example?.let { putExtra(EXTRA_EXAMPLE, it.name) }
                scene?.let { putExtra(EXTRA_SCENE, it) }
                if (openFile) putExtra(EXTRA_OPEN_FILE, true)
            }
    }
}
