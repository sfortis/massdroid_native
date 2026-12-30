package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import net.asksakis.massdroidv2.data.genre.GenreRepository
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.model.QueueItem
import net.asksakis.massdroidv2.domain.recommendation.MixPlaybackOrchestrator.MixResult
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.util.tryOrElse
import java.util.Locale

private const val TAG = "MixOrchestrator"

private const val MAX_GENRE_RADIO_ARTIST_URIS = 30
private const val GENRE_RADIO_ATTEMPT_POOL_SIZE = 20
private val GENRE_RADIO_BATCH_SIZES = listOf(12, 8, 4, 2, 1)
private const val GENRE_RADIO_EXPLORATION_COUNT = 4
private const val GENRE_RADIO_ALLOWED_DECADE_GAP = 10
private const val GENRE_RADIO_DECADE_LOOKBACK_DAYS = 720
private const val GENRE_RADIO_DISCOVERY_SEEDS = 10
private const val GENRE_RADIO_SIMILAR_RESOLVE_LIMIT = 5
private const val GENRE_RADIO_START_WAIT_TIMEOUT_MS = 8_000L
private const val GENRE_RADIO_MIN_STRICT_CANDIDATES = 4
private const val GENRE_RADIO_METADATA_ERROR_CODE = 999

// The origin label of every track the Music Assistant server radio queued for a Genre Radio.
private const val SERVER_RADIO_ORIGIN = "server radio"

private val GENRE_FAMILIES = listOf(
    setOf("folk", "indie folk", "folk rock", "americana", "acoustic",
        "singer songwriter", "country", "alt country", "neofolk"),
    setOf("indie", "indie rock", "indie pop", "alternative",
        "alternative rock", "dream pop", "shoegaze", "lo fi",
        "britpop", "post rock"),
    setOf("rock", "alternative rock", "classic rock", "hard rock",
        "garage rock", "grunge", "psychedelic rock", "progressive rock",
        "stoner rock", "southern rock", "blues rock", "glam rock",
        "noise rock", "space rock", "art rock", "soft rock", "rockabilly"),
    setOf("pop", "pop rock", "electropop", "synthpop", "synth pop",
        "indie pop", "new wave"),
    setOf("house", "deep house", "tech house", "techno", "minimal",
        "trance", "progressive trance", "dance", "drum and bass",
        "dubstep", "breakbeat", "club", "disco", "electro", "psytrance"),
    setOf("electronic", "electronica", "electropop", "synthpop",
        "synth pop", "house", "techno", "dance"),
    setOf("ambient", "downtempo", "chillout", "trip hop", "lounge",
        "new age", "idm", "electronica", "dark ambient", "drone"),
    setOf("darkwave", "dark electro", "ebm", "goth", "gothic rock",
        "gothic metal", "industrial", "industrial rock",
        "industrial metal", "post punk", "new wave"),
    setOf("hip hop", "rap", "rnb", "rhythm and blues", "soul", "funk",
        "underground hip hop"),
    setOf("metal", "heavy metal", "death metal", "black metal",
        "doom metal", "thrash metal", "progressive metal", "metalcore",
        "post metal", "sludge", "symphonic metal", "power metal",
        "speed metal", "industrial metal", "alternative metal",
        "nu metal", "folk metal", "gothic metal", "viking metal",
        "melodic death metal", "melodic metal", "deathcore",
        "grindcore", "technical death metal", "brutal death metal",
        "atmospheric black metal", "depressive black metal"),
    setOf("punk", "punk rock", "hardcore", "hardcore punk",
        "post hardcore", "pop punk", "screamo", "emo",
        "melodic hardcore"),
    setOf("jazz", "blues", "smooth jazz", "acid jazz", "jazz fusion",
        "fusion", "swing", "nu jazz", "soul", "funk"),
    setOf("classical", "soundtrack", "instrumental",
        "contemporary classical", "neoclassical", "baroque"),
    setOf("reggae", "ska", "dub"),
    setOf("world", "celtic", "latin", "mpb")
)

/** [GENRE_FAMILIES] by [genreKey], so "post-punk" finds the "post punk" entry. */
private val GENRE_FAMILY_KEYS: List<Set<String>> =
    GENRE_FAMILIES.map { family -> family.mapTo(mutableSetOf()) { genreKey(it) } }

/**
 * Genre Radio through Music Assistant's own radio, for a genre with too few tracks of the
 * listener to seed a mix. Picks the artists it starts from, waits until it plays, and removes from
 * the queue what does not belong.
 */
