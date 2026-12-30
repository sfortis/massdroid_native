package net.asksakis.massdroidv2.domain.recommendation

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.asksakis.massdroidv2.data.ai.AiMixSettings
import net.asksakis.massdroidv2.data.ai.AiMixSettingsStore
import net.asksakis.massdroidv2.data.ai.AiProviderPreset
import net.asksakis.massdroidv2.data.ai.AiReasoningEffort
import net.asksakis.massdroidv2.data.websocket.SessionEventBus
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.MixPlaybackOrchestrator.MixResult
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixDelivery
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixFallBack
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixRun
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixSession
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixStart
import net.asksakis.massdroidv2.domain.recommendation.ai.StartPhase
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * How Smart Mix and Genre Radio use the AI engine: when it is asked, when the classic engine
 * builds the mix instead, and when no second mix may be sent. The delivery is a fake, and the
 * classic engine runs on empty mocks, so only the decision between the two is tested here.
 */
class AiMixOrchestrationTest {

    private val delivery = mockk<AiMixDelivery>()
    private val aiSettings = mockk<AiMixSettingsStore>()
    private val aiFailure = MixResult.Failed("Failed to start the AI mix")

    /** The classic engine, stubbed to build a mix that is long enough to play. */
    private val classicTracks = (1..40).map {
        Track(itemId = "$it", provider = "library", name = "Song $it", uri = "library://track/$it", artistNames = "Act $it")
    }
    private val seedGenerator = mockk<SeedTrackMixGenerator>(relaxed = true).also {
        coEvery { it.buildSmartMix(any(), any(), any()) } returns SeedTrackMixGenerator.SeedMixResult(classicTracks, emptySet())
    }

    private fun assertClassicMixPlayed(result: MixResult, afterAiFallback: Boolean) {
        assertTrue("$result", result is MixResult.Played)
        assertEquals(afterAiFallback, (result as MixResult.Played).afterAiFallback)
    }

