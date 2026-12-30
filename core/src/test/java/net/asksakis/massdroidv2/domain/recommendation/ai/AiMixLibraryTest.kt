package net.asksakis.massdroidv2.domain.recommendation.ai

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import net.asksakis.massdroidv2.data.ai.AiToolCall
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.Playlist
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

    private fun genres(vararg of: Pair<String, List<String>>) {
        coEvery { history.getArtistGenreMapByName(any()) } answers { of.toMap().filterKeys { it in firstArg<Collection<String>>() } }
    }

    @Test
    fun `with a genre the library is read in its order until there are enough`() {
        genres("Miles" to listOf("jazz"), "Nu" to listOf("nu jazz", "electronic"), "Rock" to listOf("rock"))
        val first = List(500) { mixTrack("Rock", "Song $it") }.toMutableList().also { it[499] = mixTrack("Miles", "Blue") }
        coEvery { music.getTracks(any(), 500, 0, any(), true, any(), any()) } returns first
        coEvery { music.getTracks(any(), 500, 500, any(), true, any(), any()) } returns
            listOf(mixTrack("Nu", "Late"), mixTrack("Rock", "Last"), mixTrack("Unknown", "Song"), mixTrack("Nu", "Later"))

        val answer = run("library_tracks", """{"liked": true, "order": "recently_added", "genre": "Jazz", "limit": 2}""")

        assertEquals("2 library tracks:\nt1 | Miles - Blue\nt2 | Nu - Late", answer)
    }

    @Test
    fun `a genre nobody has is answered with the genres in use`() {
        genres("A" to listOf("rock", "indie"), "B" to listOf("rock"))
        coEvery { music.getTracks(any(), any(), any(), any(), any(), any(), any()) } returns listOf(mixTrack("A", "One"), mixTrack("B", "Two"))
        val answer = run("library_tracks", """{"order": "random", "genre": "polka"}""")
        assertEquals("No library tracks found. Genres in use there: rock, indie.", answer)
    }

    @Test
    fun `the play history and the albums are kept to a genre as well`() {
        genres("A" to listOf("jazz"), "B" to listOf("rock"))
        coEvery { history.getPlayedTracks(any(), any(), any(), any()) } returns
            listOf(PlayedTrack(mixTrack("B", "Two"), 1, at(28, 9)), PlayedTrack(mixTrack("A", "Three"), 2, at(28, 8)))
        assertEquals(
            "1 played tracks:\nt1 | A - Three | 2 plays, last 2026-12-28 08:00",
            run("listening_history", """{"from": "2026-12-28", "genre": "jazz"}"""),
        )

        val album = Album("7", "library", "Album", "library://album/7", artistNames = "A, Guest")
        coEvery { music.getAlbums(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            listOf(album.copy(itemId = "8", artistNames = "B"), album)
        coEvery { music.getAlbumTracks("7", "library") } returns listOf(mixTrack("A", "Song"))
        assertEquals(
            listOf("1 library albums:", "Album: A, Guest - Album"),
            run("library_albums", """{"order": "random", "genre": "jazz"}""").lines().take(2),
        )
    }

    private fun playlists(vararg names: String) {
        coEvery { music.getPlaylists(any(), any(), any(), any(), any(), any()) } returns
            names.mapIndexed { index, name -> Playlist("$index", "library", name, "library://playlist/$index") }
    }

    @Test
    fun `a playlist is found by its name whatever the case, accents and punctuation`() {
        playlists("Dark Rock", "Καλοκαίρι - 2026", "Dark Rock Classics")
        coEvery { music.getPlaylistTracks("1", "library", any(), any()) } returns
            listOf(mixTrack("A", "Two"), mixTrack("A", "Two"), mixTrack("Blocked Act", "Three"))
        coEvery { music.getPlaylistTracks("0", "library", any(), any()) } returns listOf(mixTrack("B", "Four"))

        assertEquals("1 tracks of the playlist Καλοκαίρι - 2026:\nt1 | A - Two", run("playlist_tracks", """{"playlist": "καλοκαιρι 2026"}"""))
        assertEquals("the exact name wins", "1 tracks of the playlist Dark Rock:\nt2 | B - Four", run("playlist_tracks", """{"playlist": "dark rock"}"""))
    }

    @Test
    fun `a playlist name that fits several or none is answered with names`() {
        playlists("Dark Rock", "Dark Ambient", "Beats")
        assertEquals("2 playlists, and none with exactly this name:\nDark Rock\nDark Ambient", run("playlist_tracks", """{"playlist": "dark"}"""))
        assertEquals(3, run("playlist_tracks", """{"playlist": "workout"}""").lines().drop(1).size)
        assertEquals("a name without letters is no match for everything", 3, run("playlist_tracks", """{"playlist": "!!"}""").lines().drop(1).size)
        coVerify(exactly = 0) { music.getPlaylistTracks(any(), any(), any(), any()) }
    }

    @Test
    fun `a long playlist is drawn from as a whole, not from its start`() {
        playlists("Long")
        val all = List(400) { mixTrack("A$it", "Song $it") }
        coEvery { music.getPlaylistTracks("0", "library", any(), any()) } returns all

        val lines = run("playlist_tracks", """{"playlist": "Long", "limit": 30}""").lines()

        assertEquals("30 of 400 tracks, drawn at random from the playlist Long:", lines[0])
        val listed = lines.drop(1).map { line -> all.indexOfFirst { it.uri == library.track(line.substringBefore(" |"))?.uri } }
        assertEquals(30, listed.toSet().size)
        assertTrue("tracks past the first 100 are drawn", listed.any { it >= 100 })
    }

    @Test
    fun `with years only music of those years is listed, and none of an unknown year`() {
        val rows = listOf(1989, 1990, 1999, 2000, null).map { mixTrack("A", "Of $it").copy(year = it) }
        coEvery { music.getTracks(any(), 500, 0, any(), any(), any(), any()) } returns rows
        fun titles(years: String) = run("library_tracks", """{"order": "random", $years}""").lines().drop(1).map { it.substringAfter("Of ").substringBefore(" ") }

        assertEquals(listOf("1990", "1999"), titles(""""year_from": 1990, "year_to": 1999"""))
        assertEquals(listOf("2000"), titles(""""year_from": 2000"""))
        assertEquals(listOf("1989"), titles(""""year_to": 1989, "year_from": 0"""))
        assertTrue(run("library_tracks", """{"order": "random", "year_from": 2000, "year_to": 1990}""").startsWith("Error: year_to is before"))
    }

    @Test
    fun `years and a genre are both applied to albums`() {
        genres("A" to listOf("jazz"), "B" to listOf("rock"))
        val album = Album("7", "library", "Right", "library://album/7", artistNames = "A", year = 1995)
        coEvery { music.getAlbums(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            listOf(album.copy(itemId = "8", artistNames = "B"), album.copy(itemId = "9", year = 2005), album)
        coEvery { music.getAlbumTracks(any(), "library") } returns listOf(mixTrack("A", "Song"))

        val lines = run("library_albums", """{"order": "random", "genre": "jazz", "year_from": 1990, "year_to": 1999}""").lines()

        assertEquals(listOf("1 library albums:", "Album: A - Right (1995)"), lines.take(2))
    }
}
