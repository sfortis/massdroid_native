package net.asksakis.massdroidv2.domain.recommendation.ai

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import net.asksakis.massdroidv2.data.ai.AiToolCall
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.PlayedTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId

class AiMixLibraryTest {

    private val athens = ZoneId.of("Europe/Athens")
    private val music = mockk<MusicRepository>()
    private val history = mockk<PlayHistoryRepository>()
    private val catalog = mockk<AiArtistCatalog>()
    private val rules = AiMixSelection(
        emptyList(), 0, recency(blockedNames = listOf("Blocked Act"), recentUris = setOf(mixTrack("A", "One").uri)), described = true,
    )
    private val library = AiMixLibraryTools(music, history, catalog, Json).open(rules, athens)

    private fun run(tool: String, arguments: String) = runBlocking { library.run(AiToolCall("c", tool, arguments)) }

    private fun at(day: Int, hour: Int = 0, minute: Int = 0) =
        LocalDateTime.of(2026, 12, day, hour, minute).atZone(athens).toInstant().toEpochMilli()

    @Test
    fun `yesterday is a whole local day, and a recording is listed once with its plays`() {
        coEvery { history.getPlayedTracks(any(), any(), any(), any()) } returns listOf(
            PlayedTrack(mixTrack("A", "One").copy(albumName = "First", year = 1999), 3, at(28, 21, 10)),
            PlayedTrack(mixTrack("A", "One", uri = "deezer://track/1"), 1, at(28, 9)),
            PlayedTrack(mixTrack("Blocked Act", "Two"), 1, at(28, 8)),
        )

        val answer = run("listening_history", """{"from": "2026-12-28", "to": "2026-12-28", "order": "most_played", "limit": 10}""")

        assertEquals("1 played tracks:\nt1 | A - One | First (1999) | 3 plays, last 2026-12-28 21:10", answer)
        coVerify { history.getPlayedTracks(at(28), at(29), true, 20) }
        assertEquals(mixTrack("A", "One").uri, library.track("t1")?.uri)
        assertTrue(library.used)
    }

    @Test
    fun `an evening is asked with times, and an open end is now`() {
        coEvery { history.getPlayedTracks(any(), any(), any(), any()) } returns emptyList()
        assertEquals("No played tracks found.", run("listening_history", """{"from": "2026-12-28T18:00"}"""))
        coVerify { history.getPlayedTracks(at(28, 18), Long.MAX_VALUE, false, any()) }
    }

    @Test
    fun `arguments that cannot be used are explained to the model`() {
        assertTrue(run("listening_history", "{}").startsWith("Error: from is missing"))
        assertTrue(run("listening_history", """{"from": "yesterday"}""").startsWith("Error: write a date"))
        assertTrue(run("listening_history", """{"from": "2026-12-28", "to": "2026-12-01"}""").startsWith("Error:"))
        assertTrue(run("library_tracks", "not json").startsWith("Error:"))
        assertTrue(run("delete_library", "{}").startsWith("Error:"))
    }

    @Test
    fun `library tracks are asked in the given order, within the limit, and keep their id`() {
        val liked = mixTrack("A", "Line\nbreak").copy(favorite = true)
        coEvery { music.getTracks(any(), any(), any(), any(), any(), any(), any()) } returns
            listOf(liked, mixTrack("B", "Gone").copy(available = false), mixTrack("C", "Three"))

        val answer = run("library_tracks", """{"liked": true, "order": "most_played", "limit": 5000}""")

        assertEquals("2 library tracks:\nt1 | A - Line break | liked\nt2 | C - Three", answer)
        coVerify { music.getTracks(null, 80, any(), "play_count_desc", true, any(), any()) }
        assertEquals(answer, run("library_tracks", """{"order": "recently_added"}"""))
        assertNull(library.track("t3"))
    }

    @Test
    fun `albums come with their tracks, and one that fails is left out`() {
        val album = Album("7", "library", "Album", "library://album/7", artistNames = "A", year = 2026, favorite = true)
        coEvery { music.getAlbums(any(), any(), any(), any(), any(), any(), any(), any()) } returns listOf(album, album.copy(itemId = "8"))
        coEvery { music.getAlbumTracks("7", "library") } returns List(12) { mixTrack("A", "Song $it") }
        coEvery { music.getAlbumTracks("8", "library") } throws IOException("gone")

        val lines = run("library_albums", """{"order": "recently_added"}""").lines()

        assertEquals("1 library albums:", lines[0])
        assertEquals("Album: A - Album (2026) | liked", lines[1])
        assertEquals("at most eight tracks of an album", 8, lines.drop(2).size)
    }

    @Test
    fun `a failed lookup is told to the model and nothing of the error is`() {
        coEvery { music.getTracks(any(), any(), any(), any(), any(), any(), any()) } throws IOException("http://server.example")
        val answer = run("library_tracks", """{"order": "random"}""")
        assertEquals("The lookup failed.", answer)
        assertFalse(answer.contains("server"))
    }

    @Test
    fun `the tracks of an artist come from the catalogue`() {
        coEvery { catalog.list(any(), any(), any(), any()) } returns
            listOf(RepairArtist("1", "Royksopp", null, listOf(mixTrack("Royksopp", "Eple"))))
        assertEquals("1 tracks of this artist:\nt1 | Royksopp - Eple", run("artist_tracks", """{"artist": "Roykshop"}"""))
    }
}
