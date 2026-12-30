package net.asksakis.massdroidv2.data.repository

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import net.asksakis.massdroidv2.domain.model.CrossfadeMode
import net.asksakis.massdroidv2.domain.model.FormatOption
import net.asksakis.massdroidv2.domain.model.IntSetting
import net.asksakis.massdroidv2.domain.model.PlayerConfig

/**
 * Turns a `config/players/get` answer into a [PlayerConfig].
 *
 * A player that can output over several protocols carries one copy of some entries per protocol,
 * as `<protocol>||protocol||<entry>`, next to or instead of the bare one. The parser finds the
 * copy that applies and carries its exact key, because that is the key a change is saved under.
 *
 * An entry the server does not send is null, so a control can hide instead of showing a value
 * that is not there. From MA 2.10 crossfade and volume normalization are such entries: they
 * moved to the queue, and [QueueConfigParser] reads them.
 */
object PlayerConfigParser {

    fun parse(config: JsonObject): PlayerConfig {
        val values = config["values"] as? JsonObject ?: JsonObject(emptyMap())

        val formatKey = resolveProtocolConfigKey(values, KEY_SENDSPIN_FORMAT)
        val outputChannelsKey = resolveProtocolConfigKey(values, KEY_OUTPUT_CHANNELS)
        // One output of a player has these at most, so the first key that ends with the name is it.
        val syncDelayKey = values.keys.firstOrNull { it.endsWith(KEY_SYNC_DELAY) }
        val staticDelayKey = values.keys.firstOrNull { it.endsWith(KEY_STATIC_DELAY) }

        fun entry(key: String?): JsonElement? = key?.let { values[it] }

        return PlayerConfig(
            name = config["name"].text() ?: config["default_name"].text().orEmpty(),
            crossfadeMode = values[KEY_CROSSFADE_MODE].configValue()?.let(CrossfadeMode::fromApi),
            volumeNormalization = values[KEY_VOLUME_NORMALIZATION].configValue()?.toBooleanStrictOrNull(),
            sendspinFormat = entry(formatKey).configValue(),
            sendspinFormatOptions = entry(formatKey).choiceOptions(),
            sendspinFormatKey = formatKey,
            outputCodec = values[KEY_OUTPUT_CODEC].configValue(),
            outputCodecOptions = values[KEY_OUTPUT_CODEC].choiceOptions(),
            outputChannels = entry(outputChannelsKey).configValue(),
            outputChannelsOptions = entry(outputChannelsKey).choiceOptions(),
            outputChannelsKey = outputChannelsKey,
            sendspinStaticDelayMs = entry(staticDelayKey).configValue()?.toIntOrNull(),
            sendspinStaticDelayKey = staticDelayKey,
            sendspinSyncDelayKey = syncDelayKey,
            sendspinSyncDelayMs = entry(syncDelayKey).configValue()?.toIntOrNull(),
            sendspinSyncDelayDefault = entry(syncDelayKey).configField("default_value")?.toIntOrNull(),
            sendspinDelayWaitsForPlayback =
                syncDelayKey == null && staticDelayKey == null && hasUnregisteredSendspinOutput(values),
            syncAdjust = syncAdjust(values),
        )
    }

    /**
     * Find the key of a per-protocol config entry among a player's config values.
     *
     * A plain player has the entry under its bare [suffix]. A player that can output over
     * several protocols also has one copy per protocol, as `<protocol>||protocol||<suffix>`.
     * Music Assistant applies the rendering player's own stored value and falls back to the
     * parent's, so a protocol copy that reads differently from the bare one is an override
     * and is the value actually being applied; a copy that reads the same is only inheriting
     * and the bare key stays the one to write. Among several overrides, or when there is no
     * bare key at all, the protocol that matters is the one named by
     * `preferred_output_protocol`, else the first whose `||protocol||enabled` is true, else
     * the first found. Returns null when no entry carries the suffix.
     */
    internal fun resolveProtocolConfigKey(values: JsonObject, suffix: String): String? {
        val wrappedSuffix = "$PROTOCOL_KEY_SEPARATOR$suffix"
        val wrapped = values.keys.filter { it.endsWith(wrappedSuffix) }
        val bare = suffix.takeIf { values.containsKey(it) }
        val candidates = if (bare == null) {
            wrapped
        } else {
            val bareValue = values[bare].configValue()
            wrapped.filter { values[it].configValue() != bareValue }
        }
        if (candidates.isEmpty()) return bare
        fun protocolOf(key: String) = key.removeSuffix(wrappedSuffix)
        val preferred = values["preferred_output_protocol"].configValue()
        return candidates.firstOrNull { protocolOf(it) == preferred }
            ?: candidates.firstOrNull {
                values["${protocolOf(it)}$PROTOCOL_KEY_SEPARATOR$KEY_ENABLED"].configValue() == "true"
            }
            ?: candidates.first()
    }

