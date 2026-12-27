package net.asksakis.massdroidv2.tv.ui

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import net.asksakis.massdroidv2.data.sendspin.SendspinManager
import net.asksakis.massdroidv2.data.sendspin.SyncState
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.player.TransportKey
import net.asksakis.massdroidv2.domain.player.TransportKeyAction
import net.asksakis.massdroidv2.domain.player.chosenPlayer
import net.asksakis.massdroidv2.domain.player.transportKeyAction
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.playback.OfflinePlayPausePolicy
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TvTransport"

/**
 * Play, pause, next and previous for the player the user chose. The remote's transport keys and
 * the buttons on the mini player bar both come here, so a key does what the button does, and a
 * press that does nothing says why.
 */
@Singleton
class TvTransport @Inject constructor(
    private val playerRepository: PlayerRepository,
    private val playbackStarter: TvPlaybackStarter,
    settingsRepository: SettingsRepository,
    wsClient: MaWebSocketClient,
    sendspinManager: SendspinManager,
) {
    /**
     * The play/pause button of the selected player. With MA down and this TV's own player selected
     * it follows the local output, which the last state MA reported does not; see
     * [OfflinePlayPausePolicy].
     */
    val playPauseButton: Flow<OfflinePlayPausePolicy.Button> = combine(
        wsClient.connectionState,
        playerRepository.selectedPlayer,
        settingsRepository.sendspinClientId,
        sendspinManager.streamActive,
        sendspinManager.syncState,
    ) { connection, player, localId, streamActive, syncState ->
        OfflinePlayPausePolicy.button(
            maConnected = connection is ConnectionState.Connected,
            serverPlaying = player?.state == PlaybackState.PLAYING,
            localPlayerId = localId,
            selectedPlayerId = player?.playerId,
            streamActive = streamActive,
            outputIdle = syncState == SyncState.IDLE,
        )
    }

    /** True when the user chose a player, so a transport key is for it and not for the system. */
    fun hasTarget(): Boolean =
        playerRepository.selectedPlayer.value != null || playerRepository.awaitedPlayerId.value != null

    suspend fun press(key: TransportKey) {
        val awaited = playerRepository.awaitedPlayerId.value
        val chosen = chosenPlayer(playerRepository.selectedPlayer.value, playerRepository.players.value, awaited)
        val action = transportKeyAction(key, chosen, awaited, playPauseButton.first())
        Log.i(TAG, "$key: ${action::class.simpleName}")
        try {
            when (action) {
                is TransportKeyAction.Play -> playerRepository.play(action.playerId)
                is TransportKeyAction.Pause -> playerRepository.pause(action.playerId)
                is TransportKeyAction.Next -> playerRepository.next(action.playerId)
                is TransportKeyAction.Previous -> playerRepository.previous(action.playerId)
                is TransportKeyAction.ChosenOffline ->
                    playbackStarter.reportOffline(action.playerName ?: "The selected player")
                TransportKeyAction.NoPlayer -> Unit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$key failed: ${e.message}")
            playbackStarter.report("Couldn't change playback")
        }
    }
}
