package io.github.topiautio.blemeshctl.ui

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.automation.Automation
import io.github.topiautio.blemeshctl.automation.AutomationAlarm
import io.github.topiautio.blemeshctl.automation.AutomationHub
import io.github.topiautio.blemeshctl.automation.AutomationTexts
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.timer.LightAction
import io.github.topiautio.blemeshctl.timer.ResourceTextSource
import io.github.topiautio.blemeshctl.timer.TimerHub
import io.github.topiautio.blemeshctl.timer.TimerRecord
import io.github.topiautio.blemeshctl.timer.TimerState
import io.github.topiautio.blemeshctl.timer.TimerTexts

/**
 * Automaatiot: the automations that run at a time of day, each with its switch; every timer of
 * the background service as a card, with cancel and clear; and the scripts that open in the editor.
 *
 * A card shows what was scheduled and what the service sent and had acknowledged, never a light's
 * physical state.
 */
class AutomationsActivity : BaseActivity() {
    private val registry = TimerHub.coordinator.registry
    private lateinit var timerTexts: TimerTexts
    private lateinit var automationTexts: AutomationTexts
    private lateinit var automationList: LinearLayout
    private lateinit var noAutomationsText: TextView
    private lateinit var exactAlarmBanner: View
    private lateinit var timerList: LinearLayout
    private lateinit var noTimersText: TextView
    private lateinit var clearButton: Button
    private lateinit var notificationNote: TextView
    private lateinit var scriptList: LinearLayout
    private var renderedTimers: List<TimerRecord>? = null
    private var renderedAutomations: List<Automation>? = null
    private val automationCards = HashMap<String, View>()

    // The service reports progress from its own threads. An automation's run also moves it on.
    private val timerListener: (List<TimerRecord>) -> Unit = { records ->
        runOnUiThread {
            renderTimers(records)
            if (AutomationHub.book(this).list() != renderedAutomations) renderAutomations()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_automations)
        timerTexts = TimerTexts(ResourceTextSource(this))
        automationTexts = AutomationHub.texts(this)
        automationList = findViewById(R.id.automationList)
        noAutomationsText = findViewById(R.id.noAutomationsText)
        exactAlarmBanner = findViewById(R.id.exactAlarmBanner)
        timerList = findViewById(R.id.timerList)
        noTimersText = findViewById(R.id.noTimersText)
        clearButton = findViewById(R.id.clearButton)
        notificationNote = findViewById(R.id.notificationNote)
        scriptList = findViewById(R.id.scriptList)

        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<View>(R.id.newAutomationButton).setOnClickListener {
            startActivity(TimerActivity.intent(this, null, atTime = true))
        }
        findViewById<View>(R.id.exactAlarmButton).setOnClickListener { openExactAlarmSettings() }
        findViewById<View>(R.id.newTimerButton).setOnClickListener { startActivity(TimerActivity.intent(this, null)) }
        clearButton.setOnClickListener { registry.clear() }
        findViewById<View>(R.id.openFileButton).setOnClickListener { startActivity(ScriptActivity.intent(this, openFile = true)) }
        findViewById<View>(R.id.moreInfoButton).setOnClickListener { showInfo() }
    }

    override fun onStart() {
        super.onStart()
        // Catches up after the app was stopped by force, which cancels the alarm, and renders the
        // next occurrences against today's date.
        AutomationHub.refresh(this)
        renderAutomations()
        registry.addListener(timerListener)
        renderTimers(registry.list())
        notificationNote.visibility = if (notificationsHidden()) View.VISIBLE else View.GONE
        // The editor may have changed the saved script.
        renderScripts()
    }

    override fun onStop() {
        registry.removeListener(timerListener)
        super.onStop()
    }

    private fun renderAutomations() {
        val automations = AutomationHub.book(this).list()
        renderedAutomations = automations
        val now = System.currentTimeMillis()
        automationList.removeAllViews()
        automationCards.clear()
        for (automation in automations) {
            val card = automationCard(automation, now)
            automationList.addView(card)
            automationCards[automation.id] = card
        }
        noAutomationsText.visibility = if (automations.isEmpty()) View.VISIBLE else View.GONE
        renderExactAlarmBanner(automations)
    }

    /** Without exact alarms Android may run an automation minutes late, or skip it after an hour. */
    private fun renderExactAlarmBanner(automations: List<Automation>) {
        val late = automations.any { it.enabled } && !AutomationAlarm.exact(this)
        exactAlarmBanner.visibility = if (late) View.VISIBLE else View.GONE
    }

    private fun automationCard(automation: Automation, nowMillis: Long): View {
        val card = layoutInflater.inflate(R.layout.item_automation, automationList, false)
        val action = automation.action
        val time = automationTexts.time(automation.hour, automation.minute)
        val actionText = automationTexts.action(action)
        card.findViewById<ImageView>(R.id.automationIcon).setImageResource(icon(action))
        card.findViewById<TextView>(R.id.automationTime).text = time
        card.findViewById<TextView>(R.id.automationAction).text = actionText
        val rgb = when (action) {
            is LightAction.Colour -> action.rgb
            is LightAction.Fade -> action.rgb
            else -> null
        }
        if (rgb != null) {
            card.findViewById<View>(R.id.automationSwatch).apply {
                background = swatch(rgb, 7)
                visibility = View.VISIBLE
            }
        }
        card.findViewById<TextView>(R.id.automationMeta).text =
            getString(R.string.automation_card_meta, automationTexts.days(automation.days), targetLabel(automation.target))
        card.findViewById<TextView>(R.id.automationNext).text = automationTexts.next(automation, nowMillis)
        card.findViewById<Switch>(R.id.automationSwitch).apply {
            isChecked = automation.enabled
            contentDescription = getString(R.string.automation_switch_description, time, actionText)
            setOnCheckedChangeListener { _, checked -> setAutomationEnabled(automation.id, checked) }
        }
        card.setOnClickListener { startActivity(TimerActivity.editIntent(this, automation.id)) }
        return card
    }

