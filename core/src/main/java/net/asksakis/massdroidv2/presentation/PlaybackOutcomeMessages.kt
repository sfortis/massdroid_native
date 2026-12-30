package net.asksakis.massdroidv2.presentation

import net.asksakis.massdroidv2.domain.player.PlaybackOutcome

/**
 * The message a screen shows for this outcome, or null when it needs none. [what] says what the
 * user asked for and did not get, for example "Couldn't start playback". A play the server has
 * not answered can still start, so it is not reported.
 */
fun PlaybackOutcome.userMessage(
    what: String,
    everythingBlocked: String = "Everything here is by an artist you blocked",
): String? = when (this) {
    PlaybackOutcome.Started, PlaybackOutcome.MaybeStarted -> null
    PlaybackOutcome.EverythingBlocked -> everythingBlocked
    is PlaybackOutcome.Failed -> cause.failureMessage(what)
}
