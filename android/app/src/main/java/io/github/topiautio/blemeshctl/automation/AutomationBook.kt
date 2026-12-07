package io.github.topiautio.blemeshctl.automation

import java.security.SecureRandom
import java.time.ZoneId
import java.util.Locale

/** Where the automation list is kept as [AutomationCodec] text: the app's settings, or memory in tests. */
interface AutomationStorage {
    fun read(): String?

    fun write(text: String)
}

class InMemoryAutomationStorage(var text: String? = null) : AutomationStorage {
    override fun read(): String? = text

    override fun write(text: String) {
        this.text = text
    }
}

/** An occurrence the alarm found due. A [missed] one is not run: its alarm came too late. */
data class DueAutomation(val automation: Automation, val occurrenceMillis: Long, val missed: Boolean)

/**
 * The saved automations and when each happens next.
 *
 * The clock, time zone and storage are passed in, so the alarm receiver, the screens and the
 * tests follow the same rules. Every change is written to [storage] at once. An occurrence is
 * handled once: [takeDue] moves an automation on before it runs, and a once automation then
 * switches itself off.
 */
class AutomationBook(
    private val storage: AutomationStorage,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val newId: () -> String = ::randomId,
) {
    private var automations: List<Automation> = AutomationCodec.decode(storage.read())

    /** By time of day; automations at the same time stay in the order they were added. */
    @Synchronized
    fun list(): List<Automation> = automations.sortedWith(compareBy({ it.hour }, { it.minute }))

    @Synchronized
    fun get(id: String): Automation? = automations.firstOrNull { it.id == id }

    /**
     * Add [automation], or replace the saved one with the same id; a blank id gets a new one.
     * Returns it as saved, with its next occurrence.
     */
    @Synchronized
    fun save(automation: Automation): Automation {
        val previous = automation.id.takeIf { it.isNotBlank() }?.let(::get)
        val id = previous?.id ?: automation.id.ifBlank { uniqueId() }
        // The last occurrence carries over, so an edit does not run the same occurrence again.
        val saved = schedule(automation.copy(id = id, lastMillis = previous?.lastMillis))
        automations = if (previous == null) automations + saved else automations.map { if (it.id == id) saved else it }
        persist()
        return saved
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val remaining = automations.filter { it.id != id }
        if (remaining.size == automations.size) return false
        automations = remaining
        persist()
        return true
    }

    @Synchronized
    fun setEnabled(id: String, enabled: Boolean): Automation? {
        val current = get(id) ?: return null
        if (current.enabled == enabled) return current
        val changed = schedule(current.copy(enabled = enabled))
        automations = automations.map { if (it.id == id) changed else it }
        persist()
        return changed
    }

    /**
     * Work out every next occurrence again, after a restart or a change of clock or time zone.
     * An occurrence whose alarm is overdue stays due while it can still run, so the alarm goes off
     * at once; one that can no longer run is skipped.
     */
    @Synchronized
    fun refresh() {
        val now = clock()
        val refreshed = automations.map { automation ->
            val next = automation.nextMillis
            when {
                !automation.enabled -> automation.copy(nextMillis = null)
                next != null && AutomationSchedule.alarmMillis(automation, next) <= now ->
                    if (AutomationSchedule.missed(automation, next, now)) moveOn(automation, next, now) else automation
                else -> schedule(automation)
            }
        }
        if (refreshed != automations) {
            automations = refreshed
            persist()
        }
    }

    /** The alarm went off: return the occurrences that are due, after moving each automation on. */
    @Synchronized
    fun takeDue(): List<DueAutomation> {
        val now = clock()
        val due = mutableListOf<DueAutomation>()
        automations = automations.map { automation ->
            val next = automation.nextMillis
            if (automation.enabled && next != null &&
                AutomationSchedule.alarmMillis(automation, next) <= now + AutomationSchedule.TOLERANCE_MILLIS
            ) {
                due += DueAutomation(automation, next, AutomationSchedule.missed(automation, next, now))
                moveOn(automation, next, now)
            } else {
                automation
            }
        }
        if (due.isNotEmpty()) persist()
        return due
    }

    /** When the next alarm should go off; a time in the past means at once. Null when all are off. */
    @Synchronized
    fun nextAlarmMillis(): Long? = automations
        .filter { it.enabled }
        .mapNotNull { automation -> automation.nextMillis?.let { AutomationSchedule.alarmMillis(automation, it) } }
        .minOrNull()

    private fun schedule(automation: Automation): Automation {
        if (!automation.enabled) return automation.copy(nextMillis = null)
        val after = maxOf(clock(), automation.lastMillis ?: Long.MIN_VALUE)
        return automation.copy(nextMillis = AutomationSchedule.next(automation, after, zone()))
    }

    /** Mark [occurrence] handled and find the next one; a once automation switches off instead. */
    private fun moveOn(automation: Automation, occurrence: Long, now: Long): Automation {
        val handled = automation.copy(lastMillis = occurrence)
        return if (automation.repeats) {
            handled.copy(nextMillis = AutomationSchedule.next(automation, maxOf(now, occurrence), zone()))
        } else {
            handled.copy(enabled = false, nextMillis = null)
        }
    }

    private fun persist() = storage.write(AutomationCodec.encode(automations))

    private fun uniqueId(): String {
        var id = newId()
        while (automations.any { it.id == id }) id = newId()
        return id
    }

    private companion object {
        private val random = SecureRandom()

        fun randomId(): String = String.format(Locale.ROOT, "%08x", random.nextInt())
    }
}
