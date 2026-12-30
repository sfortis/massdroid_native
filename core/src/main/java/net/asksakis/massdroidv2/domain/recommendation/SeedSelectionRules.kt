package net.asksakis.massdroidv2.domain.recommendation

import androidx.annotation.VisibleForTesting
import kotlin.math.pow
import kotlin.math.roundToInt
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.SeedTrack

// How much Strictness may tilt the pick of the NON-primary seeds toward score.
// Weight spans 1.0 (lowest-scored in the cluster) to 1 + this (highest), so at
// Strictness 1.0 a top-scored seed is ~10x likelier than a bottom-scored one and
// at Strictness 0.0 the draw is uniform (the old plain shuffle).
//
// Why this exists: the pool is dominated by tracks played exactly ONCE (measured
// on a real 30-day history: 211 of 240 artists after dedupe, 88%, mean score
// 0.267 vs 0.703 for repeat-played ones). Those are overwhelmingly tracks the
// engine ITSELF queued and the user simply did not skip (78% of all plays are
// >=90% completions), so seeding from them uniformly makes each mix a mutation
// of the previous one. strictnessRankedPool already answers to Strictness, but
// it only decides the PRIMARY via varietyWindow; the other seeds used to be a
// plain shuffle over the whole pool, which is where the drift came from.
private const val SEED_WEIGHT_STRENGTH = 9.0

// Largest share of the seed pool the confirmed-taste query may take, reached at
// Strictness 1.0 and scaled linearly by Strictness (so 0.0 keeps the old
// recency-only pool exactly). Measured on a real 30-day history over 2000
// simulated mixes, non-primary seeds:
//
//   recency only, plain shuffle (old) : 88% played-once-only, mean score 0.319
//   recency only, weighted            : 82%                 , mean score 0.368
//   50/50 split, weighted             : 14%                 , mean score 1.255
//   confirmed only, weighted          :  0%                 , mean score 1.136
//
// The split beats BOTH extremes on score because it keeps the high-scoring recent
// tracks as well. Rotation does not suffer, it IMPROVES: distinct primary seeds
// over 500 mixes went 205 (recency only, 240-artist pool) -> 239 (split, 353) ->
// 288 (confirmed only, 428), because the recency window wastes most of its 600
// rows on repeats of the engine's own output.
private const val SEED_POOL_CONFIRMED_MAX_SHARE = 0.5

// How many of the newest clusters a family hop moves away from. It was the whole
// six-mix rotation window, which nearly always held every large family (rock,
// electronic), so a hop could only land on the one or two small families left.
// Measured on the S25 on 2026-11-20: 5 of 7 mixes anchored on goth, chill or
// metal, with "preferred=1" out of a pool of 276. The exact-genre rotation still
// uses the whole window.
private const val HOP_FAMILY_AVOID_DEPTH = 2

// Loved-track injection (comfort anchor). Discovery sets the share of the mix that is
// the user's own loved tracks: OWN_INJECT_MAX_FRACTION of the target at Discovery 0,
// 10% at Discovery 0.5, and none at Discovery 1 (owner, 2026-11-29). Every loved track
// that qualifies is placed in the mix (MixEngine.buildFromCandidates), so the share
// follows the mix length. The score floor for what qualifies comes from the Strictness
// slider (see lovedInjection), so a low Discovery does not fill the mix with
// weakly-liked filler.
private const val OWN_INJECT_MAX_FRACTION = 0.20

/**
 * Loved-track injection quota: how many of the user's own loved tracks a mix of [target]
 * tracks gets. Discovery tapers it from [OWN_INJECT_MAX_FRACTION] of [target] at
 * Discovery 0 to none at Discovery 1, so a 40-track mix gets twice as many as a 20-track
 * one. There is no floor (the old always-4 floor made high-Discovery mixes never fully
 * fresh), and it is never negative.
 */
@VisibleForTesting
internal fun seedTrackInjectCount(discovery: Double, target: Int): Int =
    ((1.0 - discovery) * OWN_INJECT_MAX_FRACTION * target).roundToInt().coerceAtLeast(0)

/**
 * Strictness re-ranks a RECENCY-ordered seed pool between recency (low = anything
 * recently played) and score (high = only most-loved):
 *   priority = strictness*scoreNorm + (1 - strictness)*recencyNorm
 * Replaces the old score-FLOOR, which did nothing on a well-rated library:
 * `ORDER BY score DESC LIMIT n` returned the same top-scored seeds at every
 * floor, so low and high Strictness produced identical mixes. [pool] must be
 * recency-descending (index 0 = most recent).
 */
