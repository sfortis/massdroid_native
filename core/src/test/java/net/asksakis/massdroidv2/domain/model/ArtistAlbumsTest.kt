package net.asksakis.massdroidv2.domain.model

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import org.junit.Test

/**
 * The artist page's Discography section never repeats a uri the page already shows (#87), and
 * the car and TV artist pages list the library albums before the discography (#86, #97).
 */
class ArtistAlbumsTest {

    private val repository = mockk<MusicRepository>()

    private fun album(uri: String) = Album(itemId = uri.substringAfterLast('/'), provider = "x", name = uri, uri = uri)

    private fun answers(
        library: List<Album> = emptyList(),
        discography: List<Album> = emptyList(),
        provider: String = "library",
        itemId: String = "768"
    ) {
        coEvery { repository.getArtistAlbums(itemId, provider) } returns library
        coEvery { repository.getArtistDiscography(itemId, provider) } returns discography
    }

    @Test
    fun `a pre-2_9 server's merged answer leaves only what the library section does not show`() {
        val library = listOf(album("library://album/4"), album("library://album/7"))
        val merged = listOf(album("library://album/4"), album("library://album/7"), album("jellyfin://album/abc"))

        assertThat(discographyBeyondLibrary(library, merged).map { it.uri })
            .containsExactly("jellyfin://album/abc")
    }

    @Test
    fun `a uri repeated inside the discography is shown once`() {
        val discography = listOf(album("library://album/4"), album("jellyfin://album/abc"), album("library://album/4"))

        assertThat(discographyBeyondLibrary(emptyList(), discography).map { it.uri })
            .containsExactly("library://album/4", "jellyfin://album/abc").inOrder()
    }

    @Test
    fun `a discography that does not overlap the library is kept as it is`() {
        val library = listOf(album("library://album/4"))
        val discography = listOf(album("spotify://album/1"), album("spotify://album/2"))

        assertThat(discographyBeyondLibrary(library, discography)).isEqualTo(discography)
    }

    @Test
    fun `a library album added from a provider is not repeated under its provider uri`() {
        val library = listOf(
            album("library://album/159").copy(providerUris = listOf("deezer--GWnPbDSt://album/12972646"))
        )
        val discography = listOf(album("deezer--GWnPbDSt://album/12972646"), album("deezer--GWnPbDSt://album/7"))

        assertThat(discographyBeyondLibrary(library, discography).map { it.uri })
            .containsExactly("deezer--GWnPbDSt://album/7")
    }

    @Test
    fun `another release with the same name as a library album stays in the discography`() {
        val library = listOf(
            album("library://album/179").copy(name = "Illuminate", providerUris = listOf("deezer--GWnPbDSt://album/409445077"))
        )
        val discography = listOf(
            album("deezer--GWnPbDSt://album/409445077").copy(name = "Illuminate"),
            album("deezer--GWnPbDSt://album/403652817").copy(name = "Illuminate")
        )

        assertThat(discographyBeyondLibrary(library, discography).map { it.uri })
            .containsExactly("deezer--GWnPbDSt://album/403652817")
    }

    @Test
    fun `a local-files artist lists its library album although the discography is empty`() = runTest {
        answers(library = listOf(album("library://album/12")))

        val albums = loadArtistAlbums(repository, "768", "library")

        assertThat(albums.map { it.uri }).containsExactly("library://album/12")
    }

    @Test
    fun `library albums come first and the discography adds only what they do not hold`() = runTest {
        answers(
            library = listOf(album("library://album/4"), album("library://album/4")),
            discography = listOf(album("library://album/4"), album("deezer://album/9"), album("deezer://album/9"))
        )

        val albums = loadArtistAlbums(repository, "768", "library")

        assertThat(albums.map { it.uri }).containsExactly("library://album/4", "deezer://album/9").inOrder()
    }

    @Test
    fun `a failed discography still lists the library albums`() = runTest {
        answers(library = listOf(album("library://album/12")))
        coEvery { repository.getArtistDiscography("768", "library") } throws IllegalStateException("timeout")

        val albums = loadArtistAlbums(repository, "768", "library")

        assertThat(albums.map { it.uri }).containsExactly("library://album/12")
    }

    @Test
    fun `a failed discography with no library album fails the load`() = runTest {
        answers()
        coEvery { repository.getArtistDiscography("768", "library") } throws IllegalStateException("timeout")

        val failure = runCatching { loadArtistAlbums(repository, "768", "library") }.exceptionOrNull()

        assertThat(failure).isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a failed library call fails the load although the discography answered`() = runTest {
        answers(discography = listOf(album("deezer://album/9")))
        coEvery { repository.getArtistAlbums("768", "library") } throws IllegalStateException("timeout")

        val failure = runCatching { loadArtistAlbums(repository, "768", "library") }.exceptionOrNull()

        assertThat(failure).isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a provider artist lists its catalogue without asking for the discography again`() = runTest {
        answers(library = listOf(album("deezer://album/9"), album("deezer://album/9")), provider = "deezer--abc", itemId = "668")

        val albums = loadArtistAlbums(repository, "668", "deezer--abc")

        assertThat(albums.map { it.uri }).containsExactly("deezer://album/9")
        coVerify(exactly = 0) { repository.getArtistDiscography(any(), any()) }
    }
}
