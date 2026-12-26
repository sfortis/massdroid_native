package net.asksakis.massdroidv2.playback

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.data.sendspin.SendspinManager
import net.asksakis.massdroidv2.domain.repository.PlaybackIntentCause
import net.asksakis.massdroidv2.playback.AudioFocusPolicy.OwedResume

/** The playback that [PlaybackInterruptions] pauses and resumes. */
internal interface InterruptedPlayback {
    /** The listener wants music on this phone. */
    val listenerWants: Boolean
    val isGrouped: Boolean
    val localPlayerId: String?

    fun outputRoute(): OutputRoute
    fun externalSinkConnected(): Boolean

    /** Pause here and on the server. The resume is owed to the end of the interruption. */
    fun pauseForInterruption()

    /** Another app took over: pause, and forget that the listener wanted music. */
    fun stopForGood()

    /** Start the playback again that [pauseForInterruption] or a delayed focus held. */
    fun resumeAfterInterruption(playerId: String)

    /** The focus is back and nothing was paused: make sure the wanted music is audible. */
    fun resumeWanted()

    /** The connection may have dropped during a call, so do not wait for its own retry. */
    fun reconnectAfterInterruption()

    /** Forget that the listener wanted music, because the platform refused it. */
    fun abandonIntent()
}

/**
 * Decides what a call, an assistant, a spoken prompt or another player does to the music,
 * and when the music comes back.
 *
 * It owns the audio focus, the duck, the freeze of a grouped phone and the resume that an
 * interruption owes. It knows nothing about the connection or the server: it tells
 * [playback] to pause or to resume. The rules without state are in [AudioFocusPolicy].
 *
 * The focus and mode callbacks run on the main thread.
 */
