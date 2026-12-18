package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import androidx.annotation.VisibleForTesting
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.ArtistScore
import net.asksakis.massdroidv2.domain.repository.GenreScore
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil
import kotlin.random.Random

private const val TAG = "MixEngine"

// SmartMix artist-ordering constants
private const val TOP_ARTISTS_LIMIT = 16
// Broaden the genre net so secondary interests get a turn instead of always
// drawing from the same 3 to 4 favourites.
private const val TOP_GENRES_LIMIT = 6
// Deeper sampling per genre lets less-played but on-genre artists into the pool.
private const val ARTISTS_PER_GENRE = 20
// Comfort-anchor count and exploration-pool size are now derived from the
// user "discovery" knob (see DISCOVERY_* constants below).
private const val FAVORITE_ARTISTS_CANDIDATE_LIMIT = 24
private const val RECENT_ARTIST_WEIGHT = 0.65
private const val SM_ARTIST_RANK_JITTER = 0.22
// Per-track genre affinity boost weight (applied to the non-negative averaged
// genre affinity, see genreAffinity).
private const val GENRE_AFFINITY_WEIGHT = 0.6

// --- User tuning knobs (all in [0,1], 0.5 = neutral/legacy behaviour) ---
private const val DEFAULT_VARIETY = 0.5
private const val DEFAULT_DISCOVERY = 0.5
// Variety -> track-rank jitter multiplier range (0.5x .. 2.0x).
private const val VARIETY_JITTER_MIN = 0.5
private const val VARIETY_JITTER_SPAN = 1.5
// Variety -> per-artist candidate-pool factor (x2 .. x10 of maxPerArtist).
private const val VARIETY_POOL_MIN = 2.0
private const val VARIETY_POOL_SPAN = 8.0
// Per-artist track cap floor/ceiling (see dynamicMaxPerArtist). Floor keeps
// diversity when the pool is large; ceiling lets a small pool fill a bit more.
// Kept low (3) so a small genre can't turn into "the same artist x6" now that
// the cap is enforced per provider-agnostic artist (no cross-provider doubling).
private const val MAX_PER_ARTIST_FLOOR = 2
private const val MAX_PER_ARTIST_CEIL = 3
// Max tracks from one album, so a single record can't dominate the mix.
private const val MAX_PER_ALBUM = 2
// Discovery -> how many comfort anchors are guaranteed before exploration fills
// the rest. Low discovery keeps more familiar artists up front.
private const val DISCOVERY_COMFORT_MAX = 6
private const val DISCOVERY_COMFORT_MIN = 1
// Discovery -> exploration artist pool target (familiar-leaning .. wide).
private const val DISCOVERY_EXPLORE_MIN = 14
private const val DISCOVERY_EXPLORE_SPAN = 24
// Discovery -> softmax temperature for the seed-track candidate sampling order
// (see buildFromCandidates / discoveryWeightedOrder). Low temp ~= greedy
// (top matchScore, the old behaviour); high temp flattens the weights so the
// lower-match "tail" gets a real chance to be picked. Tuned offline against the
// real library: at discovery 1.0 this roughly halves cross-mix repetition and
// lifts the reachable track universe instead of recycling the same top matches.
/**
 * Largest share of a mix that may come from candidates whose genre family is NOT
 * one the mix is anchored on.
 *
 * A ceiling rather than a score penalty: a penalty only orders candidates against
 * each other, so when on-family material runs short the off-family tail fills
 * whatever is left. Measured on a real build, that meant 9 on-family candidates
 * against 67 off-family for a 33-track mix.
 */
private const val OFF_FAMILY_MAX_SHARE = 0.2

private const val DISCOVERY_SAMPLE_TEMP_BASE = 0.08
private const val DISCOVERY_SAMPLE_TEMP_SPAN = 0.6

sealed class MixMode {
    data class SmartMix(
        val artistScores: List<ArtistScore>,
        val genreScores: List<GenreScore>,
        /** Artist keys per genre, keyed by [genreKey]. */
        val genreArtists: Map<String, List<String>>,
        val recentArtistScoreMap: Map<String, Double>,
        val daypartAffinityByArtist: Map<String, Double>,
    ) : MixMode()

}

/** A pre-scored candidate for [MixEngine.buildFromCandidates] (seed-track path). */
data class CandidateTrack(
    val track: Track,
    val score: Double,
    /**
     * Whether this candidate is a confirmed fit for the mix, i.e. its genres
     * resolve to one of the families the mix is anchored on. Candidates whose
     * family disagrees are kept as tail material but must not OPEN a mix, since
     * the first track is what the listener judges the whole mix by - see
     * [MixEngine.buildFromCandidates].
     */
    val verified: Boolean = true,
    /** Where the candidate came from; decides who may close the mix (see [orderAutoplaySeedTail]). */
    val source: CandidateSource = CandidateSource.DISCOVERY,
    /** Which route and seed found the candidate, for the debug dump of the queue only. */
    val origin: String = ""
)

