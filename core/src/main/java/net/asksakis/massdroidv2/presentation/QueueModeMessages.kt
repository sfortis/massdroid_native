package net.asksakis.massdroidv2.presentation

import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.player.QueueModeOutcome

/**
 * The message a player shows for this outcome, or null when it needs none. A refusal names the
 * button and the kind of source that locks it, and nothing more: the kind is the reason.
 */
fun QueueModeOutcome.userMessage(): String? = when (this) {
    QueueModeOutcome.Changed -> null
    is QueueModeOutcome.RefusedByQueue -> {
        val kind = when (source?.mediaType) {
            MediaType.RADIO -> "a radio"
            MediaType.PLAYLIST -> "a smart playlist"
            else -> "this queue"
        }
        "Can't ${mode.label} $kind"
    }
    is QueueModeOutcome.Failed -> cause.failureMessage("Couldn't change ${mode.label}")
}

/** The message for an Autoplay switch the server did not take. */
fun Throwable.autoplayFailureMessage(enabled: Boolean): String =
    failureMessage(if (enabled) "Couldn't turn Autoplay on" else "Couldn't turn Autoplay off")
