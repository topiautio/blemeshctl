package io.github.topiautio.blemeshctl.intent

import android.content.Context
import io.github.topiautio.blemeshctl.library.LibraryStorage
import io.github.topiautio.blemeshctl.library.SharedPreferencesLibraryStorage
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/**
 * Opt-in state and shared secret token for external Tasker broadcasts and NFC/URI commands.
 *
 * External control is disabled by default so unsolicited broadcasts or URIs cannot toggle lights
 * unless the user turns it on and provides the generated token. Kept strictly separate from BLE
 * mesh credentials, which are never exposed or accepted via intents.
 */
class ExternalCommandStore(
    private val storage: LibraryStorage,
    private val random: SecureRandom = SecureRandom(),
) {
    val enabled: Boolean
        get() = storage.load()[KEY_ENABLED] == "true"

    val token: String?
        get() = storage.load()[KEY_TOKEN]?.takeIf { it.isNotBlank() }

    /** Enable or disable external commands, generating a token automatically when first enabled. */
    fun setEnabled(value: Boolean) {
        val entries = storage.load().toMutableMap()
        entries[KEY_ENABLED] = value.toString()
        if (value && entries[KEY_TOKEN].isNullOrBlank()) {
            entries[KEY_TOKEN] = generateToken()
        }
        storage.save(entries)
    }

    /** Replace the active secret token so previously distributed scripts or NFC tags stop working. */
    fun regenerateToken(): String {
        val next = generateToken()
        val entries = storage.load().toMutableMap()
        entries[KEY_TOKEN] = next
        storage.save(entries)
        return next
    }

    /** Constant-time token verification to avoid timing leaks on exported receivers. */
    fun isTokenValid(candidate: String?): Boolean {
        val expected = token ?: return false
        val actual = candidate?.takeIf { it.isNotEmpty() } ?: return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            actual.toByteArray(Charsets.UTF_8),
        )
    }

    private fun generateToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        return bytes.joinToString("") { byte ->
            (byte.toInt() and 0xFF).toString(16).padStart(2, '0').lowercase(Locale.ROOT)
        }
    }

    companion object {
        private const val PREFS_NAME = "blemeshctl_intents"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_TOKEN = "token"
        private const val TOKEN_BYTES = 16

        fun create(context: Context): ExternalCommandStore =
            ExternalCommandStore(SharedPreferencesLibraryStorage(context, PREFS_NAME))
    }
}
