package net.asksakis.massdroidv2.domain.recommendation

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.domain.model.QueueItem
import net.asksakis.massdroidv2.domain.model.Track
import org.junit.Test

/** Which items leave the queue that the server built for a Genre Radio. */
class GenreRadioCleanupTest {

    private fun item(id: String, artist: String, artistUri: String, trackUri: String = "spotify--x://track/$id") =
        QueueItem(
            queueItemId = id,
            name = id,
            track = Track(
                itemId = id,
                provider = "spotify--x",
                name = "Track $id",
                uri = trackUri,
                artistNames = artist,
                artistUri = artistUri,
                artistUris = listOf(artistUri)
            )
        )

    private fun removals(
        items: List<QueueItem>,
        excludedArtistUris: Set<String> = emptySet(),
        blocked: BlockedArtists = BlockedArtists.NONE,
        offGenre: Set<String> = emptySet()
    ): Map<String, GenreRadioRemovalReason> = genreRadioRemovals(
        items = items,
        isBlocked = { isArtistExcluded(it, excludedArtistUris, blocked) },
        isExcluded = { false },
        isOffGenre = { it.itemId in offGenre }
    ).associate { it.item.queueItemId to it.reason }

    @Test
    fun `a blocked artist is removed under another provider's uri`() {
        val removed = removals(
            items = listOf(
                item("1", "Zed", "spotify--x://artist/z"),
                item("2", "Etienne Daho", "spotify--x://artist/d"),
            ),
            excludedArtistUris = setOf("deezer--y://artist/3251"),
            blocked = BlockedArtists(uris = setOf("deezer--y://artist/3251"), names = setOf("Étienne Daho"))
        )

        assertThat(removed).containsExactly("2", GenreRadioRemovalReason.BLOCKED_ARTIST)
    }

    @Test
    fun `a suppressed artist is removed by uri`() {
        val removed = removals(
            items = listOf(item("1", "Zed", "library://artist/1"), item("2", "Alma", "library://artist/2")),
            excludedArtistUris = setOf("library://artist/2")
        )

        assertThat(removed).containsExactly("2", GenreRadioRemovalReason.BLOCKED_ARTIST)
    }

    @Test
    fun `a repeated track and a second track in a row by one artist are removed`() {
        val removed = removals(
            listOf(
                item("1", "Zed", "library://artist/1"),
                item("2", "Zed", "library://artist/1"),
                item("3", "Alma", "library://artist/2"),
                item("4", "Zed", "library://artist/1", trackUri = "spotify--x://track/1"),
            )
        )

        assertThat(removed).containsExactly(
            "2", GenreRadioRemovalReason.SAME_ARTIST_IN_A_ROW,
            "4", GenreRadioRemovalReason.DUPLICATE
        )
    }

    @Test
    fun `a removed item does not hide two tracks in a row by one artist`() {
        val removed = removals(
            items = listOf(
                item("1", "Zed", "library://artist/1"),
                item("2", "Alma", "library://artist/2"),
                item("3", "Zed", "library://artist/1"),
            ),
            offGenre = setOf("2")
        )

        assertThat(removed).containsExactly(
            "2", GenreRadioRemovalReason.OFF_GENRE,
            "3", GenreRadioRemovalReason.SAME_ARTIST_IN_A_ROW
        )
    }
}
