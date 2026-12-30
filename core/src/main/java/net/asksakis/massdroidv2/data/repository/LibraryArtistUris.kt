package net.asksakis.massdroidv2.data.repository

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository

/**
 * The library uri of an artist by name. Music Assistant names the artist of a queue item by the
 * uri of its provider, and the history and the blocked artists know them by their library uri.
 */
internal class LibraryArtistUris(
    private val scope: CoroutineScope,
    private val playHistoryRepository: PlayHistoryRepository,
) {
    private val byName = ConcurrentHashMap<String, String>()

    /** Reads every known name at once. */
    suspend fun fill() {
        byName.putAll(playHistoryRepository.getLibraryArtistUriMap())
    }

    fun clear() = byName.clear()

    /** The library uri of [name], or [fallback] until it is known; a miss is looked up for the next time. */
    fun resolve(name: String, fallback: String): String {
        byName[name]?.let { return it }
        scope.launch {
            val resolved = playHistoryRepository.resolveLibraryArtistUri(name)
            if (resolved != null) byName[name] = resolved
        }
        return fallback
    }
}
