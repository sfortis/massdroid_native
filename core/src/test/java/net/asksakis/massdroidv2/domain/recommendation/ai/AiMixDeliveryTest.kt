package net.asksakis.massdroidv2.domain.recommendation.ai

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.asksakis.massdroidv2.data.ai.AiClientException
import net.asksakis.massdroidv2.data.ai.AiError
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository.QueueFilterMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime
import kotlin.random.Random

class AiMixDeliveryTest {

    private val generator = mockk<AiMixGenerator>()
    private val music = mockk<MusicRepository>()
    private val players = mockk<PlayerRepository>(relaxed = true)
    private val delivery = AiMixDelivery(generator, music, players)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val request = AiMixRequest(0.5, recency(), 0L, LocalDateTime.of(2026, 12, 6, 21, 30), Random(1))

    private val tracks = ('A'..'H').map { mixTrack("Act $it", "Song $it", uri = "library://track/$it") }
    private fun ready(vararg indexes: Int): List<AiMixEvent> = indexes.map { AiMixEvent.TrackReady(tracks[it]) }
    private fun uris(vararg indexes: Int) = indexes.map { tracks[it].uri }

    /** A refusal: the server answered and did not take the list. */
    private val refused = MaApiException("bad item", 400)

    @Before
    fun setUp() {
        coEvery { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) } returns Unit
        every { players.prepareQueueFilterMode(any(), any(), any(), any()) } returns QueueFilterMode.NORMAL
        every { players.isGeneratedQueue(any(), any()) } returns true
        coEvery { generator.logMix(any()) } returns Unit
    }

    private val call = AiMixEvent.Call("s1", "model-x")

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun answer(events: Flow<AiMixEvent>) {
        every { generator.build(any()) } returns events
    }

    private fun run() = delivery.launch(scope, "queue", request)

    /** Runs a mix to its end and returns it with how it started. */
    private fun finished(): Pair<AiMixRun, AiMixStart> = runBlocking {
        withTimeout(10_000) {
            val run = run()
            val start = run.start.await()
            run.job.join()
            run to start
        }
    }

    private fun replaced(uris: List<String>) =
        coVerify(exactly = 1) { music.playMedia("queue", uris, "replace", any(), true, any()) }

    private fun appended(uri: String, times: Int = 1) =
        coVerify(exactly = times) { music.playMedia("queue", listOf(uri), "add", any(), true, any()) }

    @Test
    fun `playback starts with the first three tracks and the rest are appended in order`() {
        answer(flowOf(call, AiMixEvent.Header("dusk", "dusk"), *ready(0, 1, 2, 3, 4).toTypedArray(), AiMixEvent.Finished(5, true)))

        val (run, start) = finished()

        assertEquals(AiMixStart.Playing("dusk"), start)
        coVerifyOrder {
            players.prepareQueueFilterMode("queue", QueueFilterMode.AI_GENERATED, tracks.take(3), "dusk")
            music.playMedia("queue", uris(0, 1, 2), "replace", any(), true, any())
            players.commitQueueFilterMode("queue")
            music.playMedia("queue", uris(3), "add", any(), true, any())
            players.extendGeneratedQueue("queue", listOf(tracks[3]))
            music.playMedia("queue", uris(4), "add", any(), true, any())
            players.extendGeneratedQueue("queue", listOf(tracks[4]))
        }
        assertEquals(tracks.take(5), run.session.tracks)
        // The log holds what the queue took, with the theme and the model of the call.
        coVerify(exactly = 1) {
            generator.logMix(match { it.tracks == tracks.take(5) && it.theme == "dusk" && it.model == "model-x" && it.serverId == "s1" })
        }
    }

    @Test
    fun `an answer that ends with fewer than three tracks falls back and leaves the queue alone`() {
        for (complete in listOf(true, false)) {
            answer(flowOf(*ready(0, 1).toTypedArray(), AiMixEvent.Finished(2, complete)))
            val (run, start) = finished()
            assertEquals(AiMixStart.FellBack(AiMixFallBack.TOO_FEW), start)
            assertTrue(run.session.tracks.isEmpty())
        }
        coVerify(exactly = 0) { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) }
        verify(exactly = 0) { players.prepareQueueFilterMode(any(), any(), any(), any()) }
    }

    @Test
    fun `an answer with no playable track falls back and leaves the queue alone`() {
        answer(flowOf(call, AiMixEvent.Finished(0, true)))
        assertEquals(AiMixStart.FellBack(AiMixFallBack.NO_TRACKS), finished().second)
        coVerify(exactly = 0) { generator.logMix(any()) }
        coVerify(exactly = 0) { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) }
        verify(exactly = 0) { players.prepareQueueFilterMode(any(), any(), any(), any()) }
    }

    @Test
    fun `an engine that is off or has too little material falls back`() {
        answer(flowOf(AiMixEvent.Unavailable(AiMixUnavailable.NOT_CONFIGURED)))
        assertEquals(AiMixStart.FellBack(AiMixFallBack.NOT_CONFIGURED), finished().second)
        answer(flowOf(AiMixEvent.Unavailable(AiMixUnavailable.NOT_ENOUGH_MATERIAL)))
        assertEquals(AiMixStart.FellBack(AiMixFallBack.NOT_ENOUGH_MATERIAL), finished().second)
    }

    @Test
    fun `a model call that fails before any track falls back`() {
        answer(flow { throw AiClientException(AiError.Http(401, null)) })
        assertEquals(AiMixStart.FellBack(AiMixFallBack.CALL_FAILED), finished().second)
    }

    @Test
    fun `any other failure before the replace was sent falls back, because the queue is untouched`() {
        // A material query or the key store failing, not the model call.
        answer(flow { throw IllegalStateException("db") })
        assertEquals(AiMixStart.FellBack(AiMixFallBack.CALL_FAILED), finished().second)
        coVerify(exactly = 0) { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) }
    }

    @Test
    fun `a refused start is sent again one track at a time`() {
        coEvery { music.playMedia("queue", uris(0, 1, 2), "replace", any(), true, any()) } throws refused
        coEvery { music.playMedia("queue", uris(0), any(), any(), true, any()) } throws refused
        answer(flowOf(*ready(0, 1, 2).toTypedArray(), AiMixEvent.Finished(3, true)))

        val (run, start) = finished()

        assertEquals(AiMixStart.Playing(null), start)
        // The first track the server takes replaces the queue, the next one is added to it.
        coVerify(exactly = 1) { music.playMedia("queue", uris(1), "replace", any(), true, any()) }
        appended(tracks[2].uri)
        assertEquals(listOf(tracks[1], tracks[2]), run.session.tracks)
        // The list kept with the queue, which "Save mix" sends, holds only the tracks the server took.
        verify { players.prepareQueueFilterMode("queue", QueueFilterMode.AI_GENERATED, listOf(tracks[1], tracks[2]), any()) }
    }

    @Test
    fun `a start the server refuses for every track falls back and puts the queue mode back`() {
        coEvery { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) } throws refused
        answer(flowOf(call, *ready(0, 1, 2).toTypedArray(), AiMixEvent.Finished(3, true)))

        val (run, start) = finished()

        assertEquals(AiMixStart.FellBack(AiMixFallBack.REFUSED), start)
        verify(exactly = 1) { players.revertQueueFilterMode("queue", QueueFilterMode.NORMAL) }
        verify(exactly = 0) { players.commitQueueFilterMode(any()) }
        assertTrue(run.session.tracks.isEmpty())
        // The listener never heard these tracks, so the next prompt must not avoid them.
        coVerify(exactly = 0) { generator.logMix(any()) }
    }

    @Test
    fun `a start that gets no answer fails, is not sent again and leaves the queue mode as set`() {
        coEvery { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) } throws
            MaApiException("timed out", MaApiException.TIMEOUT_CODE)
        answer(flowOf(call, *ready(0, 1, 2, 3).toTypedArray(), AiMixEvent.Finished(4, true)))

        val (run, start) = finished()

        assertTrue("$start", start is AiMixStart.Failed)
        coVerify(exactly = 1) { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) }
        verify(exactly = 0) { players.revertQueueFilterMode(any(), any()) }
        // The tracks may be playing, so the cooldown and the next prompt have to know them.
        assertEquals(tracks.take(3), run.session.tracks)
        coVerify(exactly = 1) { generator.logMix(match { it.tracks == tracks.take(3) }) }
    }

    @Test
    fun `nothing is appended once the queue is no longer the mix`() {
        // The listener plays something else after the first append.
        every { players.isGeneratedQueue("queue", QueueFilterMode.AI_GENERATED) } returnsMany listOf(true, false)
        var read = 0
        answer(
            flow {
                for (event in ready(0, 1, 2, 3, 4, 5, 6)) {
                    read++
                    emit(event)
                }
            },
        )

        val (run, start) = finished()

        assertEquals(AiMixStart.Playing(null), start)
        appended(tracks[3].uri)
        appended(tracks[4].uri, times = 0)
        assertEquals(tracks.take(4), run.session.tracks)
        assertEquals("the model's answer is not read past the track that was refused", 5, read)
    }

    @Test
    fun `three failed appends in a row end the mix, fewer do not`() {
        val down = refused
        coEvery { music.playMedia("queue", uris(3), "add", any(), true, any()) } throws down
        coEvery { music.playMedia("queue", uris(5), "add", any(), true, any()) } throws down
        coEvery { music.playMedia("queue", uris(6), "add", any(), true, any()) } throws down
        coEvery { music.playMedia("queue", uris(7), "add", any(), true, any()) } throws down
        answer(flowOf(*ready(0, 1, 2, 3, 4, 5, 6, 7, 0).toTypedArray(), AiMixEvent.Finished(9, true)))

        val (run, _) = finished()

        // One failure, then a track that lands: the count starts again. Then three in a row.
        assertEquals(tracks.take(3) + tracks[4], run.session.tracks)
        appended(tracks[7].uri)
        appended(tracks[0].uri, times = 0)
        verify(exactly = 0) { players.extendGeneratedQueue("queue", listOf(tracks[3])) }
    }

    @Test
    fun `an append with no answer keeps the track as part of the mix and still counts as failed`() {
        val noAnswer = MaApiException("timed out", MaApiException.TIMEOUT_CODE)
        coEvery { music.playMedia("queue", uris(3), "add", any(), true, any()) } throws noAnswer
        coEvery { music.playMedia("queue", uris(4), "add", any(), true, any()) } throws noAnswer
        coEvery { music.playMedia("queue", uris(5), "add", any(), true, any()) } throws noAnswer
        answer(flowOf(*ready(0, 1, 2, 3, 4, 5, 6).toTypedArray(), AiMixEvent.Finished(7, true)))

        val (run, _) = finished()

        // The three tracks may be on the queue, so the queue check and the cooldown know them.
        assertEquals(tracks.take(6), run.session.tracks)
        verify(exactly = 1) { players.extendGeneratedQueue("queue", listOf(tracks[3])) }
        appended(tracks[6].uri, times = 0)
    }

    @Test
    fun `cancelling during the appends sends nothing more, and the session keeps what the queue took`() = runBlocking {
        val inAppend = CompletableDeferred<Unit>()
        coEvery { music.playMedia("queue", uris(4), "add", any(), true, any()) } coAnswers {
            inAppend.complete(Unit)
            awaitCancellation()
        }
        answer(flow { (listOf(call) + ready(0, 1, 2, 3, 4, 5, 6)).forEach { emit(it) } })
        val run = run()
        assertEquals(AiMixStart.Playing(null), withTimeout(10_000) { run.start.await() })
        withTimeout(10_000) { inAppend.await() }

        // What a new Smart Mix or Genre Radio does before it touches the queue.
        withTimeout(10_000) { run.job.cancelAndJoin() }

        assertEquals(tracks.take(4), run.session.tracks)
        verify(exactly = 0) { players.extendGeneratedQueue("queue", listOf(tracks[4])) }
        appended(tracks[5].uri, times = 0)
        appended(tracks[6].uri, times = 0)
        // The mix that was cut off is still logged, with the tracks the queue took.
        coVerify(exactly = 1) { generator.logMix(match { it.tracks == tracks.take(4) }) }
    }

    @Test
    fun `a failure after the replace was sent that is not the server's is reported as a failed start`() {
        // The mode commit failing, after the server took the list.
        every { players.commitQueueFilterMode(any()) } throws IllegalStateException("repository")
        answer(flowOf(*ready(0, 1, 2).toTypedArray(), AiMixEvent.Finished(3, true)))

        val start = finished().second

        assertTrue("$start", start is AiMixStart.Failed)
    }

    @Test
    fun `a run cancelled before the start reports that it stopped and touches nothing`() = runBlocking {
        answer(
            flow {
                emit(ready(0).single())
                awaitCancellation()
            },
        )
        val run = run()
        withTimeout(10_000) { run.job.cancelAndJoin() }
        assertEquals(AiMixStart.FellBack(AiMixFallBack.STOPPED), withTimeout(10_000) { run.start.await() })
        coVerify(exactly = 0) { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) }
    }

    @Test
    fun `a run cancelled before its first line ran still reports that it stopped`() = runBlocking {
        answer(flowOf(*ready(0, 1, 2).toTypedArray()))
        // A scope that is already cancelled: the job never runs any of its code.
        scope.cancel()
        val run = run()
        assertEquals(AiMixStart.FellBack(AiMixFallBack.STOPPED), withTimeout(10_000) { run.start.await() })
        coVerify(exactly = 0) { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) }
    }

    @Test
    fun `a run given up before its replace sends nothing`() = runBlocking {
        answer(
            flow {
                ready(0, 1).forEach { emit(it) }
                awaitCancellation()
            },
        )
        val run = run()
        delay(100)

        assertEquals(AiMixStart.FellBack(AiMixFallBack.STOPPED), withTimeout(10_000) { run.stopBeforeStart() })
        withTimeout(10_000) { run.job.join() }

        coVerify(exactly = 0) { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) }
        verify(exactly = 0) { players.prepareQueueFilterMode(any(), any(), any(), any()) }
    }

    /**
     * An answer whose third track arrives although the collector was cancelled, which is what
     * happens when the give-up lands while the delivery is already on its way into the start.
     */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class LateThirdTrack(
        private val events: List<AiMixEvent>,
        private val givenUp: CompletableDeferred<Unit>,
    ) : Flow<AiMixEvent> {
        val twoOut = CompletableDeferred<Unit>()
        override suspend fun collect(collector: FlowCollector<AiMixEvent>) {
            events.take(2).forEach { collector.emit(it) }
            twoOut.complete(Unit)
            withContext(NonCancellable) { givenUp.await() }
            events.drop(2).forEach { collector.emit(it) }
        }
    }

    @Test
    fun `a start that is reached after the run was given up sends nothing`() = runBlocking {
        val givenUp = CompletableDeferred<Unit>()
        val late = LateThirdTrack(ready(0, 1, 2, 3), givenUp)
        answer(late)
        val run = run()
        withTimeout(10_000) { late.twoOut.await() }

        val stopped = async { run.stopBeforeStart() }
        delay(100)
        givenUp.complete(Unit)

        assertEquals(AiMixStart.FellBack(AiMixFallBack.STOPPED), withTimeout(10_000) { stopped.await() })
        withTimeout(10_000) { run.job.join() }
        coVerify(exactly = 0) { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) }
        verify(exactly = 0) { players.prepareQueueFilterMode(any(), any(), any(), any()) }
    }

    @Test
    fun `a run given up while its replace is on the way reports what the server answered and goes on`() = runBlocking {
        val inReplace = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        coEvery { music.playMedia("queue", uris(0, 1, 2), "replace", any(), true, any()) } coAnswers {
            inReplace.complete(Unit)
            answered.await()
        }
        answer(flowOf(*ready(0, 1, 2, 3).toTypedArray(), AiMixEvent.Finished(4, true)))
        val run = run()
        withTimeout(10_000) { inReplace.await() }

        // The start timeout fires now.
        val stopped = async { run.stopBeforeStart() }
        delay(100)
        assertFalse("the answer of the replace is awaited", stopped.isCompleted)
        answered.complete(Unit)

        assertEquals(AiMixStart.Playing(null), withTimeout(10_000) { stopped.await() })
        withTimeout(10_000) { run.job.join() }
        verify(exactly = 1) { players.commitQueueFilterMode("queue") }
        verify(exactly = 0) { players.revertQueueFilterMode(any(), any()) }
        // The mix plays, so its appends are not cut off by the timeout.
        appended(tracks[3].uri)
    }

    @Test
    fun `a cancel while the replace is on the way does not report a stop for a list that plays`() = runBlocking {
        val inReplace = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        coEvery { music.playMedia("queue", uris(0, 1, 2), "replace", any(), true, any()) } coAnswers {
            inReplace.complete(Unit)
            answered.await()
        }
        answer(flowOf(call, *ready(0, 1, 2, 3).toTypedArray(), AiMixEvent.Finished(4, true)))
        val run = run()
        withTimeout(10_000) { inReplace.await() }

        run.job.cancel()
        answered.complete(Unit)
        withTimeout(10_000) { run.job.join() }

        assertEquals(AiMixStart.Playing(null), run.start.await())
        verify(exactly = 1) { players.commitQueueFilterMode("queue") }
        verify(exactly = 0) { players.revertQueueFilterMode(any(), any()) }
        assertEquals(tracks.take(3), run.session.tracks)
        appended(tracks[3].uri, times = 0)
        // The replace itself went out once and was not cut off by the cancel.
        coVerify(exactly = 1) { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { generator.logMix(match { it.tracks == tracks.take(3) }) }
    }

    @Test
    fun `the session is settled once`() {
        val session = AiMixSession()
        assertTrue(session.settle())
        assertFalse(session.settle())
    }

    @Test
    fun `a declined request is its own outcome, and nothing is sent or recorded`() {
        answer(flowOf(call, AiMixEvent.Declined))

        val (run, start) = finished()

        assertEquals(AiMixStart.FellBack(AiMixFallBack.NOT_MUSIC), start)
        assertTrue(run.session.tracks.isEmpty())
        coVerify(exactly = 0) { generator.logMix(any()) }
        coVerify(exactly = 0) { music.playMedia(any(), any<List<String>>(), any(), any(), any(), any()) }
        verify(exactly = 0) { players.prepareQueueFilterMode(any(), any(), any(), any()) }
    }

    @Test
    fun `the name goes to the queue, to the start and to the log`() {
        answer(flowOf(call, AiMixEvent.Header("Night Drive", "late night synths"), *ready(0, 1, 2).toTypedArray(), AiMixEvent.Finished(3, true)))

        val (_, start) = finished()

        assertEquals(AiMixStart.Playing("Night Drive"), start)
        verify { players.prepareQueueFilterMode("queue", QueueFilterMode.AI_GENERATED, tracks.take(3), "Night Drive") }
        coVerify { generator.logMix(match { it.name == "Night Drive" && it.theme == "late night synths" }) }
    }

    @Test
    fun `a mix whose answer named no set starts without a name`() {
        answer(flowOf(call, *ready(0, 1, 2).toTypedArray(), AiMixEvent.Finished(3, true)))

        assertEquals(AiMixStart.Playing(null), finished().second)
        verify { players.prepareQueueFilterMode("queue", QueueFilterMode.AI_GENERATED, tracks.take(3), null) }
    }
}
