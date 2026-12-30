package net.asksakis.massdroidv2.playback

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import net.asksakis.massdroidv2.data.sendspin.SendspinManager
import net.asksakis.massdroidv2.data.sendspin.SyncState
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import org.junit.Test

/** The rule itself is in [OfflinePlayPausePolicyTest]; these pin what the button is fed with. */
class PlayPauseStateTest {

    private val connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    private val selectedPlayer = MutableStateFlow<Player?>(null)
    private val sync = MutableStateFlow(SyncState.SYNCHRONIZED)
    private val state = PlayPauseState(
        playerRepository = mockk<PlayerRepository> { every { selectedPlayer } returns this@PlayPauseStateTest.selectedPlayer },
        settingsRepository = mockk<SettingsRepository> { every { sendspinClientId } returns flowOf(LOCAL) },
        wsClient = mockk<MaWebSocketClient> { every { connectionState } returns connection },
        sendspinManager = mockk<SendspinManager> {
            every { streamActive } returns MutableStateFlow(true)
            every { syncState } returns sync
        },
    )

    private fun player(id: String, playback: PlaybackState) = mockk<Player> {
        every { playerId } returns id
        every { this@mockk.state } returns playback
    }

    @Test
    fun `the selected player shows its own state`() = runTest {
        selectedPlayer.value = player("speaker", PlaybackState.PLAYING)

        assertThat(state.selected.first()).isEqualTo(OfflinePlayPausePolicy.Button(shownPlaying = true, pausableOffline = false))
    }

    @Test
    fun `this device follows its own output while the server is away`() = runTest {
        selectedPlayer.value = player(LOCAL, PlaybackState.PLAYING)
        assertThat(state.selected.first().pausableOffline).isTrue()

        sync.value = SyncState.IDLE

        assertThat(state.selected.first()).isEqualTo(OfflinePlayPausePolicy.Button(shownPlaying = false, pausableOffline = false))
    }

    /** The player list is empty during an outage, and the TV goes on playing what it has buffered. */
    @Test
    fun `a screen of one player keeps its button when the player is not known`() = runTest {
        assertThat(state.of(LOCAL, flowOf(null)).first())
            .isEqualTo(OfflinePlayPausePolicy.Button(shownPlaying = true, pausableOffline = true))
    }

    private companion object {
        const val LOCAL = "phone"
    }
}
