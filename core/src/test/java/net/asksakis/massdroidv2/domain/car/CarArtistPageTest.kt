package net.asksakis.massdroidv2.domain.car

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import org.junit.Test

/** The car's artist page lists what the phone's artist page lists, and never ends empty while the artist has tracks (#86). */
class CarArtistPageTest {

    private val repository = mockk<MusicRepository>()

    private fun album(uri: String) = Album(itemId = uri.substringAfterLast('/'), provider = "x", name = uri, uri = uri)

    private fun track(uri: String) = Track(itemId = uri.substringAfterLast('/'), provider = "x", name = uri, uri = uri)

    private fun answers(
        library: List<Album> = emptyList(),
        discography: List<Album> = emptyList(),
        tracks: List<Track> = emptyList(),
        provider: String = "library",
        itemId: String = "768"
    ) {
        coEvery { repository.getArtistAlbums(itemId, provider) } returns library
        coEvery { repository.getArtistDiscography(itemId, provider) } returns discography
        coEvery { repository.getArtistTracks(itemId, provider) } returns tracks
    }

    @Test
    fun `a local-files artist lists its library album although the discography is empty`() = runTest {
        answers(library = listOf(album("library://album/12")), tracks = listOf(track("library://track/1")))

        val page = CarArtistPage.load(repository, "768", "library")

        assertThat((page as CarArtistPage.Albums).albums.map { it.uri }).containsExactly("library://album/12")
    }

    @Test
    fun `library albums come first and the discography adds only what they do not hold`() = runTest {
        answers(
            library = listOf(album("library://album/4"), album("library://album/4")),
            discography = listOf(album("library://album/4"), album("deezer://album/9"), album("deezer://album/9"))
        )

        val page = CarArtistPage.load(repository, "768", "library")

        assertThat((page as CarArtistPage.Albums).albums.map { it.uri })
            .containsExactly("library://album/4", "deezer://album/9").inOrder()
    }

    @Test
    fun `an artist with no album lists its tracks`() = runTest {
        answers(tracks = listOf(track("library://track/1"), track("library://track/2"), track("library://track/1")))

        val page = CarArtistPage.load(repository, "768", "library")

        assertThat((page as CarArtistPage.Tracks).tracks.map { it.uri })
            .containsExactly("library://track/1", "library://track/2").inOrder()
    }

    @Test
    fun `an artist with neither albums nor tracks gives an empty track list`() = runTest {
        answers()

        val page = CarArtistPage.load(repository, "768", "library")

        assertThat(page).isEqualTo(CarArtistPage.Tracks(emptyList()))
    }

    @Test
    fun `a failed discography still lists the library albums`() = runTest {
        answers(library = listOf(album("library://album/12")))
        coEvery { repository.getArtistDiscography("768", "library") } throws IllegalStateException("timeout")

        val page = CarArtistPage.load(repository, "768", "library")

        assertThat((page as CarArtistPage.Albums).albums.map { it.uri }).containsExactly("library://album/12")
    }

    @Test
    fun `a failed discography with no library album fails the page instead of listing tracks`() = runTest {
        answers(tracks = listOf(track("library://track/1")))
        coEvery { repository.getArtistDiscography("768", "library") } throws IllegalStateException("timeout")

        val failure = runCatching { CarArtistPage.load(repository, "768", "library") }.exceptionOrNull()

        assertThat(failure).isInstanceOf(IllegalStateException::class.java)
        coVerify(exactly = 0) { repository.getArtistTracks(any(), any()) }
    }

    @Test
    fun `a provider artist lists its catalogue without asking for the discography again`() = runTest {
        answers(library = listOf(album("deezer://album/9")), provider = "deezer--abc", itemId = "668")

        val page = CarArtistPage.load(repository, "668", "deezer--abc")

        assertThat((page as CarArtistPage.Albums).albums.map { it.uri }).containsExactly("deezer://album/9")
        coVerify(exactly = 0) { repository.getArtistDiscography(any(), any()) }
        coVerify(exactly = 0) { repository.getArtistTracks(any(), any()) }
    }
}
