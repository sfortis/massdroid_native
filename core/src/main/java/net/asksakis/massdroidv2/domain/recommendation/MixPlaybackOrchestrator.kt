package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.asksakis.massdroidv2.data.ai.AiMixSettings
import net.asksakis.massdroidv2.data.ai.AiMixSettingsStore
import net.asksakis.massdroidv2.data.websocket.SessionEventBus
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixDelivery
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixFallBack
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixRequest
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixRun
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixSession
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixStart
import net.asksakis.massdroidv2.domain.recommendation.ai.sanitizeMixRequest
import net.asksakis.massdroidv2.domain.repository.PlayerRepository

private const val TAG = "MixOrchestrator"

// Share of the requested track target the seed-track engine must reach before
// its mix is preferred over the genre engine. SMART_MIX_MIN_TRACKS alone is an
// absolute floor for "is this playable at all"; it let an 8-track result stand
// against a target of 33 because 8 >= 8, and the user got a mix a third the
// length they asked for. That happened whenever a cluster held few library
// artists, since only those can be expanded.
private const val SEED_MIX_MIN_TARGET_SHARE = 0.6

// The origin label of a genre-engine track in the debug dump of the queue.
private const val GENRE_ENGINE_ORIGIN = "genre engine"

/**
 * Headless Smart Mix + Genre Radio build+play orchestration, shared by the phone
 * Discover screen (UI) and the headless AAOS car (no UI). Both
 * front-ends produce the same mix, with these differences:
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
    private val playerRepository: PlayerRepository,
    private val seedTrackMixGenerator: SeedTrackMixGenerator,
    private val sessionEventBus: SessionEventBus,
    private val aiMixSettingsStore: AiMixSettingsStore,
    private val aiMixDelivery: AiMixDelivery,
    private val inputs: MixInputs,
    private val cooldowns: MixCooldowns,
    private val delivery: MixQueueDelivery,
    private val genreMixBuilder: GenreMixBuilder,
    private val serverRadio: ServerGenreRadio,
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
        genreMixBuilder.cancelPrefetch()
        inputs.reset()
        cooldowns.reset()
    }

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
            inputs.refreshTuning()
            cooldowns.hydrateCooldowns()
            settleAiMix()
            inputs.refreshSmartFiltersForMix()
            val aiFellBack = when (val ai = playAiMix(queueId, described)) {
                AiAttempt.NotTried -> false
                AiAttempt.FellBack -> true
                is AiAttempt.Done -> return ai.result
            }
            inputs.ensureContext(context)
            inputs.ensureBllArtistScoresLoaded()
            inputs.ensureArtistDecadesLoaded()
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
            inputs.refreshTuning()
            cooldowns.hydrateCooldowns()
            settleAiMix()
            inputs.refreshSmartFiltersForMix()
            inputs.ensureContext(context)
            inputs.ensureBllArtistScoresLoaded()
            inputs.ensureArtistDecadesLoaded()

            val candidates = serverRadio.candidates(genre)
            if (candidates.artistUris.isEmpty()) return MixResult.NoMatchingArtists

            val before = serverRadio.playbackNow()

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

            return serverRadio.play(queueId, genre, candidates, before)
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
        discovery = inputs.smartMixDiscovery,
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
        cooldowns.commitMixCooldowns(tracks, accepted, pickedGenre = null, clusterGenres = emptySet())
    }

    // Shared play path for a generated finite mix (Smart Mix + seed-track Genre
    // Radio): mark the queue smart-generated, record recent history/artists/genre
    // for the next round's cool-down, then replace the queue. Autoplay is left
    // untouched (MA 2.9.1 atomic replace keeps the curated list clean).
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
        val result = delivery.withGeneratedQueueMode(
            queueId,
            PlayerRepository.QueueFilterMode.SMART_GENERATED,
            delivered = tracks
        ) {
            delivery.playMediaSalvagingBadItems(
                queueId,
                tracks.mapNotNull { it.uri.takeIf(String::isNotBlank) }
            )
        }
        cooldowns.commitMixCooldowns(tracks, result, pickedGenre, clusterGenres)
        delivery.logQueueContents(queueId, logSource, awaitQueueItems = true, origins = delivery.originLookup(tracks, origins))
    }

    private suspend fun buildSeedTrackMix(): SmartMixResult {
        cooldowns.hydrateClusterRotation()
        val target = inputs.smartMixTrackTarget()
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

    private suspend fun buildGenreRadioSeedMix(genre: String): SeedTrackMixGenerator.SeedMixResult =
        seedTrackMixGenerator.buildGenreRadio(genre, seedTuning(), inputs.smartMixTrackTarget(), currentRecency())

    private fun seedTuning() =
        SeedTrackMixGenerator.Tuning(inputs.smartMixVariety, inputs.smartMixDiscovery, inputs.smartMixStrictness)

    private fun currentRecency() = SeedTrackMixGenerator.Recency(
        excludedTrackUris = inputs.excludedTrackUris,
        excludedTrackKeys = inputs.excludedTrackKeys,
        anchorFamilies = inputs.anchorFamiliesCache,
        recentArtistWindows = cooldowns.artistWindows,
        recentMixTrackUris = cooldowns.trackUris,
        blockedArtists = inputs.artistExclusions.blocked,
        recentClusters = cooldowns.clusters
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
        val minTracks = seedMixMinTracks(inputs.smartMixTrackTarget())
        if (seedResult.tracks.size >= minTracks) {
            Log.d(TAG, "Seed-track mix produced ${seedResult.tracks.size} tracks")
            return seedResult
        }
        Log.d(TAG, "Seed-track mix yielded ${seedResult.tracks.size} (<$minTracks), trying genre engine")
        val genreResult = genreMixBuilder.buildGenreSmartMixTracks()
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
    }
}
