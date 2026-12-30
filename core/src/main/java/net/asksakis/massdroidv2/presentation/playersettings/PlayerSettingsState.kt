package net.asksakis.massdroidv2.presentation.playersettings

import net.asksakis.massdroidv2.data.repository.DynamicQueueSource
import net.asksakis.massdroidv2.domain.model.CrossfadeMode
import net.asksakis.massdroidv2.domain.model.FormatOption
import net.asksakis.massdroidv2.domain.model.PlayerConfig
import net.asksakis.massdroidv2.domain.model.QueueSettings
import net.asksakis.massdroidv2.domain.model.SendspinAudioFormat

/** One choice of a player's config, with the exact key it is saved under. */
data class PlayerChoice(val key: String, val value: String, val options: List<FormatOption>)

/**
 * The settings of one player, as the settings dialog shows them.
 *
 * A null setting is one that the server does not offer for this player, and the dialog leaves it
 * out. [name] and the settings up to [outputChannels] wait for Save; everything else is sent as
 * soon as it changes.
 */
data class PlayerSettingsState(
    val name: String,
    val loading: Boolean = true,
    /** This phone's own Sendspin player. */
    val isLocalPlayer: Boolean = false,
    /** Before MA 2.10, which moved crossfade and volume normalization to the queue. */
    val crossfadeMode: CrossfadeMode? = null,
    val volumeNormalization: Boolean? = null,
    val sendspinFormat: PlayerChoice? = null,
    val outputCodec: PlayerChoice? = null,
    val outputChannels: PlayerChoice? = null,
    val staticDelayMs: Int? = null,
    val syncDelayMs: Int? = null,
    /** What Reset returns the sync delay to. */
    val syncDelayDefaultMs: Int = 0,
    /** From MA 2.10; null before it, and for an account that may not read queue settings. */
    val queue: QueueSettings? = null,
) {
    internal fun with(config: PlayerConfig, isSendspinPlayer: Boolean): PlayerSettingsState = copy(
        name = config.name.ifBlank { name },
        crossfadeMode = config.crossfadeMode,
        volumeNormalization = config.volumeNormalization,
        sendspinFormat = choice(
            config.sendspinFormatKey,
            config.sendspinFormat ?: SendspinAudioFormat.SERVER_AUTOMATIC,
            config.sendspinFormatOptions,
        ),
        outputCodec = choice(KEY_OUTPUT_CODEC, config.outputCodec, config.outputCodecOptions)
            .takeUnless { isSendspinPlayer },
        outputChannels = choice(config.outputChannelsKey, config.outputChannels, config.outputChannelsOptions),
        // This phone tunes its own output on the device, so the server delays are not offered.
        staticDelayMs = config.sendspinStaticDelayMs.takeUnless { isLocalPlayer },
        syncDelayMs = config.sendspinSyncDelayKey
            ?.let { config.sendspinSyncDelayMs ?: 0 }
            .takeUnless { isLocalPlayer },
        syncDelayDefaultMs = config.sendspinSyncDelayDefault ?: 0,
    )

    /**
     * The player config entries that differ from [loaded], by the key they are saved under.
     * Only these are sent: the server reloads the player on some of them, and writing any of
     * them needs an admin account.
     */
    internal fun configChangesSince(loaded: PlayerSettingsState): Map<String, Any> = buildMap {
        if (crossfadeMode != null && crossfadeMode != loaded.crossfadeMode) {
            put(KEY_CROSSFADE_MODE, crossfadeMode.apiValue)
        }
        if (volumeNormalization != null && volumeNormalization != loaded.volumeNormalization) {
            put(KEY_VOLUME_NORMALIZATION, volumeNormalization)
        }
        putChange(sendspinFormat, loaded.sendspinFormat)
        putChange(outputCodec, loaded.outputCodec)
        putChange(outputChannels, loaded.outputChannels)
    }

    private fun MutableMap<String, Any>.putChange(now: PlayerChoice?, before: PlayerChoice?) {
        if (now != null && now.value != before?.value) put(now.key, now.value)
    }

    private fun choice(key: String?, value: String?, options: List<FormatOption>): PlayerChoice? {
        val shown = value ?: options.firstOrNull()?.value
        if (key == null || shown == null || options.isEmpty()) return null
        return PlayerChoice(key, shown, options)
    }

    private companion object {
        const val KEY_CROSSFADE_MODE = "smart_fades_mode"
        const val KEY_VOLUME_NORMALIZATION = "volume_normalization"
        const val KEY_OUTPUT_CODEC = "output_codec"
    }
}

/** The on and off switches of a queue, which are queue state and not settings. */
data class QueueSwitches(
    val autoplayOn: Boolean = false,
    /** Null while it is not known, and on a server before MA 2.10. */
    val crossfadeOn: Boolean? = null,
    /** Set while the queue is dynamic: the server refills it whatever Autoplay says. */
    val dynamicSource: DynamicQueueSource? = null,
)
