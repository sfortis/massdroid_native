package net.asksakis.massdroidv2.domain.recommendation.ai

import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import net.asksakis.massdroidv2.data.ai.db.AiCacheDao
import net.asksakis.massdroidv2.data.ai.db.AiCacheTtl
import net.asksakis.massdroidv2.data.ai.db.AiTrackResolutionEntity
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.BlockedArtists
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.SearchResult
import net.asksakis.massdroidv2.domain.repository.SearchScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class AiTrackResolverTest {

    private val now = 1_800_000_000_000L
    private val music = mockk<MusicRepository>()
    private val dao = mockk<AiCacheDao>(relaxed = true)
    private val resolver = AiTrackResolver(music, dao)
    private val teardrop = mixTrack("Massive Attack", "Teardrop").copy(artistUri = "library://artist/9")

    /** A found row for a provider uri, which is never checked against the server again. */
    private fun cachedRow(uri: String? = "spotify://track/7", createdAt: Long = now - 1000) = AiTrackResolutionEntity(
        "s1", "massive attack", "teardrop", uri, createdAt,
        artistUri = "library://artist/9", artistName = "Massive Attack", title = "Teardrop",
        artistNames = "Massive Attack", artistUris = listOf("library://artist/9"),
    )

    @Before
    fun setUp() {
        every { music.serverId() } returns "s1"
    }

    private fun searchGives(scope: SearchScope, vararg tracks: Track) {
        coEvery { music.search(any(), any(), any(), scope) } returns SearchResult(tracks = tracks.toList())
    }

    private fun noCache() {
        coEvery { dao.resolution(any(), any(), any()) } returns null
    }

    private fun cached(row: AiTrackResolutionEntity) {
        coEvery { dao.resolution(any(), any(), any()) } returns row
    }

    private fun resolve(serverId: String? = "s1", budgetMs: Long? = null) =
        runBlocking { resolver.resolve(serverId, "Massive Attack", "Teardrop", now, budgetMs) }

    @Test
    fun `a library match is taken without asking the providers`() {
        noCache()
        searchGives(SearchScope.LIBRARY, teardrop)
        assertEquals(teardrop, resolve())
        coVerify(exactly = 0) { music.search(any(), any(), any(), SearchScope.ALL) }
    }

    @Test
    fun `with no library match the providers are asked, and the answer is stored with every credited artist`() {
        noCache()
        val found = teardrop.copy(
            artistNames = "Massive Attack, Liz Fraser",
            artistUris = listOf("library://artist/9", "library://artist/10"),
        )
        searchGives(SearchScope.LIBRARY, mixTrack("Massive Attack", "Teardrop (Live)"))
        searchGives(SearchScope.ALL, found)
        val stored = slot<AiTrackResolutionEntity>()
        coEvery { dao.putResolution(capture(stored)) } returns Unit
        assertEquals(found, resolve())
        val expected = AiTrackResolutionEntity(
            "s1", "massive attack", "teardrop", found.uri, now,
            artistUri = "library://artist/9", artistName = "Massive Attack", title = "Teardrop",
            artistNames = "Massive Attack, Liz Fraser", artistUris = listOf("library://artist/9", "library://artist/10"),
        )
        assertEquals(expected, stored.captured)
    }

    @Test
    fun `not found is stored too`() {
        noCache()
        searchGives(SearchScope.LIBRARY)
        searchGives(SearchScope.ALL, mixTrack("Somebody Else", "Teardrop"))
        val stored = slot<AiTrackResolutionEntity>()
        coEvery { dao.putResolution(capture(stored)) } returns Unit
        assertNull(resolve())
        assertNull(stored.captured.uri)
    }

    @Test
    fun `a fresh cached answer needs no search and carries the server's names`() {
        cached(
            cachedRow().copy(
                artistName = "Massive Attack (GB)",
                title = "Teardrop - Remastered",
                artistNames = "Massive Attack (GB), Guest",
            ),
        )
        val track = resolve()
        assertEquals("spotify://track/7", track?.uri)
        assertEquals("the server's spelling, not the model's", "Massive Attack (GB)", track?.primaryArtistName)
        assertEquals("Massive Attack (GB), Guest", track?.artistNames)
        assertEquals("Teardrop - Remastered", track?.name)
        assertEquals("library://artist/9", track?.artistUri)
        assertEquals(listOf("library://artist/9"), track?.artistUris)
        coVerify(exactly = 0) { music.search(any(), any(), any(), any()) }
        coVerify(exactly = 0) { music.getTrackByUri(any()) }
    }

    @Test
    fun `a cached track of an artist blocked by uri is rejected by the local rules`() {
        cached(cachedRow())
        val blocked = recency().copy(blockedArtists = BlockedArtists(setOf("library://artist/9"), emptyList()))
        val selection = AiMixSelection(emptyList(), ownCount = 0, blocked)
        assertFalse(selection.accept(resolve()!!, own = false))
    }

    @Test
    fun `a cached track with a blocked co-credit is rejected, by name and by uri`() {
        cached(
            cachedRow().copy(
                artistNames = "Massive Attack, Blocked Act",
                artistUris = listOf("library://artist/9", "library://artist/66"),
            ),
        )
        val track = resolve()!!
        val byName = AiMixSelection(emptyList(), ownCount = 0, recency(blockedNames = listOf("Blocked Act")))
        assertFalse(byName.accept(track, own = false))
        val byUri = recency().copy(blockedArtists = BlockedArtists(setOf("library://artist/66"), emptyList()))
        assertFalse(AiMixSelection(emptyList(), ownCount = 0, byUri).accept(track, own = false))
        assertTrue("the same track passes with nobody blocked", AiMixSelection(emptyList(), 0, recency()).accept(track, own = false))
    }

    @Test
    fun `a fresh cached not found needs no search`() {
        cached(cachedRow(uri = null))
        assertNull(resolve())
        coVerify(exactly = 0) { music.search(any(), any(), any(), any()) }
    }

    @Test
    fun `an expired cached answer is searched again`() {
        cached(cachedRow(uri = null, createdAt = now - AiCacheTtl.NOT_FOUND_TTL_MS - 1))
        searchGives(SearchScope.LIBRARY, teardrop)
        assertEquals(teardrop, resolve())
    }

    @Test
    fun `a cached library track that is still the same track is used as the server has it now`() {
        cached(cachedRow(uri = "library://track/7"))
        // Same recording, but the server now credits a second artist on it.
        val current = mixTrack("massive attack", "TEARDROP", uri = "library://track/7")
            .copy(artistNames = "massive attack, Guest Act", artistUris = listOf("library://artist/1", "library://artist/9"))
        coEvery { music.getTrackByUri("library://track/7") } returns current

        assertEquals(current, resolve())

        coVerify(exactly = 0) { music.search(any(), any(), any(), any()) }
        coVerify(exactly = 1) {
            dao.putResolution(match { it.uri == "library://track/7" && it.artistNames == "massive attack, Guest Act" })
        }
    }

    @Test
    fun `a cached library id that now names another track is dropped and searched again`() {
        cached(cachedRow(uri = "library://track/7"))
        coEvery { music.getTrackByUri("library://track/7") } returns mixTrack("Somebody Else", "Another Song")
        searchGives(SearchScope.LIBRARY, teardrop)
        assertEquals(teardrop, resolve())
        coVerify(exactly = 1) { dao.deleteResolution("s1", "massive attack", "teardrop") }
        coVerify(exactly = 1) { dao.putResolution(match { it.uri == teardrop.uri }) }
    }

    @Test
    fun `a cached library id the server no longer has is dropped and searched again`() {
        cached(cachedRow(uri = "library://track/7"))
        coEvery { music.getTrackByUri(any()) } returns null
        searchGives(SearchScope.LIBRARY)
        searchGives(SearchScope.ALL)
        assertNull(resolve())
        coVerify(exactly = 1) { dao.deleteResolution("s1", "massive attack", "teardrop") }
    }

    @Test
    fun `a cached library track the server did not answer for is skipped and kept`() {
        cached(cachedRow(uri = "library://track/7"))
        coEvery { music.getTrackByUri(any()) } throws IOException("down")
        assertNull(resolve())
        coVerify(exactly = 0) { dao.deleteResolution(any(), any(), any()) }
        coVerify(exactly = 0) { music.search(any(), any(), any(), any()) }
    }

    @Test
    fun `with no server id the cache is neither read nor written`() {
        searchGives(SearchScope.LIBRARY, teardrop)
        assertEquals(teardrop, resolve(serverId = null))
        coVerify(exactly = 0) { dao.resolution(any(), any(), any()) }
        coVerify(exactly = 0) { dao.putResolution(any()) }
    }

    @Test
    fun `an answer found after the app moved to another server is not stored`() {
        noCache()
        searchGives(SearchScope.LIBRARY, teardrop)
        every { music.serverId() } returns "s2"
        assertEquals(teardrop, resolve())
        coVerify(exactly = 0) { dao.putResolution(any()) }
    }

    @Test
    fun `a failed search is not found for now and is not stored`() {
        noCache()
        searchGives(SearchScope.LIBRARY)
        coEvery { music.search(any(), any(), any(), SearchScope.ALL) } throws IOException("down")
        assertNull(resolve())
        coVerify(exactly = 0) { dao.putResolution(any()) }
    }

    @Test
    fun `a failed library search still lets a provider match through`() {
        noCache()
        coEvery { music.search(any(), any(), any(), SearchScope.LIBRARY) } throws IOException("down")
        searchGives(SearchScope.ALL, teardrop)
        assertEquals(teardrop, resolve())
        coVerify(exactly = 1) { dao.putResolution(any()) }
    }

    @Test
    fun `a pick that runs out of its budget is skipped and nothing is stored`() {
        noCache()
        coEvery { music.search(any(), any(), any(), SearchScope.LIBRARY) } coAnswers {
            delay(5_000)
            SearchResult(tracks = listOf(teardrop))
        }
        assertNull(resolve(budgetMs = 100))
        coVerify(exactly = 0) { dao.putResolution(any()) }
        coVerify(exactly = 0) { music.search(any(), any(), any(), SearchScope.ALL) }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `without a budget each search has its own limit of eight seconds`() = kotlinx.coroutines.test.runTest {
        noCache()
        coEvery { music.search(any(), any(), any(), SearchScope.LIBRARY) } coAnswers {
            delay(60_000)
            SearchResult(tracks = listOf(teardrop))
        }
        searchGives(SearchScope.ALL, teardrop)

        val found = resolver.resolve("s1", "Massive Attack", "Teardrop", now)

        assertEquals(teardrop, found)
        assertEquals("the library search was given up at its limit", 8_000L, testScheduler.currentTime)
        // One scope failed, so the answer of the other is used and nothing is stored as certain.
        coVerify(exactly = 1) { music.search(any(), any(), any(), SearchScope.ALL) }
    }

    @Test
    fun `a pick that answers within its budget is found and stored`() {
        noCache()
        searchGives(SearchScope.LIBRARY, teardrop)
        assertEquals(teardrop, resolve(budgetMs = 5_000))
        coVerify(exactly = 1) { dao.putResolution(any()) }
    }

    @Test
    fun `a cache read that fails is a miss`() {
        coEvery { dao.resolution(any(), any(), any()) } throws IllegalStateException("database is locked")
        searchGives(SearchScope.LIBRARY, teardrop)
        assertEquals(teardrop, resolve())
    }

    @Test
    fun `a cache write that fails still gives the track`() {
        noCache()
        coEvery { dao.putResolution(any()) } throws IllegalStateException("disk full")
        searchGives(SearchScope.LIBRARY, teardrop)
        assertEquals(teardrop, resolve())
    }

    @Test
    fun `blank names are not searched`() {
        assertNull(runBlocking { resolver.resolve("s1", " ", "Teardrop", now) })
        coVerify(exactly = 0) { music.search(any(), any(), any(), any()) }
    }

    @Test
    fun `a search cancelled with its caller writes no row and leaves nothing running`() = runBlocking {
        noCache()
        val searching = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        coEvery { music.search(any(), any(), any(), any()) } coAnswers {
            searching.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                ended.complete(Unit)
            }
        }
        val job = launch(Dispatchers.Default) { resolver.resolve("s1", "Massive Attack", "Teardrop", now) }
        withTimeout(10_000) {
            searching.await()
            job.cancelAndJoin()
            ended.await()
        }
        assertTrue(job.isCancelled)
        coVerify(exactly = 0) { dao.putResolution(any()) }
        coVerify(exactly = 1) { music.search(any(), any(), any(), any()) }
    }
}
