package net.asksakis.massdroidv2.domain.recommendation.ai

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import net.asksakis.massdroidv2.data.ai.AiClientException
import net.asksakis.massdroidv2.data.ai.AiConnection
import net.asksakis.massdroidv2.data.ai.AiError
import net.asksakis.massdroidv2.data.ai.AiMixSettings
import net.asksakis.massdroidv2.data.ai.AiMixSettingsStore
import net.asksakis.massdroidv2.data.ai.AiProviderPreset
import net.asksakis.massdroidv2.data.ai.AiReasoningEffort
import net.asksakis.massdroidv2.data.ai.AiTextRequest
import net.asksakis.massdroidv2.data.ai.OpenAiCompatClient
import net.asksakis.massdroidv2.data.ai.db.AiCacheDao
import net.asksakis.massdroidv2.data.ai.db.AiMixLogEntity
import net.asksakis.massdroidv2.domain.recommendation.seedTrackInjectCount
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime
import kotlin.random.Random

class AiMixGeneratorTest {

    private val now = 1_800_000_000_000L
    private val store = mockk<AiMixSettingsStore>()
    private val client = mockk<OpenAiCompatClient>()
    private val materialBuilder = mockk<AiMixMaterialBuilder>()
    private val resolver = mockk<AiTrackResolver>()
    private val music = mockk<MusicRepository>()
    private val dao = mockk<AiCacheDao>(relaxed = true)
    private val catalog = mockk<AiArtistCatalog>()
    private val history = mockk<PlayHistoryRepository>()
    private val json = Json { ignoreUnknownKeys = true }
    private val libraryTools = AiMixLibraryTools(music, history, catalog, json)
    private val generator = AiMixGenerator(store, client, materialBuilder, resolver, catalog, libraryTools, music, dao, json)

    private val material = AiMixMaterial(
        tracks = (1..7).map { materialTrack("$it") } + materialTrack("played", MaterialSource.PLAYED),
        dislikedArtists = emptyList(),
        recentMixes = emptyList(),
    )

    private fun settings(enabled: Boolean = true, effort: AiReasoningEffort = AiReasoningEffort.LOW) =
        AiMixSettings(enabled, AiProviderPreset.OPENAI, "https://api.example/v1", "model-x", effort, hasApiKey = true)

    private val aiConnection = AiConnection(AiProviderPreset.OPENAI, "https://api.example/v1", "key")

    private fun pick(artist: String, title: String = "Song of $artist") = """{"artist": "$artist", "title": "$title"}"""

    private fun answer(lines: Flow<String>) {
        every { client.streamText(any(), any(), any()) } returns lines
    }

    private fun build(discovery: Double = 0.5, recentUris: Set<String> = emptySet()) =
        generator.build(AiMixRequest(discovery, recency(recentUris = recentUris), now, LocalDateTime.of(2026, 12, 6, 21, 30), Random(1)))

    private fun events(discovery: Double = 0.5, recentUris: Set<String> = emptySet()) =
        runBlocking { withTimeout(10_000) { build(discovery, recentUris).toList() } }

    private fun uriOf(artist: String) = mixTrack(artist, "Song of $artist").uri

    private fun List<AiMixEvent>.titles() = filterIsInstance<AiMixEvent.TrackReady>().map { it.track.name }

    @Before
    fun setUp() {
        every { store.settings } returns flowOf(settings())
        coEvery { store.connectionFor(any()) } returns aiConnection
        every { music.serverId() } returns "s1"
        coEvery { materialBuilder.build(any(), any(), any(), any()) } returns material
        coEvery { resolver.resolve(any(), any(), any(), any(), any()) } answers { mixTrack(secondArg(), thirdArg()) }
        coEvery { catalog.list(any(), any(), any(), any()) } returns emptyList()
    }

    @Test
    fun `the call, the theme and the tracks come out in the model's order, and building logs nothing`() {
        answer(flowOf("```json", """{"theme": "late night synths"}""", pick("A"), "some prose", pick("B"), pick("C"), "```"))

        val events = events()

        assertEquals(AiMixEvent.Call("s1", "model-x"), events.first())
        assertEquals(AiMixEvent.Header("late night synths", "late night synths"), events[1])
        assertEquals(listOf("Song of A", "Song of B", "Song of C"), events.titles())
        assertEquals(AiMixEvent.Finished(delivered = 3, complete = true), events.last())
        // The log is written by whoever puts the tracks on a queue, with what the queue took.
        coVerify(exactly = 0) { dao.logMix(any(), any()) }
    }

    private fun mixLog(serverId: String? = "s1", tracks: List<String> = listOf("A", "B", "A")) =
        AiMixLog(serverId, "model-x", "Night Drive", "late night synths", tracks.map { mixTrack(it, "Song of $it", uri = "u/$it") }, 4_200L, now)

    @Test
    fun `a mix put on a queue is logged with its tracks, and expired search results are removed`() {
        val logged = slot<AiMixLogEntity>()
        coEvery { dao.logMix(capture(logged), any()) } returns Unit

        runBlocking { generator.logMix(mixLog()) }

        assertEquals("s1", logged.captured.serverId)
        assertEquals("model-x", logged.captured.model)
        assertEquals("late night synths", logged.captured.theme)
        assertEquals(listOf("A", "B"), logged.captured.artists)
        assertEquals(listOf("u/A", "u/B", "u/A"), logged.captured.uris)
        assertEquals(4_200L, logged.captured.callMs)
        coVerify(exactly = 1) { dao.deleteExpiredResolutions(any(), any()) }
    }

