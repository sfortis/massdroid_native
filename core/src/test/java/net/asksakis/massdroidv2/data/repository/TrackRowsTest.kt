package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import net.asksakis.massdroidv2.data.database.ArtistEntity
import net.asksakis.massdroidv2.data.database.PlayHistoryDao
import net.asksakis.massdroidv2.data.database.TrackArtistEntity
import net.asksakis.massdroidv2.domain.model.Track
import org.junit.Test

/** A play and a like store a track through the same rows. */
class TrackRowsTest {

    private val track = Track(
        itemId = "7",
        provider = "library",
        name = "See You Again",
        uri = "library://track/7",
        artistNames = "Tyler, The Creator, Kali Uchis",
        primaryArtistName = "Tyler, The Creator",
        artistUri = "library://artist/1",
        year = 0,
    )

    @Test
    fun `the track is linked to each credited artist once`() = runBlocking<Unit> {
        val dao = mockk<PlayHistoryDao>(relaxed = true)
        val credits = listOf("library://artist/1" to "Tyler, The Creator", "library://artist/2" to "", "library://artist/1" to "Tyler")

        dao.insertTrackRows(track, trackRowKeys(track, credits)!!)

        coVerify(exactly = 1) { dao.insertArtist(ArtistEntity(uri = "library://artist/1", name = "Tyler, The Creator")) }
        coVerify(exactly = 1) { dao.insertArtist(ArtistEntity(uri = "library://artist/2", name = "")) }
        coVerify(exactly = 1) { dao.insertTrackArtist(TrackArtistEntity("library://track/7", "library://artist/1")) }
        coVerify(exactly = 1) { dao.insertTrackArtist(TrackArtistEntity("library://track/7", "library://artist/2")) }
        coVerify(exactly = 0) { dao.insertAlbum(any()) }
    }

    @Test
    fun `without credits the first artist of the track is taken`() {
        assertThat(trackRowKeys(track, emptyList())?.artists)
            .containsExactly("library://artist/1" to "Tyler, The Creator")
        assertThat(trackRowKeys(track.copy(artistUri = null), emptyList())?.artists).isEmpty()
    }

    @Test
    fun `an artist without a name is stored without one`() {
        // The genre enricher skips empty names. A label such as "Artist" would be looked up on
        // MusicBrainz, and the band found would give its genres to every nameless artist.
        val nameless = track.copy(artistNames = " ", primaryArtistName = "")

        assertThat(trackRowKeys(nameless, emptyList())?.artists).containsExactly("library://artist/1" to "")
        assertThat(trackRowKeys(track, listOf("library://artist/2" to " "))?.artists)
            .containsExactly("library://artist/2" to "")
    }

    @Test
    fun `an unknown year is not stored as zero`() {
        assertThat(validYear(0)).isNull()
        assertThat(validYear(1999)).isEqualTo(1999)
    }
}
