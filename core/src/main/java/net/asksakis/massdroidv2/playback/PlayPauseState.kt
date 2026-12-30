package net.asksakis.massdroidv2.playback

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import net.asksakis.massdroidv2.data.sendspin.SendspinManager
import net.asksakis.massdroidv2.data.sendspin.SyncState
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The live play/pause button of the phone's and the TV's players: [OfflinePlayPausePolicy] fed
 * with the connection, the player and this device's own output.
 */
@Singleton
class PlayPauseState @Inject constructor(
    playerRepository: PlayerRepository,
    private val settingsRepository: SettingsRepository,
    private val wsClient: MaWebSocketClient,
    private val sendspinManager: SendspinManager,
) {
    /** The button of the selected player. */
    val selected: Flow<OfflinePlayPausePolicy.Button> =
        button(playerRepository.selectedPlayer.map { Shown(it?.playerId, it.isPlaying()) })

    /** The button of a screen that shows one player, which [player] may not hold during an outage. */
    fun of(playerId: String, player: Flow<Player?>): Flow<OfflinePlayPausePolicy.Button> =
        button(player.map { Shown(playerId, it.isPlaying()) })

    private fun button(shown: Flow<Shown>): Flow<OfflinePlayPausePolicy.Button> = combine(
        wsClient.connectionState,
        shown,
        settingsRepository.sendspinClientId,
        sendspinManager.streamActive,
        sendspinManager.syncState,
    ) { connection, player, localPlayerId, streamActive, syncState ->
        OfflinePlayPausePolicy.button(
            maConnected = connection is ConnectionState.Connected,
            serverPlaying = player.playing,
            localPlayerId = localPlayerId,
            selectedPlayerId = player.playerId,
            streamActive = streamActive,
            outputIdle = syncState == SyncState.IDLE,
        )
    }.distinctUntilChanged()

    private class Shown(val playerId: String?, val playing: Boolean)

    private fun Player?.isPlaying(): Boolean = this?.state == PlaybackState.PLAYING
}