    private fun orchestrator(aiOn: Boolean = true): MixPlaybackOrchestrator {
        every { aiSettings.settings } returns
            flowOf(AiMixSettings(aiOn, AiProviderPreset.OPENAI, "https://api.example/v1", "model-x", AiReasoningEffort.MEDIUM, true))
        val settings = mockk<SettingsRepository>(relaxed = true) {
            every { smartMixVariety } returns flowOf(0.5f)
            every { smartMixDiscovery } returns flowOf(0.5f)
            every { smartMixLength } returns flowOf(0.5f)
            every { smartMixStrictness } returns flowOf(0.5f)
            every { smartListeningEnabled } returns flowOf(false)
            every { recentMixTrackUris } returns flowOf(emptyList())
            every { recentMixArtistKeys } returns flowOf(emptyList())
            every { recentMixGenres } returns flowOf(emptyList())
            every { recentSeedClusterGenres } returns flowOf(emptyList())
        }
        val eventBus = mockk<SessionEventBus>(relaxed = true) {
            every { resets } returns MutableSharedFlow()
        }
        val inputs = MixInputs(mockk(relaxed = true), settings, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        return MixPlaybackOrchestrator(
            playerRepository = mockk(relaxed = true),
            seedTrackMixGenerator = seedGenerator,
            sessionEventBus = eventBus,
            aiMixSettingsStore = aiSettings,
            aiMixDelivery = delivery,
            inputs = inputs,
            cooldowns = MixCooldowns(settings),
            delivery = MixQueueDelivery(mockk(relaxed = true), mockk(relaxed = true)),
            genreMixBuilder = mockk(relaxed = true) {
                coEvery { buildGenreSmartMixTracks() } returns SmartMixResult(emptyList(), null)
            },
            serverRadio = mockk(relaxed = true) {
                every { candidates(any()) } returns ServerGenreRadio.Candidates(emptyList(), strictCount = 0, broadCount = 0)
            },
        )
    }

    /** A run as the delivery hands it out. With no [start] it never starts by itself. */
    private fun aiRun(start: AiMixStart? = null, phase: StartPhase = StartPhase.WAITING): AiMixRun {
        val job = Job()
        val started = CompletableDeferred<AiMixStart>()
        if (start != null) started.complete(start)
        job.invokeOnCompletion { started.complete(AiMixStart.FellBack(AiMixFallBack.STOPPED)) }
        return AiMixRun(job, started, AiMixSession(), AtomicReference(phase)).also {
            every { delivery.launch(any(), any(), any()) } returns it
        }
    }

    @Test
    fun `with the engine off only the classic engine runs`() = runTest {
        val result = orchestrator(aiOn = false).playSmartMix("queue")

        verify(exactly = 0) { delivery.launch(any(), any(), any()) }
        assertClassicMixPlayed(result, afterAiFallback = false)
    }

    @Test
    fun `a settings read that fails does not fail the Smart Mix`() = runTest {
        val orchestrator = orchestrator()
        every { aiSettings.settings } returns flow { throw IllegalStateException("store") }

        val result = orchestrator.playSmartMix("queue")

        verify(exactly = 0) { delivery.launch(any(), any(), any()) }
        assertClassicMixPlayed(result, afterAiFallback = false)
    }

    @Test
    fun `an AI mix that plays ends the call, and no classic mix is built`() = runTest {
        aiRun(AiMixStart.Playing(null))
        assertEquals(MixResult.AiStarted(), orchestrator().playSmartMix("queue"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an AI mix that does not start in time is given up and the classic engine answers in the same call`() = runTest {
        val run = aiRun()

        val result = orchestrator().playSmartMix("queue")

        assertEquals("the wait was the start timeout", MixPlaybackOrchestrator.AI_MIX_START_TIMEOUT_MS, testScheduler.currentTime)
        assertTrue("the run was stopped", run.job.isCancelled)
        assertClassicMixPlayed(result, afterAiFallback = true)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `at the timeout a run whose replace is on the way is not cancelled, and its answer decides`() = runTest {
        val run = aiRun(phase = StartPhase.SENDING)
        val started = run.start as CompletableDeferred<AiMixStart>
        val call = async { orchestrator().playSmartMix("queue") }

        testScheduler.advanceTimeBy(MixPlaybackOrchestrator.AI_MIX_START_TIMEOUT_MS + 1_000)
        testScheduler.runCurrent()
        assertFalse("the call waits for the answer of the replace", call.isCompleted)
        assertFalse(run.job.isCancelled)
        started.complete(AiMixStart.Playing(null))
        val result = call.await()

        assertEquals(MixResult.AiStarted(), result)
    }

    @Test
    fun `a start that failed after the replace was sent is reported, and no classic mix is sent after it`() = runTest {
        aiRun(AiMixStart.Failed(IllegalStateException("no answer")))
        assertEquals(aiFailure, orchestrator().playSmartMix("queue"))
    }

    @Test
    fun `an AI mix that gave no mix falls back to the classic engine`() = runTest {
        aiRun(AiMixStart.FellBack(AiMixFallBack.CALL_FAILED))

        val result = orchestrator().playSmartMix("queue")

        assertClassicMixPlayed(result, afterAiFallback = true)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a replace the server refused after the timeout falls back to the classic engine`() = runTest {
        val run = aiRun(phase = StartPhase.SENDING)
        val call = async { orchestrator().playSmartMix("queue") }
        testScheduler.advanceTimeBy(MixPlaybackOrchestrator.AI_MIX_START_TIMEOUT_MS + 1_000)
        testScheduler.runCurrent()

        (run.start as CompletableDeferred<AiMixStart>).complete(AiMixStart.FellBack(AiMixFallBack.REFUSED))

        assertClassicMixPlayed(call.await(), afterAiFallback = true)
    }

    @Test
    fun `a failed start does not build a classic mix`() = runTest {
        aiRun(AiMixStart.Failed(IllegalStateException("no answer")))
        orchestrator().playSmartMix("queue")
        coVerify(exactly = 0) { seedGenerator.buildSmartMix(any(), any(), any()) }
    }

    /** True when the orchestrator owns [run]: the next build, which settles the running AI mix, cancels it. */
    private suspend fun isOwned(orchestrator: MixPlaybackOrchestrator, run: AiMixRun): Boolean {
        withContext(Dispatchers.Default) { withTimeout(30_000) { orchestrator.playGenreRadio("queue", "ambient") } }
        return run.job.isCancelled
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a caller that leaves during the wait stops a run that has not sent its replace`() = runTest {
        val run = aiRun()
        val call = async { orchestrator().playSmartMix("queue") }
        testScheduler.advanceTimeBy(5_000)
        testScheduler.runCurrent()

        call.cancelAndJoin()

        assertTrue(run.job.isCancelled)
        coVerify(exactly = 0) { seedGenerator.buildSmartMix(any(), any(), any()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a caller that leaves during the wait still hands a mix that plays to the orchestrator`() = runTest {
        val orchestrator = orchestrator()
        val run = aiRun(phase = StartPhase.SENDING)
        val call = async { orchestrator.playSmartMix("queue") }
        testScheduler.advanceTimeBy(5_000)
        testScheduler.runCurrent()

        call.cancel()
        testScheduler.runCurrent()
        assertFalse("the answer of the replace is awaited", call.isCompleted)
        (run.start as CompletableDeferred<AiMixStart>).complete(AiMixStart.Playing(null))
        call.join()

        assertTrue("the appends go on", run.job.isActive)
        assertTrue("the next build can stop them", isOwned(orchestrator, run))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a caller that leaves after the timeout, while the replace is on the way, still hands the mix over`() = runTest {
        val orchestrator = orchestrator()
        val run = aiRun(phase = StartPhase.SENDING)
        val call = async { orchestrator.playSmartMix("queue") }
        testScheduler.advanceTimeBy(MixPlaybackOrchestrator.AI_MIX_START_TIMEOUT_MS + 1_000)
        testScheduler.runCurrent()

        // An account reset or the end of the caller's scope, in the window after the timeout.
        call.cancel()
        testScheduler.runCurrent()
        assertFalse("the answer of the replace is awaited", call.isCompleted)
        (run.start as CompletableDeferred<AiMixStart>).complete(AiMixStart.Playing(null))
        call.join()

        assertTrue("the appends go on", run.job.isActive)
        assertTrue("the next build can stop them", isOwned(orchestrator, run))
    }

    @Test
    fun `a Genre Radio stops the appends of a running AI mix before it builds`() {
        val orchestrator = orchestrator()
        val run = aiRun(AiMixStart.Playing(null))
        runBlocking {
            withTimeout(30_000) {
                assertEquals(MixResult.AiStarted(), orchestrator.playSmartMix("queue"))
                assertTrue("the appends go on after the call", run.job.isActive)

                orchestrator.playGenreRadio("queue", "ambient")
            }
        }
        assertTrue(run.job.isCancelled)
    }

    @Test
    fun `a second Smart Mix stops the appends of the first AI mix`() {
        val orchestrator = orchestrator()
        val first = aiRun(AiMixStart.Playing(null))
        runBlocking {
            withTimeout(30_000) {
                orchestrator.playSmartMix("queue")
                aiRun(AiMixStart.Playing(null))
                orchestrator.playSmartMix("queue")
            }
        }
        assertTrue(first.job.isCancelled)
    }

    private val request = "trip hop like Massive Attack"

    private fun noClassicMix() = coVerify(exactly = 0) { seedGenerator.buildSmartMix(any(), any(), any()) }

    @Test
    fun `a described mix reaches the AI engine with its request, and the name and the request are kept when it plays`() = runTest {
        aiRun(AiMixStart.Playing("Night Drive"))
        coEvery { aiSettings.addRecentRequest(any()) } returns Unit

        val result = orchestrator().playSmartMix("queue", request = request)

        assertEquals(MixResult.AiStarted("Night Drive"), result)
        verify { delivery.launch(any(), "queue", match { it.described == request }) }
        coVerify(exactly = 1) { aiSettings.addRecentRequest(request) }
    }

    @Test
    fun `a mix without a request stores no request`() = runTest {
        aiRun(AiMixStart.Playing("Night Drive"))

        assertEquals(MixResult.AiStarted("Night Drive"), orchestrator().playSmartMix("queue"))

        verify { delivery.launch(any(), "queue", match { it.described == null }) }
        coVerify(exactly = 0) { aiSettings.addRecentRequest(any()) }
    }

    @Test
    fun `a request that is not about music is declined, with no classic mix and nothing kept`() = runTest {
        aiRun(AiMixStart.FellBack(AiMixFallBack.NOT_MUSIC))

        assertEquals(MixResult.AiDeclined, orchestrator().playSmartMix("queue", request = "what is the capital of France"))

        noClassicMix()
        coVerify(exactly = 0) { aiSettings.addRecentRequest(any()) }
    }

    @Test
    fun `a described mix that gave no mix is an error, never a classic mix`() = runTest {
        val expected = mapOf(
            AiMixFallBack.CALL_FAILED to "The AI mix could not be built. Try again.",
            AiMixFallBack.REFUSED to "The AI mix could not be built. Try again.",
            AiMixFallBack.NO_TRACKS to "Found too few tracks for this request.",
            AiMixFallBack.TOO_FEW to "Found too few tracks for this request.",
            AiMixFallBack.NOT_CONFIGURED to "The AI mix is not set up. Check the AI settings.",
        )
        for ((reason, message) in expected) {
            aiRun(AiMixStart.FellBack(reason))
            val result = orchestrator().playSmartMix("queue", request = request)
            assertEquals("$reason", MixResult.Failed(message), result)
        }
        noClassicMix()
        coVerify(exactly = 0) { aiSettings.addRecentRequest(any()) }
    }

    @Test
    fun `a request that is empty once cleaned starts nothing`() = runTest {
        val result = orchestrator().playSmartMix("queue", request = " \"\u201C\\ ")

        assertEquals(MixResult.AiDeclined, result)
        verify(exactly = 0) { delivery.launch(any(), any(), any()) }
        noClassicMix()
    }

    @Test
    fun `a described mix reaches the engine and the recent requests cleaned`() = runTest {
        aiRun(AiMixStart.Playing(null))
        coEvery { aiSettings.addRecentRequest(any()) } returns Unit

        orchestrator().playSmartMix("queue", request = "  greek\ndisco \"80s\"  ")

        verify { delivery.launch(any(), any(), match { it.described == "greek disco 80s" }) }
        coVerify { aiSettings.addRecentRequest("greek disco 80s") }
    }

    @Test
    fun `a described mix with the engine off is an error, and neither engine runs`() = runTest {
        val result = orchestrator(aiOn = false).playSmartMix("queue", request = request)

        assertEquals(MixResult.Failed("The AI mix is not set up. Check the AI settings."), result)
        verify(exactly = 0) { delivery.launch(any(), any(), any()) }
        noClassicMix()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a described mix that does not start in time is given up with a timeout, and no classic mix is built`() = runTest {
        val run = aiRun()

        val result = orchestrator().playSmartMix("queue", request = request)

        assertEquals(MixResult.StartTimeout, result)
        assertEquals("the longer wait of a described mix", MixPlaybackOrchestrator.DESCRIBED_MIX_START_TIMEOUT_MS, testScheduler.currentTime)
        assertTrue("the run was stopped", run.job.isCancelled)
        noClassicMix()
    }

    @Test
    fun `a request that cannot be stored does not fail the mix`() = runTest {
        aiRun(AiMixStart.Playing(null))
        coEvery { aiSettings.addRecentRequest(any()) } throws java.io.IOException("disk")

        assertEquals(MixResult.AiStarted(null), orchestrator().playSmartMix("queue", request = request))
    }
}
