package io.github.topiautio.blemeshctl.timer

import io.github.topiautio.blemeshctl.library.SceneControls
import io.github.topiautio.blemeshctl.library.SceneText
import io.github.topiautio.blemeshctl.script.BleMeshScript
import java.util.Locale

/**
 * What a timer or a time-of-day automation does to its lights, already validated: [LightPrograms]
 * turns every value into a program that parses.
 */
sealed interface LightAction {
    data object On : LightAction

    data object Off : LightAction

    data class Colour(val rgb: Int, val brightness: Int) : LightAction {
        init {
            require(rgb in 0..0xFFFFFF) { "colour out of range" }
            require(brightness in 1..100) { "brightness out of range" }
        }
    }

    data class White(val brightness: Int) : LightAction {
        init {
            require(brightness in 1..100) { "brightness out of range" }
        }
    }

    /** A saved scene, looked up by name when the action runs, so later edits to the scene apply. */
    data class Scene(val name: String) : LightAction {
        init {
            require(name.isNotBlank()) { "scene name is blank" }
        }
    }

    /** A brightness fade; [rgb] null fades the neutral white, and [to] null ends with the light off. */
    data class Fade(val rgb: Int?, val from: Int, val to: Int?, val overSeconds: Int) : LightAction {
        init {
            require(rgb == null || rgb in 0..0xFFFFFF) { "colour out of range" }
            require(from in 1..100) { "brightness out of range" }
            require(to == null || to in 1..100) { "brightness out of range" }
            require(overSeconds.toLong() in TimerDuration.MIN_SECONDS..TimerDuration.MAX_SECONDS) { "fade length out of range" }
        }
    }

    /** A ramp of [overSeconds] that ends at the wake time. */
    data class Sunrise(val overSeconds: Int) : LightAction {
        init {
            require(overSeconds in SunriseProgram.MIN_SECONDS..SunriseProgram.MAX_SECONDS) { "sunrise length out of range" }
        }
    }
}

/** The `.blemesh` programs and list descriptions of [LightAction]s. */
object LightPrograms {
    /**
     * The program for [action]. A scene's program is [sceneScript], which must be given for one; it
     * is checked here because the scene may have changed since it was chosen.
     */
    fun text(action: LightAction, sceneScript: String? = null): String = when (action) {
        LightAction.On -> "on\n"
        LightAction.Off -> "off\n"
        // Like a scene saved from the controls: switch on first, so it also works on a light that is off.
        is LightAction.Colour -> SceneText.fromControls(
            SceneControls.Colour(action.rgb shr 16 and 0xFF, action.rgb shr 8 and 0xFF, action.rgb and 0xFF, action.brightness),
        )
        is LightAction.White -> SceneText.fromControls(SceneControls.White(action.brightness))
        is LightAction.Scene -> {
            val script = requireNotNull(sceneScript) { "the scene's script is missing" }
            BleMeshScript.parse(script, "scene")
            script
        }
        is LightAction.Fade -> FadeProgram.text(action.rgb?.let(::hex), action.rgb == null, action.from, action.to, action.overSeconds)
        is LightAction.Sunrise -> SunriseProgram.text(action.overSeconds)
    }

    /** What [action] does, for [TimerTexts.describe]; a sunrise's [wakeMillis] is when it ends. */
    fun summary(action: LightAction, wakeMillis: Long? = null): TimerSummary = when (action) {
        LightAction.On -> TimerSummary(TimerAction.ON)
        LightAction.Off -> TimerSummary(TimerAction.OFF)
        is LightAction.Colour -> TimerSummary(TimerAction.COLOUR, colourHex = hex(action.rgb), brightness = action.brightness)
        is LightAction.White -> TimerSummary(TimerAction.WHITE, white = true, brightness = action.brightness)
        is LightAction.Scene -> TimerSummary(TimerAction.SCENE, sceneName = action.name)
        is LightAction.Fade -> TimerSummary(
            action = TimerAction.FADE,
            colourHex = action.rgb?.let(::hex),
            white = action.rgb == null,
            from = action.from,
            to = action.to,
            fadeSeconds = action.overSeconds.toLong(),
        )
        is LightAction.Sunrise -> TimerSummary(TimerAction.SUNRISE, fadeSeconds = action.overSeconds.toLong(), wakeMillis = wakeMillis)
    }

    /** Six lowercase hex digits, like the fade program's own label. */
    fun hex(rgb: Int): String = String.format(Locale.ROOT, "%06x", rgb and 0xFFFFFF)
}
