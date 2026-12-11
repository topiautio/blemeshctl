package io.github.topiautio.blemeshctl.intent

import android.app.Activity
import android.content.Intent
import android.nfc.NfcAdapter
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import io.github.topiautio.blemeshctl.control.SharedPreferencesControlStore
import io.github.topiautio.blemeshctl.library.LightLibrary
import io.github.topiautio.blemeshctl.library.SharedPreferencesLibraryStorage
import io.github.topiautio.blemeshctl.quick.QuickActionService

/**
 * Headless translucent entry point for `blemeshctl://` URIs from NFC tags or launcher shortcuts.
 */
class ExternalCommandActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
        finish()
    }

    private fun handleIntent(incoming: Intent?) {
        val uriString = incoming?.dataString ?: return
        val action = incoming.action
        if (action != Intent.ACTION_VIEW && action != NfcAdapter.ACTION_NDEF_DISCOVERED) return

        val store = ExternalCommandStore.create(this)
        val library = LightLibrary(SharedPreferencesLibraryStorage(this))
        val lastLight = SharedPreferencesControlStore(this).lastLight()?.address
        when (val parsed = ExternalIntentParser.parseUri(uriString, store, library, lastLight)) {
            is ExternalParseResult.Rejected -> {
                Log.w(TAG, "Rejected external URI (${parsed.reason})")
                Toast.makeText(this, parsed.message, Toast.LENGTH_SHORT).show()
            }
            is ExternalParseResult.Authorized -> {
                val serviceIntent = QuickActionService.externalIntent(this, parsed.action, parsed.description)
                try {
                    startForegroundService(serviceIntent)
                } catch (exception: IllegalStateException) {
                    Log.w(TAG, "Could not start QuickActionService from URI", exception)
                }
            }
        }
    }

    companion object {
        private const val TAG = "ExternalCommandActivity"
    }
}
