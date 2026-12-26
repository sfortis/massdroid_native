package net.asksakis.massdroidv2.playback

import android.media.AudioManager
import android.os.Build
import androidx.annotation.RequiresApi
import java.util.concurrent.Executor

/** True while [mode] means that a phone call is ringing or active. */
internal fun isCallMode(mode: Int): Boolean = when (mode) {
    AudioManager.MODE_IN_CALL,
    AudioManager.MODE_IN_COMMUNICATION,
    AudioManager.MODE_RINGTONE -> true
    else -> false
}

/**
 * Reports the start and the end of a phone call from the audio mode.
 *
 * It covers a car that starts a call without taking the audio focus from the
 * music app (issue #96). Below API 31 the platform has no mode listener, so
 * nothing is reported there.
 */
internal class CallModeWatch(
    private val audioManager: AudioManager,
    private val executor: Executor,
    private val onCallStarted: () -> Unit,
    private val onCallEnded: () -> Unit,
) {
    private val edges = CallModeEdges()

    // Typed as Any because the listener class only exists from API 31.
    private var listener: Any? = null

    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || listener != null) return
        edges.reset(audioManager.mode)
        listener = register()
    }

    fun stop() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val registered = listener as? AudioManager.OnModeChangedListener ?: return
        listener = null
        audioManager.removeOnModeChangedListener(registered)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun register(): AudioManager.OnModeChangedListener {
        val registered = AudioManager.OnModeChangedListener { mode ->
            // A change that was already posted can still arrive after stop().
            if (listener == null) return@OnModeChangedListener
            when (edges.onMode(mode)) {
                true -> onCallStarted()
                false -> onCallEnded()
                null -> Unit
            }
        }
        audioManager.addOnModeChangedListener(executor, registered)
        return registered
    }
}

/** Turns audio modes into call starts and ends; ringing and talking are one call. */
internal class CallModeEdges {
    private var inCall = false

    fun reset(mode: Int) {
        inCall = isCallMode(mode)
    }

    /** @return true when a call started, false when it ended, null when neither happened. */
    fun onMode(mode: Int): Boolean? {
        val now = isCallMode(mode)
        if (now == inCall) return null
        inCall = now
        return now
    }
}
