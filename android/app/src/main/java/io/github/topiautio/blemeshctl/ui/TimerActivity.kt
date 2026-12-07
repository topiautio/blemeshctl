package io.github.topiautio.blemeshctl.ui

import android.Manifest
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.format.DateFormat
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.automation.Automation
import io.github.topiautio.blemeshctl.automation.AutomationAlarm
import io.github.topiautio.blemeshctl.automation.AutomationHub
import io.github.topiautio.blemeshctl.automation.AutomationTexts
import io.github.topiautio.blemeshctl.automation.Weekdays
import io.github.topiautio.blemeshctl.control.AndroidBluetoothAccess
import io.github.topiautio.blemeshctl.control.ControlState
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.SharedPreferencesControlStore
import io.github.topiautio.blemeshctl.library.LightNames
import io.github.topiautio.blemeshctl.library.Scene
import io.github.topiautio.blemeshctl.protocol.TelinkProtocol
import io.github.topiautio.blemeshctl.timer.ActionCheck
import io.github.topiautio.blemeshctl.timer.FadeColour
import io.github.topiautio.blemeshctl.timer.LightAction
import io.github.topiautio.blemeshctl.timer.ResourceTextSource
import io.github.topiautio.blemeshctl.timer.ScheduleBuilder
import io.github.topiautio.blemeshctl.timer.ScheduleField
import io.github.topiautio.blemeshctl.timer.ScheduleInput
import io.github.topiautio.blemeshctl.timer.ScheduleResult
import io.github.topiautio.blemeshctl.timer.TimerAction
import io.github.topiautio.blemeshctl.timer.TimerTexts
import java.time.DayOfWeek
import java.util.Locale

/**
 * A new automation or timer for one light or group, or an automation to edit.
 *
 * At a time of day the form saves an automation, which runs once or on the chosen weekdays and
 * survives a restart. After a delay it hands a timer to the background service, as before. Either
 * way nothing is sent to a light until the time comes.
 */
class TimerActivity : BaseActivity() {
    private lateinit var timerTexts: TimerTexts
    private lateinit var automationTexts: AutomationTexts
    private lateinit var targets: List<ControlTarget>
    private lateinit var scenes: List<Scene>
    private lateinit var actionChips: ChoiceChips
    private lateinit var repeatChips: ChoiceChips
    private lateinit var delay: DurationChoice
    private lateinit var fadeDuration: DurationChoice
    private lateinit var sunriseDuration: DurationChoice
    private val dayBoxes = mutableListOf<CheckBox>()

    private lateinit var formTitle: TextView
    private lateinit var whenGroup: RadioGroup
    private lateinit var whenTime: RadioButton
    private lateinit var whenDelay: RadioButton
    private lateinit var timeSection: View
    private lateinit var timeButton: Button
    private lateinit var sunriseTimeNote: View
    private lateinit var exactAlarmNote: View
    private lateinit var delaySection: View
    private lateinit var targetSpinner: Spinner
    private lateinit var sceneSpinner: Spinner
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
    private lateinit var notificationNote: TextView
    private lateinit var formError: TextView
    private lateinit var scheduleButton: Button
    private lateinit var deleteButton: Button
    private lateinit var caveatText: TextView

    /** The automation being edited; null for a new automation or timer. */
    private var editing: Automation? = null
    private var busy = false

