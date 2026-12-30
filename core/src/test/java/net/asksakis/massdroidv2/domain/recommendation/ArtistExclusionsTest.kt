package net.asksakis.massdroidv2.domain.recommendation

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import net.asksakis.massdroidv2.data.genre.GenreRepository
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.repository.BlockedArtistInfo
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import org.junit.Test

/**
 * The owner's rule: a blocked artist is excluded everywhere, always, and an artist the app
 * learned the listener skips is excluded only while Smart Listening is on.
 */
class ArtistExclusionsTest {

    private fun artist(uri: String, name: String, vararg genres: String) = Artist(
        itemId = uri.substringAfterLast('/'),
        provider = uri.substringBefore("://"),
        name = name,
        uri = uri,
        genres = genres.toList()
    )

    private val blocked = artist("library://artist/1", "Étienne Daho", "chanson")
    private val suppressed = artist("library://artist/2", "Skipped", "metal")
    private val liked = artist("library://artist/3", "Liked", "indie pop")

    private val listening = mockk<SmartListeningRepository> {
        coEvery { getBlockedArtists() } returns listOf(BlockedArtistInfo(blocked.uri, blocked.name, 1L))
        coEvery { getSuppressedArtistUris(any()) } returns setOf(suppressed.uri)
    }

    private suspend fun exclusions(smartListening: Boolean): ArtistExclusions {
        val settings = mockk<SettingsRepository> { every { smartListeningEnabled } returns flowOf(smartListening) }
        return listening.artistExclusions(settings)
    }

    @Test
    fun `with Smart Listening off a blocked artist is excluded and a learned one is not`() = runTest {
        val exclusions = exclusions(smartListening = false)

        assertThat(exclusions.excludes(blocked)).isTrue()
        assertThat(exclusions.excludes(suppressed)).isFalse()
        assertThat(exclusions.excludes(liked)).isFalse()
    }

    @Test
    fun `with Smart Listening on both are excluded`() = runTest {
        val exclusions = exclusions(smartListening = true)

        assertThat(exclusions.uris).containsExactly(blocked.uri, suppressed.uri)
        assertThat(exclusions.excludes(suppressed)).isTrue()
        assertThat(exclusions.excludes(liked)).isFalse()
    }

    @Test
    fun `a blocked artist is excluded under another provider's uri and spelling`() = runTest {
        val exclusions = exclusions(smartListening = false)

        assertThat(exclusions.excludes(artist("spotify://artist/7xYz", "Etienne Daho"))).isTrue()
    }

    @Test
    fun `a genre with only a blocked artist has no tile, even when the play history knows the artist`() = runTest {
        val music = mockk<MusicRepository>(relaxed = true) {
            coEvery { getArtists(any(), any(), any(), any(), any(), any(), any(), any()) } returns listOf(blocked, liked)
        }
        val genres = mockk<GenreRepository>(relaxed = true) {
            coEvery { genreArtistMap() } returns mapOf("chanson" to listOf(blocked.uri))
        }

        val content = DiscoverContentLoader(music, genres).load(exclusions(smartListening = false))

        assertThat(content.genreItems.map { it.name }).containsExactly("indie pop")
        assertThat(content.genreArtists.values.flatten()).containsExactly(liked.uri)
        // Still among the loaded artists, so Discover does not suggest them as new.
        assertThat(content.mergedArtists).contains(blocked)
    }
}
