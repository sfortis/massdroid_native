package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import net.asksakis.massdroidv2.data.musicbrainz.MusicBrainzGenreResolver
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.CachedSimilarArtist
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.SeedTrack
import net.asksakis.massdroidv2.util.MILLIS_PER_DAY

private const val TAG = "SeedTrackMix"

// Only library items answer `similar_artists`; see [productiveFirst].
internal const val LIBRARY_URI_PREFIX = "library://"
internal const val SEED_COUNT = 8

// MA-native discovery. `similar_artists` returns playable items, so there is no
// name-resolution stage at all and these numbers cost one round-trip each,
// rather than one round-trip PLUS a provider search per candidate.
private const val MA_SIMILAR_PER_SEED = 25

// Ceiling for the per-seed depth when a cluster has only one or two library
// seeds to expand from. Above this the server cost stops being worth it (100
// takes 4.9s against 0.3s for 25, measured).
private const val MA_SIMILAR_MAX_PER_SEED = 100

// How many top tracks one top_tracks call asks for, and the window the artist
// route draws its tracks from (see pickTopTracks). It is the same single call
// whether it asks for 5 or 10.
private const val MA_TOP_TRACKS_PER_ARTIST = 10
private const val MA_TRACKS_PER_ARTIST = 2
private const val MA_POOL_FACTOR = 1.6
private const val MA_RANK_DECAY = 0.001

// Discovery's reach. Depth: how far down each seed's similar list we fetch
// (1x the base at Discovery 0, 3x at 1). Window: how much wider than the
// artists we need the draw pool is, so high Discovery can surface the tail
// instead of the same closest artists every run.
private const val DISCOVERY_DEPTH_SPAN = 2.0
private const val DISCOVERY_WINDOW_SPAN = 2.0

// Extra artists fetched beyond the arithmetic minimum, to absorb the ones that
// return nothing playable.
private const val MA_ARTIST_FETCH_SLACK = 8

/**
 * Floor for the fetch stage, in case seed selection alone ate the budget. Without
 * it a slow start would leave zero time for track fetching and yield an empty mix
 * rather than a short one.
 */
private const val MIN_FETCH_BUDGET_MS = 2_000L

// `similar_tracks` route. Every seed is asked, because this is the route most
// setups actually have: a provider that does not implement it costs one
// round-trip per seed to find that out, and one that does answers for library and
// provider items alike (measured: 8 of 8 seeds answered 25 tracks each).
private const val SIMILAR_TRACK_SEED_LIMIT = SEED_COUNT

// Track-level similarity is good evidence but less structured than "this artist
// is similar, here are their top tracks", so it ranks just under the artist
// route rather than competing with its best.
private const val SIMILAR_TRACK_SCALE = 0.8

/**
 * What a candidate keeps when we know its family and it is NOT one the mix is
 * anchored on (`FamilyMatch.OFF`).
 *
 * Low enough that an off-family candidate never outranks an on-family one worth
 * having: at this scale the closest possible off-family candidate scores below an
 * on-family candidate sitting halfway down its seed's similar list. So they fill
 * the tail of a mix that would otherwise be short, and nothing more. That is the
 * point, because the pool starving is exactly how unrelated tracks got in: when
 * the family gate dropped every describable disagreement, a cluster left with 8
 * usable candidates for 33 slots filled the rest from other seeds' neighbourhoods.
 */
internal const val OFF_FAMILY_SCALE = 0.35

// Cache lifetimes. Similar-artist and top-track listings barely move, and without
// caching the MA route made ~42 live calls per mix (18s) against the Last.fm
// route's 6.6s, which is answered from Room.
private const val MA_SIMILAR_TTL_MS = 14L * MILLIS_PER_DAY
private const val MA_TOP_TRACKS_TTL_MS = 14L * MILLIS_PER_DAY

