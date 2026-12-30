package net.asksakis.massdroidv2.domain.recommendation

import net.asksakis.massdroidv2.domain.model.QueueItem
import net.asksakis.massdroidv2.domain.model.Track

/** Why an item leaves a Genre Radio queue. */
internal enum class GenreRadioRemovalReason { BLOCKED_ARTIST, EXCLUDED_TRACK, OFF_GENRE, DUPLICATE, SAME_ARTIST_IN_A_ROW }

internal data class GenreRadioRemoval(val item: QueueItem, val reason: GenreRadioRemovalReason)

/**
 * The items of a radio queue built by the server that the listener should not hear.
 *
 * The server knows neither the listener's blocks nor the skips, and it can repeat a track or an
 * artist. A kept item is the one the next item is compared with, so a removed item in between
 * does not hide two tracks in a row by the same artist.
 */
internal fun genreRadioRemovals(
    items: List<QueueItem>,
    isBlocked: (Track) -> Boolean,
    isExcluded: (Track) -> Boolean,
    isOffGenre: (Track) -> Boolean
): List<GenreRadioRemoval> {
    val seenTrackUris = mutableSetOf<String>()
    var previousArtistKeys = emptySet<String>()
    return items.mapNotNull { item ->
        val track = item.track ?: return@mapNotNull null
        val artistKeys = (track.artistUris + listOfNotNull(track.artistUri))
            .mapNotNullTo(HashSet()) { MediaIdentity.canonicalArtistKey(uri = it) }
        val isRepeat = track.uri.isNotBlank() && !seenTrackUris.add(track.uri)
        val reason = when {
            isBlocked(track) -> GenreRadioRemovalReason.BLOCKED_ARTIST
            isExcluded(track) -> GenreRadioRemovalReason.EXCLUDED_TRACK
            isOffGenre(track) -> GenreRadioRemovalReason.OFF_GENRE
            isRepeat -> GenreRadioRemovalReason.DUPLICATE
            artistKeys.any { it in previousArtistKeys } -> GenreRadioRemovalReason.SAME_ARTIST_IN_A_ROW
            else -> null
        }
        if (reason == null && artistKeys.isNotEmpty()) previousArtistKeys = artistKeys
        reason?.let { GenreRadioRemoval(item, it) }
    }
}
