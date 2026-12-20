package net.asksakis.massdroidv2.domain.car

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.model.discographyBeyondLibrary
import net.asksakis.massdroidv2.domain.repository.MusicRepository

/**
 * What the car's artist page lists. It follows the phone's artist page: the artist's albums
 * first, then, for a library artist, the provider discography albums the library does not
 * already hold.
 *
 * A library artist whose only provider is local files has its albums under the library id
 * alone: artist_albums on the filesystem mapping answers nothing. The car asked only the
 * discography, so such an artist opened an empty page (#86). When there is no album at all,
 * the page lists the artist's tracks, so it is not a dead end.
 */
sealed interface CarArtistPage {

    data class Albums(val albums: List<Album>) : CarArtistPage

    data class Tracks(val tracks: List<Track>) : CarArtistPage

    companion object {

        private const val TAG = "CarArtistPage"

        /** The providers whose artist_albums holds only what is in the library, as getArtistDiscography reads them. */
        private val LIBRARY_PROVIDERS = setOf("library", "builtin")

        suspend fun load(musicRepository: MusicRepository, itemId: String, provider: String): CarArtistPage {
            val albums = if (provider.lowercase() in LIBRARY_PROVIDERS) {
                coroutineScope {
                    val library = async { musicRepository.getArtistAlbums(itemId, provider) }
                    // Caught inside the async, so a failure does not cancel the library call.
                    val discography = async { runCatching { musicRepository.getArtistDiscography(itemId, provider) } }
                    val inLibrary = library.await().distinctBy { it.uri }
                    val loaded = discography.await()
                    loaded.exceptionOrNull()?.let { failure ->
                        // With library albums to show, the page shows them, as the phone does
                        // while a provider is slow. With none, the failure stands, so the host
                        // gets an error and asks again instead of caching a track list.
                        if (failure is CancellationException || inLibrary.isEmpty()) throw failure
                        Log.w(TAG, "Artist discography failed, listing the library albums: ${failure.message}")
                    }
                    inLibrary + discographyBeyondLibrary(inLibrary, loaded.getOrDefault(emptyList()))
                }
            } else {
                // A provider artist's artist_albums is already its whole catalogue.
                musicRepository.getArtistAlbums(itemId, provider).distinctBy { it.uri }
            }
            if (albums.isNotEmpty()) return Albums(albums)
            return Tracks(musicRepository.getArtistTracks(itemId, provider).distinctBy { it.uri })
        }
    }
}
