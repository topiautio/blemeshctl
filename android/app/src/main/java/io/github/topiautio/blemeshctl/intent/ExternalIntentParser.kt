package io.github.topiautio.blemeshctl.intent

import android.content.Intent
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.QuickAction
import io.github.topiautio.blemeshctl.library.LightLibrary
import io.github.topiautio.blemeshctl.library.LightNames
import io.github.topiautio.blemeshctl.protocol.Rgb
import io.github.topiautio.blemeshctl.protocol.TelinkProtocol
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Why an incoming Tasker broadcast or NFC/URI request was refused before touching a light. */
enum class RejectReason {
    DISABLED,
    INVALID_TOKEN,
    UNKNOWN_ACTION,
    MISSING_TARGET,
    UNKNOWN_TARGET,
    GROUP_TOGGLE_UNSUPPORTED,
    INVALID_PARAMETERS,
}

sealed interface ExternalParseResult {
    data class Authorized(val action: QuickAction, val description: String) : ExternalParseResult

    data class Rejected(val reason: RejectReason, val message: String) : ExternalParseResult
}

/**
 * Validates and translates Tasker broadcasts and `blemeshctl://` URIs into [QuickAction]s.
 *
 * Opt-in and secret token checks always run before resolving targets or parameters so callers
 * without a valid token cannot probe configured aliases, groups, or scenes. Mesh credentials
 * are never accepted or read from external intents.
 */
object ExternalIntentParser {
    const val SCHEME = "blemeshctl"

    const val ACTION_TURN_ON = "io.github.topiautio.blemeshctl.action.TURN_ON"
    const val ACTION_TURN_OFF = "io.github.topiautio.blemeshctl.action.TURN_OFF"
    const val ACTION_TOGGLE = "io.github.topiautio.blemeshctl.action.TOGGLE"
    const val ACTION_SET_COLOR = "io.github.topiautio.blemeshctl.action.SET_COLOR"
    const val ACTION_SET_WHITE = "io.github.topiautio.blemeshctl.action.SET_WHITE"
    const val ACTION_APPLY_SCENE = "io.github.topiautio.blemeshctl.action.APPLY_SCENE"

    const val EXTRA_TARGET = "target"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_COLOR = "color"
    const val EXTRA_BRIGHTNESS = "brightness"
    const val EXTRA_SCENE = "scene"

    val NAMED_COLORS: Map<String, Rgb> = mapOf(
        "red" to Rgb(255, 0, 0),
        "green" to Rgb(0, 255, 0),
        "blue" to Rgb(0, 0, 255),
        "yellow" to Rgb(255, 255, 0),
        "orange" to Rgb(255, 136, 0),
        "cyan" to Rgb(0, 255, 255),
        "magenta" to Rgb(255, 0, 255),
        "purple" to Rgb(128, 0, 255),
        "pink" to Rgb(255, 105, 180),
        "white" to Rgb(255, 255, 255),
    )

    private val BROADCAST_TO_COMMAND = mapOf(
        ACTION_TURN_ON to "on",
        ACTION_TURN_OFF to "off",
        ACTION_TOGGLE to "toggle",
        ACTION_SET_COLOR to "color",
        ACTION_SET_WHITE to "white",
        ACTION_APPLY_SCENE to "scene",
    )

    fun parseBroadcast(
        intent: Intent,
        store: ExternalCommandStore,
        library: LightLibrary,
        lastLightAddress: String?,
    ): ExternalParseResult {
        val commandName = intent.action?.let(BROADCAST_TO_COMMAND::get)
        val brightnessRaw = extractBrightnessString(intent)
        return parseRequest(
            commandName = commandName,
            target = intent.getStringExtra(EXTRA_TARGET),
            token = intent.getStringExtra(EXTRA_TOKEN),
            color = intent.getStringExtra(EXTRA_COLOR),
            brightness = brightnessRaw,
            scene = intent.getStringExtra(EXTRA_SCENE),
            store = store,
            library = library,
            lastLightAddress = lastLightAddress,
        )
    }