internal class PlaybackInterruptions(
    private val audioManager: AudioManager,
    private val mainExecutor: Executor,
    private val sendspinManager: SendspinManager,
    private val scope: CoroutineScope,
    // True in the Android Automotive build, where the car itself mixes the apps' sound.
    private val isAutomotive: Boolean,
    private val freeze: OutputFreeze,
    private val playback: InterruptedPlayback,
) {
    private var focusRequest: AudioFocusRequest? = null

    /** True while the platform lets us play. */
    var holdsFocus = false
        private set

    private val duck = InterruptionDuck(audioManager, sendspinManager, scope)

    // Set while a start is owed to the next AUDIOFOCUS_GAIN: either another app
    // asked us to stop and we paused, or our own focus request came back DELAYED
    // and we have not started yet. Needed because both states leave the
    // listener's intent unable to answer on its own. Every other stop clears it through
    // [cancelOwedResume], or the gain would restart playback that the
    // listener, or a pulled headphone, had already stopped.
    @Volatile
    private var owedResume: OwedResume? = null

    // The short wait after a focus gain that read the phone speaker while an external sink
    // was still connected. Open only while [owedResume] is INTERRUPTION_SINK_LOST; every
    // path that clears the owed resume closes it.
    private val sinkReturnWindow = SinkReturnWindow(
        scope = CoroutineScope(scope.coroutineContext + Dispatchers.Main.immediate),
        // The device list as well as the route: with the output released, the route falls
        // back to isBluetoothA2dpOn, which may still say BT after the car has gone.
        sinkIsBack = { playback.externalSinkConnected() && playback.outputRoute().isExternal },
        onResume = {
            val owed = owedResume
            val id = playback.localPlayerId
            if (owed != null && id != null) {
                Log.i(TAG, "External sink back after the focus gain")
                resumeOwedPlayback(owed, id)
            }
        },
        onExpired = {
            owedResume = null
            Log.i(TAG, "External sink not back ${SinkReturnWindow.WINDOW_MS}ms after the focus gain: staying paused")
        },
    )

    // Only in the car build: a phone always takes the focus for a call.
    private val callModeWatch: CallModeWatch? = if (isAutomotive) {
        CallModeWatch(audioManager, mainExecutor, ::holdForCallMode, ::releaseCallModeHold)
    } else {
        null
    }

    // True while a call holds the playback although we still have the focus. The next
    // focus change takes over from it. Main thread only, like the focus listener.
    private var heldForCallMode = false

    // The mode listener waiting to act on a gain that arrived during a call, or null.
    // Typed as Any because the listener class only exists from API 31.
    private var heldCallGainListener: Any? = null

    // The pending check of whether a grouped transient focus loss was a call, or null.
    // Main thread only, like the focus listener that starts it.
    private var callModeCheckJob: Job? = null

    fun start() {
        focusRequest = buildFocusRequest()
        callModeWatch?.start()
    }

    /** Leave no duck, wait or focus request behind. */
    fun stop() {
        // A duck left in place would be a silent player on the next start, and
        // nothing else restores the gain once this watch is gone.
        duck.clear()
        callModeWatch?.stop()
        heldForCallMode = false
        cancelHeldCallGain()
        cancelCallModeCheck()
        abandonFocus()
    }

    /** Whether a play may start now. A delayed grant keeps the play owed; a refusal drops it. */
    fun mayPlay(): Boolean = holdsFocus || requestFocusToPlay()

    /** Take the focus for playback that the server started. */
    fun takeFocus() {
        if (!holdsFocus) requestFocus()
    }

    /** Settle the focus for a stream that is starting, see [AudioFocusPolicy.onStreamStart]. */
    fun onStreamStart(pauseOwedToServer: Boolean, listenerPausedWithMaDown: Boolean): AudioFocusPolicy.StreamStart {
        val outcome = AudioFocusPolicy.onStreamStart(
            holdsFocus = holdsFocus,
            pauseOwedToServer = pauseOwedToServer,
            listenerPausedWithMaDown = listenerPausedWithMaDown,
        ) { requestFocus() }
        if (outcome == AudioFocusPolicy.StreamStart.WAIT_FOR_GAIN) owedResume = OwedResume.DEFERRED_PLAY
        return outcome
    }

    /** Whether a pause with this [cause] is a decision to stay stopped. */
    fun pauseIsListenerDecision(cause: PlaybackIntentCause): Boolean =
        AudioFocusPolicy.pauseIsListenerDecision(cause, owedResume, holdsFocus && !heldForCallMode)

    /** Choosing another player cancels a resume owed to this one. */
    fun onPlayerSelected(selectedId: String?) {
        if (owedResume == null) return
        if (!AudioFocusPolicy.selectionCancelsOwedResume(selectedId, playback.localPlayerId)) return
        Log.i(TAG, "Another player was chosen: dropping the resume owed to this phone")
        cancelOwedResume()
    }

    /**
     * The external sink is gone for good.
     *
     * @return true when an interruption has already paused the playback. Its resume stays
     * owed, and the focus gain decides from the route (#68).
     */
    fun keepsResumeAfterSinkLoss(): Boolean {
        if (AudioFocusPolicy.onSinkLossConfirmed(owedResume) != AudioFocusPolicy.SinkLoss.KEEP_INTERRUPTION_RESUME) {
            return false
        }
        owedResume = OwedResume.INTERRUPTION_SINK_LOST
        return true
    }

    /** The output reached an external sink, which a focus gain may be waiting for. */
    fun onSinkReturned() {
        sinkReturnWindow.onSinkReturned()
    }

    /**
     * A start is under way, so nothing is owed to a later focus gain, and a wait for the
     * external sink closes with it.
     */
    fun forgetOwedResume() {
        sinkReturnWindow.cancel()
        owedResume = null
    }

    /**
     * Drop the start owed to the next focus gain, and withdraw a focus request that
     * is still queued for it.
     *
     * A DELAYED request stays in the platform's focus stack until it is abandoned.
     * Left there after the listener cancelled the play, it took the focus the
     * moment the lock cleared, with nothing playing, and the app that had been
     * playing before the call never got its own focus back.
     */
    fun cancelOwedResume() {
        sinkReturnWindow.cancel()
        val owed = owedResume ?: return
        owedResume = null
        if (owed == OwedResume.DEFERRED_PLAY) {
            Log.i(TAG, "Delayed play cancelled: withdrawing the queued focus request")
            abandonFocus()
        }
    }

    /**
     * The focus transitions below log at INFO, not DEBUG, on purpose. ProGuard
     * strips `Log.d` and `Log.v` from release builds (`app/proguard-rules.pro`),
     * so on a release build the only focus line that used to survive was the duck
     * safety timeout. A field report then cannot be answered: two reports about an
     * alarm and an Android Auto notification interrupting playback came in with no
     * way to tell which focus event had arrived or what we did with it. Focus
     * changes happen a handful of times a day, so keeping them costs nothing in
     * log volume. Do not demote them back to `Log.d`.
     */
    private fun buildFocusRequest(): AudioFocusRequest {
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        return AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttrs)
            .setAcceptsDelayedFocusGain(true)
            // On a phone, always be told about a duckable loss, and never let the
            // framework attenuate us on our behalf.
            //
            // The flag's name says pause, but what it selects is who handles the
            // duck: false lets the platform duck the player itself and may skip
            // the callback entirely, true guarantees the callback and leaves the
            // handling to us. We must have the callback, because the only thing
            // that attenuates this app is the manual duck on the native output
            // gain. On this phone the policy happens to notify anyway, verified in
            // dumpsys and by 27 duck events in the logs, so this changes nothing
            // here; on a device whose policy does not, we would be neither told
            // nor turned down, and the music would play over the interruption at
            // full volume. Safe under either reading of what the framework can do
            // to an AAudio stream: if it cannot shape ours, this is the fix, and
            // if it can, this simply keeps the decision in one place.
            //
            // A car is the exception. Its audio service reads the flag literally and
            // sends a full transient loss, so every navigation prompt stopped the
            // stream and started it again (issue #96). Without the flag we keep the
            // focus and the car lowers the music itself.
            .setWillPauseWhenDucked(!isAutomotive)
            .setOnAudioFocusChangeListener { focusChange ->
                when (focusChange) {
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        Log.i(TAG, "Audio focus gained, userIntent=${playback.listenerWants}")
                        holdsFocus = true
                        heldForCallMode = false
                        // A gain inside the check window ends the loss it was
                        // judging; the freeze stays and the gain below lifts it.
                        cancelCallModeCheck()
                        // Phone call still up: do not resume yet (mid-call focus
                        // blip). Keep the output frozen or paused and act on this
                        // gain once the call is over, see [holdFocusGainUntilCallEnds].
                        if (isInActiveCall()) {
                            Log.i(TAG, "Focus gained during active call (mode=${audioManager.mode}); holding it until the call ends")
                            holdFocusGainUntilCallEnds()
                            return@setOnAudioFocusChangeListener
                        }
                        cancelHeldCallGain()
                        handleFocusGain()
                    }
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        Log.i(TAG, "Audio focus lost permanently")
                        holdsFocus = false
                        heldForCallMode = false
                        cancelHeldCallGain()
                        cancelCallModeCheck()
                        duck.clear()
                        playback.stopForGood()
                        // After the pause, which empties the ring, so a solo output
                        // does not fade the frozen audio back in first.
                        freeze.release(OutputFreeze.Reason.INTERRUPTION)
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        holdsFocus = false
                        heldForCallMode = false
                        cancelHeldCallGain()
                        // A wait for the external sink belongs to the gain that opened it.
                        // The resume stays owed, and the next gain decides again.
                        sinkReturnWindow.cancel()
                        // Asked BEFORE the pause below, which is what clears the
                        // intent, and above the call split so the freeze path is
                        // covered too: a loss while nothing plays must not owe a
                        // resume or freeze an idle output.
                        val transientLoss = AudioFocusPolicy.onTransientLoss(
                            listenerWantsPlayback = playback.listenerWants,
                            localStreamActive = sendspinManager.streamActive.value,
                        )
                        if (transientLoss == AudioFocusPolicy.TransientLoss.NOTHING_PLAYING) {
                            Log.i(TAG, "Focus lost while nothing was playing: nothing to pause, no resume owed")
                            duck.clear()
                            return@setOnAudioFocusChangeListener
                        }
                        // No transport check: the stream check above is the gate.
                        // During a dropped connection the transport is down while
                        // the buffer still plays, and a call has to stop that too.
                        val callModeSet = isInActiveCall()
                        when (AudioFocusPolicy.interruptionHold(isGroupedForCallFreeze(), callModeSet)) {
                            AudioFocusPolicy.InterruptionHold.PAUSE -> {
                                // Another app asked us to STOP, not to turn down:
                                // this code arrives from AUDIOFOCUS_GAIN_TRANSIENT,
                                // while a notification or an alarm that only wants
                                // to be heard over us asks for the MAY_DUCK variant
                                // and lands in the branch below. Honour the
                                // difference: pause here, duck there.
                                Log.i(TAG, "Audio focus lost transiently (solo, call=$callModeSet): pausing")
                                pauseForTransientFocusLoss()
                            }
                            AudioFocusPolicy.InterruptionHold.FREEZE -> {
                                Log.i(TAG, "Audio focus lost transiently (grouped, active call): freezing")
                                // The freeze supersedes any duck; see the
                                // AUDIOFOCUS_LOSS branch for why this is tidiness.
                                duck.clear()
                                freeze.freeze(OutputFreeze.Reason.INTERRUPTION)
                            }
                            AudioFocusPolicy.InterruptionHold.FREEZE_AND_CHECK_FOR_CALL -> {
                                Log.i(TAG, "Audio focus lost transiently (grouped): frozen, call check in ${CALL_MODE_SETTLE_MS}ms")
                                duck.clear()
                                freeze.freeze(OutputFreeze.Reason.INTERRUPTION)
                                startCallModeCheck()
                            }
                        }
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        Log.i(TAG, "Audio focus: ducking (pre-duck vol=${sendspinManager.currentVolume})")
                        // A duck replaces a pending call check: the loss it was
                        // judging is over, so its freeze goes too.
                        if (cancelCallModeCheck()) freeze.release(OutputFreeze.Reason.INTERRUPTION)
                        duck.duckUntilInterrupterEnds()
                    }
                }
            }
            .build()
    }

    /**
     * Act on a focus gain once no call is in the way: end the duck, then resume
     * whatever the interruption or a delayed grant left owed.
     */
    private fun handleFocusGain() {
        duck.clear()
        // We paused because another app was about to play. Pausing
        // the MA player cleared the listener's intent, so the gate
        // below would refuse to resume; put the intent back and
        // play, which is what the listener asked for before the
        // interruption.
        val owed = owedResume
        if (owed != null) {
            val resumeId = playback.localPlayerId
            val route = playback.outputRoute()
            when (AudioFocusPolicy.onFocusGain(owed, route, playback.externalSinkConnected())) {
                AudioFocusPolicy.FocusGain.IGNORE -> {
                    // Only a resume whose sink was lost meanwhile is refused here, and it
                    // is never started on the phone speaker.
                    owedResume = null
                    Log.i(TAG, "Focus regained on $route with no external sink connected: staying paused")
                    return
                }
                AudioFocusPolicy.FocusGain.AWAIT_SINK_RETURN -> {
                    Log.i(TAG, "Focus regained while the output reads $route: waiting up to ${SinkReturnWindow.WINDOW_MS}ms for the external sink")
                    sinkReturnWindow.open()
                    return
                }
                AudioFocusPolicy.FocusGain.RESUME -> Unit
            }
            if (resumeId == null) {
                Log.i(TAG, "Focus regained: nothing to resume")
                return
            }
            resumeOwedPlayback(owed, resumeId)
            return
        }
        // If the transient loss FROZE the solo output (buffer
        // preserved), just unfreeze: playback resumes instantly
        // and click-free from the intact buffer, no flush/rebuffer.
        if (freeze.release(OutputFreeze.Reason.INTERRUPTION)) {
            Log.i(TAG, "Focus regained: unfroze output, buffer preserved")
            playback.reconnectAfterInterruption()
            return
        }
        // Resume is gated on the listener's intent, the canonical
        // user-level intent flow. Noisy receiver, BT-to-speaker
        // fallback, and permanent focus loss all clear it, so the
        // route-change focus-shuffle that follows a BT disconnect
        // will not silently hand audio off to the phone speaker.
        if (!playback.listenerWants) {
            Log.i(TAG, "Focus gained but intent is paused, staying paused")
            return
        }
        playback.resumeWanted()
    }

    /** Start the playback [owed] was holding, on the player [resumeId]. */
    private fun resumeOwedPlayback(owed: OwedResume, resumeId: String) {
        owedResume = null
        Log.i(
            TAG,
            when (owed) {
                OwedResume.INTERRUPTION ->
                    "Focus regained: resuming the playback the interruption paused"
                OwedResume.INTERRUPTION_SINK_LOST ->
                    "Focus regained on an external sink: resuming the playback the interruption paused"
                OwedResume.DEFERRED_PLAY ->
                    "Focus granted: starting the play that was waiting for it"
            }
        )
        playback.resumeAfterInterruption(resumeId)
    }

    /**
     * Hold the playback for a call that did not take the audio focus.
     *
     * A call normally arrives as a focus loss, which pauses us before or after the
     * mode changes. If a car only changes the mode, nothing stopped the music. That
     * was seen on the emulator and fits the report in issue #96, where a redial from
     * the car's phone app never paused.
     */
    private fun holdForCallMode() {
        if (!holdsFocus) return
        val transientLoss = AudioFocusPolicy.onTransientLoss(
            listenerWantsPlayback = playback.listenerWants,
            localStreamActive = sendspinManager.streamActive.value,
        )
        if (transientLoss == AudioFocusPolicy.TransientLoss.NOTHING_PLAYING) return
        Log.i(TAG, "Call started without a focus loss (mode=${audioManager.mode}): holding the playback")
        heldForCallMode = true
        if (isGroupedForCallFreeze()) {
            duck.clear()
            freeze.freeze(OutputFreeze.Reason.INTERRUPTION)
        } else {
            pauseForTransientFocusLoss()
        }
    }

    /** End [holdForCallMode]. A focus change during the call has already taken over. */
    private fun releaseCallModeHold() {
        if (!heldForCallMode) return
        heldForCallMode = false
        Log.i(TAG, "Call ended without a focus change: releasing the playback")
        handleFocusGain()
    }

    /**
     * Act on this gain when the call is over, instead of dropping it.
     *
     * Dropping it assumed a second gain follows the end of the call. Telecom does
     * set the mode back to normal before it abandons the focus, so an ordinary call
     * arrives in that order, but a VoIP app sets the mode itself and may hand the
     * focus back first. Then the only gain was thrown away and the music stayed
     * paused, with a resume still owed for a later unrelated gain to replay.
     *
     * Below API 31 there is no listener for the mode, and the next gain stays the
     * only signal, as before.
     */
    private fun holdFocusGainUntilCallEnds() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (heldCallGainListener != null) return
        val listener = AudioManager.OnModeChangedListener { mode ->
            if (isCallMode(mode)) return@OnModeChangedListener
            cancelHeldCallGain()
            if (!holdsFocus) return@OnModeChangedListener
            Log.i(TAG, "Call ended while a focus gain was held: acting on it now")
            handleFocusGain()
        }
        heldCallGainListener = listener
        audioManager.addOnModeChangedListener(mainExecutor, listener)
    }

    /**
     * A call freezes only a phone that is in a group and runs the SYNC engine, whose
     * unfreeze skips forward to the live group position. Membership not observed yet
     * counts as solo, which keeps the pause that solo playback has always used.
     */
    private fun isGroupedForCallFreeze(): Boolean =
        playback.isGrouped && sendspinManager.isSyncEngineActive

    /**
     * Decide whether the grouped loss that froze the output was a call, once the call
     * mode has had [CALL_MODE_SETTLE_MS] to appear. A call keeps the freeze, so the
     * group plays on without the phone; anything else pauses, as a solo loss does.
     */
    private fun startCallModeCheck() {
        callModeCheckJob?.cancel()
        callModeCheckJob = scope.launch(Dispatchers.Main.immediate) {
            delay(CALL_MODE_SETTLE_MS)
            callModeCheckJob = null
            if (isInActiveCall()) {
                Log.i(TAG, "Call mode set (mode=${audioManager.mode}): keeping the grouped freeze")
            } else {
                Log.i(TAG, "No call after ${CALL_MODE_SETTLE_MS}ms: pausing")
                pauseForTransientFocusLoss()
                // After the pause, which empties the ring, as in the permanent loss.
                freeze.release(OutputFreeze.Reason.INTERRUPTION)
            }
        }
    }

    /** @return true if a call check was pending; a newer focus change supersedes it. */
    private fun cancelCallModeCheck(): Boolean {
        val job = callModeCheckJob ?: return false
        job.cancel()
        callModeCheckJob = null
        return true
    }

    /** Stop waiting for the end of a call: a newer focus change supersedes the held gain. */
    private fun cancelHeldCallGain() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val listener = heldCallGainListener as? AudioManager.OnModeChangedListener ?: return
        heldCallGainListener = null
        audioManager.removeOnModeChangedListener(listener)
    }

    /**
     * Pause because another app took audio focus with the "stop" variant, and
     * remember to resume when it hands focus back.
     *
     * The platform distinguishes the two kinds of interruption for us and we used
     * to throw that away. An app that only wants to be heard over the music asks
     * for AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, which reaches us as
     * AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK and still ducks. An app that is about to
     * play its own audio asks for AUDIOFOCUS_GAIN_TRANSIENT, which reaches us
     * here. Ducking that one left two sounds playing at once: measured on a phone
     * with TikTok, the music dropped to a tenth of its level, the duck watch could
     * not see the other app because it plays as plain media rather than as a
     * notification, and ten seconds later the music came back to full volume on
     * top of the video.
     *
     * Pausing the MA player clears the listener's intent, which is the flag the
     * AUDIOFOCUS_GAIN branch reads to decide whether the listener still wants
     * music. [owedResume] carries the answer across that gap.
     *
     * There is deliberately no timer here. An app that takes focus and never
     * returns it leaves the music paused until the listener presses play, which is
     * what every other player on the phone does and is at least visible, unlike
     * the silent half-volume it used to leave behind.
     */
    private fun pauseForTransientFocusLoss() {
        // A duck may already be in place from a MAY_DUCK interruption that this
        // one arrived on top of. Drop it, or the gain stays at a tenth after the
        // resume.
        duck.clear()
        if (owedResume != null) return
        owedResume = OwedResume.INTERRUPTION
        playback.pauseForInterruption()
    }

    /**
     * Request audio focus for ANY output path (BT, speaker, Android Auto, wired).
     * Distinguishes the three platform results instead of collapsing them to
     * "denied":
     *  - GRANTED: we hold focus now.
     *  - DELAYED: accepted but queued (common on Samsung's per-device MultiFocus
     *    stack during a BT route transition). We do NOT hold focus yet, but the
     *    system delivers AUDIOFOCUS_GAIN when it frees up and the listener resumes
     *    then. This is benign, not a real denial.
     *  - FAILED: genuinely refused (another app holds non-yielding focus).
     * Returns true only when focus is held right now; the engine plays regardless
     * (focus is advisory for our own output), the result just drives ducking/resume.
     */
    private fun requestFocus(): FocusRequestResult {
        val request = checkNotNull(focusRequest) { "start() builds the focus request" }
        val result = when (audioManager.requestAudioFocus(request)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                Log.d(TAG, "Audio focus request: granted")
                FocusRequestResult.GRANTED
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                Log.d(TAG, "Audio focus request: delayed (gain will arrive when the path frees up)")
                FocusRequestResult.DELAYED
            }
            else -> {
                Log.d(TAG, "Audio focus request: denied")
                FocusRequestResult.FAILED
            }
        }
        holdsFocus = result == FocusRequestResult.GRANTED
        return result
    }

    /**
     * Ask for audio focus before starting playback, and answer whether to go ahead.
     *
     * Only one of the platform's three answers means "play now", and the code used
     * to act on all three the same way. A DELAYED grant is an accepted request
     * queued behind whatever currently owns the output, which Samsung returns
     * routinely while a Bluetooth route settles; the contract is to wait for the
     * AUDIOFOCUS_GAIN that follows, so the intent is kept and [owedResume]
     * carries the start across. A refusal means something else owns the output and
     * playing anyway would put our audio on top of it.
     */
    private fun requestFocusToPlay(): Boolean = when (requestFocus()) {
        FocusRequestResult.GRANTED -> true
        FocusRequestResult.DELAYED -> {
            Log.i(TAG, "Play deferred: focus grant delayed, starting when the gain arrives")
            owedResume = OwedResume.DEFERRED_PLAY
            false
        }
        FocusRequestResult.FAILED -> {
            Log.w(TAG, "Play refused: audio focus denied")
            playback.abandonIntent()
            false
        }
    }

    // True while a phone call is ringing or active. A transient focus blip
    // mid-call (ringing -> active transition, call-waiting, speakerphone
    // toggle, or the Oboe stream reconnecting) can deliver AUDIOFOCUS_GAIN
    // while the call is still up; resuming then plays music over the call. We
    // gate the focus-driven resume on this and wait for the real post-call GAIN.
    fun isInActiveCall(): Boolean = isCallMode(audioManager.mode)

    private fun abandonFocus() {
        audioManager.abandonAudioFocusRequest(focusRequest ?: return)
        holdsFocus = false
        Log.d(TAG, "Audio focus abandoned")
    }

    private companion object {
        const val TAG = "SendspinCtrl"
        // How long a grouped transient focus loss waits before it decides whether a
        // call caused it. Telecom requests the focus first and sets the call mode
        // a few milliseconds later, so the mode still reads NORMAL inside the focus
        // callback: measured 3 to 7 ms on the S25 on 2026-10-21, for an incoming
        // call, an outgoing call and a Linphone call. The output is frozen silent
        // for the whole window, so a longer wait only delays the pause of a loss
        // that turns out not to be a call.
        const val CALL_MODE_SETTLE_MS = 500L
    }
}
