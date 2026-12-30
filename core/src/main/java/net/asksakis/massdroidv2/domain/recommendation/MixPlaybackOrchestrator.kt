package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.asksakis.massdroidv2.data.ai.AiMixSettings
import net.asksakis.massdroidv2.data.ai.AiMixSettingsStore
import net.asksakis.massdroidv2.data.genre.GenreRepository
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.data.websocket.SessionEventBus
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.model.QueueItem
import net.asksakis.massdroidv2.data.musicbrainz.MusicBrainzGenreResolver
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixDelivery
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixFallBack
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixRequest
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixRun
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixSession
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixStart
import net.asksakis.massdroidv2.domain.recommendation.ai.sanitizeMixRequest
import net.asksakis.massdroidv2.domain.repository.ArtistScore
import net.asksakis.massdroidv2.domain.repository.GenreScore
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import java.time.LocalDateTime
import java.time.LocalTime
import javax.inject.Inject
import kotlin.math.roundToInt
import javax.inject.Singleton
import kotlin.math.abs

private const val TAG = "MixOrchestrator"

private const val MAX_GENRE_RADIO_ARTIST_URIS = 30
private const val GENRE_RADIO_ATTEMPT_POOL_SIZE = 20
private val GENRE_RADIO_BATCH_SIZES = listOf(12, 8, 4, 2, 1)
private const val GENRE_RADIO_EXPLORATION_COUNT = 4
private const val GENRE_RADIO_ALLOWED_DECADE_GAP = 10
private const val GENRE_RADIO_DECADE_LOOKBACK_DAYS = 720
private const val ARTIST_DECADE_LOOKBACK_DAYS = 720
private const val SMART_MIX_DAYPART_LOOKBACK_DAYS = 180
private const val SMART_MIX_RECENT_LOOKBACK_DAYS = 14
private const val SMART_MIX_TARGET_MIN = 20
private const val SMART_MIX_TARGET_SPAN = 40

/**
 * Track target for a Length slider value, the ONE definition of it.
 *
 * The settings screen shows the listener "~N tracks" as they drag, so it has to
 * compute exactly what the build will aim for. It used to carry its own copy of
 * `20 + length * 40`, which is a promise the UI cannot keep once these constants
 * move: nothing would fail, the label would simply start lying.
 *
 * NaN is checked before clamping because `coerceIn` does NOT sanitize it: both
 * of its comparisons are false for NaN, so it passes straight through and
 * `NaN.toInt()` is 0 - a corrupt stored value would silently ask for a zero-track
 * mix, which the builder answers with nothing at all. Same guard, same reason as
 * `confirmedPoolBudget`.
 */
fun smartMixTrackTargetFor(length: Double): Int {
    val safe = if (length.isNaN()) 0.0 else length.coerceIn(0.0, 1.0)
    return (SMART_MIX_TARGET_MIN + safe * SMART_MIX_TARGET_SPAN).toInt()
}
private const val DISCOVERY_ADJACENT_THRESHOLD = 0.34
private const val FALLBACK_GENRE_BREADTH = 6
private const val DISCOVERY_EXPANSION_THRESHOLD = 0.66
private const val MIX_MAX_TRACKS_PER_ARTIST = 2
private const val DAYPART_GENRE_BOOST_WEIGHT = 2.0
private const val SMART_MIX_MIN_TRACKS = 8

// Anchor-family floor (see anchorFamilies). The window is long and the share is
// counted on raw plays because recency weighting was measured to invert the
// answer: the most recent plays are what the last mixes served, so BLL put the
// contaminated families ON TOP of the genuine small ones. The organic door uses a
// short window so a new, actively chosen taste can anchor within days.
private const val ANCHOR_SHARE_WINDOW_DAYS = 365L
private const val ANCHOR_MIN_SHARE = 0.01
private const val ANCHOR_ORGANIC_WINDOW_DAYS = 90L
private const val ANCHOR_ORGANIC_DOOR_PLAYS = 5
// Recomputed at most this often: the shares move by days, not by builds.
private const val ANCHOR_FAMILIES_TTL_MS = 6 * 60 * 60 * 1000L
// Chunk size for the retry after the server rejects a whole mix. Small enough
// that one unplayable item costs only a few tracks, large enough that the retry
// is a handful of calls rather than one per track.
private const val PLAY_MEDIA_SALVAGE_CHUNK = 5
// Share of the requested track target the seed-track engine must reach before
// its mix is preferred over the genre engine. SMART_MIX_MIN_TRACKS alone is an
// absolute floor for "is this playable at all"; it let an 8-track result stand
// against a target of 33 because 8 >= 8, and the user got a mix a third the
// length they asked for. That happened whenever a cluster held few library
// artists, since only those can be expanded.
private const val SEED_MIX_MIN_TARGET_SHARE = 0.6
// How many recent mixes' tracks feed the cross-mix cool-down. Raised 3 -> 12
// after offline tuning: at depth 3 a track fell out of the cool-down after only
// 3 mixes and cycled straight back, so >50% of each mix was already-heard
// tracks. Depth 12 (with the stronger SeedTrack penalties) roughly halves that.
// In-memory only for now; a process restart still resets it (persistence TODO).
private const val SMART_MIX_HISTORY_DEPTH = 12
private const val SMART_MIX_EXPANSION = 12
private const val SMART_MIX_EXPANSION_SEED_LIMIT = 5
private const val SMART_MIX_SIMILARS_PER_SEED = 20
private const val LIBRARY_ARTIST_PREFIX = "library://artist/"
private const val RECENT_ARTIST_APPEARANCE_PENALTY = 1.0
// Raised 4 -> 8 on 2026-11-20. A small genre family comes back after five to
// eight mixes, and at depth 4 its artists were free again by then: two darkwave
// mixes eight mixes apart shared 22 of 40 artists.
private const val RECENT_ARTIST_HISTORY_DEPTH = 8
private const val RECENT_GENRE_EXCLUSION_DEPTH = 3
// Seed-track clusters rotate deeper than the genre engine's picked genre: the
// seed pool now spans ~37 distinct anchor genres on a real library, so keeping
// six mixes of history spreads consecutive mixes across it instead of cycling
// three clusters. Falls back gracefully (the generator drops to the full window
// when nothing outside the history is left), so a thin library is unaffected.
// The whole window drives the exact-genre rotation; a family hop avoids only the
// families of the newest two clusters (HOP_FAMILY_AVOID_DEPTH in the generator).
private const val SEED_CLUSTER_ROTATION_DEPTH = 6
private const val SMART_MIX_FAVORITES_QUERY_LIMIT = 500
private const val ARTIST_TRACK_CACHE_TTL_MS = 12 * 60 * 60 * 1000L
private const val MAX_TRACKS_PER_ARTIST = 40
private const val ARTIST_FETCH_CONCURRENCY = 6
private const val PREFETCH_CONCURRENCY = 2
private const val GENRE_RADIO_DISCOVERY_SEEDS = 10
private const val GENRE_RADIO_SIMILAR_RESOLVE_LIMIT = 5
private const val GENRE_RADIO_START_WAIT_TIMEOUT_MS = 8_000L
private const val BLL_ARTIST_SCORE_LIMIT = 500
private const val GENRE_RADIO_MIN_STRICT_CANDIDATES = 4
private const val GENRE_RADIO_METADATA_ERROR_CODE = 999
// Self-loaded library context (car path) is reused within this window so a Smart
// Mix immediately followed by a Genre Radio does not re-run the full library load.
private const val CONTEXT_SELF_LOAD_TTL_MS = 30_000L
// The origin label of a genre-engine track in the debug dump of the queue.
private const val GENRE_ENGINE_ORIGIN = "genre engine"
// The origin label of every track the Music Assistant server radio queued for a Genre Radio.
private const val SERVER_RADIO_ORIGIN = "server radio"

