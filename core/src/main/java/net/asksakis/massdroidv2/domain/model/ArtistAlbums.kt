package net.asksakis.massdroidv2.domain.model

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import net.asksakis.massdroidv2.domain.repository.MusicRepository

private const val TAG = "ArtistAlbums"

/** The providers whose artist_albums holds only what is in the library, as getArtistDiscography reads them. */
private val LIBRARY_PROVIDERS = setOf("library", "builtin")

/**
 * The albums of an artist's "Discography" section: [discography] with each uri once, and
 * without the albums the library section above it already shows ([library]).
 *
 * Both sections sit in one list keyed by uri, so a uri in both crashes the artist page (#87).
 * Music Assistant before 2.9 answers artist_albums for a library artist with the library albums
 * merged with every provider's albums, and it gives the same answer when asked with the
 * artist's provider id, so on those servers the two sections hold the same library albums.
 * Since 2.9 the library answer holds library uris only, and a library album added from a
 * streaming provider comes back in that provider's discography under its provider uri. Such an
 * album is matched through the library album's [Album.providerUris], so it is shown once.
 */
fun discographyBeyondLibrary(library: List<Album>, discography: List<Album>): List<Album> {
    val shown = HashSet<String>()
    library.forEach { album ->
        shown += album.uri
        shown += album.providerUris
    }
    return discography.distinctBy { it.uri }.filterNot { it.uri in shown }
}

/**
 * The albums the car and TV artist pages list, each uri once: for a library artist, the albums
 * in the library, then the provider discography albums the library does not already hold; for a
 * provider artist, its artist_albums, which is already its whole catalogue.
 *
 * A library artist whose only provider is local files has its albums under the library id
 * alone: artist_albums on the filesystem mapping answers nothing, so a page that asked only the
 * discography showed no album (#86 in the car, #97 on the TV).
 *
 * When the discography fails, the library albums are returned on their own. When there are
 * none, the failure is thrown, so the caller shows an error it can retry instead of an empty
 * page. The phone's artist page shows the two parts as separate sections and loads them itself.
 */
suspend fun loadArtistAlbums(musicRepository: MusicRepository, itemId: String, provider: String): List<Album> {
    if (provider.lowercase() !in LIBRARY_PROVIDERS) {
        return musicRepository.getArtistAlbums(itemId, provider).distinctBy { it.uri }
    }
    return coroutineScope {
        val library = async { musicRepository.getArtistAlbums(itemId, provider) }
        // Caught inside the async, so a failure does not cancel the library call.
        val discography = async { runCatching { musicRepository.getArtistDiscography(itemId, provider) } }
        val inLibrary = library.await().distinctBy { it.uri }
        val loaded = discography.await()
        loaded.exceptionOrNull()?.let { failure ->
            if (failure is CancellationException || inLibrary.isEmpty()) throw failure
            Log.w(TAG, "Artist discography failed, listing the library albums: ${failure.message}")
        }
        inLibrary + discographyBeyondLibrary(inLibrary, loaded.getOrDefault(emptyList()))
    }
}
