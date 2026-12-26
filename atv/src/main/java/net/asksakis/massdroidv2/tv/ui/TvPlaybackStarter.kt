package net.asksakis.massdroidv2.tv.ui

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.domain.player.PlayTarget
import net.asksakis.massdroidv2.domain.player.chosenPlayer
import net.asksakis.massdroidv2.domain.player.playTarget
import net.asksakis.massdroidv2.domain.repository.EverythingBlockedException
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TvPlaybackStarter"

/**
 * Starts what the user picks on Home, Browse, Artist and Folders, and says why when nothing
 * starts. [TvRoot] shows the [messages], so they appear on every screen.
 */
@Singleton
class TvPlaybackStarter @Inject constructor(
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
    private val settingsRepository: SettingsRepository,
) {
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /** Selects the player to play on and returns its id, or shows a message and returns null. */
    suspend fun selectTarget(): String? {
        val ownPlayerId = settingsRepository.sendspinClientId.first()
        val players = playerRepository.players.value
        val chosen = chosenPlayer(playerRepository.selectedPlayer.value, players, playerRepository.awaitedPlayerId.value)
        return when (val target = playTarget(chosen, players, ownPlayerId)) {
            is PlayTarget.Ready -> target.playerId.also { playerRepository.selectPlayer(it) }
            is PlayTarget.SelectedOffline -> {
                reportOffline(target.playerName)
                null
            }
            PlayTarget.NoneAvailable -> {
                _messages.tryEmit("No player is available")
                null
            }
        }
    }

    /** Tells the user that the player they chose is offline. */
    fun reportOffline(playerName: String) {
        _messages.tryEmit("$playerName is offline. Select another player")
    }

    /** Shows [message] over the current screen. */
    fun report(message: String) {
        _messages.tryEmit(message)
    }

    /** Plays [uri] on the target player, replacing its queue. */
    suspend fun play(uri: String) = start { target -> musicRepository.playMedia(target, uri, option = "replace") }

    /**
     * Plays a track of the album on screen, as the phone does: the album goes on from the track
     * when the server's default for a track starts it now
     * ([MusicRepository.playTappedTrack]).
     */
    suspend fun playAlbumTrack(trackUri: String, albumUri: String) =
        start { target -> musicRepository.playTappedTrack(target, trackUri, albumUri) }

    private suspend fun start(command: suspend (target: String) -> Unit) {
        val target = selectTarget() ?: return
        try {
            // The filter of an earlier Smart Mix or radio must not apply to what the user picked.
            playerRepository.setQueueFilterMode(target, PlayerRepository.QueueFilterMode.NORMAL)
            command(target)
        } catch (e: CancellationException) {
            throw e
        } catch (_: EverythingBlockedException) {
            _messages.tryEmit("Everything here is by an artist you blocked")
        } catch (e: Exception) {
            Log.w(TAG, "play failed: ${e.message}")
            // A play the server is still resolving can start after the timeout.
            if (!(e is MaApiException && e.isTimeout)) _messages.tryEmit("Couldn't play that")
        }
    }
}