    @Test
    fun `nothing is logged with no tracks, with no known server, or after the app moved to another server`() {
        runBlocking {
            generator.logMix(mixLog(tracks = emptyList()))
            generator.logMix(mixLog(serverId = null))
            every { music.serverId() } returns "s2"
            generator.logMix(mixLog())
        }
        coVerify(exactly = 0) { dao.logMix(any(), any()) }
    }

    @Test
    fun `a mix that ended while the app was disconnected is still logged`() {
        every { music.serverId() } returns null
        runBlocking { generator.logMix(mixLog()) }
        coVerify(exactly = 1) { dao.logMix(match { it.serverId == "s1" }, any()) }
    }

    @Test
    fun `a mix log that cannot be written does not fail the caller`() {
        coEvery { dao.logMix(any(), any()) } throws IllegalStateException("db")
        runBlocking { generator.logMix(mixLog()) }
    }

    @Test
    fun `the mix ends at its length and the model call is cancelled`() {
        // The answer never ends by itself, so the test returns only if the call is cancelled.
        var sent = 0
        answer(flow { while (true) emit(pick("Act ${sent++}")) })
        val events = events()
        assertEquals(AiMixGenerator.MIX_LENGTH, events.titles().size)
        assertEquals(AiMixEvent.Finished(AiMixGenerator.MIX_LENGTH, complete = true), events.last())
        // Past the last track: two picks in the buffer, one being waited for and one being handed over.
        assertTrue("only a few lines are read ahead, read $sent", sent <= AiMixGenerator.MIX_LENGTH + 5)
    }

    @Test
    fun `tracks that are not found or not allowed leave no gap`() {
        coEvery { resolver.resolve(any(), "Missing", any(), any(), any()) } returns null
        answer(flowOf(pick("A"), pick("Missing"), pick("A", "Second by A"), pick("B")))
        assertEquals(listOf("Song of A", "Song of B"), events().titles())
    }

    @Test
    fun `a slow search does not change the order`() {
        coEvery { resolver.resolve(any(), "Slow", any(), any(), any()) } coAnswers {
            delay(200)
            mixTrack("Slow", "Song of Slow")
        }
        answer(flowOf(pick("Slow"), pick("B"), pick("C")))
        assertEquals(listOf("Song of Slow", "Song of B", "Song of C"), events().titles())
    }

    @Test
    fun `an own track is used without a search, up to the share Discovery allows`() {
        answer(flowOf(pick("Own 1", "Song 1"), pick("Own 2", "Song 2"), pick("Own 3", "Song 3"), pick("Own 4", "Song 4"), pick("B")))
        val allowed = seedTrackInjectCount(0.0, AiMixGenerator.MIX_LENGTH)
        assertTrue("the test needs a share below four", allowed in 1..3)

        val tracks = events(discovery = 0.0).filterIsInstance<AiMixEvent.TrackReady>().map { it.track }

        assertEquals((1..allowed).map { "library://track/own-$it" } + "library://track/B/Song of B", tracks.map { it.uri })
        coVerify(exactly = 0) { resolver.resolve(any(), match { it.startsWith("Own") }, any(), any(), any()) }
    }

    @Test
    fun `at full Discovery no own track is used, and a taste-only track never is`() {
        answer(flowOf(pick("Own 1", "Song 1"), pick("Own played", "Song played"), pick("B")))
        assertEquals(listOf("Song of B"), events(discovery = 1.0).titles())
    }

    @Test
    fun `a call that fails before any track fails the mix`() {
        answer(flow { throw AiClientException(AiError.Http(401, null)) })
        try {
            events()
            fail("expected the failure of the call")
        } catch (e: AiClientException) {
            assertEquals(AiError.Http(401, null), e.error)
        }
    }

    @Test
    fun `an answer that breaks after some tracks ends the mix with them`() {
        answer(
            flow {
                emit(pick("A"))
                emit(pick("B"))
                throw AiClientException(AiError.Http(500, null))
            },
        )
        val events = events()
        assertEquals(listOf("Song of A", "Song of B"), events.titles())
        assertEquals(AiMixEvent.Finished(delivered = 2, complete = false), events.last())
    }

    @Test
    fun `with no known server the mix is still built`() {
        every { music.serverId() } returns null
        answer(flowOf(pick("A")))
        val events = events()
        assertEquals(AiMixEvent.Call(null, "model-x"), events.first())
        assertEquals(listOf("Song of A"), events.titles())
    }

    @Test
    fun `a disabled engine makes no call`() {
        every { store.settings } returns flowOf(settings(enabled = false))
        assertEquals(listOf(AiMixEvent.Unavailable(AiMixUnavailable.NOT_CONFIGURED)), events())
        coVerify(exactly = 0) { materialBuilder.build(any(), any(), any(), any()) }
    }

    @Test
    fun `thin material is filled from the server's favorites`() {
        val thin = material.copy(tracks = material.tracks.take(3))
        val extra = slot<List<MaterialCandidate>>()
        coEvery { materialBuilder.build(any(), any(), any(), emptyList()) } returns thin
        coEvery { materialBuilder.build(any(), any(), any(), capture(extra)) } answers {
            if (extra.captured.isEmpty()) thin else material
        }
        coEvery { music.getTracks(limit = 50, orderBy = "random", favoriteOnly = true) } returns listOf(mixTrack("Fav", "Loved"))
        answer(flowOf(pick("A")))

        assertEquals(listOf("Song of A"), events().titles())
        assertEquals(listOf("Loved"), extra.captured.map { it.title })
        assertEquals(MaterialSource.LIKED, extra.captured.single().source)
    }

    @Test
    fun `too little material even with the favorites makes no call`() {
        coEvery { materialBuilder.build(any(), any(), any(), any()) } returns material.copy(tracks = material.tracks.take(3))
        coEvery { music.getTracks(limit = 50, orderBy = "random", favoriteOnly = true) } returns emptyList()
        assertEquals(listOf(AiMixEvent.Unavailable(AiMixUnavailable.NOT_ENOUGH_MATERIAL)), events())
        assertFalse(events().any { it is AiMixEvent.TrackReady })
    }