private data class SmartMixResult(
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
 * What Music Assistant actually took. `playMedia` fails as a whole request, so a
 * mix is not necessarily the mix that got queued: one unloadable track rejects
 * every track travelling with it, and the server has a live bug where a zero year
 * on any item fails the call outright (21 occurrences in 24 hours on a real
 * server). Everything downstream of delivery, cooldowns included, must answer to
 * this rather than to what was built.
 */
/** The cooldown a delivered mix consumes: exactly what the server accepted. */
internal data class MixCooldown(
    val trackUris: Set<String>,
    val artistKeys: Set<String>
)

/**
 * Which of [tracks] a mix consumes, given what the queue accepted.
 *
 * Pure and separate from the commit itself so the rule can be pinned by a test:
 * the bug this replaces was ordering (cooldowns written before delivery), and the
 * rule that has to hold afterwards is that a rejected track costs nothing. An
 * artist survives in the cooldown only if at least one of THEIR tracks was
 * accepted, which is why the keys are derived from the accepted tracks rather than
 * from the whole mix.
 */
internal fun cooldownFor(tracks: List<Track>, result: QueueLoadResultView): MixCooldown {
    val accepted = result.acceptedUris.toSet()
    if (accepted.isEmpty()) return MixCooldown(emptySet(), emptySet())
    val acceptedTracks = tracks.filter { it.uri in accepted }
    val artistKeys = acceptedTracks.flatMapTo(mutableSetOf()) { trackArtistCooldownKeys(it) }
    return MixCooldown(acceptedTracks.mapTo(mutableSetOf()) { it.uri }, artistKeys)
}

/** The part of a delivery result [cooldownFor] needs, so tests need no queue. */
internal interface QueueLoadResultView {
    val acceptedUris: List<String>
    val rejectedUris: List<String>
}

private data class QueueLoadResult(
    override val acceptedUris: List<String>,
    override val rejectedUris: List<String>,
    val replacedQueue: Boolean
) : QueueLoadResultView

/**
 * Headless Smart Mix + Genre Radio build+play orchestration, shared by the phone
 * Discover screen (UI) and the headless AAOS car (no UI). Lifted verbatim out of
 * DiscoverViewModel so both front-ends produce the same mix; the only seams are:
 *  - the queue/player id is supplied by the caller (the car has no "selected
 *    player"; it passes the Sendspin player id),
 *  - the network-derived library context (artist/genre maps) may be supplied by
 *    the caller to avoid a redundant load (the phone already has it loaded for the
 *    Discover screen); when null, the orchestrator self-loads it (the car path),
 *  - results are returned as [MixResult] for the caller to surface (UI snackbar
 *    on the phone, log on the car), instead of writing UI state directly.
 *
 * @Singleton so the recent-mix cool-down history is shared in-process and survives
 * across taps (better variety), and so a single instance serves both front-ends.
 */
@Singleton
class MixPlaybackOrchestrator @Inject constructor(
    private val musicRepository: MusicRepository,
    private val musicBrainzGenreResolver: MusicBrainzGenreResolver,
    private val playerRepository: PlayerRepository,
    private val settingsRepository: SettingsRepository,
    private val playHistoryRepository: PlayHistoryRepository,
    private val smartListeningRepository: SmartListeningRepository,
    private val seedTrackMixGenerator: SeedTrackMixGenerator,
    private val mixEngine: MixEngine,
    private val genreRepository: GenreRepository,
    private val sessionEventBus: SessionEventBus,
    private val aiMixSettingsStore: AiMixSettingsStore,
    private val aiMixDelivery: AiMixDelivery,
) {

    /**
     * Network-derived library maps the genre-engine fallback needs. The phone
     * already maintains these for the Discover screen and passes them in (no extra
     * load); the car passes null and the orchestrator self-loads them. Both genre
     * maps are keyed by [genreKey].
     */
    data class LibraryContext(
        val artistByUri: Map<String, Artist>,
        val genreArtists: Map<String, List<String>>,
        val strictGenreArtists: Map<String, List<String>>,
    ) {
        /** Whether either map lists an artist for [genre], in any spelling. */
        fun hasArtistsForGenre(genre: String): Boolean {
            val key = genreKey(genre)
            return !genreArtists[key].isNullOrEmpty() || !strictGenreArtists[key].isNullOrEmpty()
        }
    }

    sealed interface MixResult {
        /** Smart Mix or finite seed-track Genre Radio: the queue was replaced with [count] tracks. */
        /** [afterAiFallback] is true when the AI engine was asked first and the classic engine built this mix. */
        data class Played(val count: Int, val genre: String?, val afterAiFallback: Boolean = false) : MixResult

        /**
         * An AI mix plays its first tracks; the rest are appended while it plays. [name] is the
         * title the model gave the mix, when it gave one.
         */
        data class AiStarted(val name: String? = null) : MixResult

        /** A described mix was not built, because the request does not describe music. Nothing was touched. */
        data object AiDeclined : MixResult
        /** Genre Radio server-radio fallback was accepted and playback started (open-ended, no count). */
        data object Started : MixResult
        /** Smart Mix: too little listening data for a solid mix. */
        data object NotEnoughData : MixResult
        /** Genre Radio: no in-library artists match the genre. */
        data object NoMatchingArtists : MixResult
        /** No queue/player id was available. */
        data object NoPlayer : MixResult
        /** Another mix build is already in flight. */
        data object Busy : MixResult
        /** Genre Radio's server radio, or a described AI mix, did not start in time. */
        data object StartTimeout : MixResult
        data class Failed(val message: String) : MixResult
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Single-flight: a second build request while one is running returns Busy.
    private val buildMutex = Mutex()

    // ---- Library context (supplied by the phone, or self-loaded for the car) ----
    private val contentLoader = DiscoverContentLoader(musicRepository, genreRepository)
    private var artistByUri = emptyMap<String, Artist>()
    private var genreArtists = mapOf<String, List<String>>()
    private var strictGenreArtists = mapOf<String, List<String>>()
    private var selfLoadedContextAtMs = 0L
    private var selfLoadedExcluded = emptySet<String>()

    // ---- BLL / decade scoring (self-loaded from local DB, cached) ----
    private var bllArtistScoreMap = emptyMap<String, Double>()
    /** The artist names of the rows [bllArtistScoreMap] was built from, by URI, for the artist cooldown. */
    private var bllArtistNames = emptyMap<String, String>()
    private var artistDominantDecades = emptyMap<String, Int>()

    // ---- Smart-filter snapshot (refreshed per build) ----
    private var smartArtistScoreMap = emptyMap<String, Double>()
    private var excludedArtistUris = emptySet<String>()
    private var excludedTrackUris = emptySet<String>()

    /**
     * Identity keys of the same suppressed tracks. A uri names one copy of a
     * recording and the catalogue routinely holds several, so a uri-only rejection
     * let the other copy back in: of 22 explicitly disliked tracks on a real
     * library, 5 also existed under a second uri.
     */
    private var excludedTrackKeys = emptySet<String>()
    private var anchorFamiliesCache = emptySet<String>()
    private var anchorFamiliesAtMs = 0L
    private var blockedArtists = BlockedArtists.NONE

    // ---- Recent-mix cool-down history (shared across taps for variety) ----
    private val recentSmartMixHistory: ArrayDeque<Set<String>> = ArrayDeque()
    private val recentSmartMixArtists: ArrayDeque<Set<String>> = ArrayDeque()
    private val recentSmartMixGenres: ArrayDeque<String> = ArrayDeque()
    // Cluster genres of the last few SEED-TRACK smart mixes, oldest first: the
    // generator's primary-seed pick avoids their exact genres, and a family hop
    // avoids the families of the newest ones, so consecutive mixes rotate.
    private val recentSeedClusterGenres: ArrayDeque<Set<String>> = ArrayDeque()
    // The cluster rotation is the one cool-down that must outlive the process:
    // Android kills a backgrounded app routinely, and an empty window let the next
    // mix rebuild the cluster the previous one just used. Hydrated lazily on first
    // use rather than in init{}, so a FAB tap cannot race the load and read empty.
    private var clusterRotationHydrated = false

    /**
     * The track/artist/genre cool-down windows are persisted for the same reason the
     * cluster rotation is. They used to live only in memory, so a process death
     * (routine on Android for a backgrounded app) reset almost all of the cross-mix
     * repetition protection and the next mix could rebuild what the last one served.
     * Hydrated lazily on first use, never in init{}, so a FAB tap cannot race the
     * load and read empty.
     */
    private var cooldownHydrated = false

    // ---- Tuning knobs (read fresh from settings per build) ----
    private var smartMixVariety = 0.5
    private var smartMixDiscovery = 0.5
    private var smartMixLength = 0.5
    private var smartMixStrictness = 0.5

    @Volatile private var expansionPrefetchJob: Job? = null
    // The coroutine running the current build (the caller's launch). Held so an
    // account switch can cancel an in-flight build before wiping its state, the
    // way the old DiscoverViewModel cancelled its radioStartJob on reset.
    @Volatile private var activeBuildJob: Job? = null

    /**
     * The AI mix whose tracks are still being appended, or that has not been settled yet. Its
     * job runs on [scope], outside any build, and is ended by [settleAiMix] at the start of the
     * next Smart Mix or Genre Radio, before that build touches the queue. It also ends by
     * itself: at the last track, when the queue is no longer the AI mix, and after repeated
     * failed appends, which is how a lost connection ends it.
     */
    @Volatile private var aiRun: AiMixRun? = null
    private val _aiBuilding = MutableStateFlow(false)

    /** True while the AI engine is building the start of a Smart Mix, for the text of an overlay. */
    val aiBuilding: StateFlow<Boolean> = _aiBuilding.asStateFlow()

    init {
        scope.launch {
            sessionEventBus.resets.collect { resetForAccountSwitch() }
        }
    }

    private suspend fun resetForAccountSwitch() {
        Log.d(TAG, "Session reset: dropping in-memory mix state")
        // Cancel AND join the in-flight build first so it cannot read these maps
        // mid-clear (or replace the new account's queue with the old account's mix).
        activeBuildJob?.cancelAndJoin()
        // The old account's AI mix stops, and what it played says nothing about the new library.
        aiRun?.let { run ->
            run.session.settle()
            run.job.cancelAndJoin()
        }
        aiRun = null
        expansionPrefetchJob?.cancel()
        artistByUri = emptyMap()
        genreArtists = emptyMap()
        strictGenreArtists = emptyMap()
        selfLoadedContextAtMs = 0L
        selfLoadedExcluded = emptySet()
        bllArtistScoreMap = emptyMap()
        bllArtistNames = emptyMap()
        artistDominantDecades = emptyMap()
        smartArtistScoreMap = emptyMap()
        excludedArtistUris = emptySet()
        excludedTrackUris = emptySet()
        excludedTrackKeys = emptySet()
        blockedArtists = BlockedArtists.NONE
        recentSmartMixHistory.clear()
        recentSmartMixArtists.clear()
        recentSmartMixGenres.clear()
        recentSeedClusterGenres.clear()
        // A different account is a different library, so the persisted rotation
        // window is meaningless; drop it and re-hydrate on the next build.
        clusterRotationHydrated = false
        persistClusterRotation()
        // Same reasoning for the cool-down windows: another account is another
        // library, so its recent tracks and artists say nothing here.
        cooldownHydrated = false
        persistCooldowns()
        anchorFamiliesCache = emptySet()
        anchorFamiliesAtMs = 0L
    }

    // ---------------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------------

    /**
     * Builds and plays a Smart Mix. With [request], what the listener asked to hear, only the AI
     * engine can build it: the classic engine cannot follow a description, so a described mix
     * that the AI engine does not start ends as [MixResult.AiDeclined], [MixResult.StartTimeout]
     * or [MixResult.Failed], and the queue is not touched.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun playSmartMix(queueId: String, context: LibraryContext? = null, request: String? = null): MixResult {
        if (queueId.isBlank()) return MixResult.NoPlayer
        // Cleaned once here, so the prompt, the log and the recent requests all hold the same text.
        val described = request?.let(::sanitizeMixRequest)
        if (described != null && described.isEmpty()) return MixResult.AiDeclined
        if (!buildMutex.tryLock()) return MixResult.Busy
        activeBuildJob = currentCoroutineContext()[Job]
        try {
            refreshTuning()
            hydrateCooldowns()
            settleAiMix()
            refreshSmartFiltersForMix()
            val aiFellBack = when (val ai = playAiMix(queueId, described)) {
                AiAttempt.NotTried -> false
                AiAttempt.FellBack -> true
                is AiAttempt.Done -> return ai.result
            }
            ensureContext(context)
            ensureBllArtistScoresLoaded()
            ensureArtistDecadesLoaded()
            val mixResult = buildSmartMixTracks()
            if (mixResult.tracks.size < SMART_MIX_MIN_TRACKS) return MixResult.NotEnoughData
            playGeneratedMix(
                queueId, mixResult.tracks, mixResult.genre, "smartMix", mixResult.clusterGenres,
                origins = mixResult.origins.ifEmpty { mixResult.tracks.associate { it.uri to GENRE_ENGINE_ORIGIN } }
            )
            return MixResult.Played(mixResult.tracks.size, mixResult.genre, afterAiFallback = aiFellBack)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "playSmartMix failed", e)
            return MixResult.Failed("Failed to generate smart mix")
        } finally {
            activeBuildJob = null
            buildMutex.unlock()
        }
    }

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    suspend fun playGenreRadio(queueId: String, genre: String, context: LibraryContext? = null): MixResult {
        if (queueId.isBlank()) return MixResult.NoPlayer
        if (!buildMutex.tryLock()) return MixResult.Busy
        activeBuildJob = currentCoroutineContext()[Job]
        try {
            refreshTuning()
            hydrateCooldowns()
            settleAiMix()
            refreshSmartFiltersForMix()
            ensureContext(context)
            ensureBllArtistScoresLoaded()
            ensureArtistDecadesLoaded()

            // [genre] arrives from a tile, a shortcut, Insights or a car browse id,
            // any of which may spell it differently from the maps' source.
            val genreMapKey = genreKey(genre)
            val strictCandidates = filteredGenreCandidateUris(strictGenreArtists[genreMapKey])
            val broadCandidates = filteredGenreCandidateUris(genreArtists[genreMapKey])
            val baseCandidateUris = when {
                strictCandidates.size >= GENRE_RADIO_MIN_STRICT_CANDIDATES -> strictCandidates
                strictCandidates.isNotEmpty() -> (strictCandidates + broadCandidates)
                    .distinctBy { uri -> MediaIdentity.artistKeyFromUri(uri) ?: uri }
                else -> broadCandidates
            }
            if (baseCandidateUris.isEmpty()) return MixResult.NoMatchingArtists

            val wasPlayingBefore = playerRepository.selectedPlayer.value?.state == PlaybackState.PLAYING
            val baselineTrackUri = playerRepository.queueState.value?.currentItem?.track?.uri

            // Primary path: a finite, coherent seed-track radio for this genre (same
            // engine as Smart Mix, seeded from the user's in-genre tracks). Falls
            // through to the server radio when there are too few in-genre seeds.
            val seedMix = buildGenreRadioSeedMix(genre)
            if (seedMix.tracks.size >= SMART_MIX_MIN_TRACKS) {
                playGeneratedMix(queueId, seedMix.tracks, genre, "genreRadio[$genre]", origins = seedMix.origins)
                return MixResult.Played(seedMix.tracks.size, genre)
            }
            Log.d(
                TAG,
                "Genre radio '$genre': seed-track yielded ${seedMix.tracks.size} " +
                    "(<$SMART_MIX_MIN_TRACKS), using server radio"
            )

            val focusDecade = loadGenreRadioFocusDecade(genre, baseCandidateUris)
            val rankedUris = rankGenreRadioArtistUris(baseCandidateUris, focusDecade)
            val libraryUris = prioritizeDecadeCoherentUris(rankedUris, focusDecade)
                .take(MAX_GENRE_RADIO_ARTIST_URIS)
            if (libraryUris.isEmpty()) return MixResult.NoMatchingArtists

            val discoveryUris = resolveDiscoverySeeds(libraryUris, genre)
            val allSeeds = (libraryUris + discoveryUris).distinct()

            Log.d(
                TAG,
                "playGenreRadio: genre='$genre', strict=${strictCandidates.size}, " +
                    "broad=${broadCandidates.size}, decadeFocus=$focusDecade, " +
                    "library=${libraryUris.size}, discovery=${discoveryUris.size}"
            )
            allSeeds.forEachIndexed { i, uri ->
                val key = MediaIdentity.artistKeyFromUri(uri)
                val name = artistByUri[key]?.name ?: artistByUri[uri]?.name ?: uri
                val bll = bllArtistScoreMap[key ?: uri]?.let { String.format("%.2f", it) } ?: "-"
                val decade = artistDominantDecades[key ?: uri]?.toString() ?: "-"
                val tag = if (uri in discoveryUris) " [DISCOVERY]" else ""
                Log.d(TAG, "  seed #${i + 1}: $name (bll=$bll, decade=$decade)$tag $uri")
            }
            val requestAccepted = startGenreRadioWithFallback(queueId, genre, allSeeds)
            if (!requestAccepted) {
                Log.w(TAG, "playGenreRadio: all seed attempts failed for genre='$genre'")
                return MixResult.Failed("Failed to start $genre radio")
            }
            val started = waitForGenreRadioStart(wasPlayingBefore, baselineTrackUri)
            if (!started) {
                Log.w(TAG, "playGenreRadio: start confirmation timeout for genre='$genre'")
                return MixResult.StartTimeout
            }
            sanitizeGenreRadioQueue(queueId, genre)
            logQueueContents(queueId, "genreRadio[$genre]", awaitQueueItems = true) { SERVER_RADIO_ORIGIN }
            return MixResult.Started
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "playGenreRadio failed", e)
            return MixResult.Failed("Failed to start $genre radio")
        } finally {
            activeBuildJob = null
            buildMutex.unlock()
        }
    }

    // ---------------------------------------------------------------------------
    // AI Smart Mix
    // ---------------------------------------------------------------------------

    private sealed interface AiAttempt {
        /** The AI engine is off. */
        data object NotTried : AiAttempt

        /** The AI engine gave no mix and did not touch the queue: the classic engine builds one. */
        data object FellBack : AiAttempt

        /** The AI engine decided the outcome. */
        data class Done(val result: MixResult) : AiAttempt
    }

    /**
     * Builds the Smart Mix with the AI engine when the listener turned it on. The call returns
     * when the first tracks play, and the rest of the mix is appended by [aiRun] afterwards.
     * When nothing plays within [AI_MIX_START_TIMEOUT_MS], the run is given up and the classic
     * engine takes over, unless the replace is already on the way: then its answer decides.
     * A mix the listener [described] never reaches the classic engine: every outcome is [AiAttempt.Done].
     * The exclusions and the cooldown are the classic engine's ([currentRecency]), so both
     * engines keep the same rules.
     *
     * A run is never left without an owner. Whatever ends the wait (the start, the timeout, a
     * cancel of the caller in either window), the run is taken over by [adopt] in a section that
     * cannot be cancelled. That section waits for the answer of a replace that is on the way, so
     * it can last as long as one server command may take (about 30 s), and a Smart Mix or Genre
     * Radio asked for meanwhile answers Busy.
     */
    private suspend fun playAiMix(queueId: String, described: String?): AiAttempt {
        val settings = aiMixSettings()
        if (settings?.enabled != true) {
            return if (described == null) AiAttempt.NotTried else AiAttempt.Done(MixResult.Failed(AI_NOT_CONFIGURED))
        }
        _aiBuilding.value = true
        try {
            // A described mix has no classic mix to fall back to and searches more, so it may take longer.
            val timeoutMs = when {
                described == null -> AI_MIX_START_TIMEOUT_MS
                settings.webSearch -> SEARCHED_MIX_START_TIMEOUT_MS
                else -> DESCRIBED_MIX_START_TIMEOUT_MS
            }
            val run = aiMixDelivery.launch(scope, queueId, aiMixRequest(queueId, described, timeoutMs))
            val inTime = try {
                withTimeoutOrNull(timeoutMs) { run.start.await() }
            } catch (e: CancellationException) {
                // The caller left during the wait.
                withContext(NonCancellable) { adopt(run, run.stopBeforeStart()) }
                throw e
            }
            if (inTime == null) Log.d(AiMixDelivery.TAG, "AI mix not started within $timeoutMs ms")
            val start = withContext(NonCancellable) { (inTime ?: run.stopBeforeStart()).also { adopt(run, it) } }
            return when (start) {
                is AiMixStart.Playing -> {
                    if (described != null) rememberMixRequest(described)
                    AiAttempt.Done(MixResult.AiStarted(start.name))
                }
                is AiMixStart.FellBack -> if (described == null) {
                    Log.d(AiMixDelivery.TAG, "AI mix gave no mix (${start.reason}), building the classic mix")
                    AiAttempt.FellBack
                } else {
                    Log.d(AiMixDelivery.TAG, "described AI mix gave no mix (${start.reason})")
                    AiAttempt.Done(describedMixResult(start.reason, timedOut = inTime == null))
                }
                is AiMixStart.Failed -> AiAttempt.Done(MixResult.Failed("Failed to start the AI mix"))
            }
        } finally {
            _aiBuilding.value = false
        }
    }

    /**
     * Takes over a run whose start is decided, under the build mutex. A mix that plays goes on
     * appending. A start that got no answer may have put its tracks on the queue, so they enter
     * the cooldown like played ones. A run that gave no mix has ended or is ended here.
     */
    private suspend fun adopt(run: AiMixRun, start: AiMixStart) {
        when (start) {
            is AiMixStart.Playing -> keepAppending(run)
            is AiMixStart.Failed -> {
                run.job.cancelAndJoin()
                commitAiMixCooldown(run.session)
            }
            is AiMixStart.FellBack -> run.job.cancelAndJoin()
        }
    }

    /** The AI settings, or null when they cannot be read, which must not fail the classic Smart Mix. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun aiMixSettings(): AiMixSettings? =
        try {
            aiMixSettingsStore.settings.first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(AiMixDelivery.TAG, "AI mix settings not read: ${e.javaClass.simpleName}")
            null
        }

    /** What the listener is told when a described mix did not start. The queue was not touched. */
    private fun describedMixResult(reason: AiMixFallBack, timedOut: Boolean): MixResult = when {
        reason == AiMixFallBack.NOT_MUSIC -> MixResult.AiDeclined
        // An answer that ended with too little is the outcome, also when it landed with the timeout.
        reason == AiMixFallBack.NO_TRACKS || reason == AiMixFallBack.TOO_FEW -> MixResult.Failed(DESCRIBED_MIX_TOO_FEW)
        timedOut -> MixResult.StartTimeout
        reason == AiMixFallBack.NOT_CONFIGURED -> MixResult.Failed(AI_NOT_CONFIGURED)
        else -> MixResult.Failed(DESCRIBED_MIX_FAILED)
    }

    /** Keeps a request that built a mix for reuse. A write that fails loses only the suggestion. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun rememberMixRequest(request: String) {
        try {
            aiMixSettingsStore.addRecentRequest(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(AiMixDelivery.TAG, "recent request not stored: ${e.javaClass.simpleName}")
        }
    }

    private fun aiMixRequest(queueId: String, described: String?, startWindowMs: Long) = AiMixRequest(
        described = described,
        nowPlaying = if (described == null) null else playerRepository.currentItemOfPlayer(queueId)?.track?.takeIf { it.mediaType == MediaType.TRACK },
        startWindowMs = startWindowMs,
        discovery = smartMixDiscovery,
        recency = currentRecency(),
        nowMs = System.currentTimeMillis(),
        localNow = LocalDateTime.now(),
        random = kotlin.random.Random.Default,
    )

    /**
     * Lets a started run append its tracks after the build returned, and settles it when it
     * ends by itself. The cooldown write runs under the build mutex, so a Smart Mix or Genre
     * Radio asked for in that moment answers Busy.
     */
    private fun keepAppending(run: AiMixRun) {
        aiRun = run
        scope.launch {
            run.job.join()
            // The cooldown windows belong to whoever holds the build mutex.
            buildMutex.withLock {
                if (aiRun === run) aiRun = null
                commitAiMixCooldown(run.session)
            }
        }
    }

    /**
     * Stops the appends of the previous AI mix and records what it played. Called at the start
     * of every build, under the build mutex and before the build touches the queue, so a new
     * mix never races the appends of the old one. The appends stay stopped also when that build
     * then replaces nothing (not enough data, a failure): the old mix keeps the tracks it has.
     */
    private suspend fun settleAiMix() {
        val run = aiRun ?: return
        aiRun = null
        run.job.cancelAndJoin()
        commitAiMixCooldown(run.session)
    }

    /**
     * The tracks an AI mix put on the queue enter the track and artist cooldown windows, so a
     * mix of either engine right after it does not repeat them. The seed-cluster rotation is
     * the classic engine's alone.
     */
    private suspend fun commitAiMixCooldown(session: AiMixSession) {
        if (!session.settle()) return
        val tracks = session.tracks
        if (tracks.isEmpty()) return
        val accepted = QueueLoadResult(tracks.map { it.uri }, emptyList(), replacedQueue = true)
        commitMixCooldowns(tracks, accepted, pickedGenre = null, clusterGenres = emptySet())
    }

    // ---------------------------------------------------------------------------
    // Context / scoring loaders
    // ---------------------------------------------------------------------------

    private suspend fun refreshTuning() {
        smartMixVariety = settingsRepository.smartMixVariety.first().toDouble()
        smartMixDiscovery = settingsRepository.smartMixDiscovery.first().toDouble()
        smartMixLength = settingsRepository.smartMixLength.first().toDouble()
        smartMixStrictness = settingsRepository.smartMixStrictness.first().toDouble()
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun ensureContext(context: LibraryContext?) {
        if (context != null) {
            artistByUri = context.artistByUri
            genreArtists = context.genreArtists
            strictGenreArtists = context.strictGenreArtists
            return
        }
        // Car path: no UI-maintained context. Self-load via the same loader the
        // Discover screen uses, reusing a recent load within a short TTL so a Smart
        // Mix immediately followed by a Genre Radio does not reload the library.
        val fresh = artistByUri.isNotEmpty() &&
            selfLoadedExcluded == excludedArtistUris &&
            System.currentTimeMillis() - selfLoadedContextAtMs < CONTEXT_SELF_LOAD_TTL_MS
        if (fresh) return
        val bundle = contentLoader.load(excludedArtistUris)
        artistByUri = bundle.mergedArtists.mapNotNull { artist ->
            artist.canonicalKey()?.let { it to artist }
        }.toMap()
        genreArtists = bundle.genreArtists
        strictGenreArtists = bundle.strictGenreArtists
        selfLoadedContextAtMs = System.currentTimeMillis()
        selfLoadedExcluded = excludedArtistUris
        Log.d(TAG, "Self-loaded mix context: ${artistByUri.size} artists, ${genreArtists.size} genres")
    }

    private suspend fun refreshSmartFiltersForMix() {
        // Blocked artists are an EXPLICIT user action: always excluded, even when
        // Smart Listening (the preference-learning layer) is off.
        val blockedInfos = smartListeningRepository.getBlockedArtists()
        val blocked = blockedInfos.map { it.artistUri }.toSet()
        blockedArtists = BlockedArtists(
            uris = blocked,
            names = blockedInfos.mapNotNull { it.artistName?.takeIf(String::isNotBlank) }
        )
        val smartListeningEnabled = settingsRepository.smartListeningEnabled.first()
        if (smartListeningEnabled) {
            val suppressed = smartListeningRepository.getSuppressedArtistUris(days = 120)
            val metrics = smartListeningRepository.getArtistMetrics(days = 120)
            excludedArtistUris = blocked + suppressed
            val excludedTracks = smartListeningRepository.getMixExcludedTracks()
            excludedTrackUris = excludedTracks.uris
            excludedTrackKeys = excludedTracks.keys
            smartArtistScoreMap = metrics.mapValues { it.value.score }
        } else {
            excludedArtistUris = blocked
            excludedTrackUris = emptySet()
            excludedTrackKeys = emptySet()
            smartArtistScoreMap = emptyMap()
        }
        refreshAnchorFamilies()
    }

    /**
     * Which families may anchor a mix, cached because the underlying shares move by
     * days. Independent of the Smart Listening toggle: it reads plain play history,
     * not the preference-learning tables. A failure costs the floor, never the mix.
     */
    private suspend fun refreshAnchorFamilies() {
        val now = System.currentTimeMillis()
        if (now - anchorFamiliesAtMs < ANCHOR_FAMILIES_TTL_MS) return
        anchorFamiliesAtMs = now
        anchorFamiliesCache = try {
            val families = anchorFamilies(
                rows = playHistoryRepository.getGenrePlayRows(
                    now - ANCHOR_SHARE_WINDOW_DAYS * 86_400_000L
                ),
                organicRows = playHistoryRepository.getOrganicGenrePlayRows(
                    now - ANCHOR_ORGANIC_WINDOW_DAYS * 86_400_000L
                ),
                minShare = ANCHOR_MIN_SHARE,
                organicDoorPlays = ANCHOR_ORGANIC_DOOR_PLAYS
            )
            Log.d(TAG, "anchor families: ${families.sorted()}")
            families
        } catch (e: Exception) {
            Log.w(TAG, "anchor families failed: ${e.message}")
            emptySet()
        }
    }

    private suspend fun ensureBllArtistScoresLoaded() {
        if (bllArtistScoreMap.isNotEmpty()) return
        val rows = try {
            playHistoryRepository.getScoredArtists(days = 90, limit = BLL_ARTIST_SCORE_LIMIT)
        } catch (_: Exception) {
            emptyList()
        }
        bllArtistScoreMap = rows.toScoreMap()
        bllArtistNames = rows.associate { it.artistUri to it.artistName }
    }

    private suspend fun ensureArtistDecadesLoaded() {
        if (artistDominantDecades.isNotEmpty()) return
        artistDominantDecades = try {
            playHistoryRepository.getArtistDominantDecades(days = ARTIST_DECADE_LOOKBACK_DAYS)
        } catch (_: Exception) {
            emptyMap()
        }
    }

    // ---------------------------------------------------------------------------
    // Shared play path
    // ---------------------------------------------------------------------------

    // Shared play path for a generated finite mix (Smart Mix + seed-track Genre
    // Radio): mark the queue smart-generated, record recent history/artists/genre
    // for the next round's cool-down, then replace the queue. Autoplay is left
    // untouched (MA 2.9.1 atomic replace keeps the curated list clean).
    /**
     * Queue the mix, and if the server chokes on one item, queue the rest anyway.
     *
     * A whole mix is sent as ONE play_media, so a single unplayable item takes
     * all thirty tracks down with it. Music Assistant 2.9.10 fails the entire
     * call with "year must be in 1..9999, not 0" when any track's album carries
     * an invalid release date - the underlying deezer-python guard only catches
     * the literal "0000-00-00", so "0000-01-01" reaches strptime and raises.
     * Nothing is wrong with the mix: it is fully built by then, and the year is
     * album metadata that playback never needs.
     *
     * There is no cheap way to spot the bad item in advance (get_track on it
     * succeeds; only loading its album fails), so this pays nothing in the
     * normal case and only splits after a failure: first into chunks, then, for
     * a chunk that also fails, one track at a time, so only the genuinely
     * unloadable item is lost.
     *
     * The listener's existing queue is assumed intact after a rejected replace.
     * That holds for this failure: the server raises while RESOLVING the items,
     * before it touches the queue, and a successful replace on MA 2.9.1+ is
     * atomic (upstream PR #3753). If a future failure mode ever reported
     * otherwise, this would need to verify the queue rather than assume it.
     */
    private suspend fun playMediaSalvagingBadItems(queueId: String, uris: List<String>): QueueLoadResult {
        if (uris.isEmpty()) return QueueLoadResult(emptyList(), emptyList(), replacedQueue = false)
        try {
            musicRepository.playMedia(queueId, uris, option = "replace", awaitResponse = true)
            return QueueLoadResult(uris, emptyList(), replacedQueue = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: MaApiException) {
            // Splitting is for a REFUSAL, where the server answered and named the
            // problem, so the bad item can be isolated. A timeout is not an answer: the
            // request may have landed and simply been slow, and splitting it then both
            // risks queueing the same tracks twice and multiplies the wait by the number
            // of chunks. Measured on a briefly slow server, that turned one mix into
            // more than five minutes of apparently frozen UI.
            if (e.isTimeout) throw e
            Log.w(TAG, "play_media refused ${uris.size} tracks (${e.message}), retrying in chunks")
        } catch (e: Exception) {
            Log.w(TAG, "play_media rejected ${uris.size} tracks (${e.message}), retrying in chunks")
        }

        val accepted = mutableListOf<String>()
        val rejected = mutableListOf<String>()
        var first = true
        for (chunk in uris.chunked(PLAY_MEDIA_SALVAGE_CHUNK)) {
            // The first chunk that lands owns the queue; the rest append to it.
            if (sendChunk(queueId, chunk, first)) {
                accepted += chunk
                first = false
                continue
            }
            // One unloadable track fails the whole request it travels in, so a
            // failed chunk is retried a track at a time rather than written off:
            // otherwise a single bad item silently costs up to four good ones.
            for (uri in chunk) {
                if (sendChunk(queueId, listOf(uri), first)) {
                    accepted += uri
                    first = false
                } else {
                    rejected += uri
                }
            }
        }
        Log.d(TAG, "play_media salvage: queued ${accepted.size}, dropped ${rejected.size}")
        if (accepted.isEmpty()) error("Music Assistant rejected every track in this mix")
        return QueueLoadResult(accepted, rejected, replacedQueue = true)
    }

    /** One salvage attempt. False means the server would not take these tracks. */
    private suspend fun sendChunk(queueId: String, uris: List<String>, owns: Boolean): Boolean =
        try {
            musicRepository.playMedia(
                queueId = queueId,
                uris = uris,
                option = if (owns) "replace" else "add",
                awaitResponse = true
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "server would not load ${uris.size} track(s): ${e.message}")
            false
        }

    /**
     * Delivers the mix and only then records what it consumed.
     *
     * Order matters. These cooldowns used to be written during the build, before
     * anyone knew what Music Assistant would take, so a delivery that failed still
     * suppressed all 33 tracks and their artists from future mixes. That is not a
     * rare edge: the server fails the whole `play_media` call when any item carries
     * a zero year, measured 21 times in 24 hours. A build that is cancelled or
     * rejected must cost nothing.
     */
    private suspend fun playGeneratedMix(
        queueId: String,
        tracks: List<Track>,
        pickedGenre: String?,
        logSource: String,
        clusterGenres: Set<String> = emptySet(),
        origins: Map<String, String> = emptyMap()
    ) {
        val result = withGeneratedQueueMode(
            queueId,
            PlayerRepository.QueueFilterMode.SMART_GENERATED,
            delivered = tracks
        ) {
            playMediaSalvagingBadItems(
                queueId,
                tracks.mapNotNull { it.uri.takeIf(String::isNotBlank) }
            )
        }
        commitMixCooldowns(tracks, result, pickedGenre, clusterGenres)
        logQueueContents(queueId, logSource, awaitQueueItems = true, origins = originLookup(tracks, origins))
    }

    /**
     * Runs [deliver] with the queue's filter mode set to [mode], and makes the mode stick only
     * if the server takes the list.
     *
     * The mode is set before the call, because the server announces the new current track
     * before it answers and that play must already count as generated. It used to be set with
     * [PlayerRepository.setQueueFilterMode], which also filters the queue at once: that ran on
     * the listener's OWN queue, before the mix replaced it, and stayed applied when the server
     * then refused the mix. Now the queue is filtered only after delivery, and a refusal (an
     * error, or a result [accepted] rejects) puts the previous mode back. A timeout, a lost
     * connection or a cancellation leaves the mode as set, because the list may have landed.
     * [delivered] are the tracks of a list the app chose, which let the mode survive a reconnect.
     */
    private suspend fun <T> withGeneratedQueueMode(
        queueId: String,
        mode: PlayerRepository.QueueFilterMode,
        delivered: List<Track> = emptyList(),
        accepted: (T) -> Boolean = { true },
        deliver: suspend () -> T
    ): T {
        val previous = playerRepository.prepareQueueFilterMode(queueId, mode, delivered)
        val outcome = try {
            deliver()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!(e is MaApiException && e.mayHaveTakenEffect)) playerRepository.revertQueueFilterMode(queueId, previous)
            throw e
        }
        if (accepted(outcome)) {
            playerRepository.commitQueueFilterMode(queueId)
        } else {
            playerRepository.revertQueueFilterMode(queueId, previous)
        }
        return outcome
    }

    /**
     * Cooldown bookkeeping for a mix the server accepted, keyed strictly on
     * [QueueLoadResult.acceptedUris]. A partially accepted mix consumes only its
     * accepted half, so the tracks the listener never got a chance to hear stay
     * eligible next time.
     */
    private suspend fun commitMixCooldowns(
        tracks: List<Track>,
        result: QueueLoadResult,
        pickedGenre: String?,
        clusterGenres: Set<String>
    ) {
        val consumed = cooldownFor(tracks, result)
        if (consumed.trackUris.isEmpty()) return
        if (result.rejectedUris.isNotEmpty()) {
            Log.d(
                TAG,
                "cooldown: committing ${consumed.trackUris.size} accepted, " +
                    "skipping ${result.rejectedUris.size} the server refused"
            )
        }
        recentSmartMixHistory.addLast(consumed.trackUris)
        while (recentSmartMixHistory.size > SMART_MIX_HISTORY_DEPTH) recentSmartMixHistory.removeFirst()

        val acceptedArtistKeys = consumed.artistKeys
        if (acceptedArtistKeys.isNotEmpty()) {
            recentSmartMixArtists.addLast(acceptedArtistKeys)
            while (recentSmartMixArtists.size > RECENT_ARTIST_HISTORY_DEPTH) recentSmartMixArtists.removeFirst()
        }
        pickedGenre?.let { picked ->
            recentSmartMixGenres.addLast(normalizeGenre(picked))
            while (recentSmartMixGenres.size > RECENT_GENRE_EXCLUSION_DEPTH) recentSmartMixGenres.removeFirst()
        }
        // The seed cluster's rotation slot is spent here too, for the same reason:
        // a cluster whose mix never reached the queue should still be reachable.
        if (clusterGenres.isNotEmpty()) {
            recentSeedClusterGenres.addLast(clusterGenres)
            while (recentSeedClusterGenres.size > SEED_CLUSTER_ROTATION_DEPTH) {
                recentSeedClusterGenres.removeFirst()
            }
            persistClusterRotation()
        }
        // Written once per accepted delivery, after the windows have been trimmed,
        // so what lands on disk is exactly what this process now holds.
        persistCooldowns()
    }

    // ---------------------------------------------------------------------------
    // Smart Mix build
    // ---------------------------------------------------------------------------

    private fun smartMixTrackTarget(): Int = smartMixTrackTargetFor(smartMixLength)

    private suspend fun buildSeedTrackMix(): SmartMixResult {
        hydrateClusterRotation()
        val target = smartMixTrackTarget()
        val result = seedTrackMixGenerator.buildSmartMix(seedTuning(), target, currentRecency())
        // The cluster's rotation slot is NOT consumed here. It used to be, guarded
        // only by "the mix is long enough", which still burned a slot for a mix the
        // server then refused. It is carried out to [commitMixCooldowns] and spent
        // once the queue has accepted something.
        val clusterGenres = if (result.tracks.size >= seedMixMinTracks(target)) {
            result.clusterGenres
        } else {
            emptySet()
        }
        // Name the mix after the cluster it anchored on. This used to be null, so
        // the phone fell back to the generic "Smart mix ready" on every seed-track
        // run and only ever named a genre on the rarer genre-engine fallback.
        return SmartMixResult(result.tracks, result.clusterLabel, clusterGenres, result.origins)
    }

    /**
     * Load the persisted cluster rotation window once per process. A failure here
     * only costs variety, never the mix, so it degrades to the in-memory window.
     */
    /**
     * Loads the persisted recent-mix windows once per process.
     *
     * Only fills what this process has not already recorded itself, so a mix built
     * before the hydration cannot be overwritten by an older stored window. A
     * failure here costs variety, never the mix.
     */
    private suspend fun hydrateCooldowns() {
        if (cooldownHydrated) return
        cooldownHydrated = true
        try {
            if (recentSmartMixHistory.isEmpty()) {
                settingsRepository.recentMixTrackUris.first()
                    .takeLast(SMART_MIX_HISTORY_DEPTH)
                    .forEach { recentSmartMixHistory.addLast(it) }
            }
            if (recentSmartMixArtists.isEmpty()) {
                settingsRepository.recentMixArtistKeys.first()
                    .takeLast(RECENT_ARTIST_HISTORY_DEPTH)
                    .forEach { recentSmartMixArtists.addLast(it) }
            }
            if (recentSmartMixGenres.isEmpty()) {
                settingsRepository.recentMixGenres.first()
                    .takeLast(RECENT_GENRE_EXCLUSION_DEPTH)
                    .forEach { recentSmartMixGenres.addLast(it) }
            }
            Log.d(
                TAG,
                "cooldown: hydrated ${recentSmartMixHistory.size} track windows, " +
                    "${recentSmartMixArtists.size} artist windows, " +
                    "${recentSmartMixGenres.size} genres"
            )
        } catch (e: Exception) {
            Log.w(TAG, "cooldown hydrate failed: ${e.message}")
        }
    }

    private suspend fun persistCooldowns() {
        try {
            settingsRepository.setRecentMixTrackUris(recentSmartMixHistory.toList())
            settingsRepository.setRecentMixArtistKeys(recentSmartMixArtists.toList())
            settingsRepository.setRecentMixGenres(recentSmartMixGenres.toList())
        } catch (e: Exception) {
            Log.w(TAG, "cooldown persist failed: ${e.message}")
        }
    }

    private suspend fun hydrateClusterRotation() {
        if (clusterRotationHydrated) return
        clusterRotationHydrated = true
        try {
            val stored = settingsRepository.recentSeedClusterGenres.first()
            if (stored.isEmpty()) return
            // Only fill what this process has not already recorded itself.
            if (recentSeedClusterGenres.isEmpty()) {
                stored.takeLast(SEED_CLUSTER_ROTATION_DEPTH)
                    .forEach { recentSeedClusterGenres.addLast(it) }
            }
            Log.d(TAG, "cluster rotation: hydrated ${recentSeedClusterGenres.size} recent clusters")
        } catch (e: Exception) {
            Log.w(TAG, "cluster rotation hydrate failed: ${e.message}")
        }
    }

    private suspend fun persistClusterRotation() {
        try {
            settingsRepository.setRecentSeedClusterGenres(recentSeedClusterGenres.toList())
        } catch (e: Exception) {
            Log.w(TAG, "cluster rotation persist failed: ${e.message}")
        }
    }

    private suspend fun buildGenreRadioSeedMix(genre: String): SeedTrackMixGenerator.SeedMixResult =
        seedTrackMixGenerator.buildGenreRadio(genre, seedTuning(), smartMixTrackTarget(), currentRecency())

    private fun seedTuning() =
        SeedTrackMixGenerator.Tuning(smartMixVariety, smartMixDiscovery, smartMixStrictness)

    private fun currentRecency() = SeedTrackMixGenerator.Recency(
        excludedTrackUris = excludedTrackUris,
        excludedTrackKeys = excludedTrackKeys,
        anchorFamilies = anchorFamiliesCache,
        recentArtistWindows = recentSmartMixArtists.toList(),
        recentMixTrackUris = recentSmartMixHistory.flatten().toSet(),
        blockedArtists = blockedArtists,
        recentClusters = recentSeedClusterGenres.toList()
    )

    private suspend fun buildSmartMixTracks(): SmartMixResult {
        // No Last.fm precondition: the seed-track engine asks Music Assistant
        // for both similarity and genre, so it works on any server, with or
        // without an API key.
        val seedResult = try {
            buildSeedTrackMix()
        } catch (e: CancellationException) {
            // A cancelled build is not a failed one: the caller went away, usually
            // because a second Smart Mix was asked for while this one was still
            // fetching. Falling into the genre engine there does work nobody is
            // waiting for and can leave the queue holding the mix that lost the
            // race. Seen in the field on 2026-08-30, two taps twelve seconds
            // apart: "similar_artists failed for 79: Job was cancelled" followed
            // by the genre engine starting anyway.
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Seed-track mix failed, falling back to genre engine: ${e.message}")
            SmartMixResult(emptyList(), null)
        }
        val minTracks = seedMixMinTracks(smartMixTrackTarget())
        if (seedResult.tracks.size >= minTracks) {
            Log.d(TAG, "Seed-track mix produced ${seedResult.tracks.size} tracks")
            return seedResult
        }
        Log.d(TAG, "Seed-track mix yielded ${seedResult.tracks.size} (<$minTracks), trying genre engine")
        val genreResult = buildGenreSmartMixTracks()
        // Keep whichever is longer. The genre engine is the fallback for a SHORT
        // seed mix, so handing back an even shorter one is the one outcome that
        // cannot be right: an 18-track seed mix was once replaced by a 14-track
        // genre mix, leaving the user worse off than if we had not checked.
        if (genreResult.tracks.size >= seedResult.tracks.size) return genreResult
        Log.d(TAG, "Genre engine gave ${genreResult.tracks.size}, keeping the seed mix")
        return seedResult
    }

    /** A seed-track mix is only worth preferring if it is close to the length asked for. */
    private fun seedMixMinTracks(target: Int): Int =
        maxOf(SMART_MIX_MIN_TRACKS, (target * SEED_MIX_MIN_TARGET_SHARE).roundToInt())

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private suspend fun buildGenreSmartMixTracks(): SmartMixResult {
        val mixSeed = System.currentTimeMillis()
        val random = kotlin.random.Random(mixSeed)
        val recentMixTrackUris = recentSmartMixHistory.flatten().toSet()
        val mixExcludedTrackUris = excludedTrackUris + recentMixTrackUris
        val recentArtistWindows = recentSmartMixArtists.toList()
        val rawArtistScores = try {
            playHistoryRepository.getScoredArtists(days = 120, limit = 40)
        } catch (_: Exception) {
            emptyList()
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
            bllArtistScoreMap
        } else {
            // The BLL map holds no names, so they come from the same getScoredArtists rows,
            // and both scores that MixEngine receives get the same penalty.
            bllArtistScoreMap.mapValues { (uri, score) -> score - cooldownPenalty(uri, bllArtistNames[uri]) }
        }
        val genreScores = try {
            genreRepository.scoredGenres(days = 120, limit = 10)
        } catch (_: Exception) {
            emptyList()
        }
        val recentArtistScores = try {
            playHistoryRepository.getScoredArtists(days = SMART_MIX_RECENT_LOOKBACK_DAYS, limit = 24)
        } catch (_: Exception) {
            emptyList()
        }
        val recentGenreScores = try {
            genreRepository.scoredGenres(days = SMART_MIX_RECENT_LOOKBACK_DAYS, limit = 8)
        } catch (_: Exception) {
            emptyList()
        }
        if (artistScores.isEmpty() && genreScores.isEmpty()) return SmartMixResult(emptyList(), null)
        val genreAdjacencyMap = try {
            genreRepository.adjacencyMap()
        } catch (_: Exception) {
            emptyMap()
        }
        val artistScoreMap = artistScores.toScoreMap()
        val recentArtistScoreMap = recentArtistScores.toScoreMap()
        val daypartAffinity = try {
            playHistoryRepository.getArtistDaypartAffinity(
                targetHour = LocalTime.now().hour,
                days = SMART_MIX_DAYPART_LOOKBACK_DAYS
            )
        } catch (_: Exception) {
            emptyMap()
        }
        val favoriteArtistUris = contentLoader.loadFavoriteArtistKeys(SMART_MIX_FAVORITES_QUERY_LIMIT)
        val favoriteAlbumUris = contentLoader.loadFavoriteAlbumKeys(SMART_MIX_FAVORITES_QUERY_LIMIT)

        val mixGenreArtists = genreArtists.mapValues { (_, uris) ->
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
        val recentlyPickedGenres = recentSmartMixGenres.mapTo(mutableSetOf()) { genreKey(it) }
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

            val adjacentGenres = if (smartMixDiscovery < DISCOVERY_ADJACENT_THRESHOLD) {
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
        val smartMixMode = MixMode.SmartMix(
            artistScores = artistScores,
            genreScores = blendedGenreScores,
            genreArtists = mixGenreArtists,
            recentArtistScoreMap = recentArtistScoreMap,
            daypartAffinityByArtist = daypartAffinity
        )
        val artistOrder = mixEngine.buildArtistOrder(
            mode = smartMixMode,
            bllArtistScoreMap = bllForMix,
            smartArtistScoreMap = smartArtistScoreMap,
            favoriteArtistUris = favoriteArtistUris,
            excludedArtistUris = excludedArtistUris,
            randomSeed = mixSeed,
            discovery = smartMixDiscovery
        )
        if (artistOrder.isEmpty()) return SmartMixResult(emptyList(), null)

        val acceptedGenres = fallbackAcceptedGenres(blendedGenreScores, genreAdjacencyMap)
        val tracksByArtist = fetchTracksByArtist(artistOrder) { _, rawTracks ->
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
                excludedArtistUris = excludedArtistUris,
                excludedTrackUris = mixExcludedTrackUris,
                excludedTrackKeys = excludedTrackKeys,
                favoriteArtistUris = favoriteArtistUris,
                favoriteAlbumUris = favoriteAlbumUris,
                artistBaseScore = { uri ->
                    val key = MediaIdentity.artistKeyFromUri(uri) ?: uri
                    (artistScoreMap[key] ?: bllForMix[key] ?: 0.0) +
                        (recentArtistScoreMap[key] ?: 0.0) * 0.75 +
                        (smartArtistScoreMap[key] ?: 0.0) * 0.5 +
                        daypartTrackBias(daypartAffinity[key])
                },
                target = smartMixTrackTarget(),
                randomSeed = mixSeed + 17L,
                variety = smartMixVariety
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
        val accepted = if (smartMixDiscovery < DISCOVERY_ADJACENT_THRESHOLD) {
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
        excludedTrackUrisForMix: Set<String> = excludedTrackUris,
        bllForMix: Map<String, Double> = bllArtistScoreMap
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

        val smartMixMode = MixMode.SmartMix(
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
            smartArtistScoreMap = smartArtistScoreMap,
            favoriteArtistUris = genreFavorites.toSet(),
            excludedArtistUris = excludedArtistUris,
            randomSeed = mixSeed,
            discovery = smartMixDiscovery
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

        val target = smartMixTrackTarget()
        val baseTracksByArtist = fetchTracksByArtist(artistOrder, transform = trackFilter)
        val estimatedYield = baseTracksByArtist.values.sumOf { minOf(it.size, MIX_MAX_TRACKS_PER_ARTIST) }
        val needExpansion = estimatedYield < target || smartMixDiscovery >= DISCOVERY_EXPANSION_THRESHOLD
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
                excludedArtistUris = excludedArtistUris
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
                    fetchTracksByArtist(newcomers, cacheOnly = true, transform = trackFilter)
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

        if (smartMixDiscovery >= DISCOVERY_EXPANSION_THRESHOLD) {
            scheduleExpansionPrefetch(artistOrder, excludedArtistUris)
        }

        if (tracksByArtist.isEmpty()) return emptyList()

        return mixEngine.buildTracks(
            mode = smartMixMode,
            artistOrder = expandedArtistOrder,
            tracksByArtist = tracksByArtist,
            excludedArtistUris = excludedArtistUris,
            excludedTrackUris = excludedTrackUrisForMix,
            excludedTrackKeys = excludedTrackKeys,
            favoriteArtistUris = genreFavorites.toSet(),
            favoriteAlbumUris = favoriteAlbumUris,
            artistBaseScore = { uri ->
                val key = MediaIdentity.artistKeyFromUri(uri) ?: uri
                (artistScoreMap[key] ?: bllForMix[key] ?: 0.0) +
                    (recentArtistScoreMap[key] ?: 0.0) * 0.75 +
                    (smartArtistScoreMap[key] ?: 0.0) * 0.5 +
                    daypartTrackBias(daypartAffinity[key])
            },
            target = target,
            randomSeed = mixSeed + 17L,
            adjacentGenres = adjacentGenres,
            variety = smartMixVariety
        )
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

    // ---------------------------------------------------------------------------
    // Similar-artist expansion
    // ---------------------------------------------------------------------------

    @Suppress("TooGenericExceptionCaught", "LongMethod", "CyclomaticComplexMethod")
    /**
     * More artists like the ones already in the pool, from Music Assistant.
     *
     * This used to ask Last.fm for similar NAMES and then spend up to
     * [SMART_MIX_MAX_SEARCHES] `music/search` calls turning them back into
     * playable items, often landing on a different act with the same name.
     * `similar_artists` answers with playable MA items directly, so the whole
     * name round-trip is gone.
     *
     * Only `library://` seeds are asked: the provider path needs
     * `ProviderFeature.SIMILAR_ARTISTS`, which Deezer does not implement, so a
     * provider seed reliably answers nothing (verified live).
     */
    /**
     * Genres for an artist without going to the network: what the DB already
     * holds (written from Music Assistant during playback), then MusicBrainz
     * from cache.
     *
     * MusicBrainz is read from cache only - its 1 req/s ceiling makes it
     * unusable inline - and misses are queued for the background warm the mix
     * engine already runs, so the next build judges them properly.
     */
    private suspend fun artistGenres(name: String): List<String> {
        if (name.isBlank()) return emptyList()
        val fromDb = try {
            playHistoryRepository.resolveLibraryArtistUri(name)
                ?.let { playHistoryRepository.getArtistGenreMap(listOf(it))[it] }
        } catch (_: Exception) {
            null
        }
        if (!fromDb.isNullOrEmpty()) return fromDb
        return try {
            musicBrainzGenreResolver.cachedGenres(name).orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun resolveExpansionArtists(
        seedArtistUris: List<String>,
        excludedArtistUris: Set<String>,
        targetCount: Int = SMART_MIX_EXPANSION
    ): List<String> {
        if (seedArtistUris.isEmpty() || targetCount <= 0) return emptyList()
        val refs = seedArtistUris
            .filter { it.startsWith(LIBRARY_ARTIST_PREFIX) }
            .take(SMART_MIX_EXPANSION_SEED_LIMIT)
            .mapNotNull { uri ->
                val itemId = uri.substringAfterLast('/').takeIf { it.isNotBlank() }
                itemId?.let { it to "library" }
            }
        if (refs.isEmpty()) return emptyList()

        val seenKeys = seedArtistUris
            .mapNotNull { MediaIdentity.artistKeyFromUri(it) ?: it.takeIf(String::isNotBlank) }
            .toMutableSet()
        val collected = mutableListOf<String>()
        val lists = coroutineScope {
            refs.map { (itemId, provider) ->
                async {
                    try {
                        musicRepository.getSimilarArtists(itemId, provider, SMART_MIX_SIMILARS_PER_SEED)
                    } catch (_: Exception) {
                        emptyList()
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

    @Suppress("TooGenericExceptionCaught")
    private fun scheduleExpansionPrefetch(
        seedArtistUris: List<String>,
        excludedArtistUris: Set<String>
    ) {
        if (expansionPrefetchJob?.isActive == true) return
        expansionPrefetchJob = scope.launch {
            try {
                // No search budget to distinguish any more: the MA route never
                // resolves names, so the prefetch is the same call as the inline
                // one, just warming the track cache ahead of the next mix.
                val artists = resolveExpansionArtists(
                    seedArtistUris = seedArtistUris,
                    excludedArtistUris = excludedArtistUris
                )
                if (artists.isNotEmpty()) {
                    fetchTracksByArtist(artists, concurrency = PREFETCH_CONCURRENCY) { _, tracks -> tracks }
                    Log.d(TAG, "Expansion prefetch: warmed ${artists.size} artists")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Expansion prefetch failed: ${e.message}")
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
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
            .mapNotNull { uri -> uri.substringAfterLast('/').takeIf { it.isNotBlank() } }
        if (refs.isEmpty()) return emptyList()

        val known = libraryUris.mapNotNullTo(mutableSetOf()) { MediaIdentity.artistKeyFromUri(it) ?: it }
        val candidates = coroutineScope {
            refs.map { itemId ->
                async {
                    try {
                        musicRepository.getSimilarArtists(itemId, "library", SMART_MIX_SIMILARS_PER_SEED)
                    } catch (_: Exception) {
                        emptyList()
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
            val genres = artist.genres.ifEmpty { artistGenres(artist.name) }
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

    // ---------------------------------------------------------------------------
    // Genre Radio server-radio fallback
    // ---------------------------------------------------------------------------

    private fun filteredGenreCandidateUris(uris: List<String>?): List<String> {
        return uris
            .orEmpty()
            .distinctBy { uri -> MediaIdentity.artistKeyFromUri(uri) ?: uri }
            .filterNot { uri ->
                val key = MediaIdentity.artistKeyFromUri(uri)
                key != null && key in excludedArtistUris
            }
    }

    private suspend fun startGenreRadioWithFallback(
        queueId: String,
        genre: String,
        rankedUris: List<String>
    ): Boolean {
        val seedPool = rankedUris.take(GENRE_RADIO_ATTEMPT_POOL_SIZE)
        if (seedPool.isEmpty()) return false

        return withGeneratedQueueMode(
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
        val topForGenre = try {
            genreRepository.decadesForGenre(
                genre = genre,
                days = GENRE_RADIO_DECADE_LOOKBACK_DAYS,
                limit = 2
            )
        } catch (_: Exception) {
            emptyList()
        }
        if (topForGenre.isNotEmpty()) return topForGenre.first().decade

        val weighted = candidateUris.mapNotNull { uri ->
            val key = MediaIdentity.artistKeyFromUri(uri) ?: return@mapNotNull null
            val decade = artistDominantDecades[key] ?: return@mapNotNull null
            val weight = ((bllArtistScoreMap[key] ?: 0.0) + (smartArtistScoreMap[key] ?: 0.0) * 0.5 + 1.0)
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
            val bll = bllArtistScoreMap[key] ?: 0.0
            val smart = smartArtistScoreMap[key] ?: 0.0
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
            val decade = artistDominantDecades[key] ?: return@filter true
            abs(decade - focusDecade) <= GENRE_RADIO_ALLOWED_DECADE_GAP
        }
        val fallback = rankedUris.filterNot { it in preferred }
        return preferred + fallback
    }

    private fun decadeAdjustment(uri: String, focusDecade: Int?): Double {
        if (focusDecade == null) return 0.0
        val key = MediaIdentity.artistKeyFromUri(uri) ?: return 0.0
        val decade = artistDominantDecades[key] ?: return 0.0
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
        val decade = artistDominantDecades[key] ?: return false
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

    @Suppress("TooGenericExceptionCaught", "LongMethod", "CyclomaticComplexMethod")
    private suspend fun sanitizeGenreRadioQueue(queueId: String, genre: String) {
        try {
            val items = musicRepository.getQueueItems(queueId)
            if (items.size < 2) return

            val artistGenreMap = resolveQueueArtistGenres(items)
            val seenTrackUris = mutableSetOf<String>()
            var previousArtistKeys = emptySet<String>()
            val removeQueueItemIds = mutableListOf<String>()
            var offGenreCount = 0
            var excludedCount = 0

            items.forEachIndexed { index, item ->
                val track = item.track
                val trackUri = track?.uri.orEmpty()
                val artistKeys = buildSet {
                    track?.artistUris?.forEach(::add)
                    track?.artistUri?.let { uri ->
                        MediaIdentity.canonicalArtistKey(uri = uri)?.let(::add)
                    }
                }

                val duplicateTrack = trackUri.isNotBlank() && !seenTrackUris.add(trackUri)
                val consecutiveSameArtist = index > 0 &&
                    artistKeys.isNotEmpty() &&
                    previousArtistKeys.isNotEmpty() &&
                    artistKeys.any { it in previousArtistKeys }
                val blockedArtist = artistKeys.any { it in excludedArtistUris }
                // The server radio knows nothing of the listener's skips and dislikes.
                val excludedTrack = track != null && isExcludedFromMixes(
                    track.uri, trackFirstArtistName(track), track.name, excludedTrackUris, excludedTrackKeys
                )

                val artistName = track?.artistNames?.split(",")?.firstOrNull()?.trim()
                val artistGenres = artistName?.let { artistGenreMap[it.lowercase()] }
                val offGenre = !artistGenres.isNullOrEmpty() &&
                    artistGenres.none { isGenreRelated(it, genre) }

                if (duplicateTrack || consecutiveSameArtist || offGenre || blockedArtist || excludedTrack) {
                    removeQueueItemIds += item.queueItemId
                    if (excludedTrack) excludedCount++
                    if (offGenre) {
                        offGenreCount++
                        Log.d(TAG, "sanitize off-genre: ${track?.artistNames} - ${track?.name} genres=$artistGenres")
                    }
                } else if (artistKeys.isNotEmpty()) {
                    previousArtistKeys = artistKeys
                }
            }

            if (removeQueueItemIds.isEmpty()) return

            removeQueueItemIds.forEach { itemId ->
                musicRepository.deleteQueueItem(queueId, itemId)
            }
            Log.d(
                TAG,
                "sanitizeGenreRadioQueue[$genre]: removed ${removeQueueItemIds.size} items " +
                    "($offGenreCount off-genre, $excludedCount excluded)"
            )
        } catch (e: Exception) {
            Log.w(TAG, "sanitizeGenreRadioQueue failed: ${e.message}")
        }
    }

    private suspend fun resolveQueueArtistGenres(
        items: List<QueueItem>
    ): Map<String, List<String>> {
        val artistNames = items.mapNotNull { item ->
            item.track?.artistNames?.split(",")?.firstOrNull()?.trim()
        }.distinct()
        if (artistNames.isEmpty()) return emptyMap()

        val trackGenresByArtist = mutableMapOf<String, List<String>>()
        for (item in items) {
            val track = item.track ?: continue
            val name = track.artistNames.split(",").firstOrNull()?.trim() ?: continue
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
                        name.lowercase() to artistGenres(name)
                    }
                }.associate { it.await() }
            }
        } else {
            emptyMap()
        }

        val allResolved = trackGenresByArtist + resolved
        for ((nameLower, genres) in allResolved) {
            if (genres.isNotEmpty()) {
                try {
                    val originalName = artistNames.firstOrNull { it.lowercase() == nameLower }
                        ?: continue
                    playHistoryRepository.enrichArtistGenres(originalName, genres)
                } catch (_: Exception) { /* best-effort */ }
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

    // ---------------------------------------------------------------------------
    // Track fetching
    // ---------------------------------------------------------------------------

    private suspend fun fetchTracksByArtist(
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

    @Suppress("TooGenericExceptionCaught")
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
            try {
                val tracks = musicRepository.getArtistTracks(itemId, provider)
                if (tracks.isNotEmpty()) {
                    val capped = sampleTracksForMix(tracks, cacheKey.hashCode().toLong())
                    val enriched = enrichTracksWithArtistGenres(capped)
                    playHistoryRepository.cacheArtistTracks(cacheKey, enriched)
                    Log.d(TAG, "Artist track cache fill: $cacheKey (${enriched.size}/${tracks.size} tracks)")
                    return enriched
                }
            } catch (_: Exception) {
                // Try next candidate ref.
            }
        }
        return emptyList()
    }

    private suspend fun enrichTracksWithArtistGenres(tracks: List<Track>): List<Track> {
        if (tracks.isEmpty()) return tracks
        if (tracks.all { it.genres.isNotEmpty() }) return tracks
        val artistName = tracks.first().artistNames.split(",").firstOrNull()?.trim().orEmpty()
        val genres = artistGenres(artistName)
        if (genres.isEmpty()) return tracks
        return tracks.map { if (it.genres.isEmpty()) it.copy(genres = genres) else it }
    }

    private fun resolveArtistRefs(artistIdentity: String): List<Pair<String, String>> {
        val refs = linkedSetOf<Pair<String, String>>()
        val canonical = MediaIdentity.artistKeyFromUri(artistIdentity) ?: artistIdentity

        val cached = artistByUri[canonical] ?: artistByUri[artistIdentity]
        if (cached != null && cached.provider.isNotBlank() && cached.itemId.isNotBlank()) {
            refs += cached.provider to cached.itemId
        }

        parseMediaUri(artistIdentity)?.let { refs += it }

        if (canonical.isNotBlank()) {
            refs += "library" to canonical
        }

        return refs.toList()
    }

    private fun parseMediaUri(uri: String): Pair<String, String>? {
        val sep = uri.indexOf("://")
        if (sep < 0) return null
        val provider = uri.substring(0, sep)
        val itemId = uri.substringAfterLast("/")
        return if (provider.isNotBlank() && itemId.isNotBlank()) provider to itemId else null
    }

    // ---------------------------------------------------------------------------
    // Logging
    // ---------------------------------------------------------------------------

    /**
     * Finds a queued track's origin by its uri, or by the recording when Music
     * Assistant queued another version than the one requested.
     */
    private fun originLookup(tracks: List<Track>, origins: Map<String, String>): (Track) -> String? {
        if (origins.isEmpty()) return { null }
        val byRecording = tracks.mapNotNull { t ->
            val origin = origins[t.uri] ?: return@mapNotNull null
            trackIdentityKey(t.artistNames.substringBefore(","), t.name).takeIf { it.isNotBlank() }?.let { it to origin }
        }.toMap()
        return { t ->
            origins[t.uri]
                ?: byRecording[trackIdentityKey(t.artistNames.substringBefore(","), t.name)]
                ?: "origin unknown"
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun logQueueContents(
        queueId: String,
        source: String,
        awaitQueueItems: Boolean = false,
        origins: (Track) -> String? = { null }
    ) {
        try {
            val baselineTrackUri = playerRepository.queueState.value?.currentItem?.track?.uri
                ?: playerRepository.selectedPlayer.value?.currentMedia?.uri
            val items = if (awaitQueueItems) {
                awaitQueueItems(queueId, baselineTrackUri)
            } else {
                musicRepository.getQueueItems(queueId)
            }
            Log.d(TAG, "Queue [$source]: ${items.size} tracks")
            items.forEachIndexed { i, item ->
                val artist = item.track?.artistNames ?: ""
                val name = item.track?.name ?: item.name
                val origin = item.track?.let(origins)?.let { "  [$it]" }.orEmpty()
                Log.d(TAG, "  #${i + 1}: $artist - $name$origin")
            }
        } catch (e: Exception) {
            Log.w(TAG, "logQueueContents failed: ${e.message}")
        }
    }

    private suspend fun awaitQueueItems(
        queueId: String,
        baselineTrackUri: String?
    ): List<QueueItem> {
        val immediate = musicRepository.getQueueItems(queueId)
        if (immediate.isNotEmpty()) return immediate

        withTimeoutOrNull(4_500L) {
            while (true) {
                val items = musicRepository.getQueueItems(queueId)
                if (items.isNotEmpty()) return@withTimeoutOrNull items

                val currentTrackUri = playerRepository.queueState.value?.currentItem?.track?.uri
                    ?: playerRepository.selectedPlayer.value?.currentMedia?.uri
                if (!currentTrackUri.isNullOrBlank() && currentTrackUri != baselineTrackUri) {
                    val refreshed = musicRepository.getQueueItems(queueId)
                    if (refreshed.isNotEmpty()) return@withTimeoutOrNull refreshed
                }

                withTimeoutOrNull(350L) {
                    playerRepository.queueItemsChanged
                        .filter { it == queueId }
                        .first()
                }
            }
        }

        return musicRepository.getQueueItems(queueId)
    }

    companion object {
        private const val DESCRIBED_MIX_FAILED = "The AI mix could not be built. Try again."
        private const val DESCRIBED_MIX_TOO_FEW = "Found too few tracks for this request."
        private const val AI_NOT_CONFIGURED = "The AI mix is not set up. Check the AI settings."

        /**
         * [AI_MIX_START_TIMEOUT_MS] for a described mix, which has no classic mix to
         * fall back to and may look into the listener's own music first.
         */
        const val DESCRIBED_MIX_START_TIMEOUT_MS = 60_000L

        /** [DESCRIBED_MIX_START_TIMEOUT_MS] when the model may search the web before it answers. */
        const val SEARCHED_MIX_START_TIMEOUT_MS = 90_000L

        /**
         * How long an AI mix may take until its first tracks play. After it the classic engine
         * builds the mix, which has its own wait, and the car waits for both.
         */
        const val AI_MIX_START_TIMEOUT_MS = 20_000L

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
    }
}
