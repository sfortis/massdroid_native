package net.asksakis.massdroidv2.domain.car

import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Track

/**
 * The links from the playing track to its artist and its album (#86): a tap on the album or the
 * artist line of the car's playing screen opens that item. They are the ids the car's lists use
 * ([CarMediaId.Item]), so a link opens the page a list row would open.
 */
object CarNowPlayingLinks {

    /** The browse ids the playing track links to; null where there is nothing to open. */
    data class Links(val artistMediaId: String?, val albumMediaId: String?) {
        companion object {
            val None = Links(artistMediaId = null, albumMediaId = null)
        }
    }

    private const val LIBRARY_ARTIST_PREFIX = "library://artist/"

    /**
     * The links of the playing [track]. Only a music track has them: a radio station, a podcast
     * episode or an audiobook has no artist or album page to open. A link needs a name to show
     * as well as an id. The artist is the track's first one, through its library entry when the
     * app has mapped it there, because the library entry is the one whose page lists the
     * artist's albums wherever the track came from.
     */
    fun forTrack(track: Track?): Links {
        if (track == null || track.mediaType != MediaType.TRACK) return Links.None
        val artist = track.artistNames.takeIf { it.isNotBlank() }?.let {
            val libraryId = track.artistUri?.takeIf { uri -> uri.startsWith(LIBRARY_ARTIST_PREFIX) }
                ?.removePrefix(LIBRARY_ARTIST_PREFIX)
                ?.takeIf { id -> id.isNotBlank() }
            when {
                libraryId != null -> linkTo(CarMediaId.Kind.ARTIST, "library", libraryId)
                !track.artistProvider.isNullOrBlank() && !track.artistItemId.isNullOrBlank() ->
                    linkTo(CarMediaId.Kind.ARTIST, track.artistProvider, track.artistItemId)
                else -> null
            }
        }
        val album = track.albumName.takeIf { it.isNotBlank() }?.let {
            if (!track.albumProvider.isNullOrBlank() && !track.albumItemId.isNullOrBlank()) {
                linkTo(CarMediaId.Kind.ALBUM, track.albumProvider, track.albumItemId)
            } else {
                null
            }
        }
        return Links(artistMediaId = artist, albumMediaId = album)
    }

    private fun linkTo(kind: CarMediaId.Kind, provider: String, itemId: String): String =
        CarMediaId.Item(kind, provider, itemId).text
}
