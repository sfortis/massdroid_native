package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import net.asksakis.massdroidv2.data.musicbrainz.MusicBrainzGenreResolver
import net.asksakis.massdroidv2.domain.recommendation.SeedTrackMixGenerator.Recency
import net.asksakis.massdroidv2.domain.recommendation.SeedTrackMixGenerator.Tuning
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.SeedTrack
import net.asksakis.massdroidv2.util.MILLIS_PER_DAY

private const val TAG = "SeedTrackMix"

private const val SEED_ANCHOR_MAX = 3
private const val SEED_LOOKBACK_DAYS = 30

/**
 * Score a track must reach before it may SEED a mix.
 *
 * A track played once and never returned to settles at 0.28 (2695 of them on a
 * real library, 74% of everything played in a month), so with no floor the
 * engine's own output became its input: eight Guts tracks, each played exactly
 * once because a previous mix served them, made him a primary seed and produced
 * a 33-track hip hop mix for a listener whose history is 6125 electronic plays
 * and 8 abstract-hip-hop ones.
 *
 * Set just above that 0.28 so a single passive play cannot seed, while a replay,
 * a like, or a full listen still can. Measured effect on the pool: 2192 eligible
 * artists -> 688, which is still ~86x the eight seeds a mix needs.
 */
private const val SEED_MIN_SCORE = 0.30
private const val SEED_MIN_LISTENED_MS = 30_000L

// Recency-ordered candidate pool that Strictness re-ranks toward score. Larger
// than the old top-by-score limit so low Strictness has genuinely-recent (not
// just top-scored) tracks to draw from.
//
// This is the ROTATION budget: the primary seed (and therefore the genre world
// of the whole mix) is drawn from here. At 150 rows a real 30-day history
// collapsed to ~85 artists and only ~19 distinct anchor genres, so consecutive
// mixes kept landing on the same handful of clusters. At 600 the same history
// yields ~226 artists across ~37 anchors. The query cost is flat (~21 ms either
// way; the 30-day GROUP BY dominates), so the width is essentially free.
internal const val RECENCY_POOL_LIMIT = 600

// Plays (all time) that make a track count as confirmed taste rather than a play
// the listener merely sat through. Two is deliberately low: on a real history it
// already yields ~428 distinct artists, so the pool stays wide enough to rotate.
private const val SEED_CONFIRMED_MIN_PLAYS = 2
private const val GENRE_SEED_LOOKBACK_DAYS = 365
private const val GENRE_SEED_POOL_LIMIT = 250

// Variety knob -> genre movement between consecutive mixes. Below this the next
// mix STAYS in the recent genre family (drifting the sub-genre via exactFresh:
// deep house -> techno -> nu-disco), avoiding whiplash to unrelated genres.
// At/above it the mix is allowed to HOP to a different family (exploration).
// This replaces the old always-on family-hop that jumped e.g. deep house ->
// hard rock every run.
// A rotation preference is dropped only at a genuine dead end. The failure it
// guards against was a SINGLE surviving candidate, which handed back the same
// cluster twice in a row; two or more is already a real choice. Set higher (5)
// at first, it threw away valid hops: a mix asking for a different family had
// four candidates, lost them to the net, and landed on the recent family again.
private const val PRIMARY_PREFERENCE_MIN = 2

// The fewest coherent seeds (the primary, the seeds sharing its genre and the
// adjacent ones) a primary needs before a mix is built around it. A primary below
// it is passed over for the next one in the drawn order. On the S25 on 2026-11-25
// and 26, coherent clusters held either at most 2 seeds (Toundra, The Cinematic
// Orchestra, whose mix fell back to loved injections and off-family tracks) or 6
// and more, so any floor from 3 to 6 separates them.
internal const val MIN_COHERENT_SEEDS = 4

// How many passed-over primaries the coherence floor log names.
private const val LOGGED_REJECTED_PRIMARIES = 5

// Strictness knob -> minimum effective (time-faded) track score a seed must
// have. At 1.0 only "loved" tracks (score > 0.5) qualify; at 0.0 any track
// whose score is not negative (score >= 0).
private const val STRICTNESS_MAX_SCORE = 0.5

// If the strict score filter leaves too small a pool, relax to score >= 0 so a
// mix can still be built (cold-start / lightly-rated libraries).
private const val SEED_POOL_RELAX_MIN = 6
private const val LOVED_INJECT_POOL_LIMIT = 600

