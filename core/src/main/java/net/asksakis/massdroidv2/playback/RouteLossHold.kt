package net.asksakis.massdroidv2.playback

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.data.sendspin.SendspinManager

/**
 * Silences the output when an external sink (Bluetooth, wired or USB) drops to the phone
 * speaker, and confirms the loss only if the sink is still gone after [SETTLE_MS].
 *
 * Nothing leaks to the speaker on a real loss, and a short flap plays on. An active sink does
 * flap: on Android Auto every message notification moved the output to the speaker and back
 * within 2 to 3 s (issue #68), and an immediate pause left the music stopped until the
 * listener pressed play.
 *
 * Main thread only: the device callbacks, the noisy receiver and the engine's routing
 * callback all run there.
 */
internal class RouteLossHold(
    private val scope: CoroutineScope,
    private val sendspinManager: SendspinManager,
    private val freeze: OutputFreeze,
    private val sinkIsBack: () -> Boolean,
    private val onSinkBackUnreported: () -> Unit,
) {
    private var confirmJob: Job? = null

    // The mute that was in force before the hold silenced the output.
    private var mutedBefore = false

    val isPending: Boolean get() = confirmJob?.isActive == true

    /** Silence the output now, and call [onConfirmed] if the sink does not return. */
    fun begin(source: String, onConfirmed: () -> Unit) {
        mutedBefore = sendspinManager.isMuted
        sendspinManager.setMuted(true)
        freeze.freeze(OutputFreeze.Reason.ROUTE_LOSS)
        Log.i(TAG, "External sink lost ($source): output silenced, pausing if it is still gone in ${SETTLE_MS}ms")
        confirmJob = scope.launch(Dispatchers.Main.immediate) {
            delay(SETTLE_MS)
            confirmJob = null
            if (sinkIsBack()) {
                restoreOutput()
                Log.i(TAG, "External sink back by the deadline: no pause")
                onSinkBackUnreported()
            } else {
                Log.i(TAG, "External sink still gone after ${SETTLE_MS}ms")
                onConfirmed()
            }
        }
    }

    /** The route came back to an external sink while the loss was being confirmed. */
    fun release(reason: String) {
        val job = confirmJob ?: return
        job.cancel()
        confirmJob = null
        restoreOutput()
        Log.i(TAG, "External sink loss not confirmed ($reason): playing on")
    }

    /** Put the output back as it was before [begin]. */
    fun restoreOutput() {
        freeze.release(OutputFreeze.Reason.ROUTE_LOSS)
        sendspinManager.setMuted(mutedBefore)
    }

    /** Sendspin stops: drop the wait and the mute. The freeze goes with [OutputFreeze.clear]. */
    fun stop() {
        val job = confirmJob ?: return
        job.cancel()
        confirmJob = null
        sendspinManager.setMuted(mutedBefore)
    }

    private companion object {
        const val TAG = "SendspinCtrl"
        // An external sink that drops to the phone speaker is only believed gone
        // after the route has stayed off every external sink this long. A message
        // notification on Android Auto moves the output to the speaker and back
        // in 2 to 3 s, and the A2DP connect handshake flaps for up to about 5 s;
        // both used to pause the music for good. The output is silenced for the
        // whole window, so nothing reaches the speaker on a real disconnect.
        const val SETTLE_MS = 5_000L
    }
}
