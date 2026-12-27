package net.asksakis.massdroidv2.domain.player

import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.playback.OfflinePlayPausePolicy

/** A transport key of a remote, or the button on the screen that does the same. */
enum class TransportKey { PLAY_PAUSE, PLAY, PAUSE, NEXT, PREVIOUS }

/** What a press of a [TransportKey] does. */
sealed interface TransportKeyAction {
    data class Play(val playerId: String) : TransportKeyAction
    data class Pause(val playerId: String) : TransportKeyAction
    data class Next(val playerId: String) : TransportKeyAction
    data class Previous(val playerId: String) : TransportKeyAction

    /** The player the user chose is offline. [playerName] is null when it is no longer listed. */
    data class ChosenOffline(val playerName: String?) : TransportKeyAction

    /** The user chose no player, so there is nothing for the press to act on. */
    data object NoPlayer : TransportKeyAction
}

/**
 * Decides a press of [key] for the [chosen] player (see [chosenPlayer]). Only that player is ever
 * acted on: while it is awaited ([awaitedPlayerId]) or offline, no other speaker starts in its
 * place. [button] is what the play/pause button shows, which decides the direction of a toggle and
 * lets this device's own player be paused while the server is away.
 */
fun transportKeyAction(
    key: TransportKey,
    chosen: Player?,
    awaitedPlayerId: String?,
    button: OfflinePlayPausePolicy.Button,
): TransportKeyAction {
    if (chosen == null) {
        return if (awaitedPlayerId != null) TransportKeyAction.ChosenOffline(null) else TransportKeyAction.NoPlayer
    }
    val id = chosen.playerId
    val pauses = key == TransportKey.PAUSE || (key == TransportKey.PLAY_PAUSE && button.shownPlaying)
    if (pauses && button.pausableOffline) return TransportKeyAction.Pause(id)
    if (!chosen.available) return TransportKeyAction.ChosenOffline(chosen.displayName)
    return when (key) {
        TransportKey.PLAY_PAUSE, TransportKey.PLAY, TransportKey.PAUSE ->
            if (pauses) TransportKeyAction.Pause(id) else TransportKeyAction.Play(id)
        TransportKey.NEXT -> TransportKeyAction.Next(id)
        TransportKey.PREVIOUS -> TransportKeyAction.Previous(id)
    }
}