/** Origin of a [CandidateTrack]. */
enum class CandidateSource {
    /** Found through similarity from the mix's seeds. */
    DISCOVERY,

    /** One of the listener's own loved tracks, injected as a comfort anchor. */
    OWN_LOVED
}

@Singleton
class MixEngine @Inject constructor() {

    fun buildArtistOrder(
        mode: MixMode,
        bllArtistScoreMap: Map<String, Double>,
        smartArtistScoreMap: Map<String, Double>,
        favoriteArtistUris: Set<String>,
        excludedArtistUris: Set<String>,
        randomSeed: Long = System.currentTimeMillis(),
        // User "discovery" knob in [0,1]. Low keeps more familiar (comfort)
        // artists up front and a narrower exploration pool; high pushes more
        // exploration/adjacent artists in.
        discovery: Double = DEFAULT_DISCOVERY
    ): List<String> = buildSmartMixArtistOrder(
        mode as MixMode.SmartMix, bllArtistScoreMap, smartArtistScoreMap,
        favoriteArtistUris, excludedArtistUris, randomSeed, discovery
    )

    fun buildTracks(
        mode: MixMode,
        artistOrder: List<String>,
        tracksByArtist: Map<String, List<Track>>,
        excludedArtistUris: Set<String>,
        excludedTrackUris: Set<String> = emptySet(),
        // Rejected recordings by identity (see trackIdentityKey), for the copy of a disliked
        // track that lives under another uri; the uri set alone let it back in.
        excludedTrackKeys: Set<String> = emptySet(),
        favoriteArtistUris: Set<String>,
        favoriteAlbumUris: Set<String>,
        artistBaseScore: (String) -> Double,
        target: Int,
        randomSeed: Long = System.currentTimeMillis(),
        adjacentGenres: Set<String> = emptySet(),
        // User "variety" knob in [0,1]. It widens BOTH the per-artist candidate
        // pool (how many of an artist's tracks are eligible to rotate in) and the
        // track-rank jitter. Low = tight, the strongest few tracks every time;
        // high = repeated mixes diverge more. The pool was the dominant rotation
        // source, so a jitter-only knob barely moved the result.
        variety: Double = DEFAULT_VARIETY
    ): List<Track> {
        if (target <= 0 || artistOrder.isEmpty()) return emptyList()
        val random = Random(randomSeed)
        val varietyClamped = variety.coerceIn(0.0, 1.0)
        // Per-artist cap scales gently with how many artists actually have tracks
        // (floor 2, ceiling 3): a small genre may allow 3/artist to fill out, a
        // large pool stays at 2 for maximum diversity. The cap is now enforced per
        // provider-agnostic artist name, so it can't be doubled by the same artist
        // appearing under library:// and a provider URI.
        val usableArtists = artistOrder.count { !tracksByArtist[it].isNullOrEmpty() }
        val maxPerArtist = dynamicMaxPerArtist(target, usableArtists)
        val jitter = trackJitter(mode) * (VARIETY_JITTER_MIN + varietyClamped * VARIETY_JITTER_SPAN)
        val favArtist = favArtistBonus(mode)
        val favAlbum = favAlbumBonus(mode)
        val favTrack = favTrackBonus(mode)
        val modeTag = modeTag(mode)

        val smartMode = mode as MixMode.SmartMix
        val genreScoreMap = smartMode.genreScores.toScoreMap()

        val seenTrackKeys = mutableSetOf<String>()
        val byArtistCount = mutableMapOf<String, Int>()
        val byAlbumCount = mutableMapOf<String, Int>()
        val scored = mutableListOf<ScoredTrack>()

        for (artistUri in artistOrder) {
            val tracks = tracksByArtist[artistUri].orEmpty()
            if (tracks.isEmpty()) continue

            val ranked = tracks
                .asSequence()
                .filter { it.uri.isNotBlank() && trackDedupeKey(it) !in seenTrackKeys }
                .filterNot { it.uri in excludedTrackUris }
                .filterNot { track ->
                    excludedTrackKeys.isNotEmpty() &&
                        trackIdentityKey(track.artistNames.substringBefore(","), track.name)
                            .takeIf { it.isNotBlank() } in excludedTrackKeys
                }
                .filterNot { track ->
                    val trackArtistKeys = buildSet {
                        addAll(track.artistUris)
                        MediaIdentity.canonicalArtistKey(track.artistItemId, track.artistUri)
                            ?.let(::add)
                        add(MediaIdentity.artistKeyFromUri(artistUri) ?: artistUri)
                    }
                    trackArtistKeys.any { it in excludedArtistUris }
                }
                .mapNotNull { track ->
                    // Non-negative, tag-count-fair affinity: a loved-but-binged
                    // genre has a negative log-domain BLL score, which must NOT
                    // penalise the track (that's "familiar", not "disliked").
                    // Real dislikes are excluded upstream via suppressed/blocked.
                    val genreScore = genreAffinity(track.genres, genreScoreMap) * GENRE_AFFINITY_WEIGHT

                    val trackAlbumKey = MediaIdentity.canonicalAlbumKey(track.albumItemId, track.albumUri)
                    val score = artistBaseScore(artistUri) +
                        genreScore +
                        (if (artistUri in favoriteArtistUris) favArtist else 0.0) +
                        (if (track.favorite) favTrack else 0.0) +
                        (if (!trackAlbumKey.isNullOrBlank() && trackAlbumKey in favoriteAlbumUris) favAlbum else 0.0) +
                        random.nextDouble(-jitter, jitter)

                    val nameKey = artistNameKey(track)
                        .ifBlank { MediaIdentity.artistKeyFromUri(artistUri) ?: artistUri }
                    // Genre-engine path: candidates come from artists already picked
                    // by genre, so they are known by construction.
                    ScoredTrack(
                        track = track,
                        artistUri = artistUri,
                        verified = true,
                        artistKey = nameKey,
                        score = score
                    )
                }
                .sortedByDescending { it.score }
                .toList()

            // Sample from the top-K candidates instead of strictly taking the
            // top maxPerArtist by score. Without this, favourite-album and
            // favourite-track bonuses (~+1.2 combined) so far outweigh the
            // ±0.7 jitter that the same two "hit" tracks emerge from a long
            // discography on every mix. Drawing maxPerArtist out of a wider
            // bucket keeps quality high (still scored top tier) while letting
            // less-played album cuts surface across mixes.
            val poolFactor = VARIETY_POOL_MIN + varietyClamped * VARIETY_POOL_SPAN
            val candidatePoolSize = (maxPerArtist * poolFactor).toInt().coerceAtLeast(maxPerArtist)
            val sampled = ranked.take(candidatePoolSize).shuffled(random)

            for (candidate in sampled) {
                // Bucket by provider-agnostic artist name so the same artist under
                // library:// and deezer:// can't double the per-artist cap. Also
                // cap tracks per album so one record can't dominate the mix.
                val bucketArtist = candidate.artistKey
                if ((byArtistCount[bucketArtist] ?: 0) >= maxPerArtist) continue
                val albumKey = MediaIdentity.canonicalAlbumKey(
                    candidate.track.albumItemId, candidate.track.albumUri
                )
                if (!albumKey.isNullOrBlank() && (byAlbumCount[albumKey] ?: 0) >= MAX_PER_ALBUM) continue
                scored += candidate
                seenTrackKeys += trackDedupeKey(candidate.track)
                byArtistCount[bucketArtist] = (byArtistCount[bucketArtist] ?: 0) + 1
                if (!albumKey.isNullOrBlank()) {
                    byAlbumCount[albumKey] = (byAlbumCount[albumKey] ?: 0) + 1
                }
                if (scored.size >= target * 2) break
            }
            if (scored.size >= target * 2) break
        }

        val ordered = scored
            .sortedByDescending { it.score }
            .distinctBy { trackDedupeKey(it.track) }

        Log.d(modeTag, "buildTracks: ${ordered.size} scored from ${tracksByArtist.size} artists, target=$target")

        // Priority is keyed by the same provider-agnostic artistKey the buckets
        // use: each artist's best (highest-scored) position in the ordered list.
        val artistPriority = ordered.withIndex()
            .groupBy { it.value.artistKey }
            .mapValues { (_, items) -> items.minOf { it.index } }
        val interleaved = interleaveByArtist(
            scoredTracks = ordered,
            limit = target,
            random = random,
            artistPriority = artistPriority,
            // Clamp to the real pool size: with few artists a fixed 20-unique /
            // 12-gap rule blocks every second track (it can never reach 20 unique)
            // and leaves the mix short. Scale both to what's actually available.
            firstPassUniqueArtists = minOf(firstPassUnique(mode), usableArtists),
            minArtistGap = minOf(artistGap(mode), (usableArtists - 1).coerceAtLeast(0))
        )
        interleaved.forEachIndexed { i, track ->
            Log.d(modeTag, "  track #${i + 1}: ${track.artistNames} - ${track.name}")
        }
        return interleaved
    }

