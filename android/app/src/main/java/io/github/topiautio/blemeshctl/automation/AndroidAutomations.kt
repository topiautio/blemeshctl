package io.github.topiautio.blemeshctl.automation

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.ble.MeshCredentials
import io.github.topiautio.blemeshctl.control.ControlHub
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.RememberedLight
import io.github.topiautio.blemeshctl.control.SharedPreferencesControlStore
import io.github.topiautio.blemeshctl.library.LightLibrary
import io.github.topiautio.blemeshctl.library.SharedPreferencesLibraryStorage
import io.github.topiautio.blemeshctl.timer.LightRef
import io.github.topiautio.blemeshctl.timer.ResourceTextSource
import io.github.topiautio.blemeshctl.timer.TimerHub
import io.github.topiautio.blemeshctl.timer.TimerRequest
import io.github.topiautio.blemeshctl.timer.TimerService
import io.github.topiautio.blemeshctl.timer.TimerSpec
import io.github.topiautio.blemeshctl.timer.TimerTarget
import io.github.topiautio.blemeshctl.timer.TimerTexts
import io.github.topiautio.blemeshctl.timer.TimerWakeLock
import java.util.Locale

/** [AutomationStorage] in its own SharedPreferences file. */
class SharedPreferencesAutomationStorage(private val preferences: SharedPreferences) : AutomationStorage {
    constructor(context: Context) : this(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE))

    override fun read(): String? = preferences.getString(KEY, null)

    override fun write(text: String) {
        // Written at once: a run must be recorded before the process can go, or it could run twice.
        if (!preferences.edit().putString(KEY, text).commit()) Log.w(TAG, "could not save the automations")
    }

    private companion object {
        const val PREFERENCES = "blemeshctl_automations"
        const val KEY = "automations"
        const val TAG = "Automations"
    }
}

/** The process-wide automation list and its alarm. Call on the main thread. */
object AutomationHub {
    private var book: AutomationBook? = null

    fun book(context: Context): AutomationBook =
        book ?: AutomationBook(SharedPreferencesAutomationStorage(context.applicationContext)).also { book = it }

    fun texts(context: Context): AutomationTexts =
        AutomationTexts(ResourceTextSource(context), context.resources.getStringArray(R.array.weekday_short).toList())

    /** Set the alarm for the next occurrence, or cancel it when every automation is off. */
    fun arm(context: Context) = AutomationAlarm.arm(context.applicationContext, book(context).nextAlarmMillis())

    /**
     * Catch up and set the alarm again: after a restart or an update, a new clock or time zone,
     * and whenever the app opens, since stopping the app by force cancels its alarms.
     */
    fun refresh(context: Context) {
        book(context).refresh()
        arm(context)
    }
}

/** The one alarm that wakes the app for the next automation. */
object AutomationAlarm {
    const val ACTION_ALARM = "io.github.topiautio.blemeshctl.action.AUTOMATION_ALARM"

    /** Whether alarms go off on time. Android 12 and newer let the user allow or refuse this. */
    fun exact(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true

    /** The settings page where the user allows exact alarms; Android 12 and newer. */
    fun settingsIntent(context: Context): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + context.packageName))
        } else {
            null
        }

    fun arm(context: Context, atMillis: Long?) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val operation = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, AutomationReceiver::class.java).setAction(ACTION_ALARM),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (atMillis == null) {
            alarms.cancel(operation)
            return
        }
        // Without the permission Android may deliver the alarm late; AutomationSchedule decides
        // whether a late occurrence still runs.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarms.canScheduleExactAlarms()) {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, operation)
            return
        }
        try {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, operation)
        } catch (exception: SecurityException) {
            // The permission was withdrawn between the check and the call.
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, operation)
        }
    }
}

