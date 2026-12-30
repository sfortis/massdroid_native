package net.asksakis.massdroidv2.domain.recommendation.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import net.asksakis.massdroidv2.data.ai.AiClientException
import net.asksakis.massdroidv2.data.ai.AiError
import net.asksakis.massdroidv2.data.ai.AiConnection
import net.asksakis.massdroidv2.data.ai.AiMixSettings
import net.asksakis.massdroidv2.data.ai.AiMixSettingsStore
import net.asksakis.massdroidv2.data.ai.AiReasoningEffort
import net.asksakis.massdroidv2.data.ai.AiTextRequest
import net.asksakis.massdroidv2.data.ai.OpenAiCompatClient
import net.asksakis.massdroidv2.data.ai.isWebSearch
import net.asksakis.massdroidv2.data.ai.streamWithTools
import net.asksakis.massdroidv2.data.ai.db.AiCacheDao
import net.asksakis.massdroidv2.data.ai.db.AiCacheTtl
import net.asksakis.massdroidv2.data.ai.db.AiMixLogEntity
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.SeedTrackMixGenerator
import net.asksakis.massdroidv2.domain.recommendation.seedTrackInjectCount
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import kotlin.random.Random

/** What the generator needs from the caller for one mix. */
class AiMixRequest(
    /** The Discovery setting, 0 to 1. It sets how many of the listener's own tracks the mix may hold. */
    val discovery: Double,
    /** The exclusions and the cooldown the classic engine uses, owned by the caller. */
    val recency: SeedTrackMixGenerator.Recency,
    val nowMs: Long,
    /** The listener's local day and time, which the prompt states. */
    val localNow: LocalDateTime,
    val random: Random,
    /**
     * What the listener asked to hear, for a described mix, or null. The text is used after
     * [sanitizeMixRequest]; a request that is blank after it counts as none.
     */
    val described: String? = null,
    /**
     * How long the caller waits for playback to start, counted from [AiMixGenerator.build], or
     * null for no limit. A repair round before the start must end inside it.
     */
    val startWindowMs: Long? = null,
    /** The track on the listener's player when the mix was asked for. Only a described mix names it to the model. */
    val nowPlaying: Track? = null,
)

/** Why no AI mix can be built. The caller runs the classic engine then. */
enum class AiMixUnavailable { NOT_CONFIGURED, NOT_ENOUGH_MATERIAL }

sealed interface AiMixEvent {
    /** The model call is about to be made, for [model] on the server [serverId]. Emitted once, before any track. */
    data class Call(val serverId: String?, val model: String) : AiMixEvent

    /**
     * The first line of the answer: the [name] of the set, cut to [MAX_MIX_NAME_CHARS], and its
     * [theme]. A model that names no set gets the theme as the name. Emitted at most once.
     */
    data class Header(val name: String, val theme: String?) : AiMixEvent

    /** The next track of the mix, found on the server and allowed by the local rules. */
    data class TrackReady(val track: Track) : AiMixEvent

    /**
     * The end of the answer. [complete] is false when the answer broke off after some tracks.
     * With fewer than [AiMixGenerator.START_TRACKS] [delivered] there is no mix: the model named
     * too little that plays, and the caller handles it like a failed call.
     */
    data class Finished(val delivered: Int, val complete: Boolean) : AiMixEvent

    /**
     * The model answered that the request of a described mix does not describe music, before
     * playback could start. It ends the answer, and nothing of it may be played or recorded.
     */
    data object Declined : AiMixEvent

    /** No model call was made. Nothing else is emitted. */
    data class Unavailable(val reason: AiMixUnavailable) : AiMixEvent
}

/** One mix as the log keeps it: what was put on the queue, which the next prompt avoids repeating. */
class AiMixLog(
    val serverId: String?,
    val model: String,
    val name: String?,
    val theme: String?,
    val tracks: List<Track>,
    /** From the start of the model request to the end of its answer, or to the moment the mix stopped reading it. */
    val callMs: Long,
    val nowMs: Long,
    /** True for a mix the listener described. */
    val described: Boolean = false,
)

