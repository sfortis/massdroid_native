package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import java.time.LocalTime
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.data.genre.GenreRepository
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.ArtistScore
import net.asksakis.massdroidv2.domain.repository.GenreScore
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.util.tryOrElse

private const val TAG = "MixOrchestrator"

private const val SMART_MIX_DAYPART_LOOKBACK_DAYS = 180
private const val SMART_MIX_RECENT_LOOKBACK_DAYS = 14
private const val DISCOVERY_ADJACENT_THRESHOLD = 0.34

// Weights of the recent plays and of the learned preference in the base score of an artist's track.
private const val RECENT_ARTIST_WEIGHT = 0.75
private const val SMART_ARTIST_WEIGHT = 0.5
private const val FALLBACK_GENRE_BREADTH = 6
private const val DISCOVERY_EXPANSION_THRESHOLD = 0.66
private const val MIX_MAX_TRACKS_PER_ARTIST = 2
private const val DAYPART_GENRE_BOOST_WEIGHT = 2.0
internal const val SMART_MIX_MIN_TRACKS = 8
private const val SMART_MIX_EXPANSION = 12
private const val SMART_MIX_EXPANSION_SEED_LIMIT = 5
internal const val SMART_MIX_SIMILARS_PER_SEED = 20
internal const val LIBRARY_ARTIST_PREFIX = "library://artist/"
private const val RECENT_ARTIST_APPEARANCE_PENALTY = 1.0
private const val SMART_MIX_FAVORITES_QUERY_LIMIT = 500
private const val PREFETCH_CONCURRENCY = 2

internal data class SmartMixResult(
    val tracks: List<Track>,
    val genre: String?,
    /**
     * Genres of the seed cluster this mix anchored on, carried out of the build so
     * the rotation slot is consumed only once Music Assistant has accepted the
     * queue. Empty for the genre engine, which rotates on [genre] instead.
     */
    val clusterGenres: Set<String> = emptySet(),
    /** Where each track came from, by uri; empty for the genre engine. */
    val origins: Map<String, String> = emptyMap()
)

/**
 * The genre engine: a Smart Mix from the listener's top artists of one genre. It builds the mix
 * when the seed-track engine gives too few tracks.
 */
