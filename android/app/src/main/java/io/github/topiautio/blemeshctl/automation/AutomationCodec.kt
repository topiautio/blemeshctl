package io.github.topiautio.blemeshctl.automation

import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.library.LightNames
import io.github.topiautio.blemeshctl.timer.LightAction
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.DayOfWeek
import java.util.Locale

/**
 * Plain-text form of the automation list, one automation per line after a version header.
 *
 * A line is `key=value` pairs joined by `;`, with URL-encoded values, so a group or scene name
 * cannot break it. A line that does not decode is skipped, so one bad entry cannot hide the rest.
 */
object AutomationCodec {
    private const val HEADER = "blemeshctl-automations 1"

    fun encode(automations: List<Automation>): String = buildString {
        append(HEADER).append('\n')
        for (automation in automations) append(line(automation)).append('\n')
    }

    fun decode(text: String?): List<Automation> {
        val lines = text?.lines() ?: return emptyList()
        if (lines.firstOrNull()?.trim() != HEADER) return emptyList()
        return lines.drop(1).filter { it.isNotBlank() }.mapNotNull { line ->
            try {
                automation(fields(line))
            } catch (exception: IllegalArgumentException) {
                null
            }
        }
    }

    private fun line(automation: Automation): String {
        val fields = LinkedHashMap<String, String>()
        fields["id"] = automation.id
        when (val target = automation.target) {
            is ControlTarget.Light -> fields["light"] = target.address.uppercase(Locale.ROOT)
            is ControlTarget.Group -> fields["group"] = target.name
        }
        fields["time"] = String.format(Locale.ROOT, "%02d:%02d", automation.hour, automation.minute)
        fields["days"] = automation.days.sorted().joinToString(",") { it.value.toString() }
        fields["enabled"] = if (automation.enabled) "1" else "0"
        automation.nextMillis?.let { fields["next"] = it.toString() }
        automation.lastMillis?.let { fields["last"] = it.toString() }
        when (val action = automation.action) {
            LightAction.On -> fields["action"] = "on"
            LightAction.Off -> fields["action"] = "off"
            is LightAction.Colour -> {
                fields["action"] = "colour"
                fields["rgb"] = hex(action.rgb)
                fields["level"] = action.brightness.toString()
            }
            is LightAction.White -> {
                fields["action"] = "white"
                fields["level"] = action.brightness.toString()
            }
            is LightAction.Scene -> {
                fields["action"] = "scene"
                fields["scene"] = action.name
            }
            is LightAction.Fade -> {
                fields["action"] = "fade"
                action.rgb?.let { fields["rgb"] = hex(it) }
                fields["from"] = action.from.toString()
                action.to?.let { fields["to"] = it.toString() }
                fields["over"] = action.overSeconds.toString()
            }
            is LightAction.Sunrise -> {
                fields["action"] = "sunrise"
                fields["over"] = action.overSeconds.toString()
            }
        }
        return fields.entries.joinToString(";") { (key, value) -> key + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8.name()) }
    }

    private fun fields(line: String): Map<String, String> = line.trim().split(';').associate { pair ->
        val split = pair.indexOf('=')
        require(split > 0) { "not a key=value pair" }
        pair.substring(0, split) to URLDecoder.decode(pair.substring(split + 1), StandardCharsets.UTF_8.name())
    }

    private fun automation(fields: Map<String, String>): Automation {
        fun text(key: String): String = requireNotNull(fields[key]) { "$key missing" }
        fun number(key: String): Int = requireNotNull(text(key).toIntOrNull()) { "$key is not a number" }
        fun optionalNumber(key: String): Int? = fields[key]?.let { requireNotNull(it.toIntOrNull()) { "$key is not a number" } }
        fun millis(key: String): Long? = fields[key]?.let { requireNotNull(it.toLongOrNull()) { "$key is not a time" } }

        val light = fields["light"]
        val group = fields["group"]
        val target = when {
            light != null && LightNames.isAddress(light) -> ControlTarget.Light(light.uppercase(Locale.ROOT))
            group != null && group.isNotBlank() -> ControlTarget.Group(group)
            else -> throw IllegalArgumentException("no target")
        }
        val time = requireNotNull(TIME.matchEntire(text("time"))) { "bad time" }
        val days = text("days").split(',').filter { it.isNotEmpty() }.map { value ->
            val number = requireNotNull(value.toIntOrNull()?.takeIf { it in 1..7 }) { "bad day" }
            DayOfWeek.of(number)
        }.toSet()
        val action = when (text("action")) {
            "on" -> LightAction.On
            "off" -> LightAction.Off
            "colour" -> LightAction.Colour(rgb(text("rgb")), number("level"))
            "white" -> LightAction.White(number("level"))
            "scene" -> LightAction.Scene(text("scene"))
            "fade" -> LightAction.Fade(fields["rgb"]?.let(::rgb), number("from"), optionalNumber("to"), number("over"))
            "sunrise" -> LightAction.Sunrise(number("over"))
            else -> throw IllegalArgumentException("unknown action")
        }
        val enabled = text("enabled") == "1"
        return Automation(
            id = text("id").also { require(it.isNotBlank()) { "blank id" } },
            target = target,
            hour = time.groupValues[1].toInt(),
            minute = time.groupValues[2].toInt(),
            days = days,
            action = action,
            enabled = enabled,
            nextMillis = if (enabled) millis("next") else null,
            lastMillis = millis("last"),
        )
    }

    private val TIME = Regex("([0-9]{2}):([0-9]{2})")
    private val RGB = Regex("[0-9a-f]{6}")

    private fun hex(rgb: Int): String = String.format(Locale.ROOT, "%06x", rgb)

    private fun rgb(text: String): Int {
        require(RGB.matches(text)) { "bad colour" }
        return text.toInt(16)
    }
}