    /** Only the card's own texts change, so the switch keeps its place and its focus. */
    private fun setAutomationEnabled(id: String, enabled: Boolean) {
        val book = AutomationHub.book(this)
        val changed = book.setEnabled(id, enabled) ?: return
        AutomationHub.arm(this)
        val automations = book.list()
        renderedAutomations = automations
        automationCards[id]?.findViewById<TextView>(R.id.automationNext)?.text =
            automationTexts.next(changed, System.currentTimeMillis())
        renderExactAlarmBanner(automations)
    }

    private fun targetLabel(target: ControlTarget): String = when (target) {
        is ControlTarget.Group -> getString(R.string.timer_target_group, target.name)
        is ControlTarget.Light -> controller.displayName(target.address)
    }

    private fun openExactAlarmSettings() {
        val settings = AutomationAlarm.settingsIntent(this) ?: return
        try {
            startActivity(settings)
        } catch (exception: ActivityNotFoundException) {
            controller.showError(exception)
        }
    }

    private fun renderTimers(records: List<TimerRecord>) {
        if (records == renderedTimers) return
        renderedTimers = records
        timerList.removeAllViews()
        for (record in records) timerList.addView(timerCard(record))
        noTimersText.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
        clearButton.isEnabled = records.any { !it.state.isActive }
    }

    private fun timerCard(record: TimerRecord): View {
        val card = layoutInflater.inflate(R.layout.item_timer, timerList, false)
        card.findViewById<TextView>(R.id.timerTitle).text = record.description
        card.findViewById<TextView>(R.id.timerMeta).text = timerTexts.cardMeta(record)

        val badge = card.findViewById<TextView>(R.id.timerBadge)
        badge.text = timerTexts.state(record.state)
        when (record.state) {
            TimerState.RUNNING -> {
                badge.setBackgroundResource(R.drawable.bg_badge_active)
                badge.setTextColor(getColor(R.color.on_accent))
            }
            TimerState.PARTIAL, TimerState.FAILED -> badge.setTextColor(getColor(R.color.warning_text))
            TimerState.SCHEDULED, TimerState.DONE, TimerState.CANCELLED -> badge.setTextColor(getColor(R.color.text_primary))
        }

        val total = record.steps.total
        if (record.state == TimerState.RUNNING && total != null && total > 0) {
            card.findViewById<ProgressBar>(R.id.timerProgress).apply {
                visibility = View.VISIBLE
                progress = record.steps.executed * 100 / total
            }
        }
        timerTexts.row(record).detail?.let { detail ->
            card.findViewById<TextView>(R.id.timerDetail).apply {
                text = detail
                visibility = View.VISIBLE
            }
        }
        if (record.state.isActive) {
            card.findViewById<Button>(R.id.timerCancel).apply {
                visibility = View.VISIBLE
                contentDescription = getString(R.string.cancel_timer_named, record.description)
                setOnClickListener { registry.cancel(record.id) }
            }
        }
        return card
    }

    private fun renderScripts() {
        scriptList.removeAllViews()
        val firstLine = (controller.settings.script ?: getString(R.string.default_script))
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
        scriptList.addView(
            scriptRow(getString(R.string.own_script), firstLine ?: getString(R.string.own_script_empty), code = firstLine != null) {
                startActivity(ScriptActivity.intent(this))
            },
        )
        for (example in ScriptActivity.Example.entries) {
            scriptList.addView(
                scriptRow(getString(example.label), getString(R.string.example_script)) {
                    startActivity(ScriptActivity.intent(this, example = example))
                },
            )
        }
    }

    private fun scriptRow(title: String, subtitle: String, code: Boolean = false, open: () -> Unit): View {
        val row = layoutInflater.inflate(R.layout.item_script_row, scriptList, false)
        row.findViewById<TextView>(R.id.rowTitle).text = title
        row.findViewById<TextView>(R.id.rowSubtitle).apply {
            text = subtitle
            if (code) typeface = Typeface.MONOSPACE
        }
        row.setOnClickListener { open() }
        return row
    }

    private fun showInfo() {
        AlertDialog.Builder(this)
            .setTitle(R.string.timer_info_title)
            .setMessage(R.string.timer_help)
            .setPositiveButton(R.string.close, null)
            .show()
    }

    companion object {
        fun intent(context: Context): Intent = Intent(context, AutomationsActivity::class.java)

        /** The same pictures as the blocks of the script editor. */
        private fun icon(action: LightAction): Int = when (action) {
            LightAction.On, LightAction.Off -> R.drawable.ic_power
            is LightAction.Colour -> R.drawable.ic_droplet
            is LightAction.White, is LightAction.Sunrise -> R.drawable.ic_sun
            is LightAction.Scene -> R.drawable.ic_rainbow
            is LightAction.Fade -> R.drawable.ic_clock
        }
    }
}
