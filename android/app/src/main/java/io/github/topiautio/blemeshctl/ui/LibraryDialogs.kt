package io.github.topiautio.blemeshctl.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.LightController
import io.github.topiautio.blemeshctl.library.LibraryException
import io.github.topiautio.blemeshctl.library.LightGroup
import io.github.topiautio.blemeshctl.library.LightNames
import io.github.topiautio.blemeshctl.library.Scene
import java.util.Locale
import kotlin.math.roundToInt

/** Dialogs that name lights and edit groups and scenes. Nothing here sends anything to a light. */
class LibraryDialogs(private val activity: Activity, private val controller: LightController) {
    /** One way to fill a new scene, such as the current colour or the editor's script. */
    class SceneOption(val label: String, val script: () -> String)

    fun renameLight(address: String) {
        val normalized = address.uppercase(Locale.ROOT)
        val input = nameInput(R.string.light_name_hint, controller.alias(normalized))
        showForm(
            activity.getString(R.string.rename_light_title, normalized),
            content(input, helpText(R.string.name_rule_help)),
            input,
        ) { controller.renameLight(normalized, input.text.toString()) }
    }

    /** Create a group, or edit [existing]; [onSaved] gets the saved group, which may have a new name. */
    fun editGroup(existing: LightGroup?, onSaved: (LightGroup) -> Unit = {}) {
        val candidates = controller.groupCandidates()
        if (candidates.isEmpty()) {
            controller.postStatus(activity.getString(R.string.group_needs_lights))
            return
        }
        val input = nameInput(R.string.group_name_hint, existing?.name)
        val boxes = candidates.map { address ->
            CheckBox(activity).apply {
                text = controller.alias(address)?.let { "$it · $address" } ?: address
                isChecked = existing?.members?.contains(address) == true
                minHeight = dp(48)
            }
        }
        val title = existing?.let { activity.getString(R.string.edit_group_title, it.name) }
            ?: activity.getString(R.string.new_group_title)
        showForm(
            title,
            content(input, helpText(R.string.name_rule_help), helpText(R.string.group_members), *boxes.toTypedArray()),
            input,
        ) {
            val members = candidates.filterIndexed { index, _ -> boxes[index].isChecked }
            onSaved(controller.saveGroup(input.text.toString(), members, existing?.name))
        }
    }

    fun confirmDeleteGroup(group: LightGroup, onDeleted: () -> Unit) {
        confirmDelete(
            activity.getString(R.string.delete_group_title, group.name),
            activity.getString(R.string.delete_group_message),
        ) {
            controller.deleteGroup(group.name)
            onDeleted()
        }
    }

    fun saveScene(options: List<SceneOption>) {
        val choices = RadioGroup(activity)
        val buttons = options.map { option ->
            RadioButton(activity).apply {
                id = View.generateViewId()
                text = option.label
                minHeight = dp(48)
            }.also { choices.addView(it) }
        }
        buttons.firstOrNull()?.let { choices.check(it.id) }
        val input = nameInput(R.string.scene_name_hint, null)
        showForm(
            activity.getString(R.string.save_scene_title),
            content(input, helpText(R.string.scene_from), choices),
            input,
        ) {
            val selected = buttons.indexOfFirst { it.isChecked }.coerceAtLeast(0)
            controller.saveScene(input.text.toString(), options[selected].script())
        }
    }

    /** What a long press on a scene offers; Avaa editoriin is left out when [onOpenInEditor] is null. */
    fun sceneActions(scene: Scene, onApply: () -> Unit, onOpenInEditor: (() -> Unit)?) {
        val actions = mutableListOf<Pair<Int, () -> Unit>>(
            R.string.scene_apply to onApply,
            R.string.scene_rename to { renameScene(scene) },
        )
        onOpenInEditor?.let { actions += R.string.scene_open_in_editor to it }
        actions += R.string.scene_delete to { confirmDeleteScene(scene) }
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.scene_title, scene.name))
            .setItems(actions.map { activity.getString(it.first) }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    private fun renameScene(scene: Scene) {
        val input = nameInput(R.string.scene_name_hint, scene.name)
        showForm(activity.getString(R.string.rename_scene_title, scene.name), content(input), input) {
            controller.renameScene(scene.name, input.text.toString())
        }
    }

    private fun confirmDeleteScene(scene: Scene) {
        confirmDelete(
            activity.getString(R.string.delete_scene_title, scene.name),
            activity.getString(R.string.delete_scene_message),
        ) { controller.deleteScene(scene.name) }
    }

    private fun confirmDelete(title: String, message: String, delete: () -> Unit) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.delete) { _, _ ->
                try {
                    delete()
                } catch (exception: LibraryException) {
                    controller.showError(exception)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(activity.getColor(R.color.destructive))
        }
        dialog.show()
    }

    /**
     * Show a dialog that stays open until [save] succeeds.
     *
     * A validation error is shown on [input]; the controller reports a successful save itself.
     */
    private fun showForm(title: String, content: View, input: EditText, save: () -> Unit) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(content)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    save()
                    dialog.dismiss()
                } catch (exception: IllegalArgumentException) {
                    input.error = exception.message ?: exception.javaClass.simpleName
                }
            }
        }
        dialog.show()
    }

    private fun content(vararg views: View): View {
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        views.forEach { column.addView(it) }
        return ScrollView(activity).apply { addView(column) }
    }

    private fun nameInput(hint: Int, text: String?): EditText = EditText(activity).apply {
        setHint(hint)
        setText(text.orEmpty())
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        filters = arrayOf(InputFilter.LengthFilter(LightNames.MAX_NAME_LENGTH))
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }

    private fun helpText(text: Int): TextView = TextView(activity).apply {
        setText(text)
        textSize = 13f
        setTextColor(activity.getColor(R.color.text_secondary))
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).roundToInt()
}
