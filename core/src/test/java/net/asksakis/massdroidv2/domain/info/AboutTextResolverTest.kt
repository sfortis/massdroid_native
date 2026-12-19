package net.asksakis.massdroidv2.domain.info

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import net.asksakis.massdroidv2.data.musicbrainz.AlbumInfoResolver
import net.asksakis.massdroidv2.data.musicbrainz.ArtistBioResolver
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A screen keeps the space under the cover while the about text is looked up, but not for
 * longer than the grace time: a lookup can wait minutes behind the MusicBrainz back-off.
 */
class AboutTextResolverTest {

    private val bio = mockk<ArtistBioResolver>()
    private val resolver = AboutTextResolver(mockk<MusicRepository>(), mockk<AlbumInfoResolver>(), bio)

    private fun track(artist: String, name: String = "Song") =
        Track(itemId = "$artist-$name", provider = "deezer", name = name, uri = "deezer://track/$artist-$name", artistNames = artist)

    private fun bioAfter(artist: String, ms: Long, text: String?) {
        coEvery { bio.resolve(artist, null) } coAnswers {
            delay(ms)
            text
        }
    }

    /** advanceUntilIdle does not run backgroundScope, so the clock is moved past every delay of the tests. */
    private fun TestScope.settle() {
        testScheduler.advanceTimeBy(120_000)
        testScheduler.runCurrent()
    }

    private fun shown(artist: String, text: String) = AboutText.Shown(text, AboutSubject.ARTIST, artist)

    private fun TestScope.follow(tracks: MutableStateFlow<Track?>): MutableList<Pair<Long, AboutText>> {
        val seen = mutableListOf<Pair<Long, AboutText>>()
        backgroundScope.launch { resolver.follow(tracks).collect { seen += testScheduler.currentTime to it } }
        return seen
    }

    @Test
    fun `an answer within the grace time is shown at once`() = runTest {
        bioAfter("Air", 6_000, "French duo")
        val seen = follow(MutableStateFlow(track("Air")))

        settle()

        assertEquals(listOf(0L to AboutText.Loading, 6_000L to shown("Air", "French duo")), seen)
    }

    @Test
    fun `a late answer closes the space at the grace time and shows the text when it comes`() = runTest {
        bioAfter("Air", 60_000, "French duo")
        val seen = follow(MutableStateFlow(track("Air")))

        settle()

        assertEquals(
            listOf(0L to AboutText.Loading, AboutTextResolver.LAYOUT_GRACE_MS to AboutText.Absent, 60_000L to shown("Air", "French duo")),
            seen,
        )
    }

    @Test
    fun `a late answer of nothing leaves the space closed`() = runTest {
        bioAfter("Air", 60_000, null)
        val seen = follow(MutableStateFlow(track("Air")))

        settle()

        assertEquals(listOf(0L to AboutText.Loading, AboutTextResolver.LAYOUT_GRACE_MS to AboutText.Absent), seen)
    }

    @Test
    fun `a new artist during the wait drops the old lookup, and a track of the same subject asks nothing`() = runTest {
        bioAfter("Air", 60_000, "French duo")
        bioAfter("Moby", 500, "American musician")
        val tracks = MutableStateFlow<Track?>(track("Air"))
        val seen = follow(tracks)

        testScheduler.advanceTimeBy(20_000)
        tracks.value = track("Air", "Another Song")
        testScheduler.advanceTimeBy(1_000)
        tracks.value = track("Moby")
        settle()

        assertEquals(
            listOf(
                0L to AboutText.Loading,
                AboutTextResolver.LAYOUT_GRACE_MS to AboutText.Absent,
                21_000L to AboutText.Loading,
                21_500L to shown("Moby", "American musician"),
            ),
            seen,
        )
        coVerify(exactly = 1) { bio.resolve("Air", null) }
    }
}
