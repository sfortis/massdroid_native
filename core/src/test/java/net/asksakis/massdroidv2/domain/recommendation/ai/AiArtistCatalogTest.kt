package net.asksakis.massdroidv2.domain.recommendation.ai

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.recommendation.BlockedArtists
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.SearchResult
import net.asksakis.massdroidv2.domain.repository.SearchScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class AiArtistCatalogTest {

    private val music = mockk<MusicRepository>()
    private val catalog = AiArtistCatalog(music)

    private fun artist(name: String, id: String, provider: String = "deezer") =
        Artist(itemId = id, provider = provider, name = name, uri = "$provider://artist/$id")

    private fun artistsFor(query: String, vararg artists: Artist) {
        coEvery { music.search(query, listOf(MediaType.ARTIST), any(), SearchScope.ALL) } returns SearchResult(artists = artists.toList())
    }

    private fun topTracks(id: String, vararg titles: String) {
        coEvery { music.getArtistTopTracks(id, any(), any()) } returns titles.map { mixTrack("A$id", it, "deezer://track/$id-$it") }
    }

    private fun list(
        vararg wants: RepairWant,
        perArtist: Int = 15,
        selection: AiMixSelection = AiMixSelection(emptyList(), 0, recency()),
    ) = runBlocking { catalog.list(wants.toList(), perArtist, selection) }

    @Before
    fun setUp() {
        coEvery { music.search(any(), any(), any(), any()) } returns SearchResult()
        coEvery { music.getArtistTopTracks(any(), any(), any()) } returns emptyList()
        coEvery { music.getArtistTracks(any(), any()) } returns emptyList()
    }

    @Test
    fun `an exact name is taken before a spelling variant, and related artists are not taken`() {
        artistsFor("Anna Vissi", artist("Anna Vissi", "1"), artist("Anna Visi", "2"), artist("Despina Vandi", "3"))
        topTracks("1", "Autostop")
        topTracks("2", "Other")
        topTracks("3", "Third")

        val listed = list(RepairWant("Anna Vissi", "Otostop"))

        assertEquals(listOf("1" to "Anna Vissi"), listed.map { it.label to it.name })
        assertEquals("Otostop", listed.single().missedTitle)
        assertEquals(listOf("Autostop"), listed.single().tracks.map { it.name })
    }

    @Test
    fun `a spelling variant is taken when no name is exact`() {
        artistsFor("Costas Charitodiplomenos", artist("Kostas Charitodiplomenos", "4517961"))
        topTracks("4517961", "Lost In The Night")

        val listed = list(RepairWant("Costas Charitodiplomenos", null))

        assertEquals(listOf("Kostas Charitodiplomenos"), listed.map { it.name })
    }

    @Test
    fun `an empty entry with the exact name gives way to a spelling variant that has tracks`() {
        artistsFor("Costas Charitodiplomenos", artist("Costas Charitodiplomenos", "10278512"), artist("Kostas Charitodiplomenos", "4517961"))
        topTracks("4517961", "Lost In The Night")

        val listed = list(RepairWant("Costas Charitodiplomenos", "Lost in the Night"))

        assertEquals(listOf("1" to "Kostas Charitodiplomenos"), listed.map { it.label to it.name })
    }

    @Test
    fun `two artists of one name are listed apart, and an empty one is left out`() {
        artistsFor("Mariana", artist("Mariana", "1"), artist("Mariana", "2"), artist("Mariana", "3"))
        topTracks("1", "Talk About Love", "Shared")
        topTracks("2", "Shared", "Other Song")

        val listed = list(RepairWant("Mariana", null))

        assertEquals(listOf("1", "1b"), listed.map { it.label })
        assertEquals(listOf("Talk About Love", "Shared"), listed[0].tracks.map { it.name })
        assertEquals("a title listed for the first one is not listed again", listOf("Other Song"), listed[1].tracks.map { it.name })
        coVerify(exactly = 0) { music.getArtistTopTracks("3", any(), any()) }

        val numbered = list(RepairWant("Nobody", null), RepairWant("Mariana", null))
        assertEquals("labels have no gaps", listOf("1", "1b"), numbered.map { it.label })
    }

    @Test
    fun `other recordings, set tracks, refused tracks and blocked artists are not listed`() {
        artistsFor("Massive Attack", artist("Massive Attack", "612"))
        topTracks("612", "Teardrop", "Angel (Live)", "Unfinished Sympathy - Radio Edit", "Protection", "Karmacoma")
        coEvery { music.getArtistTopTracks("612", any(), any()) } returns listOf(
            mixTrack("Massive Attack", "Teardrop", "deezer://track/1"),
            mixTrack("Massive Attack", "Angel (Live)", "deezer://track/2"),
            mixTrack("Massive Attack", "Unfinished Sympathy - Radio Edit", "deezer://track/3"),
            mixTrack("Massive Attack", "Protection", "deezer://track/4").copy(version = "Mixed"),
            mixTrack("Massive Attack", "Karmacoma", "deezer://track/5"),
            mixTrack("Massive Attack", "Safe from Harm", "deezer://track/6"),
        )
        val selection = AiMixSelection(emptyList(), 0, recency(recentUris = setOf("deezer://track/5")))

        val listed = list(RepairWant("Massive Attack", null), selection = selection)

        assertEquals(listOf("Teardrop", "Safe from Harm"), listed.single().tracks.map { it.name })

        artistsFor("Tricky", artist("Tricky", "7"))
        topTracks("7", "Hell Is Round the Corner")
        val blocked = AiMixSelection(emptyList(), 0, recency(blockedNames = listOf("Tricky")))
        assertTrue(list(RepairWant("Tricky", null), selection = blocked).isEmpty())
        coVerify(exactly = 0) { music.getArtistTopTracks("7", any(), any()) }
    }

    @Test
    fun `the list is cut to the titles per artist`() {
        artistsFor("Air", artist("Air", "369"))
        topTracks("369", *(1..40).map { "Song $it" }.toTypedArray())

        assertEquals(25, list(RepairWant("Air", null), perArtist = 25).single().tracks.size)
        assertEquals(15, list(RepairWant("Air", null), perArtist = 15).single().tracks.size)
        coVerify { music.getArtistTopTracks("369", any(), 50) }
        coVerify { music.getArtistTopTracks("369", any(), 30) }
    }

    @Test
    fun `a library artist with no top tracks is asked for its library tracks`() {
        artistsFor("Local Band", artist("Local Band", "12", provider = "library"))
        coEvery { music.getArtistTracks("12", "library") } returns listOf(mixTrack("Local Band", "Home Recording"))

        assertEquals(listOf("Home Recording"), list(RepairWant("Local Band", null)).single().tracks.map { it.name })

        artistsFor("Stream Band", artist("Stream Band", "13"))
        coEvery { music.getArtistTracks("13", any()) } returns listOf(mixTrack("Stream Band", "Never Asked"))
        assertTrue(list(RepairWant("Stream Band", null)).isEmpty())
        coVerify(exactly = 0) { music.getArtistTracks("13", any()) }
    }

    @Test
    fun `an artist whose calls fail is left out, and the others are listed`() {
        artistsFor("Air", artist("Air", "369"))
        topTracks("369", "La Femme d'Argent")
        coEvery { music.search("Broken", any(), any(), any()) } throws IOException("offline")
        artistsFor("Slow", artist("Slow", "8"))
        coEvery { music.getArtistTopTracks("8", any(), any()) } throws IOException("offline")

        val listed = list(RepairWant("Broken", null), RepairWant("Slow", null), RepairWant("Air", null))

        assertEquals(listOf("1" to "Air"), listed.map { it.label to it.name })
    }

    @Test
    fun `artists are looked up at the same time`() = runTest {
        for (n in 1..5) {
            artistsFor("Act $n", artist("Act $n", "$n"))
            coEvery { music.getArtistTopTracks("$n", any(), any()) } coAnswers {
                delay(300)
                listOf(mixTrack("Act $n", "Song $n", "deezer://track/$n"))
            }
        }

        val listed = catalog.list((1..5).map { RepairWant("Act $it", null) }, 15, AiMixSelection(emptyList(), 0, recency()))

        assertEquals(5, listed.size)
        assertEquals("four lanes, so the fifth artist waits for one", 600L, testScheduler.currentTime)
    }

    @Test
    fun `an artist not done by the catalogue's deadline is left out, and the others are kept`() = runTest {
        artistsFor("Air", artist("Air", "369"))
        topTracks("369", "La Femme d'Argent")
        coEvery { music.search("Slow", any(), any(), any()) } coAnswers {
            delay(6_000)
            SearchResult(artists = listOf(artist("Slow", "8")))
        }
        coEvery { music.getArtistTopTracks("8", any(), any()) } coAnswers {
            delay(6_000)
            listOf(mixTrack("Slow", "Late Song"))
        }

        val listed = catalog.list(listOf(RepairWant("Slow", null), RepairWant("Air", null)), 15, AiMixSelection(emptyList(), 0, recency()), 10_000)

        assertEquals(listOf("Air"), listed.map { it.name })
        // The deadline is counted on the real clock, so a few real milliseconds come off it.
        assertTrue("${testScheduler.currentTime}", testScheduler.currentTime in 9_900L..10_000L)
    }

    @Test
    fun `a blocked artist is not listed under another spelling`() {
        artistsFor("Costas Charitodiplomenos", artist("Costas Charitodiplomenos", "10278512"), artist("Kostas Charitodiplomenos", "4517961"))
        topTracks("4517961", "Lost In The Night")
        val byName = AiMixSelection(emptyList(), 0, recency(blockedNames = listOf("Costas Charitodiplomenos")))
        assertTrue(list(RepairWant("Costas Charitodiplomenos", null), selection = byName).isEmpty())

        val blockedEntry = recency().copy(blockedArtists = BlockedArtists(setOf("deezer://artist/10278512"), emptyList()))
        assertTrue(list(RepairWant("Costas Charitodiplomenos", null), selection = AiMixSelection(emptyList(), 0, blockedEntry)).isEmpty())
        coVerify(exactly = 0) { music.getArtistTopTracks("4517961", any(), any()) }
    }

    @Test
    fun `an exact name whose tracks the mix refuses does not hand over to another act`() {
        artistsFor("Anna Vissi", artist("Anna Vissi", "1"), artist("Anna Visi", "2"))
        topTracks("1", "Autostop (Live)")
        topTracks("2", "Other")

        assertTrue(list(RepairWant("Anna Vissi", null)).isEmpty())
        coVerify(exactly = 0) { music.getArtistTopTracks("2", any(), any()) }
    }

    @Test
    fun `a title is listed once under its plain form, and a title in the set is not listed`() {
        artistsFor("Blur", artist("Blur", "5"))
        topTracks("5", "Tender", "Tender (2012 Remaster)", "Beetlebum - Remastered 2009", "Song 2")
        val fresh = AiMixSelection(emptyList(), 0, recency())
        fresh.accept(mixTrack("Other", "Song 2", "deezer://track/5-Song 2"), own = false)

        assertEquals(listOf("Tender", "Beetlebum - Remastered 2009"), list(RepairWant("Blur", null), selection = fresh).single().tracks.map { it.name })
    }

    @Test
    fun `an exact name whose track call failed does not hand over to another act`() {
        artistsFor("Anna Vissi", artist("Anna Vissi", "1"), artist("Anna Visi", "2"))
        coEvery { music.getArtistTopTracks("1", any(), any()) } throws IOException("offline")
        topTracks("2", "Other")

        assertTrue(list(RepairWant("Anna Vissi", null)).isEmpty())
        coVerify(exactly = 0) { music.getArtistTopTracks("2", any(), any()) }
    }

    @Test
    fun `a short top list is filled from a track search, with tracks of this very artist only`() {
        artistsFor("Jimpster", artist("Jimpster", "257909"))
        topTracks("257909", "The Passion")
        coEvery { music.search("Jimpster", listOf(MediaType.TRACK), any(), SearchScope.ALL) } returns SearchResult(
            tracks = listOf(
                mixTrack("Jimpster", "Sanguine", "deezer://track/s1").copy(artistUri = "deezer://artist/257909"),
                mixTrack("Jimpster", "The Passion", "deezer://track/257909-The Passion").copy(artistUri = "deezer://artist/257909"),
                mixTrack("Jimpster", "Namesake Song", "deezer://track/s2").copy(artistUri = "deezer://artist/999"),
                mixTrack("Session Victim", "Behind The Glass", "deezer://track/s3").copy(artistUri = "deezer://artist/378193"),
            ),
        )

        assertEquals(listOf("The Passion", "Sanguine"), list(RepairWant("Jimpster", null)).single().tracks.map { it.name })
    }

    @Test
    fun `a full top list asks no track search`() {
        artistsFor("Air", artist("Air", "369"))
        topTracks("369", *(1..40).map { "Song $it" }.toTypedArray())

        list(RepairWant("Air", null), perArtist = 15)

        coVerify(exactly = 0) { music.search(any(), listOf(MediaType.TRACK), any(), any()) }
    }

    @Test
    fun `a library artist with a short list is not filled from a search, which would take a namesake`() {
        artistsFor("Nirvana", artist("Nirvana", "77", provider = "library"))
        coEvery { music.getArtistTopTracks("77", "library", any()) } returns listOf(mixTrack("Nirvana", "Rainbow Chaser"))
        coEvery { music.search("Nirvana", listOf(MediaType.TRACK), any(), any()) } returns
            SearchResult(tracks = listOf(mixTrack("Nirvana", "Lithium", "deezer://track/l").copy(artistUri = "deezer://artist/415")))

        assertEquals(listOf("Rainbow Chaser"), list(RepairWant("Nirvana", null)).single().tracks.map { it.name })
        coVerify(exactly = 0) { music.search(any(), listOf(MediaType.TRACK), any(), any()) }
    }
}