    /**
     * Build a final mix from a flat list of pre-scored candidate tracks: the
     * seed-track generator path (Music Assistant similarity). Scores are supplied
     * per candidate (match x BLL x recency), so this skips the artist-first
     * scoring of [buildTracks] but reuses the exact same diversity guarantees:
     * cross-provider per-artist cap, per-album cap, and the anti-clustering
     * interleave. This is what keeps a coherent seed-track pool from collapsing
     * into the same artist back-to-back.
     *
     * The listener's own loved tracks ([CandidateSource.OWN_LOVED]) are placed, not drawn:
     * each one is in the mix, inside [target], as long as the per-artist and per-album caps
     * allow it. The caller decides how many to offer. The discovery draw fills the rest of
     * the target, so the loved share follows the mix length and not the other candidates.
     * Half of the loved tracks, rounded up and at most [MAX_LOVED_IN_TAIL], are drawn at random
     * to close the mix (the Autoplay tail), and the rest are spread through the body (see
     * [spreadThrough]).
     */
    fun buildFromCandidates(
        candidates: List<CandidateTrack>,
        target: Int,
        randomSeed: Long = System.currentTimeMillis(),
        // User "discovery" knob in [0,1]. It sets the sampling temperature for
        // the candidate ORDER: low = near-greedy (top matchScore, the legacy
        // deterministic cut), high = reach deeper into the lower-match tail so
        // back-to-back mixes diverge and the Discovery slider actually widens
        // what surfaces. Per-artist/album caps and the interleave are unchanged.
        discovery: Double = DEFAULT_DISCOVERY
    ): List<Track> {
        if (target <= 0 || candidates.isEmpty()) return emptyList()
        val random = Random(randomSeed)
        // Dedupe to the best-scored track per identity (sort desc + distinctBy),
        // then re-order by discovery-weighted sampling so selection is not a
        // fixed top-by-score cut.
        val deduped = candidates
            .filter { it.track.uri.isNotBlank() }
            .map { c ->
                val key = artistNameKey(c.track)
                    .ifBlank { MediaIdentity.artistKeyFromUri(c.track.artistUri.orEmpty()) ?: c.track.uri }
                ScoredTrack(
                    track = c.track,
                    artistUri = c.track.artistUri ?: c.track.uri,
                    verified = c.verified,
                    artistKey = key,
                    score = c.score,
                    source = c.source
                )
            }
            // A loved track wins its identity over a discovery copy of the same recording,
            // so it is placed as loved; the rest stay in score order.
            .sortedWith(
                compareByDescending<ScoredTrack> { it.source == CandidateSource.OWN_LOVED }
                    .thenByDescending { it.score }
            )
            // Two passes: by name, then by the resolved URI. The name key alone
            // let the same recording in twice when two candidates spelled
            // it differently ("Wicked Games" and "Wicked Games (feat. Anna
            // Naklab) - Radio Edit") and the provider search resolved both to one
            // track. The URI key alone would miss the same song under two
            // provider items.
            .distinctBy { trackDedupeKey(it.track) }
            .distinctBy { it.track.uri }
        if (deduped.isEmpty()) return emptyList()
        val loved = deduped.filter { it.source == CandidateSource.OWN_LOVED }
        val discoveryDeduped = deduped.filterNot { it.source == CandidateSource.OWN_LOVED }
        // HARD ceiling on off-family material, before any sampling.
        //
        // Scaling an off-family candidate's score (the previous approach) is not
        // enough, because the comparison it wins is against on-family candidates
        // FURTHER DOWN their seed's similar list. That is fine while on-family
        // material is plentiful and disastrous when it is scarce: a real build
        // anchored on Sinkane (experimental/funk/jazz) had 9 on-family candidates
        // against 67 off-family ones, so roughly three quarters of a 33-track mix
        // was material the cluster never asked for. The listener's verdict was
        // "unacceptably bad mixes", and they were right.
        //
        // So off-family is now a garnish with a fixed maximum share, not a
        // competitor. A cluster with little on-family material yields a SHORTER
        // mix, which the caller's min-tracks floor may then reject outright, and a
        // short honest mix is the better failure.
        val offFamilyCap = ceil(target * OFF_FAMILY_MAX_SHARE).toInt()
        val onFamily = discoveryDeduped.filter { it.verified }
        val offFamily = discoveryDeduped.filterNot { it.verified }
        val pool = if (offFamily.size <= offFamilyCap) {
            discoveryDeduped
        } else {
            // `discoveryDeduped` is score-ordered, so this keeps the best off-family ones.
            Log.d(
                TAG,
                "unverified (off-family and inherited) capped: ${offFamily.size} -> $offFamilyCap " +
                    "(on-family ${onFamily.size})"
            )
            onFamily + offFamily.take(offFamilyCap)
        }
        val scored = discoveryWeightedOrder(pool, discovery, random)

        val usableArtists = (loved + scored).map { it.artistKey }.distinct().size
        val maxPerArtist = dynamicMaxPerArtist(target, usableArtists)
        val byArtistCount = mutableMapOf<String, Int>()
        val byAlbumCount = mutableMapOf<String, Int>()
        fun admits(c: ScoredTrack): Boolean {
            if ((byArtistCount[c.artistKey] ?: 0) >= maxPerArtist) return false
            val albumKey = MediaIdentity.canonicalAlbumKey(c.track.albumItemId, c.track.albumUri)
            if (!albumKey.isNullOrBlank() && (byAlbumCount[albumKey] ?: 0) >= MAX_PER_ALBUM) return false
            byArtistCount[c.artistKey] = (byArtistCount[c.artistKey] ?: 0) + 1
            if (!albumKey.isNullOrBlank()) {
                byAlbumCount[albumKey] = (byAlbumCount[albumKey] ?: 0) + 1
            }
            return true
        }
        // The loved tracks take their places first, so the caps count them before any discovery.
        val placedLoved = mutableListOf<ScoredTrack>()
        for (c in loved) {
            if (placedLoved.size >= target) break
            if (admits(c)) placedLoved += c
        }
        val discoveryTarget = target - placedLoved.size
        val capped = mutableListOf<ScoredTrack>()
        for (c in scored) {
            if (capped.size >= discoveryTarget * 2) break
            if (admits(c)) capped += c
        }

        val artistPriority = capped.withIndex()
            .groupBy { it.value.artistKey }
            .mapValues { (_, items) -> items.minOf { it.index } }
        // The opening track sets the listener's read of the whole mix, and it is
        // the one position where an artist we cannot describe is most expensive.
        // Measured on 33 real mixes: 22 of them OPENED with an unjudged artist,
        // although unjudged candidates were only a quarter to a half of the pool -
        // the softmax draw over-represents them at the very front, and that single
        // track is what "the first song is always something random" refers to.
        // Everything after it is untouched, so variety is unaffected.
        val opener = capped.firstOrNull { it.verified }?.artistKey
        // The interleave sees only the discovery tracks, so its spacing is judged by their artists.
        // Counted on the drawn pool, as before the loved tracks were placed, so a mix without
        // loved tracks comes out exactly as it did.
        val discoveryArtists = scored.map { it.artistKey }.distinct().size
        val minArtistGap = minOf(12, (discoveryArtists - 1).coerceAtLeast(0))
        val interleaved = interleaveByArtist(
            scoredTracks = capped,
            limit = discoveryTarget,
            random = random,
            artistPriority = if (opener == null) artistPriority
            else artistPriority + (opener to Int.MIN_VALUE),
            firstPassUniqueArtists = minOf(20, discoveryArtists),
            minArtistGap = minArtistGap
        )
        // Half of the loved tracks, drawn with the mix's own Random so they rotate, are kept
        // for the Autoplay tail; the rest are spread through the body. With no loved tracks
        // nothing is drawn, so such a mix comes out exactly as before.
        val tailLoved = if (placedLoved.isEmpty()) {
            emptyList()
        } else {
            placedLoved.shuffled(random).take(minOf((placedLoved.size + 1) / 2, MAX_LOVED_IN_TAIL))
        }
        val tailLovedUris = tailLoved.mapTo(HashSet()) { it.track.uri }
        val bodyLoved = placedLoved.filterNot { it.track.uri in tailLovedUris }
        val mix = spreadThrough(interleaved, bodyLoved.map { it.track }, random) + tailLoved.map { it.track }
        Log.d(
            TAG,
            "buildFromCandidates: ${mix.size}/$target from ${candidates.size} candidates " +
                "(${placedLoved.size}/${loved.size} loved placed, ${tailLoved.size} kept for the tail), " +
                "$usableArtists artists, cap=$maxPerArtist"
        )
        return withTrustedTail(mix, capped + placedLoved, minArtistGap, tailLovedUris)
    }