class ServerGenreRadio @Inject constructor(
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
    private val playHistoryRepository: PlayHistoryRepository,
    private val genreRepository: GenreRepository,
    private val inputs: MixInputs,
    private val delivery: MixQueueDelivery,
    private val artistTracks: MixArtistTracks,
) {
    /** The artists a Genre Radio may start from, and how many of them each genre map gave. */
    internal data class Candidates(val artistUris: List<String>, val strictCount: Int, val broadCount: Int)

    /** What the selected player did before the radio was asked for, to tell when the radio plays. */
    internal data class PlaybackBefore(val playing: Boolean, val trackUri: String?)

    /** The library artists of [genre]: the strict map alone when it lists enough of them. */
    internal fun candidates(genre: String): Candidates {
        // [genre] arrives from a tile, a shortcut, Insights or a car browse id,
        // any of which may spell it differently from the maps' source.
        val genreMapKey = genreKey(genre)
        val strictCandidates = filteredGenreCandidateUris(inputs.strictGenreArtists[genreMapKey])
        val broadCandidates = filteredGenreCandidateUris(inputs.genreArtists[genreMapKey])
        val baseCandidateUris = when {
            strictCandidates.size >= GENRE_RADIO_MIN_STRICT_CANDIDATES -> strictCandidates
            strictCandidates.isNotEmpty() -> (strictCandidates + broadCandidates)
                .distinctBy { uri -> MediaIdentity.artistKeyFromUri(uri) ?: uri }
            else -> broadCandidates
        }
        return Candidates(baseCandidateUris, strictCount = strictCandidates.size, broadCount = broadCandidates.size)
    }

    internal fun playbackNow() = PlaybackBefore(
        playing = playerRepository.selectedPlayer.value?.state == PlaybackState.PLAYING,
        trackUri = playerRepository.queueState.value?.currentItem?.track?.uri
    )

    /** Starts the radio from [candidates] and similar artists, and cleans the queue the server built. */
    @Suppress("ReturnCount")
    internal suspend fun play(
        queueId: String,
        genre: String,
        candidates: Candidates,
        before: PlaybackBefore
    ): MixResult {
        val focusDecade = loadGenreRadioFocusDecade(genre, candidates.artistUris)
        val rankedUris = rankGenreRadioArtistUris(candidates.artistUris, focusDecade)
        val libraryUris = prioritizeDecadeCoherentUris(rankedUris, focusDecade)
            .take(MAX_GENRE_RADIO_ARTIST_URIS)
        if (libraryUris.isEmpty()) return MixResult.NoMatchingArtists

        val discoveryUris = resolveDiscoverySeeds(libraryUris, genre)
        val allSeeds = (libraryUris + discoveryUris).distinct()

        Log.d(
            TAG,
            "playGenreRadio: genre='$genre', strict=${candidates.strictCount}, " +
                "broad=${candidates.broadCount}, decadeFocus=$focusDecade, " +
                "library=${libraryUris.size}, discovery=${discoveryUris.size}"
        )
        allSeeds.forEachIndexed { i, uri ->
            val key = MediaIdentity.artistKeyFromUri(uri)
            val name = inputs.artistByUri[key]?.name ?: inputs.artistByUri[uri]?.name ?: uri
            val bll = inputs.bllArtistScoreMap[key ?: uri]?.let { String.format(Locale.US, "%.2f", it) } ?: "-"
            val decade = inputs.artistDominantDecades[key ?: uri]?.toString() ?: "-"
            val tag = if (uri in discoveryUris) " [DISCOVERY]" else ""
            Log.d(TAG, "  seed #${i + 1}: $name (bll=$bll, decade=$decade)$tag $uri")
        }
        val requestAccepted = startGenreRadioWithFallback(queueId, genre, allSeeds)
        if (!requestAccepted) {
            Log.w(TAG, "playGenreRadio: all seed attempts failed for genre='$genre'")
            return MixResult.Failed("Failed to start $genre radio")
        }
        val started = waitForGenreRadioStart(before.playing, before.trackUri)
        if (!started) {
            Log.w(TAG, "playGenreRadio: start confirmation timeout for genre='$genre'")
            return MixResult.StartTimeout
        }
        sanitizeGenreRadioQueue(queueId, genre)
        delivery.logQueueContents(queueId, "genreRadio[$genre]", awaitQueueItems = true) { SERVER_RADIO_ORIGIN }
        return MixResult.Started
    }

    private fun filteredGenreCandidateUris(uris: List<String>?): List<String> {
        return uris
            .orEmpty()
            .distinctBy { uri -> MediaIdentity.artistKeyFromUri(uri) ?: uri }
            .filterNot { uri ->
                val key = MediaIdentity.artistKeyFromUri(uri)
                key != null && key in inputs.artistExclusions.uris
            }
    }

    /**
     * Artists outside the library that belong to [genre], to widen a Genre Radio.
     *
     * Was: Last.fm similar NAMES -> genre-validate each name against Last.fm ->
     * `music/search` each survivor back into a playable uri. Three name-keyed
     * stages, each able to land on the wrong act.
     *
     * Now: `similar_artists` returns playable MA items, so the only remaining
     * question is whether each one is really in this genre, answered from what
     * we know locally (MA genres in the DB, then MusicBrainz). Artists we cannot
     * describe are left out here on purpose: this is the DISCOVERY widener, so
     * an unverified guess is exactly what it should not add.
     */
    private suspend fun resolveDiscoverySeeds(libraryUris: List<String>, genre: String): List<String> {
        val refs = libraryUris
            .filter { it.startsWith(LIBRARY_ARTIST_PREFIX) }
            .take(GENRE_RADIO_SIMILAR_RESOLVE_LIMIT)
            .mapNotNull { uri -> MediaUri.parse(uri)?.itemId }
        if (refs.isEmpty()) return emptyList()

        val known = libraryUris.mapNotNullTo(mutableSetOf()) { MediaIdentity.artistKeyFromUri(it) ?: it }
        val candidates = coroutineScope {
            refs.map { itemId ->
                async {
                    tryOrElse({ emptyList() }) {
                        musicRepository.getSimilarArtists(itemId, "library", SMART_MIX_SIMILARS_PER_SEED)
                    }
                }
            }.awaitAll()
        }.flatten().filter { artist ->
            artist.uri.isNotBlank() && (MediaIdentity.artistKeyFromUri(artist.uri) ?: artist.uri) !in known
        }.distinctBy { MediaIdentity.artistKeyFromUri(it.uri) ?: it.uri }
        if (candidates.isEmpty()) return emptyList()

        // Provider genres of similar artists against the requested name: by key.
        val targetKey = genreKey(genre)
        val discoveryUris = mutableListOf<String>()
        for (artist in candidates) {
            if (discoveryUris.size >= GENRE_RADIO_DISCOVERY_SEEDS) break
            val genres = artist.genres.ifEmpty { artistTracks.artistGenres(artist.name) }
            if (genres.any { genreKey(it) == targetKey }) {
                discoveryUris += artist.uri
            }
        }
        Log.d(
            TAG,
            "resolveDiscoverySeeds: ${discoveryUris.size} of ${candidates.size} candidates are '$genre'"
        )
        return discoveryUris
    }

    private suspend fun startGenreRadioWithFallback(
        queueId: String,
        genre: String,
        rankedUris: List<String>
    ): Boolean {
        val seedPool = rankedUris.take(GENRE_RADIO_ATTEMPT_POOL_SIZE)
        if (seedPool.isEmpty()) return false

        return delivery.withGeneratedQueueMode(
            queueId,
            PlayerRepository.QueueFilterMode.RADIO_SMART,
            accepted = { started -> started }
        ) {
            attemptGenreRadioBatches(queueId, genre, seedPool)
        }
    }

    private suspend fun attemptGenreRadioBatches(queueId: String, genre: String, seedPool: List<String>): Boolean {
        for (batchSize in GENRE_RADIO_BATCH_SIZES) {
            val batches = seedPool.chunked(batchSize)
            for ((index, batch) in batches.withIndex()) {
                try {
                    Log.d(
                        TAG,
                        "startGenreRadio attempt: genre='$genre', batchSize=${batch.size}, " +
                            "batch=${index + 1}/${batches.size}, seeds=${batch.joinToString()}"
                    )
                    musicRepository.playMedia(
                        queueId = queueId,
                        uris = batch,
                        radioMode = true,
                        awaitResponse = true,
                        timeoutMs = 90_000
                    )
                    return true
                } catch (e: MaApiException) {
                    if (!isRetryableGenreRadioMetadataError(e)) throw e
                    Log.w(
                        TAG,
                        "startGenreRadio attempt failed: genre='$genre', batchSize=${batch.size}, " +
                            "seeds=${batch.joinToString()} error=${e.message}"
                    )
                }
            }
        }
        return false
    }

    private fun isRetryableGenreRadioMetadataError(error: MaApiException): Boolean {
        val msg = error.message?.lowercase().orEmpty()
        return error.code == GENRE_RADIO_METADATA_ERROR_CODE && "year 0 is out of range" in msg
    }

    private suspend fun loadGenreRadioFocusDecade(
        genre: String,
        candidateUris: List<String>
    ): Int? {
        val topForGenre = tryOrElse({ emptyList() }) {
            genreRepository.decadesForGenre(
                genre = genre,
                days = GENRE_RADIO_DECADE_LOOKBACK_DAYS,
                limit = 2
            )
        }
        if (topForGenre.isNotEmpty()) return topForGenre.first().decade

        val weighted = candidateUris.mapNotNull { uri ->
            val key = MediaIdentity.artistKeyFromUri(uri) ?: return@mapNotNull null
            val decade = inputs.artistDominantDecades[key] ?: return@mapNotNull null
            val weight = ((inputs.bllArtistScoreMap[key] ?: 0.0) + (inputs.smartArtistScoreMap[key] ?: 0.0) * 0.5 + 1.0)
                .coerceAtLeast(0.1)
            decade to weight
        }
        if (weighted.isEmpty()) return null
        return weighted
            .groupBy({ it.first }, { it.second })
            .maxByOrNull { (_, weights) -> weights.sum() }
            ?.key
    }

    private fun rankGenreRadioArtistUris(candidateUris: List<String>, focusDecade: Int?): List<String> {
        val unique = candidateUris.distinctBy { uri -> MediaIdentity.artistKeyFromUri(uri) ?: uri }
        if (unique.isEmpty()) return emptyList()
        val ranked = unique.shuffled().sortedByDescending { uri ->
            val key = MediaIdentity.artistKeyFromUri(uri) ?: uri
            val bll = inputs.bllArtistScoreMap[key] ?: 0.0
            val smart = inputs.smartArtistScoreMap[key] ?: 0.0
            val base = bll + (smart * 0.5)
            base + decadeAdjustment(uri, focusDecade)
        }
        val explorationCount = minOf(GENRE_RADIO_EXPLORATION_COUNT, ranked.size / 4)
        val exploitCount = (MAX_GENRE_RADIO_ARTIST_URIS - explorationCount).coerceAtLeast(1)
        val exploit = ranked.take(exploitCount)
        val tail = ranked.drop(exploitCount)
        val explorePool = if (focusDecade == null) {
            tail
        } else {
            tail.filterNot { isFarDecade(it, focusDecade) }
        }
        val explore = (if (explorePool.isNotEmpty()) explorePool else tail)
            .shuffled()
            .take(explorationCount)
        val orderedTail = tail.filterNot { it in explore }
        return (exploit + explore + orderedTail).distinctBy { uri -> MediaIdentity.artistKeyFromUri(uri) ?: uri }
    }

    private fun prioritizeDecadeCoherentUris(rankedUris: List<String>, focusDecade: Int?): List<String> {
        if (focusDecade == null) return rankedUris
        val preferred = rankedUris.filter { uri ->
            val key = MediaIdentity.artistKeyFromUri(uri) ?: return@filter true
            val decade = inputs.artistDominantDecades[key] ?: return@filter true
            abs(decade - focusDecade) <= GENRE_RADIO_ALLOWED_DECADE_GAP
        }
        val fallback = rankedUris.filterNot { it in preferred }
        return preferred + fallback
    }

    private fun decadeAdjustment(uri: String, focusDecade: Int?): Double {
        if (focusDecade == null) return 0.0
        val key = MediaIdentity.artistKeyFromUri(uri) ?: return 0.0
        val decade = inputs.artistDominantDecades[key] ?: return 0.0
        val gap = abs(decade - focusDecade)
        return when {
            gap == 0 -> 1.0
            gap <= GENRE_RADIO_ALLOWED_DECADE_GAP -> 0.35
            gap >= 20 -> -1.0
            else -> -0.25
        }
    }

    private fun isFarDecade(uri: String, focusDecade: Int): Boolean {
        val key = MediaIdentity.artistKeyFromUri(uri) ?: return false
        val decade = inputs.artistDominantDecades[key] ?: return false
        return abs(decade - focusDecade) > GENRE_RADIO_ALLOWED_DECADE_GAP
    }

    private suspend fun waitForGenreRadioStart(
        wasPlayingBefore: Boolean,
        baselineTrackUri: String?
    ): Boolean {
        val started = withTimeoutOrNull(GENRE_RADIO_START_WAIT_TIMEOUT_MS) {
            while (true) {
                val player = playerRepository.selectedPlayer.value
                val isPlayingNow = player?.state == PlaybackState.PLAYING
                val currentTrackUri = playerRepository.queueState.value?.currentItem?.track?.uri
                    ?: player?.currentMedia?.uri
                val playbackStarted = !wasPlayingBefore && isPlayingNow
                val trackChanged = !baselineTrackUri.isNullOrBlank() &&
                    !currentTrackUri.isNullOrBlank() &&
                    currentTrackUri != baselineTrackUri
                val gainedTrackContext = wasPlayingBefore &&
                    baselineTrackUri.isNullOrBlank() &&
                    !currentTrackUri.isNullOrBlank()

                if (playbackStarted || trackChanged || gainedTrackContext) {
                    return@withTimeoutOrNull true
                }
                delay(120)
            }
        }
        return started == true
    }

    private suspend fun sanitizeGenreRadioQueue(queueId: String, genre: String) {
        tryOrElse({ e -> Log.w(TAG, "sanitizeGenreRadioQueue failed: ${e.message}") }) {
            val items = musicRepository.getQueueItems(queueId)
            if (items.size < 2) return

            val artistGenreMap = resolveQueueArtistGenres(items)
            val removals = genreRadioRemovals(
                items = items,
                isBlocked = { isArtistExcluded(it, inputs.artistExclusions.uris, inputs.artistExclusions.blocked) },
                // The server radio knows nothing of the listener's skips and dislikes.
                isExcluded = {
                    isExcludedFromMixes(
                        it.uri, trackFirstArtistName(it), it.name, inputs.excludedTrackUris, inputs.excludedTrackKeys
                    )
                },
                isOffGenre = { track ->
                    val artistGenres = artistGenreMap[trackFirstArtistName(track).lowercase()]
                    !artistGenres.isNullOrEmpty() && artistGenres.none { isGenreRelated(it, genre) }
                }
            )
            if (removals.isEmpty()) return

            removals.forEach { removal -> musicRepository.deleteQueueItem(queueId, removal.item.queueItemId) }
            Log.d(
                TAG,
                "sanitizeGenreRadioQueue[$genre]: removed ${removals.size} items, by reason " +
                    removals.groupingBy { it.reason }.eachCount()
            )
        }
    }

    private suspend fun resolveQueueArtistGenres(
        items: List<QueueItem>
    ): Map<String, List<String>> {
        val artistNames = items.mapNotNull { item ->
            item.track?.let(::trackFirstArtistName)?.takeIf { it.isNotEmpty() }
        }.distinct()
        if (artistNames.isEmpty()) return emptyMap()

        val trackGenresByArtist = mutableMapOf<String, List<String>>()
        for (item in items) {
            val track = item.track ?: continue
            val name = trackFirstArtistName(track).takeIf { it.isNotEmpty() } ?: continue
            val genres = track.genres
            if (genres.isNotEmpty() && name.lowercase() !in trackGenresByArtist) {
                trackGenresByArtist[name.lowercase()] = genres
            }
        }

        val needsLookup = artistNames.filter { it.lowercase() !in trackGenresByArtist }
        val resolved = if (needsLookup.isNotEmpty()) {
            coroutineScope {
                needsLookup.map { name ->
                    async {
                        name.lowercase() to artistTracks.artistGenres(name)
                    }
                }.associate { it.await() }
            }
        } else {
            emptyMap()
        }

        val allResolved = trackGenresByArtist + resolved
        for ((nameLower, genres) in allResolved) {
            if (genres.isNotEmpty()) {
                val originalName = artistNames.firstOrNull { it.lowercase() == nameLower }
                    ?: continue
                tryOrElse({ }) {
                    playHistoryRepository.enrichArtistGenres(originalName, genres)
                }
            }
        }
        return allResolved
    }

    private fun isGenreRelated(artistGenre: String, targetGenre: String): Boolean {
        val artistKey = genreKey(artistGenre)
        val targetKey = genreKey(targetGenre)
        if (artistKey == targetKey) return true
        if (artistGenre.contains(targetGenre) || targetGenre.contains(artistGenre)) return true
        val artistFamilies = GENRE_FAMILY_KEYS.filter { artistKey in it }
        val targetFamilies = GENRE_FAMILY_KEYS.filter { targetKey in it }
        return artistFamilies.any { it in targetFamilies }
    }
}
