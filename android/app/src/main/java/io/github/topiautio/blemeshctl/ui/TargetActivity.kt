package io.github.topiautio.blemeshctl.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.color.ColorWheelView
import io.github.topiautio.blemeshctl.color.HexColour
import io.github.topiautio.blemeshctl.control.ControlState
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.LinkStatus
import io.github.topiautio.blemeshctl.control.QuickCommand
import io.github.topiautio.blemeshctl.control.SharedPreferencesControlStore
import io.github.topiautio.blemeshctl.library.LightGroup
import io.github.topiautio.blemeshctl.library.LightNames
import io.github.topiautio.blemeshctl.library.Scene
import io.github.topiautio.blemeshctl.library.SceneControls
import io.github.topiautio.blemeshctl.library.SceneText
import io.github.topiautio.blemeshctl.protocol.TelinkProtocol
import io.github.topiautio.blemeshctl.timer.ResourceTextSource
import java.util.Locale

/**
 * One light or one group: on and off, colour or white with brightness, scenes and actions.
 *
 * Every control sends at once (the wheel and the slider when released, a typed colour code once it
 * is complete); nothing on this screen shows a light's state, only what was sent last and whether
 * the light acknowledged it.
 */
class TargetActivity : BaseActivity() {
    private lateinit var target: ControlTarget
    private lateinit var texts: ControlTexts
    private lateinit var dialogs: LibraryDialogs

    private lateinit var titleText: TextView
    private lateinit var metaText: TextView
    private lateinit var onButton: Button
    private lateinit var offButton: Button
    private lateinit var sentSwatch: View
    private lateinit var sentText: TextView
    private lateinit var reportedText: TextView
    private lateinit var readStateButton: Button
    private lateinit var lockText: TextView
    private lateinit var modeGroup: RadioGroup
    private lateinit var colourPanel: View
    private lateinit var colourWheel: ColorWheelView
    private lateinit var colourSwatch: View
    private lateinit var colourHex: HexColourField
    private lateinit var whiteHint: TextView
    private lateinit var brightnessLabel: TextView
    private lateinit var brightnessSeek: SeekBar
    private lateinit var sceneChips: FlowLayout
    private lateinit var scenesHint: TextView
    private lateinit var renameButton: Button
    private lateinit var editGroupButton: Button
    private lateinit var deleteGroupButton: Button
    private lateinit var detailsText: TextView

    private var whiteMode = false
    private var ignoreModeChange = false
    private var renderedScenes: List<Scene>? = null
    private val handler = Handler(Looper.getMainLooper())
    private val sendSettledBrightness = Runnable { sendCurrentMode() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val restored = savedInstanceState?.getString(STATE_GROUP)?.let { ControlTarget.Group(it) }
        target = restored ?: targetFrom(intent) ?: run {
            finish()
            return
        }
        setContentView(R.layout.activity_target)
        texts = ControlTexts(ResourceTextSource(this))
        dialogs = LibraryDialogs(this, controller)
        bindViews()
        whiteMode = savedInstanceState?.getBoolean(STATE_WHITE) ?: false
        restoreControls()
        configureListeners()
    }