    /**
     * Closes the mix with the tracks Music Assistant should continue from: the loved tracks
     * kept for the tail ([tailLovedUris]) first, then the best-scored candidates that fit the
     * mix's family. A loved track spread through the body stays there, and an off-family
     * candidate never seeds Autoplay. See [orderAutoplaySeedTail].
     */
    private fun withTrustedTail(
        mix: List<Track>,
        scored: List<ScoredTrack>,
        artistGap: Int,
        tailLovedUris: Set<String>
    ): List<Track> {
        val byUri = scored.associateBy { it.track.uri }
        val entries = mix.mapNotNull { byUri[it.uri] }
        // Every mix track comes from `scored`; if one ever did not, keep the order as built.
        if (entries.size != mix.size) return mix
        val ordered = orderAutoplaySeedTail(
            mix = entries,
            artistKeyOf = { it.artistKey },
            isEligible = { it.track.uri in tailLovedUris || (it.verified && it.source != CandidateSource.OWN_LOVED) },
            isLoved = { it.track.uri in tailLovedUris },
            trustOrder = compareByDescending<ScoredTrack> { it.track.uri in tailLovedUris }
                .thenByDescending { it.score },
            artistGap = artistGap
        )
        val tail = ordered.takeLast(MA_AUTOPLAY_SEED_WINDOW)
        Log.d(
            TAG,
            "autoplay seed tail: ${tail.count { it.source == CandidateSource.OWN_LOVED }} loved, " +
                "${tail.count { it.source != CandidateSource.OWN_LOVED && it.verified }} on-family, " +
                "${tail.count { it.source != CandidateSource.OWN_LOVED && !it.verified }} other " +
                "in the last ${tail.size}"
        )
        return ordered.map { it.track }
    }

