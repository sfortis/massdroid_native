package net.asksakis.massdroidv2.domain.recommendation.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.asksakis.massdroidv2.data.ai.AiClientException
import net.asksakis.massdroidv2.data.ai.AiError
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository.QueueFilterMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

/**
 * The tracks of one AI mix that are, or may be, on the queue, as they are added. Read from
 * other threads.
 */
class AiMixSession {
    private val accepted = CopyOnWriteArrayList<Track>()
    private val settled = AtomicBoolean(false)

    /** The tracks sent to the queue so far that the server took or may have taken, in queue order. */
    val tracks: List<Track> get() = accepted.toList()

    internal fun add(tracks: List<Track>) {
        accepted += tracks
    }

    /** True for the first caller only, so what the mix consumed is recorded once. */
    fun settle(): Boolean = settled.compareAndSet(false, true)
}

/** How the start of an AI mix ended. */
sealed interface AiMixStart {
    /**
     * The queue was replaced with the first tracks and plays them. More tracks may follow.
     * [name] is the title the model gave the set, when it gave one.
     */
    data class Playing(val name: String?) : AiMixStart

    /** No AI mix: the queue was not touched, and the classic engine should build the mix. */
    data class FellBack(val reason: AiMixFallBack) : AiMixStart

    /** The replace got no answer, so the queue may hold the first tracks. No other mix is sent after it. */
    data class Failed(val cause: Exception) : AiMixStart
}

enum class AiMixFallBack {
    NOT_CONFIGURED,
    NOT_ENOUGH_MATERIAL,
    CALL_FAILED,
    NO_TRACKS,

    /** The answer ended with fewer tracks than the start needs ([AiMixGenerator.START_TRACKS]). */
    TOO_FEW,

    /** The server refused every track of the start. */
    REFUSED,

    /** The model answered that the request of a described mix does not describe music. */
    NOT_MUSIC,
    STOPPED,
}

/**
 * One AI mix being delivered. [job] runs until the last track is appended. [start] completes
 * when playback has started or cannot start. It always completes, also for a job that is
 * cancelled before it ran a single line.
 */
class AiMixRun internal constructor(
    val job: Job,
    val start: Deferred<AiMixStart>,
    val session: AiMixSession,
    private val phase: AtomicReference<StartPhase>,
) {
    /**
     * Gives up on a run that has not started and returns how it ended. A run that has not sent
     * its replace yet never sends it and reports [AiMixFallBack.STOPPED]. A run whose replace is
     * already on the way is not cancelled, because the first tracks may land whatever the app
     * does next: its answer is awaited, which the command's own timeout bounds, and the result
     * is [AiMixStart.Playing] or [AiMixStart.Failed]. The caller must not build another mix
     * after either of those two.
     */
    suspend fun stopBeforeStart(): AiMixStart {
        if (phase.compareAndSet(StartPhase.WAITING, StartPhase.ABANDONED)) job.cancel()
        return start.await()
    }
}

/** Where a run is on the way to its replace. The step out of [WAITING] is taken once. */
internal enum class StartPhase { WAITING, SENDING, ABANDONED }

/**
 * Puts an AI mix on a queue in two parts, so the music starts before the model has finished.
 * When the first [AiMixGenerator.START_TRACKS] tracks are ready the queue is replaced with them
 * and plays. Every later track is appended, one call per track, in the model's order.
 *
 * The appends end when the model's answer ends (at most [AiMixGenerator.MAX_MIX_LENGTH] tracks),
 * when the queue no longer plays this mix (see [PlayerRepository.isGeneratedQueue]), after
 * [MAX_FAILED_APPENDS] failed appends in a row (a player that went away, a lost connection), or
 * when the caller cancels [AiMixRun.job], which a new Smart Mix or Genre Radio does before it
 * touches the queue.
 *
 * Known limits, accepted for this version:
 * - The check of the queue and the append are two steps. A track can land at the end of a queue
 *   that the listener replaced between them. It is one track at most, because the next check
 *   sees the new queue.
 * - A short disconnect ends the appends for good, through the failed appends. The mix keeps the
 *   tracks it has.
 *
 * The mix log, which the next prompt reads to avoid repeats, is written here and not by the
 * generator, from the tracks the queue took. A mix that never played writes no log.
 */
