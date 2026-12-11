package io.github.topiautio.blemeshctl.quick

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.QuickAction
import io.github.topiautio.blemeshctl.control.QuickOutcome
import io.github.topiautio.blemeshctl.timer.TextSource

/** Turns a pressed tile or widget button into the action it stands for. */
object QuickRequests {
    /**
     * The tile toggles its chosen light, or the app's last used light. A widget sends to its
     * configured target. Null when there is nothing to act on.
     */
    fun resolve(source: String, kind: QuickKind, store: QuickStore, lastLight: String?): QuickAction? {
        if (source == QuickStore.TILE_SOURCE) {
            val address = store.tileAddress ?: lastLight ?: return null
            return if (kind == QuickKind.TOGGLE) QuickAction.Toggle(ControlTarget.Light(address)) else null
        }
        val config = store.widget(QuickStore.widgetId(source) ?: return null) ?: return null
        return when (kind) {
            QuickKind.ON -> QuickAction.Power(config.target, on = true)
            QuickKind.OFF -> QuickAction.Power(config.target, on = false)
            QuickKind.SCENE -> config.scene?.let { QuickAction.ApplyScene(config.target, it) }
            QuickKind.TOGGLE -> (config.target as? ControlTarget.Light)?.let { QuickAction.Toggle(it) }
        }
    }
}

/**
 * Finnish text for tiles, widgets and their notifications.
 *
 * Only a toggle's [QuickRecord.reportedOn] is presented as the light's state, with the time the
 * light reported it. Everything else says what was written and whether it was acknowledged.
 */
class QuickTexts(private val text: TextSource, private val clockTime: (Long) -> String) {
    fun kindLabel(kind: QuickKind, scene: String?): String = when (kind) {
        QuickKind.TOGGLE -> text.get(R.string.quick_kind_toggle)
        QuickKind.ON -> text.get(R.string.quick_kind_on)
        QuickKind.OFF -> text.get(R.string.quick_kind_off)
        QuickKind.SCENE -> text.get(R.string.quick_kind_scene, scene.orEmpty())
    }

    /** The tile is shown as on only when the light itself said so after the last toggle. */
    fun tileActive(record: QuickRecord?, running: Boolean): Boolean =
        !running && record?.outcome == QuickOutcome.DONE && record.reportedOn == true

    fun tileSubtitle(record: QuickRecord?, running: Boolean, hasLight: Boolean): String {
        if (!hasLight) return text.get(R.string.quick_tile_choose)
        if (running) return text.get(R.string.quick_running)
        if (record == null) return text.get(R.string.quick_tile_idle)
        val time = clockTime(record.atMillis)
        return when (record.outcome) {
            QuickOutcome.DONE -> when (record.reportedOn) {
                true -> text.get(R.string.quick_tile_on, time)
                false -> text.get(R.string.quick_tile_off, time)
                null -> text.get(R.string.quick_tile_sent_unconfirmed, time)
            }
            else -> problem(record.outcome, time)
        }
    }

    /** One line under a widget's buttons about its last action. */
    fun widgetStatus(record: QuickRecord?, running: Boolean, scene: String?): String {
        if (running) return text.get(R.string.quick_running)
        if (record == null) return text.get(R.string.quick_widget_idle)
        val time = clockTime(record.atMillis)
        val label = kindLabel(record.kind, scene)
        return when (record.outcome) {
            QuickOutcome.DONE -> when {
                record.kind == QuickKind.TOGGLE && record.reportedOn == true -> text.get(R.string.quick_tile_on, time)
                record.kind == QuickKind.TOGGLE && record.reportedOn == false -> text.get(R.string.quick_tile_off, time)
                else -> text.get(R.string.quick_widget_acknowledged, label, time)
            }
            else -> text.get(R.string.quick_widget_problem, label, problem(record.outcome, time))
        }
    }

    /** Notification text after an action that did not complete; null when it did. */
    fun failureMessage(record: QuickRecord, target: String, scene: String?): String? =
        failureMessageForLabel(kindLabel(record.kind, scene), record.outcome, record.atMillis, record.detail, target)

    /** Format a failure notification for an arbitrary action label (tiles, widgets, or external intents). */
    fun failureMessageForLabel(
        label: String,
        outcome: QuickOutcome,
        atMillis: Long,
        detail: String?,
        target: String,
    ): String? {
        if (outcome == QuickOutcome.DONE) return null
        val base = text.get(
            R.string.quick_notification_problem,
            label,
            target,
            problem(outcome, clockTime(atMillis)),
        )
        val extra = detail?.takeIf { outcome in DETAILED }
        return if (extra == null) base else "$base\n$extra"
    }

    private fun problem(outcome: QuickOutcome, time: String): String = when (outcome) {
        QuickOutcome.DONE -> text.get(R.string.quick_tile_sent_unconfirmed, time)
        QuickOutcome.PARTIAL -> text.get(R.string.quick_partial, time)
        QuickOutcome.FAILED -> text.get(R.string.quick_failed, time)
        QuickOutcome.STATE_UNKNOWN -> text.get(R.string.quick_state_unknown, time)
        QuickOutcome.BUSY -> text.get(R.string.quick_busy)
        QuickOutcome.TIMER -> text.get(R.string.quick_timer)
        QuickOutcome.NOT_READY -> text.get(R.string.quick_not_ready)
        QuickOutcome.MISSING -> text.get(R.string.quick_missing)
    }

    private companion object {
        /** Outcomes whose controller message helps; the others are explained in full already. */
        val DETAILED = setOf(QuickOutcome.FAILED, QuickOutcome.PARTIAL, QuickOutcome.STATE_UNKNOWN)
    }
}