    // --- SmartMix artist ordering ---

    private fun buildSmartMixArtistOrder(
        mode: MixMode.SmartMix,
        bllArtistScoreMap: Map<String, Double>,
        smartArtistScoreMap: Map<String, Double>,
        favoriteArtistUris: Set<String>,
        excludedArtistUris: Set<String>,
        randomSeed: Long,
        discovery: Double
    ): List<String> {
        val random = Random(randomSeed)
        val discoveryClamped = discovery.coerceIn(0.0, 1.0)
        val comfortLimit = (
            DISCOVERY_COMFORT_MAX - discoveryClamped * (DISCOVERY_COMFORT_MAX - DISCOVERY_COMFORT_MIN)
            ).toInt().coerceAtLeast(DISCOVERY_COMFORT_MIN)
        val exploreTarget = (DISCOVERY_EXPLORE_MIN + discoveryClamped * DISCOVERY_EXPLORE_SPAN).toInt()
        val artistScoreMap = mode.artistScores.toScoreMap()
        // Keys, because mode.genreArtists is keyed by genreKey (see LibraryContext).
        val topGenres = mode.genreScores.take(TOP_GENRES_LIMIT).map { genreKey(it.genre) }
        val scoreByUri = mutableMapOf<String, Double>()
        val comfortCandidates = linkedSetOf<String>()
        val genreCandidates = linkedSetOf<String>()

        favoriteArtistUris
            .asSequence()
            .filterNot { it in excludedArtistUris }
            .take(FAVORITE_ARTISTS_CANDIDATE_LIMIT)
            .forEach { comfortCandidates += it }
        mode.artistScores
            .asSequence()
            .map { it.artistUri }
            .filterNot { it in excludedArtistUris }
            .take(TOP_ARTISTS_LIMIT)
            .forEach { comfortCandidates += it }

        for (genre in topGenres) {
            mode.genreArtists[genre]
                .orEmpty()
                .asSequence()
                .filterNot { it in excludedArtistUris }
                .distinct()
                .sortedByDescending { uri ->
                    compositeArtistScore(
                        uri, artistScoreMap, bllArtistScoreMap, smartArtistScoreMap,
                        mode.recentArtistScoreMap, favoriteArtistUris, mode.daypartAffinityByArtist
                    ).also { scoreByUri[uri] = it }
                }
                .take(ARTISTS_PER_GENRE)
                .forEach { genreCandidates += it }
        }

        val comfortAnchors = comfortCandidates
            .sortedByDescending { uri ->
                compositeArtistScore(
                    uri, artistScoreMap, bllArtistScoreMap, smartArtistScoreMap,
                    mode.recentArtistScoreMap, favoriteArtistUris, mode.daypartAffinityByArtist
                ).also { scoreByUri[uri] = it }
            }
            .take(comfortLimit)

        val explorationPool = (genreCandidates + comfortCandidates)
            .filterNot { it in comfortAnchors }
            .distinct()

        val explorationArtists = weightedSampleArtists(
            candidates = explorationPool,
            scoreByUri = scoreByUri,
            limit = exploreTarget,
            random = random
        )

        val candidates = (comfortAnchors + explorationArtists).distinct()
        Log.d(
            TAG,
            "SmartMix artistOrder: ${candidates.size} candidates " +
                "(comfort=${comfortAnchors.size}, explore=${explorationArtists.size}, " +
                "${favoriteArtistUris.size} favorites, ${mode.artistScores.size} BLL, " +
                "topGenres=${topGenres.joinToString()})"
        )
        val sorted = weightedOrderArtists(
            candidates = candidates,
            scoreByUri = candidates.associateWith { uri ->
                compositeArtistScore(
                    uri, artistScoreMap, bllArtistScoreMap, smartArtistScoreMap,
                    mode.recentArtistScoreMap, favoriteArtistUris, mode.daypartAffinityByArtist
                )
            },
            random = random
        )
        sorted.forEachIndexed { i, uri ->
            val score = scoreByUri[uri] ?: compositeArtistScore(
                uri, artistScoreMap, bllArtistScoreMap, smartArtistScoreMap,
                mode.recentArtistScoreMap, favoriteArtistUris, mode.daypartAffinityByArtist
            )
            val isFav = if (uri in favoriteArtistUris) " [FAV]" else ""
            Log.d(TAG, "  artist #${i + 1}: $uri score=${String.format("%.2f", score)}$isFav")
        }
        return sorted
    }

