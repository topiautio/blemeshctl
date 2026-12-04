package io.github.topiautio.blemeshctl.quick

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.script.BleMeshScript
import io.github.topiautio.blemeshctl.timer.TimerRunner
import io.github.topiautio.blemeshctl.ui.BaseActivity

/**
 * Chooses what a home-screen widget controls: a light or group for Päälle and Pois, and
 * optionally a scene for a third button. Only scenes that end by themselves are offered, since
 * nobody watches a widget's run. Nothing is sent to a light here.
 */
class WidgetConfigActivity : BaseActivity() {
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private val targets = mutableListOf<ControlTarget>()
    private val scenes = mutableListOf<String?>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        // Backing out leaves no widget behind.
        setResult(RESULT_CANCELED, resultIntent())
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }
        setContentView(R.layout.activity_widget_config)
        val existing = QuickActionService.quickStore(this).widget(widgetId)
        val state = controller.state

        val targetGroup = findViewById<RadioGroup>(R.id.targetGroup)
        state.groups.forEach { targets += ControlTarget.Group(it.name) }
        state.lights.forEach { targets += ControlTarget.Light(it.address) }
        val preferred = existing?.target ?: state.lastUsed?.let { ControlTarget.Light(it) }
        targets.forEachIndexed { index, target ->
            targetGroup.addView(radio(index, label(target), target == preferred || (preferred == null && index == 0)))
        }
        if (targets.isNotEmpty() && targetGroup.checkedRadioButtonId == View.NO_ID) targetGroup.check(0)
        findViewById<View>(R.id.noTargetsText).visibility = if (targets.isEmpty()) View.VISIBLE else View.GONE

        val sceneGroup = findViewById<RadioGroup>(R.id.sceneGroup)
        scenes += null
        state.scenes.filter { scene ->
            runCatching { TimerRunner.countCommands(BleMeshScript.parse(scene.script, scene.name)) != null }.getOrDefault(false)
        }.forEach { scenes += it.name }
        scenes.forEachIndexed { index, scene ->
            val text = scene ?: getString(R.string.widget_config_no_scene)
            sceneGroup.addView(radio(index, text, scene == existing?.scene))
        }

        findViewById<Button>(R.id.doneButton).apply {
            isEnabled = targets.isNotEmpty()
            setOnClickListener { save(targetGroup.checkedRadioButtonId, sceneGroup.checkedRadioButtonId) }
        }
    }

    private fun save(targetIndex: Int, sceneIndex: Int) {
        val target = targets.getOrNull(targetIndex) ?: return
        val scene = scenes.getOrNull(sceneIndex)
        QuickActionService.quickStore(this).saveWidget(widgetId, WidgetConfig(target, scene))
        AppWidgetManager.getInstance(this).updateAppWidget(widgetId, QuickWidgetProvider.views(this, widgetId))
        setResult(RESULT_OK, resultIntent())
        finish()
    }

    private fun label(target: ControlTarget): String = when (target) {
        is ControlTarget.Light -> controller.displayName(target.address)
        is ControlTarget.Group -> getString(R.string.timer_target_group, target.name)
    }

    private fun radio(id: Int, text: String, checked: Boolean) = RadioButton(this).apply {
        this.id = id
        this.text = text
        minHeight = dp(48)
        isChecked = checked
        setTextAppearance(R.style.TextAppearance_BleMeshCtl)
    }

    private fun resultIntent() = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
}
