package net.asksakis.massdroidv2.domain.car

import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.model.loadArtistAlbums
import net.asksakis.massdroidv2.domain.repository.MusicRepository

/**
 * What the car's artist page lists: the artist's albums as [loadArtistAlbums] gives them, or,
 * when there is no album at all, the artist's tracks, so the page is not a dead end (#86).
 */
sealed interface CarArtistPage {

    data class Albums(val albums: List<Album>) : CarArtistPage

    data class Tracks(val tracks: List<Track>) : CarArtistPage

    companion object {

        suspend fun load(musicRepository: MusicRepository, itemId: String, provider: String): CarArtistPage {
            // A failed load with no library album throws, so the host gets an error and asks
            // again instead of caching a track list.
            val albums = loadArtistAlbums(musicRepository, itemId, provider)
            if (albums.isNotEmpty()) return Albums(albums)
            return Tracks(musicRepository.getArtistTracks(itemId, provider).distinctBy { it.uri })
        }
    }
}
