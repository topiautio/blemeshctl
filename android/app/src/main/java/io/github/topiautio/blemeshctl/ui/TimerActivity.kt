package io.github.topiautio.blemeshctl.ui

import android.Manifest
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.format.DateFormat
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.ControlState
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.SharedPreferencesControlStore
import io.github.topiautio.blemeshctl.library.LightNames
import io.github.topiautio.blemeshctl.library.Scene
import io.github.topiautio.blemeshctl.protocol.TelinkProtocol
import io.github.topiautio.blemeshctl.timer.FadeColour
import io.github.topiautio.blemeshctl.timer.ResourceTextSource
import io.github.topiautio.blemeshctl.timer.ScheduleBuilder
import io.github.topiautio.blemeshctl.timer.ScheduleField
import io.github.topiautio.blemeshctl.timer.ScheduleInput
import io.github.topiautio.blemeshctl.timer.ScheduleResult
import io.github.topiautio.blemeshctl.timer.TimerAction
import io.github.topiautio.blemeshctl.timer.TimerTexts
import java.util.Locale

/**
 * A new timer for one light or group. The form only validates and hands the timer to the
 * background service; nothing is sent to a light before the timer fires.
 */
class TimerActivity : BaseActivity() {
    private lateinit var timerTexts: TimerTexts
    private lateinit var targets: List<ControlTarget>
    private lateinit var scenes: List<Scene>
    private lateinit var actionChips: ChoiceChips
    private lateinit var delay: DurationChoice
    private lateinit var fadeDuration: DurationChoice
    private lateinit var sunriseDuration: DurationChoice

    private lateinit var targetSpinner: Spinner
    private lateinit var sceneSpinner: Spinner
    private lateinit var delaySection: View
    private lateinit var colourSection: View
    private lateinit var colourPicker: View
    private lateinit var colourSwatch: View
    private lateinit var colourHex: TextView
    private lateinit var brightnessLabel: TextView
    private lateinit var brightnessSeek: SeekBar
    private lateinit var sceneSection: View
    private lateinit var fadeSection: View
    private lateinit var sunriseSection: View
    private lateinit var fadeColourRadio: RadioButton
    private lateinit var fadeWhiteRadio: RadioButton
    private lateinit var fadeSwatch: View
    private lateinit var fadeHex: TextView
    private lateinit var fadeFromInput: EditText
    private lateinit var fadeToInput: EditText
    private lateinit var wakeButton: Button
    private lateinit var notificationNote: TextView
    private lateinit var formError: TextView
    private lateinit var scheduleButton: Button