@VisibleForTesting
internal fun strictnessRankedPool(pool: List<SeedTrack>, strictness: Double): List<SeedTrack> {
    if (pool.size <= 1) return pool
    val maxScore = pool.maxOf { it.score }
    val minScore = pool.minOf { it.score }
    val range = (maxScore - minScore).takeIf { it > 0.0 } ?: 1.0
    val lastIndex = (pool.size - 1).toDouble()
    val s = strictness.coerceIn(0.0, 1.0)
    return pool.withIndex().sortedByDescending { (index, seed) ->
        val scoreNorm = (seed.score - minScore) / range
        val recencyNorm = 1.0 - index / lastIndex
        s * scoreNorm + (1.0 - s) * recencyNorm
    }.map { it.value }
}

/**
 * Randomised order over [seeds] that leans on `score` as [strictness] rises.
 *
 * Weighted sampling WITHOUT replacement (Efraimidis-Spirakis): draw one uniform
 * per item and sort by `u^(1/w)`, which yields an order whose first element is
 * chosen with probability `w_i / sum(w)`, and so on down the list. At strictness
 * 0 every weight is 1.0, so this degrades exactly to a uniform shuffle.
 *
 * NOTE this only re-weights WITHIN the cluster it is handed. It cannot conjure
 * confirmed-taste seeds that the pool query never returned, and measured on a
 * real history that is the binding constraint: `getRecentSeedTracks` orders by
 * recency alone, so of ~739 artists with 3+ plays in the last 30 days only ~10
 * survive into the 600-row window. This helper moved once-only seeds 88% -> 79%;
 * closing the rest needs the POOL to carry confirmed taste, not a better draw.
 *
 * It stays a DRAW rather than a ranking on purpose: consecutive mixes must still
 * differ (that is what [strictnessRankedPool] plus rotation buys us), we only
 * want the passively-played tail to stop being as likely as a track the listener
 * actually returned to. See [SEED_WEIGHT_STRENGTH] for the measurement.
 */
@VisibleForTesting
internal fun strictnessWeightedOrder(
    seeds: List<SeedTrack>,
    strictness: Double,
    random: kotlin.random.Random
): List<SeedTrack> {
    if (seeds.size <= 1) return seeds
    val s = strictness.coerceIn(0.0, 1.0)
    if (s <= 0.0) return seeds.shuffled(random)
    // RANK, not min-max: `tracks.score` is long-tailed (a real cluster ran
    // -0.32..1.96 with the mass under 0.4), so a single high outlier flattened
    // min-max normalisation and left the top and bottom of the pool within 1.4x
    // of each other instead of the intended 10x. Ranking is outlier-proof.
    // Ties share the lowest rank of the tied run, so equal scores keep equal
    // weight and a flat cluster stays a uniform shuffle.
    val rankByScore = seeds.map { it.score }.distinct().sorted()
        .withIndex().associate { (i, score) -> score to i }
    val lastRank = (rankByScore.size - 1).takeIf { it > 0 } ?: return seeds.shuffled(random)
    // The key is drawn ONCE per seed and the materialised pairs are sorted:
    // sorting on a lambda that calls random() would re-roll the key on every
    // comparison, an inconsistent comparator that makes TimSort throw.
    return seeds
        .map { seed ->
            val scoreNorm = (rankByScore.getValue(seed.score)).toDouble() / lastRank
            val weight = 1.0 + s * SEED_WEIGHT_STRENGTH * scoreNorm
            seed to random.nextDouble().pow(1.0 / weight)
        }
        .sortedByDescending { it.second }
        .map { it.first }
}

/**
 * Rows of the seed pool reserved for confirmed taste (replayed tracks), scaled
 * linearly by [strictness] up to [SEED_POOL_CONFIRMED_MAX_SHARE].
 *
 * Strictness 0.0 MUST return 0: that is the contract that keeps the bottom of the
 * slider on the old recency-only pool, where the listener has asked for "what I
 * played lately", not "what I keep coming back to".
 */
@VisibleForTesting
internal fun confirmedPoolBudget(strictness: Double): Int {
    // NaN would reach roundToInt() and throw ("Cannot round NaN value"), taking
    // the whole mix build down; a broken slider value falls back to the safe,
    // pre-existing recency-only pool instead.
    val s = if (strictness.isNaN()) 0.0 else strictness.coerceIn(0.0, 1.0)
    return (RECENCY_POOL_LIMIT * s * SEED_POOL_CONFIRMED_MAX_SHARE).roundToInt()
}

/**
 * Variety window (count of top-ranked seeds the primary is drawn from) with NO
 * plateau: spans the whole tagged pool across 0..1 so the upper half of the
 * slider keeps changing the result (the old 0.66 full-rotation threshold made
 * every value >= 0.66 identical). variety 0 -> 1 (steadiest), 1 -> n (widest).
 */
