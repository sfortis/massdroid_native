package net.asksakis.massdroidv2.domain.player

import net.asksakis.massdroidv2.domain.model.MediaType

/**
 * What next and previous do on an audiobook or a podcast episode when they come from an external
 * control: headphones, the lock screen, a watch, the widget, Android Auto or the car (#94).
 *
 * [CHAPTER_OR_EPISODE] is the default and keeps the old behavior: an audiobook moves one chapter and
 * a podcast episode moves one queue item. The seek modes move within the item instead. Music and every
 * other media type always move one queue item, whatever the mode.
 */
enum class ExternalSkipMode(val seekSeconds: Double?) {
    CHAPTER_OR_EPISODE(null),
    SEEK_10(10.0),
    SEEK_15(15.0),
    SEEK_30(30.0);

    /**
     * The step of the Now Playing quick-skip buttons on an audiobook or a podcast episode: the
     * seek step of this mode, or [DEFAULT_QUICK_SKIP_SECONDS] in [CHAPTER_OR_EPISODE].
     */
    val quickSkipSeconds: Int get() = seekSeconds?.toInt() ?: DEFAULT_QUICK_SKIP_SECONDS

    companion object {
        val DEFAULT = CHAPTER_OR_EPISODE

        /** The quick-skip step when the mode has none of its own; the buttons used 30 s before #94. */
        const val DEFAULT_QUICK_SKIP_SECONDS = 30

        /** The stored name, or [DEFAULT] for a missing or unknown one. */
        fun fromStored(name: String?): ExternalSkipMode = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/**
 * Whether the item is long spoken audio that listeners move through by seeking: an audiobook or a
 * podcast episode. These get the seek modes of [ExternalSkipMode] and the quick-skip buttons.
 */
fun MediaType?.seeksWithinItem(): Boolean = this == MediaType.AUDIOBOOK || this == MediaType.PODCAST_EPISODE

/**
 * Whether an external next or previous on this item is a seek: the mode has a seek step and the
 * item is an audiobook or a podcast episode.
 */
fun externalSeekModeApplies(mediaType: MediaType?, mode: ExternalSkipMode): Boolean =
    mode.seekSeconds != null && mediaType.seeksWithinItem()

/** What an external next or previous does on the current item. */
sealed interface ExternalSkipAction {
    /** The usual next or previous: the mode does not apply to this item. */
    data object QueueSkip : ExternalSkipAction

    /** Nothing. A forward seek with an unknown duration could pass the end and advance the queue. */
    data object Ignore : ExternalSkipAction

    /** A seek inside the item to [positionSeconds]. */
    data class Seek(val positionSeconds: Double) : ExternalSkipAction
}

/**
 * The action of an external next ([forward]) or previous, counted from [baseSeconds]: the current
 * position, or the target of a seek that has not landed yet.
 *
 * A seek back is floored at 0. A seek forward needs a known duration. The end of the item is then
 * clamped by the seek itself ([clampSeekPosition]), so the seek stays inside the item and the queue
 * does not advance. With an unknown duration (0 or less) a forward press does nothing.
 */
fun externalSkipAction(
    mediaType: MediaType?,
    mode: ExternalSkipMode,
    forward: Boolean,
    baseSeconds: Double,
    durationSeconds: Double,
): ExternalSkipAction {
    val step = mode.seekSeconds
    if (step == null || !mediaType.seeksWithinItem()) return ExternalSkipAction.QueueSkip
    if (!forward) return ExternalSkipAction.Seek((baseSeconds - step).coerceAtLeast(0.0))
    if (durationSeconds <= 0.0) return ExternalSkipAction.Ignore
    return ExternalSkipAction.Seek(baseSeconds + step)
}

/**
 * Clamps a seek to [0, duration - [endMarginSeconds]]. The MA server treats a position at or past
 * the end of a track as the end of the track and advances to the next item, so a seek must stop
 * short of it. With an unknown duration (0 or less) only the floor applies.
 */
fun clampSeekPosition(position: Double, durationSeconds: Double, endMarginSeconds: Double): Double {
    val maxAllowed = if (durationSeconds > 0.0) {
        (durationSeconds - endMarginSeconds).coerceAtLeast(0.0)
    } else {
        position.coerceAtLeast(0.0)
    }
    return position.coerceIn(0.0, maxAllowed)
}
