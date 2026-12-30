package net.asksakis.massdroidv2.domain.player

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.domain.model.Chapter
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.NowPlaying
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.domain.model.QueueItem
import net.asksakis.massdroidv2.domain.model.QueueState
import net.asksakis.massdroidv2.domain.model.Track
import org.junit.Test

class NowPlayingDisplayTest {

    private val lastSeen = NowPlayingDisplay("Old", "Someone", "Then", "old.jpg", 100.0)

    private fun player(media: NowPlaying? = null) = Player(playerId = "p", displayName = "Hall", currentMedia = media)

    private fun queue(track: Track?, imageUrl: String? = null, duration: Double = 0.0) =
        QueueState(queueId = "p", currentItem = QueueItem("i", track = track, imageUrl = imageUrl, duration = duration))

    private val track = Track(
        itemId = "1", provider = "library", name = "Song", uri = "library://track/1", artistNames = "Band", albumName = "Record",
    )

    @Test
    fun `the track of the queue comes first, and its item fills the cover and the length`() {
        val shown = NowPlayingDisplay.of(
            queue(track, imageUrl = "item.jpg", duration = 200.0),
            player(NowPlaying(title = "Other", imageUrl = "media.jpg", duration = 5.0)),
            lastSeen,
        )

        assertThat(shown).isEqualTo(NowPlayingDisplay("Song", "Band", "Record", "item.jpg", 200.0))
    }

    @Test
    fun `without a track the player's own report is shown`() {
        val media = NowPlaying(title = "Line in", artist = "", album = "", imageUrl = "media.jpg", duration = 5.0)

        assertThat(NowPlayingDisplay.of(queue = null, player = player(media), lastSeen = lastSeen))
            .isEqualTo(NowPlayingDisplay("Line in", "", "", "media.jpg", 5.0))
    }

    @Test
    fun `the cover of the last track is not shown under another title`() {
        val shown = NowPlayingDisplay.of(queue = null, player = player(NowPlaying(title = "Line in")), lastSeen = lastSeen)

        assertThat(shown.imageUrl).isNull()
    }

    @Test
    fun `a report without a title does not blank what was seen last`() {
        assertThat(NowPlayingDisplay.of(queue = null, player = player(NowPlaying()), lastSeen = lastSeen)).isEqualTo(lastSeen)
        assertThat(NowPlayingDisplay.of(queue = null, player = null)).isEqualTo(NowPlayingDisplay())
    }

    @Test
    fun `an audiobook shows its authors and its chapter`() {
        val book = track.copy(
            mediaType = MediaType.AUDIOBOOK,
            chapters = listOf(Chapter(position = 1, name = "One", start = 0.0), Chapter(position = 2, name = "Two", start = 10.0)),
            authors = listOf("A. Writer", "B. Writer"),
        )

        val inChapter = NowPlayingDisplay.of(queue(book), player(), chapterIndex = 1)
        val before = NowPlayingDisplay.of(queue(book), player(), chapterIndex = -1)

        assertThat(inChapter.artist).isEqualTo("A. Writer, B. Writer")
        assertThat(inChapter.album).isEqualTo("Chapter 2 of 2")
        assertThat(before.album).isEqualTo("Record")
    }
}