@VisibleForTesting
internal fun varietyWindow(variety: Double, n: Int): Int =
    (1.0 + variety.coerceIn(0.0, 1.0) * (n - 1)).roundToInt().coerceIn(1, n)

/**
 * Whether a seed that shares only the broad family with the primary is still
 * close enough to seat in its cluster: it shares an exact genre with the primary,
 * or one of its genres is adjacent to one of the primary's in [adjacencyKeys]
 * (see [adjacencyByKey]). [primaryKeys] are the primary's [genreKeys], computed
 * once by the caller rather than once per seed.
 *
 * The family alone was too broad. Anchored on Toundra (post-rock, post-metal),
 * the "metal" family seated Nachtmystium (black metal), and the mix filled with
 * black metal that the listener skipped.
 */
internal fun seedNearPrimaryGenre(
    seedGenres: List<String>,
    primaryKeys: Set<String>,
    adjacencyKeys: Map<String, Set<String>>
): Boolean {
    val seedKeys = genreKeys(seedGenres)
    if (seedKeys.any { it in primaryKeys }) return true
    return seedKeys.any { key -> adjacencyKeys[key].orEmpty().any { it in primaryKeys } }
}

/**
 * The chosen primary with its cluster, and the candidates passed over with their
 * coherent seed counts.
 */
internal data class PrimaryPick<T, C>(val primary: T, val cluster: C, val rejected: List<Pair<T, Int>>)

/**
 * Takes the first of [candidates], in their drawn order, whose cluster
 * ([clusterOf]) holds at least [minSeeds] coherent seeds ([coherentSeeds]). When
 * none reaches it, the one with the most coherent seeds is taken, the earliest on
 * a tie, so a library with only small scenes still gets a mix. Each cluster is
 * built once. [candidates] must not be empty.
 */
internal fun <T, C> pickCoherentPrimary(
    candidates: List<T>,
    minSeeds: Int,
    clusterOf: (T) -> C,
    coherentSeeds: (C) -> Int
): PrimaryPick<T, C> {
    val tried = mutableListOf<Triple<T, C, Int>>()
    for (candidate in candidates) {
        val cluster = clusterOf(candidate)
        val count = coherentSeeds(cluster)
        if (count >= minSeeds) return PrimaryPick(candidate, cluster, tried.map { it.first to it.third })
        tried += Triple(candidate, cluster, count)
    }
    val best = tried.maxBy { it.third }
    return PrimaryPick(best.first, best.second, tried.filter { it !== best }.map { it.first to it.third })
}

/**
 * Cluster membership. ONE rule: a seed belongs to the mix when it IS the same
 * kind of music as the primary, i.e. their dominant families match.
 *
 * This replaced a two-part rule (at least one shared exact tag, vetoed on
 * disjoint families) that ran in parallel with a seed-union envelope on the
 * candidate side. Two half-rules let a multi-family primary bridge two worlds:
 * anchored on `Ronan [house, chillout, lounge]`, the cluster admitted both
 * house acts and bossa-cover acts, and the mix came out as french house next to
 * lounge standards. Measured on the real library, 90% of primaries still find
 * 8+ same-family seeds; the rest get a smaller cluster, which the pool wideners
 * now cover.
 *
 * When the primary carries no mapped family at all there is nothing to compare,
 * so membership falls back to a plain shared exact tag.
 */
@VisibleForTesting
internal fun seedJoinsCluster(
    seedGenres: List<String>,
    primaryGenres: List<String>,
    primaryFamily: String?
): Boolean {
    if (primaryFamily == null) {
        // MusicBrainz tags on one side and stored genres on the other: by key.
        val primaryKeys = genreKeys(primaryGenres)
        return seedGenres.any { genreKey(it) in primaryKeys }
    }
    return dominantFamily(seedGenres) == primaryFamily
}

/**
 * Word-level genre tokens for the LOOSE candidate gate ("indie rock" -> indie,
 * rock). Short tokens ("of", "nu") and connectors ("and": "drum and bass" must
 * not match "rhythm and blues") are noise and dropped.
 */
/**
 * Only a `library://` artist can seed discovery: Music Assistant answers
 * `similar_artists` for library items (24-25 each, measured) and returns
 * **nothing at all** for provider items, because the provider path needs
 * `ProviderFeature.SIMILAR_ARTISTS` and Deezer does not implement it.
 *
 * That matters because the library is a small slice of what gets listened to:
 * of the artists eligible to seed a mix here, 524 are library and 1526 are
 * provider-only, so a cluster picked purely on genre averages about two
 * productive seeds out of eight. One unlucky cluster (all provider but a single
 * artist) yielded 25 similar artists and an 8-track "mix".
 *
 * So within the cluster the genre rules already chose, the seeds that can
 * actually produce are moved to the front. This changes NOTHING about which
 * cluster a mix is about, only which of its members are asked.
 */
