package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import javax.inject.Inject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import net.asksakis.massdroidv2.data.musicbrainz.MusicBrainzGenreResolver
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.util.tryOrElse

private const val TAG = "MixOrchestrator"

private const val ARTIST_TRACK_CACHE_TTL_MS = 12 * 60 * 60 * 1000L
private const val MAX_TRACKS_PER_ARTIST = 40
private const val ARTIST_FETCH_CONCURRENCY = 6

/** The tracks and the genres of an artist for a mix, from the database cache first and then from Music Assistant. */
class MixArtistTracks @Inject constructor(
    private val musicRepository: MusicRepository,
    private val musicBrainzGenreResolver: MusicBrainzGenreResolver,
    private val playHistoryRepository: PlayHistoryRepository,
    private val inputs: MixInputs,
) {
    suspend fun fetchTracksByArtist(
        artistOrder: List<String>,
        cacheOnly: Boolean = false,
        concurrency: Int = ARTIST_FETCH_CONCURRENCY,
        transform: (String, List<Track>) -> List<Track>
    ): Map<String, List<Track>> = coroutineScope {
        val gate = Semaphore(concurrency)
        artistOrder
            .map { artistUri ->
                async {
                    artistUri to gate.withPermit {
                        transform(artistUri, getArtistTracksForIdentity(artistUri, cacheOnly))
                    }
                }
            }
            .awaitAll()
            .filter { it.second.isNotEmpty() }
            .toMap()
    }

    private fun sampleTracksForMix(tracks: List<Track>, seed: Long): List<Track> =
        if (tracks.size <= MAX_TRACKS_PER_ARTIST) {
            tracks
        } else {
            tracks.shuffled(kotlin.random.Random(seed)).take(MAX_TRACKS_PER_ARTIST)
        }

    private suspend fun getArtistTracksForIdentity(
        artistIdentity: String,
        cacheOnly: Boolean = false
    ): List<Track> {
        val cacheKey = MediaIdentity.artistKeyFromUri(artistIdentity) ?: artistIdentity
        playHistoryRepository.getCachedArtistTracks(cacheKey, ARTIST_TRACK_CACHE_TTL_MS)?.let { cached ->
            if (cached.isNotEmpty()) {
                val capped = sampleTracksForMix(cached, cacheKey.hashCode().toLong())
                Log.d(TAG, "Artist track cache hit: $cacheKey (${capped.size}/${cached.size} tracks)")
                return enrichTracksWithArtistGenres(capped)
            }
        }
        if (cacheOnly) return emptyList()
        for ((provider, itemId) in resolveArtistRefs(artistIdentity)) {
            // A failure: try next candidate ref.
            tryOrElse({ }) {
                val tracks = musicRepository.getArtistTracks(itemId, provider)
                if (tracks.isNotEmpty()) {
                    val capped = sampleTracksForMix(tracks, cacheKey.hashCode().toLong())
                    val enriched = enrichTracksWithArtistGenres(capped)
                    playHistoryRepository.cacheArtistTracks(cacheKey, enriched)
                    Log.d(TAG, "Artist track cache fill: $cacheKey (${enriched.size}/${tracks.size} tracks)")
                    return enriched
                }
            }
        }
        return emptyList()
    }

    private suspend fun enrichTracksWithArtistGenres(tracks: List<Track>): List<Track> {
        if (tracks.isEmpty()) return tracks
        if (tracks.all { it.genres.isNotEmpty() }) return tracks
        val artistName = trackFirstArtistName(tracks.first())
        val genres = artistGenres(artistName)
        if (genres.isEmpty()) return tracks
        return tracks.map { if (it.genres.isEmpty()) it.copy(genres = genres) else it }
    }

    private fun resolveArtistRefs(artistIdentity: String): List<Pair<String, String>> {
        val refs = linkedSetOf<Pair<String, String>>()
        val canonical = MediaIdentity.artistKeyFromUri(artistIdentity) ?: artistIdentity

        val cached = inputs.artistByUri[canonical] ?: inputs.artistByUri[artistIdentity]
        if (cached != null && cached.provider.isNotBlank() && cached.itemId.isNotBlank()) {
            refs += cached.provider to cached.itemId
        }

        // Music Assistant takes an id here, never a uri. An identity that is not a uri is a library id.
        val own = MediaUri.parse(artistIdentity)?.let { it.provider to it.itemId }
        if (own != null) refs += own else if (canonical.isNotBlank()) refs += "library" to canonical

        return refs.toList()
    }

    /**
     * Genres for an artist without going to the network: what the DB already
     * holds (written from Music Assistant during playback), then MusicBrainz
     * from cache.
     *
     * MusicBrainz is read from cache only - its 1 req/s ceiling makes it
     * unusable inline - and misses are queued for the background warm the mix
     * engine already runs, so the next build judges them properly.
     */
    suspend fun artistGenres(name: String): List<String> {
        if (name.isBlank()) return emptyList()
        val fromDb = tryOrElse({ null }) {
            playHistoryRepository.resolveLibraryArtistUri(name)
                ?.let { playHistoryRepository.getArtistGenreMap(listOf(it))[it] }
        }
        if (!fromDb.isNullOrEmpty()) return fromDb
        return tryOrElse({ emptyList() }) {
            musicBrainzGenreResolver.cachedGenres(name).orEmpty()
        }
    }
}
