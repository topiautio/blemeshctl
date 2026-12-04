package io.github.topiautio.blemeshctl.quick

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.QuickAction
import io.github.topiautio.blemeshctl.control.QuickOutcome
import io.github.topiautio.blemeshctl.library.InMemoryLibraryStorage
import io.github.topiautio.blemeshctl.timer.FakeTextSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val DESK = "02:00:00:00:00:0A"

class QuickStoreTests {
    @Test
    fun widgetsAndResultsSurviveAReload() {
        val storage = InMemoryLibraryStorage()
        val store = QuickStore(storage)
        store.tileAddress = DESK.lowercase()
        store.saveWidget(7, WidgetConfig(ControlTarget.Group("Olohuone"), "Ilta | myöhään"))
        store.saveWidget(8, WidgetConfig(ControlTarget.Light(DESK), null))
        val record = QuickRecord(QuickKind.TOGGLE, QuickOutcome.DONE, 1234L, true, "detail | with bar")
        store.saveResult(QuickStore.TILE_SOURCE, record)
        store.saveResult(QuickStore.widgetSource(7), record.copy(kind = QuickKind.SCENE, reportedOn = null, detail = null))

        val reloaded = QuickStore(InMemoryLibraryStorage(storage.entries))
        assertEquals(DESK, reloaded.tileAddress)
        assertEquals(WidgetConfig(ControlTarget.Group("Olohuone"), "Ilta | myöhään"), reloaded.widget(7))
        assertEquals(WidgetConfig(ControlTarget.Light(DESK), null), reloaded.widget(8))
        assertEquals(record, reloaded.result(QuickStore.TILE_SOURCE))
        assertEquals(QuickKind.SCENE, reloaded.result(QuickStore.widgetSource(7))?.kind)
        assertNull(reloaded.result(QuickStore.widgetSource(7))?.reportedOn)
    }

    @Test
    fun removingAWidgetForgetsItsConfigurationAndResult() {
        val store = QuickStore(InMemoryLibraryStorage())
        store.saveWidget(7, WidgetConfig(ControlTarget.Light(DESK), "Ilta"))
        store.saveResult(QuickStore.widgetSource(7), QuickRecord(QuickKind.ON, QuickOutcome.FAILED, 1L, null, null))
        store.removeWidget(7)
        assertNull(store.widget(7))
        assertNull(store.result(QuickStore.widgetSource(7)))
    }

    @Test
    fun unreadableRecordsAreIgnored() {
        assertNull(QuickStore.decodeRecord("TOGGLE|NEW_OUTCOME|1|-|"))
        assertNull(QuickStore.decodeRecord("garbage"))
        assertNull(QuickStore.decodeTarget("scene:x"))
        assertEquals(7, QuickStore.widgetId("widget:7"))
        assertNull(QuickStore.widgetId(QuickStore.TILE_SOURCE))
    }
}

class QuickRequestsTests {
    private val store = QuickStore(InMemoryLibraryStorage())

    @Test
    fun theTileTogglesItsLightOrTheLastUsedOne() {
        assertNull(QuickRequests.resolve(QuickStore.TILE_SOURCE, QuickKind.TOGGLE, store, null))
        assertEquals(
            QuickAction.Toggle(ControlTarget.Light(DESK)),
            QuickRequests.resolve(QuickStore.TILE_SOURCE, QuickKind.TOGGLE, store, DESK),
        )
        store.tileAddress = "02:00:00:00:00:0B"
        assertEquals(
            QuickAction.Toggle(ControlTarget.Light("02:00:00:00:00:0B")),
            QuickRequests.resolve(QuickStore.TILE_SOURCE, QuickKind.TOGGLE, store, DESK),
        )
        assertNull(QuickRequests.resolve(QuickStore.TILE_SOURCE, QuickKind.ON, store, DESK))
    }

    @Test
    fun aWidgetSendsToItsTarget() {
        val group = ControlTarget.Group("Olohuone")
        store.saveWidget(3, WidgetConfig(group, "Ilta"))
        val source = QuickStore.widgetSource(3)
        assertEquals(QuickAction.Power(group, true), QuickRequests.resolve(source, QuickKind.ON, store, DESK))
        assertEquals(QuickAction.Power(group, false), QuickRequests.resolve(source, QuickKind.OFF, store, DESK))
        assertEquals(QuickAction.ApplyScene(group, "Ilta"), QuickRequests.resolve(source, QuickKind.SCENE, store, DESK))
        // A group cannot be toggled: there is no single state to read.
        assertNull(QuickRequests.resolve(source, QuickKind.TOGGLE, store, DESK))
        assertNull(QuickRequests.resolve(QuickStore.widgetSource(4), QuickKind.ON, store, DESK))
        store.saveWidget(5, WidgetConfig(ControlTarget.Light(DESK), null))
        assertNull(QuickRequests.resolve(QuickStore.widgetSource(5), QuickKind.SCENE, store, DESK))
    }
}

