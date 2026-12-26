package net.asksakis.massdroidv2.playback

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.asksakis.massdroidv2.data.sendspin.SendspinManager

/** Lowers the music while another app speaks over it, and gives the volume back afterwards. */
internal class InterruptionDuck(
    private val audioManager: AudioManager,
    private val sendspinManager: SendspinManager,
    private val scope: CoroutineScope,
) {
    // Watches an active duck so the gain is restored when the interrupting sound
    // ends, rather than on a fixed timer. See [duckUntilInterrupterEnds].
    private var watchJob: Job? = null

    /**
     * Duck, and let the gain follow the interrupting sound until the focus comes back.
     *
     * The documented end of a duck is the AUDIOFOCUS_GAIN, which cancels this watch
     * and restores the gain itself. Watching the sound as well is our own addition,
     * because an app that asked to duck us does not always hand the focus back, and
     * then the gain would never return. The platform reports other apps' players
     * through [AudioManager.AudioPlaybackCallback]; without MODIFY_AUDIO_ROUTING the
     * entries are anonymised but keep the usage and the player state, which is all
     * this needs.
     *
     * The gain follows the sound both ways. Ending the watch at the first silence
     * was wrong twice over. A spoken prompt can arrive in parts: in the car on
     * 2026-09-30 a first sound ended, full gain came back, and the text-to-speech
     * voice started 0.49 s later and talked over the music for three and a half
     * seconds. And while the other app still holds the focus, a second prompt sends
     * no new callback, because the platform only reports a change in the kind of
     * loss, so nothing would have lowered the music for it either. So an end is only
     * believed after [DUCK_END_GRACE_MS] of silence, and a sound that starts again
     * before the focus returns ducks the music again.
     *
     * There is no cap while the sound plays. Two timers used to sit here, at ten and
     * sixty seconds, and both restored full volume over a ringing alarm. The only
     * deadline left is for a sound that never appears at all.
     *
     * The watch runs on the main thread, where the focus listener runs, so a cancel
     * from that listener lands before the watch can restore the gain behind it.
     */
    fun duckUntilInterrupterEnds() {
        // Cancel BEFORE ducking: the other order leaves a window in which the
        // previous watch restores full gain right after this duck applied it.
        watchJob?.cancel()
        sendspinManager.duck()
        watchJob = scope.launch(Dispatchers.Main.immediate) {
            // Nothing visible by the deadline means the app took focus and made no
            // sound, which is 13 of 122 observed ducks. Restore, but keep watching
            // in case it speaks later while it still holds the focus.
            val appeared = withTimeoutOrNull(DUCK_INTERRUPTER_WAIT_MS) {
                interrupterActive().first { it }
            }
            if (appeared == null) {
                Log.i(TAG, "Duck: nothing else is playing after ${DUCK_INTERRUPTER_WAIT_MS}ms, restoring gain")
                sendspinManager.restoreVolume()
                interrupterActive().first { it }
                Log.i(TAG, "Duck: the interrupting app started a sound after all, ducking")
                sendspinManager.duck()
            }
            while (true) {
                // Each collection is freshly seeded, so a sound that stopped
                // between two steps is still seen.
                interrupterActive().first { !it }
                val cameBack = withTimeoutOrNull(DUCK_END_GRACE_MS) {
                    interrupterActive().first { it }
                }
                if (cameBack != null) {
                    Log.i(TAG, "Duck: interrupting sound came back within ${DUCK_END_GRACE_MS}ms, staying ducked")
                    continue
                }
                Log.i(TAG, "Duck: interrupting sound ended, restoring gain until the focus returns")
                sendspinManager.restoreVolume()
                interrupterActive().first { it }
                Log.i(TAG, "Duck: interrupting sound started again before the focus returned, ducking")
                sendspinManager.duck()
            }
        }
    }

    /**
     * End any duck in place and stop watching for the interrupting sound.
     *
     * It runs on the focus gain, on a permanent loss, on teardown and when a
     * transient loss escalates to a pause. A play does not end a duck: the music
     * stays quiet under the other app's sound until that sound or the focus ends.
     */
    fun clear() {
        // Only the watcher's own two endings log, so a duck ended from here left
        // no trace at all: sixteen ducks in a field day, three of them accounted
        // for in the log. A duck that stays quiet is a fault we have already had
        // in the car, and it cannot be chased in a log that does not record the
        // release.
        if (watchJob?.isActive == true) {
            Log.i(TAG, "Duck: released before the interrupting sound ended")
        }
        watchJob?.cancel()
        watchJob = null
        sendspinManager.restoreVolume()
    }

    /**
     * Whether any other app is playing something with an [INTERRUPTER_USAGES]
     * usage. Emits the current answer on collection, then again on every playback
     * configuration change.
     */
    private fun interrupterActive(): Flow<Boolean> = callbackFlow {
        fun isActive(configs: List<AudioPlaybackConfiguration>) =
            AudioFocusPolicy.interrupterAudible(
                interrupterUsagePresent = configs.any {
                    it.audioAttributes.usage in INTERRUPTER_USAGES
                },
                mediaPlayerCount = configs.count {
                    it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA
                }
            )

        val callback = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                trySend(isActive(configs))
            }
        }
        audioManager.registerAudioPlaybackCallback(callback, null)
        // Seed with the state at registration time, so a sound that started (or
        // stopped) before we began listening is not waited for forever.
        trySend(isActive(audioManager.activePlaybackConfigurations))
        awaitClose { audioManager.unregisterAudioPlaybackCallback(callback) }
    }.distinctUntilChanged()

    private companion object {
        const val TAG = "SendspinCtrl"
        // How long a duck waits for the other sound to appear before concluding
        // that nothing is playing. Measured on a phone: when something IS playing
        // it shows up in the configuration list at once, so this only ever expires
        // on an app that took focus and made no sound, which is 13 of 122 observed
        // ducks. Restoring then is right, because there is nothing to be quiet
        // under.
        const val DUCK_INTERRUPTER_WAIT_MS = 10_000L
        // How long the other sound must stay silent before a duck believes it has
        // ended. The measured gap inside one spoken prompt was 0.49 s. The focus
        // gain still restores at once, so this only delays the restore for an app
        // that never hands focus back.
        const val DUCK_END_GRACE_MS = 1_500L
        // Usages that mean "another app is deliberately talking over us". Plain
        // media is NOT here and cannot be: our own output carries that usage, so
        // it would match permanently. Another app's media is caught by counting
        // instead, in AudioFocusPolicy.interrupterAudible.
        val INTERRUPTER_USAGES = setOf(
            AudioAttributes.USAGE_ALARM,
            AudioAttributes.USAGE_NOTIFICATION,
            AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
            AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
            AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
            AudioAttributes.USAGE_ASSISTANT,
            AudioAttributes.USAGE_VOICE_COMMUNICATION,
        )
    }
}