// The score an injected loved track carries. The engine places loved tracks instead of
// ranking them, so it only orders them among themselves in the Autoplay tail.
private const val OWN_INJECT_SCORE = 0.5

// Rediscovery bias applied to the loved-injection pool (see rediscoveryOrder).
private const val REDISCOVERY_JITTER_MIN = 0.5
private const val REDISCOVERY_JITTER_SPAN = 1.0

/**
 * The listener's own tracks in a seed-track mix: the seeds it starts from, picked from the play
 * history, and the loved tracks that are placed in it.
 */
class SeedTrackSelector @Inject constructor(
    private val playHistoryRepository: PlayHistoryRepository,
    private val musicBrainzGenreResolver: MusicBrainzGenreResolver
) {
    // The user's OWN loved tracks (score at least the Strictness floor) that are
    // genre-coherent with the mix, sampled and capped to [count]. These are real
    // played URIs, injected directly (not via similars) as comfort anchors, and the
    // engine places every one of them in the mix. Excludes recent-mix tracks so the
    // anchors rotate.
    @Suppress("LongParameterList")
    suspend fun lovedInjection(
        coherentGenres: Set<String>,
        coreFamilies: Set<String>,
        count: Int,
        mixSeed: Long,
        recency: Recency,
        strictness: Double
    ): List<CandidateTrack> {
        val since = System.currentTimeMillis() - GENRE_SEED_LOOKBACK_DAYS * MILLIS_PER_DAY
        // Floor derives from the Strictness slider, matching the seed threshold
        // (strictness * STRICTNESS_MAX_SCORE). A low Discovery therefore reserves
        // a slice for genuinely loved tracks, not weakly-liked (score ~0.1) filler.
        val minScore = strictness * STRICTNESS_MAX_SCORE
        val raw = querySeedTracks(since, minScore, LOVED_INJECT_POOL_LIMIT)
        val notRecent = raw.filter {
            it.trackUri.isNotBlank() &&
                it.trackUri !in recency.recentMixTrackUris &&
                !recency.blockedArtists.blocksArtist(it.artistUri, it.artistName) &&
                // A loved track skipped lately is out too, like any other candidate.
                !recency.excludesTrack(it.trackUri, it.artistName, it.trackName)
        }
        // Same gate as the discovery candidates, on the same data: the artist's
        // weight-ordered artist tags. Judging on the DB's track genres let an
        // indie-rock favourite into an electronic mix on a stray "dance" track
        // tag. Dedupe first (the gate is per artist, so it is decided once) and
        // stop as soon as the quota is filled instead of scanning the whole pool.
        // The SAME family the candidate gate uses (the primary's dominant one),
        // not every family present in the primary's tags: the primary `Mentol
        // [house, blues, deep house]` has a stray "blues", and taking families
        // from all of its tags opened blues and, through adjacency, soul and
        // jazz, which put a soul ballad in a french-electro mix.
        val envelopeTokens = genreTokens(coherentGenres)
        val envelopeFamilies = withAdjacentFamilies(coreFamilies)
        // The engine places every loved track it is given, so the artists of the last mixes
        // go to the back of the queue here; otherwise the same few would return in every mix
        // of a genre. They are not excluded, only tried last.
        val shuffled = lovedByArtistCooldown(
            rediscoveryOrder(dedupeByArtist(notRecent), kotlin.random.Random(mixSeed)),
            recency.recentArtistWindows
        )
        val picked = mutableListOf<SeedTrack>()
        var scanned = 0
        for (row in shuffled) {
            if (picked.size >= count) break
            scanned++
            val genres = injectionGenres(row)
            if (coherentGenres.isEmpty() || genreGatePasses(genres, envelopeFamilies, envelopeTokens)) {
                picked += row
            }
        }
        Log.d(TAG, "loved-inject: want=$count scanned=$scanned/${shuffled.size} -> injected ${picked.size}")
        return picked.map { seed ->
            CandidateTrack(
                track = lovedInjectionTrack(seed),
                score = OWN_INJECT_SCORE,
                source = CandidateSource.OWN_LOVED,
                origin = "loved injection"
            )
        }
    }

    /**
     * Rediscovery bias for the comfort slice: among tracks you like, favour the
     * ones you have NOT heard in a while, so the injected anchors are forgotten
     * favourites rather than the same handful on repeat (the library holds ~579
     * loved tracks untouched for 60+ days). The age weight is logarithmic and
     * multiplied by a per-run random factor, so a much older track usually wins
     * but consecutive mixes still differ.
     */
    private fun rediscoveryOrder(pool: List<SeedTrack>, random: kotlin.random.Random): List<SeedTrack> {
        val now = System.currentTimeMillis()
        // The weight is drawn ONCE per track and sorted on the materialised
        // pairs: `sortedByDescending { random... }` would re-roll the key on
        // every comparison, which is an inconsistent comparator (TimSort throws
        // on a list this size).
        return pool
            .map { seed ->
                val ageDays = ((now - seed.lastPlayedAt).coerceAtLeast(0L)) / MILLIS_PER_DAY.toDouble()
                val jitter = REDISCOVERY_JITTER_MIN + random.nextDouble() * REDISCOVERY_JITTER_SPAN
                seed to kotlin.math.ln(1.0 + ageDays) * jitter
            }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    // Genres an injected loved track is judged by: the DB's artist genres (what
    // MA reported for the artist), falling back to the track's own genres. Both
    // are unordered sets, so they are reordered by family frequency before the
    // first mapped family decides.
    private suspend fun injectionGenres(row: SeedTrack): List<String> =
        musicBrainzGenres(listOf(row))[normalizeArtistKey(row.artistName)]
            ?: orderByFamilyFrequency(row.artistGenres.ifEmpty { row.genres })

    // Variety knob -> how many of the most-recent tracks stay as stable anchors.
    private fun seedAnchorCount(tuning: Tuning): Int =
        ((1.0 - tuning.variety) * SEED_ANCHOR_MAX).roundToInt().coerceIn(0, SEED_ANCHOR_MAX)

    // Pick a cluster of seeds that are the same kind of music as a per-run
    // rotated primary (see seedJoinsCluster). Variety comes from WHICH primary
    // is picked; coherence from the single family rule. Falls back to a plain
    // sampled rotation when there is no genre data to anchor a cluster.
    /**
     * Chosen seeds, the tight genre envelope ([coherentGenres]: the primary's
     * genres, which keep the loved injection coherent), and [coreFamilies]:
     * what the mix IS, which is the PRIMARY's dominant family.
     *
     * Deriving it from every seed's family is what let one seed's side-tag open
     * a foreign family (a lounge cluster where only `Klub Rider` carried a
     * secondary "electronic" tag admitted trance and IDM), and a multi-family
     * primary merge two worlds. Cluster and gate now answer to the same family.
     */
    data class SeedSelection(
        val seeds: List<SeedTrack>,
        val coherentGenres: Set<String>,
        val coreFamilies: Set<String> = emptySet(),
        /**
         * What to call this mix for the user, e.g. "post punk". [coherentGenres]
         * cannot answer that: it is a Set, so it has lost the weight order that
         * makes the primary's first tag the meaningful one.
         */
        val clusterLabel: String? = null
    )

    /**
     * Cluster coherence genres per seed: MusicBrainz first, then the DB's artist
     * genres, then the track's own tags.
     *
     * MusicBrainz leads because `artist_genres` is written by NAME across every
     * uri an artist has, so two artists sharing a name MERGE there: the rock Jack
     * White carries techno, the pop Annie carries black metal, and a seed picked
     * on that lands in the wrong cluster. MusicBrainz is keyed per entity, so it
     * keeps them apart - provided the entity was identified correctly in the
     * first place, which is why the resolver disambiguates by recording rather
     * than by name alone.
     *
     * `artist_genres` is a UNION of everything MA ever reported for the artist,
     * unordered, so it is reordered by family frequency before anything reads
     * "the first tag" (see [orderByFamilyFrequency]) - the tag that decides the
     * cluster must be the one the artist's body of tags actually points at, not
     * whichever landed first alphabetically. The candidate gate reads the same
     * source, so seeds and candidates are judged on the same data.
     */
    private suspend fun coherenceGenreMap(pool: List<SeedTrack>): Map<String, List<String>> {
        val mb = musicBrainzGenres(pool)
        val map = HashMap<String, List<String>>(pool.size)
        for (seed in pool) {
            map[seed.trackUri] = mb[normalizeArtistKey(seed.artistName)]
                ?: orderByFamilyFrequency(seed.artistGenres.ifEmpty { seed.genres }.map { normalizeGenre(it) })
        }
        return map
    }

    /**
     * MusicBrainz genres for these artists, from cache only, keyed by
     * [normalizeArtistKey]. Weight-ordered as MusicBrainz reports them, so
     * unlike the DB fallback they need no family-frequency reordering.
     */
    private suspend fun musicBrainzGenres(seeds: List<SeedTrack>): Map<String, List<String>> =
        try {
            val refs = seeds.map { MusicBrainzGenreResolver.ArtistRef(it.artistName, it.artistMbid) }
            val byKey = musicBrainzGenreResolver.cachedGenresFor(refs)
            // Re-key to the artist so callers do not need to know whether the
            // entry was stored under an id or a name.
            seeds.mapNotNull { seed ->
                val key = seed.artistMbid?.takeIf { it.isNotBlank() }
                    ?: seed.artistName.trim().lowercase()
                byKey[key]?.let { normalizeArtistKey(seed.artistName) to it }
            }.toMap()
        } catch (e: CancellationException) {
            // A cancelled build must stop, not carry on with an empty answer.
            throw e
        } catch (_: Exception) {
            emptyMap()
        }

    suspend fun selectSeedTracks(
        tuning: Tuning,
        random: kotlin.random.Random,
        recency: Recency
    ): SeedSelection {
        val since = System.currentTimeMillis() - SEED_LOOKBACK_DAYS * MILLIS_PER_DAY
        val ranked = strictnessRankedPool(querySeedPool(since, tuning.strictness), tuning.strictness)
        // Blocked artists are dropped HERE, before a primary is chosen, not later
        // when the seed list is assembled. Filtering afterwards removed the blocked
        // artist but kept the cluster built around them: their genres still became
        // the envelope the whole mix was gated on, so blocking an artist did not
        // stop mixes that sound like them.
        val blocked = recency.blockedArtists
        val pool = if (blocked.isEmpty()) ranked
        else ranked.filterNot { blocked.blocksArtist(it.artistUri, it.artistName) }
        val byArtist = dedupeByArtist(pool)
        if (byArtist.size <= SEED_COUNT) return SeedSelection(byArtist, emptySet())

        val genresBySeed = coherenceGenreMap(byArtist)
        fun coherenceGenres(seed: SeedTrack): Set<String> = genresBySeed[seed.trackUri].orEmpty().toSet()

        val tagged = byArtist.filter { coherenceGenres(it).isNotEmpty() }
        if (tagged.isEmpty()) {
            val anchorCount = seedAnchorCount(tuning)
            val anchors = byArtist.take(anchorCount)
            val sampled = byArtist.drop(anchorCount).shuffled(random).take(SEED_COUNT - anchorCount)
            return SeedSelection(anchors + sampled, emptySet())
        }
        // The primary must have a family of its own: it is what the cluster and
        // the gate are both anchored on, so anchoring on an artist tagged only
        // "instrumental / soundtrack / lo fi" (mood and format tags, deliberately
        // unmapped) would leave the gate with nothing to filter by and produce
        // the one genuinely ungated mix. 99.5% of tagged artists qualify; if a
        // library has none at all we keep the old behaviour rather than refuse.
        val describable = tagged.filter { dominantFamily(genresBySeed[it.trackUri].orEmpty()) != null }
            .ifEmpty { tagged }
        // The anchor floor. A family may carry a whole mix only when it holds a
        // real share of the listening (or has organic plays vouching for it);
        // fringe families exist in this pool largely as residue of earlier mixes,
        // and the Variety rotation actively steers INTO them because the family
        // least played recently is by definition the "freshest". That is how a
        // listener with 0.5% hip hop got a full hip hop mix anchored on Guts.
        // The floor never empties the pool: if nothing qualifies, it steps aside.
        val anchorable = if (recency.anchorFamilies.isEmpty()) {
            describable
        } else {
            describable.filter { seed ->
                dominantFamily(genresBySeed[seed.trackUri].orEmpty()) in recency.anchorFamilies
            }.ifEmpty {
                Log.d(TAG, "anchor floor left no seeds, falling back to the whole pool")
                describable
            }.also {
                if (it.size != describable.size) {
                    Log.d(TAG, "anchor floor: ${it.size}/${describable.size} seeds may anchor")
                }
            }
        }
        // Variety biases WHICH primary we anchor on: low variety restricts it to
        // the top-ranked seeds (steadier), high variety draws from the whole
        // tagged pool. varietyWindow spans the full 0..1 range (no plateau).
        val primaryPool = anchorable.take(varietyWindow(tuning.variety, anchorable.size))
        // Genre movement. exactFresh always rotates the sub-genre (avoid the
        // exact genres of recent mixes) so we never lock onto one thing; on top
        // of that, Variety is the probability that this mix leaves the families
        // of the last two seed-track mixes that reached the queue with a cluster
        // (see hopAvoidedFamilies). The preference is honoured only while it
        // still leaves a real choice: with fewer than PRIMARY_PREFERENCE_MIN options
        // the two rules have narrowed the field to a near-deterministic pick, so
        // we drop the family preference (then exact freshness, then the whole
        // window) rather than hand back the same cluster as last time.
        // Rotation is per GENRE: a primary whose genres all appeared in recent
        // mixes is skipped, so consecutive mixes move even inside one family
        // (deep house -> techno -> nu disco).
        //
        // Families are far too coarse to rotate on. "rock" holds prog, shoegaze,
        // post-punk, garage and dream pop, so staying in it is not staying in a
        // sound - yet the old rule actively PREFERRED the recent family whenever
        // the variety dice said "no hop", which was half the time. Measured over
        // 23 mixes: 11 landed in rock and the listener saw "alternative" again
        // and again. Variety now only ever pushes AWAY, never back.
        val recentFamilies = hopAvoidedFamilies(recency.recentClusters)
        val hop = shouldHopFamily(tuning.variety, random)
        // The recent clusters are persisted and the seed genres may come from
        // MusicBrainz, so the two are compared by key, not by spelling.
        val recentClusterKeys = genreKeys(recency.recentClusters.flatten())
        val exactFresh = primaryPool.filter { seed ->
            coherenceGenres(seed).none { genreKey(it) in recentClusterKeys }
        }
        val preferred = if (hop) {
            exactFresh.filter { seed ->
                prefersCandidateFamily(genreFamilies(coherenceGenres(seed)), recentFamilies, hop = true)
            }
        } else {
            exactFresh
        }
        val freshPool = when {
            preferred.size >= PRIMARY_PREFERENCE_MIN -> preferred
            exactFresh.size >= PRIMARY_PREFERENCE_MIN -> exactFresh
            else -> primaryPool
        }
        // The primaries are tried in the drawn order: the first whose coherent
        // cluster reaches MIN_COHERENT_SEEDS anchors the mix (see pickCoherentPrimary).
        val adjacencyKeys = genreAdjacencyKeys()
        val pick = pickCoherentPrimary(
            freshPool.ifEmpty { primaryPool }.shuffled(random),
            MIN_COHERENT_SEEDS,
            clusterOf = { clusterAround(it, byArtist, genresBySeed, adjacencyKeys) },
            coherentSeeds = { it.coherentSeeds }
        )
        if (pick.rejected.isNotEmpty()) {
            Log.d(
                TAG,
                "coherence floor: ${pick.rejected.size} primaries under $MIN_COHERENT_SEEDS seeds passed over (" +
                    pick.rejected.take(LOGGED_REJECTED_PRIMARIES)
                        .joinToString { (seed, n) -> "'${seed.artistName}' $n" } + ")"
            )
        }
        val primary = pick.primary
        val cluster = pick.cluster
        val primaryGenres = cluster.primaryGenres
        val primaryFamily = cluster.primaryFamily
        val sameGenre = cluster.sameGenre
        val adjacentFamily = cluster.adjacentFamily
        val refused = cluster.refused
        // The primary keeps its uniform draw from the (already score-ranked and
        // variety-windowed) freshPool, because rotating the anchor is the whole
        // point of Variety. The remaining seeds are where Strictness had no say
        // at all, so they are drawn score-weighted instead of plain-shuffled,
        // then ordered so the ones that can actually produce candidates come
        // first (see productiveFirst).
        fun seated(list: List<SeedTrack>) =
            productiveFirst(strictnessWeightedOrder(list, tuning.strictness, random))
        val ordered = listOf(primary) + seated(sameGenre) + seated(adjacentFamily)
        val result = ordered.take(SEED_COUNT)
        Log.d(
            TAG,
            "cluster around '${primary.artistName}' (${primaryGenres.joinToString("/")}" +
                "${primaryFamily?.let { " -> $it" }.orEmpty()}): ${result.size} seeds " +
                "(${sameGenre.size} share its genre, ${adjacentFamily.size} adjacent, " +
                "${refused.size} family-only refused; " +
                "hop=$hop preferred=${preferred.size} exactFresh=${exactFresh.size} " +
                "pool=${primaryPool.size} -> picked from ${freshPool.size})"
        )
        // Both the loved injection and the candidate gate answer to the primary:
        // the injection to its exact genres (tight), the gate to its dominant
        // family.
        return SeedSelection(
            result,
            primaryGenres.toSet(),
            setOfNotNull(primaryFamily),
            mixLabel(result.map { genresBySeed[it.trackUri].orEmpty() }, primaryFamily)
        )
    }

    /**
     * The seeds of [byArtist] that may join a cluster around [primary], split as the
     * mix seats them.
     *
     * Seeds sharing the primary's exact genre are seated before the ones that only
     * share its family, because only eight seeds survive and the family is far too
     * broad to spend them on: an anchor on post rock filled seven of its eight seats
     * with indie and produced a mix with two post-rock tracks in it. A family-only
     * seed is seated only when one of its genres is adjacent to one of the
     * primary's; the rest are refused even when the cluster ends up short of
     * SEED_COUNT (see [seedNearPrimaryGenre]).
     */
    private fun clusterAround(
        primary: SeedTrack,
        byArtist: List<SeedTrack>,
        genresBySeed: Map<String, List<String>>,
        adjacencyKeys: Map<String, Set<String>>
    ): SeedCluster {
        val primaryGenres = genresBySeed[primary.trackUri].orEmpty()
        val primaryFamily = dominantFamily(primaryGenres)
        val others = byArtist.filter { seed ->
            seed.trackUri != primary.trackUri &&
                seedJoinsCluster(genresBySeed[seed.trackUri].orEmpty(), primaryGenres, primaryFamily)
        }
        val (sameGenre, widerFamily) = partitionByExactGenre(others, primaryGenres) {
            genresBySeed[it.trackUri].orEmpty()
        }
        val primaryKeys = genreKeys(primaryGenres)
        val (adjacentFamily, refused) = widerFamily.partition { seed ->
            seedNearPrimaryGenre(genresBySeed[seed.trackUri].orEmpty(), primaryKeys, adjacencyKeys)
        }
        return SeedCluster(primaryGenres, primaryFamily, sameGenre, adjacentFamily, refused)
    }

    private class SeedCluster(
        val primaryGenres: List<String>,
        val primaryFamily: String?,
        val sameGenre: List<SeedTrack>,
        val adjacentFamily: List<SeedTrack>,
        val refused: List<SeedTrack>
    ) {
        /** The primary plus the seeds that may be seated around it. */
        val coherentSeeds: Int get() = 1 + sameGenre.size + adjacentFamily.size
    }

    /** The genre adjacency map by [genreKey]; empty when it cannot be read. */
    private suspend fun genreAdjacencyKeys(): Map<String, Set<String>> = try {
        adjacencyByKey(playHistoryRepository.getGenreAdjacencyMap())
    } catch (e: CancellationException) {
        // A cancelled build must stop, not carry on with an empty answer.
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "genre adjacency failed: ${e.message}")
        emptyMap()
    }

    /**
     * The seed candidate pool: a confirmed-taste slice (tracks replayed at least
     * [SEED_CONFIRMED_MIN_PLAYS] times) plus a recency slice, budgeted by
     * Strictness. See [SEED_POOL_CONFIRMED_MAX_SHARE] for the measurements.
     *
     * Recency always fills whatever the confirmed query could not supply, so a
     * new user with no replay history gets exactly the old recency-only pool
     * rather than an empty mix.
     */
    private suspend fun querySeedPool(sinceMs: Long, strictness: Double): List<SeedTrack> {
        val confirmedBudget = confirmedPoolBudget(strictness)
        val confirmed =
            if (confirmedBudget <= 0) emptyList()
            else queryConfirmedSeedTracks(sinceMs, confirmedBudget)
        val recent = queryRecentSeedTracks(sinceMs, RECENCY_POOL_LIMIT - confirmed.size)
        // A track can sit in both slices; the confirmed copy wins so the budget
        // is not silently spent twice on the same row.
        val taken = confirmed.mapTo(mutableSetOf()) { it.trackUri }
        val merged = confirmed + recent.filter { taken.add(it.trackUri) }
        Log.d(
            TAG,
            "seed pool: ${merged.size} (confirmed ${confirmed.size}/$confirmedBudget " +
                "+ recent ${merged.size - confirmed.size}, strictness $strictness)"
        )
        return merged
    }

    private suspend fun queryRecentSeedTracks(sinceMs: Long, limit: Int): List<SeedTrack> =
        if (limit <= 0) emptyList() else try {
            playHistoryRepository.getRecentSeedTracks(
                sinceMs, SEED_MIN_LISTENED_MS, SEED_MIN_SCORE, limit
            )
        } catch (e: CancellationException) {
            // A cancelled build must stop, not carry on with an empty answer.
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "getRecentSeedTracks failed: ${e.message}")
            emptyList()
        }

    private suspend fun queryConfirmedSeedTracks(sinceMs: Long, limit: Int): List<SeedTrack> =
        try {
            playHistoryRepository.getConfirmedSeedTracks(
                sinceMs,
                SEED_MIN_LISTENED_MS,
                SEED_CONFIRMED_MIN_PLAYS,
                limit
            )
        } catch (e: CancellationException) {
            // A cancelled build must stop, not carry on with an empty answer.
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "getConfirmedSeedTracks failed: ${e.message}")
            emptyList()
        }

    // Seeds for Genre Radio: the user's own well-listened tracks tagged with the
    // chosen genre (longer lookback, since the user may not have played it
    // recently). Genre is fixed, so every seed is in-genre.
    suspend fun selectGenreSeedTracks(
        genre: String,
        tuning: Tuning,
        random: kotlin.random.Random
    ): List<SeedTrack> {
        val since = System.currentTimeMillis() - GENRE_SEED_LOOKBACK_DAYS * MILLIS_PER_DAY
        // Relax on the IN-GENRE count (a strict score may leave plenty overall
        // but few in this genre).
        val inGenre = fetchSeedPool(since, GENRE_SEED_POOL_LIMIT, tuning) { pool ->
            pool.filter { row -> seedMatchesGenre(row.artistGenres, row.genres, genre) }
        }
        return dedupeByArtist(inGenre).shuffled(random).take(SEED_COUNT)
    }

    // Fetch the seed pool at the Strictness-derived score floor, then apply
    // [shape] (identity for Smart Mix, genre filter for Genre Radio). If the
    // shaped pool is too small and the floor was non-zero, retry at score >= 0
    // so a mix can still be built for lightly-rated libraries.
    private suspend fun fetchSeedPool(
        sinceMs: Long,
        limit: Int,
        tuning: Tuning,
        shape: (List<SeedTrack>) -> List<SeedTrack>
    ): List<SeedTrack> {
        val minScore = tuning.strictness * STRICTNESS_MAX_SCORE
        val strict = shape(querySeedTracks(sinceMs, minScore, limit))
        if (strict.size >= SEED_POOL_RELAX_MIN || minScore <= 0.0) return strict
        Log.d(TAG, "strict pool ${strict.size} (minScore=$minScore), relaxing to score>=0")
        return shape(querySeedTracks(sinceMs, 0.0, limit))
    }

    private suspend fun querySeedTracks(sinceMs: Long, minScore: Double, limit: Int): List<SeedTrack> =
        try {
            playHistoryRepository.getSeedTracks(sinceMs, SEED_MIN_LISTENED_MS, minScore, limit)
        } catch (e: CancellationException) {
            // A cancelled build must stop, not carry on with an empty answer.
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "getSeedTracks failed: ${e.message}")
            emptyList()
        }

    // One track per primary artist, preserving the pool's (recency) order.
    private fun dedupeByArtist(pool: List<SeedTrack>): List<SeedTrack> {
        val seenArtists = mutableSetOf<String>()
        val byArtist = mutableListOf<SeedTrack>()
        for (row in pool) {
            val artistKey = normalizeArtistKey(row.artistName)
            if (artistKey.isBlank() || !seenArtists.add(artistKey)) continue
            byArtist += row
        }
        return byArtist
    }
}