    fun parseUri(
        uriString: String?,
        store: ExternalCommandStore,
        library: LightLibrary,
        lastLightAddress: String?,
    ): ExternalParseResult {
        val parsed = uriString?.trim()?.takeIf { it.isNotEmpty() }?.let {
            runCatching { URI.create(it) }.getOrNull()
        } ?: return rejectUnauthorizedOrInvalid(store, token = null, RejectReason.UNKNOWN_ACTION, "Virheellinen komento-URI.")
        if (!SCHEME.equals(parsed.scheme, ignoreCase = true)) {
            return rejectUnauthorizedOrInvalid(store, token = null, RejectReason.UNKNOWN_ACTION, "Tuntematon URI-malli.")
        }
        val query = parseQuery(parsed.rawQuery)
        val commandName = (parsed.host ?: parsed.authority)
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
        return parseRequest(
            commandName = commandName,
            target = query[EXTRA_TARGET],
            token = query[EXTRA_TOKEN],
            color = query[EXTRA_COLOR],
            brightness = query[EXTRA_BRIGHTNESS],
            scene = query[EXTRA_SCENE],
            store = store,
            library = library,
            lastLightAddress = lastLightAddress,
        )
    }

    /**
     * Pure JVM entry point shared by broadcast/URI adapters and unit tests.
     *
     * [brightness] is `null` when omitted (defaulting to 100); a present blank or non-numeric string
     * fails parameter validation instead of silently falling back.
     */
    fun parseRequest(
        commandName: String?,
        target: String?,
        token: String?,
        color: String?,
        brightness: String?,
        scene: String?,
        store: ExternalCommandStore,
        library: LightLibrary,
        lastLightAddress: String?,
    ): ExternalParseResult {
        if (!store.enabled) {
            return ExternalParseResult.Rejected(
                RejectReason.DISABLED,
                "Ulkoiset komennot eivät ole käytössä Asetuksissa.",
            )
        }
        if (!store.isTokenValid(token)) {
            return ExternalParseResult.Rejected(
                RejectReason.INVALID_TOKEN,
                "Virheellinen tai puuttuva tunniste.",
            )
        }
        val normalizedCommand = commandName?.trim()?.lowercase(Locale.ROOT)
        if (normalizedCommand == null || normalizedCommand !in SUPPORTED_COMMANDS) {
            return ExternalParseResult.Rejected(
                RejectReason.UNKNOWN_ACTION,
                "Tuntematon ulkoinen komento.",
            )
        }

        val resolvedTarget = resolveTarget(target, library, lastLightAddress)
            ?: return if (target.isNullOrBlank()) {
                ExternalParseResult.Rejected(
                    RejectReason.MISSING_TARGET,
                    "Kohde puuttuu eikä viimeksi käytettyä valoa ole.",
                )
            } else {
                ExternalParseResult.Rejected(
                    RejectReason.UNKNOWN_TARGET,
                    "Kohdetta '${target.trim()}' ei löydy.",
                )
            }

        return when (normalizedCommand) {
            "on" -> ExternalParseResult.Authorized(QuickAction.Power(resolvedTarget, on = true), "Päälle")
            "off" -> ExternalParseResult.Authorized(QuickAction.Power(resolvedTarget, on = false), "Pois")
            "toggle" -> {
                if (resolvedTarget !is ControlTarget.Light) {
                    ExternalParseResult.Rejected(
                        RejectReason.GROUP_TOGGLE_UNSUPPORTED,
                        "Ryhmän tilaa ei voi vaihtaa automaattisesti; käytä päälle- tai pois-komentoa.",
                    )
                } else {
                    ExternalParseResult.Authorized(QuickAction.Toggle(resolvedTarget), "Vaihda")
                }
            }
            "color" -> parseColorAction(resolvedTarget, color, brightness)
            "white" -> parseWhiteAction(resolvedTarget, brightness)
            "scene" -> parseSceneAction(resolvedTarget, scene, library)
            else -> ExternalParseResult.Rejected(RejectReason.UNKNOWN_ACTION, "Tuntematon ulkoinen komento.")
        }
    }

    private fun rejectUnauthorizedOrInvalid(
        store: ExternalCommandStore,
        token: String?,
        fallbackReason: RejectReason,
        fallbackMessage: String,
    ): ExternalParseResult {
        if (!store.enabled) {
            return ExternalParseResult.Rejected(RejectReason.DISABLED, "Ulkoiset komennot eivät ole käytössä Asetuksissa.")
        }
        if (!store.isTokenValid(token)) {
            return ExternalParseResult.Rejected(RejectReason.INVALID_TOKEN, "Virheellinen tai puuttuva tunniste.")
        }
        return ExternalParseResult.Rejected(fallbackReason, fallbackMessage)
    }

