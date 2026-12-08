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
        return MixPlaybackOrchestrator(
            musicRepository = mockk(relaxed = true),
            musicBrainzGenreResolver = mockk(relaxed = true),
            playerRepository = mockk(relaxed = true),
            settingsRepository = settings,
            playHistoryRepository = mockk(relaxed = true),
            smartListeningRepository = mockk(relaxed = true),
            seedTrackMixGenerator = seedGenerator,
            mixEngine = mockk(relaxed = true),
            genreRepository = mockk(relaxed = true),
            sessionEventBus = eventBus,
            aiMixSettingsStore = aiSettings,
            aiMixDelivery = delivery,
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
        aiRun(AiMixStart.Playing)
        assertEquals(MixResult.AiStarted, orchestrator().playSmartMix("queue"))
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
        started.complete(AiMixStart.Playing)
        val result = call.await()

        assertEquals(MixResult.AiStarted, result)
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
        (run.start as CompletableDeferred<AiMixStart>).complete(AiMixStart.Playing)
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
        (run.start as CompletableDeferred<AiMixStart>).complete(AiMixStart.Playing)
        call.join()

        assertTrue("the appends go on", run.job.isActive)
        assertTrue("the next build can stop them", isOwned(orchestrator, run))
    }

    @Test
    fun `a Genre Radio stops the appends of a running AI mix before it builds`() {
        val orchestrator = orchestrator()
        val run = aiRun(AiMixStart.Playing)
        runBlocking {
            withTimeout(30_000) {
                assertEquals(MixResult.AiStarted, orchestrator.playSmartMix("queue"))
                assertTrue("the appends go on after the call", run.job.isActive)

                orchestrator.playGenreRadio("queue", "ambient")
            }
        }
        assertTrue(run.job.isCancelled)
    }

    @Test
    fun `a second Smart Mix stops the appends of the first AI mix`() {
        val orchestrator = orchestrator()
        val first = aiRun(AiMixStart.Playing)
        runBlocking {
            withTimeout(30_000) {
                orchestrator.playSmartMix("queue")
                aiRun(AiMixStart.Playing)
                orchestrator.playSmartMix("queue")
            }
        }
        assertTrue(first.job.isCancelled)
    }
}