    @Test
    fun `a described mix is built with too little material, and with none`() {
        coEvery { music.getTracks(limit = 50, orderBy = "random", favoriteOnly = true) } returns emptyList()
        for (tracks in listOf(material.tracks.take(3), emptyList())) {
            coEvery { materialBuilder.build(any(), any(), any(), any()) } returns material.copy(tracks = tracks)
            answer(flowOf(pick("A")))
            assertEquals(listOf("Song of A"), describedEvents().titles())
        }
    }

    @Test
    fun `a theme stated after the first tracks is still given out, once`() {
        answer(flowOf(pick("A"), """{"theme": "late"}""", pick("B"), """{"theme": "second"}"""))
        val events = events()
        assertEquals(listOf(AiMixEvent.Header("late", "late")), events.filterIsInstance<AiMixEvent.Header>())
        assertEquals(listOf("Song of A", "Song of B"), events.titles())
    }

    @Test
    fun `an answer sent as one array on one line gives its tracks in order`() {
        answer(flowOf("[${pick("A")}, ${pick("B")}, ${pick("C")}]"))
        assertEquals(listOf("Song of A", "Song of B", "Song of C"), events().titles())
    }

    @Test
    fun `an answer with no playable track ends with nothing delivered`() {
        coEvery { resolver.resolve(any(), any(), any(), any(), any()) } returns null
        answer(flowOf(pick("A"), pick("B")))
        assertEquals(listOf(AiMixEvent.Call("s1", "model-x"), AiMixEvent.Finished(delivered = 0, complete = true)), events())
    }

    @Test
    fun `picks have a short budget until the start tracks are out, and none after`() {
        val budgets = mutableListOf<Long?>()
        coEvery { resolver.resolve(any(), any(), any(), any(), any()) } answers {
            budgets += arg<Long?>(4)
            mixTrack(secondArg(), thirdArg())
        }
        // Each line waits for the tracks before it, so the budget of a pick is decided on what is out.
        answer(
            flow {
                for (act in 'A'..'H') {
                    emit(pick("$act"))
                    delay(100)
                }
            },
        )
        events()
        val start = AiMixGenerator.START_TRACKS
        assertEquals(List(start) { AiMixGenerator.START_PICK_BUDGET_MS }, budgets.take(start))
        assertEquals(listOf<Long?>(null, null, null), budgets.takeLast(3))
    }

    @Test
    fun `favorites join the material with every artist they credit`() {
        val thin = material.copy(tracks = material.tracks.take(3))
        val extra = slot<List<MaterialCandidate>>()
        coEvery { materialBuilder.build(any(), any(), any(), capture(extra)) } answers { if (extra.captured.isEmpty()) thin else material }
        val favorite = mixTrack("Main, Guest Act", "Loved").copy(
            primaryArtistName = "Main",
            artistUris = listOf("library://artist/1", "library://artist/2"),
        )
        coEvery { music.getTracks(limit = 50, orderBy = "random", favoriteOnly = true) } returns listOf(favorite)
        answer(flowOf(pick("A")))
        events()
        assertEquals(listOf("Main", "Guest Act"), extra.captured.single().creditedNames)
        assertEquals(listOf("library://artist/1", "library://artist/2"), extra.captured.single().creditedUris)
    }

