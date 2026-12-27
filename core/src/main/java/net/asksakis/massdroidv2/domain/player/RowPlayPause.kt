package net.asksakis.massdroidv2.domain.player

import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.model.Player

/** What the play/pause button on a player's row in a players list does. */
enum class RowPlayPause { PLAY, PAUSE, NONE }

/**
 * The button for [player], decided from its own state, because the row need not be the selected
 * player. [RowPlayPause.NONE] means no button: the player is offline, or it is idle with nothing
 * loaded, where Music Assistant answers a play with an error.
 */
fun rowPlayPause(player: Player): RowPlayPause = when {
    !player.available -> RowPlayPause.NONE
    player.state == PlaybackState.PLAYING -> RowPlayPause.PAUSE
    player.state == PlaybackState.PAUSED -> RowPlayPause.PLAY
    player.currentMedia?.title.isNullOrBlank() -> RowPlayPause.NONE
    else -> RowPlayPause.PLAY
}