/**
 * Builds one AI Smart Mix: the material from the local history, one streamed model call, and for
 * each track the model names a search on the server and the local rules. Tracks are emitted in
 * the model's order as soon as they are ready, so playback can start before the answer ends.
 *
 * The flow fails with [AiClientException] when the call fails before any track was emitted.
 * After the first track a broken answer ends the mix with what it has.
 *
 * The generator does not record the mix. Whoever puts the tracks on a queue calls [logMix] with
 * the tracks the queue took, so a mix that never played is not remembered as heard.
 */
class AiMixGenerator @Inject constructor(
    private val settingsStore: AiMixSettingsStore,
    private val client: OpenAiCompatClient,
    private val materialBuilder: AiMixMaterialBuilder,
    private val resolver: AiTrackResolver,
    private val catalog: AiArtistCatalog,
    private val libraryTools: AiMixLibraryTools,
    private val musicRepository: MusicRepository,
    private val aiCacheDao: AiCacheDao,
    private val json: Json,
) {
    fun build(request: AiMixRequest): Flow<AiMixEvent> = flow {
        val buildNs = System.nanoTime()
        val settings = settingsStore.settings.first()
        if (!settings.enabled || settings.modelId.isBlank() || settings.baseUrl.isBlank()) {
            emit(AiMixEvent.Unavailable(AiMixUnavailable.NOT_CONFIGURED))
            return@flow
        }
        val serverId = musicRepository.serverId()
        val described = request.described?.let(::sanitizeMixRequest)?.takeIf { it.isNotEmpty() }
        // A described mix follows its request, and the sample is background only, so it needs none.
        val material = material(serverId, request, minTracks = if (described != null) 0 else MATERIAL_MIN_TRACKS)
        if (material == null) {
            emit(AiMixEvent.Unavailable(AiMixUnavailable.NOT_ENOUGH_MATERIAL))
            return@flow
        }
        // Debug builds only. The owner decided on 2026-12-19 that the request text is logged, to
        // read a described mix that went wrong. It travels with any debug log that is shared.
        if (described != null) Log.d(TAG, "request: ${described.length} characters: $described")
        val ownCount = seedTrackInjectCount(request.discovery, MIX_LENGTH)
        val prompt = buildAiMixPrompt(material, request.localNow, REQUESTED_TRACKS, ownCount, described, request.nowPlaying)
        val selection = AiMixSelection(material.tracks, ownCount, request.recency, described = described != null)
        val library = if (described == null) null else {
            libraryTools.open(AiMixSelection(emptyList(), ownCount = 0, request.recency, described = true))
        }
        val run = MixRun(serverId, settings.modelId, selection, described = described != null, library, request.localNow.toLocalDate())
        val startedNs = System.nanoTime()
        emit(AiMixEvent.Call(serverId, settings.modelId))
        var asked = 0
        while (true) {
            if (settingsStore.connectionFor(settings) == null) {
                Log.d(TAG, "the AI settings changed, no further call")
                if (asked > 0) break
                emit(AiMixEvent.Unavailable(AiMixUnavailable.NOT_CONFIGURED))
                return@flow
            }
            readAnswer(settings, prompt, run, request.nowMs, startedNs, second = asked > 0)
            asked++
            val searched = settings.webSearch && described != null
            if (asked > 1 || !shouldAskAgain(run, request.startWindowMs, buildNs, searched)) break
            Log.d(TAG, "answer: ${run.lines} lines, asking once more")
        }
        if (!run.declined && !run.refusedLate) {
            val windowLeftMs = request.startWindowMs?.let { it - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - buildNs) }
            for (track in repairTracks(settings, run, described, windowLeftMs)) {
                if (run.isFull) break
                if (!run.selection.accept(track, own = false)) continue
                run.delivered += track
                if (run.delivered.size >= START_TRACKS) run.started = true
                emit(AiMixEvent.TrackReady(track))
            }
        }
        emit(if (run.declined) AiMixEvent.Declined else AiMixEvent.Finished(run.delivered.size, run.complete))
    }

    /**
     * Reads one answer into [run] and emits its accepted tracks. A broken stream with no track
     * throws. The [second] answer, asked after a short first one, never throws and never
     * declines: the first answer took the request as music, and its lines still go to the
     * repair round. A refusal there only ends that answer.
     */
    private suspend fun FlowCollector<AiMixEvent>.readAnswer(
        settings: AiMixSettings,
        prompt: AiMixPrompt,
        run: MixRun,
        nowMs: Long,
        startedNs: Long,
        second: Boolean,
    ) {
        var ended = false
        try {
            steps(settings, prompt, run, nowMs).transformWhile<Step, AiMixEvent> { step ->
                when (step) {
                    is Step.Header -> if (!run.named) {
                        run.named = true
                        run.name = step.name
                        run.theme = step.theme
                        (step.name ?: step.theme)?.let { emit(AiMixEvent.Header(it, step.theme)) }
                    }
                    is Step.ArtistOnly -> {
                        run.lines++
                        run.artistLines++
                        run.wants += RepairWant(step.artist, missedTitle = null)
                    }
                    // A refusal counts until playback can start; after it the start may be on the queue already.
                    // A refusal after the start keeps the tracks out, but no repair round runs for it.
                    Step.Refused -> if (second) {
                        ended = true
                        Log.d(TAG, "refusal in the second answer, ends it")
                    } else if (!run.started) {
                        run.declined = true
                    } else {
                        run.refusedLate = true
                        Log.d(TAG, "refusal after the start, ignored")
                    }
                    is Step.Candidate -> {
                        run.lines++
                        if (step.track != null && run.selection.accept(step.track, step.own, step.listed)) {
                            run.delivered += step.track
                            if (run.delivered.size >= START_TRACKS) run.started = true
                            emit(AiMixEvent.TrackReady(step.track))
                        } else {
                            if (step.track != null) run.refused++
                            step.missed?.let { run.wants += it }
                        }
                    }
                    is Step.Broken -> {
                        if (run.delivered.isEmpty() && !second) throw step.cause
                        run.complete = false
                    }
                }
                !ended && !run.declined && !run.isFull
            }.collect { emit(it) }
        } finally {
            val callMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
            run.answerMs = callMs
            Log.d(
                TAG,
                "answer: ${run.lines} lines (${run.artistLines} artist-only), ${run.delivered.size} tracks (${run.playedMinutes} minutes) of ${run.lengthLabel}, " +
                    "${run.refused} refused by the mix rules (${run.selection.refusalSummary()}), in $callMs ms, complete=${run.complete}",
            )
        }
    }

    /**
     * Whether a described answer was so short that the same prompt is sent once more. A model can
     * stop after two lines although the request fits many tracks: on 2026-12-19 one request got
     * 2 lines and, 12 s later, 20. Only an answer that ended normally, was not refused and has
     * fewer than [MIN_DESCRIBED_LINES] lines is asked again, not one that looked into the
     * listener's own music, which may simply hold no more. It is asked before the start only while
     * [MIN_ASK_AGAIN_WINDOW_MS] of the start window is left, or [MIN_SEARCH_AGAIN_WINDOW_MS]
     * when the model may search the web.
     */
    private fun shouldAskAgain(run: MixRun, startWindowMs: Long?, buildNs: Long, searched: Boolean): Boolean {
        if (!run.described || run.declined || run.refusedLate || !run.complete) return false
        if (run.library?.used == true) return false
        if (run.lines >= minOf(MIN_DESCRIBED_LINES, run.length) || run.isFull) return false
        if (run.started || startWindowMs == null) return true
        val neededMs = if (searched) MIN_SEARCH_AGAIN_WINDOW_MS else MIN_ASK_AGAIN_WINDOW_MS
        return startWindowMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - buildNs) >= neededMs
    }

    /**
     * The answer as ordered steps. Up to [RESOLVE_AHEAD] searches run ahead of the track that is
     * waited for, because one slow search must not hold the tracks behind it more than needed.
     * A broken stream arrives as the last step, after the tracks that were already named.
     *
     * The answer is read up to [MixRun.maxPicks] picks, so an endpoint that goes on naming tracks
     * cannot keep the searches running until the call times out. A refusal line ends the
     * reading too. It counts only for a described mix: a mix without a request has nothing to
     * refuse, and the line is dropped like any unknown one.
     */
    private fun steps(
        settings: AiMixSettings,
        prompt: AiMixPrompt,
        run: MixRun,
        nowMs: Long,
    ): Flow<Step> =
        flow<Deferred<Step>> {
            coroutineScope {
                try {
                    var picks = 0
                    var refused = false
                    answerLines(settings, prompt, run).takeWhile { line ->
                        for (parsed in parseAiMixLines(line, json)) {
                            if (refused || picks >= run.maxPicks) break
                            when (parsed) {
                                is AiMixLine.Header -> {
                                    run.askLength(parsed.tracks, parsed.minutes)
                                    emit(CompletableDeferred(Step.Header(parsed.name, parsed.theme)))
                                }
                                is AiMixLine.Pick -> {
                                    picks++
                                    emit(async { candidate(parsed, run, nowMs) })
                                }
                                is AiMixLine.Listed -> listedStep(parsed, run)?.let { step ->
                                    picks++
                                    emit(CompletableDeferred(step))
                                } ?: parsed.named?.let { pick ->
                                    picks++
                                    emit(async { candidate(pick, run, nowMs) })
                                }
                                // Only a described mix asks for artist-only lines.
                                is AiMixLine.ArtistOnly -> if (run.described) {
                                    picks++
                                    emit(CompletableDeferred(Step.ArtistOnly(parsed.artist)))
                                }
                                AiMixLine.Refused -> if (run.described) {
                                    refused = true
                                    emit(CompletableDeferred(Step.Refused))
                                }
                            }
                        }
                        if (picks >= run.maxPicks) Log.d(TAG, "answer cut at ${run.maxPicks} picks")
                        !refused && picks < run.maxPicks
                    }.collect()
                } catch (e: AiClientException) {
                    emit(CompletableDeferred(Step.Broken(e)))
                }
            }
        }.buffer(RESOLVE_AHEAD).map { it.await() }

    /**
     * The lines of the answer. The model of a described mix may look into the listener's own
     * music ([AiMixLibrary]), and search the web when the listener allows it, at a provider that
     * offers both. A model or provider that refuses one of them answers with an error, and is
     * then asked with less. A plain mix does neither: it follows the listening history it is given.
     */
    private fun answerLines(settings: AiMixSettings, prompt: AiMixPrompt, run: MixRun): Flow<String> = flow {
        val request = AiTextRequest(settings.modelId, prompt.user, prompt.system, settings.effort)
        val offered = run.library != null && settings.preset.looksUpLibrary
        // Read again for each answer: the switch may have been turned off since the mix began.
        val search = offered && settings.webSearch && settingsStore.settings.first().webSearch
        val attempts = listOf(Reach(search, offered), Reach(false, offered), Reach(search, false), Reach(false, false)).distinct()
        for (reach in attempts) {
            try {
                emitAll(linesWith(reach, settings, request, run))
                return@flow
            } catch (e: AiClientException) {
                val status = (e.error as? AiError.Http)?.status
                if (status !in REACH_REFUSED || reach == attempts.last()) throw e
                Log.w(TAG, "$reach refused with $status, asking with less")
            }
        }
    }

    /** What the model may use besides the prompt. */
    private data class Reach(val webSearch: Boolean, val library: Boolean)

    private fun linesWith(reach: Reach, settings: AiMixSettings, request: AiTextRequest, run: MixRun): Flow<String> = flow {
        // Asked before every request, so nothing goes to a provider the listener has left meanwhile.
        val connection: suspend () -> AiConnection? = { settingsStore.connectionFor(settings) }
        val library = run.library.takeIf { reach.library }
        val rules = listOfNotNull(
            request.systemPrompt,
            library?.let { toolsRule(run.today) },
            AiMixPromptText.SEARCH_RULE.takeIf { reach.webSearch },
        )
        val asked = request.copy(systemPrompt = rules.joinToString("\n\n"), webSearch = reach.webSearch)
        val searches = AtomicInteger()
        try {
            when {
                library != null -> emitAll(client.streamWithTools(connection, asked, library) { searches.incrementAndGet() }.map(::withoutCitations))
                else -> connection()?.let { current ->
                    emitAll(client.streamText(current, asked) { if (isWebSearch(it)) searches.incrementAndGet() }.map(::withoutCitations))
                }
            }
        } finally {
            if (reach.webSearch) Log.d(TAG, "web searches: ${searches.get()}")
        }
    }

    /**
     * What the repair round is asked when the server has the pick but the mix rules refuse it,
     * mostly because a recent mix played it. In a described mix the artist still fits the
     * request, and the same request asked again names many of the same tracks, so another track
     * of the artist is looked for. The artist is named as the server credits it, so one that is
     * already in the set is recognised. A plain mix does without the artist.
     */
    private fun otherTrackWant(track: Track?, run: MixRun): RepairWant? =
        if (run.described && track != null) RepairWant(trackFirstArtistName(track), missedTitle = null, refused = true) else null

    /** The track the model chose from its lookups, or null when no lookup of this mix gave that id. */
    private fun listedStep(line: AiMixLine.Listed, run: MixRun): Step.Candidate? {
        val track = run.library?.track(line.id)
        Log.d(TAG, "pick (listed): ${if (track == null) "unknown id" else "found"}")
        return track?.let { Step.Candidate(it, own = true, listed = true) }
    }

    private suspend fun candidate(pick: AiMixLine.Pick, run: MixRun, nowMs: Long): Step.Candidate {
        val kind = run.selection.kindOf(pick.artist, pick.title).let { kind ->
            val alt = pick.altTitle
            if (kind == PickKind.Unknown && alt != null) run.selection.kindOf(pick.artist, alt) else kind
        }
        val candidate = when (kind) {
            is PickKind.Own -> {
                val track = materialMixTrack(kind.track)
                Step.Candidate(track, own = true, missed = otherTrackWant(track, run))
            }
            PickKind.Rejected -> Step.Candidate(null, own = false)
            PickKind.Unknown -> {
                // Until playback can start, one slow pick must not hold the ready ones behind it.
                val budgetMs = if (run.started) null else START_PICK_BUDGET_MS
                val track = resolver.resolve(run.serverId, pick.artist, pick.title, nowMs, budgetMs, pick.altTitle)
                val missed = if (track == null) RepairWant(pick.artist, pick.title) else otherTrackWant(track, run)
                Step.Candidate(track, own = false, missed = missed)
            }
        }
        // Debug builds only, and a debug log can reach a public issue. The picks of a described mix
        // tell its subject, and a pick of the listener's own tracks tells their history, so only
        // the outcome of those is logged. A pick with no track was not found, or is a sample
        // track the mix may not reuse.
        if (run.described || kind !is PickKind.Unknown) {
            val what = when (kind) {
                is PickKind.Own -> " (own)"
                PickKind.Rejected -> " (rejected)"
                PickKind.Unknown -> ""
            }
            Log.d(TAG, "pick$what: ${if (candidate.track == null) "none" else "found"}")
        } else {
            Log.d(TAG, "pick: ${pick.artist} - ${pick.title}${pick.altTitle?.let { " / $it" }.orEmpty()} -> ${candidate.track?.let { "${it.artistNames} - ${it.name}" }}")
        }
        return candidate
    }

    /**
     * The repair round: the tracks the providers really have for the artists of the missed
     * picks and of the artist-only lines, and one short model call that chooses among them by
     * number. It runs once, after the answer, when the mix has room left: for a plain mix only
     * once it started, for a described mix also before, so a narrow request can start from
     * these tracks. It needs at least [MIN_REPAIR_MISSES] picks that were missed or refused,
     * or one artist-only line. Any failure ends it with no tracks: the mix keeps what it has. The log
     * gets counts, and up to three artist names of the answer that were not in its list.
     *
     * Before the start it must end inside what is left of the caller's start window
     * ([windowLeftMs]), with [REPAIR_START_MARGIN_MS] to spare, and it is skipped when that leaves
     * less than [MIN_REPAIR_WINDOW_MS]: a mix that ends with too few tracks in time is better
     * than one the caller gives up on.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun repairTracks(settings: AiMixSettings, run: MixRun, described: String?, windowLeftMs: Long?): List<Track> {
        val room = if (run.isFull) 0 else run.length - run.delivered.size
        if (room <= 0 || (described == null && !run.started)) return emptyList()
        val roundMs = if (run.started || windowLeftMs == null) {
            REPAIR_TIMEOUT_MS
        } else {
            minOf(REPAIR_TIMEOUT_MS, windowLeftMs - REPAIR_START_MARGIN_MS)
        }
        if (roundMs < MIN_REPAIR_WINDOW_MS) {
            Log.d(TAG, "repair: skipped, $roundMs ms left of the start window")
            return emptyList()
        }
        val wants = run.wants
            .filter { artistNameKey(it.artist).isNotEmpty() && !run.selection.hasArtist(it.artist) }
            .distinctBy { artistNameKey(it.artist) }
        if (wants.size < MIN_REPAIR_MISSES && wants.none { it.artistOnly }) return emptyList()
        val asked = wants.take(minOf(MAX_REPAIR_ARTISTS, room))
        val perArtist = if (described != null) REPAIR_TITLES_DESCRIBED else REPAIR_TITLES_PLAIN
        val startedNs = System.nanoTime()
        var catalogueMs: Long? = null
        var secondCallMs: Long? = null
        val chosen = try {
            withTimeoutOrNull(roundMs) {
                val artists = catalog.list(asked, perArtist, run.selection, minOf(REPAIR_CATALOGUE_TIMEOUT_MS, roundMs / 2))
                catalogueMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
                if (artists.isEmpty()) return@withTimeoutOrNull emptyList()
                val prompt = buildAiRepairPrompt(RepairContext(described, run.name, run.theme, run.delivered.toList()), artists)
                val callNs = System.nanoTime()
                val lines = repairCall(settings, prompt)
                secondCallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callNs)
                Log.d(TAG, "repair: ${artists.size} artists listed with ${artists.sumOf { it.tracks.size }} tracks")
                Log.d(TAG, "repair: answer has ${describeRepairAnswer(lines, artists, json)}")
                parseRepairAnswer(lines, artists, json)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "repair failed: ${e.javaClass.simpleName}")
            null
        }
        // The three steps of a mix that may start from these tracks, against its start window.
        Log.d(
            TAG,
            "repair: ${asked.size} artists asked, ${chosen?.size ?: "no answer, no"} tracks chosen; " +
                "answer ${run.answerMs} ms, catalogue ${catalogueMs ?: "-"} ms, second call ${secondCallMs ?: "-"} ms",
        )
        return chosen.orEmpty()
    }

    /**
     * The second call, at low effort: choosing a number needs little reasoning. A model the
     * connection test checked with an effort takes the field, but some take one value only and
     * answer 400 to "low", so the call is repeated once with the effort of the settings. One set
     * to the provider's default is sent as such. Nothing is sent when the settings changed since
     * the mix began.
     */
    private suspend fun repairCall(settings: AiMixSettings, prompt: AiMixPrompt): List<String> {
        val connection = settingsStore.connectionFor(settings) ?: return emptyList()
        fun request(effort: AiReasoningEffort) = AiTextRequest(settings.modelId, prompt.user, prompt.system, effort)
        if (settings.effort == AiReasoningEffort.PROVIDER_DEFAULT || settings.effort == AiReasoningEffort.LOW) {
            return client.streamText(connection, request(settings.effort)).toList()
        }
        return try {
            client.streamText(connection, request(AiReasoningEffort.LOW)).toList()
        } catch (e: AiClientException) {
            val status = (e.error as? AiError.Http)?.status
            if (status != HTTP_BAD_REQUEST) throw e
            Log.d(TAG, "repair: low effort refused, asking with the set effort")
            client.streamText(connection, request(settings.effort)).toList()
        }
    }

    /**
     * The material, filled from the server's favorites when the local history holds fewer than
     * [minTracks], or null when it stays below that.
     */
    private suspend fun material(serverId: String?, request: AiMixRequest, minTracks: Int): AiMixMaterial? {
        val local = materialBuilder.build(serverId, request.nowMs, request.random)
        if (local.tracks.size >= MATERIAL_MIN_TRACKS) return local
        val favorites = serverFavorites()
        if (favorites.isEmpty()) return local.takeIf { it.tracks.size >= minTracks }
        return materialBuilder.build(serverId, request.nowMs, request.random, favorites)
            .takeIf { it.tracks.size >= minTracks }
    }

    private suspend fun serverFavorites(): List<MaterialCandidate> {
        val favorites = try {
            musicRepository.getTracks(limit = FAVORITES_SAMPLE, orderBy = RANDOM_ORDER, favoriteOnly = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "favorites for the material failed: ${e.javaClass.simpleName}")
            emptyList()
        }
        return favorites.map {
            MaterialCandidate(
                trackUri = it.uri,
                title = it.name,
                artist = trackFirstArtistName(it),
                artistUri = it.artistUri.orEmpty(),
                source = MaterialSource.LIKED,
                creditedNames = it.artistNames.split(ARTIST_NAMES_SEPARATOR).map(String::trim).filter(String::isNotEmpty),
                creditedUris = it.artistUris,
            )
        }
    }

    /**
     * Records a mix that was put on a queue and removes expired search results. Nothing is
     * written for a mix with no track, or when the app is connected to another server than the
     * one the mix was built for, because the mix is not part of that server's history.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun logMix(mix: AiMixLog) {
        val serverId = mix.serverId
        if (serverId == null || mix.tracks.isEmpty()) return
        // No server id means "not connected", which is how a mix ends when the connection drops.
        val current = musicRepository.serverId()
        if (current != null && current != serverId) return
        try {
            aiCacheDao.logMix(
                AiMixLogEntity(
                    serverId = serverId,
                    createdAt = mix.nowMs,
                    model = mix.model,
                    name = mix.name,
                    theme = mix.theme,
                    artists = mix.tracks.map { trackFirstArtistName(it) }.distinct(),
                    uris = mix.tracks.map { it.uri },
                    tracks = mix.tracks.map { "${trackFirstArtistName(it)} - ${it.name}" },
                    callMs = mix.callMs,
                    described = mix.described,
                ),
            )
            aiCacheDao.deleteExpiredResolutions(AiCacheTtl.foundCutoff(mix.nowMs), AiCacheTtl.notFoundCutoff(mix.nowMs))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "mix log not written: ${e.javaClass.simpleName}")
        }
    }

    /** The state of one build. */
    private class MixRun(
        val serverId: String?,
        val model: String,
        val selection: AiMixSelection,
        /** True for a mix the listener described. Only such a mix can be refused. */
        val described: Boolean,
        /** What the model may look up, for a described mix. */
        val library: AiMixLibrary?,
        val today: LocalDate,
    ) {
        val delivered = mutableListOf<Track>()

        /**
         * The most tracks of the mix. Set while the answer is read, which runs ahead of the
         * delivery on another thread.
         */
        @Volatile var length = MIX_LENGTH
            private set

        /** How long the mix plays, for a request that names a time. Its tracks are then counted by their real length. */
        @Volatile private var minutes: Int? = null
        private var lengthAsked = false

        val playedMinutes: Int get() = delivered.sumOf { it.duration?.takeIf { s -> s > 0 } ?: UNKNOWN_TRACK_S }.toInt() / 60
        val lengthLabel: String get() = minutes?.let { "$it minutes" } ?: "$length tracks"

        /**
         * Whether the mix has what it was asked for. It then ends, and the model call is
         * cancelled. A mix of a given time ends with the track that comes within
         * [LENGTH_SLACK_MIN] minutes of it, because one more would pass it by more.
         */
        val isFull: Boolean
            get() = delivered.size >= length ||
                (delivered.size >= START_TRACKS && minutes?.let { playedMinutes >= it - LENGTH_SLACK_MIN } == true)

        /**
         * At most this many picks are read from one answer. A model that follows the prompt,
         * which asks for a third more tracks than the mix holds, never reaches it.
         */
        val maxPicks: Int get() = maxOf(MAX_PICKS_READ, length * 2)

        /** The length the request asks for, as the model read it. Only a described mix has a request, and the first answer counts. */
        fun askLength(tracks: Int?, minutes: Int?) {
            if (!described || lengthAsked || (tracks == null && minutes == null)) return
            lengthAsked = true
            // The time decides when both are given. The number of tracks is then only a limit, for very short tracks.
            this.minutes = minutes
            length = (if (minutes != null) minutes / SHORT_TRACK_MIN else tracks ?: MIX_LENGTH).coerceIn(START_TRACKS, MAX_MIX_LENGTH)
        }

        /** True once a header line was seen. A later one is ignored. */
        var named = false
        var name: String? = null
        var theme: String? = null

        /** How long the answer took (both, when it was asked twice), for the repair round's log line. */
        var answerMs = 0L

        /** The track and artist-only lines read from the answer. */
        var lines = 0

        /** For the log: the artist-only lines among [lines], and the tracks found that the mix rules refused. */
        var artistLines = 0
        var refused = 0

        /** What the repair round is asked, in the order of the answer. */
        val wants = mutableListOf<RepairWant>()
        var declined = false

        /** True when a refusal came after the start. The mix keeps its tracks but gets no repair round. */
        var refusedLate = false
        var complete = true

        /** True once [START_TRACKS] tracks are out. Read by the searches, which run on other threads. */
        @Volatile var started = false
    }

    private sealed interface Step {
        data class Header(val name: String?, val theme: String?) : Step
        data object Refused : Step
        data class ArtistOnly(val artist: String) : Step

        /** [missed] is what the repair round is asked when [track] does not join the mix, or null for nothing. */
        data class Candidate(
            val track: Track?,
            val own: Boolean,
            val missed: RepairWant? = null,
            /** True for a track the model looked up and chose by its id. */
            val listed: Boolean = false,
        ) : Step
        data class Broken(val cause: AiClientException) : Step
    }

    companion object {
        private const val TAG = "AiMix"

        /** The model is asked for more tracks than the mix holds, because some are not found or not allowed. */
        const val REQUESTED_TRACKS = 20

        /** [MixRun.maxPicks] of a mix of the usual length, half as many again as were asked for. */
        const val MAX_PICKS_READ = 30

        /** The tracks of a mix whose request asks for no length. */
        const val MIX_LENGTH = 15

        /** The most a request can ask for: about three hours. The whole answer has to fit in one model call. */
        const val MAX_MIX_LENGTH = 50

        /** A mix of a given time may end this much short of it. */
        private const val LENGTH_SLACK_MIN = 2
        private const val SHORT_TRACK_MIN = 2

        /** Counted for a track whose length the server does not know, in seconds. */
        private const val UNKNOWN_TRACK_S = 240.0

        /** Playback starts with this many tracks, and the rest are appended to the queue. */
        const val START_TRACKS = 3

        /**
         * Until [START_TRACKS] tracks are out, a pick may take this long over both searches and
         * is skipped, uncached, when it runs out. Picks are handed over in the model's order, so
         * without it one pick at the full limit of both searches (16 s) holds the start while
         * the tracks behind it are ready. After the start each search has its own limit.
         */
        const val START_PICK_BUDGET_MS = 6_000L

        /** The repair round runs with at least this many missed picks, or with one artist-only line. */
        const val MIN_REPAIR_MISSES = 2

        /** The repair round asks about at most this many artists, and never more than the mix has room for. */
        const val MAX_REPAIR_ARTISTS = 15

        /** Catalogue titles listed per artist: more for a described mix, whose request may want a less known track. */
        const val REPAIR_TITLES_DESCRIBED = 25
        const val REPAIR_TITLES_PLAIN = 15

        /** The repair round, from the first catalogue call to the end of its answer. */
        const val REPAIR_TIMEOUT_MS = 20_000L

        /** The catalogue's part of the round at most. Measured: 10 artists in 2.5 s on four lanes. */
        const val REPAIR_CATALOGUE_TIMEOUT_MS = 10_000L

        /** Kept free at the end of the start window, for the delivery to start playback. */
        const val REPAIR_START_MARGIN_MS = 2_000L

        /** A described answer with fewer lines than this is asked once more. */
        const val MIN_DESCRIBED_LINES = 8

        /** Asking again before the start needs this much of the window: the call, its searches and a repair round. */
        const val MIN_ASK_AGAIN_WINDOW_MS = 20_000L

        /** [MIN_ASK_AGAIN_WINDOW_MS] for a call that may search the web first. */
        const val MIN_SEARCH_AGAIN_WINDOW_MS = 45_000L

        /** A round before the start needs at least this much of the window, or it is skipped. */
        const val MIN_REPAIR_WINDOW_MS = 8_000L

        private const val HTTP_BAD_REQUEST = 400

        /** How a provider answers a model that cannot search or call functions, or a missing Responses API. */
        private val REACH_REFUSED = setOf(HTTP_BAD_REQUEST, 404, 422)

        /** With the track being waited for and the one being handed over, about four searches run at once. */
        private const val RESOLVE_AHEAD = 2
        private const val FAVORITES_SAMPLE = 50
        private const val RANDOM_ORDER = "random"
    }
}
