package net.asksakis.massdroidv2.data.repository

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import net.asksakis.massdroidv2.domain.model.AutoplayConfig
import net.asksakis.massdroidv2.domain.model.QueueChoice
import net.asksakis.massdroidv2.domain.model.QueueConfigOption
import net.asksakis.massdroidv2.domain.model.QueueSettings

/**
 * Turns the `values` block of `config/player_queues/get` into a [QueueSettings].
 *
 * Separate from the repository and free of any client so the parsing rules can be
 * tested against real server payloads. Three of them are easy to get wrong:
 *
 * An entry carries both `value` (what is set) and `default_value` (what applies while
 * nothing is set), and a queue that has never been configured sends `value: null` with
 * `default_value: "global"`. Reading only `value` would show no selection at all.
 *
 * The playlist entry declares its own dependency (`depends_on: "autoplay_mode"`,
 * `depends_on_value: "playlist"`) instead of the app assuming which mode needs it.
 *
 * Options may be objects or bare strings, and an option can be disabled with a reason.
 */
object QueueConfigParser {

    /**
     * Read every queue setting the app knows about. Entries the server does not send are
     * left null rather than defaulted, so a control can hide instead of claiming a value.
     */
    fun parse(values: JsonObject?): QueueSettings = QueueSettings(
        autoplay = parseAutoplay(values),
        crossfadeMode = parseChoice(values, QueueChoice.KEY_CROSSFADE_MODE),
        volumeNormalization = parseChoice(values, QueueChoice.KEY_VOLUME_NORMALIZATION),
        smartShuffle = parseChoice(values, QueueChoice.KEY_SMART_SHUFFLE)
    )

    /** One plain select entry, or null when the server did not send it. */
    fun parseChoice(values: JsonObject?, key: String): QueueChoice? {
        val entry = values?.get(key) as? JsonObject ?: return null
        val value = entry.configValue() ?: return null
        return QueueChoice(key = key, value = value, options = entry.options())
    }

    fun parseAutoplay(values: JsonObject?): AutoplayConfig? {
        val modeEntry = values?.get(AutoplayConfig.KEY_MODE)?.let {
            it as? JsonObject ?: return null
        } ?: return null
        val playlistEntry = values[AutoplayConfig.KEY_PLAYLIST] as? JsonObject

        val mode = modeEntry.configValue() ?: return null
        return AutoplayConfig(
            mode = mode,
            modeOptions = modeEntry.options(),
            playlistUri = playlistEntry?.configValue(),
            playlistOptions = playlistEntry?.options() ?: emptyList(),
            playlistDependsOnMode = playlistEntry?.dependsOnValueOf(AutoplayConfig.KEY_MODE)
        )
    }

    /**
     * The effective server-wide value of [key] in a `config/core/get` payload, which is
     * what a queue set to `global` follows. Entries have the same shape as a queue's, so
     * the same "set value, else default" rule applies.
     */
    fun coreValue(values: JsonObject?, key: String): String? = values?.get(key).configValue()

    /** The value of [key] that makes this entry apply, if it declares that dependency. */
    private fun JsonObject.dependsOnValueOf(key: String): String? =
        configField("depends_on_value")
            ?.takeIf { configField("depends_on") == key }

    /** The options of one config entry, in the order the server gives them. */
    fun entryOptions(entry: JsonObject): List<QueueConfigOption> = entry.options()

    private fun JsonObject.options(): List<QueueConfigOption> =
        (this["options"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { opt ->
            when (opt) {
                is JsonObject -> {
                    val value = opt.configField("value")
                        ?: return@mapNotNull null
                    QueueConfigOption(
                        value = value,
                        title = opt.configField("title") ?: value,
                        disabled = (opt["disabled"] as? JsonPrimitive)?.booleanOrNull ?: false,
                        disabledReason = opt.configField("disabled_reason"),
                        description = opt.configField("description")
                    )
                }
                is JsonPrimitive -> opt.contentOrNull?.let { QueueConfigOption(it, it) }
                else -> null
            }
        } ?: emptyList()
}
