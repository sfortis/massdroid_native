package net.asksakis.massdroidv2.domain.recommendation.ai

import net.asksakis.massdroidv2.domain.recommendation.genreNamesMatching
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository

/**
 * Keeps what is by an artist of [genre], for one lookup. The genres are those this phone knows of
 * each artist. The server's own genre filter is not used: it only knows the genres the music
 * provider or the file tags give, and found no track for "Jazz" in a library streamed from Deezer.
 *
 * "jazz" also keeps "nu jazz", as the genre search of the library does ([genreNamesMatching]).
 */
internal class AiMixGenreFilter(private val genre: String, private val playHistoryRepository: PlayHistoryRepository) {
    private val artistsByGenre = HashMap<String, MutableSet<String>>()

    suspend fun <T> keep(rows: List<T>, artistOf: (T) -> String): List<T> {
        val genres = playHistoryRepository.getArtistGenreMapByName(rows.map(artistOf).distinct())
        genres.forEach { (artist, names) -> names.forEach { artistsByGenre.getOrPut(it) { HashSet() } += artist } }
        val matching = genreNamesMatching(genre, artistsByGenre.keys).toSet()
        return rows.filter { row -> genres[artistOf(row)].orEmpty().any { it in matching } }
    }

    /** Told to the model when nothing was kept, so that it can ask again with a name that is in use. */
    fun namesInUse(): String {
        val names = artistsByGenre.entries.sortedWith(compareByDescending<Map.Entry<String, Set<String>>> { it.value.size }.thenBy { it.key })
        return if (names.isEmpty()) "" else names.take(MAX_NAMES).joinToString(", ", prefix = " Genres in use there: ", postfix = ".") { promptName(it.key) }
    }

    private companion object {
        const val MAX_NAMES = 40
    }
}
