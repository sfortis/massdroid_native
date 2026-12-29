package net.asksakis.massdroidv2.tv.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.tv.material3.Button
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.launch

/**
 * Voice input for the TV: listens through the TV's speech recogniser with a panel of our own, and
 * gives [onHeard] the words. Returns what starts it.
 *
 * The recogniser's own screen (`ACTION_RECOGNIZE_SPEECH`), which the phone uses, is not used here.
 * On a Shield (Android 11) it opened, recorded nothing and closed after ten seconds without text
 * (2026-12-29), while the remote's microphone worked elsewhere. Asking the recogniser service
 * directly needs the microphone permission, which is requested on the first use.
 */
@Composable
internal fun rememberTvVoiceInput(onHeard: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val currentOnHeard by rememberUpdatedState(onHeard)
    var listening by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) listening = true
        else Toast.makeText(context, "Allow the microphone for MassDroid TV to search by voice", Toast.LENGTH_LONG).show()
    }
    if (listening) {
        VoiceDialog(
            onHeard = { text ->
                listening = false
                currentOnHeard(text)
            },
            onDismiss = { listening = false }
        )
    }
    return {
        when {
            listening -> Unit
            !SpeechRecognizer.isRecognitionAvailable(context) ->
                Toast.makeText(context, "This TV has no voice input", Toast.LENGTH_SHORT).show()
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ->
                listening = true
            else -> permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
}

@Composable
private fun VoiceDialog(onHeard: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val session = remember { VoiceSession(context, onHeard) }
    DisposableEffect(session) {
        session.start()
        onDispose { session.close() }
    }
    // HOME or another app in front: the composition stays, so listening has to be ended here.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        session.close()
        onDismiss()
    }
    val loudness = rememberSmoothLoudness(session)
    TvDialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(16.dp)) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(horizontal = 28.dp, vertical = 24.dp).width(360.dp)
            ) {
                Icon(
                    Icons.Filled.Mic,
                    contentDescription = null,
                    tint = if (session.phase == VoicePhase.LISTENING) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(48.dp).graphicsLayer {
                        val scale = 1f + loudness.value * LEVEL_SCALE
                        scaleX = scale
                        scaleY = scale
                    }
                )
                Spacer(Modifier.height(16.dp))
                Text(session.message(), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                if (session.phase == VoicePhase.FAILED) {
                    Spacer(Modifier.height(16.dp))
                    val again = rememberInitialFocus()
                    Button(
                        onClick = session::start,
                        modifier = Modifier.focusRequester(again).pointerClick(onClick = session::start)
                    ) { Text("Try again") }
                }
            }
        }
    }
}

/**
 * The session's loudness as a value that glides. The recogniser reports it only a few times a
 * second and in jumps, so drawn as it comes the microphone twitches. Read it in the draw phase only.
 */
@Composable
private fun rememberSmoothLoudness(session: VoiceSession): Animatable<Float, AnimationVector1D> {
    val loudness = remember(session) { Animatable(0f) }
    LaunchedEffect(session) {
        snapshotFlow { session.level }.collect { level ->
            // Launched, not awaited: the new animation then takes over the speed of the one it
            // replaces, and the movement does not stop at every report.
            launch { loudness.animateTo(level, spring(stiffness = Spring.StiffnessLow)) }
        }
    }
    return loudness
}

private enum class VoicePhase { STARTING, LISTENING, WORKING, FAILED }

private fun VoiceSession.message(): String = when (phase) {
    VoicePhase.STARTING -> "One moment…"
    VoicePhase.LISTENING -> partial.ifEmpty { "Say an artist, album, track or playlist" }
    VoicePhase.WORKING -> partial.ifEmpty { "One moment…" }
    VoicePhase.FAILED -> error
}

/** One use of the speech recogniser at a time. Everything here runs on the main thread, as the recogniser requires. */
private class VoiceSession(private val context: Context, private val onHeard: (String) -> Unit) : RecognitionListener {
    var phase by mutableStateOf(VoicePhase.STARTING)
        private set
    var partial by mutableStateOf("")
        private set
    var error by mutableStateOf("")
        private set

    /** The last reported loudness, from 0 to 1. */
    var level by mutableFloatStateOf(0f)
        private set

    private var recognizer: SpeechRecognizer? = null

    fun start() {
        close()
        phase = VoicePhase.STARTING
        partial = ""
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).also {
            it.setRecognitionListener(this)
            it.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            )
        }
    }

    fun close() {
        recognizer?.destroy()
        recognizer = null
        level = 0f
    }

    override fun onReadyForSpeech(params: Bundle?) {
        Log.d(TAG, "ready for speech")
        phase = VoicePhase.LISTENING
    }

    override fun onBeginningOfSpeech() {
        Log.d(TAG, "speech began")
    }

    override fun onRmsChanged(rmsdB: Float) {
        level = (rmsdB / LOUD_DB).coerceIn(0f, 1f)
    }

    override fun onEndOfSpeech() {
        level = 0f
        phase = VoicePhase.WORKING
    }

    override fun onPartialResults(partialResults: Bundle?) {
        partialResults.firstText()?.let { partial = it }
    }

    override fun onResults(results: Bundle?) {
        val text = results.firstText() ?: partial.takeIf { it.isNotEmpty() }
        Log.d(TAG, "result: ${text?.length ?: 0} characters")
        if (text == null) fail(NOT_HEARD) else onHeard(text)
    }

    override fun onError(error: Int) {
        Log.w(TAG, "recogniser error $error")
        fail(
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> NOT_HEARD
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
                    "Voice search needs an internet connection"
                SpeechRecognizer.ERROR_AUDIO -> "The microphone could not be opened"
                else -> "Voice search did not start"
            }
        )
    }

    private fun fail(message: String) {
        close()
        error = message
        phase = VoicePhase.FAILED
    }

    override fun onBufferReceived(buffer: ByteArray?) = Unit

    override fun onEvent(eventType: Int, params: Bundle?) = Unit

    private fun Bundle?.firstText(): String? =
        this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    private companion object {
        const val NOT_HEARD = "Nothing was heard"
    }
}

private const val TAG = "TvVoice"

/** How much the microphone grows at full loudness. */
private const val LEVEL_SCALE = 0.35f

/** The recogniser reports speech at up to about this many dB. */
private const val LOUD_DB = 10f
