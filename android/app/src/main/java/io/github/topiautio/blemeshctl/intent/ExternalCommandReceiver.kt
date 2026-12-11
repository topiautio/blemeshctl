package io.github.topiautio.blemeshctl.intent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.topiautio.blemeshctl.control.SharedPreferencesControlStore
import io.github.topiautio.blemeshctl.library.LightLibrary
import io.github.topiautio.blemeshctl.library.SharedPreferencesLibraryStorage
import io.github.topiautio.blemeshctl.quick.QuickActionService

/**
 * Receives automation broadcasts (e.g. Tasker) when explicitly enabled with a valid secret token.
 */
class ExternalCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val store = ExternalCommandStore.create(context)
        val library = LightLibrary(SharedPreferencesLibraryStorage(context))
        val lastLight = SharedPreferencesControlStore(context).lastLight()?.address
        when (val parsed = ExternalIntentParser.parseBroadcast(intent, store, library, lastLight)) {
            is ExternalParseResult.Rejected -> {
                Log.w(TAG, "Rejected external broadcast (${parsed.reason})")
            }
            is ExternalParseResult.Authorized -> {
                val serviceIntent = QuickActionService.externalIntent(context, parsed.action, parsed.description)
                try {
                    context.startForegroundService(serviceIntent)
                } catch (exception: IllegalStateException) {
                    Log.w(TAG, "Android blocked starting QuickActionService from background broadcast", exception)
                }
            }
        }
    }

    companion object {
        private const val TAG = "ExternalCommandReceiver"
    }
}