    // --- Shared scoring helpers ---

    @VisibleForTesting
    internal fun compositeArtistScore(
        uri: String,
        artistScoreMap: Map<String, Double>,
        bllArtistScoreMap: Map<String, Double>,
        smartArtistScoreMap: Map<String, Double>,
        recentArtistScoreMap: Map<String, Double>,
        favoriteArtistUris: Set<String>,
        daypartAffinityByArtist: Map<String, Double>
    ): Double {
        val artistScore = compressPreferenceScore(artistScoreMap[uri] ?: bllArtistScoreMap[uri] ?: 0.0)
        val smart = (smartArtistScoreMap[uri] ?: 0.0) * 0.45
        val recent = (recentArtistScoreMap[uri] ?: 0.0) * RECENT_ARTIST_WEIGHT
        val favoriteArtistBonus = if (uri in favoriteArtistUris) SM_FAV_ARTIST_BONUS else 0.0
        val daypart = daypartBonus(daypartAffinityByArtist[uri])
        return artistScore + smart + recent + favoriteArtistBonus + daypart
    }

    @VisibleForTesting
    internal fun compressPreferenceScore(raw: Double): Double =
        if (raw == 0.0) 0.0 else kotlin.math.sign(raw) * kotlin.math.sqrt(kotlin.math.abs(raw))

