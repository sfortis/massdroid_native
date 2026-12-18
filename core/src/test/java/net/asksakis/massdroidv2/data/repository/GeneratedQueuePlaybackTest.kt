package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.asksakis.massdroidv2.data.image.ImageUrlResolver
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.data.websocket.ServerEvent
import net.asksakis.massdroidv2.data.websocket.ServerInfo
import net.asksakis.massdroidv2.data.websocket.SessionEventBus
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository.QueueFilterMode
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import org.junit.Test

/**
 * A mix that is still being appended to asks, before every append, whether its queue still
 * plays it. The stored mode cannot answer that when the queue loses the mix without the app
 * doing anything, so the answer also follows the queue's own updates. These tests go through
 * the repository's event handler, because that wiring is what can be wrong.
 */
class GeneratedQueuePlaybackTest {

    private val events = MutableSharedFlow<ServerEvent>(extraBufferCapacity = 16)
    private val connection = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    private val connected = ConnectionState.Connected(ServerInfo("server", "2.10.7", 65, "http://ma"))

    private val mix = listOf(track("1", "Act One", "First"), track("2", "Act Two", "Second"))

    private fun track(id: String, artist: String, name: String) = Track(
        itemId = id, provider = "library", name = name, uri = "library://track/$id",
        artistNames = artist, primaryArtistName = artist,
    )