@Singleton
class GenreMixBuilder @Inject constructor(
    private val musicRepository: MusicRepository,
    private val playHistoryRepository: PlayHistoryRepository,
    private val mixEngine: MixEngine,
    private val genreRepository: GenreRepository,
    private val inputs: MixInputs,
    private val cooldowns: MixCooldowns,
    private val artistTracks: MixArtistTracks,
) {
    private val contentLoader = DiscoverContentLoader(musicRepository, genreRepository)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var expansionPrefetchJob: Job? = null

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    internal suspend fun buildGenreSmartMixTracks(): SmartMixResult {
        val mixSeed = System.currentTimeMillis()
        val random = kotlin.random.Random(mixSeed)
        val recentMixTrackUris = cooldowns.trackUris
        val mixExcludedTrackUris = inputs.excludedTrackUris + recentMixTrackUris
        val recentArtistWindows = cooldowns.artistWindows
        val rawArtistScores = tryOrElse({ emptyList() }) {
            playHistoryRepository.getScoredArtists(days = 120, limit = 40)
        }
        fun cooldownPenalty(uri: String, name: String?): Double {
            val keys = artistCooldownLookupKeys(null, uri, name) + uri
            return recentArtistPenalty(recentArtistCount(keys, recentArtistWindows), RECENT_ARTIST_APPEARANCE_PENALTY)
        }
        val artistScores = if (recentArtistWindows.isEmpty()) {
            rawArtistScores
        } else {
            rawArtistScores.map { score ->
                val penalty = cooldownPenalty(score.artistUri, score.artistName)
                if (penalty == 0.0) score else score.copy(score = score.score - penalty)
            }
        }
        val bllForMix: Map<String, Double> = if (recentArtistWindows.isEmpty()) {
            inputs.bllArtistScoreMap
        } else {
            // The BLL map holds no names, so they come from the same getScoredArtists rows,
            // and both scores that MixEngine receives get the same penalty.
            inputs.bllArtistScoreMap.mapValues { (uri, score) -> score - cooldownPenalty(uri, inputs.bllArtistNames[uri]) }
        }
        val genreScores = tryOrElse({ emptyList() }) {
            genreRepository.scoredGenres(days = 120, limit = 10)
        }
        val recentArtistScores = tryOrElse({ emptyList() }) {
            playHistoryRepository.getScoredArtists(days = SMART_MIX_RECENT_LOOKBACK_DAYS, limit = 24)
        }
        val recentGenreScores = tryOrElse({ emptyList() }) {
            genreRepository.scoredGenres(days = SMART_MIX_RECENT_LOOKBACK_DAYS, limit = 8)
        }
        if (artistScores.isEmpty() && genreScores.isEmpty()) return SmartMixResult(emptyList(), null)
        val genreAdjacencyMap = tryOrElse({ emptyMap() }) {
            genreRepository.adjacencyMap()
        }
        val artistScoreMap = artistScores.toScoreMap()
        val recentArtistScoreMap = recentArtistScores.toScoreMap()
        val daypartAffinity = tryOrElse({ emptyMap() }) {
            playHistoryRepository.getArtistDaypartAffinity(
                targetHour = LocalTime.now().hour,
                days = SMART_MIX_DAYPART_LOOKBACK_DAYS
            )
        }
        val favoriteArtistUris = contentLoader.loadFavoriteArtistKeys(SMART_MIX_FAVORITES_QUERY_LIMIT)
        val favoriteAlbumUris = contentLoader.loadFavoriteAlbumKeys(SMART_MIX_FAVORITES_QUERY_LIMIT)

        val mixGenreArtists = inputs.genreArtists.mapValues { (_, uris) ->
            uris.mapNotNull { MediaIdentity.artistKeyFromUri(it) }.distinct()
        }
        val blendedGenreScores = blendGenreScores(
            longTerm = genreScores,
            recent = recentGenreScores
        )

        val genreDaypartBoost = mutableMapOf<String, Double>()
        for ((genre, artistKeys) in mixGenreArtists) {
            val affinities = artistKeys.mapNotNull { daypartAffinity[it] }
            if (affinities.isNotEmpty()) {
                genreDaypartBoost[genre] = affinities.average()
            }
        }

        // genreDaypartBoost is keyed like the context maps (genreKey); the scores
        // keep their stored spelling, which is what the user is shown.
        val timeAwareGenreScores = blendedGenreScores.map { gs ->
            val genre = normalizeGenre(gs.genre)
            val dayBoost = genreDaypartBoost[genreKey(genre)] ?: 0.0
            GenreScore(genre, gs.score + dayBoost * DAYPART_GENRE_BOOST_WEIGHT)
        }.sortedByDescending { it.score }

        // The cool-down window is persisted, so it can hold a spelling from
        // before the schema 21 merge: compare by key.
        val recentlyPickedGenres = cooldowns.genres.mapTo(mutableSetOf()) { genreKey(it) }
        val genrePool = timeAwareGenreScores
            .filter { genreKey(it.genre) !in recentlyPickedGenres }
            .ifEmpty { timeAwareGenreScores }
        val triedGenres = mutableSetOf<String>()
        for (candidate in genrePool.take(5)) {
            val pickedGenre = if (triedGenres.isEmpty()) {
                weightedRandomGenre(
                    genrePool.filter { it.genre !in triedGenres },
                    random
                ) ?: continue
            } else {
                candidate.genre.takeIf { it !in triedGenres } ?: continue
            }
            triedGenres.add(pickedGenre)

            val adjacentGenres = if (inputs.smartMixDiscovery < DISCOVERY_ADJACENT_THRESHOLD) {
                emptySet()
            } else {
                genreAdjacencyMap[pickedGenre]?.map { normalizeGenre(it) }?.toSet() ?: emptySet()
            }
            val result = buildTracksForGenre(
                pickedGenre = pickedGenre,
                artistScores = artistScores,
                artistScoreMap = artistScoreMap,
                recentArtistScoreMap = recentArtistScoreMap,
                daypartAffinity = daypartAffinity,
                mixGenreArtists = mixGenreArtists,
                timeAwareGenreScores = timeAwareGenreScores,
                favoriteArtistUris = favoriteArtistUris,
                favoriteAlbumUris = favoriteAlbumUris,
                mixSeed = mixSeed,
                adjacentGenres = adjacentGenres,
                excludedTrackUrisForMix = mixExcludedTrackUris,
                bllForMix = bllForMix
            )
            if (result.size >= SMART_MIX_MIN_TRACKS) {
                Log.d(TAG, "Smart mix: picked genre '$pickedGenre' -> ${result.size} tracks")
                return SmartMixResult(result, pickedGenre)
            }
            Log.d(TAG, "Smart mix: genre '$pickedGenre' only had ${result.size} tracks, trying next")
        }

        Log.d(TAG, "Smart mix: single-genre fallback exhausted, using multi-genre mix")
        val smartMixMode = MixMode(
            artistScores = artistScores,
            genreScores = blendedGenreScores,
            genreArtists = mixGenreArtists,
            recentArtistScoreMap = recentArtistScoreMap,
            daypartAffinityByArtist = daypartAffinity
        )
        val artistOrder = mixEngine.buildArtistOrder(
            mode = smartMixMode,
            bllArtistScoreMap = bllForMix,
            smartArtistScoreMap = inputs.smartArtistScoreMap,
            favoriteArtistUris = favoriteArtistUris,
            excludedArtistUris = inputs.artistExclusions.uris,
            randomSeed = mixSeed,
            discovery = inputs.smartMixDiscovery
        )
        if (artistOrder.isEmpty()) return SmartMixResult(emptyList(), null)

        val acceptedGenres = fallbackAcceptedGenres(blendedGenreScores, genreAdjacencyMap)
        val tracksByArtist = artistTracks.fetchTracksByArtist(artistOrder) { _, rawTracks ->
            rawTracks.filter { track ->
                track.genres.isEmpty() || track.genres.any { genreKey(it) in acceptedGenres }
            }
        }
        if (tracksByArtist.isEmpty()) return SmartMixResult(emptyList(), null)

        return SmartMixResult(
            mixEngine.buildTracks(
                mode = smartMixMode,
                artistOrder = artistOrder,
                tracksByArtist = tracksByArtist,
                excludedArtistUris = inputs.artistExclusions.uris,
                excludedTrackUris = mixExcludedTrackUris,
                excludedTrackKeys = inputs.excludedTrackKeys,
                blockedArtists = inputs.artistExclusions.blocked,
                favoriteArtistUris = favoriteArtistUris,
                favoriteAlbumUris = favoriteAlbumUris,
                artistBaseScore = { trackArtistBaseScore(it, artistScoreMap, bllForMix, recentArtistScoreMap, daypartAffinity) },
                target = inputs.smartMixTrackTarget(),
                randomSeed = mixSeed + 17L,
                variety = inputs.smartMixVariety
            ),
            null
        )
    }

    /**
     * The genres a fallback track may carry, as [genreKey]s. The adjacency map is
     * looked up by stored name, and the result is keyed because it is compared
     * with the server's track genres, which spell them their own way.
     */
    private fun fallbackAcceptedGenres(
        blendedGenreScores: List<GenreScore>,
        genreAdjacencyMap: Map<String, Set<String>>
    ): Set<String> {
        val top = blendedGenreScores.asSequence()
            .map { normalizeGenre(it.genre) }
            .take(FALLBACK_GENRE_BREADTH)
            .toSet()
        val accepted = if (inputs.smartMixDiscovery < DISCOVERY_ADJACENT_THRESHOLD) {
            top
        } else {
            top + top.flatMap { genreAdjacencyMap[it].orEmpty() }
        }
        return accepted.mapTo(mutableSetOf()) { genreKey(it) }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "LongParameterList")
    private suspend fun buildTracksForGenre(
        pickedGenre: String,
        artistScores: List<ArtistScore>,
        artistScoreMap: Map<String, Double>,
        recentArtistScoreMap: Map<String, Double>,
        daypartAffinity: Map<String, Double>,
        mixGenreArtists: Map<String, List<String>>,
        timeAwareGenreScores: List<GenreScore>,
        favoriteArtistUris: Set<String>,
        favoriteAlbumUris: Set<String>,
        mixSeed: Long,
        adjacentGenres: Set<String> = emptySet(),
        excludedTrackUrisForMix: Set<String> = inputs.excludedTrackUris,
        bllForMix: Map<String, Double> = inputs.bllArtistScoreMap
    ): List<Track> {
        // pickedGenre and adjacentGenres are stored names; the context maps and
        // the server's track genres are compared by genreKey.
        val pickedKey = genreKey(pickedGenre)
        val adjacentKeys = adjacentGenres.mapTo(mutableSetOf()) { genreKey(it) }
        val exactArtists = mixGenreArtists[pickedKey] ?: emptyList()
        val adjacentArtists = adjacentKeys.flatMap { mixGenreArtists[it] ?: emptyList() }
        val genreArtistKeys = (exactArtists + adjacentArtists).distinct().toSet()
        val filteredGenreArtists = mapOf(pickedKey to genreArtistKeys.toList())
        val filteredGenreScores = timeAwareGenreScores.filter {
            val g = genreKey(it.genre)
            g == pickedKey || g in adjacentKeys
        }
        val filteredArtistScores = artistScores.filter { it.artistUri in genreArtistKeys }

        val smartMixMode = MixMode(
            artistScores = filteredArtistScores,
            genreScores = filteredGenreScores,
            genreArtists = filteredGenreArtists,
            recentArtistScoreMap = recentArtistScoreMap,
            daypartAffinityByArtist = daypartAffinity
        )
        val genreFavorites = favoriteArtistUris.filter { it in genreArtistKeys }
        val artistOrder = mixEngine.buildArtistOrder(
            mode = smartMixMode,
            bllArtistScoreMap = bllForMix,
            smartArtistScoreMap = inputs.smartArtistScoreMap,
            favoriteArtistUris = genreFavorites.toSet(),
            excludedArtistUris = inputs.artistExclusions.uris,
            randomSeed = mixSeed,
            discovery = inputs.smartMixDiscovery
        )
        if (artistOrder.isEmpty()) return emptyList()

        val genreMatchSet = adjacentKeys + pickedKey
        val exactArtistKeys = exactArtists.toSet()
        val trackFilter = { artistUri: String, rawTracks: List<Track> ->
            val key = MediaIdentity.artistKeyFromUri(artistUri) ?: artistUri
            val isExact = key in exactArtistKeys
            rawTracks.filter { track ->
                if (track.genres.isEmpty()) {
                    isExact
                } else {
                    track.genres.any { genreKey(it) in genreMatchSet }
                }
            }
        }

        val target = inputs.smartMixTrackTarget()
        val baseTracksByArtist = artistTracks.fetchTracksByArtist(artistOrder, transform = trackFilter)
        val estimatedYield = baseTracksByArtist.values.sumOf { minOf(it.size, MIX_MAX_TRACKS_PER_ARTIST) }
        val needExpansion = estimatedYield < target || inputs.smartMixDiscovery >= DISCOVERY_EXPANSION_THRESHOLD
        Log.d(
            TAG,
            "Genre '$pickedGenre': order=${artistOrder.size}, base=${baseTracksByArtist.size} artists " +
                "(${baseTracksByArtist.values.sumOf { it.size }} tracks), est=$estimatedYield/$target, needExp=$needExpansion"
        )

        val expandedArtistOrder: List<String>
        val tracksByArtist: Map<String, List<Track>>
        if (needExpansion) {
            val expansionArtists = resolveExpansionArtists(
                seedArtistUris = artistOrder,
                excludedArtistUris = inputs.artistExclusions.uris
            )
            val seenKeys = artistOrder
                .mapNotNull { MediaIdentity.artistKeyFromUri(it) ?: it.takeIf { it.isNotBlank() } }
                .toMutableSet()
            val newcomers = expansionArtists.filter { uri ->
                val key = MediaIdentity.artistKeyFromUri(uri) ?: uri
                seenKeys.add(key)
            }
            if (newcomers.isEmpty()) {
                expandedArtistOrder = artistOrder
                tracksByArtist = baseTracksByArtist
            } else {
                val anchorSlots = 2.coerceAtMost(artistOrder.size)
                expandedArtistOrder =
                    artistOrder.take(anchorSlots) + newcomers + artistOrder.drop(anchorSlots)
                tracksByArtist = baseTracksByArtist +
                    artistTracks.fetchTracksByArtist(newcomers, cacheOnly = true, transform = trackFilter)
            }
            Log.d(
                TAG,
                "Genre '$pickedGenre': expansion resolved=${expansionArtists.size}, new=${newcomers.size}, " +
                    "total=${tracksByArtist.size} artists (${tracksByArtist.values.sumOf { it.size }} tracks)"
            )
        } else {
            expandedArtistOrder = artistOrder
            tracksByArtist = baseTracksByArtist
        }

        if (inputs.smartMixDiscovery >= DISCOVERY_EXPANSION_THRESHOLD) {
            scheduleExpansionPrefetch(artistOrder, inputs.artistExclusions.uris)
        }

        if (tracksByArtist.isEmpty()) return emptyList()

        return mixEngine.buildTracks(
            mode = smartMixMode,
            artistOrder = expandedArtistOrder,
            tracksByArtist = tracksByArtist,
            excludedArtistUris = inputs.artistExclusions.uris,
            excludedTrackUris = excludedTrackUrisForMix,
            excludedTrackKeys = inputs.excludedTrackKeys,
            blockedArtists = inputs.artistExclusions.blocked,
            favoriteArtistUris = genreFavorites.toSet(),
            favoriteAlbumUris = favoriteAlbumUris,
            artistBaseScore = { trackArtistBaseScore(it, artistScoreMap, bllForMix, recentArtistScoreMap, daypartAffinity) },
            target = target,
            randomSeed = mixSeed + 17L,
            adjacentGenres = adjacentGenres,
            variety = inputs.smartMixVariety
        )
    }

    /** What a track starts with for its artist, before its own genres, favorites and the jitter. */
    private fun trackArtistBaseScore(
        uri: String,
        artistScores: Map<String, Double>,
        bllScores: Map<String, Double>,
        recentScores: Map<String, Double>,
        daypartAffinity: Map<String, Double>
    ): Double {
        val key = MediaIdentity.artistKeyFromUri(uri) ?: uri
        return (artistScores[key] ?: bllScores[key] ?: 0.0) +
            (recentScores[key] ?: 0.0) * RECENT_ARTIST_WEIGHT +
            (inputs.smartArtistScoreMap[key] ?: 0.0) * SMART_ARTIST_WEIGHT +
            daypartTrackBias(daypartAffinity[key])
    }

    private fun weightedRandomGenre(scores: List<GenreScore>, random: kotlin.random.Random): String? {
        if (scores.isEmpty()) return null
        val total = scores.sumOf { maxOf(it.score, 0.0) }
        if (total <= 0.0) return normalizeGenre(scores.first().genre)
        var pick = random.nextDouble(total)
        for (s in scores) {
            pick -= maxOf(s.score, 0.0)
            if (pick <= 0.0) return normalizeGenre(s.genre)
        }
        return normalizeGenre(scores.last().genre)
    }

    private fun blendGenreScores(
        longTerm: List<GenreScore>,
        recent: List<GenreScore>
    ): List<GenreScore> {
        if (recent.isEmpty()) return longTerm
        val merged = mutableMapOf<String, Double>()
        for (score in longTerm) {
            merged[normalizeGenre(score.genre)] = (merged[normalizeGenre(score.genre)] ?: 0.0) + score.score
        }
        for (score in recent) {
            val genre = normalizeGenre(score.genre)
            merged[genre] = (merged[genre] ?: 0.0) + score.score * 0.9
        }
        return merged.entries
            .sortedByDescending { it.value }
            .map { GenreScore(it.key, it.value) }
    }

    private fun daypartTrackBias(affinity: Double?): Double {
        if (affinity == null) return 0.0
        return ((affinity - 0.35) * 0.95).coerceIn(-0.25, 0.50)
    }

    /**
     * More artists like the ones already in the pool, from Music Assistant.
     *
     * Only `library://` seeds are asked: the provider path needs
     * `ProviderFeature.SIMILAR_ARTISTS`, which Deezer does not implement, so a
     * provider seed reliably answers nothing (verified live).
     */
    private suspend fun resolveExpansionArtists(
        seedArtistUris: List<String>,
        excludedArtistUris: Set<String>,
        targetCount: Int = SMART_MIX_EXPANSION
    ): List<String> {
        if (seedArtistUris.isEmpty() || targetCount <= 0) return emptyList()
        val refs = seedArtistUris
            .filter { it.startsWith(LIBRARY_ARTIST_PREFIX) }
            .take(SMART_MIX_EXPANSION_SEED_LIMIT)
            .mapNotNull { uri -> MediaUri.parse(uri)?.let { it.itemId to it.provider } }
        if (refs.isEmpty()) return emptyList()

        val seenKeys = seedArtistUris
            .mapNotNull { MediaIdentity.artistKeyFromUri(it) ?: it.takeIf(String::isNotBlank) }
            .toMutableSet()
        val collected = mutableListOf<String>()
        val lists = coroutineScope {
            refs.map { (itemId, provider) ->
                async {
                    tryOrElse({ emptyList() }) {
                        musicRepository.getSimilarArtists(itemId, provider, SMART_MIX_SIMILARS_PER_SEED)
                    }
                }
            }.awaitAll()
        }
        for (artist in lists.flatten()) {
            if (collected.size >= targetCount) break
            val uri = artist.uri.takeIf { it.isNotBlank() } ?: continue
            if (uri in excludedArtistUris) continue
            val key = MediaIdentity.artistKeyFromUri(uri) ?: uri
            if (!seenKeys.add(key)) continue
            collected += uri
        }
        if (collected.isNotEmpty()) {
            Log.d(TAG, "MA expansion: ${collected.size}/$targetCount artists from ${refs.size} library seeds")
        }
        return collected
    }

    private fun scheduleExpansionPrefetch(
        seedArtistUris: List<String>,
        excludedArtistUris: Set<String>
    ) {
        if (expansionPrefetchJob?.isActive == true) return
        expansionPrefetchJob = scope.launch {
            tryOrElse({ e -> Log.w(TAG, "Expansion prefetch failed: ${e.message}") }) {
                // No search budget to distinguish any more: the MA route never
                // resolves names, so the prefetch is the same call as the inline
                // one, just warming the track cache ahead of the next mix.
                val artists = resolveExpansionArtists(
                    seedArtistUris = seedArtistUris,
                    excludedArtistUris = excludedArtistUris
                )
                if (artists.isNotEmpty()) {
                    artistTracks.fetchTracksByArtist(artists, concurrency = PREFETCH_CONCURRENCY) { _, tracks -> tracks }
                    Log.d(TAG, "Expansion prefetch: warmed ${artists.size} artists")
                }
            }
        }
    }

    /** Stops the background fetch for the previous account's library. */
    fun cancelPrefetch() {
        expansionPrefetchJob?.cancel()
    }
}
