package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.asksakis.massdroidv2.data.repository.queue.QueueItemsCoordinator
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaCommands
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.data.websocket.ServerEvent
import net.asksakis.massdroidv2.data.websocket.SessionEventBus
import net.asksakis.massdroidv2.domain.model.QueueItem
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Blocked artists leave the queue when its items change, and a plain track change reads nothing.
 * The events go through the repository's handler in the order Music Assistant sends them: the
 * items event first, the queue with its new position after it.
 */
class BlockedQueueCleanupTest {

    private val events = MutableSharedFlow<ServerEvent>(extraBufferCapacity = 16)
    private val deleted = CopyOnWriteArrayList<String>()
    private val askedOffsets = CopyOnWriteArrayList<Int>()

    @Volatile private var serverQueue = queueOf(size = 10)

    private fun queueOf(size: Int, blockedAt: Set<Int> = emptySet(), prefix: String = "old") = List(size) { index ->
        val artist = if (index in blockedAt) BLOCKED else "library://artist/1"
        QueueItem(
            queueItemId = "$prefix-$index",
            track = Track(
                itemId = "$index", provider = "library", name = "t$index", uri = "library://track/$prefix$index",
                artistUri = artist, artistUris = listOf(artist),
            )
        )
    }

    private fun repository(): PlayerRepositoryImpl {
        val music = mockk<MusicRepository> {
            coEvery { getQueueItems(QUEUE, any(), any()) } answers {
                askedOffsets += thirdArg<Int>()
                serverQueue.drop(thirdArg()).take(secondArg())
            }
        }
        val wsClient = mockk<MaWebSocketClient>(relaxed = true) {
            every { this@mockk.events } returns this@BlockedQueueCleanupTest.events
            every { connectionState } returns MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
            coEvery { sendCommand(MaCommands.PlayerQueues.DELETE_ITEM, any(), any(), any(), any()) } answers {
                deleted += secondArg<kotlinx.serialization.json.JsonObject>().getValue("item_id_or_index").toString().trim('"')
                null
            }
        }
        return PlayerRepositoryImpl(
            wsClient = wsClient,
            imageResolver = mockk(relaxed = true),
            json = Json { ignoreUnknownKeys = true },
            playHistoryRepository = mockk(relaxed = true),
            settingsRepository = mockk<SettingsRepository>(relaxed = true) {
                every { smartListeningEnabled } returns MutableStateFlow(false)
                every { selectedPlayerId } returns flowOf(null)
            },
            smartListeningRepository = mockk<SmartListeningRepository>(relaxed = true) {
                every { blockedArtistUris } returns MutableStateFlow(setOf(BLOCKED))
            },
            musicBrainzGenreResolver = mockk(relaxed = true) {
                every { identityChanges } returns MutableSharedFlow()
            },
            sessionEventBus = mockk<SessionEventBus>(relaxed = true) {
                every { resets } returns MutableSharedFlow()
            },
            queueItemsCoordinator = QueueItemsCoordinator(dagger.Lazy { music }),
        )
    }

    private fun itemsUpdated() = ServerEvent(event = "queue_items_updated", objectId = QUEUE)

    private fun queueUpdated(index: Int) = ServerEvent(
        event = "queue_updated",
        objectId = QUEUE,
        data = buildJsonObject {
            put("queue_id", QUEUE)
            put("items", serverQueue.size)
            put("current_index", index)
        }
    )

    private suspend fun until(what: String, condition: () -> Boolean) =
        try {
            withTimeout(10_000) { while (!condition()) delay(20) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("never happened: $what", e)
        }

    /**
     * The queue is on screen at item 3 of ten. The cleanup of the selection has passed, which looks
     * at the whole queue because the position is not known yet; only what follows is recorded.
     */
    private suspend fun started() {
        repository().selectPlayer(QUEUE)
        delay(300)
        events.emit(queueUpdated(index = 3))
        until("the first snapshot") { askedOffsets.isNotEmpty() }
        delay(COOLDOWN_MS + 500)
        askedOffsets.clear()
        deleted.clear()
    }

    @Test
    fun `a blocked track far down a newly started playlist is removed`() = runBlocking {
        started()

        serverQueue = queueOf(size = 800, blockedAt = setOf(1, 600), prefix = "new")
        events.emit(itemsUpdated())
        events.emit(queueUpdated(index = 0))

        until("both blocked tracks were removed") { deleted.toSet() == setOf("new-1", "new-600") }
    }

    @Test
    fun `a track change reads nothing, and a jump back cleans what is upcoming again`() = runBlocking {
        serverQueue = queueOf(size = 10, blockedAt = setOf(2))
        started()

        events.emit(queueUpdated(index = 4))
        delay(COOLDOWN_MS + 500)
        assertThat(askedOffsets).isEmpty()
        assertThat(deleted).isEmpty()

        events.emit(queueUpdated(index = 0))
        until("the blocked track ahead was removed") { deleted.toList() == listOf("old-2") }
    }

    private companion object {
        const val QUEUE = "q"
        const val BLOCKED = "library://artist/9"
        const val COOLDOWN_MS = 2_000L
    }
}