    /** The colour of Väri and of a colour fade; one choice serves both. */
    private var colourRgb = DEFAULT_COLOUR_RGB
    private var wakeHour = DEFAULT_WAKE_HOUR
    private var wakeMinute = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_timer)
        timerTexts = TimerTexts(ResourceTextSource(this))
        bindViews()

        val state = controller.state
        setUpTargets(state)
        setUpScenes(state)
        actionChips = ChoiceChips(findViewById(R.id.actionChips)) { _, _ -> updateSections() }
        listOf(
            R.string.turn_on,
            R.string.turn_off,
            R.string.timer_action_colour,
            R.string.timer_action_white,
            R.string.timer_action_scene,
            R.string.timer_action_fade,
            R.string.timer_action_sunrise,
        ).forEach { actionChips.add(getString(it)) }
        delay = DurationChoice(findViewById(R.id.delayChips), findViewById(R.id.delayInput), TimerPresets.DELAY, TimerPresets.DEFAULT_DELAY)
        fadeDuration = DurationChoice(
            findViewById(R.id.fadeDurationChips),
            findViewById(R.id.fadeDurationInput),
            TimerPresets.FADE,
            TimerPresets.DEFAULT_FADE,
        )
        sunriseDuration = DurationChoice(
            findViewById(R.id.sunriseDurationChips),
            findViewById(R.id.sunriseDurationInput),
            TimerPresets.SUNRISE,
            TimerPresets.DEFAULT_SUNRISE,
        )
        colourRgb = runCatching { TelinkProtocol.parseRgb(controller.settings.colour) }
            .getOrElse { TelinkProtocol.parseRgb(SharedPreferencesControlStore.DEFAULT_COLOUR) }
            .let { (it.red shl 16) or (it.green shl 8) or it.blue }

        // The chips have no ids, so the views cannot restore them; the rest restore themselves.
        actionChips.select(savedInstanceState?.getInt(STATE_ACTION) ?: 0)
        if (savedInstanceState != null) {
            delay.selected = savedInstanceState.getInt(STATE_DELAY)
            fadeDuration.selected = savedInstanceState.getInt(STATE_FADE_DURATION)
            sunriseDuration.selected = savedInstanceState.getInt(STATE_SUNRISE_DURATION)
            colourRgb = savedInstanceState.getInt(STATE_COLOUR_RGB)
            wakeHour = savedInstanceState.getInt(STATE_WAKE_HOUR)
            wakeMinute = savedInstanceState.getInt(STATE_WAKE_MINUTE)
        }
        // The bar restores its own position after onCreate, and the listener follows it.
        brightnessSeek.progress = controller.settings.brightness
        updateBrightnessLabel()
        brightnessSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) = updateBrightnessLabel()

            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
        updateColour()
        updateWakeButton()
        updateSections()

        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<View>(R.id.changeColourButton).setOnClickListener { pickColour(forFade = true) }
        findViewById<View>(R.id.colourChangeButton).setOnClickListener { pickColour(forFade = false) }
        wakeButton.setOnClickListener { pickWakeTime() }
        scheduleButton.setOnClickListener { schedule() }
    }

    override fun onStart() {
        super.onStart()
        notificationNote.visibility = if (notificationsHidden()) View.VISIBLE else View.GONE
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_ACTION, actionChips.selected)
        outState.putInt(STATE_DELAY, delay.selected)
        outState.putInt(STATE_FADE_DURATION, fadeDuration.selected)
        outState.putInt(STATE_SUNRISE_DURATION, sunriseDuration.selected)
        outState.putInt(STATE_COLOUR_RGB, colourRgb)
        outState.putInt(STATE_WAKE_HOUR, wakeHour)
        outState.putInt(STATE_WAKE_MINUTE, wakeMinute)
    }

    override fun render(state: ControlState) {
        super.render(state)
        scheduleButton.isEnabled = !state.busy && targets.isNotEmpty()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // The timer was handed over before the question; it runs whatever the answer.
        if (requestCode == REQUEST_NOTIFICATIONS) finish()
    }

    private fun bindViews() {
        targetSpinner = findViewById(R.id.targetSpinner)
        sceneSpinner = findViewById(R.id.sceneSpinner)
        delaySection = findViewById(R.id.delaySection)
        colourSection = findViewById(R.id.colourSection)
        colourPicker = findViewById(R.id.colourPicker)
        colourSwatch = findViewById(R.id.colourSwatch)
        colourHex = findViewById(R.id.colourHex)
        brightnessLabel = findViewById(R.id.brightnessLabel)
        brightnessSeek = findViewById(R.id.brightnessSeek)
        sceneSection = findViewById(R.id.sceneSection)
        fadeSection = findViewById(R.id.fadeSection)
        sunriseSection = findViewById(R.id.sunriseSection)
        fadeColourRadio = findViewById(R.id.fadeColourRadio)
        fadeWhiteRadio = findViewById(R.id.fadeWhiteRadio)
        fadeSwatch = findViewById(R.id.fadeSwatch)
        fadeHex = findViewById(R.id.fadeHex)
        fadeFromInput = findViewById(R.id.fadeFromInput)
        fadeToInput = findViewById(R.id.fadeToInput)
        wakeButton = findViewById(R.id.wakeButton)
        notificationNote = findViewById(R.id.notificationNote)
        formError = findViewById(R.id.formError)
        scheduleButton = findViewById(R.id.scheduleButton)
    }

    /** Groups first, then lights, like the home screen; the light or group the screen came from is chosen. */
    private fun setUpTargets(state: ControlState) {
        targets = state.groups.map { ControlTarget.Group(it.name) } + state.lights.map { ControlTarget.Light(it.address) }
        targetSpinner.adapter = spinnerAdapter(
            targets.map { target ->
                when (target) {
                    is ControlTarget.Group -> getString(R.string.timer_target_group, target.name)
                    is ControlTarget.Light -> controller.displayName(target.address)
                }
            },
        )
        val wanted = targetFrom(intent) ?: state.lastUsed?.let { ControlTarget.Light(it) }
        targets.indexOfFirst { it.key == wanted?.key }.takeIf { it >= 0 }?.let { targetSpinner.setSelection(it) }
        val none = targets.isEmpty()
        targetSpinner.visibility = if (none) View.GONE else View.VISIBLE
        findViewById<View>(R.id.noTargetsText).visibility = if (none) View.VISIBLE else View.GONE
    }

    private fun setUpScenes(state: ControlState) {
        scenes = state.scenes
        sceneSpinner.adapter = spinnerAdapter(scenes.map { it.name })
        val none = scenes.isEmpty()
        sceneSpinner.visibility = if (none) View.GONE else View.VISIBLE
        findViewById<View>(R.id.noScenesText).visibility = if (none) View.VISIBLE else View.GONE
    }

    private fun spinnerAdapter(labels: List<String>): ArrayAdapter<String> =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun selectedAction(): TimerAction = ACTIONS.getOrElse(actionChips.selected) { TimerAction.ON }

    private fun updateSections() {
        val action = selectedAction()
        delaySection.visibility = if (action != TimerAction.SUNRISE) View.VISIBLE else View.GONE
        colourSection.visibility = if (action == TimerAction.COLOUR || action == TimerAction.WHITE) View.VISIBLE else View.GONE
        colourPicker.visibility = if (action == TimerAction.COLOUR) View.VISIBLE else View.GONE
        sceneSection.visibility = if (action == TimerAction.SCENE) View.VISIBLE else View.GONE
        fadeSection.visibility = if (action == TimerAction.FADE) View.VISIBLE else View.GONE
        sunriseSection.visibility = if (action == TimerAction.SUNRISE) View.VISIBLE else View.GONE
        formError.visibility = View.GONE
    }

    private fun schedule() {
        clearProblems()
        val target = targets.getOrNull(targetSpinner.selectedItemPosition) ?: return
        val action = selectedAction()
        val scene = if (action == TimerAction.SCENE) scenes.getOrNull(sceneSpinner.selectedItemPosition) else null
        val input = ScheduleInput(
            action = action,
            delayText = delay.text(),
            sceneName = scene?.name,
            sceneScript = scene?.script,
            fadeColour = if (fadeWhiteRadio.isChecked) FadeColour.WHITE else FadeColour.WHEEL,
            wheelColour = hex(colourRgb),
            brightness = brightnessSeek.progress,
            fadeDurationText = fadeDuration.text(),
            fromText = fadeFromInput.text.toString(),
            toText = fadeToInput.text.toString(),
            wakeText = wakeText(),
            sunriseDurationText = sunriseDuration.text(),
        )
        when (val result = ScheduleBuilder.build(input, System.currentTimeMillis())) {
            is ScheduleResult.Invalid -> showProblem(result)
            is ScheduleResult.Ready -> {
                if (!readyToSend()) return
                if (controller.scheduleTimer(target, result.plan)) afterScheduled()
            }
        }
    }

    private fun clearProblems() {
        formError.visibility = View.GONE
        delay.clearError()
        fadeDuration.clearError()
        sunriseDuration.clearError()
        fadeFromInput.error = null
        fadeToInput.error = null
    }

    /** Put the message on the field it belongs to, or above the button when that field cannot show it. */
    private fun showProblem(result: ScheduleResult.Invalid) {
        val message = timerTexts.problem(result.problem, result.detail)
        val shown = when (result.field) {
            ScheduleField.DELAY -> delay.showError(message)
            ScheduleField.FADE_DURATION -> fadeDuration.showError(message)
            ScheduleField.SUNRISE_DURATION -> sunriseDuration.showError(message)
            ScheduleField.FADE_FROM -> fadeFromInput.showError(message)
            ScheduleField.FADE_TO -> fadeToInput.showError(message)
            ScheduleField.WAKE_TIME, ScheduleField.SCENE, ScheduleField.FADE_COLOUR, ScheduleField.COLOUR, ScheduleField.BRIGHTNESS -> false
        }
        if (!shown) {
            formError.text = message
            formError.visibility = View.VISIBLE
        }
    }

    private fun EditText.showError(message: String): Boolean {
        error = message
        requestFocus()
        return true
    }

    /** Ask once, on the first timer, whether its notifications may be shown; then go back. */
    private fun afterScheduled() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !controller.settings.askedNotifications
        ) {
            controller.settings.askedNotifications = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } else {
            finish()
        }
    }

    private fun pickColour(forFade: Boolean) {
        val title = getString(if (forFade) R.string.timer_fade_colour_title else R.string.timer_action_colour)
        ColourPickerDialog(this).show(title, colourRgb) { rgb ->
            colourRgb = rgb
            if (forFade) fadeColourRadio.isChecked = true
            updateColour()
        }
    }

    private fun updateColour() {
        val text = getString(R.string.colour_hex, hex(colourRgb).uppercase(Locale.ROOT))
        for ((swatchView, hexView) in listOf(fadeSwatch to fadeHex, colourSwatch to colourHex)) {
            swatchView.background = swatch(colourRgb, 8)
            hexView.text = text
        }
    }

    private fun updateBrightnessLabel() {
        val text = getString(R.string.brightness, brightnessSeek.progress)
        brightnessLabel.text = text
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            brightnessSeek.stateDescription = getString(R.string.timer_percent, brightnessSeek.progress)
        }
    }

    private fun pickWakeTime() {
        TimePickerDialog(
            this,
            { _, hour, minute ->
                wakeHour = hour
                wakeMinute = minute
                updateWakeButton()
            },
            wakeHour,
            wakeMinute,
            DateFormat.is24HourFormat(this),
        ).show()
    }

    /** `HH:MM`, the form ScheduleBuilder reads. */
    private fun wakeText(): String = String.format(Locale.ROOT, "%02d:%02d", wakeHour, wakeMinute)

    private fun updateWakeButton() {
        wakeButton.text = wakeText()
        wakeButton.contentDescription = getString(R.string.timer_wake_button, wakeText())
    }

    companion object {
        private const val EXTRA_LIGHT = "io.github.topiautio.blemeshctl.extra.LIGHT"
        private const val EXTRA_GROUP = "io.github.topiautio.blemeshctl.extra.GROUP"
        private const val STATE_ACTION = "action"
        private const val STATE_DELAY = "delay"
        private const val STATE_FADE_DURATION = "fade_duration"
        private const val STATE_SUNRISE_DURATION = "sunrise_duration"
        private const val STATE_COLOUR_RGB = "colour_rgb"
        private const val STATE_WAKE_HOUR = "wake_hour"
        private const val STATE_WAKE_MINUTE = "wake_minute"
        private const val DEFAULT_COLOUR_RGB = 0x00FF00
        private const val DEFAULT_WAKE_HOUR = 7

        /** The order of the action chips. */
        private val ACTIONS = listOf(
            TimerAction.ON,
            TimerAction.OFF,
            TimerAction.COLOUR,
            TimerAction.WHITE,
            TimerAction.SCENE,
            TimerAction.FADE,
            TimerAction.SUNRISE,
        )

        /** The form with [target] chosen; null chooses the last light used. */
        fun intent(context: Context, target: ControlTarget?): Intent =
            Intent(context, TimerActivity::class.java).apply {
                when (target) {
                    is ControlTarget.Light -> putExtra(EXTRA_LIGHT, target.address)
                    is ControlTarget.Group -> putExtra(EXTRA_GROUP, target.name)
                    null -> Unit
                }
            }

        private fun targetFrom(intent: Intent): ControlTarget? {
            intent.getStringExtra(EXTRA_LIGHT)?.takeIf(LightNames::isAddress)?.let {
                return ControlTarget.Light(it.uppercase(Locale.ROOT))
            }
            return intent.getStringExtra(EXTRA_GROUP)?.let { ControlTarget.Group(it) }
        }

        private fun hex(rgb: Int): String = String.format(Locale.ROOT, "%06x", rgb and 0xFFFFFF)
    }
}