    /** The colour of Väri and of a colour fade; one choice serves both. */
    private var colourRgb = DEFAULT_COLOUR_RGB
    private var hour = DEFAULT_HOUR
    private var minute = 0
    private var days: Set<DayOfWeek> = Weekdays.EVERY_DAY

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_timer)
        timerTexts = TimerTexts(ResourceTextSource(this))
        automationTexts = AutomationHub.texts(this)
        bindViews()
        editing = intent.getStringExtra(EXTRA_AUTOMATION)?.let { AutomationHub.book(this).get(it) }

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
        setUpDays()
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
        // The bar restores its own position after onCreate, and the listener follows it.
        brightnessSeek.progress = controller.settings.brightness

        // The chips have no ids, so the views cannot restore them; the rest restore themselves.
        if (savedInstanceState != null) {
            actionChips.select(savedInstanceState.getInt(STATE_ACTION))
            delay.selected = savedInstanceState.getInt(STATE_DELAY)
            fadeDuration.selected = savedInstanceState.getInt(STATE_FADE_DURATION)
            sunriseDuration.selected = savedInstanceState.getInt(STATE_SUNRISE_DURATION)
            colourRgb = savedInstanceState.getInt(STATE_COLOUR_RGB)
            hour = savedInstanceState.getInt(STATE_HOUR)
            minute = savedInstanceState.getInt(STATE_MINUTE)
            days = savedInstanceState.getIntArray(STATE_DAYS)?.map { DayOfWeek.of(it) }?.toSet().orEmpty()
        } else {
            val automation = editing
            if (automation != null) {
                fill(automation)
            } else {
                actionChips.select(0)
                if (!intent.getBooleanExtra(EXTRA_AT_TIME, true)) whenDelay.isChecked = true
            }
        }
        updateBrightnessLabel()
        brightnessSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) = updateBrightnessLabel()

            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
        whenGroup.setOnCheckedChangeListener { _, _ -> updateSections() }
        // An automation stays at a time of day.
        whenGroup.visibility = if (editing != null) View.GONE else View.VISIBLE
        deleteButton.visibility = if (editing != null) View.VISIBLE else View.GONE
        updateColour()
        updateTimeButton()
        updateDays()
        updateSections()
        editing?.let(::showMissing)

        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<View>(R.id.changeColourButton).setOnClickListener { pickColour(forFade = true) }
        findViewById<View>(R.id.colourChangeButton).setOnClickListener { pickColour(forFade = false) }
        findViewById<View>(R.id.exactAlarmButton).setOnClickListener { openExactAlarmSettings() }
        timeButton.setOnClickListener { pickTime() }
        scheduleButton.setOnClickListener { submit() }
        deleteButton.setOnClickListener { confirmDelete() }
    }

    override fun onStart() {
        super.onStart()
        notificationNote.visibility = if (notificationsHidden()) View.VISIBLE else View.GONE
        // The user may come back from the settings page with the permission.
        updateExactAlarmNote()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_ACTION, actionChips.selected)
        outState.putInt(STATE_DELAY, delay.selected)
        outState.putInt(STATE_FADE_DURATION, fadeDuration.selected)
        outState.putInt(STATE_SUNRISE_DURATION, sunriseDuration.selected)
        outState.putInt(STATE_COLOUR_RGB, colourRgb)
        outState.putInt(STATE_HOUR, hour)
        outState.putInt(STATE_MINUTE, minute)
        outState.putIntArray(STATE_DAYS, days.map { it.value }.toIntArray())
    }

    override fun render(state: ControlState) {
        super.render(state)
        busy = state.busy
        updateScheduleButton()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // The timer or automation was saved before the question; it runs whatever the answer.
        if (requestCode == REQUEST_NOTIFICATIONS) finish()
    }

    private fun bindViews() {
        formTitle = findViewById(R.id.formTitle)
        whenGroup = findViewById(R.id.whenGroup)
        whenTime = findViewById(R.id.whenTime)
        whenDelay = findViewById(R.id.whenDelay)
        timeSection = findViewById(R.id.timeSection)
        timeButton = findViewById(R.id.timeButton)
        sunriseTimeNote = findViewById(R.id.sunriseTimeNote)
        exactAlarmNote = findViewById(R.id.exactAlarmNote)
        delaySection = findViewById(R.id.delaySection)
        targetSpinner = findViewById(R.id.targetSpinner)
        sceneSpinner = findViewById(R.id.sceneSpinner)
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
        notificationNote = findViewById(R.id.notificationNote)
        formError = findViewById(R.id.formError)
        scheduleButton = findViewById(R.id.scheduleButton)
        deleteButton = findViewById(R.id.deleteButton)
        caveatText = findViewById(R.id.caveatText)
    }

    /** Groups first, then lights, like the home screen; the light or group the screen came from is chosen. */
    private fun setUpTargets(state: ControlState) {
        targets = TargetChoices.of(state.groups.map { it.name }, state.lights.map { it.address }, editing?.target)
        targetSpinner.adapter = spinnerAdapter(targets.map(::targetLabel))
        val wanted = editing?.target ?: targetFrom(intent) ?: state.lastUsed?.let { ControlTarget.Light(it) }
        targets.indexOfFirst { it.key == wanted?.key }.takeIf { it >= 0 }?.let { targetSpinner.setSelection(it) }
        val none = targets.isEmpty()
        targetSpinner.visibility = if (none) View.GONE else View.VISIBLE
        findViewById<View>(R.id.noTargetsText).visibility = if (none) View.VISIBLE else View.GONE
    }

    private fun targetLabel(target: ControlTarget): String = when (target) {
        is ControlTarget.Group -> getString(R.string.timer_target_group, target.name)
        is ControlTarget.Light -> controller.displayName(target.address)
    }

    private fun setUpScenes(state: ControlState) {
        scenes = state.scenes
        sceneSpinner.adapter = spinnerAdapter(scenes.map { it.name })
        val none = scenes.isEmpty()
        sceneSpinner.visibility = if (none) View.GONE else View.VISIBLE
        findViewById<View>(R.id.noScenesText).visibility = if (none) View.VISIBLE else View.GONE
    }

    /** The repeat presets, then a toggle per weekday; either way [days] holds the choice. */
    private fun setUpDays() {
        repeatChips = ChoiceChips(findViewById(R.id.repeatChips)) { index, fromUser ->
            if (fromUser) {
                days = REPEATS[index]
                updateDays()
            }
        }
        listOf(
            R.string.automation_days_once,
            R.string.automation_days_every,
            R.string.automation_days_workdays,
            R.string.automation_days_weekend,
        ).forEach { repeatChips.add(getString(it)) }

        val container = findViewById<LinearLayout>(R.id.dayChips)
        val short = resources.getStringArray(R.array.weekday_short)
        val long = resources.getStringArray(R.array.weekday_long)
        for (day in DayOfWeek.entries) {
            val box = CheckBox(this, null, 0, R.style.Widget_BleMeshCtl_ChoiceChip).apply {
                text = short[day.value - 1]
                setPadding(0, 0, 0, 0)
                contentDescription = long[day.value - 1]
                setOnClickListener {
                    days = if (isChecked) days + day else days - day
                    updateDays()
                }
            }
            dayBoxes += box
            container.addView(
                box,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (day != DayOfWeek.MONDAY) marginStart = dp(4)
                },
            )
        }
    }

    private fun updateDays() {
        dayBoxes.forEachIndexed { index, box -> box.isChecked = DayOfWeek.of(index + 1) in days }
        val preset = REPEATS.indexOf(days)
        if (preset >= 0) repeatChips.select(preset) else repeatChips.clear()
    }

    /** The saved group or scene may have been deleted since; the list then shows another one. */
    private fun showMissing(automation: Automation) {
        val scene = (automation.action as? LightAction.Scene)?.takeIf { scene -> scenes.none { LightNames.sameName(it.name, scene.name) } }
        val notes = listOfNotNull(
            TargetChoices.missingGroup(targets, automation.target)?.let { getString(R.string.automation_missing_group, it) },
            scene?.let { getString(R.string.automation_missing_scene, it.name) },
        )
        if (notes.isEmpty()) return
        formError.text = notes.joinToString("\n")
        formError.visibility = View.VISIBLE
    }

    /** Show a saved automation in the form. */
    private fun fill(automation: Automation) {
        hour = automation.hour
        minute = automation.minute
        days = automation.days
        whenTime.isChecked = true
        val action = automation.action
        actionChips.select(ACTIONS.indexOf(actionOf(action)))
        when (action) {
            LightAction.On, LightAction.Off -> Unit
            is LightAction.Colour -> {
                colourRgb = action.rgb
                brightnessSeek.progress = action.brightness
            }
            is LightAction.White -> brightnessSeek.progress = action.brightness
            is LightAction.Scene -> {
                val index = scenes.indexOfFirst { LightNames.sameName(it.name, action.name) }
                if (index >= 0) sceneSpinner.setSelection(index)
            }
            is LightAction.Fade -> {
                if (action.rgb != null) {
                    colourRgb = action.rgb
                    fadeColourRadio.isChecked = true
                } else {
                    fadeWhiteRadio.isChecked = true
                }
                fadeDuration.show(action.overSeconds.toLong())
                // The fields take plain digits, whatever the locale.
                fadeFromInput.setText(String.format(Locale.ROOT, "%d", action.from))
                fadeToInput.setText(action.to?.let { String.format(Locale.ROOT, "%d", it) }.orEmpty())
            }
            is LightAction.Sunrise -> sunriseDuration.show(action.overSeconds.toLong())
        }
    }

    private fun spinnerAdapter(labels: List<String>): ArrayAdapter<String> =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun selectedAction(): TimerAction = ACTIONS.getOrElse(actionChips.selected) { TimerAction.ON }

    private fun atTime(): Boolean = whenTime.isChecked

    private fun updateSections() {
        val action = selectedAction()
        val sunrise = action == TimerAction.SUNRISE
        // A sunrise ends at a time of day, so it cannot run after a delay.
        if (sunrise && !atTime()) whenTime.isChecked = true
        whenDelay.isEnabled = !sunrise
        val timed = atTime()
        timeSection.visibility = if (timed) View.VISIBLE else View.GONE
        delaySection.visibility = if (timed) View.GONE else View.VISIBLE
        sunriseTimeNote.visibility = if (timed && sunrise) View.VISIBLE else View.GONE
        colourSection.visibility = if (action == TimerAction.COLOUR || action == TimerAction.WHITE) View.VISIBLE else View.GONE
        colourPicker.visibility = if (action == TimerAction.COLOUR) View.VISIBLE else View.GONE
        sceneSection.visibility = if (action == TimerAction.SCENE) View.VISIBLE else View.GONE
        fadeSection.visibility = if (action == TimerAction.FADE) View.VISIBLE else View.GONE
        sunriseSection.visibility = if (sunrise) View.VISIBLE else View.GONE
        formTitle.setText(
            when {
                editing != null -> R.string.edit_automation
                timed -> R.string.new_automation
                else -> R.string.new_timer
            },
        )
        scheduleButton.setText(if (timed) R.string.automation_save else R.string.timer_schedule)
        updateScheduleButton()
        caveatText.setText(if (timed) R.string.automation_caveat_form else R.string.automations_caveat)
        updateExactAlarmNote()
        formError.visibility = View.GONE
    }

    /** Saving an automation sends nothing, so only a timer waits for the controller's current work. */
    private fun updateScheduleButton() {
        scheduleButton.isEnabled = targets.isNotEmpty() && (atTime() || !busy)
    }

    private fun updateExactAlarmNote() {
        exactAlarmNote.visibility = if (atTime() && !AutomationAlarm.exact(this)) View.VISIBLE else View.GONE
    }

    private fun input(): ScheduleInput {
        val action = selectedAction()
        val scene = if (action == TimerAction.SCENE) scenes.getOrNull(sceneSpinner.selectedItemPosition) else null
        return ScheduleInput(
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
            sunriseDurationText = sunriseDuration.text(),
        )
    }

    private fun submit() {
        clearProblems()
        val target = targets.getOrNull(targetSpinner.selectedItemPosition) ?: return
        if (atTime()) saveAutomation(target) else scheduleTimer(target)
    }

    private fun scheduleTimer(target: ControlTarget) {
        when (val result = ScheduleBuilder.build(input(), System.currentTimeMillis())) {
            is ScheduleResult.Invalid -> showProblem(result)
            is ScheduleResult.Ready -> {
                if (!readyToSend()) return
                if (controller.scheduleTimer(target, result.plan)) afterScheduled()
            }
        }
    }

    /** Save the automation; nothing is sent until its time comes. */
    private fun saveAutomation(target: ControlTarget) {
        val action = when (val check = ScheduleBuilder.action(input())) {
            is ActionCheck.Valid -> check.action
            is ActionCheck.Problem -> {
                showProblem(check.invalid)
                return
            }
        }
        // The automation will need it when it runs, with nobody there to answer.
        if (!AndroidBluetoothAccess.hasPermission(this)) {
            controller.postStatus(getString(R.string.bluetooth_permission_missing))
            requestBluetoothPermission()
            return
        }
        val saved = AutomationHub.book(this).save(
            Automation(
                id = editing?.id.orEmpty(),
                target = target,
                hour = hour,
                minute = minute,
                days = days,
                action = action,
                // Saving turns it on, also a once automation that has already run.
                enabled = true,
            ),
        )
        AutomationHub.arm(this)
        controller.postStatus(
            getString(
                R.string.automation_saved_status,
                automationTexts.time(saved.hour, saved.minute),
                automationTexts.action(saved.action),
                automationTexts.next(saved, System.currentTimeMillis()),
            ),
        )
        afterScheduled()
    }

    private fun confirmDelete() {
        val automation = editing ?: return
        val time = automationTexts.time(automation.hour, automation.minute)
        val action = automationTexts.action(automation.action)
        AlertDialog.Builder(this)
            .setTitle(R.string.automation_delete_title)
            .setMessage(getString(R.string.automation_delete_message, time, action))
            .setPositiveButton(R.string.delete) { _, _ ->
                AutomationHub.book(this).delete(automation.id)
                AutomationHub.arm(this)
                controller.postStatus(getString(R.string.automation_deleted_status, time, action))
                finish()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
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

    /** Ask once, on the first timer or automation, whether notifications may be shown; then go back. */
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

    private fun openExactAlarmSettings() {
        val settings = AutomationAlarm.settingsIntent(this) ?: return
        try {
            startActivity(settings)
        } catch (exception: ActivityNotFoundException) {
            controller.showError(exception)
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
        brightnessLabel.text = getString(R.string.brightness, brightnessSeek.progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            brightnessSeek.stateDescription = getString(R.string.timer_percent, brightnessSeek.progress)
        }
    }

    private fun pickTime() {
        TimePickerDialog(
            this,
            { _, pickedHour, pickedMinute ->
                hour = pickedHour
                minute = pickedMinute
                updateTimeButton()
            },
            hour,
            minute,
            DateFormat.is24HourFormat(this),
        ).show()
    }

    private fun updateTimeButton() {
        val text = automationTexts.time(hour, minute)
        timeButton.text = text
        timeButton.contentDescription = getString(R.string.automation_time_button, text)
    }

    companion object {
        private const val EXTRA_LIGHT = "io.github.topiautio.blemeshctl.extra.LIGHT"
        private const val EXTRA_GROUP = "io.github.topiautio.blemeshctl.extra.GROUP"
        private const val EXTRA_AT_TIME = "io.github.topiautio.blemeshctl.extra.AT_TIME"
        private const val EXTRA_AUTOMATION = "io.github.topiautio.blemeshctl.extra.AUTOMATION"
        private const val STATE_ACTION = "action"
        private const val STATE_DELAY = "delay"
        private const val STATE_FADE_DURATION = "fade_duration"
        private const val STATE_SUNRISE_DURATION = "sunrise_duration"
        private const val STATE_COLOUR_RGB = "colour_rgb"
        private const val STATE_HOUR = "hour"
        private const val STATE_MINUTE = "minute"
        private const val STATE_DAYS = "days"
        private const val DEFAULT_COLOUR_RGB = 0x00FF00
        private const val DEFAULT_HOUR = 7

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

        /** The order of the repeat chips. */
        private val REPEATS = listOf(emptySet(), Weekdays.EVERY_DAY, Weekdays.WORKDAYS, Weekdays.WEEKEND)

        /**
         * The form with [target] chosen; null chooses the last light used. [atTime] starts it at a
         * time of day rather than after a delay.
         */
        fun intent(context: Context, target: ControlTarget?, atTime: Boolean = false): Intent =
            Intent(context, TimerActivity::class.java).apply {
                when (target) {
                    is ControlTarget.Light -> putExtra(EXTRA_LIGHT, target.address)
                    is ControlTarget.Group -> putExtra(EXTRA_GROUP, target.name)
                    null -> Unit
                }
                putExtra(EXTRA_AT_TIME, atTime)
            }

        /** The form showing the saved automation [id]. */
        fun editIntent(context: Context, id: String): Intent =
            Intent(context, TimerActivity::class.java).putExtra(EXTRA_AUTOMATION, id)

        private fun targetFrom(intent: Intent): ControlTarget? {
            intent.getStringExtra(EXTRA_LIGHT)?.takeIf(LightNames::isAddress)?.let {
                return ControlTarget.Light(it.uppercase(Locale.ROOT))
            }
            return intent.getStringExtra(EXTRA_GROUP)?.let { ControlTarget.Group(it) }
        }

        private fun actionOf(action: LightAction): TimerAction = when (action) {
            LightAction.On -> TimerAction.ON
            LightAction.Off -> TimerAction.OFF
            is LightAction.Colour -> TimerAction.COLOUR
            is LightAction.White -> TimerAction.WHITE
            is LightAction.Scene -> TimerAction.SCENE
            is LightAction.Fade -> TimerAction.FADE
            is LightAction.Sunrise -> TimerAction.SUNRISE
        }

        private fun hex(rgb: Int): String = String.format(Locale.ROOT, "%06x", rgb and 0xFFFFFF)
    }
}