class AiMixDelivery @Inject constructor(
    private val generator: AiMixGenerator,
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
) {
    /** Starts the build in [scope] and returns at once. */
    @Suppress("TooGenericExceptionCaught")
    fun launch(scope: CoroutineScope, queueId: String, request: AiMixRequest): AiMixRun {
        val start = CompletableDeferred<AiMixStart>()
        val session = AiMixSession()
        val phase = AtomicReference(StartPhase.WAITING)
        val target = Target(queueId, session, start, phase, described = request.described != null)
        val job = scope.launch {
            try {
                deliver(request, target)
            } catch (e: CancellationException) {
                // A cancel cannot arrive between the sent replace and its result. If one is
                // thrown there from below, the list may play and must not be reported as stopped.
                if (target.sent) start.complete(AiMixStart.Failed(e))
                throw e
            } catch (e: Exception) {
                // Before the replace was sent the queue is untouched, so the classic engine can build the mix.
                Log.w(TAG, "AI mix delivery failed: ${e.logLabel()}")
                start.complete(if (target.sent) AiMixStart.Failed(e) else AiMixStart.FellBack(AiMixFallBack.CALL_FAILED))
            } finally {
                val callMs = target.callStartedNs?.let { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - it) } ?: 0L
                withContext(NonCancellable) { logMix(target, request.nowMs, callMs) }
            }
        }
        // Not in a finally of the job: a job cancelled before it is dispatched runs none of its code.
        job.invokeOnCompletion { start.complete(AiMixStart.FellBack(AiMixFallBack.STOPPED)) }
        return AiMixRun(job, start, session, phase)
    }

    /** Where one mix goes and what is known about it. Written by the delivery job only. */
    private class Target(
        val queueId: String,
        val session: AiMixSession,
        val start: CompletableDeferred<AiMixStart>,
        val phase: AtomicReference<StartPhase>,
        /** True for a mix the listener described. */
        val described: Boolean,
    ) {
        var call: AiMixEvent.Call? = null

        /** When the model request began. The time from here to the end of [deliver] is the call time. */
        var callStartedNs: Long? = null
        var name: String? = null
        var theme: String? = null

        /** True once the replace was handed to the server. */
        @Volatile var sent = false
    }

    private suspend fun deliver(request: AiMixRequest, target: Target) {
        val first = mutableListOf<Track>()
        var failedAppends = 0
        generator.build(request).takeWhile { event ->
            when (event) {
                is AiMixEvent.Unavailable -> {
                    Log.d(TAG, "AI mix not built: ${event.reason}")
                    target.start.complete(AiMixStart.FellBack(event.reason.toFallBack()))
                    false
                }
                is AiMixEvent.Call -> {
                    target.call = event
                    target.callStartedNs = System.nanoTime()
                    true
                }
                is AiMixEvent.Header -> {
                    target.name = event.name
                    target.theme = event.theme
                    true
                }
                AiMixEvent.Declined -> {
                    // Reported before anything is sent. The session is empty, so no log is written.
                    Log.d(TAG, "AI mix not built: the request does not describe music")
                    target.start.complete(AiMixStart.FellBack(AiMixFallBack.NOT_MUSIC))
                    false
                }
                is AiMixEvent.TrackReady -> when {
                    // Asked immediately before the append. See the class comment for what can still slip through.
                    target.start.isCompleted -> isStillThisMix(target.queueId) && run {
                        failedAppends = if (append(target, event.track)) 0 else failedAppends + 1
                        (failedAppends < MAX_FAILED_APPENDS).also {
                            if (!it) Log.d(TAG, "AI mix appends stop: $MAX_FAILED_APPENDS appends failed in a row")
                        }
                    }
                    else -> {
                        first += event.track
                        first.size < AiMixGenerator.START_TRACKS || begin(target, first)
                    }
                }
                is AiMixEvent.Finished -> {
                    // An answer that ends before the start, broken off or complete, gave too
                    // little for a mix. Nothing was sent, so the queue is untouched.
                    if (!target.start.isCompleted) {
                        Log.d(TAG, "AI mix not built: ${first.size} tracks of the answer were found and allowed")
                        val reason = if (first.isEmpty()) AiMixFallBack.NO_TRACKS else AiMixFallBack.TOO_FEW
                        target.start.complete(AiMixStart.FellBack(reason))
                    }
                    false
                }
            }
        }.collect()
    }

    /**
     * Replaces the queue with the first tracks and completes [Target.start]. True when the mix
     * plays. A run that was given up on ([AiMixRun.stopBeforeStart]) sends nothing. Once the
     * replace is sent it cannot be taken back, so from there to the reported result the step is
     * not cancellable: a cancel in between would otherwise report "stopped" for a list that may
     * be playing, and leave the queue's mode set for it. The step ends with the server's answer
     * or with the command's own timeout, about 30 s at most.
     */
    private suspend fun begin(target: Target, tracks: List<Track>): Boolean {
        if (!target.phase.compareAndSet(StartPhase.WAITING, StartPhase.SENDING)) {
            target.start.complete(AiMixStart.FellBack(AiMixFallBack.STOPPED))
            return false
        }
        val playing = withContext(NonCancellable) { sendStart(target, tracks) }
        // A cancel that arrived during the replace takes effect here, before the first append.
        currentCoroutineContext().ensureActive()
        return playing
    }

    /**
     * The queue's filter mode follows the rules of the classic delivery: set before the call,
     * kept only if the server takes the list, and left as set when no answer came.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun sendStart(target: Target, tracks: List<Track>): Boolean {
        val queueId = target.queueId
        val start = target.start
        val previous = playerRepository.prepareQueueFilterMode(queueId, QueueFilterMode.AI_GENERATED, tracks, target.name)
        target.sent = true
        val accepted = try {
            replaceQueue(queueId, tracks)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val mayHaveLanded = e is MaApiException && e.mayHaveTakenEffect
            // Tracks that may be on the queue count as part of the mix, for the cooldown and the log.
            if (mayHaveLanded) target.session.add(tracks) else playerRepository.revertQueueFilterMode(queueId, previous)
            Log.w(TAG, "AI mix start failed: ${e.logLabel()}, may have landed=$mayHaveLanded")
            start.complete(AiMixStart.Failed(e))
            return false
        }
        if (accepted.isEmpty()) {
            playerRepository.revertQueueFilterMode(queueId, previous)
            Log.d(TAG, "AI mix not started: the server refused every track of the start")
            start.complete(AiMixStart.FellBack(AiMixFallBack.REFUSED))
            return false
        }
        // The list kept with the queue holds only what the server took, so saving the mix does not send refused tracks.
        if (accepted.size < tracks.size) playerRepository.prepareQueueFilterMode(queueId, QueueFilterMode.AI_GENERATED, accepted, target.name)
        playerRepository.commitQueueFilterMode(queueId)
        target.session.add(accepted)
        Log.d(TAG, "AI mix started with ${accepted.size} tracks")
        start.complete(AiMixStart.Playing(target.name))
        return true
    }

    /**
     * The tracks of [tracks] the server took. One track the server cannot load fails the whole
     * request, so a refused list is sent again a track at a time. A call that got no answer is
     * thrown: the list may have landed, and sending it again could queue it twice.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun replaceQueue(queueId: String, tracks: List<Track>): List<Track> {
        try {
            musicRepository.playMedia(queueId, tracks.map { it.uri }, option = OPTION_REPLACE, awaitResponse = true)
            return tracks
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is MaApiException && e.mayHaveTakenEffect) throw e
            Log.w(TAG, "AI mix start refused (${e.logLabel()}), sending the tracks one by one")
        }
        val accepted = mutableListOf<Track>()
        for (track in tracks) {
            try {
                val option = if (accepted.isEmpty()) OPTION_REPLACE else OPTION_ADD
                musicRepository.playMedia(queueId, listOf(track.uri), option = option, awaitResponse = true)
                accepted += track
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is MaApiException && e.mayHaveTakenEffect) throw e
            }
        }
        return accepted
    }

    /**
     * Appends one track. False when the server did not confirm it. A call with no answer may
     * still have put the track on the queue, so the track is kept as part of the mix, for the
     * queue check and for the cooldown, while the call counts as failed.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun append(target: Target, track: Track): Boolean {
        val confirmed = try {
            musicRepository.playMedia(target.queueId, listOf(track.uri), option = OPTION_ADD, awaitResponse = true)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "AI mix append failed: ${e.logLabel()}")
            val mayHaveLanded = e is MaApiException && e.mayHaveTakenEffect
            if (!mayHaveLanded) return false
            false
        }
        playerRepository.extendGeneratedQueue(target.queueId, listOf(track))
        target.session.add(listOf(track))
        return confirmed
    }

    private fun isStillThisMix(queueId: String): Boolean =
        playerRepository.isGeneratedQueue(queueId, QueueFilterMode.AI_GENERATED).also {
            if (!it) Log.d(TAG, "AI mix appends stop: the queue no longer plays this mix")
        }

    private suspend fun logMix(target: Target, nowMs: Long, callMs: Long) {
        val call = target.call ?: return
        val tracks = target.session.tracks
        Log.d(TAG, "AI mix ended: ${tracks.size} tracks on the queue, model call $callMs ms")
        if (tracks.isEmpty()) return
        generator.logMix(AiMixLog(call.serverId, call.model, target.name, target.theme, tracks, callMs, nowMs, target.described))
    }

    private fun AiMixUnavailable.toFallBack() = when (this) {
        AiMixUnavailable.NOT_CONFIGURED -> AiMixFallBack.NOT_CONFIGURED
        AiMixUnavailable.NOT_ENOUGH_MATERIAL -> AiMixFallBack.NOT_ENOUGH_MATERIAL
    }

    companion object {
        /** The tag of every AI mix log line, so one filter shows why a mix did not play. */
        const val TAG = "AiMix"
        private const val OPTION_REPLACE = "replace"
        private const val OPTION_ADD = "add"

        /** After this many appends in a row that the server did not confirm, the rest of the mix is dropped. */
        const val MAX_FAILED_APPENDS = 3
    }
}

/** What a failure was, for a log line. It never holds a key, a prompt or a provider's message text. */
internal fun Exception.logLabel(): String = when (this) {
    is AiClientException -> when (val error = error) {
        is AiError.Http -> "provider answered ${error.status}"
        else -> error.javaClass.simpleName
    }
    is MaApiException -> "server error $code"
    else -> javaClass.simpleName
}
