package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.asksakis.massdroidv2.data.image.ImageUrlResolver
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository.QueueFilterMode
import org.junit.Test

/**
 * A clear and a transfer take the current list off a queue. A mix that is still being appended
 * to must stop at once then, so the queue is marked as holding no generated list by the command
 * itself and not by a server update that comes later. The second half covers the lookup of one
 * track by uri, which decides whether a cached AI pick is still valid.
 */
class QueueLeavesGeneratedListTest {

    private val players = mockk<PlayerRepository>(relaxed = true).also {
        every { it.selectedPlayer } returns MutableStateFlow(null)
    }
    private val ws = mockk<MaWebSocketClient>()

    private fun repository(): MusicRepositoryImpl {
        every { ws.serverSchemaVersion() } returns 65
        every { ws.events } returns MutableSharedFlow()
        return MusicRepositoryImpl(
            wsClient = ws,
            imageResolver = mockk<ImageUrlResolver>(relaxed = true),
            json = Json,
            playerRepository = dagger.Lazy { players },
        )
    }

    private fun answers(command: String, failure: Exception? = null) {
        coEvery { ws.sendCommand(command, any(), any(), any(), any()) } answers {
            failure?.let { throw it }
            null
        }
    }

    private val refusal = MaApiException("not allowed", code = 999)
    private val noAnswer = MaApiException("no answer", code = MaApiException.TIMEOUT_CODE)

    @Test
    fun `a cleared queue holds no generated list`() = runTest {
        answers("player_queues/clear")
        repository().clearQueue("q")
        verify(exactly = 1) { players.setQueueFilterMode("q", QueueFilterMode.NORMAL) }
    }

    @Test
    fun `a clear with no answer may have run, so the queue is marked`() = runTest {
        answers("player_queues/clear", noAnswer)
        assertThat(runCatching { repository().clearQueue("q") }.exceptionOrNull()).isSameInstanceAs(noAnswer)
        verify(exactly = 1) { players.setQueueFilterMode("q", QueueFilterMode.NORMAL) }
    }

    @Test
    fun `a transfer ends only an AI mix on its source, and never marks a queue as normal itself`() = runTest {
        answers("player_queues/transfer")
        repository().transferQueue("source", "target")
        // What the repository does with it for each mode is tested in GeneratedQueuePlaybackTest.
        verify(exactly = 1) { players.endGeneratedQueue("source", QueueFilterMode.AI_GENERATED) }
        verify(exactly = 0) { players.setQueueFilterMode(any(), any()) }
        verify(exactly = 0) { players.endGeneratedQueue("target", any()) }
    }

    @Test
    fun `a refused clear or transfer leaves the queue as it was`() = runTest {
        answers("player_queues/clear", refusal)
        answers("player_queues/transfer", refusal)
        val repo = repository()
        assertThat(runCatching { repo.clearQueue("q") }.exceptionOrNull()).isSameInstanceAs(refusal)
        assertThat(runCatching { repo.transferQueue("q", "target") }.exceptionOrNull()).isSameInstanceAs(refusal)
        verify(exactly = 0) { players.setQueueFilterMode(any(), any()) }
        verify(exactly = 0) { players.endGeneratedQueue(any(), any()) }
    }

    @Test
    fun `a transfer with no answer may have run, so an AI mix on the source is ended`() = runTest {
        answers("player_queues/transfer", noAnswer)
        assertThat(runCatching { repository().transferQueue("source", "target") }.exceptionOrNull()).isSameInstanceAs(noAnswer)
        verify(exactly = 1) { players.endGeneratedQueue("source", QueueFilterMode.AI_GENERATED) }
    }

    @Test
    fun `a track looked up by uri is returned`() = runTest {
        coEvery { ws.sendCommand("music/item_by_uri", any(), any(), any(), any()) } returns buildJsonObject {
            put("item_id", "7")
            put("provider", "library")
            put("media_type", "track")
            put("name", "Teardrop")
            put("uri", "library://track/7")
        }
        val track = repository().getTrackByUri("library://track/7")
        assertThat(track?.uri).isEqualTo("library://track/7")
        assertThat(track?.name).isEqualTo("Teardrop")
    }

    @Test
    fun `only media not found means the track is gone`() = runTest {
        answers("music/item_by_uri", MaApiException("not found", code = MaApiException.MEDIA_NOT_FOUND_CODE))
        assertThat(repository().getTrackByUri("library://track/7")).isNull()
    }

    @Test
    fun `any other server error says nothing about the track and is thrown`() = runTest {
        val unavailable = MaApiException("provider down", code = MaApiException.PROVIDER_UNAVAILABLE_CODE)
        answers("music/item_by_uri", unavailable)
        val repo = repository()
        assertThat(runCatching { repo.getTrackByUri("library://track/7") }.exceptionOrNull()).isSameInstanceAs(unavailable)
        answers("music/item_by_uri", noAnswer)
        assertThat(runCatching { repo.getTrackByUri("library://track/7") }.exceptionOrNull()).isSameInstanceAs(noAnswer)
    }
}