/**
 * Lifetime of a seed's cached `similar_tracks`. Same 14 days as the artist route's
 * caches, for the same reason: a track's neighbourhood barely moves, while asking
 * for it fresh on every build cost 8 to 14 seconds of a 15-second budget.
 *
 * Shorter than the others would defeat the purpose, since the seeds themselves
 * rotate: a seed asked today is unlikely to be asked again tomorrow, so the cache
 * pays off across weeks rather than within a session.
 */
private const val MA_SIMILAR_TRACKS_TTL_MS = 14L * MILLIS_PER_DAY

/**
 * Lifetime of a cached EMPTY `similar_tracks` answer, i.e. "this provider returned
 * nothing for this seed".
 *
 * Shorter than a real answer because the two mean different things. A provider that
 * does not implement the feature will still not implement it in two days, and this
 * is what stops it being probed once per seed on every build; but a provider that
 * simply had nothing for one particular track may well have something later, and a
 * fortnight of silence for that track would be too long.
 */
private const val MA_SIMILAR_TRACKS_EMPTY_TTL_MS = 2L * MILLIS_PER_DAY

/**
 * The candidates of a seed-track mix, found by Music Assistant from the seeds. Two routes, the
 * similar artists with their top tracks and the similar tracks, which the generator runs together
 * and merges. Their answers are cached in the database.
 */
