package io.github.topiautio.blemeshctl.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.timer.ResourceTextSource
import io.github.topiautio.blemeshctl.timer.TimerHub
import io.github.topiautio.blemeshctl.timer.TimerRecord
import io.github.topiautio.blemeshctl.timer.TimerState
import io.github.topiautio.blemeshctl.timer.TimerTexts

/**
 * Automaatiot: every timer of the background service as a card, with cancel and clear, and the
 * scripts that open in the editor.
 *
 * A card shows what was scheduled and what the service sent and had acknowledged, never a light's
 * physical state.
 */
class AutomationsActivity : BaseActivity() {
    private val registry = TimerHub.coordinator.registry
    private lateinit var timerTexts: TimerTexts
    private lateinit var timerList: LinearLayout
    private lateinit var noTimersText: TextView
    private lateinit var clearButton: Button
    private lateinit var notificationNote: TextView
    private lateinit var scriptList: LinearLayout
    private var renderedTimers: List<TimerRecord>? = null

    // The service reports progress from its own threads.
    private val timerListener: (List<TimerRecord>) -> Unit = { records -> runOnUiThread { renderTimers(records) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_automations)
        timerTexts = TimerTexts(ResourceTextSource(this))
        timerList = findViewById(R.id.timerList)
        noTimersText = findViewById(R.id.noTimersText)
        clearButton = findViewById(R.id.clearButton)
        notificationNote = findViewById(R.id.notificationNote)
        scriptList = findViewById(R.id.scriptList)

        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<View>(R.id.newTimerButton).setOnClickListener { startActivity(TimerActivity.intent(this, null)) }
        clearButton.setOnClickListener { registry.clear() }
        findViewById<View>(R.id.openFileButton).setOnClickListener { startActivity(ScriptActivity.intent(this, openFile = true)) }
        findViewById<View>(R.id.moreInfoButton).setOnClickListener { showInfo() }
    }

    override fun onStart() {
        super.onStart()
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
    }
}
