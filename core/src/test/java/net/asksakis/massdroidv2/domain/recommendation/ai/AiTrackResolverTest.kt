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
    private val version = 51L

    /** What a row of this version is stamped with: the versionCode and the matcher version. */
    private val stamp = version * 1000 + AiTrackResolver.MATCHER_VERSION
    private val resolver = AiTrackResolver(music, dao, version)
    private val teardrop = mixTrack("Massive Attack", "Teardrop").copy(artistUri = "library://artist/9")

    /** A found row for a provider uri, which is never checked against the server again. */
    private fun cachedRow(uri: String? = "spotify://track/7", createdAt: Long = now - 1000) = AiTrackResolutionEntity(
        "s1", "massive attack", "teardrop", uri, createdAt,
        artistUri = "library://artist/9", artistName = "Massive Attack", title = "Teardrop",
        artistNames = "Massive Attack", artistUris = listOf("library://artist/9"), appVersion = stamp,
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
            uri = "spotify://track/7",
            artistNames = "Massive Attack, Liz Fraser",
            artistUris = listOf("library://artist/9", "library://artist/10"),
            duration = 330.0,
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
            appVersion = stamp, duration = 330.0,
        )
        assertEquals(expected, stored.captured)
        cached(stored.captured)
        assertEquals("a cached answer has the length too", 330.0, resolve()?.duration)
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

    private fun resolvePart(title: String) =
        runBlocking { resolver.resolve("s1", "Younger Brother", title, now) }

    @Test
    fun `when both searches return nothing, a title with a part number is searched once more without it`() {
        noCache()
        val listed = mixTrack("Younger Brother", "Sleepwalker Pt. 1")
        coEvery { music.search("Younger Brother Sleepwalker Part One", any(), any(), any()) } returns SearchResult()
        coEvery { music.search("Younger Brother Sleepwalker", any(), any(), SearchScope.ALL) } returns
            SearchResult(tracks = listOf(mixTrack("Younger Brother", "Sleepwalker Pt. 2"), listed))
        assertEquals(listed, resolvePart("Sleepwalker Part One"))
        coVerify(exactly = 3) { music.search(any(), any(), any(), any()) }
    }

    @Test
    fun `a title with no part number gets no extra search from a one-word artist`() {
        noCache()
        searchGives(SearchScope.LIBRARY)
        searchGives(SearchScope.ALL)
        assertNull(runBlocking { resolver.resolve("s1", "Moby", "Porcelain", now) })
        coVerify(exactly = 2) { music.search(any(), any(), any(), any()) }
    }

    @Test
    fun `the search without the part number still needs the same part`() {
        noCache()
        coEvery { music.search("Younger Brother Sleepwalker Part One", any(), any(), any()) } returns SearchResult()
        coEvery { music.search("Younger Brother Sleepwalker", any(), any(), SearchScope.ALL) } returns
            SearchResult(tracks = listOf(mixTrack("Younger Brother", "Sleepwalker Pt. 2"), mixTrack("Younger Brother", "Sleepwalker")))
        assertNull(resolvePart("Sleepwalker Part One"))
    }

    private fun resolveWithAlt(alt: String?) =
        runBlocking { resolver.resolve("s1", "Bessy Argyraki", "Κορμί κι αλάτι", now, null, alt) }

    @Test
    fun `the other spelling is searched when the title finds nothing, and the answer is stored under the title`() {
        noCache()
        val found = mixTrack("Bessy Argyraki", "Kormi Ki Alati")
        coEvery { music.search(match { "Κορμί" in it }, any(), any(), any()) } returns SearchResult()
        coEvery { music.search(match { "Kormi" in it }, any(), any(), SearchScope.LIBRARY) } returns SearchResult()
        coEvery { music.search(match { "Kormi" in it }, any(), any(), SearchScope.ALL) } returns SearchResult(tracks = listOf(found))
        val stored = slot<AiTrackResolutionEntity>()
        coEvery { dao.putResolution(capture(stored)) } returns Unit

        assertEquals(found, resolveWithAlt("Kormi Ki Alati"))

        assertEquals("κορμι κι αλατι", stored.captured.titleKey)
        assertEquals(found.uri, stored.captured.uri)
    }

    @Test
    fun `the other spelling is not searched when the title is found`() {
        noCache()
        val found = mixTrack("Bessy Argyraki", "Κορμί κι αλάτι")
        searchGives(SearchScope.LIBRARY, found)

        assertEquals(found, resolveWithAlt("Kormi Ki Alati"))

        coVerify(exactly = 0) { music.search(match { "Kormi" in it }, any(), any(), any()) }
    }

    @Test
    fun `when the other spelling finds nothing either, not found is stored`() {
        noCache()
        searchGives(SearchScope.LIBRARY)
        searchGives(SearchScope.ALL)
        val stored = slot<AiTrackResolutionEntity>()
        coEvery { dao.putResolution(capture(stored)) } returns Unit

        assertNull(resolveWithAlt("Kormi Ki Alati"))

        coVerify(exactly = 3) { music.search(any(), any(), any(), any()) }
        assertNull(stored.captured.uri)
    }

    @Test
    fun `a failed search of the other spelling stores nothing`() {
        noCache()
        coEvery { music.search(match { "Κορμί" in it }, any(), any(), any()) } returns SearchResult()
        coEvery { music.search(match { "Kormi" in it }, any(), any(), any()) } throws IOException("down")

        assertNull(resolveWithAlt("Kormi Ki Alati"))

        coVerify(exactly = 0) { dao.putResolution(any()) }
    }

    @Test
    fun `a cached answer for the title needs no search of the other spelling`() {
        cached(cachedRow())

        resolveWithAlt("Kormi Ki Alati")

        coVerify(exactly = 0) { music.search(any(), any(), any(), any()) }
    }

    @Test
    fun `a not found written by another version of the app is searched again`() {
        cached(cachedRow(uri = null).copy(appVersion = stamp - 1))
        searchGives(SearchScope.LIBRARY, teardrop)

        assertEquals(teardrop, resolve())
    }

    @Test
    fun `a found row written by another version is still used`() {
        cached(cachedRow().copy(appVersion = (version - 1) * 1000 + AiTrackResolver.MATCHER_VERSION))

        assertEquals("spotify://track/7", resolve()?.uri)
        coVerify(exactly = 0) { music.search(any(), any(), any(), any()) }
    }

    @Test
    fun `a not found that did not try the pick's other spelling is searched again, and one that did is not`() {
        val row = cachedRow(uri = null).copy(artistKey = "bessy argyraki", titleKey = "κορμί κι αλάτι")
        cached(row)
        coEvery { music.search(any(), any(), any(), any()) } returns SearchResult()
        resolveWithAlt("Kormi Ki Alati")
        coVerify(exactly = 3) { music.search(any(), any(), any(), any()) }

        cached(row.copy(altTitleKey = "kormi ki alati"))
        resolveWithAlt("Kormi Ki Alati")
        coVerify(exactly = 3) { music.search(any(), any(), any(), any()) }
    }

    @Test
    fun `a stored not found records the other spelling it tried and the app version`() {
        noCache()
        coEvery { music.search(any(), any(), any(), any()) } returns SearchResult()
        val stored = slot<AiTrackResolutionEntity>()
        coEvery { dao.putResolution(capture(stored)) } returns Unit

        resolveWithAlt("Kormi Ki Alati")

        assertEquals("kormi ki alati", stored.captured.altTitleKey)
        assertEquals(stamp, stored.captured.appVersion)
    }

    @Test
    fun `when no search returns a track, the longest word of the artist is searched with the title`() {
        noCache()
        val kostas = mixTrack("Kostas Charitodiplomenos", "Lost in the Night")
        coEvery { music.search(any(), any(), any(), any()) } returns SearchResult()
        coEvery { music.search("Charitodiplomenos Lost in the Night", any(), any(), SearchScope.ALL) } returns SearchResult(tracks = listOf(kostas))

        val found = runBlocking { resolver.resolve("s1", "Costas Charitodiplomenos", "Lost in the Night", now) }

        assertEquals(kostas, found)
        coVerify(exactly = 3) { music.search(any(), any(), any(), any()) }
    }

    @Test
    fun `the artist word is not searched after a failed search, nor for a one-word artist`() {
        noCache()
        coEvery { music.search(any(), any(), any(), SearchScope.LIBRARY) } throws IOException("offline")
        coEvery { music.search(any(), any(), any(), SearchScope.ALL) } returns SearchResult(tracks = listOf(mixTrack("Someone Else", "Other")))
        runBlocking { resolver.resolve("s1", "Costas Charitodiplomenos", "Lost in the Night", now) }
        coVerify(exactly = 2) { music.search(any(), any(), any(), any()) }

        coEvery { music.search(any(), any(), any(), any()) } returns SearchResult()
        runBlocking { resolver.resolve("s1", "Mariana", "Talk About Love", now) }
        coVerify(exactly = 4) { music.search(any(), any(), any(), any()) }
    }

    @Test
    fun `a title with a part number is searched without it also when the searches returned other tracks`() {
        noCache()
        val listed = mixTrack("Younger Brother", "Sleepwalker Pt. 1")
        coEvery { music.search(any(), any(), any(), any()) } returns SearchResult(tracks = listOf(mixTrack("Younger Brother", "Crumbs")))
        coEvery { music.search("Younger Brother Sleepwalker", any(), any(), SearchScope.ALL) } returns SearchResult(tracks = listOf(listed))

        assertEquals(listed, resolvePart("Sleepwalker Part One"))
    }

    @Test
    fun `the provider's version note is matched like a bracket`() {
        noCache()
        searchGives(SearchScope.LIBRARY)
        searchGives(SearchScope.ALL, mixTrack("Marianna", "Talk About Love").copy(version = "Mixed"))
        assertNull(runBlocking { resolver.resolve("s1", "Marianna", "Talk About Love", now) })

        val remaster = mixTrack("Marianna", "Talk About Love").copy(version = "2011 Remaster")
        searchGives(SearchScope.ALL, remaster)
        assertEquals(remaster, runBlocking { resolver.resolve("s1", "Marianna", "Talk About Love", now) })
    }

    @Test
    fun `an exact artist in any scope wins over a spelling found earlier`() {
        noCache()
        val spelled = mixTrack("Kostas Charitodiplomenos", "Lost in the Night")
        val exact = mixTrack("Costas Charitodiplomenos", "Lost in the Night")
        searchGives(SearchScope.LIBRARY, spelled)
        searchGives(SearchScope.ALL, exact)

        assertEquals(exact, runBlocking { resolver.resolve("s1", "Costas Charitodiplomenos", "Lost in the Night", now) })
    }

    @Test
    fun `the other spelling is searched among the providers only`() {
        noCache()
        coEvery { music.search(any(), any(), any(), any()) } returns SearchResult()

        resolveWithAlt("Kormi Ki Alati")

        coVerify(exactly = 0) { music.search("Bessy Argyraki Kormi Ki Alati", any(), any(), SearchScope.LIBRARY) }
        coVerify(exactly = 1) { music.search("Bessy Argyraki Kormi Ki Alati", any(), any(), SearchScope.ALL) }
    }

    @Test
    fun `a live recording of a title that holds the version word is not taken`() {
        noCache()
        searchGives(SearchScope.LIBRARY)
        searchGives(SearchScope.ALL, mixTrack("Pearl Jam", "Alive").copy(version = "Live"))
        assertNull(runBlocking { resolver.resolve("s1", "Pearl Jam", "Alive", now) })
    }

    @Test
    fun `an exact artist found by the other spelling wins over a namesake found by the title`() {
        noCache()
        val namesake = mixTrack("Kostas Charitodiplomenos", "Νύχτα")
        val exact = mixTrack("Costas Charitodiplomenos", "Nychta")
        coEvery { music.search(any(), any(), any(), any()) } returns SearchResult(tracks = listOf(namesake))
        coEvery { music.search("Costas Charitodiplomenos Nychta", any(), any(), SearchScope.ALL) } returns SearchResult(tracks = listOf(exact))

        val found = runBlocking { resolver.resolve("s1", "Costas Charitodiplomenos", "Νύχτα", now, null, "Nychta") }

        assertEquals(exact, found)
    }

    @Test
    fun `a pick with another spelling gets no artist word search`() {
        noCache()
        coEvery { music.search(any(), any(), any(), any()) } returns SearchResult()

        resolveWithAlt("Kormi Ki Alati")

        coVerify(exactly = 0) { music.search("Argyraki Κορμί κι αλάτι", any(), any(), any()) }
        coVerify(exactly = 3) { music.search(any(), any(), any(), any()) }
    }

    @Test
    fun `a found row of another matcher version is searched again, one of another app version is not`() {
        cached(cachedRow().copy(appVersion = stamp + 1))
        searchGives(SearchScope.LIBRARY, teardrop)
        assertEquals(teardrop, resolve())

        cached(cachedRow().copy(appVersion = (version + 1) * 1000 + AiTrackResolver.MATCHER_VERSION))
        assertEquals("spotify://track/7", resolve()?.uri)
        coVerify(exactly = 1) { music.search(any(), any(), any(), any()) }
    }

    @Test
    fun `a spelling match after a failed search plays but is not stored`() {
        noCache()
        val kostas = mixTrack("Kostas Charitodiplomenos", "Νύχτα")
        coEvery { music.search(any(), any(), any(), SearchScope.LIBRARY) } returns SearchResult(tracks = listOf(kostas))
        coEvery { music.search(any(), any(), any(), SearchScope.ALL) } throws IOException("offline")

        val found = runBlocking { resolver.resolve("s1", "Costas Charitodiplomenos", "Νύχτα", now, null, "Nychta") }

        assertEquals(kostas, found)
        coVerify(exactly = 0) { dao.putResolution(any()) }
    }

    @Test
    fun `a failed title search followed by a found other spelling is stored`() {
        noCache()
        val found = mixTrack("Bessy Argyraki", "Kormi Ki Alati")
        coEvery { music.search(any(), any(), any(), SearchScope.LIBRARY) } throws IOException("offline")
        coEvery { music.search(any(), any(), any(), SearchScope.ALL) } returns SearchResult()
        coEvery { music.search("Bessy Argyraki Kormi Ki Alati", any(), any(), SearchScope.ALL) } returns SearchResult(tracks = listOf(found))

        assertEquals(found, resolveWithAlt("Kormi Ki Alati"))
        coVerify(exactly = 1) { dao.putResolution(match { it.uri == found.uri }) }
    }

    @Test
    fun `unrelated results for a misspelled artist still lead to the artist word search`() {
        noCache()
        val right = mixTrack("Kostas Charitodiplomenos", "Lost In The Night")
        coEvery { music.search(any(), any(), any(), any()) } returns SearchResult()
        coEvery { music.search("Costas Charitodiplomenos Lost in the Night", any(), any(), SearchScope.ALL) } returns
            SearchResult(tracks = listOf(mixTrack("Gracie Abrams", "Lost In The Night"), mixTrack("Alan Walker", "Lost in the Night")))
        coEvery { music.search("Charitodiplomenos Lost in the Night", any(), any(), SearchScope.ALL) } returns SearchResult(tracks = listOf(right))

        val found = runBlocking { resolver.resolve("s1", "Costas Charitodiplomenos", "Lost in the Night", now) }

        assertEquals(right, found)
    }

    @Test
    fun `a spelling match among the first results needs no artist word search`() {
        noCache()
        coEvery { music.search(any(), any(), any(), any()) } returns SearchResult(tracks = listOf(mixTrack("Kostas Charitodiplomenos", "Lost In The Night")))

        runBlocking { resolver.resolve("s1", "Costas Charitodiplomenos", "Lost in the Night", now) }

        coVerify(exactly = 0) { music.search("Charitodiplomenos Lost in the Night", any(), any(), any()) }
    }

    @Test
    fun `an other spelling that differs from the catalogue by spaces alone is found and stored`() {
        noCache()
        val guddo = mixTrack("toe", "Guddo Bai")
        coEvery { music.search(any(), any(), any(), any()) } returns SearchResult()
        coEvery { music.search("toe guddobai", any(), any(), SearchScope.ALL) } returns SearchResult(tracks = listOf(guddo))

        val found = runBlocking { resolver.resolve("s1", "toe", "グッドバイ", now, null, "guddobai") }

        assertEquals(guddo, found)
        coVerify(exactly = 1) { dao.putResolution(match { it.uri == guddo.uri }) }
    }
}
