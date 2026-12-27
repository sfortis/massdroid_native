package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.asksakis.massdroidv2.data.image.ImageUrlResolver
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaCommands
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.data.websocket.ServerEvent
import net.asksakis.massdroidv2.data.websocket.ServerInfo
import net.asksakis.massdroidv2.data.websocket.SessionEventBus
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * A saved player that has not appeared yet is restored when it does, unless the user picked
 * another player in the meantime: that choice must stand. The same holds for a selected player
 * that MA removes and adds again, as it does when a provider reloads.
 */
class PendingRestoreSelectionTest {

    private val events = MutableSharedFlow<ServerEvent>(extraBufferCapacity = 16)
    private val connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)

    /**
     * What the server answers when all players are asked for. The repository asks again a few
     * seconds after a player event, and MA lists offline players too.
     */
    private val serverPlayers = ConcurrentHashMap<String, JsonObject>()

    private fun repository(savedPlayerId: String): PlayerRepositoryImpl {
        val wsClient = mockk<MaWebSocketClient>(relaxed = true) {
            every { this@mockk.events } returns this@PendingRestoreSelectionTest.events
            every { connectionState } returns connection
            coEvery { sendCommand(MaCommands.Players.ALL, any(), any(), any(), any()) } answers {
                JsonArray(serverPlayers.values.toList())
            }
        }
        val settings = mockk<SettingsRepository>(relaxed = true) {
            every { smartListeningEnabled } returns MutableStateFlow(false)
            every { selectedPlayerId } returns flowOf(savedPlayerId)
        }
        lastSettings = settings
        val smartListening = mockk<SmartListeningRepository>(relaxed = true) {
            every { blockedArtistUris } returns MutableStateFlow(emptySet())
        }
        val eventBus = mockk<SessionEventBus>(relaxed = true) {
            every { resets } returns MutableSharedFlow()
        }
        return PlayerRepositoryImpl(
            wsClient = wsClient,
            imageResolver = mockk<ImageUrlResolver>(relaxed = true),
            json = Json { ignoreUnknownKeys = true },
            playHistoryRepository = mockk<PlayHistoryRepository>(relaxed = true),
            settingsRepository = settings,
            smartListeningRepository = smartListening,
            musicBrainzGenreResolver = mockk(relaxed = true) {
                every { identityChanges } returns kotlinx.coroutines.flow.MutableSharedFlow()
            },
            sessionEventBus = eventBus,
            queueItemsCoordinator = mockk(relaxed = true),
        )
    }

    private lateinit var lastSettings: SettingsRepository

    private fun playerRemoved(id: String): ServerEvent {
        serverPlayers.remove(id)
        return ServerEvent(event = "player_removed", objectId = id, data = null)
    }

    private fun playerAdded(id: String) = playerEvent("player_added", id, available = true)

    private fun playerEvent(event: String, id: String, available: Boolean): ServerEvent {
        val player = buildJsonObject {
            put("player_id", id)
            put("display_name", id)
            put("available", available)
        }
        serverPlayers[id] = player
        return ServerEvent(event = event, objectId = id, data = player)
    }

    private suspend fun awaitPlayer(repo: PlayerRepositoryImpl, id: String) = withTimeout(5_000) {
        while (repo.players.value.none { it.playerId == id }) delay(10)
    }

    @Test
    fun `a player picked while the saved one is missing keeps the selection when the saved one appears`() =
        runBlocking {
            val repo = repository(savedPlayerId = "saved")
            connection.value = ConnectionState.Connected(ServerInfo("server", "2.10.7", 65, "http://ma"))
            delay(200)

            events.emit(playerAdded("chosen"))
            awaitPlayer(repo, "chosen")
            repo.selectPlayer("chosen")

            events.emit(playerAdded("saved"))
            awaitPlayer(repo, "saved")
            delay(200)

            assertThat(repo.selectedPlayer.value?.playerId).isEqualTo("chosen")
        }

    @Test
    fun `a selected player that is removed and added again is selected again`() = runBlocking {
        val repo = repository(savedPlayerId = "saved")
        connection.value = ConnectionState.Connected(ServerInfo("server", "2.10.7", 65, "http://ma"))
        delay(200)
        events.emit(playerAdded("saved"))
        withTimeout(5_000) { while (repo.selectedPlayer.value?.playerId != "saved") delay(10) }

        events.emit(playerRemoved("saved"))
        withTimeout(5_000) { while (repo.selectedPlayer.value != null) delay(10) }
        events.emit(playerAdded("saved"))
        withTimeout(5_000) { while (repo.selectedPlayer.value?.playerId != "saved") delay(10) }

        assertThat(repo.selectedPlayer.value?.playerId).isEqualTo("saved")
        // The saved choice was never cleared, so a restart restores it too.
        coVerify(exactly = 0) { lastSettings.setSelectedPlayerId(null) }
    }

    @Test
    fun `a selected player that goes offline is awaited and selected again when it is back`() = runBlocking {
        val repo = repository(savedPlayerId = "saved")
        connection.value = ConnectionState.Connected(ServerInfo("server", "2.10.7", 65, "http://ma"))
        delay(200)
        events.emit(playerAdded("saved"))
        withTimeout(5_000) { while (repo.selectedPlayer.value?.playerId != "saved") delay(10) }
        withTimeout(5_000) { while (repo.awaitedPlayerId.value != null) delay(10) }

        events.emit(playerEvent("player_updated", "saved", available = false))
        withTimeout(5_000) { while (repo.selectedPlayer.value != null) delay(10) }

        assertThat(repo.awaitedPlayerId.value).isEqualTo("saved")
        assertThat(repo.players.value.single().available).isFalse()

        events.emit(playerEvent("player_updated", "saved", available = true))
        withTimeout(5_000) { while (repo.selectedPlayer.value?.playerId != "saved") delay(10) }
        withTimeout(5_000) { while (repo.awaitedPlayerId.value != null) delay(10) }
    }

    @Test
    fun `the saved player is still restored when nobody picked another`() = runBlocking {
        val repo = repository(savedPlayerId = "saved")
        connection.value = ConnectionState.Connected(ServerInfo("server", "2.10.7", 65, "http://ma"))
        delay(200)

        events.emit(playerAdded("saved"))
        awaitPlayer(repo, "saved")
        withTimeout(5_000) {
            while (repo.selectedPlayer.value?.playerId != "saved") delay(10)
        }

        assertThat(repo.selectedPlayer.value?.playerId).isEqualTo("saved")
    }
}