class SeedCandidateSource @Inject constructor(
    private val playHistoryRepository: PlayHistoryRepository,
    private val musicRepository: MusicRepository,
    private val musicBrainzGenreResolver: MusicBrainzGenreResolver
) {
    /**
     * The ARTIST route: `music/artists/similar_artists` + `music/artists/top_tracks`.
     *
     * Both return fully formed, PLAYABLE items, so this path has no
     * name-resolution stage at all. It only works from `library://` seeds,
     * because it needs `ProviderFeature.SIMILAR_ARTISTS` and a provider seed
     * reliably answers zero (verified: Tosca 0, Anderholm 0, The Raveonettes 24,
     * Juno Francis 25). Only 26% of the artists eligible to seed a mix here are
     * library ones, so this route alone leaves most of a mix unbuilt; the track
     * route in [gatherSimilarTracks] runs alongside it and carries the rest.
     */
    @Suppress("LongParameterList")
    internal suspend fun gatherFromMa(
        activeSeeds: List<SeedTrack>,
        blocked: BlockedArtists,
        coreFamilies: Set<String>,
        target: Int,
        discovery: Double,
        mixSeed: Long,
        deadlineAt: Long,
        serverGate: Semaphore,
        creditCounts: CreditFilterCounts
    ): List<CandidateTrack> {
        val seedRefs = activeSeeds
            .filter { it.artistUri.startsWith(LIBRARY_URI_PREFIX) }
            .mapNotNull { seed -> MediaUri.parse(seed.artistUri)?.let { seed to it } }
        if (seedRefs.isEmpty()) {
            Log.d(TAG, "no library seed in this cluster, the track route carries it alone")
            return emptyList()
        }
        // Ask each productive seed deeper when there are few of them, so a
        // cluster carried by one or two library artists still fills a mix.
        //
        // The depth is per seed rather than a flat maximum because the server
        // cost is superlinear, measured on this library: limit 25 answers in
        // 0.3s, 40 in 1.5s, 100 in 4.9s. Asking 100 from all eight seeds put 31s
        // into a single mix (MA aggregates providers in one asyncio loop, so the
        // calls do not really run in parallel); asking 25 each costs ~2s for the
        // same eight, and the one-seed cluster that actually needs the depth
        // pays the 4.9s alone.
        //
        // Discovery widens the same list: at 0 we take only the closest matches
        // (comfort), at 1 we reach a long way down each seed's similars. This is
        // the knob's main job and it went missing when the Last.fm route, which
        // owned it, was removed - leaving Discovery in charge of little more
        // than how many of your own loved tracks get mixed in.
        val depth = (MA_SIMILAR_PER_SEED * (1.0 + discovery * DISCOVERY_DEPTH_SPAN)).roundToInt()
        val perSeed = (depth * SEED_COUNT / seedRefs.size)
            .coerceIn(MA_SIMILAR_PER_SEED, MA_SIMILAR_MAX_PER_SEED)
        Log.d(
            TAG,
            "${seedRefs.size}/${activeSeeds.size} seeds are library artists, " +
                "asking $perSeed similar each (discovery $discovery)"
        )

        val similarArtists = coroutineScope {
            seedRefs.map { (seed, ref) ->
                async {
                    // A cached entry is used as-is even if this mix would have
                    // asked deeper: re-fetching to top it up costs seconds and
                    // buys candidates the pool rarely needs. Depth is therefore
                    // NOT part of the cache key.
                    playHistoryRepository
                        .getCachedMaSimilarArtists(seed.artistUri, MA_SIMILAR_TTL_MS)
                        ?.let { return@async it }
                    val fresh = try {
                        musicRepository.getSimilarArtists(ref.itemId, ref.provider, perSeed)
                    } catch (e: CancellationException) {
                        // A cancelled build must stop, not carry on with an empty answer.
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "similar_artists failed for ${ref.itemId}: ${e.message}")
                        emptyList()
                    }.map { CachedSimilarArtist(it.uri, it.name, it.genres) }
                    if (fresh.isNotEmpty()) {
                        playHistoryRepository.cacheMaSimilarArtists(seed.artistUri, fresh)
                    }
                    fresh
                }
            }.awaitAll()
        }

        // Dedupe by artist identity, drop blocked artists and the seeds
        // themselves, and remember each artist's BEST rank across the seeds.
        //
        // The rank is the server's own similarity ordering, and it is the only
        // measure of "how close is this to the seed" this route has. It used to
        // be thrown away (the lists were flattened and later shuffled), so the
        // score attached to a candidate reflected nothing but the order it
        // happened to be processed in - which is why the first track of a mix
        // could be anything at all.
        val seedNames = activeSeeds.mapTo(mutableSetOf()) { it.artistName.trim().lowercase() }
        val pool = LinkedHashMap<String, CachedSimilarArtist>()
        val rankByArtist = HashMap<String, Int>()
        // The seed whose list ranked the artist best, for the debug dump of the queue.
        val seedOfArtist = HashMap<String, SeedTrack>()
        similarArtists.forEachIndexed { seedIndex, list ->
            list.forEachIndexed { rank, art ->
                val key = art.name.trim().lowercase()
                if (key.isEmpty() || key in seedNames) return@forEachIndexed
                if (blocked.blocksArtist(art.uri, art.name)) return@forEachIndexed
                pool.putIfAbsent(key, art)
                if (rank < (rankByArtist[art.uri] ?: Int.MAX_VALUE)) {
                    rankByArtist[art.uri] = rank
                    seedOfArtist[art.uri] = seedRefs[seedIndex].first
                }
            }
        }
        if (pool.isEmpty()) return emptyList()

        val dbGenres = playHistoryRepository.getArtistGenreMap(
            pool.values.filter { it.genres.isEmpty() }.map { it.uri }
        )
        // Artists whose own uri holds no genre are looked up by name, once for the
        // whole pool (see [genresByName]).
        val byName = genresByName(
            pool.values.filter { it.genres.isEmpty() && dbGenres[it.uri].isNullOrEmpty() }.map { it.name }
        )
        val genresByArtist = HashMap<String, List<String>>(pool.size)
        for (art in pool.values) genresByArtist[art.uri] = genresFor(art, dbGenres, byName)
        // Family is a RANKING signal, not a veto. See [FamilyMatch] for the
        // evidence behind each case and [candidateFit] for how each is used.
        //
        // This used to drop every candidate whose family disagreed, and that is
        // what let unrelated tracks in rather than keeping them out. Measured over
        // 16 clusters, half had fewer than 10 same-family candidates for 33 slots
        // and one had none at all, because the label disagrees with the server's
        // own neighbourhood: a `jazz` seed's 99 similars resolved 45 to chill and
        // 8 to jazz. A starved cluster then filled from the other seeds'
        // neighbourhoods, which share nothing but the coarse label.
        //
        // Keeping the disagreements at OFF_FAMILY_SCALE puts them behind every
        // on-family candidate, so a healthy cluster is unaffected and a starved
        // one draws on its own neighbourhood instead of a stranger's.
        val familyMatch = HashMap<String, FamilyMatch>(pool.size)
        for (art in pool.values) {
            familyMatch[art.uri] = classifyFamily(genresByArtist[art.uri].orEmpty(), coreFamilies)
        }
        // An artist with no resolvable genre takes the family of the seed that
        // found it (see [candidateFit]). Dropping them, as this route used to,
        // removed mostly small artists and left the mix to the well-known ones.
        val gated = pool.values.toList()
        val offFamily = gated.count { familyMatch[it.uri] == FamilyMatch.OFF }
        val inherited = gated.count { familyMatch[it.uri] == FamilyMatch.UNKNOWN }
        Log.d(
            TAG,
            "MA pool: ${pool.size} similar artists " +
                "($offFamily off-family, kept at $OFF_FAMILY_SCALE; " +
                "$inherited inherited the seed's family)"
        )
        // Whatever we still cannot describe is left to LibraryGenreEnricher's
        // discovery phase, which walks the same similar-artist cache outside any
        // build. Warming it from here was worse than useless: it was capped at
        // twenty per run, it shared the one-per-second MusicBrainz budget with
        // the enricher, and the seed half of it resolved 0 of 20 on thirteen
        // consecutive builds because nothing filtered out the artists already
        // answered "nothing" for.

        // Fetch in parallel: this used to be a sequential loop over every gated
        // artist, which made the MA route SLOWER than the Last.fm one it replaces
        // despite doing less work. Only fetch as many artists as the pool target
        // needs, since two tracks each is the cap anyway.
        val wanted = (target * MA_POOL_FACTOR).roundToInt().coerceAtLeast(target)
        val needArtists = (wanted / MA_TRACKS_PER_ARTIST) + MA_ARTIST_FETCH_SLACK
        // Throttled through the SHARED gate: MA aggregates providers in one
        // asyncio.gather, so a burst starves the server. 34 unbounded calls took
        // 70s; the same work at concurrency 6 is what the Last.fm path already used
        // and why it kept up. The gate is shared with the track route because the
        // server counts total requests, not requests per route.
        val gate = serverGate
        // Closest first, then a Discovery-sized window to draw from. Shuffling
        // the whole gated pool (what this used to do) made the mix open on a
        // random artist; taking a flat top-N instead would pin every mix to the
        // same closest artists and leave Discovery no room past the fetch depth.
        // So: order by the server's similarity, widen the window with Discovery,
        // and sample within it. The candidate SCORE stays the similarity rank,
        // so whoever is drawn, the closest of them still opens the mix.
        //
        // On-family artists are ordered ahead of off-family ones regardless of
        // closeness, because this order decides who we spend a top_tracks call on.
        // Sorting on closeness alone would let a very close disagreement take the
        // budget from an on-family artist further down the list, which is the
        // opposite of what OFF_FAMILY_SCALE means downstream.
        val byCloseness = gated.sortedWith(
            compareBy(
                { candidateFit(familyMatch[it.uri]).priority },
                { rankByArtist[it.uri] ?: Int.MAX_VALUE }
            )
        )
        val window = (needArtists * (1.0 + discovery * DISCOVERY_WINDOW_SPAN)).roundToInt()
        val chosen = if (byCloseness.size <= needArtists) {
            byCloseness
        } else {
            byCloseness.take(window).shuffled(kotlin.random.Random(mixSeed)).take(needArtists)
        }
        // Bounded by wall clock, not by completeness. Measured on a real library a
        // build ran 3s to 28s, almost all of it here: dozens of top_tracks calls,
        // any one of which can stall on a slow provider. Waiting for the last
        // straggler made the user stare at a spinner for half a minute.
        //
        // Results are collected AS THEY LAND rather than with awaitAll, so when the
        // budget runs out we keep every artist that answered and drop only the ones
        // still in flight. A slightly smaller pool is a mix; a 28-second wait is not.
        val collected = java.util.concurrent.ConcurrentLinkedQueue<Pair<CachedSimilarArtist, List<Track>>>()
        val remaining = (deadlineAt - System.currentTimeMillis()).coerceAtLeast(MIN_FETCH_BUDGET_MS)
        val finishedInTime = withTimeoutOrNull(remaining) {
            coroutineScope {
                chosen.forEach { art ->
                    launch {
                        gate.withPermit {
                    val ref = MediaUri.parse(art.uri) ?: return@launch
                    // top_tracks ONLY. The unbounded artist_tracks listing was
                    // tried as a fallback and cost ~1.5s per artist (27+ tracks
                    // over the wire each), which alone made a build take 70s.
                    // We need two tracks per artist, and top_tracks supplies
                    // that: 20 artists yielded 33 usable tracks in practice.
                    val cached = playHistoryRepository.getCachedArtistTopTracks(art.uri, MA_TOP_TRACKS_TTL_MS)
                    val tracks = cached ?: try {
                        musicRepository.getArtistTopTracks(ref.itemId, ref.provider, MA_TOP_TRACKS_PER_ARTIST)
                            .also { if (it.isNotEmpty()) playHistoryRepository.cacheArtistTopTracks(art.uri, it) }
                    } catch (e: CancellationException) {
                        // A cancelled build must stop, not carry on with an empty answer.
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                    collected += art to tracks
                    }
                    }
                }
            }
        } != null
        // Back into on-family-then-closeness order, the same order the fetch used.
        // `collected` is in ORDER OF ARRIVAL, and the loop below stops at `wanted`,
        // so leaving it as-is would let whichever provider answered fastest decide
        // which candidates make the cut instead of how well they fit.
        val trackLists = collected.sortedWith(
            compareBy(
                { (art, _) -> candidateFit(familyMatch[art.uri]).priority },
                { (art, _) -> rankByArtist[art.uri] ?: Int.MAX_VALUE }
            )
        )
        if (!finishedInTime) {
            Log.d(TAG, "top_tracks budget spent: kept ${trackLists.size}/${chosen.size} artists")
        }

        val out = mutableListOf<CandidateTrack>()
        val seenTitles = mutableSetOf<String>()
        var inheritedOut = 0
        for ((art, tracks) in trackLists) {
            if (out.size >= wanted) break
            // What a candidate is worth: how similar the server said the artist is
            // to a seed, scaled down when we know their family and it is not one
            // the mix is anchored on.
            val rank = rankByArtist[art.uri] ?: MA_SIMILAR_MAX_PER_SEED
            val closeness = 1.0 - (rank.toDouble() / MA_SIMILAR_MAX_PER_SEED).coerceIn(0.0, 1.0)
            // `verified` gates who may OPEN a mix, so it means "fits this mix",
            // not merely "we can describe them". An off-family or inherited
            // candidate is worth keeping but must never be the first thing the
            // user hears.
            val fit = candidateFit(familyMatch[art.uri])
            val verified = fit.verified
            val inheritedFamily = familyMatch[art.uri].let { it == null || it == FamilyMatch.UNKNOWN }
            val artistScore = closeness * fit.scale
            val origin = "artist route: ${art.name} (seed ${seedOfArtist[art.uri]?.artistName.orEmpty()})" +
                familyNote(familyMatch[art.uri])
            var taken = 0
            // MA can return the same recording twice (album + single/remaster), and
            // a top track of an allowed artist can still credit a blocked one. Both
            // are removed before the draw, so they cannot use one of its slots.
            val eligible = ownTopTracks(tracks, art.uri, art.name, creditCounts)
                .filter { t -> t.uri.isNotBlank() && !blocked.blocksAnyArtistOf(t) }
                .filter { t -> "${art.name.lowercase()}|${normalizeGenre(t.name)}" !in seenTitles }
                .distinctBy { t -> normalizeGenre(t.name) }
            val drawn = pickTopTracks(
                eligible,
                MA_TRACKS_PER_ARTIST,
                kotlin.random.Random(mixSeed + art.uri.hashCode())
            )
            for (t in drawn) {
                seenTitles += "${art.name.lowercase()}|${normalizeGenre(t.name)}"
                // Second track of an artist ranks just below the first.
                out += CandidateTrack(
                    track = t,
                    score = artistScore - taken * MA_RANK_DECAY,
                    verified = verified,
                    origin = origin
                )
                if (inheritedFamily) inheritedOut++
                taken++
            }
        }
        val onFamilyOut = out.count { it.verified }
        Log.d(
            TAG,
            "artist route: ${out.size} playable tracks from ${trackLists.size} artists " +
                "(on-family=$onFamilyOut, off-family=${out.size - onFamilyOut - inheritedOut}, " +
                "$inheritedOut inherited the seed's family)"
        )
        return out
    }

    /**
     * The TRACK route: `similar_tracks` on every seed, library and provider alike.
     *
     * This is the route most Music Assistant setups actually have. Deezer,
     * Jellyfin, Plex, Emby, OpenSubsonic and Apple Music all declare
     * `ProviderFeature.SIMILAR_TRACKS`, against the handful that declare
     * SIMILAR_ARTISTS, and it is also how the `sonic_similarity` plugin exposes
     * CLAP audio-embedding similarity.
     *
     * Scored below the artist route's best but overlapping it: a track the provider
     * calls similar to something you played is strong evidence, just less
     * structured than "this artist is similar and here are their top tracks".
     * Returns nothing for providers that do not implement it, which costs one
     * round-trip per seed to discover.
     */
    @Suppress("LongParameterList")
    internal suspend fun gatherSimilarTracks(
        seeds: List<SeedTrack>,
        blocked: BlockedArtists,
        coreFamilies: Set<String>,
        perSeed: Int,
        deadlineAt: Long,
        serverGate: Semaphore,
        creditCounts: CreditFilterCounts
    ): List<CandidateTrack> {
        val refs = seeds.take(SIMILAR_TRACK_SEED_LIMIT)
            .mapNotNull { seed -> MediaUri.parse(seed.trackUri)?.let { seed to it } }
        if (refs.isEmpty()) return emptyList()
        val seedRecordings = SeedRecordings(seeds)
        // Bounded by the same build budget as the artist route, and collected AS
        // RESULTS LAND rather than with awaitAll. This route runs on every build
        // now instead of only as a fallback, so one provider that never answers
        // would otherwise hold the whole mix open with no timeout to free it.
        val landed = java.util.concurrent.ConcurrentLinkedQueue<Pair<Int, List<Track>>>()
        val remaining = (deadlineAt - System.currentTimeMillis()).coerceAtLeast(MIN_FETCH_BUDGET_MS)
        val finishedInTime = withTimeoutOrNull(remaining) {
            coroutineScope {
                refs.forEachIndexed { index, (seed, ref) ->
                    launch {
                        // Cached as-is even when this build would have asked for more:
                        // the same reasoning as the similar-artist cache, since depth
                        // is not part of the key and re-asking costs seconds. Read
                        // BEFORE taking a permit, so a cache hit never queues behind
                        // the artist route's calls.
                        val cached = playHistoryRepository.getCachedSimilarTracks(
                            seed.trackUri,
                            MA_SIMILAR_TRACKS_TTL_MS,
                            MA_SIMILAR_TRACKS_EMPTY_TTL_MS
                        )
                        if (cached != null) {
                            if (cached.isNotEmpty()) landed += index to cached
                            return@launch
                        }
                        val tracks = serverGate.withPermit {
                            try {
                                musicRepository.getSimilarTracks(ref.itemId, ref.provider, perSeed)
                            } catch (e: CancellationException) {
                                // A cancelled build must stop, not carry on with an empty answer.
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "similar_tracks failed for ${seed.trackName}: ${e.message}")
                                null
                            }
                        } ?: return@launch
                        // Stored even when empty: that IS the answer, and caching it is
                        // what stops a provider without `similar_tracks` being asked
                        // again on every build. A failed call is no answer and is not
                        // stored, or one timeout would hide the seed for the empty TTL.
                        playHistoryRepository.cacheSimilarTracks(seed.trackUri, tracks)
                        if (tracks.isNotEmpty()) landed += index to tracks
                    }
                }
            }
        } != null
        // Back into seed order: `landed` is in order of arrival, and a candidate's
        // score comes from its RANK within its seed's list, so the ordering below
        // must not depend on which provider answered first.
        val lists = landed.sortedBy { (index, _) -> index }
            .map { (index, tracks) -> refs[index].first to tracks }
        if (!finishedInTime) {
            Log.d(TAG, "track route budget spent: kept ${lists.size}/${refs.size} seeds")
        }
        val kept = mutableListOf<CandidateTrack>()
        val seen = mutableSetOf<String>()
        var inherited = 0
        var offFamily = 0
        // The same three-way family judgement the artist route uses, and this route
        // needs it at least as much: track-similarity follows one song's neighbours
        // rather than an artist's identity, so it drifts further. It is the route
        // that pulled Grateful Dead, CCR and the Allman Brothers into a folk mix
        // through a Bob Dylan seed, and a Malian world-music project into an
        // indie-rock one.
        //
        // What changed is that a describable disagreement is now demoted instead of
        // dropped. Dropping it was throwing away the good part of a coarse label.
        // The 44% of what this route returns that has no resolvable family takes
        // the seed track's family (see [candidateFit]).
        val dbGenres = playHistoryRepository.getArtistGenreMap(
            lists.flatMap { it.second }.mapNotNull { it.artistUri }.distinct()
        )
        // Tracks with no genre of their own and none under their artist's uri are
        // looked up by the artist's name, once for the whole route.
        val byName = genresByName(
            lists.flatMap { it.second }
                .filter { t -> t.genres.isEmpty() && t.artistUri?.let { dbGenres[it] }.isNullOrEmpty() }
                .map { trackFirstArtistName(it) }
        )
        for ((seed, list) in lists) {
            list.forEachIndexed { rank, track ->
                // The seed track itself always comes back first.
                if (track.uri.isBlank() || seedRecordings.contains(track)) return@forEachIndexed
                if (blocked.blocksAnyArtistOf(track)) return@forEachIndexed
                if (!seen.add(track.uri)) return@forEachIndexed
                if (isCompilationCredit(track)) {
                    creditCounts.compilation++
                    return@forEachIndexed
                }
                val genres = trackCandidateGenres(track, dbGenres, byName)
                val match = classifyFamily(genres, coreFamilies)
                // A track with no resolvable genre takes the seed track's family.
                if (match == FamilyMatch.UNKNOWN) inherited++
                if (match == FamilyMatch.OFF) offFamily++
                val closeness = 1.0 - (rank.toDouble() / perSeed).coerceIn(0.0, 1.0)
                val fit = candidateFit(match)
                kept += CandidateTrack(
                    track = track,
                    score = closeness * SIMILAR_TRACK_SCALE * fit.scale,
                    // Only an on-family candidate may open a mix; see the artist route.
                    verified = fit.verified,
                    origin = "track route: seed ${seed.artistName} - ${seed.trackName}" + familyNote(match)
                )
            }
        }
        if (kept.isNotEmpty()) {
            Log.d(
                TAG,
                "track route: ${kept.size} candidates from ${refs.size} seeds " +
                    "(on-family=${kept.size - offFamily - inherited}, off-family=$offFamily, " +
                    "$inherited inherited the seed's family)"
            )
        }
        return kept
    }

    /**
     * What a similar-track candidate is, best source first: the genres MA put on
     * the track, then the DB's genres for its artist, then MusicBrainz. Null
     * family means unjudgeable, and those are kept but scored down.
     */
    private fun trackCandidateGenres(
        track: Track,
        dbGenres: Map<String, List<String>>,
        byName: Map<String, List<String>>
    ): List<String> {
        track.genres.takeIf { it.isNotEmpty() }?.let { return it }
        track.artistUri?.let { uri ->
            dbGenres[uri]?.takeIf { it.isNotEmpty() }?.let { return orderByFamilyFrequency(it) }
        }
        val name = trackFirstArtistName(track).trim()
        if (name.isEmpty()) return emptyList()
        return byName[name].orEmpty()
    }

    /**
     * Genres of the artists named [names], keyed by the trimmed name: first what
     * the database stores under any uri of exactly that name, then the MusicBrainz
     * cache, which also catches a name stored in another case. One query each for
     * the whole batch. The name is not reduced to a [genreKey], which drops Greek
     * and Cyrillic letters and would join different artists.
     *
     * A candidate usually carries a provider uri with no row of its own, while the
     * same artist's library uri holds the genres. Looking up the uri alone made
     * MGMT and The Shins count as genre-less.
     */
    private suspend fun genresByName(names: List<String>): Map<String, List<String>> {
        val wanted = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (wanted.isEmpty()) return emptyMap()
        return try {
            val stored = playHistoryRepository.getArtistGenreMapByName(wanted)
                .mapValues { (_, genres) -> orderByFamilyFrequency(genres) }
            val misses = wanted.filter { it !in stored }
            // The MusicBrainz cache is keyed by the lowercased name.
            val cached = if (misses.isEmpty()) {
                emptyMap()
            } else {
                musicBrainzGenreResolver.cachedGenresFor(misses.map { MusicBrainzGenreResolver.ArtistRef(it) })
            }
            val fromCache = misses.mapNotNull { name ->
                cached[name.lowercase()]?.let { name to it }
            }.toMap()
            Log.d(TAG, "genres by name: ${stored.size} stored, ${fromCache.size} cached, of ${wanted.size}")
            stored + fromCache
        } catch (e: CancellationException) {
            // A cancelled build must stop, not carry on with an empty answer.
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "genres by name failed: ${e.message}")
            emptyMap()
        }
    }

    /**
     * What we know a candidate artist is, best source first: the genres MA
     * attached to the similar-artist item, then whatever the DB holds for that
     * uri, then MusicBrainz.
     *
     * MusicBrainz is read from cache ONLY. Its 1 req/s ceiling makes it
     * unusable inline (a cold pool of 60 unknowns would add a minute to the
     * mix), so misses are filled by LibraryGenreEnricher's discovery phase,
     * outside any build, and pay off from the next mix onward.
     *
     * The DB set is a union with no weight order, so it is reordered by family
     * frequency before dominantFamily reads "the first tag"; MA and MusicBrainz
     * both come weight-ordered already.
     */
    private fun genresFor(
        art: CachedSimilarArtist,
        dbGenres: Map<String, List<String>>,
        byName: Map<String, List<String>>
    ): List<String> {
        art.genres.takeIf { it.isNotEmpty() }?.let { return it }
        dbGenres[art.uri]?.takeIf { it.isNotEmpty() }?.let { return orderByFamilyFrequency(it) }
        return byName[art.name.trim()].orEmpty()
    }
}