class QuickTextsTests {
    private val text = FakeTextSource()
    private val texts = QuickTexts(text) { millis -> "t$millis" }

    private fun record(outcome: QuickOutcome, reportedOn: Boolean? = null, kind: QuickKind = QuickKind.TOGGLE) =
        QuickRecord(kind, outcome, 5L, reportedOn, "Bluetooth-virhe: x")

    @Test
    fun theTileIsOnOnlyWhenTheLightSaidSo() {
        assertTrue(texts.tileActive(record(QuickOutcome.DONE, true), running = false))
        assertFalse(texts.tileActive(record(QuickOutcome.DONE, true), running = true))
        assertFalse(texts.tileActive(record(QuickOutcome.DONE, false), running = false))
        assertFalse(texts.tileActive(record(QuickOutcome.DONE, null), running = false))
        assertFalse(texts.tileActive(record(QuickOutcome.FAILED, true), running = false))
        assertFalse(texts.tileActive(null, running = false))
    }

    @Test
    fun tileSubtitles() {
        assertEquals(text.expect(R.string.quick_tile_choose), texts.tileSubtitle(null, false, hasLight = false))
        assertEquals(text.expect(R.string.quick_tile_idle), texts.tileSubtitle(null, false, hasLight = true))
        assertEquals(text.expect(R.string.quick_running), texts.tileSubtitle(record(QuickOutcome.DONE, true), true, true))
        assertEquals(text.expect(R.string.quick_tile_on, "t5"), texts.tileSubtitle(record(QuickOutcome.DONE, true), false, true))
        assertEquals(text.expect(R.string.quick_tile_off, "t5"), texts.tileSubtitle(record(QuickOutcome.DONE, false), false, true))
        assertEquals(
            text.expect(R.string.quick_tile_sent_unconfirmed, "t5"),
            texts.tileSubtitle(record(QuickOutcome.DONE, null), false, true),
        )
        assertEquals(
            text.expect(R.string.quick_state_unknown, "t5"),
            texts.tileSubtitle(record(QuickOutcome.STATE_UNKNOWN), false, true),
        )
        assertEquals(text.expect(R.string.quick_timer), texts.tileSubtitle(record(QuickOutcome.TIMER), false, true))
    }

    @Test
    fun widgetStatusSaysAcknowledgedNotOn() {
        assertEquals(text.expect(R.string.quick_widget_idle), texts.widgetStatus(null, false, null))
        assertEquals(
            text.expect(R.string.quick_widget_acknowledged, text.expect(R.string.quick_kind_on), "t5"),
            texts.widgetStatus(record(QuickOutcome.DONE, kind = QuickKind.ON), false, null),
        )
        assertEquals(
            text.expect(
                R.string.quick_widget_problem,
                text.expect(R.string.quick_kind_scene, "Ilta"),
                text.expect(R.string.quick_partial, "t5"),
            ),
            texts.widgetStatus(record(QuickOutcome.PARTIAL, kind = QuickKind.SCENE), false, "Ilta"),
        )
    }

    @Test
    fun onlyProblemsGetANotification() {
        assertNull(texts.failureMessage(record(QuickOutcome.DONE, true), "Desk", null))
        val failed = texts.failureMessage(record(QuickOutcome.FAILED), "Desk", null)!!
        assertTrue(failed.startsWith(text.expect(R.string.quick_notification_problem, text.expect(R.string.quick_kind_toggle), "Desk", text.expect(R.string.quick_failed, "t5"))))
        assertTrue(failed.endsWith("\nBluetooth-virhe: x"))
        assertEquals(
            text.expect(R.string.quick_notification_problem, text.expect(R.string.quick_kind_toggle), "Desk", text.expect(R.string.quick_busy)),
            texts.failureMessage(record(QuickOutcome.BUSY), "Desk", null),
        )
    }
}