    @VisibleForTesting
    internal fun daypartBonus(affinity: Double?): Double {
        if (affinity == null) return 0.0
        return ((affinity - 0.35) * 1.8).coerceIn(-0.45, 0.95)
    }

    // --- Weighted sampling (SmartMix) ---

    @VisibleForTesting
    internal fun weightedSampleArtists(
        candidates: List<String>,
        scoreByUri: Map<String, Double>,
        limit: Int,
        random: Random
    ): List<String> {
        if (limit <= 0 || candidates.isEmpty()) return emptyList()
        val pool = candidates.toMutableList()
        val result = mutableListOf<String>()
        while (pool.isNotEmpty() && result.size < limit) {
            val minScore = pool.minOf { scoreByUri[it] ?: 0.0 }
            val weights = pool.map { artist ->
                val normalized = (scoreByUri[artist] ?: 0.0) - minScore + 0.35
                normalized.coerceAtLeast(0.08)
            }
            val total = weights.sum()
            var pick = random.nextDouble() * total
            var pickedIndex = pool.lastIndex
            for (index in pool.indices) {
                pick -= weights[index]
                if (pick <= 0.0) {
                    pickedIndex = index
                    break
                }
            }
            result += pool.removeAt(pickedIndex)
        }
        return result
    }

    @VisibleForTesting
    internal fun weightedOrderArtists(
        candidates: List<String>,
        scoreByUri: Map<String, Double>,
        random: Random
    ): List<String> {
        if (candidates.isEmpty()) return emptyList()
        val pool = candidates.toMutableList()
        val result = mutableListOf<String>()
        while (pool.isNotEmpty()) {
            val minScore = pool.minOf { scoreByUri[it] ?: 0.0 }
            val weights = pool.map { artist ->
                val base = (scoreByUri[artist] ?: 0.0) - minScore + 0.30
                kotlin.math.sqrt(base.coerceAtLeast(0.06)) + random.nextDouble(0.0, SM_ARTIST_RANK_JITTER)
            }
            val total = weights.sum()
            var pick = random.nextDouble() * total
            var pickedIndex = pool.lastIndex
            for (index in pool.indices) {
                pick -= weights[index]
                if (pick <= 0.0) {
                    pickedIndex = index
                    break
                }
            }
            result += pool.removeAt(pickedIndex)
        }
        return result
    }

    // Discovery-weighted sampling-without-replacement order for the seed-track
    // candidate list. weight(i) = exp((score_i - maxScore) / temp); temp grows
    // with discovery so low discovery stays near-greedy (top matchScore first,
    // the legacy order) and high discovery flattens the weights, giving the
    // lower-match tail a real chance. Items are already deduped + sorted desc.
    private fun discoveryWeightedOrder(
        items: List<ScoredTrack>,
        discovery: Double,
        random: Random
    ): List<ScoredTrack> {
        if (items.size <= 1) return items
        val temp = DISCOVERY_SAMPLE_TEMP_BASE +
            discovery.coerceIn(0.0, 1.0) * DISCOVERY_SAMPLE_TEMP_SPAN
        val pool = items.toMutableList()
        val out = ArrayList<ScoredTrack>(items.size)
        while (pool.isNotEmpty()) {
            val maxScore = pool.maxOf { it.score }
            val weights = pool.map { kotlin.math.exp((it.score - maxScore) / temp) }
            val total = weights.sum()
            var pick = random.nextDouble() * total
            var picked = pool.lastIndex
            for (index in pool.indices) {
                pick -= weights[index]
                if (pick <= 0.0) {
                    picked = index
                    break
                }
            }
            out += pool.removeAt(picked)
        }
        return out
    }

    // --- Interleaving ---

    private fun interleaveByArtist(
        scoredTracks: List<ScoredTrack>,
        limit: Int,
        random: Random,
        artistPriority: Map<String, Int>,
        firstPassUniqueArtists: Int,
        minArtistGap: Int
    ): List<Track> {
        if (scoredTracks.isEmpty()) return emptyList()
        val buckets = scoredTracks
            .groupBy { it.artistKey }
            .mapValues { (_, list) -> ArrayDeque(list) }
            .toMutableMap()
        val result = mutableListOf<Track>()
        val emittedTrackKeys = mutableSetOf<String>()
        val emittedArtists = mutableListOf<String>()
        val emittedArtistCounts = mutableMapOf<String, Int>()

        while (buckets.isNotEmpty() && result.size < limit) {
            val candidateKeys = buckets.keys
                .shuffled(random)
                .sortedWith(
                    compareBy<String> { emittedArtistCounts[it] ?: 0 }
                        .thenBy { artistPriority[it] ?: Int.MAX_VALUE }
                        .thenByDescending { buckets[it]?.firstOrNull()?.score ?: Double.NEGATIVE_INFINITY }
                )

            val preferredKey = candidateKeys.firstOrNull { artistUri ->
                canEmitArtist(artistUri, emittedArtists, emittedArtistCounts, firstPassUniqueArtists, minArtistGap)
            } ?: candidateKeys.firstOrNull()
            val queue = preferredKey?.let { buckets[it] } ?: break
            val next = queue.removeFirstOrNull()
            if (next != null) {
                if (emittedTrackKeys.add(trackDedupeKey(next.track))) {
                    result += next.track
                    if (preferredKey != null) {
                        emittedArtists += preferredKey
                        emittedArtistCounts[preferredKey] = (emittedArtistCounts[preferredKey] ?: 0) + 1
                    }
                }
            }
            if (queue.isEmpty()) {
                buckets.remove(preferredKey)
            }
        }
        return result
    }

