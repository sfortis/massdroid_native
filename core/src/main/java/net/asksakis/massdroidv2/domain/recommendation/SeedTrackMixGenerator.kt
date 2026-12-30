package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.SeedTrack

private const val TAG = "SeedTrackMix"

private const val MA_TRACK_FETCH_CONCURRENCY = 6

/**
 * Wall-clock budget for a whole Smart Mix build, measured from the moment it
 * starts. Builds ran 3s to 28s on a real library and the tail is spent waiting for
 * the slowest provider to answer top_tracks; past this point the mix is assembled
 * from whatever arrived. Chosen over "wait for everything" because a mix that is a
 * few candidates lighter is indistinguishable to the listener, while half a minute
 * of spinner is not.
 */
private const val BUILD_BUDGET_MS = 15_000L
private const val SIMILAR_TRACKS_PER_SEED = 20

// Recent-mix cool-down penalties (subtracted from a candidate's score when the
// track / its artist appeared in recent mixes). Raised from 0.2/0.5 after
// offline tuning on the real library: with weighted-sampling selection the
// stronger penalties meaningfully cut cross-mix repetition (a 0.5 track penalty
// was too small to dislodge a ~0.9-match recent track). Paired with the deeper
// SMART_MIX_HISTORY_DEPTH in MixPlaybackOrchestrator.
private const val SEED_RECENT_ARTIST_PENALTY = 0.4
private const val SEED_RECENT_TRACK_PENALTY = 1.5

// One seed is enough now that a lone library seed is asked for up to
// MA_SIMILAR_MAX_PER_SEED similars: a single-seed cluster produced a full mix in
// testing, while refusing it dropped the user to the genre engine and 8 tracks.
// Precise MusicBrainz genres make clusters tighter, so single-seed ones (the
// only punk artist in a library, say) are now common rather than pathological.
private const val MIN_SEEDS = 1

/**
 * Track-level recommendation generator: recent (or in-genre) well-listened
 * tracks seed Music Assistant's own `similar_artists` + `top_tracks`, producing
 * a coherent pool of already-playable candidates that is run through
 * [MixEngine.buildFromCandidates] for diversity/interleave. Primary engine for
 * both Smart Mix and Genre Radio.
 *
 * Music Assistant is the single source of truth for BOTH similarity and genre.
 * It answers from the providers the user actually has, so every candidate is
 * playable as returned, and its genres describe the same catalogue the seeds
 * came from. Last.fm is deliberately not consulted here: it answered from its
 * own global catalogue, so it named tracks MA had to resolve by search (often
 * to the wrong version, and slowly), and its tags are blank for whole scenes,
 * which quietly turned the genre gate off exactly where it was needed.
 *
 * Pure of UI/VM concerns: the caller supplies the [Tuning] knobs, the track
 * target, and the [Recency] cool-down context; this returns an ordered track
 * list (empty when it cannot produce a solid mix, so the caller can fall back).
 */
