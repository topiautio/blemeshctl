package io.github.topiautio.blemeshctl.quick

import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.QuickOutcome
import io.github.topiautio.blemeshctl.library.LibraryStorage
import java.util.Locale

/** Which button of a tile or widget was pressed. */
enum class QuickKind { TOGGLE, ON, OFF, SCENE }

/** What a widget controls: a light or group, and optionally a scene for its third button. */
data class WidgetConfig(val target: ControlTarget, val scene: String?)

/**
 * How a tile's or widget's last action ended, as shown on it later.
 *
 * [reportedOn] is what the light reported after a toggle (null when not asked or no answer).
 * Nothing else here says what a light shows.
 */
data class QuickRecord(
    val kind: QuickKind,
    val outcome: QuickOutcome,
    val atMillis: Long,
    val reportedOn: Boolean?,
    val detail: String?,
)

/**
 * The tile's light, each widget's configuration, and the last result of each, in app-private
 * storage. Mesh credentials are never stored here. A source is `tile` or `widget:ID`.
 */
class QuickStore(private val storage: LibraryStorage) {
    private val entries = storage.load().toMutableMap()

    /** The light the tile toggles, or null to use the last light the app used. */
    var tileAddress: String?
        get() = entries[KEY_TILE]
        set(value) = put(KEY_TILE, value?.uppercase(Locale.ROOT))

    fun widget(id: Int): WidgetConfig? {
        val target = decodeTarget(entries[widgetKey(id)] ?: return null) ?: return null
        return WidgetConfig(target, entries[widgetSceneKey(id)])
    }

    fun saveWidget(id: Int, config: WidgetConfig) {
        entries[widgetKey(id)] = encodeTarget(config.target)
        if (config.scene == null) entries -= widgetSceneKey(id) else entries[widgetSceneKey(id)] = config.scene
        storage.save(entries)
    }

    fun removeWidget(id: Int) {
        entries -= widgetKey(id)
        entries -= widgetSceneKey(id)
        entries -= resultKey(widgetSource(id))
        storage.save(entries)
    }

    fun result(source: String): QuickRecord? = entries[resultKey(source)]?.let(::decodeRecord)

    fun saveResult(source: String, record: QuickRecord) = put(resultKey(source), encodeRecord(record))

    private fun put(key: String, value: String?) {
        if (value == null) entries -= key else entries[key] = value
        storage.save(entries)
    }

    companion object {
        const val TILE_SOURCE = "tile"
        private const val KEY_TILE = "tile.address"
        private const val SEPARATOR = '|'

        fun widgetSource(id: Int): String = "widget:$id"

        /** The widget id in a `widget:ID` source, or null for the tile. */
        fun widgetId(source: String): Int? = source.removePrefix("widget:").takeIf { it != source }?.toIntOrNull()

        private fun widgetKey(id: Int) = "widget.$id.target"

        private fun widgetSceneKey(id: Int) = "widget.$id.scene"

        private fun resultKey(source: String) = "result.$source"

        fun encodeTarget(target: ControlTarget): String = when (target) {
            is ControlTarget.Light -> "light:" + target.address.uppercase(Locale.ROOT)
            is ControlTarget.Group -> "group:" + target.name
        }

        fun decodeTarget(value: String): ControlTarget? = when {
            value.startsWith("light:") -> ControlTarget.Light(value.removePrefix("light:"))
            value.startsWith("group:") -> ControlTarget.Group(value.removePrefix("group:"))
            else -> null
        }

        fun encodeRecord(record: QuickRecord): String = listOf(
            record.kind.name,
            record.outcome.name,
            record.atMillis.toString(),
            when (record.reportedOn) {
                true -> "1"
                false -> "0"
                null -> "-"
            },
            record.detail.orEmpty(),
        ).joinToString(SEPARATOR.toString())

        /** Null for anything this version cannot read, so an old format never breaks a tile. */
        fun decodeRecord(value: String): QuickRecord? {
            val parts = value.split(SEPARATOR, limit = 5)
            if (parts.size != 5) return null
            return QuickRecord(
                kind = QuickKind.entries.firstOrNull { it.name == parts[0] } ?: return null,
                outcome = QuickOutcome.entries.firstOrNull { it.name == parts[1] } ?: return null,
                atMillis = parts[2].toLongOrNull() ?: return null,
                reportedOn = when (parts[3]) {
                    "1" -> true
                    "0" -> false
                    else -> null
                },
                detail = parts[4].ifEmpty { null },
            )
        }
    }
}