@VisibleForTesting
internal fun productiveFirst(seeds: List<SeedTrack>): List<SeedTrack> {
    val (productive, rest) = seeds.partition { it.artistUri.startsWith(LIBRARY_URI_PREFIX) }
    return productive + rest
}

/**
 * Does this track qualify as a seed for a Genre Radio on [target]?
 *
 * The ARTIST's genres decide whenever we have them; a track's own genres are
 * consulted only for artists we know nothing about. Track genres are raw
 * provider metadata and routinely wrong at the item level: one Ist Ist track
 * carries a stray "disco" tag, and seeding a disco radio on a post-punk band
 * put its darkwave similars at the front of the queue. An artist tagged `post
 * punk, new wave` is not a disco act, whatever one of their tracks claims.
 */
@VisibleForTesting
internal fun seedMatchesGenre(artistGenres: List<String>, trackGenres: List<String>, target: String): Boolean {
    val source = artistGenres.ifEmpty { trackGenres }
    // [target] comes from a tile, a shortcut or a car browse id and the source from
    // the database, so they are matched by key rather than by spelling.
    val targetKey = genreKey(target)
    return source.any { genreKey(it) == targetKey }
}

/**
 * Whether THIS mix moves to a different genre family than the recent ones.
 * Variety is the PROBABILITY of hopping, drawn once per mix.
 *
 * It used to be a threshold (hop only at Variety >= 0.66), which turned the
 * knob into a cliff: at 0.52 every mix was pinned to the recent family, and
 * combined with the exact-genre freshness rule ("same family, but a sub-genre
 * unused for six mixes") the candidate primaries collapsed from 97 to 1. Two
 * consecutive mixes then anchored on the same cluster and shared a third of
 * their artists. As a probability the knob is smooth, and the extremes still
 * mean exactly what they did: 0 never hops, 1 always does.
 */
@VisibleForTesting
internal fun shouldHopFamily(variety: Double, random: kotlin.random.Random): Boolean =
    random.nextDouble() < variety.coerceIn(0.0, 1.0)

/**
 * The track a loved-track injection puts in the mix. It carries the artist's URI
 * and own name, so the artist cooldown records an injected library artist the
 * same way as any other (see [artistCooldownKeys]); with the name alone, two
 * library artists of the same name would share a cooldown again.
 */
internal fun lovedInjectionTrack(seed: SeedTrack): Track {
    val uri = seed.trackUri
    val ref = MediaUri.parse(uri)
    return Track(
        itemId = ref?.itemId ?: uri,
        provider = ref?.provider.orEmpty(),
        name = seed.trackName,
        uri = uri,
        artistNames = seed.artistName,
        artistUri = seed.artistUri.ifBlank { null },
        primaryArtistName = seed.artistName
    )
}

/**
 * The genre families a family hop moves away from: those of the
 * [HOP_FAMILY_AVOID_DEPTH] newest clusters in [recentClusters], which is ordered
 * oldest first. Older clusters still count for the exact-genre rotation.
 */
@VisibleForTesting
internal fun hopAvoidedFamilies(recentClusters: List<Set<String>>): Set<String> =
    genreFamilies(recentClusters.takeLast(HOP_FAMILY_AVOID_DEPTH).flatten())

/**
 * Is this candidate primary what the mix is looking for?
 *
 * Only ever asked with [hop] true, i.e. "give me a different family than the
 * recent mixes". The `hop = false` arm exists for the tests that pin it, but
 * the caller no longer uses it: preferring the RECENT family was what pinned
 * half of all mixes to rock, since that family holds prog, shoegaze, post-punk,
 * garage and dream pop and staying in it is not staying in a sound. Rotation
 * inside a family is handled per genre instead, which is fine-grained enough to
 * drift without whiplash.
 *
 * With no recent families there is no preference (returns false), so the caller
 * falls back to the plain fresh pool.
 */
@VisibleForTesting
internal fun prefersCandidateFamily(
    candidateFamilies: Set<String>,
    recentFamilies: Set<String>,
    hop: Boolean,
): Boolean {
    if (recentFamilies.isEmpty()) return false
    val sharesRecentFamily = candidateFamilies.any { it in recentFamilies }
    return if (hop) !sharesRecentFamily else sharesRecentFamily
}