    @VisibleForTesting
    internal fun canEmitArtist(
        artistUri: String,
        emittedArtists: List<String>,
        emittedArtistCounts: Map<String, Int>,
        firstPassUniqueArtists: Int,
        minArtistGap: Int
    ): Boolean {
        val emittedCount = emittedArtistCounts[artistUri] ?: 0
        if (emittedCount == 0) return true
        if (emittedArtists.size < firstPassUniqueArtists) return false
        val recentArtists = emittedArtists.takeLast(minArtistGap)
        return artistUri !in recentArtists
    }

    // --- Identity helpers ---

    @VisibleForTesting
    internal fun trackDedupeKey(track: Track): String {
        val key = trackIdentityKey(trackFirstArtistName(track), track.name)
        return key.ifBlank { track.uri }
    }

    // --- Constants ---

    // Per-artist track cap, scaled to the pool size. With many artists it stays
    // at the floor (2) for maximum diversity; with a small genre pool it rises
    // (up to the ceiling) so a few deep-catalogue artists can still fill the
    // target instead of leaving the mix at a handful of tracks.
    @VisibleForTesting
    internal fun dynamicMaxPerArtist(target: Int, usableArtists: Int): Int {
        if (usableArtists <= 0) return MAX_PER_ARTIST_FLOOR
        val needed = ceil(target.toDouble() / usableArtists).toInt()
        return needed.coerceIn(MAX_PER_ARTIST_FLOOR, MAX_PER_ARTIST_CEIL)
    }
    @Suppress("UnusedParameter")
    private fun firstPassUnique(mode: MixMode): Int = 20
    @Suppress("UnusedParameter")
    private fun artistGap(mode: MixMode): Int = 12
    @Suppress("UnusedParameter")
    private fun trackJitter(mode: MixMode): Double = 0.7
    @Suppress("UnusedParameter")
    private fun favArtistBonus(mode: MixMode): Double = 0.8
    // Lowered so favourite-album/track bonuses no longer overwhelm the ±jitter
    // that's meant to rotate which album cuts surface across mixes. With the
    // old values the same 1-2 "hit" tracks of a favourited artist won every
    // single time and the user heard them on repeat.
    @Suppress("UnusedParameter")
    private fun favAlbumBonus(mode: MixMode): Double = 0.3
    @Suppress("UnusedParameter")
    private fun favTrackBonus(mode: MixMode): Double = 0.2
    @Suppress("UnusedParameter")
    private fun modeTag(mode: MixMode): String = "SmartMix"

    private data class ScoredTrack(
        val track: Track,
        val artistUri: String,
        val verified: Boolean,
        // Provider-agnostic artist identity (normalized name): the SAME artist
        // under library:// and deezer:// must share one bucket so the per-artist
        // cap and interleave gap can't be doubled by a cross-provider duplicate.
        val artistKey: String,
        val score: Double,
        val source: CandidateSource = CandidateSource.DISCOVERY
    )

    /** Normalized first-artist name, the cross-provider artist bucket key. */
    private fun artistNameKey(track: Track): String =
        flattenTrackText(track.artistNames.substringBefore(","))

    companion object {
        private const val SM_FAV_ARTIST_BONUS = 0.8
    }
}

/**
 * Spreads [loved] through [body], each one at a random point of its own equal share of the
 * body, so the loved tracks neither crowd the start of a mix nor cluster together. The body
 * keeps its order and its first track stays first. In a Smart Mix these are the loved tracks
 * not kept for the Autoplay tail. Artist spacing is restored afterwards by
 * [orderAutoplaySeedTail], which re-spaces the whole mix.
 */
internal fun <T> spreadThrough(body: List<T>, loved: List<T>, random: Random): List<T> {
    if (loved.isEmpty()) return body
    if (body.isEmpty()) return loved
    val share = body.size.toDouble() / loved.size
    val keyed = body.mapIndexed { index, item -> index.toDouble() to item } +
        loved.mapIndexed { index, item -> (index + random.nextDouble()) * share to item }
    // A stable sort keeps a body track ahead of a loved one on the same key, so the opener stays first.
    return keyed.sortedBy { it.first }.map { it.second }
}