    private fun parseColorAction(
        target: ControlTarget,
        color: String?,
        brightnessRaw: String?,
    ): ExternalParseResult {
        val colorText = color?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ExternalParseResult.Rejected(RejectReason.INVALID_PARAMETERS, "Väri puuttuu.")
        val rgb = NAMED_COLORS[colorText.lowercase(Locale.ROOT)]
            ?: runCatching { TelinkProtocol.parseRgb(colorText) }.getOrNull()
            ?: return ExternalParseResult.Rejected(RejectReason.INVALID_PARAMETERS, "Virheellinen väri: '$colorText'.")
        val brightness = parseBrightness(brightnessRaw)
            ?: return ExternalParseResult.Rejected(RejectReason.INVALID_PARAMETERS, "Kirkkauden on oltava 1–100.")
        val hex = String.format(Locale.ROOT, "%02x%02x%02x", rgb.red, rgb.green, rgb.blue)
        return ExternalParseResult.Authorized(
            QuickAction.Colour(target, rgb.red, rgb.green, rgb.blue, brightness),
            "Väri #$hex ($brightness %)",
        )
    }

    private fun parseWhiteAction(target: ControlTarget, brightnessRaw: String?): ExternalParseResult {
        val brightness = parseBrightness(brightnessRaw)
            ?: return ExternalParseResult.Rejected(RejectReason.INVALID_PARAMETERS, "Kirkkauden on oltava 1–100.")
        return ExternalParseResult.Authorized(
            QuickAction.White(target, brightness),
            "Valkoinen (LED) ($brightness %)",
        )
    }

    private fun parseSceneAction(
        target: ControlTarget,
        scene: String?,
        library: LightLibrary,
    ): ExternalParseResult {
        val requested = scene?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ExternalParseResult.Rejected(RejectReason.INVALID_PARAMETERS, "Kohtauksen nimi puuttuu.")
        val saved = library.scene(requested)
            ?: return ExternalParseResult.Rejected(
                RejectReason.INVALID_PARAMETERS,
                "Kohtausta '$requested' ei löydy.",
            )
        return ExternalParseResult.Authorized(
            QuickAction.ApplyScene(target, saved.name),
            "Kohtaus '${saved.name}'",
        )
    }

    private fun parseBrightness(raw: String?): Int? {
        if (raw == null) return 100
        val parsed = raw.trim().toIntOrNull() ?: return null
        return parsed.takeIf { it in 1..100 }
    }

    private fun resolveTarget(
        target: String?,
        library: LightLibrary,
        lastLightAddress: String?,
    ): ControlTarget? {
        if (target.isNullOrBlank()) {
            val fallback = lastLightAddress?.takeIf { LightNames.isAddress(it) } ?: return null
            return ControlTarget.Light(LightNames.normalizeAddress(fallback))
        }
        val trimmed = target.trim()
        if (LightNames.isAddress(trimmed)) {
            return ControlTarget.Light(LightNames.normalizeAddress(trimmed))
        }
        library.lights.firstOrNull { LightNames.sameName(it.alias, trimmed) }?.let {
            return ControlTarget.Light(it.address)
        }
        library.group(trimmed)?.let {
            return ControlTarget.Group(it.name)
        }
        return null
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val key = decodeQueryComponent(if (idx >= 0) pair.substring(0, idx) else pair)
            val value = if (idx >= 0) decodeQueryComponent(pair.substring(idx + 1)) else ""
            if (key.isNotEmpty() && key !in result) result[key] = value
        }
        return result
    }

    private fun decodeQueryComponent(text: String): String =
        runCatching { URLDecoder.decode(text, StandardCharsets.UTF_8.name()) }.getOrDefault(text)

    @Suppress("DEPRECATION")
    private fun extractBrightnessString(intent: Intent): String? {
        val extras = intent.extras ?: return null
        if (!extras.containsKey(EXTRA_BRIGHTNESS)) return null
        return when (val value = extras.get(EXTRA_BRIGHTNESS)) {
            null -> ""
            is Number -> value.toInt().toString()
            else -> value.toString()
        }
    }

    private val SUPPORTED_COMMANDS = setOf("on", "off", "toggle", "color", "white", "scene")
}