/** Runs due automations when the alarm goes off, and sets the alarm again when time itself changes. */
class AutomationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AutomationAlarm.ACTION_ALARM -> AutomationRunner.runDue(context)
            // Alarms do not survive a restart or an update, and a new clock or time zone moves every occurrence.
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            ACTION_EXACT_ALARM_PERMISSION,
            -> AutomationHub.refresh(context)
        }
    }

    private companion object {
        /** AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED, sent on Android 12 and newer. */
        const val ACTION_EXACT_ALARM_PERMISSION = "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
    }
}

/**
 * Turns due occurrences into timers for [TimerService], the same service that runs the timers of
 * the timer form. An occurrence that cannot run is reported in a notification instead.
 */
object AutomationRunner {
    private const val TAG = "AutomationRunner"
    private const val NOT_STARTED_ID = 3

    fun runDue(context: Context) {
        val due = AutomationHub.book(context).takeDue()
        // Set the next alarm first, so nothing below can lose it.
        AutomationHub.arm(context)
        if (due.isEmpty()) return
        TimerWakeLock.bridge(context)

        val text = ResourceTextSource(context)
        val texts = AutomationHub.texts(context)
        val timerTexts = TimerTexts(text)
        val library = LightLibrary(SharedPreferencesLibraryStorage(context))
        val settings = SharedPreferencesControlStore(context)
        val credentials = MeshCredentials(settings.meshName, settings.password)
        val remembered = settings.lastLight()
        val now = System.currentTimeMillis()
        var queued = 0
        for (item in due) {
            val automation = item.automation
            val plan = AutomationPrograms.plan(item, now) { name -> library.scene(name)?.script }
            if (plan is AutomationPlan.Skip) {
                notice(context, automation, texts.skipped(plan, automation))
                continue
            }
            val run = plan as AutomationPlan.Run
            val target = timerTarget(context, automation.target, library, remembered)
            if (target == null) {
                val name = (automation.target as? ControlTarget.Group)?.name.orEmpty()
                notice(context, automation, context.getString(R.string.automation_skip_no_group, name))
                continue
            }
            val description = context.getString(
                R.string.automation_run_description,
                texts.time(automation.hour, automation.minute),
                timerTexts.describe(run.summary),
            )
            val request = TimerRequest(description, target.label, run.fireAtMillis, run.programText)
            TimerHub.coordinator.enqueue(TimerSpec(request, target, credentials, quietWhenDone = true))
            queued++
        }
        if (queued == 0) return
        // The lights accept one connection each, so the open app lets go of them first.
        ControlHub.current?.releaseTimerLights()
        try {
            context.startForegroundService(TimerService.scheduleIntent(context))
        } catch (exception: Exception) {
            // Android 12 and newer refuse a start from the background unless the alarm was exact.
            Log.w(TAG, "could not start the timer service", exception)
            TimerHub.coordinator.discardPending()
            TimerService.postNotice(
                context,
                NOT_STARTED_ID,
                context.getString(R.string.automation_not_started_title),
                context.getString(R.string.automation_not_started),
            )
        }
    }

    private fun timerTarget(
        context: Context,
        target: ControlTarget,
        library: LightLibrary,
        remembered: RememberedLight?,
    ): TimerTarget? {
        fun light(address: String): LightRef {
            val normalized = address.uppercase(Locale.ROOT)
            // Cached advertisement details let the service connect without a scan.
            val info = ControlHub.current?.infoFor(normalized)
                ?: remembered?.takeIf { it.address.equals(normalized, ignoreCase = true) }?.info
            return LightRef(normalized, library.displayName(normalized), info)
        }
        return when (target) {
            is ControlTarget.Light -> TimerTarget(library.displayName(target.address), listOf(light(target.address)), false)
            is ControlTarget.Group -> library.group(target.name)?.let { group ->
                TimerTarget(context.getString(R.string.timer_target_group, group.name), group.members.map(::light), true)
            }
        }
    }

    private fun notice(context: Context, automation: Automation, message: String) {
        val texts = AutomationHub.texts(context)
        // One notice per automation; negative ids stay clear of the timer service's own.
        val id = -1 - (automation.id.hashCode() and 0x7FFFFFF)
        TimerService.postNotice(context, id, texts.skippedTitle(automation), message)
    }
}