    /**
     * True when the config lists an enabled Sendspin output that MA has not registered.
     *
     * MA registers a Sendspin output bridged over another protocol (Cast, AirPlay) only while
     * that protocol plays, and only a registered output has its entries in the config, the
     * delay among them. Until then the output shows as its `||protocol||enabled` toggle and,
     * for an experimental output, a warning. A registered output without a delay (an ESPHome
     * client) still lists its other entries, so it does not count.
     */
    private fun hasUnregisteredSendspinOutput(values: JsonObject): Boolean =
        values.entries.any { (key, entry) ->
            val prefix = key.removeSuffix(KEY_ENABLED)
            key.endsWith("$PROTOCOL_KEY_SEPARATOR$KEY_ENABLED") &&
                entry.configField("category") == SENDSPIN_PROTOCOL_CATEGORY &&
                entry.configValue() == "true" &&
                values.none { (other, otherEntry) ->
                    other != key && other.startsWith(prefix) &&
                        otherEntry.configField("type") != CONFIG_ENTRY_TYPE_ALERT
                }
        }

    /**
     * The `sync_adjust` of every output that has one, by output id; the bare entry belongs to
     * the player's native output.
     */
    private fun syncAdjust(values: JsonObject): Map<String, IntSetting> {
        val wrappedSuffix = "$PROTOCOL_KEY_SEPARATOR$KEY_SYNC_ADJUST"
        return values.entries.mapNotNull { (key, entry) ->
            val outputId = when {
                key == KEY_SYNC_ADJUST -> NATIVE_OUTPUT_ID
                key.endsWith(wrappedSuffix) -> key.removeSuffix(wrappedSuffix)
                else -> return@mapNotNull null
            }
            outputId to IntSetting(key, entry.configValue()?.toIntOrNull() ?: 0)
        }.toMap()
    }

    /**
     * The options of a choice entry. MA sends them as objects with `value` and `title`, older
     * entries as bare strings; a missing title falls back to the value in upper case, which is
     * how the codec names read (flac -> FLAC).
     */
    private fun JsonElement?.choiceOptions(): List<FormatOption> =
        ((this as? JsonObject)?.get("options") as? JsonArray).orEmpty().mapNotNull { option ->
            val value = if (option is JsonObject) option.configField("value") else option.text()
            value?.let { FormatOption(option.configField("title") ?: it.uppercase(), it) }
        }

    /** The bare text of a primitive, null for anything else. */
    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull

    /** Joins an output's player id to an entry name in the config of a player with several outputs. */
    private const val PROTOCOL_KEY_SEPARATOR = "||protocol||"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_CROSSFADE_MODE = "smart_fades_mode"
    private const val KEY_VOLUME_NORMALIZATION = "volume_normalization"
    private const val KEY_SENDSPIN_FORMAT = "preferred_sendspin_format"
    private const val KEY_OUTPUT_CODEC = "output_codec"
    private const val KEY_OUTPUT_CHANNELS = "output_channels"
    private const val KEY_SYNC_DELAY = "sendspin_sync_delay"
    private const val KEY_STATIC_DELAY = "sendspin_static_delay"
    private const val KEY_SYNC_ADJUST = "sync_adjust"
    private const val NATIVE_OUTPUT_ID = "native"
    private const val SENDSPIN_PROTOCOL_CATEGORY = "protocol_sendspin"
    private const val CONFIG_ENTRY_TYPE_ALERT = "alert"
}
