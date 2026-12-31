package net.asksakis.massdroidv2.domain.recommendation

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import org.junit.Test

/** Music Assistant is asked for an artist's tracks by the id of the artist, never by the whole uri. */
class MixArtistTracksTest {

    private val music = mockk<MusicRepository>()
    private val history = mockk<PlayHistoryRepository>(relaxed = true) {
        coEvery { getCachedArtistTracks(any(), any()) } returns null
    }
    private val inputs = mockk<MixInputs> { every { artistByUri } returns emptyMap() }
    private val artistTracks = MixArtistTracks(music, mockk(relaxed = true), history, inputs)

    private suspend fun fetch(identity: String) =
        artistTracks.fetchTracksByArtist(listOf(identity)) { _, tracks -> tracks }

    @Test
    fun `an artist without library tracks is asked for once`() = runTest {
        coEvery { music.getArtistTracks(any(), any()) } returns emptyList()

        assertThat(fetch("library://artist/40")).isEmpty()

        coVerify(exactly = 1) { music.getArtistTracks("40", "library") }
        confirmVerified(music)
    }

    @Test
    fun `an artist known under another provider is asked for there first and then by its own uri`() = runTest {
        val uri = "library://artist/40"
        every { inputs.artistByUri } returns mapOf(
            uri to Artist(itemId = "a1", provider = "deezer", name = "Zed", uri = uri)
        )
        val track = Track(itemId = "7", provider = "library", name = "Song", uri = "library://track/7", genres = listOf("rock"))
        coEvery { music.getArtistTracks("a1", "deezer") } returns emptyList()
        coEvery { music.getArtistTracks("40", "library") } returns listOf(track)

        assertThat(fetch(uri)).containsExactly(uri, listOf(track))
    }

    @Test
    fun `an identity that is a bare id is asked for in the library`() = runTest {
        coEvery { music.getArtistTracks(any(), any()) } returns emptyList()

        fetch("40")

        coVerify(exactly = 1) { music.getArtistTracks("40", "library") }
        confirmVerified(music)
    }
}