    @Test
    fun `a collector that leaves cancels the searches that are still running`() {
        val slowStarted = CompletableDeferred<Unit>()
        val slowEnded = CompletableDeferred<Unit>()
        coEvery { resolver.resolve(any(), "A", any(), any(), any()) } coAnswers {
            // The first track comes out only once the second search runs, so the collector leaves during it.
            slowStarted.await()
            mixTrack("A", "Song of A")
        }
        coEvery { resolver.resolve(any(), "Slow", any(), any(), any()) } coAnswers {
            slowStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                slowEnded.complete(Unit)
            }
        }
        answer(
            flow {
                emit(pick("A"))
                emit(pick("Slow"))
                awaitCancellation()
            },
        )
        runBlocking {
            withTimeout(10_000) {
                build().first { it is AiMixEvent.TrackReady }
                slowEnded.await()
            }
        }
    }

    private fun describedEvents(
        request: String = "trip hop like Massive Attack",
        recentUris: Set<String> = emptySet(),
    ) = runBlocking {
        withTimeout(10_000) {
            generator.build(
                AiMixRequest(
                    0.5, recency(recentUris = recentUris), now, LocalDateTime.of(2026, 12, 6, 21, 30), Random(1), described = request,
                ),
            ).toList()
        }
    }

    private val refusedLine = """{"refused": true}"""

    @Test
    fun `the name comes out with the theme, and a set without a name is named after its theme`() {
        answer(flowOf("""{"name": "Night Drive", "theme": "late night synths"}""", pick("A")))
        assertEquals(AiMixEvent.Header("Night Drive", "late night synths"), events()[1])

        answer(flowOf("""{"theme": "late night synths"}""", pick("A")))
        assertEquals(AiMixEvent.Header("late night synths", "late night synths"), events()[1])
    }

    @Test
    fun `a described mix sends the request in the prompt, cleaned`() {
        val sent = slot<net.asksakis.massdroidv2.data.ai.AiTextRequest>()
        every { client.streamText(any(), capture(sent), any()) } returns flowOf(pick("A"))

        describedEvents("trip hop\" \nlike Tricky")

        assertTrue(sent.captured.userPrompt.contains("\"trip hop like Tricky\"\n"))
    }

    @Test
    fun `a refusal alone declines the described mix and nothing is searched`() {
        answer(flowOf(refusedLine))

        assertEquals(listOf(AiMixEvent.Call("s1", "model-x"), AiMixEvent.Declined), describedEvents())
        coVerify(exactly = 0) { resolver.resolve(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a refusal followed by tracks wins, and the tracks are never read`() {
        answer(flowOf("""{"name": "Fake", "theme": "fake"}""", refusedLine, pick("A"), pick("B")))

        val events = describedEvents()

        assertEquals(AiMixEvent.Declined, events.last())
        assertTrue(events.titles().isEmpty())
        coVerify(exactly = 0) { resolver.resolve(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a refusal before playback could start declines, also after an accepted track`() {
        answer(flowOf(pick("A"), refusedLine, pick("B")))

        assertEquals(AiMixEvent.Declined, describedEvents().last())
    }

    @Test
    fun `a refusal after the start is ignored, and the mix ends with its tracks`() {
        answer(flowOf(pick("A"), pick("B"), pick("C"), refusedLine, pick("D")))

        val events = describedEvents()

        assertEquals(listOf("Song of A", "Song of B", "Song of C"), events.titles())
        assertEquals(AiMixEvent.Finished(delivered = 3, complete = true), events.last())
    }

    @Test
    fun `a refusal after picks that were all not found still declines`() {
        coEvery { resolver.resolve(any(), any(), any(), any(), any()) } returns null
        answer(flowOf(pick("A"), refusedLine))

        assertEquals(AiMixEvent.Declined, describedEvents().last())
    }

    @Test
    fun `free text with no JSON is a mix with no track, not a refusal`() {
        answer(flowOf("The capital of France is Paris.", "Here is a poem about the sea."))

        assertEquals(AiMixEvent.Finished(delivered = 0, complete = true), describedEvents().last())
    }

    @Test
    fun `a mix without a request cannot be refused, and the line is dropped`() {
        answer(flowOf(refusedLine, pick("A")))

        val events = events()

        assertEquals(listOf("Song of A"), events.titles())
        assertEquals(AiMixEvent.Finished(delivered = 1, complete = true), events.last())
    }

    @Test
    fun `at most thirty picks are read from one answer`() {
        coEvery { resolver.resolve(any(), any(), any(), any(), any()) } returns null
        answer((1..80).map { pick("Act $it") }.let { flowOf(*it.toTypedArray()) })

        assertEquals(AiMixEvent.Finished(delivered = 0, complete = true), events().last())
        coVerify(exactly = AiMixGenerator.MAX_PICKS_READ) { resolver.resolve(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a described mix takes a sample track the model returns, whatever its source and without a quota`() {
        answer(flowOf(pick("Own played", "Song played"), pick("Own 1", "Song 1"), pick("Own 2", "Song 2"), pick("Own 3", "Song 3")))

        // At full Discovery a mix without a request takes no sample track at all.
        assertTrue(events(discovery = 1.0).titles().isEmpty())
        assertEquals(
            listOf("Song played", "Song 1", "Song 2", "Song 3"),
            runBlocking {
                withTimeout(10_000) {
                    generator.build(AiMixRequest(1.0, recency(), now, LocalDateTime.of(2026, 12, 6, 21, 30), Random(1), described = "my favourites"))
                        .toList().titles()
                }
            },
        )
    }

    @Test
    fun `a described mix keeps the local rules`() {
        answer(flowOf(*(listOf(pick("Blocked Act"), pick("B")) + (1..7).map { pick("A", "Song $it") }).toTypedArray()))
        val request = AiMixRequest(
            0.5, recency(blockedNames = listOf("Blocked Act"), recentUris = setOf(mixTrack("B", "Song of B").uri)),
            now, LocalDateTime.of(2026, 12, 6, 21, 30), Random(1), described = "anything",
        )

        val titles = runBlocking { withTimeout(10_000) { generator.build(request).toList().titles() } }

        assertEquals("the blocked artist, the cooled track and the sixth track of an artist are left out", (1..5).map { "Song $it" }, titles)
    }

    @Test
    fun `the log keeps the name and the tracks as artist and title`() {
        val logged = slot<AiMixLogEntity>()
        coEvery { dao.logMix(capture(logged), any()) } returns Unit

        runBlocking { generator.logMix(mixLog(tracks = listOf("A", "B"))) }

        assertEquals("Night Drive", logged.captured.name)
        assertEquals(listOf("A - Song of A", "B - Song of B"), logged.captured.tracks)
    }

    // Repair round

    private val repairRequests = mutableListOf<AiTextRequest>()

    private fun answerWithRepair(main: Flow<String>, repair: Flow<String>) {
        every { client.streamText(any(), any(), any()) } answers {
            val request = secondArg<AiTextRequest>()
            if (request.userPrompt.contains("Below are artists")) {
                repairRequests += request
                repair
            } else {
                main
            }
        }
    }

    private fun missing(vararg artists: String) {
        for (artist in artists) coEvery { resolver.resolve(any(), artist, any(), any(), any()) } returns null
    }

    private fun listed(vararg artists: String) {
        coEvery { catalog.list(any(), any(), any(), any()) } returns artists.mapIndexed { index, artist ->
            RepairArtist("${index + 1}", artist, "Song of $artist", listOf(mixTrack(artist, "Real $artist", "deezer://track/$artist")))
        }
    }

    private fun chose(vararg labels: String) = flowOf(*labels.map { """{"artist": "$it", "track": 1}""" }.toTypedArray())

    @Test
    fun `a plain mix that started gets the tracks the repair round chose, after its own`() {
        missing("M1", "M2")
        listed("M1", "M2")
        answerWithRepair(flowOf(pick("A"), pick("B"), pick("C"), pick("M1"), pick("M2")), chose("1", "2"))
        val wants = slot<List<RepairWant>>()
        coEvery { catalog.list(capture(wants), 15, any(), any()) } coAnswers {
            listOf("M1", "M2").mapIndexed { i, a -> RepairArtist("${i + 1}", a, "Song of $a", listOf(mixTrack(a, "Real $a", "deezer://track/$a"))) }
        }

        val events = events()

        assertEquals(listOf("Song of A", "Song of B", "Song of C", "Real M1", "Real M2"), events.titles())
        assertEquals(AiMixEvent.Finished(5, complete = true), events.last())
        assertEquals(listOf(RepairWant("M1", "Song of M1"), RepairWant("M2", "Song of M2")), wants.captured)
        assertEquals(AiReasoningEffort.LOW, repairRequests.single().effort)
    }

    @Test
    fun `settings changed during the answer end the mix without a repair call`() {
        missing("M1", "M2")
        listed("M1", "M2")
        answerWithRepair(flowOf(pick("A"), pick("B"), pick("C"), pick("M1"), pick("M2")), chose("1", "2"))
        // Asked before the mix, before its call and before the repair call.
        coEvery { store.connectionFor(any()) } returnsMany listOf(aiConnection, aiConnection, null)

        val events = events()

        assertEquals(listOf("Song of A", "Song of B", "Song of C"), events.titles())
        assertEquals(AiMixEvent.Finished(3, complete = true), events.last())
        assertTrue("nothing is sent after the change", repairRequests.isEmpty())
    }

    @Test
    fun `settings changed before the first call make the mix unavailable`() {
        answer(flowOf(pick("A")))
        coEvery { store.connectionFor(any()) } returns null
        assertEquals(AiMixEvent.Unavailable(AiMixUnavailable.NOT_CONFIGURED), events().last())
        verify(exactly = 0) { client.streamText(any(), any(), any()) }
    }

    private fun repairEffortsWith(effort: AiReasoningEffort, repair: (AiTextRequest) -> Flow<String>): List<AiReasoningEffort> {
        every { store.settings } returns flowOf(settings(effort = effort))
        missing("M1", "M2")
        listed("M1", "M2")
        every { client.streamText(any(), any(), any()) } answers {
            val request = secondArg<AiTextRequest>()
            if (request.userPrompt.contains("Below are artists")) {
                repairRequests += request
                repair(request)
            } else {
                flowOf(pick("A"), pick("B"), pick("C"), pick("M1"), pick("M2"))
            }
        }
        events()
        return repairRequests.map { it.effort }
    }

    @Test
    fun `the repair call asks at low effort, and a provider default stays the default`() {
        assertEquals(listOf(AiReasoningEffort.LOW), repairEffortsWith(AiReasoningEffort.HIGH) { chose("1") })
        repairRequests.clear()
        assertEquals(listOf(AiReasoningEffort.PROVIDER_DEFAULT), repairEffortsWith(AiReasoningEffort.PROVIDER_DEFAULT) { chose("1") })
    }

    @Test
    fun `a model that refuses low effort is asked once more with the set effort`() {
        val efforts = repairEffortsWith(AiReasoningEffort.HIGH) { request ->
            if (request.effort == AiReasoningEffort.LOW) flow { throw AiClientException(AiError.Http(400, "effort")) } else chose("1", "2")
        }
        assertEquals(listOf(AiReasoningEffort.LOW, AiReasoningEffort.HIGH), efforts)
        repairRequests.clear()
        val other = repairEffortsWith(AiReasoningEffort.HIGH) { flow { throw AiClientException(AiError.Http(500, null)) } }
        assertEquals("only a 400 is asked again", listOf(AiReasoningEffort.LOW), other)
    }

    @Test
    fun `one missed pick starts no repair round, and neither does a plain mix that did not start`() {
        missing("M1", "M2")
        answerWithRepair(flowOf(pick("A"), pick("B"), pick("C"), pick("M1")), chose("1"))
        events()
        answerWithRepair(flowOf(pick("A"), pick("M1"), pick("M2")), chose("1"))
        assertEquals(AiMixEvent.Finished(1, complete = true), events().last())
        coVerify(exactly = 0) { catalog.list(any(), any(), any(), any()) }
    }

    @Test
    fun `a described mix can start from the repair round, and asks for its artist-only lines`() {
        missing("M1")
        listed("Only", "M1")
        answerWithRepair(flowOf(pick("A"), """{"artist": "Only"}""", pick("M1")), chose("1", "2"))
        val wants = slot<List<RepairWant>>()
        coEvery { catalog.list(capture(wants), 25, any(), any()) } coAnswers {
            listOf("Only", "M1").mapIndexed { i, a -> RepairArtist("${i + 1}", a, null, listOf(mixTrack(a, "Real $a", "deezer://track/$a"))) }
        }

        val events = describedEvents()

        assertEquals(listOf("Song of A", "Real Only", "Real M1"), events.titles())
        assertEquals(listOf(RepairWant("Only", null), RepairWant("M1", "Song of M1")), wants.captured)
        assertTrue("the described request is in the repair prompt", repairRequests.single().userPrompt.contains("trip hop like Massive Attack"))
    }

    @Test
    fun `a described mix asks another track of an artist whose track a recent mix played`() {
        answerWithRepair(flowOf(pick("A"), pick("Played"), pick("B"), pick("Also")), chose("1"))
        val wants = slot<List<RepairWant>>()
        coEvery { catalog.list(capture(wants), any(), any(), any()) } returns
            listOf(RepairArtist("1", "Played", null, listOf(mixTrack("Played", "Another", "deezer://track/another"))))

        val events = describedEvents(recentUris = setOf(uriOf("Played"), uriOf("Also")))

        assertEquals(listOf("Song of A", "Song of B", "Another"), events.titles())
        assertEquals(listOf("Played", "Also").map { RepairWant(it, null, refused = true) }, wants.captured)
    }

    @Test
    fun `one refused pick, or a second track of an artist in the set, starts no repair round`() {
        coEvery { resolver.resolve(any(), "The A", any(), any(), any()) } returns mixTrack("A", "Second of A")
        answerWithRepair(flowOf(pick("A"), pick("Played"), pick("B"), pick("The A")), chose("1"))

        assertEquals(listOf("Song of A", "Song of B", "Second of A"), describedEvents(recentUris = setOf(uriOf("Played"))).titles())
        coVerify(exactly = 0) { catalog.list(any(), any(), any(), any()) }
    }

    @Test
    fun `a plain mix asks nothing for a track a recent mix played`() {
        answerWithRepair(flowOf(pick("A"), pick("B"), pick("C"), pick("Played"), pick("Also")), chose("1"))

        assertEquals(listOf("Song of A", "Song of B", "Song of C"), events(recentUris = setOf(uriOf("Played"), uriOf("Also"))).titles())
        coVerify(exactly = 0) { catalog.list(any(), any(), any(), any()) }
    }

    @Test
    fun `a plain mix drops artist-only lines`() {
        missing("M1")
        answerWithRepair(flowOf(pick("A"), pick("B"), pick("C"), """{"artist": "Only"}""", pick("M1")), chose("1"))
        assertEquals(listOf("Song of A", "Song of B", "Song of C"), events().titles())
        coVerify(exactly = 0) { catalog.list(any(), any(), any(), any()) }
    }

    @Test
    fun `the round asks about no more artists than the mix has room for, and the mix stays at its length`() {
        missing("M1", "M2", "M3")
        listed("M1", "M2", "M3")
        val found = (1..13).map { pick("A$it") }
        answerWithRepair(flowOf(*(found + listOf(pick("M1"), pick("M2"), pick("M3"))).toTypedArray()), chose("1", "2", "3"))
        val wants = slot<List<RepairWant>>()
        coEvery { catalog.list(capture(wants), any(), any(), any()) } coAnswers {
            listOf("M1", "M2", "M3").mapIndexed { i, a -> RepairArtist("${i + 1}", a, null, listOf(mixTrack(a, "Real $a", "deezer://track/$a"))) }
        }

        val events = events()

        assertEquals(2, wants.captured.size)
        assertEquals(AiMixGenerator.MIX_LENGTH, events.titles().size)
    }

    @Test
    fun `an artist already in the set is not asked about`() {
        missing("M1", "M2")
        coEvery { resolver.resolve(any(), "A", "Other", any(), any()) } returns null
        answerWithRepair(flowOf(pick("A"), pick("B"), pick("C"), pick("A", "Other"), pick("M1"), pick("M2")), chose())
        val wants = slot<List<RepairWant>>()
        coEvery { catalog.list(capture(wants), any(), any(), any()) } returns emptyList()

        events()

        assertEquals(listOf("M1", "M2"), wants.captured.map { it.artist })
    }

    @Test
    fun `a failed repair call ends the mix with the tracks it has`() {
        missing("M1", "M2")
        listed("M1", "M2")
        answerWithRepair(flowOf(pick("A"), pick("B"), pick("C"), pick("M1"), pick("M2")), flow { throw AiClientException(AiError.Malformed) })

        val events = events()

        assertEquals(listOf("Song of A", "Song of B", "Song of C"), events.titles())
        assertEquals(AiMixEvent.Finished(3, complete = true), events.last())
    }

    @Test
    fun `a refused request starts no repair round`() {
        missing("M1", "M2")
        answerWithRepair(flowOf(pick("M1"), pick("M2"), refusedLine), chose("1"))
        assertEquals(AiMixEvent.Declined, describedEvents().last())
        coVerify(exactly = 0) { catalog.list(any(), any(), any(), any()) }
    }

    private fun describedEventsWithin(windowMs: Long) = runBlocking {
        withTimeout(10_000) {
            generator.build(
                AiMixRequest(0.5, recency(), now, LocalDateTime.of(2026, 12, 6, 21, 30), Random(1), described = "trip hop", startWindowMs = windowMs),
            ).toList()
        }
    }

    @Test
    fun `a round before the start keeps inside the start window, and is skipped when too little of it is left`() {
        missing("M1", "M2")
        answerWithRepair(flowOf(pick("A"), pick("M1"), pick("M2")), chose("1"))
        val catalogueMs = slot<Long>()
        coEvery { catalog.list(any(), any(), any(), capture(catalogueMs)) } returns emptyList()

        describedEventsWithin(16_000)
        assertTrue("half of a round of about 14 s: ${catalogueMs.captured}", catalogueMs.captured in 6_000..7_000)

        describedEventsWithin(9_000)
        coVerify(exactly = 1) { catalog.list(any(), any(), any(), any()) }
    }

    @Test
    fun `a refusal after the start keeps the tracks and starts no repair round`() {
        missing("M1", "M2")
        answerWithRepair(flowOf(pick("A"), pick("B"), pick("C"), pick("M1"), pick("M2"), refusedLine), chose("1"))

        val events = describedEvents()

        assertEquals(listOf("Song of A", "Song of B", "Song of C"), events.titles())
        coVerify(exactly = 0) { catalog.list(any(), any(), any(), any()) }
    }

    @Test
    fun `a chosen track the local rules refuse is not added`() {
        missing("M1", "M2")
        coEvery { catalog.list(any(), any(), any(), any()) } returns listOf(
            RepairArtist("1", "M1", "Song of M1", listOf(mixTrack("A", "Song of A"))),
            RepairArtist("2", "M2", "Song of M2", listOf(mixTrack("M2", "Real M2"))),
        )
        answerWithRepair(flowOf(pick("A"), pick("B"), pick("C"), pick("M1"), pick("M2")), chose("1", "2"))

        assertEquals("the same uri as a track of the set", listOf("Song of A", "Song of B", "Song of C", "Real M2"), events().titles())
    }

    @Test
    fun `a repair call that outlasts the round ends it with no tracks`() = kotlinx.coroutines.test.runTest {
        missing("M1", "M2")
        listed("M1", "M2")
        answerWithRepair(flowOf(pick("A"), pick("B"), pick("C"), pick("M1"), pick("M2")), flow { delay(60_000); emit("""{"artist": "1", "track": 1}""") })

        val events = generator.build(AiMixRequest(0.5, recency(), now, LocalDateTime.of(2026, 12, 6, 21, 30), Random(1))).toList()

        assertEquals(listOf("Song of A", "Song of B", "Song of C"), events.titles())
        assertEquals(AiMixEvent.Finished(3, complete = true), events.last())
        assertEquals(AiMixGenerator.REPAIR_TIMEOUT_MS, testScheduler.currentTime)
    }

    // Asking again after a short described answer

    @Test
    fun `a short described answer is asked once more with the same prompt`() {
        every { client.streamText(any(), any(), any()) } returnsMany listOf(
            flowOf(pick("A"), pick("B")),
            flowOf(pick("A"), pick("C"), pick("D")),
            flowOf(pick("E")),
        )

        val events = describedEvents()

        assertEquals(listOf("Song of A", "Song of B", "Song of C", "Song of D"), events.titles())
        coVerify(exactly = 2) { client.streamText(any(), any(), any()) }
    }

    @Test
    fun `an answer of eight lines, a refused one and a plain one are not asked again`() {
        answer(flowOf(*(1..8).map { pick("A$it") }.toTypedArray()))
        describedEvents()
        answer(flowOf(refusedLine))
        describedEvents()
        answer(flowOf(pick("A"), pick("B")))
        events()
        coVerify(exactly = 3) { client.streamText(any(), any(), any()) }
    }

    @Test
    fun `a short answer is not asked again when too little of the start window is left`() {
        answer(flowOf(pick("A")))
        describedEventsWithin(15_000)
        coVerify(exactly = 1) { client.streamText(any(), any(), any()) }
    }

    private fun answersThenRepair(vararg main: Flow<String>, repair: Flow<String>) {
        var call = 0
        every { client.streamText(any(), any(), any()) } answers {
            if (secondArg<AiTextRequest>().userPrompt.contains("Below are artists")) repair else main[minOf(call++, main.size - 1)]
        }
    }

    @Test
    fun `a second answer that fails keeps the first answer's lines for the repair round`() {
        listed("Only", "Other")
        answersThenRepair(
            flowOf("""{"artist": "Only"}""", """{"artist": "Other"}"""),
            flow { throw AiClientException(AiError.Network("SocketException")) },
            repair = chose("1", "2"),
        )

        val events = describedEvents()

        assertEquals(listOf("Real Only", "Real Other"), events.titles())
        assertEquals(AiMixEvent.Finished(2, complete = false), events.last())
    }

    @Test
    fun `a refusal in the second answer does not decline the request`() {
        missing("M1", "M2")
        listed("M1", "M2")
        answersThenRepair(flowOf(pick("A"), pick("M1"), pick("M2")), flowOf(refusedLine, pick("B")), repair = chose("1", "2"))

        val events = describedEvents()

        assertFalse(events.contains(AiMixEvent.Declined))
        assertEquals(listOf("Song of A", "Real M1", "Real M2"), events.titles())
    }

    /** Runs one mix with web search allowed and gives back the requests that were sent, with the events. */
    private fun searchedMix(described: String?, answers: (AiTextRequest) -> Flow<String>): Pair<List<AiTextRequest>, List<AiMixEvent>> {
        every { store.settings } returns flowOf(settings().copy(webSearch = true))
        val sent = mutableListOf<AiTextRequest>()
        every { client.streamText(any(), any(), any()) } answers {
            sent += secondArg<AiTextRequest>()
            answers(secondArg())
        }
        val request = AiMixRequest(0.5, recency(), now, LocalDateTime.of(2026, 12, 6, 21, 30), Random(1), described)
        val events = runBlocking { withTimeout(10_000) { generator.build(request).toList() } }
        return sent to events
    }

    private val tenPicks = ('A'..'J').map { pick("$it") }

    @Test
    fun `a described mix searches the web when allowed, and its source links do not hide a track`() {
        val cited = tenPicks.map { "$it ([site.example](https://site.example/a?utm_source=x))" }
        val (sent, events) = searchedMix("new releases") { flowOf(*cited.toTypedArray()) }
        assertEquals(listOf(true), sent.map { it.webSearch })
        assertTrue(sent.single().systemPrompt!!.endsWith(AiMixPromptText.SEARCH_RULE))
        assertEquals(5, sent.single().tools.size)
        assertEquals(10, events.titles().size)
    }

    @Test
    fun `a model that refuses to search builds the mix without it`() {
        val (sent, events) = searchedMix("new releases") { request ->
            if (request.webSearch) flow { throw AiClientException(AiError.Http(400, "tool not supported")) } else flowOf(*tenPicks.toTypedArray())
        }
        assertEquals(listOf(true, false), sent.map { it.webSearch })
        assertFalse(sent.last().systemPrompt!!.contains(AiMixPromptText.SEARCH_RULE))
        assertEquals(10, events.titles().size)
    }

    @Test
    fun `a rejected key is not asked again without the search`() {
        try {
            searchedMix("new releases") { flow { throw AiClientException(AiError.Http(401, null)) } }
            fail("the mix should have failed")
        } catch (e: AiClientException) {
            assertEquals(AiError.Http(401, null), e.error)
        }
        verify(exactly = 1) { client.streamText(any(), any(), any()) }
    }

    @Test
    fun `a plain mix never searches`() {
        val (sent, _) = searchedMix(described = null) { flowOf(*tenPicks.toTypedArray()) }
        assertEquals(listOf(false), sent.map { it.webSearch })
    }

    @Test
    fun `a described mix plays the tracks the model looked up, also ones of a recent mix`() {
        val added = listOf(mixTrack("A", "New one"), mixTrack("A", "New two"), mixTrack("B", "New three"))
        coEvery { music.getTracks(any(), any(), any(), any(), any(), any(), any()) } returns added
        val call = """{"type":"function_call","call_id":"c","name":"library_tracks","arguments":"{\"order\":\"recently_added\"}"}"""
        val sent = mutableListOf<AiTextRequest>()
        every { client.streamText(any(), any(), any()) } answers {
            sent += secondArg<AiTextRequest>()
            if (sent.size == 1) {
                thirdArg<(JsonObject) -> Unit>()(json.parseToJsonElement(call) as JsonObject)
                flowOf()
            } else {
                flowOf("""{"id": "t3"}""", """{"id": "T1"}""", """{"id": "t9"}""", """{"id": "t8", "artist": "C", "title": "Named"}""", """{"id": "t2"}""")
            }
        }

        val events = describedEvents("my recently added tracks", recentUris = setOf(added[0].uri))

        assertEquals(listOf("New three", "New one", "Named", "New two"), events.titles())
        assertEquals("a short answer built from the library is not asked again", 2, sent.size)
        val output = sent.last().history.last().getValue("output").toString()
        assertTrue(output, output.contains("t2 | A - New two"))
        assertFalse("no uri leaves the phone", output.contains("library://"))
        assertTrue(sent.first().systemPrompt!!.contains("Today is Sunday 2026-12-06"))
    }

    @Test
    fun `a model that refuses functions gets the plain request, and a custom server is never offered any`() {
        val sent = mutableListOf<AiTextRequest>()
        every { client.streamText(any(), any(), any()) } answers {
            sent += secondArg<AiTextRequest>()
            if (sent.last().tools.isEmpty()) flowOf(*tenPicks.toTypedArray()) else flow { throw AiClientException(AiError.Http(400, "no tools")) }
        }
        assertEquals(10, describedEvents().titles().size)
        assertEquals(listOf(5, 0), sent.map { it.tools.size })

        sent.clear()
        every { store.settings } returns flowOf(settings().copy(preset = AiProviderPreset.CUSTOM))
        assertEquals(10, describedEvents().titles().size)
        assertEquals(listOf(0), sent.map { it.tools.size })
    }

    private fun headerAsking(tracks: Int) = """{"name": "Long", "tracks": $tracks}"""

    @Test
    fun `a described mix is as long as its request asks, up to a limit`() {
        fun endless(asked: Int) = flow {
            emit(headerAsking(asked))
            var sent = 0
            while (true) emit(pick("Act ${sent++}"))
        }
        for ((asked, length) in listOf(32 to 32, 5 to 5, 1 to AiMixGenerator.START_TRACKS, 500 to AiMixGenerator.MAX_MIX_LENGTH)) {
            answer(endless(asked))
            assertEquals("asked for $asked", length, describedEvents().titles().size)
        }
    }

    /** Ten tracks of [seconds] each for a request that asks for [minutes], and how many the mix takes. */
    private fun tracksFor(minutes: Int, seconds: Double?): Int {
        coEvery { resolver.resolve(any(), any(), any(), any(), any()) } answers { mixTrack(secondArg(), thirdArg()).copy(duration = seconds) }
        answer(flowOf("""{"name": "Timed", "minutes": $minutes}""", *tenPicks.toTypedArray()))
        return describedEvents().titles().size
    }

    @Test
    fun `a mix of a given time counts the real length of its tracks`() {
        assertEquals("five minutes each", 6, tracksFor(30, 300.0))
        assertEquals("ends at 28 of 30 minutes", 7, tracksFor(30, 240.0))
        assertEquals("a track of unknown length counts as four minutes", 7, tracksFor(30, null))
        assertEquals("playback needs three tracks", 3, tracksFor(5, 300.0))
        assertEquals("everything the model named", 10, tracksFor(120, 300.0))
    }

    @Test
    fun `a plain mix keeps its length whatever the model writes`() {
        answer(flow {
            emit(headerAsking(40))
            var sent = 0
            while (true) emit(pick("Act ${sent++}"))
        })
        assertEquals(AiMixGenerator.MIX_LENGTH, events().titles().size)
    }

    @Test
    fun `a short mix that is complete is not asked for again`() {
        answer(flowOf(headerAsking(4), pick("A"), pick("B"), pick("C"), pick("D")))
        assertEquals(4, describedEvents().titles().size)
        verify(exactly = 1) { client.streamText(any(), any(), any()) }
    }

    @Test
    fun `the playing track of the request reaches the prompt`() {
        val sent = slot<AiTextRequest>()
        every { client.streamText(any(), capture(sent), any()) } returns flowOf(*tenPicks.toTypedArray())
        val request = AiMixRequest(
            0.5, recency(), now, LocalDateTime.of(2026, 12, 6, 21, 30), Random(1), "more like this", nowPlaying = mixTrack("Four Tet", "Parallel"),
        )
        runBlocking { withTimeout(10_000) { generator.build(request).toList() } }
        assertTrue(sent.captured.userPrompt.contains("Playing for the listener now: Four Tet - Parallel."))
    }
}