@Singleton
class SeedTrackMixGenerator @Inject constructor(
    private val selector: SeedTrackSelector,
    private val candidateSource: SeedCandidateSource,
    private val mixEngine: MixEngine
) {
    /**
     * Tuning knobs (0..1) from settings; Length is folded into [target].
     * Strictness gates which tracks may seed a mix: 0 = anything recently
     * listened (not disliked), 1 = only your most-loved tracks.
     */
    data class Tuning(val variety: Double, val discovery: Double, val strictness: Double)

    /** Cool-down + exclusion context owned by the caller so back-to-back mixes diverge. */
    data class Recency(
        val excludedTrackUris: Set<String>,
        /**
         * Identity keys ([trackIdentityKey]) of the same suppressed tracks, so a
         * rejection follows the recording and not just the uri it was rejected
         * under. The catalogue holds the same song several times.
         */
        val excludedTrackKeys: Set<String> = emptySet(),
        /** The artist cooldown: the keys ([artistCooldownKeys]) of each recent mix, oldest first. */
        val recentArtistWindows: List<Set<String>>,
        val recentMixTrackUris: Set<String>,
        /** Blocked artists, excluded from seeds, candidates and injection. */
        val blockedArtists: BlockedArtists = BlockedArtists.NONE,
        /**
         * Normalized cluster genres of the last few smart mixes, oldest first.
         * The next primary seed avoids every exact genre in the whole window, so
         * consecutive mixes rotate the sub-genre. A family hop avoids only the
         * families of the newest clusters (see [hopAvoidedFamilies]).
         */
        val recentClusters: List<Set<String>> = emptyList(),
        /**
         * Families allowed to anchor a mix (see [anchorFamilies]). Empty means the
         * history was too thin to judge and no restriction applies.
         */
        val anchorFamilies: Set<String> = emptySet()
    ) {
        /**
         * True when the track of [uri], or the same recording by [leadArtist] and
         * [title] under another uri, is excluded from mixes.
         */
        fun excludesTrack(uri: String, leadArtist: String, title: String): Boolean =
            isExcludedFromMixes(uri, leadArtist, title, excludedTrackUris, excludedTrackKeys)
    }

    /**
     * A built mix, the primary-cluster genres it anchored on (for the caller's
     * rotation cool-down), and a human-readable name for the cluster.
     *
     * [clusterLabel] exists because the seed-track engine used to hand the caller
     * a null genre, so the phone always said the generic "Smart mix ready" and
     * only named a genre on the rare runs that fell back to the genre engine.
     */
    data class SeedMixResult(
        val tracks: List<Track>,
        val clusterGenres: Set<String>,
        val clusterLabel: String? = null,
        /** Where each track came from, by uri, for the debug dump of the queue. */
        val origins: Map<String, String> = emptyMap()
    )

    /** The tracks of a built mix with the origin of each, by uri. */
    private data class BuiltMix(val tracks: List<Track>, val origins: Map<String, String>) {
        companion object {
            val EMPTY = BuiltMix(emptyList(), emptyMap())
        }
    }

    /**
     * Smart Mix: seed from a genre-coherent cluster of recent tracks (rotated per
     * run for variety). Empty if there are too few seeds or candidates.
     */
    suspend fun buildSmartMix(tuning: Tuning, target: Int, recency: Recency): SeedMixResult {
        val mixSeed = System.currentTimeMillis()
        val random = kotlin.random.Random(mixSeed)
        val selection = selector.selectSeedTracks(tuning, random, recency)
        val seeds = selection.seeds
        if (seeds.size < MIN_SEEDS) {
            Log.d(TAG, "only ${seeds.size} seeds, skipping")
            return SeedMixResult(emptyList(), emptySet())
        }
        Log.d(TAG, "${seeds.size} seeds -> ${seeds.joinToString { "${it.artistName} - ${it.trackName}" }}")
        val built = assembleSeedTrackMix(
            seeds, tuning, target, mixSeed, recency,
            selection.coherentGenres, selection.coreFamilies,
            deadlineAt = mixSeed + BUILD_BUDGET_MS
        )
        return SeedMixResult(built.tracks, selection.coherentGenres, selection.clusterLabel, built.origins)
    }

    /**
     * Genre Radio: seed from the user's own tracks tagged with [genre]. Genre is
     * fixed, so the pool stays coherent with zero bleed. Empty if there are too
     * few in-genre seeds (caller falls back to the server radio).
     */
    suspend fun buildGenreRadio(genre: String, tuning: Tuning, target: Int, recency: Recency): SeedMixResult {
        val mixSeed = System.currentTimeMillis()
        val random = kotlin.random.Random(mixSeed)
        val seeds = selector.selectGenreSeedTracks(genre, tuning, random)
        if (seeds.size < MIN_SEEDS) {
            Log.d(TAG, "genre '$genre': only ${seeds.size} in-genre seeds, deferring to server radio")
            return SeedMixResult(emptyList(), emptySet())
        }
        Log.d(TAG, "genre '$genre': ${seeds.size} seeds -> ${seeds.joinToString { it.artistName }}")
        // Tight coherence: inject only loved tracks tagged with the chosen genre,
        // and gate candidates on that genre's own family.
        val genreSet = setOf(normalizeGenre(genre))
        val built = assembleSeedTrackMix(
            seeds, tuning, target, mixSeed, recency, genreSet, genreFamilies(genreSet),
            deadlineAt = mixSeed + BUILD_BUDGET_MS
        )
        return SeedMixResult(built.tracks, genreSet, origins = built.origins)
    }

    /**
     * Shared core: gather candidates from Music Assistant, apply the recent-mix
     * cool-down, and run the diversity/interleave.
     *
     * Music Assistant is the only source of both similarity and genre. It
     * aggregates every configured provider, which is exactly the library the
     * user actually listens to, whereas Last.fm answered from its own global
     * catalogue: it named artists MA could not play (each one costing a
     * `music/search` to resolve, and often resolving to the wrong version), and
     * its tags were blank for whole scenes, which silently emptied the genre
     * gate. See [SeedCandidateSource.gatherFromMa].
     *
     * There is no fallback: when MA cannot supply a mix this returns empty and
     * the caller drops to the genre engine, which is a real mix rather than a
     * mix built on a second, disagreeing notion of what the music is.
     */
    @Suppress("LongParameterList")
    private suspend fun assembleSeedTrackMix(
        seeds: List<SeedTrack>,
        tuning: Tuning,
        target: Int,
        mixSeed: Long,
        recency: Recency,
        coherentGenres: Set<String>,
        coreFamilies: Set<String>,
        deadlineAt: Long
    ): BuiltMix {
        // Blocked artists are excluded everywhere: as seeds, as similar
        // candidates, and from loved injection.
        val blocked = recency.blockedArtists
        val activeSeeds = seeds.filterNot { blocked.blocksArtist(it.artistUri, it.artistName) }
        if (activeSeeds.isEmpty()) return BuiltMix.EMPTY

        // Two independent routes, run together rather than one as the other's
        // fallback.
        //
        // The artist route (`similar_artists` + `top_tracks`) is better structured
        // but needs `ProviderFeature.SIMILAR_ARTISTS`, which only a handful of
        // providers declare - Deezer does not, and on a typical setup it is served
        // by the OPTIONAL lastfm_recommendations metadata provider. A user without
        // it had no route at all here.
        //
        // The track route (`similar_tracks`) is the common denominator: Deezer,
        // Jellyfin, Plex, Emby, OpenSubsonic and Apple Music all declare it, it
        // answers for library AND provider items alike, and it returns playable
        // tracks directly, with no top_tracks fan-out behind it. Measured on a real
        // build, the eight seeds each answered 25 tracks: 190 distinct tracks by 147
        // distinct artists, half of them artists the listener had never played. On
        // the cluster where the artist route admitted NOTHING (an `industrial` seed
        // whose 70 similars shared no family), the track route returned the right
        // neighbourhood outright: Second Still, Drab Majesty, Ash Code, Selofan.
        //
        // It is also the door to Music Assistant's `sonic_similarity` plugin, which
        // serves CLAP audio-embedding similarity through this very feature.
        // ONE server gate shared by both routes. Music Assistant aggregates every
        // provider in a single asyncio loop, so what matters is the total number of
        // requests in flight, not how many each route makes. Running the routes in
        // parallel with a gate each starved the cheaper one outright: the artist
        // route's 34 top_tracks calls held the server for 14.7s and all 8
        // similar_tracks calls timed out together, leaving a 28-track mix. With a
        // shared gate the two routes queue fairly and neither can crowd the other
        // out.
        val serverGate = Semaphore(MA_TRACK_FETCH_CONCURRENCY)
        // One set of counts per route, so the two concurrent routes never write the
        // same counter. Both are read only after both routes have finished.
        val artistCredits = CreditFilterCounts()
        val trackCredits = CreditFilterCounts()
        val candidates = coroutineScope {
            val artistRoute = async {
                candidateSource.gatherFromMa(
                    activeSeeds, blocked, coreFamilies, target,
                    tuning.discovery, mixSeed, deadlineAt, serverGate, artistCredits
                )
            }
            val trackRoute = async {
                candidateSource.gatherSimilarTracks(
                    activeSeeds, blocked, coreFamilies,
                    SIMILAR_TRACKS_PER_SEED, deadlineAt, serverGate, trackCredits
                )
            }
            mergeRoutes(artistRoute.await(), trackRoute.await())
        }
        Log.d(
            TAG,
            "credit filter: artist route removed ${artistCredits.notPrimary} not by the artist, " +
                "${artistCredits.compilation} compilation; track route removed ${trackCredits.compilation} compilation"
        )
        if (candidates.isEmpty()) {
            Log.d(TAG, "MA returned no candidates for this cluster")
            return BuiltMix.EMPTY
        }
        // Recent-mix cool-down: tracks that appeared in the last few mixes, and
        // artists that recurred, are softly penalised (not excluded) so back-to-
        // back mixes diverge without the pool ever collapsing below the target.
        return finishMix(candidates, tuning, target, mixSeed, recency, coherentGenres, coreFamilies)
    }

    /**
     * Recent-mix cool-down, loved-track injection, then the diversity/interleave
     * build.
     */
    @Suppress("LongParameterList")
    private suspend fun finishMix(
        resolved: List<CandidateTrack>,
        tuning: Tuning,
        target: Int,
        mixSeed: Long,
        recency: Recency,
        coherentGenres: Set<String>,
        coreFamilies: Set<String>
    ): BuiltMix {
        var penalizedArtists = 0
        var maxArtistCount = 0
        val candidates = resolved
            .filterNot { c -> recency.excludesTrack(c.track.uri, trackFirstArtistName(c.track), c.track.name) }
            .map { c ->
                val artistCount = recentArtistCount(trackArtistCooldownLookupKeys(c.track), recency.recentArtistWindows)
                if (artistCount > 0) {
                    penalizedArtists++
                    maxArtistCount = maxOf(maxArtistCount, artistCount)
                }
                val artistPenalty = recentArtistPenalty(artistCount, SEED_RECENT_ARTIST_PENALTY)
                val trackPenalty = if (c.track.uri in recency.recentMixTrackUris) SEED_RECENT_TRACK_PENALTY else 0.0
                c.copy(score = c.score - artistPenalty - trackPenalty)
            }
        Log.d(
            TAG,
            "artist cooldown: $penalizedArtists/${candidates.size} candidates penalized, " +
                "max count $maxArtistCount"
        )
        if (candidates.isEmpty()) return BuiltMix.EMPTY

        // Loved-track injection (comfort anchor): Discovery sets a share of the mix
        // for the user's OWN loved tracks (not similars), genre-coherent with the
        // seeds so it never reintroduces off-genre bleed. High Discovery tapers it
        // to zero, and there is no floor. Every loved track that qualifies is placed
        // inside the target; when fewer qualify, the mix gets fewer and nothing fills
        // the gap. They are sampled per run so favourites rotate. Half of them, at most
        // MAX_LOVED_IN_TAIL, close the mix so Music Assistant's Autoplay continues from
        // them (see orderAutoplaySeedTail), and the rest are spread through the body.
        val injectCount = seedTrackInjectCount(tuning.discovery, target)
        val injected = if (injectCount > 0) {
            selector.lovedInjection(coherentGenres, coreFamilies, injectCount, mixSeed, recency, tuning.strictness)
        } else {
            emptyList()
        }
        val allCandidates = injected + candidates

        val mix = mixEngine.buildFromCandidates(allCandidates, target, mixSeed, tuning.discovery)
        Log.d(TAG, "built ${mix.size} tracks (target $target) from ${candidates.size} discovery + ${injected.size} loved-injected")
        val injectedUris = injected.mapTo(HashSet()) { it.track.uri }
        Log.d(
            TAG,
            "loved share: wanted $injectCount, qualified ${injected.size}, " +
                "placed ${mix.count { it.uri in injectedUris }}, " +
                "in tail ${mix.takeLast(MA_AUTOPLAY_SEED_WINDOW).count { it.uri in injectedUris }}"
        )
        // The first candidate of a uri wins, the same order the engine dedupes in.
        val originByUri = HashMap<String, String>(allCandidates.size)
        for (c in allCandidates) originByUri.putIfAbsent(c.track.uri, c.origin)
        return BuiltMix(mix, mix.associate { it.uri to originByUri[it.uri].orEmpty() })
    }
}