    override fun onStart() {
        super.onStart()
        controller.prepare(target)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_WHITE, whiteMode)
        (target as? ControlTarget.Group)?.let { outState.putString(STATE_GROUP, it.name) }
    }

    override fun onDestroy() {
        handler.removeCallbacks(sendSettledBrightness)
        if (::colourHex.isInitialized) colourHex.release()
        super.onDestroy()
    }

    override fun onBluetoothReady() = controller.prepare(target)

    override fun render(state: ControlState) {
        super.render(state)
        val current = target
        val busy = state.busy
        when (current) {
            is ControlTarget.Light -> renderLight(state, current.address.uppercase(Locale.ROOT))
            is ControlTarget.Group -> {
                val group = state.group(current.name)
                if (group == null) {
                    // Deleted, here or on another screen.
                    finish()
                    return
                }
                renderGroup(state, group)
            }
        }
        val sent = state.sent(current)
        sentText.text = texts.sent(sent)
        val rgb = sent?.rgb
        sentSwatch.visibility = if (rgb != null) View.VISIBLE else View.GONE
        if (rgb != null) sentSwatch.background = swatch(rgb, 6)

        listOf<View>(onButton, offButton, colourWheel, brightnessSeek, editGroupButton, deleteGroupButton)
            .forEach { it.isEnabled = !busy }
        colourHex.setEnabled(!busy)
        for (index in 0 until modeGroup.childCount) modeGroup.getChildAt(index).isEnabled = !busy
        renderScenes(state.scenes, busy)
    }

    private fun renderLight(state: ControlState, address: String) {
        val status = state.linkStatus(address)
        val name = controller.displayName(address)
        titleText.text = name
        title = name
        val meta = texts.lightMeta(status, address, named = controller.alias(address) != null)
        metaText.text = toned(texts.linkStatus(status), meta, texts.tone(status))
        lockText.visibility = if (status == LinkStatus.TIMER) View.VISIBLE else View.GONE
        val reported = texts.reported(state.reported(address))
        reportedText.text = reported
        reportedText.visibility = if (reported != null) View.VISIBLE else View.GONE
        readStateButton.visibility = View.VISIBLE
        readStateButton.isEnabled = !state.busy && status != LinkStatus.TIMER
        detailsText.text = state.light(address)?.info?.details() ?: getString(R.string.light_details_pending, address)
    }

    private fun renderGroup(state: ControlState, group: LightGroup) {
        val link = state.groupLink(group)
        titleText.text = group.name
        title = group.name
        val summary = texts.groupLink(link)
        metaText.text = toned(summary, texts.groupMeta(group.members.size, link), texts.tone(link))
        lockText.visibility = if (link.timer) View.VISIBLE else View.GONE
        // Status is read one light at a time.
        reportedText.visibility = View.GONE
        readStateButton.visibility = View.GONE
        detailsText.text = getString(R.string.group_members_line, group.members.joinToString { controller.displayName(it) })
    }

    private fun renderScenes(scenes: List<Scene>, busy: Boolean) {
        if (scenes != renderedScenes) {
            renderedScenes = scenes
            sceneChips.removeAllViews()
            for (scene in scenes) sceneChips.addView(sceneChip(scene))
            sceneChips.addView(
                Button(this, null, 0, R.style.Widget_BleMeshCtl_Chip_Add).apply {
                    setText(R.string.save)
                    contentDescription = getString(R.string.save_scene_title)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_add, 0, 0, 0)
                    setOnClickListener { showSaveScene() }
                },
            )
            scenesHint.setText(if (scenes.isEmpty()) R.string.no_scenes else R.string.scenes_help)
        }
        // Saving a scene sends nothing, so only the scene chips wait for running work.
        for (index in 0 until sceneChips.childCount - 1) sceneChips.getChildAt(index).isEnabled = !busy
    }

    private fun sceneChip(scene: Scene): Button = Button(this, null, 0, R.style.Widget_BleMeshCtl_Chip).apply {
        text = scene.name
        setOnClickListener { applyScene(scene) }
        setOnLongClickListener {
            dialogs.sceneActions(
                scene,
                onApply = { applyScene(scene) },
                onOpenInEditor = { startActivity(ScriptActivity.intent(this@TargetActivity, scene = scene.name)) },
            )
            true
        }
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(
                    AccessibilityNodeInfo.AccessibilityAction(
                        AccessibilityNodeInfo.ACTION_LONG_CLICK,
                        getString(R.string.scene_actions),
                    ),
                )
            }
        }
    }

    private fun bindViews() {
        titleText = findViewById(R.id.titleText)
        metaText = findViewById(R.id.metaText)
        onButton = findViewById(R.id.onButton)
        offButton = findViewById(R.id.offButton)
        sentSwatch = findViewById(R.id.sentSwatch)
        sentText = findViewById(R.id.sentText)
        reportedText = findViewById(R.id.reportedText)
        readStateButton = findViewById(R.id.readStateButton)
        lockText = findViewById(R.id.lockText)
        modeGroup = findViewById(R.id.modeGroup)
        colourPanel = findViewById(R.id.colourPanel)
        colourWheel = findViewById(R.id.colourWheel)
        colourSwatch = findViewById(R.id.colourSwatch)
        colourHex = HexColourField(
            findViewById<EditText>(R.id.colourHexInput),
            onPreview = ::previewColour,
            settleMillis = HEX_SETTLE_MILLIS,
            onCommit = ::sendTypedColour,
        )
        whiteHint = findViewById(R.id.whiteHint)
        brightnessLabel = findViewById(R.id.brightnessLabel)
        brightnessSeek = findViewById(R.id.brightnessSeek)
        sceneChips = findViewById(R.id.sceneChips)
        scenesHint = findViewById(R.id.scenesHint)
        renameButton = findViewById(R.id.renameButton)
        editGroupButton = findViewById(R.id.editGroupButton)
        deleteGroupButton = findViewById(R.id.deleteGroupButton)
        detailsText = findViewById(R.id.detailsText)

        val isGroup = target is ControlTarget.Group
        renameButton.visibility = if (isGroup) View.GONE else View.VISIBLE
        editGroupButton.visibility = if (isGroup) View.VISIBLE else View.GONE
        deleteGroupButton.visibility = if (isGroup) View.VISIBLE else View.GONE
    }

    private fun restoreControls() {
        val rgb = runCatching { TelinkProtocol.parseRgb(controller.settings.colour) }
            .getOrElse { TelinkProtocol.parseRgb(SharedPreferencesControlStore.DEFAULT_COLOUR) }
        colourWheel.setRgb(rgb.red, rgb.green, rgb.blue)
        showColour(HexColour.rgb(colourWheel.selectedRgb))
        brightnessSeek.progress = controller.settings.brightness
        updateBrightnessLabel()
        ignoreModeChange = true
        modeGroup.check(if (whiteMode) R.id.whiteMode else R.id.colourMode)
        ignoreModeChange = false
        updateModeVisibility()
    }

    private fun configureListeners() {
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        onButton.setOnClickListener { send(QuickCommand.On) }
        readStateButton.setOnClickListener { (target as? ControlTarget.Light)?.let(controller::readStatus) }
        offButton.setOnClickListener { send(QuickCommand.Off) }
        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (ignoreModeChange) return@setOnCheckedChangeListener
            whiteMode = checkedId == R.id.whiteMode
            updateModeVisibility()
            sendCurrentMode()
        }
        colourWheel.setOnColorChangedListener { showColour(HexColour.rgb(it)) }
        // The wheel clicks when the finger lifts, so a drag sends one command, not dozens.
        colourWheel.setOnClickListener {
            val rgb = colourWheel.selectedRgb
            controller.settings.colour = hex(rgb.red) + hex(rgb.green) + hex(rgb.blue)
            sendCurrentMode()
        }
        brightnessSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var tracking = false

            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                updateBrightnessLabel()
                if (fromUser && !tracking) {
                    // Keys and accessibility actions have no release, so send once the value settles.
                    handler.removeCallbacks(sendSettledBrightness)
                    handler.postDelayed(sendSettledBrightness, BRIGHTNESS_SETTLE_MILLIS)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                tracking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                tracking = false
                handler.removeCallbacks(sendSettledBrightness)
                sendCurrentMode()
            }
        })
        renameButton.setOnClickListener {
            (target as? ControlTarget.Light)?.let { dialogs.renameLight(it.address) }
        }
        editGroupButton.setOnClickListener { currentGroup()?.let { group -> dialogs.editGroup(group, ::onGroupSaved) } }
        findViewById<View>(R.id.menuButton).setOnClickListener(::showMenu)
        findViewById<View>(R.id.timerButton).setOnClickListener { startActivity(TimerActivity.intent(this, target)) }
        deleteGroupButton.setOnClickListener {
            currentGroup()?.let { group -> dialogs.confirmDeleteGroup(group) { finish() } }
        }
    }

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(R.string.disconnect_light).apply {
                // The controller holds connections for lights and groups alike; close them all.
                isEnabled = !controller.state.busy
                setOnMenuItemClickListener {
                    controller.disconnect()
                    true
                }
            }
        }.show()
    }

    private fun onGroupSaved(group: LightGroup) {
        // A renamed group keeps its screen.
        target = ControlTarget.Group(group.name)
        intent.putExtra(EXTRA_GROUP, group.name)
        render(controller.state)
    }

    private fun currentGroup(): LightGroup? = (target as? ControlTarget.Group)?.let { controller.state.group(it.name) }

    private fun showSaveScene() {
        val rgb = colourWheel.selectedRgb
        val brightness = brightnessSeek.progress
        val options = mutableListOf(
            LibraryDialogs.SceneOption(
                getString(R.string.scene_option_colour, hex(rgb.red) + hex(rgb.green) + hex(rgb.blue), brightness),
            ) { SceneText.fromControls(SceneControls.Colour(rgb.red, rgb.green, rgb.blue, brightness)) },
            LibraryDialogs.SceneOption(getString(R.string.scene_option_white, brightness)) {
                SceneText.fromControls(SceneControls.White(brightness))
            },
            LibraryDialogs.SceneOption(getString(R.string.turn_on)) { SceneText.fromControls(SceneControls.On) },
            LibraryDialogs.SceneOption(getString(R.string.turn_off)) { SceneText.fromControls(SceneControls.Off) },
        )
        // The first option is the one the screen shows now.
        if (whiteMode) options.add(0, options.removeAt(1))
        controller.settings.script?.takeIf { it.isNotBlank() }?.let { script ->
            options += LibraryDialogs.SceneOption(getString(R.string.scene_option_script)) { script }
        }
        dialogs.saveScene(options)
    }

    private fun applyScene(scene: Scene) {
        if (!readyToSend()) return
        controller.applyScene(target, scene)
    }

    private fun sendCurrentMode() {
        val brightness = brightnessSeek.progress.coerceIn(1, 100)
        controller.settings.brightness = brightness
        val command = if (whiteMode) {
            QuickCommand.White(brightness)
        } else {
            colourWheel.selectedRgb.let { QuickCommand.Colour(it.red, it.green, it.blue, brightness) }
        }
        send(command)
    }

    private fun send(command: QuickCommand) {
        if (!readyToSend()) return
        controller.send(target, command)
    }

    private fun updateModeVisibility() {
        colourPanel.visibility = if (whiteMode) View.GONE else View.VISIBLE
        whiteHint.visibility = if (whiteMode) View.VISIBLE else View.GONE
    }

    /** The wheel chose [rgb], or the screen opened with it: show it in the swatch and the code field. */
    private fun showColour(rgb: Int) {
        colourSwatch.background = swatch(rgb, 12)
        colourHex.show(rgb)
    }

    /** A complete code is being typed: move the wheel and the swatch to it without sending. */
    private fun previewColour(rgb: Int) {
        HexColour.wheelRgb(rgb).let { colourWheel.setRgb(it.red, it.green, it.blue) }
        colourSwatch.background = swatch(rgb, 12)
    }

    /** The typed code is complete: send it like a colour picked on the wheel. */
    private fun sendTypedColour(rgb: Int) {
        previewColour(rgb)
        controller.settings.colour = HexColour.format(rgb).lowercase(Locale.ROOT)
        // The code may settle just after a switch to white, which must not send white again.
        if (!whiteMode) sendCurrentMode()
    }

    private fun updateBrightnessLabel() {
        brightnessLabel.text = getString(R.string.brightness, brightnessSeek.progress)
    }

    companion object {
        private const val EXTRA_LIGHT = "io.github.topiautio.blemeshctl.extra.LIGHT"
        private const val EXTRA_GROUP = "io.github.topiautio.blemeshctl.extra.GROUP"
        private const val STATE_WHITE = "white_mode"
        private const val STATE_GROUP = "group"
        private const val BRIGHTNESS_SETTLE_MILLIS = 600L

        /** How long a complete colour code stands before it is sent without Done. */
        private const val HEX_SETTLE_MILLIS = 800L

        fun intent(context: Context, target: ControlTarget): Intent =
            Intent(context, TargetActivity::class.java).apply {
                when (target) {
                    is ControlTarget.Light -> putExtra(EXTRA_LIGHT, target.address)
                    is ControlTarget.Group -> putExtra(EXTRA_GROUP, target.name)
                }
            }

        private fun targetFrom(intent: Intent): ControlTarget? {
            intent.getStringExtra(EXTRA_LIGHT)?.takeIf(LightNames::isAddress)?.let {
                return ControlTarget.Light(it.uppercase(Locale.ROOT))
            }
            return intent.getStringExtra(EXTRA_GROUP)?.let { ControlTarget.Group(it) }
        }

        private fun hex(value: Int): String = value.toString(16).padStart(2, '0').lowercase(Locale.ROOT)
    }
}
