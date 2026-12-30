package net.asksakis.massdroidv2.domain.player

import android.util.Log
import kotlinx.coroutines.CancellationException
import net.asksakis.massdroidv2.domain.model.QueueSource
import net.asksakis.massdroidv2.domain.model.QueueState
import net.asksakis.massdroidv2.domain.model.RepeatMode
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "QueueModes"

/** The two order settings of a queue, named as the messages say them. */
enum class QueueMode(val label: String) {
    SHUFFLE("shuffle"),
    REPEAT("repeat"),
}

/** What came of a press on shuffle or repeat. */
sealed interface QueueModeOutcome {
    data object Changed : QueueModeOutcome

    /**
     * The queue is dynamic: a smart playlist or a radio feeds it on demand and decides the order,
     * so the server refuses both commands. This is not Don't Stop the Music, a separate flag that
     * does not lock them. [source] is what the queue was started from, when that is known.
     */
    data class RefusedByQueue(val mode: QueueMode, val source: QueueSource?) : QueueModeOutcome

    data class Failed(val mode: QueueMode, val cause: Exception) : QueueModeOutcome
}

/** Shuffle and repeat, shared by the phone and the TV player. */
@Singleton
class QueueModeActions @Inject constructor(private val musicRepository: MusicRepository) {

    suspend fun toggleShuffle(queue: QueueState): QueueModeOutcome = change(queue, QueueMode.SHUFFLE) {
        musicRepository.shuffleQueue(queue.queueId, !queue.shuffleEnabled)
    }

    /** Off, then the whole queue, then the one track, then off again. */
    suspend fun cycleRepeat(queue: QueueState): QueueModeOutcome = change(queue, QueueMode.REPEAT) {
        val next = when (queue.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        musicRepository.repeatQueue(queue.queueId, next)
    }

    private suspend fun change(queue: QueueState, mode: QueueMode, send: suspend () -> Unit): QueueModeOutcome {
        if (queue.isDynamic) return QueueModeOutcome.RefusedByQueue(mode, queue.source)
        return try {
            send()
            QueueModeOutcome.Changed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "${mode.label} failed: ${e.message}")
            QueueModeOutcome.Failed(mode, e)
        }
    }
}