    private fun repository(): PlayerRepositoryImpl {
        val wsClient = mockk<MaWebSocketClient>(relaxed = true) {
            every { this@mockk.events } returns this@GeneratedQueuePlaybackTest.events
            every { connectionState } returns connection
        }
        val settings = mockk<SettingsRepository>(relaxed = true) {
            every { smartListeningEnabled } returns MutableStateFlow(false)
            // Read when the connection comes up. Without it that handler fails and stops handling states.
            every { selectedPlayerId } returns flowOf(null)
        }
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
                every { identityChanges } returns MutableSharedFlow()
            },
            sessionEventBus = eventBus,
            queueItemsCoordinator = mockk(relaxed = true),
        )
    }

    /** A queue update as the server sends it. With no [uri] the queue has no current item. */
    private fun queueUpdated(
        queueId: String,
        items: Int,
        uri: String? = null,
        artist: String = "",
        name: String = "",
    ) = ServerEvent(
        event = "queue_updated",
        objectId = queueId,
        data = buildJsonObject {
            put("queue_id", queueId)
            put("items", items)
            if (uri != null) {
                put(
                    "current_item",
                    buildJsonObject {
                        put("queue_item_id", "item-$uri")
                        put("name", name)
                        put(
                            "media_item",
                            buildJsonObject {
                                put("item_id", uri.substringAfterLast('/'))
                                put("provider", "library")
                                put("media_type", "track")
                                put("name", name)
                                put("uri", uri)
                                put(
                                    "artists",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("item_id", "a-$artist")
                                                put("provider", "library")
                                                put("media_type", "artist")
                                                put("name", artist)
                                                put("uri", "library://artist/$artist")
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    },
                )
            }
        },
    )

    private fun playing(queueId: String, track: Track) =
        queueUpdated(queueId, items = 3, uri = track.uri, artist = track.artistNames, name = track.name)

    private suspend fun until(what: String, condition: () -> Boolean) =
        try {
            withTimeout(5_000) { while (!condition()) delay(10) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("never happened: $what", e)
        }

    /** A repository whose queue "q" was replaced with an AI mix that the server took. */
    private suspend fun withStartedAiMix(): PlayerRepositoryImpl {
        val repo = repository()
        connection.value = connected
        delay(200)
        repo.prepareQueueFilterMode("q", QueueFilterMode.AI_GENERATED, mix)
        repo.commitQueueFilterMode("q")
        return repo
    }

    private fun PlayerRepositoryImpl.playsAiMix() = isGeneratedQueue("q", QueueFilterMode.AI_GENERATED)

    /** Sends [event] and then a marker update on another queue, and waits until the marker was handled. */
    private suspend fun PlayerRepositoryImpl.handled(event: ServerEvent) {
        events.emit(event)
        val marker = "marker-${System.nanoTime()}"
        prepareQueueFilterMode(marker, QueueFilterMode.AI_GENERATED, mix)
        commitQueueFilterMode(marker)
        events.emit(playing(marker, mix[0]))
        events.emit(queueUpdated(marker, items = 0))
        until("the events before the marker were handled") { !isGeneratedQueue(marker, QueueFilterMode.AI_GENERATED) }
    }

    @Test
    fun `a mix counts as playing before any update, and after an update that shows one of its tracks`() = runBlocking {
        val repo = withStartedAiMix()
        assertThat(repo.playsAiMix()).isTrue()

        repo.handled(playing("q", mix[0]))

        assertThat(repo.playsAiMix()).isTrue()
    }

    @Test
    fun `another current item before the mix was seen playing is not read as a loss`() = runBlocking {
        val repo = withStartedAiMix()

        // The update may still describe the queue as it was before the replace.
        repo.handled(playing("q", track("old", "Old Act", "Old Song")))

        assertThat(repo.playsAiMix()).isTrue()
    }

    @Test
    fun `an update that arrived before the replace was acknowledged does not count`() = runBlocking {
        val repo = repository()
        connection.value = connected
        delay(200)
        repo.prepareQueueFilterMode("q", QueueFilterMode.AI_GENERATED, mix)
        // A previous list happened to hold the same track, and then the old queue showed another one.
        repo.handled(playing("q", mix[0]))
        repo.commitQueueFilterMode("q")

        repo.handled(playing("q", track("old", "Old Act", "Old Song")))

        assertThat(repo.playsAiMix()).isTrue()
    }

    @Test
    fun `another client replacing the queue ends the mix`() = runBlocking {
        val repo = withStartedAiMix()
        repo.handled(playing("q", mix[0]))

        repo.handled(playing("q", track("other", "Other Act", "Other Song")))

        assertThat(repo.playsAiMix()).isFalse()
        // Final for this list: a track of the mix showing up again does not bring it back.
        repo.handled(playing("q", mix[1]))
        assertThat(repo.playsAiMix()).isFalse()
    }

    @Test
    fun `a cleared queue ends the mix`() = runBlocking {
        val repo = withStartedAiMix()
        repo.handled(playing("q", mix[0]))

        repo.handled(queueUpdated("q", items = 0))

        assertThat(repo.playsAiMix()).isFalse()
    }

    @Test
    fun `a transfer that empties the source queue ends the mix on it`() = runBlocking {
        val repo = withStartedAiMix()
        repo.handled(playing("q", mix[0]))

        // The mix now plays on the target queue, and the source is left empty.
        events.emit(playing("target", mix[0]))
        repo.handled(queueUpdated("q", items = 0))

        assertThat(repo.playsAiMix()).isFalse()
    }

    @Test
    fun `an update that names no current item while the queue has items changes nothing`() = runBlocking {
        val repo = withStartedAiMix()
        repo.handled(playing("q", mix[0]))

        // Between two tracks the server can send the queue without its current item.
        repo.handled(queueUpdated("q", items = 3))

        assertThat(repo.playsAiMix()).isTrue()
        repo.handled(playing("q", mix[1]))
        assertThat(repo.playsAiMix()).isTrue()
    }

    @Test
    fun `an artist name with a comma still matches another copy of the track`() = runBlocking {
        val repo = repository()
        connection.value = connected
        delay(200)
        val ewf = track("9", "Earth, Wind & Fire", "September")
        repo.prepareQueueFilterMode("q", QueueFilterMode.AI_GENERATED, listOf(ewf))
        repo.commitQueueFilterMode("q")

        // The server plays another provider's copy, so only the artist and the title can match.
        repo.handled(queueUpdated("q", items = 1, uri = "tidal://track/1", artist = "Earth, Wind & Fire", name = "September"))
        // Had that not matched, the state would still be unconfirmed and this update would not end the mix.
        repo.handled(playing("q", track("other", "Other Act", "Other Song")))

        assertThat(repo.playsAiMix()).isFalse()
    }

    @Test
    fun `ending one kind of generated list leaves the other kinds alone`() = runBlocking {
        val repo = repository()
        connection.value = connected
        delay(200)
        repo.prepareQueueFilterMode("classic", QueueFilterMode.SMART_GENERATED, mix)
        repo.prepareQueueFilterMode("ai", QueueFilterMode.AI_GENERATED, mix)

        repo.endGeneratedQueue("classic", QueueFilterMode.AI_GENERATED)
        repo.endGeneratedQueue("ai", QueueFilterMode.AI_GENERATED)

        assertThat(repo.filterModeOf("classic")).isEqualTo(QueueFilterMode.SMART_GENERATED)
        assertThat(repo.isGeneratedQueue("classic", QueueFilterMode.SMART_GENERATED)).isTrue()
        assertThat(repo.filterModeOf("ai")).isEqualTo(QueueFilterMode.NORMAL)
        assertThat(repo.isGeneratedQueue("ai", QueueFilterMode.AI_GENERATED)).isFalse()
    }

    @Test
    fun `the server playing another copy of a sent track still counts as the mix`() = runBlocking {
        val repo = withStartedAiMix()

        repo.handled(queueUpdated("q", items = 3, uri = "tidal://track/99", artist = "Act One", name = "First"))
        repo.handled(queueUpdated("q", items = 3, uri = "tidal://track/98", artist = "Act Two", name = "Second"))

        assertThat(repo.playsAiMix()).isTrue()
    }

    @Test
    fun `tracks appended to the mix belong to it`() = runBlocking {
        val repo = withStartedAiMix()
        repo.handled(playing("q", mix[0]))
        val appended = track("3", "Act Three", "Third")
        repo.extendGeneratedQueue("q", listOf(appended))

        repo.handled(playing("q", appended))

        assertThat(repo.playsAiMix()).isTrue()
    }

    @Test
    fun `the app playing something else or leaving the queue ends the mix without a server update`() = runBlocking {
        val repo = withStartedAiMix()
        repo.handled(playing("q", mix[0]))

        repo.setQueueFilterMode("q", QueueFilterMode.NORMAL)

        assertThat(repo.playsAiMix()).isFalse()
    }

    @Test
    fun `a classic mix that lost its queue keeps its mode and is set aside and rechecked as before`() = runBlocking {
        val repo = repository()
        connection.value = connected
        delay(200)
        repo.prepareQueueFilterMode("q", QueueFilterMode.SMART_GENERATED, mix)
        repo.commitQueueFilterMode("q")
        repo.handled(playing("q", mix[0]))
        repo.handled(playing("q", track("other", "Other Act", "Other Song")))

        // The check that the appends use says no, and nothing else changed.
        assertThat(repo.isGeneratedQueue("q", QueueFilterMode.SMART_GENERATED)).isFalse()
        assertThat(repo.filterModeOf("q")).isEqualTo(QueueFilterMode.SMART_GENERATED)

        connection.value = ConnectionState.Disconnected
        until("the mode was set aside") { repo.filterModeOf("q") == null }
        connection.value = connected
        delay(200)
        repo.handled(playing("q", mix[1]))

        // The reconnect rule looks only at the track the queue plays now.
        assertThat(repo.filterModeOf("q")).isEqualTo(QueueFilterMode.SMART_GENERATED)
    }

    @Test
    fun `the name and the tracks of a mix are read in queue order, and are gone with the mix`() = runBlocking {
        val repo = repository()
        connection.value = connected
        delay(200)
        repo.prepareQueueFilterMode("q", QueueFilterMode.AI_GENERATED, mix, "Night Drive")
        repo.commitQueueFilterMode("q")
        val added = track("90", "Late Act", "Late Song")
        repo.extendGeneratedQueue("q", listOf(added))

        val list = repo.generatedQueue("q", QueueFilterMode.AI_GENERATED)
        assertThat(list?.name).isEqualTo("Night Drive")
        assertThat(list?.trackUris).isEqualTo((mix + added).map { it.uri })
        assertThat(repo.generatedQueue("q", QueueFilterMode.SMART_GENERATED)).isNull()

        repo.handled(playing("q", mix[0]))
        assertThat(repo.generatedQueue("q", QueueFilterMode.AI_GENERATED)?.name).isEqualTo("Night Drive")
        repo.handled(playing("q", track("99", "Other Act", "Other Song")))
        assertThat(repo.generatedQueue("q", QueueFilterMode.AI_GENERATED)).isNull()
    }
}
