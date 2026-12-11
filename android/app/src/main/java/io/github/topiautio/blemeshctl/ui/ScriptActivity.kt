package io.github.topiautio.blemeshctl.ui

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.color.HexColour
import io.github.topiautio.blemeshctl.control.ControlState
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.SharedPreferencesControlStore
import io.github.topiautio.blemeshctl.control.StatusMessage
import io.github.topiautio.blemeshctl.script.BleMeshScript
import io.github.topiautio.blemeshctl.script.Block
import io.github.topiautio.blemeshctl.script.ScriptBlocks
import io.github.topiautio.blemeshctl.script.ScriptException
import io.github.topiautio.blemeshctl.script.ScriptSnippets
import java.io.Reader

/**
 * The `.blemesh` editor, as blocks or as text. A script is validated in full before anything is
 * sent, and runs on the light or group chosen here while the app is open; the bar at the bottom
 * stops it. The text is the saved form: blocks are read from it and written back to it.
 */
class ScriptActivity : BaseActivity() {
    /** The examples bundled as assets. */
    enum class Example(val asset: String, val label: Int) {
        RGB("rgb-cycle.blemesh", R.string.rgb_example),
        RAINBOW("rainbow.blemesh", R.string.rainbow_example),
        SUNRISE("sunrise.blemesh", R.string.sunrise_example),
        CANDLE("candle-flicker.blemesh", R.string.candle_example),
        THUNDERSTORM("thunderstorm.blemesh", R.string.thunderstorm_example),
        POLICE("police-lights.blemesh", R.string.police_example),
        BREATHING("breathing.blemesh", R.string.breathing_example),
    }

    private lateinit var dialogs: LibraryDialogs
    private lateinit var targets: List<ControlTarget>
    private lateinit var targetSpinner: Spinner
    private lateinit var modeGroup: RadioGroup
    private lateinit var blockScroll: View
    private lateinit var textPane: View
    private lateinit var editor: EditText
    private lateinit var undoButton: View
    private lateinit var runButton: Button
    private lateinit var blocks: BlockEditor

    /** Whether the text is shown; otherwise the blocks are, and the text is written from them. */
    private var asText = false
    private var ignoreModeChange = false

