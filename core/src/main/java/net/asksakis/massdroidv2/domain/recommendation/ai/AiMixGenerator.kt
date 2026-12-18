package net.asksakis.massdroidv2.domain.recommendation.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.transformWhile
import kotlinx.serialization.json.Json
import net.asksakis.massdroidv2.data.ai.AiClientException
import net.asksakis.massdroidv2.data.ai.AiConnection
import net.asksakis.massdroidv2.data.ai.AiMixSettings
import net.asksakis.massdroidv2.data.ai.AiMixSettingsStore
import net.asksakis.massdroidv2.data.ai.AiTextRequest
import net.asksakis.massdroidv2.data.ai.OpenAiCompatClient
import net.asksakis.massdroidv2.data.ai.db.AiCacheDao
import net.asksakis.massdroidv2.data.ai.db.AiCacheTtl
import net.asksakis.massdroidv2.data.ai.db.AiMixLogEntity
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.SeedTrackMixGenerator
import net.asksakis.massdroidv2.domain.recommendation.seedTrackInjectCount
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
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
    private val musicRepository: MusicRepository,
    private val aiCacheDao: AiCacheDao,
    private val json: Json,
) {
    fun build(request: AiMixRequest): Flow<AiMixEvent> = flow {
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
        // The length only: a debug log can be shared in a public issue.
        if (described != null) Log.d(TAG, "request: ${described.length} characters")
        val ownCount = seedTrackInjectCount(request.discovery, MIX_LENGTH)
        val prompt = buildAiMixPrompt(material, request.localNow, REQUESTED_TRACKS, ownCount, described)
        val selection = AiMixSelection(material.tracks, ownCount, request.recency, described = described != null)
        val run = MixRun(serverId, settings.modelId, selection, described = described != null)
        val startedNs = System.nanoTime()
        emit(AiMixEvent.Call(serverId, settings.modelId))
        try {
            steps(settings, prompt, run, request.nowMs).transformWhile<Step, AiMixEvent> { step ->
                when (step) {
                    is Step.Header -> if (!run.named) {
                        run.named = true
                        (step.name ?: step.theme)?.let { emit(AiMixEvent.Header(it, step.theme)) }
                    }
                    // A refusal counts until playback can start; after it the start may be on the queue already.
                    Step.Refused -> if (!run.started) run.declined = true else Log.d(TAG, "refusal after the start, ignored")
                    is Step.Candidate -> if (step.track != null && run.selection.accept(step.track, step.own)) {
                        run.delivered += step.track
                        if (run.delivered.size >= START_TRACKS) run.started = true
                        emit(AiMixEvent.TrackReady(step.track))
                    }
                    is Step.Broken -> {
                        if (run.delivered.isEmpty()) throw step.cause
                        run.complete = false
                    }
                }
                !run.declined && run.delivered.size < MIX_LENGTH
            }.collect { emit(it) }
        } finally {
            val callMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
            Log.d(TAG, "answer: ${run.delivered.size} tracks in $callMs ms, complete=${run.complete}")
        }
        emit(if (run.declined) AiMixEvent.Declined else AiMixEvent.Finished(run.delivered.size, run.complete))
    }

    /**
     * The answer as ordered steps. Up to [RESOLVE_AHEAD] searches run ahead of the track that is
     * waited for, because one slow search must not hold the tracks behind it more than needed.
     * A broken stream arrives as the last step, after the tracks that were already named.
     *
     * The answer is read up to [MAX_PICKS_READ] picks, so an endpoint that goes on naming tracks
     * cannot keep the searches running until the call times out. A refusal line ends the
     * reading too. It counts only for a described mix: a mix without a request has nothing to
     * refuse, and the line is dropped like any unknown one.
     */
    private fun steps(settings: AiMixSettings, prompt: AiMixPrompt, run: MixRun, nowMs: Long): Flow<Step> =
        flow<Deferred<Step>> {
            val connection = AiConnection(settings.preset, settings.baseUrl, settingsStore.apiKey())
            val textRequest = AiTextRequest(settings.modelId, prompt.user, prompt.system, settings.effort)
            coroutineScope {
                try {
                    var picks = 0
                    var refused = false
                    client.streamText(connection, textRequest).takeWhile { line ->
                        for (parsed in parseAiMixLines(line, json)) {
                            if (refused || picks >= MAX_PICKS_READ) break
                            when (parsed) {
                                is AiMixLine.Header -> emit(CompletableDeferred(Step.Header(parsed.name, parsed.theme)))
                                is AiMixLine.Pick -> {
                                    picks++
                                    emit(async { candidate(parsed, run, nowMs) })
                                }
                                AiMixLine.Refused -> if (run.described) {
                                    refused = true
                                    emit(CompletableDeferred(Step.Refused))
                                }
                            }
                        }
                        if (picks >= MAX_PICKS_READ) Log.d(TAG, "answer cut at $MAX_PICKS_READ picks")
                        !refused && picks < MAX_PICKS_READ
                    }.collect()
                } catch (e: AiClientException) {
                    emit(CompletableDeferred(Step.Broken(e)))
                }
            }
        }.buffer(RESOLVE_AHEAD).map { it.await() }

    private suspend fun candidate(pick: AiMixLine.Pick, run: MixRun, nowMs: Long): Step.Candidate {
        val kind = run.selection.kindOf(pick.artist, pick.title).let { kind ->
            val alt = pick.altTitle
            if (kind == PickKind.Unknown && alt != null) run.selection.kindOf(pick.artist, alt) else kind
        }
        val candidate = when (kind) {
            is PickKind.Own -> Step.Candidate(materialMixTrack(kind.track), own = true)
            PickKind.Rejected -> Step.Candidate(null, own = false)
            PickKind.Unknown -> {
                // Until playback can start, one slow pick must not hold the ready ones behind it.
                val budgetMs = if (run.started) null else START_PICK_BUDGET_MS
                Step.Candidate(resolver.resolve(run.serverId, pick.artist, pick.title, nowMs, budgetMs, pick.altTitle), own = false)
            }
        }
        // Debug builds only. A pick with no track was not found, or is a sample track the mix may
        // not reuse. The picks of a described mix tell its subject, so only their outcome is logged.
        if (run.described) {
            Log.d(TAG, "pick: ${if (candidate.track == null) "none" else "found"}")
        } else {
            Log.d(TAG, "pick: ${pick.artist} - ${pick.title}${pick.altTitle?.let { " / $it" }.orEmpty()} -> ${candidate.track?.let { "${it.artistNames} - ${it.name}" }}")
        }
        return candidate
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
    ) {
        val delivered = mutableListOf<Track>()

        /** True once a header line was seen. A later one is ignored. */
        var named = false
        var declined = false
        var complete = true

        /** True once [START_TRACKS] tracks are out. Read by the searches, which run on other threads. */
        @Volatile var started = false
    }

    private sealed interface Step {
        data class Header(val name: String?, val theme: String?) : Step
        data object Refused : Step
        data class Candidate(val track: Track?, val own: Boolean) : Step
        data class Broken(val cause: AiClientException) : Step
    }

    companion object {
        private const val TAG = "AiMix"

        /** The model is asked for more tracks than the mix holds, because some are not found or not allowed. */
        const val REQUESTED_TRACKS = 20

        /**
         * At most this many picks are read from one answer, half as many again as were asked
         * for. A model that follows the prompt never reaches it.
         */
        const val MAX_PICKS_READ = 30

        /** The mix ends, and the model call is cancelled, at this many tracks. */
        const val MIX_LENGTH = 15

        /** Playback starts with this many tracks, and the rest are appended to the queue. */
        const val START_TRACKS = 3

        /**
         * Until [START_TRACKS] tracks are out, a pick may take this long over both searches and
         * is skipped, uncached, when it runs out. Picks are handed over in the model's order, so
         * without it one pick at the full limit of both searches (16 s) holds the start while
         * the tracks behind it are ready. After the start each search has its own limit.
         */
        const val START_PICK_BUDGET_MS = 6_000L

        /** With the track being waited for and the one being handed over, about four searches run at once. */
        private const val RESOLVE_AHEAD = 2
        private const val FAVORITES_SAMPLE = 50
        private const val RANDOM_ORDER = "random"
    }
}
