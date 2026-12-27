package net.asksakis.massdroidv2.data.musicbrainz

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import net.asksakis.massdroidv2.data.database.PlayHistoryDao
import org.junit.Test

/**
 * The bio lookup puts the id Music Assistant reports into a musicbrainz.org URL path,
 * so only a value in the UUID form may get there; anything else falls back to the
 * name search, as when no id is known.
 */
class ArtistBioMbidTest {

    private val dao = mockk<PlayHistoryDao>(relaxed = true)
    private val genreResolver = mockk<MusicBrainzGenreResolver>(relaxed = true)
    private val wikipedia = mockk<WikipediaSummaries>(relaxed = true)
    private val resolver = ArtistBioResolver(
        dao, Json { ignoreUnknownKeys = true }, mockk(relaxed = true), genreResolver, wikipedia
    )

    @Test
    fun `an id that is not a MusicBrainz id is not put into a URL`() = runBlocking<Unit> {
        coEvery { dao.getMusicBrainzTags(any()) } returns null
        coEvery { genreResolver.findMbidForBio("Wild") } returns Lookup.Missing
        val urls = mutableListOf<String>()
        val url = slot<String>()
        every { wikipedia.fetch(capture(url)) } answers { urls += url.captured; WikipediaSummaries.Fetched.Missing }

        resolver.resolve("Wild", mbid = "../recording/x")

        assertThat(urls).isEmpty()
        coVerify { genreResolver.findMbidForBio("Wild") }
    }

    @Test
    fun `a MusicBrainz id is looked up directly`() = runBlocking<Unit> {
        coEvery { dao.getMusicBrainzTags(any()) } returns null
        val urls = mutableListOf<String>()
        val url = slot<String>()
        every { wikipedia.fetch(capture(url)) } answers { urls += url.captured; WikipediaSummaries.Fetched.Missing }

        resolver.resolve("Wild", mbid = "a4884e68-a658-4270-a609-8e7ea5c7bced")

        assertThat(urls.single()).contains("/artist/a4884e68-a658-4270-a609-8e7ea5c7bced?")
        coVerify(exactly = 0) { genreResolver.findMbidForBio(any()) }
    }

    @Test
    fun `a 503 on the artist lookup holds MusicBrainz off and stores no empty bio`() = runBlocking<Unit> {
        val limiter = mockk<MusicBrainzRateLimiter>(relaxed = true)
        val bios = ArtistBioResolver(dao, Json { ignoreUnknownKeys = true }, limiter, genreResolver, wikipedia)
        coEvery { dao.getMusicBrainzTags(any()) } returns null
        every { wikipedia.fetch(any()) } returns WikipediaSummaries.Fetched.Failed(rateLimited = true, retryAfterSeconds = 20)

        assertThat(bios.resolve("Wild", mbid = "a4884e68-a658-4270-a609-8e7ea5c7bced")).isNull()

        coVerify { limiter.acquire(priority = true) }
        coVerify { limiter.backOff(20) }
        coVerify(exactly = 0) { dao.upsertArtistBio(any(), any(), any()) }
    }

    @Test
    fun `a name search MusicBrainz did not answer stores no empty bio, and one that found nobody does`() = runBlocking<Unit> {
        coEvery { dao.getMusicBrainzTags(any()) } returns null
        coEvery { genreResolver.findMbidForBio("Wild") } returns Lookup.Unavailable
        resolver.resolve("Wild")
        coVerify(exactly = 0) { dao.upsertArtistBio(any(), any(), any()) }

        coEvery { genreResolver.findMbidForBio("Wild") } returns Lookup.Missing
        resolver.resolve("Wild")
        coVerify(exactly = 1) { dao.upsertArtistBio("wild", "", any()) }
    }

    @Test
    fun `a failed Wikipedia call shows the disambiguation without storing it`() = runBlocking<Unit> {
        coEvery { dao.getMusicBrainzTags(any()) } returns null
        every { wikipedia.fetch(any()) } returns WikipediaSummaries.Fetched.Body("""{"disambiguation": "Belgian band", "relations": []}""")
        every { wikipedia.summaryFor(any(), any()) } returns WikipediaSummaries.Summary.Failed

        assertThat(resolver.resolve("Wild", mbid = "a4884e68-a658-4270-a609-8e7ea5c7bced")).isEqualTo("Belgian band")

        coVerify(exactly = 0) { dao.upsertArtistBio(any(), any(), any()) }
    }
}
