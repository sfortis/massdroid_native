package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import net.asksakis.massdroidv2.data.image.ImageUrlResolver
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.data.websocket.SessionEventBus
import net.asksakis.massdroidv2.domain.player.ExternalSkipMode
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * External next and previous on an audiobook or a podcast episode follow the external skip
 * setting (#94). These tests check the command that reaches the server: a seek inside the item,
 * or the usual queue next.
 */
class ExternalSkipRoutingTest {

    private val wsClient = mockk<MaWebSocketClient>(relaxed = true)
    // Written by the repository's IO coroutines while the test thread reads it.
    private val sent = CopyOnWriteArrayList<Pair<String, JsonObject?>>()

    /** Players whose queue answer never arrives, to hold the moment right after a switch. */
    private val slowQueues = mutableSetOf<String>()

    /** Seeks that fail, counted down per seek sent. */
    @Volatile private var failingSeeks = 0

    /**
     * A connection state whose collector never gets a value. The repository resets the position
     * for the initial Disconnected state on IO, and that reset could land after the queue answer.
     */
    private val silentConnection = mockk<StateFlow<ConnectionState>> {
        every { value } returns ConnectionState.Disconnected
        coEvery { collect(any()) } coAnswers { awaitCancellation() }
    }

    private fun repository(
        mode: ExternalSkipMode,
        mediaType: String,
        elapsed: Double,
        duration: Double = 600.0,
    ): PlayerRepositoryImpl {
        every { wsClient.events } returns MutableSharedFlow()
        every { wsClient.connectionState } returns silentConnection
        coEvery { wsClient.sendCommand(any(), any(), any(), any(), any()) } coAnswers {
            val command = firstArg<String>()
            val args = secondArg<JsonObject?>()
            when (command) {
                "player_queues/get_active_queue" -> {
                    val playerId = args?.get("player_id")?.jsonPrimitive?.content ?: PLAYER
                    if (playerId in slowQueues) awaitCancellation()
                    queueJson(playerId, mediaType, elapsed, duration)
                }
                SEEK -> {
                    // A seek takes a moment on the wire, so presses that are not serialized
                    // read the same base and send the same target.
                    delay(SEEK_LATENCY_MS)
                    if (failingSeeks > 0) {
                        failingSeeks--
                        throw IllegalStateException("seek failed")
                    }
                    sent += command to args
                    null
                }
                else -> {
                    sent += command to args
                    null
                }
            }
        }
        val settings = mockk<SettingsRepository>(relaxed = true) {
            every { smartListeningEnabled } returns MutableStateFlow(false)
            every { externalSkipMode } returns flowOf(mode)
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

    private fun queueJson(queueId: String, mediaType: String, elapsed: Double, duration: Double) = buildJsonObject {
        put("queue_id", queueId)
        put("elapsed_time", elapsed)
        putJsonObject("current_item") {
            put("queue_item_id", "qi1")
            put("name", "Item")
            put("duration", duration)
            putJsonObject("media_item") {
                put("item_id", "1")
                put("provider", "library")
                put("name", "Item")
                put("media_type", mediaType)
                put("uri", "library://$mediaType/1")
            }
        }
    }

    /**
     * Selects the player, waits until its queue and the position from it are applied, then runs
     * [action]. The repository publishes the queue before the position, so both are awaited.
     */
    private fun run(repo: PlayerRepositoryImpl, action: suspend PlayerRepositoryImpl.() -> Unit) = runBlocking {
        repo.selectPlayer(PLAYER)
        var waited = 0
        while ((repo.queueState.value?.currentItem == null || repo.elapsedTime.value == 0.0) && waited < 2000) {
            delay(20)
            waited += 20
        }
        assertThat(repo.queueState.value?.currentItem).isNotNull()
        assertThat(repo.elapsedTime.value).isGreaterThan(0.0)
        repo.action()
    }

    private fun commands() = sent.map { it.first }

    private fun seekPositions(): List<Double> =
        sent.filter { it.first == SEEK }.map { it.second!!["position"]!!.jsonPrimitive.double }

    private fun seekPosition(): Double = seekPositions().single()

    @Test
    fun `seek mode moves a podcast episode forward by the step`() {
        val repo = repository(ExternalSkipMode.SEEK_30, PODCAST_EPISODE, elapsed = 100.0)
        run(repo) { externalSkip(PLAYER, forward = true) }
        assertThat(commands()).doesNotContain(NEXT)
        assertThat(seekPosition()).isEqualTo(130.0)
    }

    @Test
    fun `seek mode moves a podcast episode back by the step`() {
        val repo = repository(ExternalSkipMode.SEEK_15, PODCAST_EPISODE, elapsed = 100.0)
        run(repo) { externalSkip(PLAYER, forward = false) }
        assertThat(commands()).doesNotContain(PREVIOUS)
        assertThat(seekPosition()).isEqualTo(85.0)
    }

    @Test
    fun `three quick presses add up instead of repeating the same target`() {
        val repo = repository(ExternalSkipMode.SEEK_30, PODCAST_EPISODE, elapsed = 100.0)
        // The server reports no new position between the presses, as on a real quick triple tap.
        run(repo) {
            externalSkip(PLAYER, forward = true)
            externalSkip(PLAYER, forward = true)
            externalSkip(PLAYER, forward = true)
        }
        assertThat(seekPositions()).containsExactly(130.0, 160.0, 190.0).inOrder()
    }

    @Test
    fun `concurrent presses are serialized and still add up`() {
        val repo = repository(ExternalSkipMode.SEEK_10, PODCAST_EPISODE, elapsed = 100.0)
        run(repo) {
            coroutineScope {
                List(3) { async(Dispatchers.IO) { externalSkip(PLAYER, forward = true) } }.awaitAll()
            }
        }
        assertThat(seekPositions()).containsExactly(110.0, 120.0, 130.0).inOrder()
    }

    @Test
    fun `a press for a player other than the selected one keeps the usual next`() {
        val repo = repository(ExternalSkipMode.SEEK_30, PODCAST_EPISODE, elapsed = 100.0)
        run(repo) { externalSkip(OTHER_PLAYER, forward = true) }
        assertThat(commands()).contains(NEXT)
        assertThat(commands()).doesNotContain(SEEK)
    }

    @Test
    fun `a press after another seek counts from that seek`() {
        val repo = repository(ExternalSkipMode.SEEK_30, PODCAST_EPISODE, elapsed = 100.0)
        // A headphone press, then a slider drag to 500 s within the pending window.
        run(repo) {
            externalSkip(PLAYER, forward = true)
            seek(PLAYER, 500.0)
            externalSkip(PLAYER, forward = true)
        }
        assertThat(seekPositions()).containsExactly(130.0, 500.0, 530.0).inOrder()
    }

    @Test
    fun `a seek that failed leaves no target behind`() {
        val repo = repository(ExternalSkipMode.SEEK_30, PODCAST_EPISODE, elapsed = 100.0)
        failingSeeks = 1
        run(repo) {
            runCatching { externalSkip(PLAYER, forward = true) }
            externalSkip(PLAYER, forward = true)
        }
        assertThat(seekPositions()).containsExactly(130.0)
    }

    @Test
    fun `right after a switch the previous player's queue does not count`() {
        val repo = repository(ExternalSkipMode.SEEK_30, PODCAST_EPISODE, elapsed = 100.0)
        slowQueues += SECOND_PLAYER
        run(repo) {
            selectPlayer(SECOND_PLAYER)
            externalSkip(SECOND_PLAYER, forward = true)
        }
        assertThat(commands()).contains(NEXT)
        assertThat(commands()).doesNotContain(SEEK)
    }

    @Test
    fun `with an unknown duration a forward press neither seeks nor advances`() {
        val repo = repository(ExternalSkipMode.SEEK_30, PODCAST_EPISODE, elapsed = 100.0, duration = 0.0)
        run(repo) { externalSkip(PLAYER, forward = true) }
        assertThat(commands()).doesNotContain(SEEK)
        assertThat(commands()).doesNotContain(NEXT)
    }

    @Test
    fun `a seek forward near the end stays inside the episode and does not advance the queue`() {
        val repo = repository(ExternalSkipMode.SEEK_30, PODCAST_EPISODE, elapsed = 590.0, duration = 600.0)
        run(repo) { externalSkip(PLAYER, forward = true) }
        assertThat(commands()).doesNotContain(NEXT)
        assertThat(seekPosition()).isEqualTo(599.0)
    }

    @Test
    fun `seek mode on an audiobook seeks from the position and ignores chapters`() {
        val repo = repository(ExternalSkipMode.SEEK_10, AUDIOBOOK, elapsed = 200.0)
        run(repo) { externalSkip(PLAYER, forward = true) }
        assertThat(commands()).doesNotContain(NEXT)
        assertThat(seekPosition()).isEqualTo(210.0)
    }

    @Test
    fun `chapter mode keeps the queue next on a podcast episode`() {
        val repo = repository(ExternalSkipMode.CHAPTER_OR_EPISODE, PODCAST_EPISODE, elapsed = 100.0)
        run(repo) { externalSkip(PLAYER, forward = true) }
        assertThat(commands()).contains(NEXT)
        assertThat(commands()).doesNotContain(SEEK)
    }

    @Test
    fun `chapter mode keeps the audiobook guard, so a book without chapters does not advance`() {
        val repo = repository(ExternalSkipMode.CHAPTER_OR_EPISODE, AUDIOBOOK, elapsed = 100.0)
        run(repo) { externalSkip(PLAYER, forward = true) }
        assertThat(commands()).doesNotContain(NEXT)
        assertThat(commands()).doesNotContain(SEEK)
    }

    @Test
    fun `music ignores the seek mode`() {
        val repo = repository(ExternalSkipMode.SEEK_30, TRACK, elapsed = 100.0)
        run(repo) { externalSkip(PLAYER, forward = true) }
        assertThat(commands()).contains(NEXT)
        assertThat(commands()).doesNotContain(SEEK)
    }

    @Test
    fun `the app's own next ignores the seek mode`() {
        val repo = repository(ExternalSkipMode.SEEK_30, PODCAST_EPISODE, elapsed = 100.0)
        run(repo) { next(PLAYER) }
        assertThat(commands()).contains(NEXT)
        assertThat(commands()).doesNotContain(SEEK)
    }

    @Test
    fun `not for me leaves a podcast episode even in seek mode`() {
        val repo = repository(ExternalSkipMode.SEEK_30, PODCAST_EPISODE, elapsed = 100.0)
        run(repo) { skipWithoutSignal(PLAYER) }
        assertThat(commands()).contains(NEXT)
        assertThat(commands()).doesNotContain(SEEK)
    }

    private companion object {
        const val PLAYER = "p1"
        const val OTHER_PLAYER = "sendspin"
        const val SECOND_PLAYER = "p2"
        const val SEEK_LATENCY_MS = 50L
        const val PODCAST_EPISODE = "podcast_episode"
        const val AUDIOBOOK = "audiobook"
        const val TRACK = "track"
        const val NEXT = "players/cmd/next"
        const val PREVIOUS = "players/cmd/previous"
        const val SEEK = "players/cmd/seek"
    }
}