    /** The error last shown about the text, to take back once the text reads as blocks. */
    private var textError: StatusMessage? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_script)
        dialogs = LibraryDialogs(this, controller)
        targetSpinner = findViewById(R.id.targetSpinner)
        modeGroup = findViewById(R.id.editorModeGroup)
        blockScroll = findViewById(R.id.blockScroll)
        textPane = findViewById(R.id.textPane)
        editor = findViewById(R.id.scriptEditor)
        undoButton = findViewById(R.id.undoButton)
        runButton = findViewById(R.id.runButton)
        blocks = BlockEditor(
            this,
            findViewById<ScrollView>(R.id.blockScroll),
            findViewById(R.id.blockList),
            findViewById(R.id.blockBanner),
            newColour = { HexColour.parse(controller.settings.colour) ?: DEFAULT_COLOUR },
            status = controller::postStatus,
            onChange = ::blocksChanged,
        )

        setUpTargets(controller.state)
        setUpSnippets()
        val script = controller.settings.script ?: getString(R.string.default_script)
        if (controller.settings.scriptAsText) showText(script) else showBlocks(script)
        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (ignoreModeChange) return@setOnCheckedChangeListener
            if (checkedId == R.id.blocksMode) {
                if (showBlocks(editor.text.toString())) leaveText()
            } else {
                showText(ScriptBlocks.toText(blocks.blocks))
            }
            saveScript()
        }
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<View>(R.id.menuButton).setOnClickListener(::showMenu)
        findViewById<View>(R.id.addBlockButton).setOnClickListener { blocks.addAtEnd() }
        undoButton.setOnClickListener { blocks.undo() }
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

    // Blocks and text.

    /** Show [text] as blocks. Text with an error stays text, with the error line selected. */
    private fun showBlocks(text: String): Boolean {
        val read = try {
            ScriptBlocks.fromText(text, SOURCE)
        } catch (exception: ScriptException) {
            showText(text)
            showTextError(ScriptException(getString(R.string.script_not_blocks, exception.message), exception.line))
            return false
        }
        if (ScriptBlocks.rows(read).size > MAX_BLOCK_ROWS) {
            // Thousands of cards would make the screen crawl; such a script is edited as text.
            showText(text)
            controller.postStatus(resources.getQuantityString(R.plurals.script_too_long_for_blocks, MAX_BLOCK_ROWS, MAX_BLOCK_ROWS))
            return false
        }
        asText = false
        blocks.load(read)
        showMode()
        return true
    }

    /** The text became blocks: the keyboard would only cover them, and its error no longer holds. */
    private fun leaveText() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(editor.windowToken, 0)
        // Another message, such as a failed connection, stays.
        if (textError != null && controller.state.status == textError) controller.postStatus(getString(R.string.script_as_blocks))
        textError = null
    }

    private fun showTextError(error: ScriptException) {
        controller.showError(error)
        textError = controller.state.status
        selectLine(error.line)
    }

    private fun showText(text: String) {
        editor.setText(text)
        asText = true
        showMode()
    }

    private fun showMode() {
        blockScroll.visibility = if (asText) View.GONE else View.VISIBLE
        textPane.visibility = if (asText) View.VISIBLE else View.GONE
        ignoreModeChange = true
        modeGroup.check(if (asText) R.id.textMode else R.id.blocksMode)
        ignoreModeChange = false
        blocksChanged()
    }

    private fun blocksChanged() {
        undoButton.visibility = if (!asText && blocks.canUndo) View.VISIBLE else View.GONE
        // Saved at once, so a block edit survives even if the app is closed from the recents.
        if (!asText) saveScript()
    }

    private fun currentText(): String = if (asText) editor.text.toString() else ScriptBlocks.toText(blocks.blocks)

    /** Select source line [line] in the text, as an error message counts lines. */
    private fun selectLine(line: Int?) {
        val range = line?.let { ScriptSnippets.lineRange(editor.text.toString(), it) } ?: return
        editor.requestFocus()
        editor.setSelection(range.first, range.last + 1)
    }

    /** Buttons above the text that add a ready-made line, and the syntax help. */
    private fun setUpSnippets() {
        val row = findViewById<LinearLayout>(R.id.snippetRow)
        fun chip(label: String, icon: Int? = null, onClick: () -> Unit) {
            row.addView(
                Button(this, null, 0, R.style.Widget_BleMeshCtl_Chip).apply {
                    text = label
                    icon?.let { setCompoundDrawablesRelativeWithIntrinsicBounds(it, 0, 0, 0) }
                    setOnClickListener { onClick() }
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                },
            )
        }
        chip(getString(R.string.script_syntax_button), R.drawable.ic_help) { showSyntax() }
        val snippets = listOf(
            Block.On,
            Block.Off,
            Block.Colour(HexColour.parse(controller.settings.colour) ?: DEFAULT_COLOUR),
            Block.White(),
            Block.Wait(BlockDialogs.DEFAULT_WAIT),
            Block.WaitUntil(7, 0),
            Block.Fade("ff0000 100 to 0000ff 100 over 5s"),
            Block.SetVar("x", "1"),
            Block.DynamicLine("color random", isLightCommand = true, isDelay = false),
            Block.Repeat(BlockDialogs.DEFAULT_COUNT, listOf(Block.Wait(BlockDialogs.DEFAULT_WAIT))),
            Block.Forever(listOf(Block.Wait(BlockDialogs.DEFAULT_WAIT))),
            Block.Rainbow(BlockDialogs.DEFAULT_RAINBOW),
            Block.Comment(""),
        )
        for (block in snippets) chip(getString(BlockStyle.title(block))) { insertSnippet(block) }
    }

    private fun insertSnippet(block: Block) {
        // Without the cursor in the text, the line goes to the end.
        val cursor = if (editor.hasFocus()) editor.selectionStart else editor.length()
        val insertion = ScriptSnippets.insert(editor.text.toString(), cursor, block)
        editor.text.replace(insertion.start, insertion.end, insertion.replacement)
        editor.requestFocus()
        editor.setSelection(insertion.selectionStart, insertion.selectionEnd)
        getSystemService(InputMethodManager::class.java)?.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun showSyntax() {
        val help = SpannableStringBuilder()
        help.append(getString(R.string.script_syntax_intro)).append("\n\n")
        for ((syntax, meaning) in resources.getStringArray(R.array.script_syntax).toList().chunked(2)) {
            code(help, syntax, bold = true)
            help.append('\n').append(meaning).append("\n\n")
        }
        help.append(getString(R.string.script_syntax_example_intro)).append("\n\n")
        code(help, getString(R.string.script_syntax_example), bold = false)
        val text = TextView(this).apply {
            this.text = help
            setTextAppearance(R.style.TextAppearance_BleMeshCtl)
            setTextIsSelectable(true)
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.script_syntax_title)
            .setView(ScrollView(this).apply { addView(text) })
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun code(builder: SpannableStringBuilder, text: String, bold: Boolean) {
        val start = builder.length
        builder.append(text)
        builder.setSpan(TypefaceSpan("monospace"), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (bold) builder.setSpan(StyleSpan(Typeface.BOLD), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    // Requests, files and running.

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
                dialogs.saveScene(listOf(LibraryDialogs.SceneOption(getString(R.string.scene_option_script)) { currentText() }))
                true
            }
        }.show()
    }

    private fun run() {
        val target = selectedTarget() ?: return
        if (!asText) {
            // Blocks name their own problems; the text written from them is still checked below.
            ScriptBlocks.problems(blocks.blocks).firstOrNull()?.let { problem ->
                blocks.reveal(problem)
                controller.showError(ScriptException(blocks.problemText(problem)))
                return
            }
        }
        val program = try {
            // The whole script is checked before the first command is sent.
            BleMeshScript.parse(currentText(), SOURCE)
        } catch (exception: ScriptException) {
            if (asText) showTextError(exception) else controller.showError(exception)
            return
        }
        if (!readyToSend()) return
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
        val current = currentText()
        val replace = {
            // The status goes first, so an error from reading the blocks is what stays visible.
            controller.postStatus(status)
            if (asText) editor.setText(text) else showBlocks(text)
            saveScript()
        }
        if (current.isBlank() || sameScript(current, text) || sameScript(current, getString(R.string.default_script))) {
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

    /** Whether two scripts differ only in layout, such as blank lines, which blocks do not keep. */
    private fun sameScript(first: String, second: String): Boolean {
        fun normal(text: String) = try {
            ScriptBlocks.toText(ScriptBlocks.fromText(text))
        } catch (exception: ScriptException) {
            text.trim()
        }
        return normal(first) == normal(second)
    }

    private fun saveScript() {
        controller.settings.script = currentText()
        controller.settings.scriptAsText = asText
    }

    companion object {
        private const val EXTRA_EXAMPLE = "io.github.topiautio.blemeshctl.extra.EXAMPLE"
        private const val EXTRA_SCENE = "io.github.topiautio.blemeshctl.extra.SCENE"
        private const val EXTRA_OPEN_FILE = "io.github.topiautio.blemeshctl.extra.OPEN_FILE"
        private const val MAX = SharedPreferencesControlStore.MAX_SCRIPT_CHARACTERS
        private const val SOURCE = "editor.blemesh"
        private const val DEFAULT_COLOUR = 0xFF0000
        private const val MAX_BLOCK_ROWS = 400

        /** The editor with its saved script; [example] or [scene] is offered in its place, or a file with [openFile]. */
        fun intent(context: Context, example: Example? = null, scene: String? = null, openFile: Boolean = false): Intent =
            Intent(context, ScriptActivity::class.java).apply {
                example?.let { putExtra(EXTRA_EXAMPLE, it.name) }
                scene?.let { putExtra(EXTRA_SCENE, it) }
                if (openFile) putExtra(EXTRA_OPEN_FILE, true)
            }
    }
}
