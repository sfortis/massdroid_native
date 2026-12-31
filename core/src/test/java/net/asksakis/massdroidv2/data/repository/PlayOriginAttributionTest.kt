package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import net.asksakis.massdroidv2.data.websocket.EventType
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.data.websocket.ServerEvent
import net.asksakis.massdroidv2.data.websocket.SessionEventBus
import net.asksakis.massdroidv2.domain.model.PlayOrigin
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository.QueueFilterMode
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import org.junit.Test

/**
 * A play is recorded when its track ends, with the reason the track was started. The last track
 * of a Smart Mix was recorded as the user's own choice when they picked an album during it
 * (seen on the TV, 2026-12-26), because the album sets the queue's mode before it plays.
 */
class PlayOriginAttributionTest {

    private val events = MutableSharedFlow<ServerEvent>()
    private val recorded = Channel<Pair<String, PlayOrigin>>(Channel.UNLIMITED)

    private fun repository(): PlayerRepositoryImpl {
        val wsClient = mockk<MaWebSocketClient>(relaxed = true) {
            every { events } returns this@PlayOriginAttributionTest.events
            every { connectionState } returns silentConnection()
        }
        val history = mockk<PlayHistoryRepository>(relaxed = true) {
            coEvery { recordPlay(any(), any(), any(), any(), any()) } answers {
                recorded.trySend(firstArg<Track>().name to arg(4))
                1L
            }
        }
        return PlayerRepositoryImpl(
            wsClient = wsClient,
            imageResolver = mockk(relaxed = true),
            json = Json { ignoreUnknownKeys = true },
            playHistoryRepository = history,
            settingsRepository = mockk<SettingsRepository>(relaxed = true) {
                every { smartListeningEnabled } returns MutableStateFlow(false)
            },
            smartListeningRepository = mockk<SmartListeningRepository>(relaxed = true) {
                every { blockedArtistUris } returns MutableStateFlow(emptySet())
            },
            musicBrainzGenreResolver = mockk(relaxed = true) { every { identityChanges } returns MutableSharedFlow() },
            sessionEventBus = mockk<SessionEventBus>(relaxed = true) { every { resets } returns MutableSharedFlow() },
            queueItemsCoordinator = mockk(relaxed = true),
        )
    }

    /** Starts [track] and returns once the repository has handled it. */
    private suspend fun play(track: String, mediaType: String = "track") {
        events.emit(queueUpdate(track, mediaType))
        // The flow has no buffer, so the repository takes this one only after the update above.
        events.emit(ServerEvent(event = "ignored"))
    }

    private fun queueUpdate(track: String, mediaType: String) =
        ServerEvent(
            event = EventType.QUEUE_UPDATED,
            objectId = QUEUE,
            data = buildJsonObject {
                put("queue_id", QUEUE)
                putJsonObject("current_item") {
                    put("queue_item_id", track)
                    putJsonObject("media_item") {
                        put("item_id", track)
                        put("provider", "deezer")
                        put("name", track)
                        put("uri", "deezer://$mediaType/$track")
                        put("media_type", mediaType)
                        // Known genres, so recording the play asks no server for them.
                        putJsonObject("metadata") { putJsonArray("genres") { add("synthwave") } }
                    }
                }
            }
        )

    @Test
    fun `a track keeps the reason it was started for when the user picks something else`() = runBlocking<Unit> {
        val repository = repository()
        var now = 1_000_000L
        repository.clock = { now }
        withTimeout(TIMEOUT_MS) { events.subscriptionCount.first { it > 0 } }

        repository.setQueueFilterMode(QUEUE, QueueFilterMode.SMART_GENERATED)
        play("mix")
        now += LISTENED_MS
        repository.setQueueFilterMode(QUEUE, QueueFilterMode.NORMAL)
        play("album")
        now += LISTENED_MS
        repository.setQueueFilterMode(QUEUE, QueueFilterMode.SMART_GENERATED)
        play("second mix")

        val plays = withTimeout(TIMEOUT_MS) { listOf(recorded.receive(), recorded.receive()) }
        assertThat(plays).containsExactly("mix" to PlayOrigin.SMART_MIX, "album" to PlayOrigin.ORGANIC)
    }

    @Test
    fun `only songs enter the history`() = runBlocking<Unit> {
        val repository = repository()
        var now = 1_000_000L
        repository.clock = { now }
        withTimeout(TIMEOUT_MS) { events.subscriptionCount.first { it > 0 } }

        for (type in listOf("radio", "podcast_episode", "audiobook")) {
            play("a $type", mediaType = type)
            now += LISTENED_MS
        }
        play("song")
        now += LISTENED_MS
        play("next")

        assertThat(withTimeout(TIMEOUT_MS) { recorded.receive() }.first).isEqualTo("song")
        assertThat(recorded.tryReceive().isSuccess).isFalse()
    }

    private companion object {
        const val QUEUE = "queue"
        const val LISTENED_MS = 60_000L
        const val TIMEOUT_MS = 5_000L
    }
}
