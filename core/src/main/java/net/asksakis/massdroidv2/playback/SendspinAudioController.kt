package net.asksakis.massdroidv2.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.asksakis.massdroidv2.data.sendspin.AcousticCalibrationCoordinator
import net.asksakis.massdroidv2.data.sendspin.OutputRouteKeys
import net.asksakis.massdroidv2.data.sendspin.SendspinClient
import net.asksakis.massdroidv2.data.sendspin.SendspinManager
import net.asksakis.massdroidv2.data.sendspin.isBluetoothSink
import net.asksakis.massdroidv2.data.sendspin.bluetoothSinkIdentity
import net.asksakis.massdroidv2.data.sendspin.routedBluetoothSink
import net.asksakis.massdroidv2.data.sendspin.soleBluetoothSinkName
import net.asksakis.massdroidv2.data.sendspin.SendspinState
import net.asksakis.massdroidv2.data.sendspin.SyncState
import net.asksakis.massdroidv2.data.websocket.AuthenticatedSession
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.repository.LocalPlaybackGate
import net.asksakis.massdroidv2.domain.repository.PlaybackIntentCause
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.playback.AudioFocusPolicy.OwedResume

data class SendspinMetadata(
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val positionMs: Long,
    val art: Bitmap?,
    val artUrl: String?,
    val trackUri: String?
)

class SendspinAudioController(
    private val context: Context,
    private val sendspinManager: SendspinManager,
    private val settingsRepository: SettingsRepository,
    private val playerRepository: PlayerRepository,
    private val wsClient: MaWebSocketClient,
    private val volumeCoordinator: net.asksakis.massdroidv2.data.sendspin.SendspinVolumeCoordinator,
    private val noiseConnector: net.asksakis.massdroidv2.data.sendspin.SendspinNoiseConnector,
    // Name this device registers under as a Sendspin player. Defaults to
    // "MassDroid" (phone); other front-ends (e.g. Android TV) override it so the
    // players are distinguishable in Music Assistant.
    private val clientName: String = "MassDroid",
    // True in the Android Automotive build, where the car itself mixes the apps' sound.
    private val isAutomotive: Boolean = false,
    private val onMetadataChanged: (SendspinMetadata) -> Unit,
    private val onStateChanged: (ready: Boolean, streaming: Boolean, playing: Boolean) -> Unit,
    // A test passes its own dispatcher, so that every timer runs on virtual time.
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    companion object {
        private const val TAG = "SendspinCtrl"
        private const val WAKE_LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L
        private const val GROUP_JOIN_RELOCK_COOLDOWN_MS = 5_000L
        private const val GROUP_SOLO_STARTUP_GRACE_MS = 5_000L
        // BT-connect auto-play waits for the route to actually settle on BT (no
        // route change across the quiet window) rather than a fixed delay, since
        // the A2DP connect handshake flaps speaker<->bt for a few seconds.
        private const val BT_STABILIZE_TIMEOUT_MS = 12_000L
        private const val BT_STABILIZE_QUIET_MS = 1_200L
        private const val BT_STABILIZE_POLL_MS = 250L
        // An external sink that drops to the phone speaker is only believed gone
        // after the route has stayed off every external sink this long. A message
        // notification on Android Auto moves the output to the speaker and back
        // in 2 to 3 s, and the A2DP connect handshake flaps for up to about 5 s;
        // both used to pause the music for good. The output is silenced for the
        // whole window, so nothing reaches the speaker on a real disconnect.
        private const val ROUTE_LOSS_SETTLE_MS = 5_000L
        // How long a reconnect waits for the server to answer the re-asserted
        // pause before refreshing the Sendspin transport anyway. Bounded because
        // an unrefreshed transport is a worse outcome than the short leak the
        // ordering is there to prevent, and because a missing answer means the
        // connection is broken again, in which case the refresh fails too.
        private const val PAUSE_REASSERT_TIMEOUT_MS = 5_000L
        // How long a duck waits for the other sound to appear before concluding
        // that nothing is playing. Measured on a phone: when something IS playing
        // it shows up in the configuration list at once, so this only ever expires
        // on an app that took focus and made no sound, which is 13 of 122 observed
        // ducks. Restoring then is right, because there is nothing to be quiet
        // under.
        private const val DUCK_INTERRUPTER_WAIT_MS = 10_000L
        // How long the other sound must stay silent before a duck believes it has
        // ended. The measured gap inside one spoken prompt was 0.49 s. The focus
        // gain still restores at once, so this only delays the restore for an app
        // that never hands focus back.
        private const val DUCK_END_GRACE_MS = 1_500L
        // How long a grouped transient focus loss waits before it decides whether a
        // call caused it. Telecom requests the focus first and sets the call mode
        // a few milliseconds later, so the mode still reads NORMAL inside the focus
        // callback: measured 3 to 7 ms on the S25 on 2026-10-21, for an incoming
        // call, an outgoing call and a Linphone call. The output is frozen silent
        // for the whole window, so a longer wait only delays the pause of a loss
        // that turns out not to be a call.
        private const val CALL_MODE_SETTLE_MS = 500L
        // Usages that mean "another app is deliberately talking over us". Plain
        // media is NOT here and cannot be: our own output carries that usage, so
        // it would match permanently. Another app's media is caught by counting
        // instead, in AudioFocusPolicy.interrupterAudible.
        private val INTERRUPTER_USAGES = setOf(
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

    private val exceptionHandler = CoroutineExceptionHandler { _, e ->
        Log.e(TAG, "Coroutine exception: ${e.message}")
    }
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher + exceptionHandler)

    // Audio focus
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private lateinit var focusRequest: AudioFocusRequest
    private var hasAudioFocus = false
    // True while a transient focus loss has FROZEN the solo (DIRECT) output
    // (buffer preserved) rather than flushing it. The next focus regain unfreezes
    // and resumes instantly from the intact buffer. Cleared on regain, permanent
    // loss, and stop().
    // Composable output freeze: focus interruptions (phone calls) and transient
    // route losses (BT connect/handshake flap) can both freeze the output. Each
    // owns a reason; the engine stays frozen until the LAST reason clears, so the
    // two never fight (e.g. a call ending mid BT-flap won't unfreeze prematurely).
    private val freezeReasons = mutableSetOf<String>()

    @Synchronized
    private fun freezeOutput(reason: String) {
        val wasEmpty = freezeReasons.isEmpty()
        if (freezeReasons.add(reason) && wasEmpty) {
            sendspinManager.freezeOutput()
        }
    }

    /** @return true if [reason] was actually holding a freeze. */
    @Synchronized
    private fun unfreezeOutput(reason: String): Boolean {
        if (!freezeReasons.remove(reason)) return false
        if (freezeReasons.isEmpty()) sendspinManager.unfreezeOutput()
        return true
    }

    @Synchronized
    private fun clearAllFreezes() {
        if (freezeReasons.isNotEmpty()) {
            freezeReasons.clear()
            sendspinManager.unfreezeOutput()
        }
    }

    // Noisy audio receiver: fires just before audio would re-route to the phone
    // speaker (BT/headset leaving). On a real disconnect we must not leak audio to
    // the speaker; on a transient flap (an Android Auto notification, the car's
    // A2DP link settling) the route returns within seconds. Both funnel through
    // [holdForRouteLoss], which silences at once and pauses only on durable loss.
    private var noisyReceiverRegistered = false
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (sendspinPlayerId == null) return
                Log.i(TAG, "Audio becoming noisy")
                volumeCoordinator.onOutputRouteChanging()
                // Poke the unified car-route evaluation. If this is a real disconnect the
                // coordinator's settle timer will confirm (Oboe no longer routed to the car) and
                // restore the pre-car volume; a connect-handshake flap re-binds within the window
                // and the settle re-check aborts the exit. No connect/lost distinction here.
                volumeCoordinator.onRouteChanged()
                ++routeChangeGeneration  // supersede any in-flight relock
                holdForRouteLoss("becoming noisy")
            }
        }
    }

    // Audio route detection: uses the live stream's routed device as canonical source.
    @Volatile private var currentRoute = OutputRoute.UNKNOWN
    @Volatile private var currentBtRouteKey = ""
    // The routed Bluetooth sink's identity (MAC, else name), kept with currentBtRouteKey so a
    // route loss still knows which device it lost after the device is gone.
    @Volatile private var currentBtSinkIdentity: String? = null

    /**
     * The Bluetooth device whose loss paused playback the listener wanted, which a reconnect of
     * that same device may resume. Holds the device, not a flag, so a different device never
     * starts the music. Written from the main thread (the route-loss hold) and from collectors
     * on the IO scope, so it is volatile; every write except the route loss clears it, which
     * makes a lost race end with no ticket, the safe outcome. Cleared by any play or pause, by
     * choosing another player and by stop(), so a deliberate pause followed hours later by
     * headphones stays paused.
     */
    @Volatile private var resumeTicket: String? = null

    // Counts the pauses the listener made (Now Playing, a notification, a head unit). The
    // route-loss hold compares it at its deadline, because a pause made while the transport is
    // not ready returns before it clears _userIntent, and must still leave no resume ticket.
    @Volatile private var listenerPauseGeneration = 0L

    // What MA last reported for this phone's player, for the resume after an MA reconnect; see
    // AutoResumePolicy.recordServerReport. A StateFlow so the collector and the reconnect update
    // it atomically.
    private val serverPlaybackRecord = MutableStateFlow(ServerPlaybackRecord())
    @Volatile private var routeChangeGeneration = 0L
    private val audioDeviceCallback = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out android.media.AudioDeviceInfo>) = checkRouteChange()
        override fun onAudioDevicesRemoved(removedDevices: Array<out android.media.AudioDeviceInfo>) = checkRouteChange()
    }

    private fun classifyDeviceType(type: Int): OutputRoute = when {
        isBluetoothSink(type) -> OutputRoute.BT
        type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET -> OutputRoute.WIRED
        type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE -> OutputRoute.USB
        else -> OutputRoute.SPEAKER
    }

    private fun resolveOutputRoute(): OutputRoute {
        // Primary: ask the actual stream where it's routing (canonical truth)
        sendspinManager.getRoutedDeviceType()?.let { return classifyDeviceType(it) }
        // Fallback: heuristic from connected devices
        @Suppress("DEPRECATION")
        if (audioManager.isBluetoothA2dpOn) return OutputRoute.BT
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return when {
            devices.any { it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET } -> OutputRoute.WIRED
            devices.any { it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE } -> OutputRoute.USB
            else -> OutputRoute.SPEAKER
        }
    }

    // The routed name is null while the output stream is closed or settling; a
    // single connected sink is then unambiguous (see soleBluetoothSinkName).
    private fun resolveBtRouteKey(): String =
        "bt:${sendspinManager.getRoutedDeviceProductName() ?: audioManager.soleBluetoothSinkName() ?: "unknown"}"

    private fun resolveBtSinkIdentity(): String? {
        val identity = audioManager.routedBluetoothSink(sendspinManager.getRoutedDeviceId())
            ?.let(::bluetoothSinkIdentity)
        Log.d(TAG, "BT sink identity: ${identityForm(identity)}")
        return identity
    }

    /**
     * How a device identity was formed (mac, bt for the name, or none), for the log. The identity
     * itself is never logged: app.log keeps it and users attach that file to public issues, and a
     * MAC address or a device name says more about them than the log needs.
     */
    private fun identityForm(identity: String?): String = identity?.substringBefore(':') ?: "none"

    /** The key a route's calibration and fine-tune are stored under; null when the route is unknown. */
    private fun routeKeyFor(route: OutputRoute): String? = when (route) {
        OutputRoute.SPEAKER -> OutputRouteKeys.SPEAKER
        OutputRoute.BT -> resolveBtRouteKey()
        OutputRoute.WIRED -> OutputRouteKeys.WIRED
        OutputRoute.USB -> OutputRouteKeys.USB
        OutputRoute.UNKNOWN -> null
    }

    private fun checkRouteChange() {
        val newRoute = resolveOutputRoute()
        if (newRoute != currentRoute) {
            val oldRoute = currentRoute
            currentRoute = newRoute
            // Tell the volume coordinator a route transition is underway so it stops
            // mirroring STREAM_MUSIC to MA during the bt->speaker->bt connect flap
            // (Android serves a different per-route STREAM_MUSIC level each flap).
            volumeCoordinator.onOutputRouteChanging()
            val gen = ++routeChangeGeneration
            Log.i(TAG, "Audio route changed: $oldRoute -> $newRoute (gen=$gen)")
            when {
                // Lost an external sink to the phone speaker: silence now, pause only
                // if it stays lost (see [holdForRouteLoss]).
                oldRoute.isExternal && newRoute == OutputRoute.SPEAKER ->
                    holdForRouteLoss("route $oldRoute->$newRoute")
                // (Re)gained an external route: end a pending route-loss hold, then
                // relock for the new route. Resume on a BT reconnect after a real
                // loss is handled by autoPlayOnBtConnect (A2DP device-added).
                else -> {
                    if (newRoute.isExternal) releaseRouteLossHold("route returned to $newRoute")
                    relockForRoute(oldRoute, newRoute, gen)
                }
            }
        } else if (newRoute == OutputRoute.BT) {
            // Same route type but maybe a different BT device (bt:A -> bt:B).
            val routeKey = resolveBtRouteKey()
            if (routeKey != currentBtRouteKey) {
                volumeCoordinator.onOutputRouteChanging()
                val gen = ++routeChangeGeneration
                Log.d(TAG, "BT device change: $currentBtRouteKey -> $routeKey (gen=$gen)")
                scope.launch {
                    if (gen != routeChangeGeneration) return@launch
                    val correctionUs = resolveAcousticCorrectionForRoute(newRoute)
                    if (gen != routeChangeGeneration) return@launch
                    sendspinManager.setRouteAcousticExtraUs(correctionUs)
                    applySyncDelayForRoute(newRoute)
                    if (gen != routeChangeGeneration) return@launch
                    sendspinManager.onOutputRouteChanged("bt:device-switch")
                    currentBtRouteKey = routeKey  // commit only after successful apply
                    currentBtSinkIdentity = resolveBtSinkIdentity()
                    volumeCoordinator.onRouteChanged()
                }
            }
        }
        // A focus gain that read the speaker while the car was still connected is waiting for
        // this, see [sinkReturnWindow]. Checked on every call, because the route may have
        // reached the external sink in an earlier call that the gain's reading lagged behind.
        if (newRoute.isExternal) sinkReturnWindow.onSinkReturned()
    }

    /**
     * Whether any Bluetooth, wired or USB output is connected, whatever the stream is bound to.
     * Read from the device list only: a device is listed only while it is connected, and
     * isBluetoothA2dpOn may stay set after the car has gone.
     */
    private fun externalSinkConnected(): Boolean =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { classifyDeviceType(it.type).isExternal }

    /** Apply the per-route acoustic correction and relock the engine (gen-guarded). */
    private fun relockForRoute(oldRoute: OutputRoute, newRoute: OutputRoute, gen: Long) {
        scope.launch {
            if (gen != routeChangeGeneration) return@launch  // superseded
            val correctionUs = resolveAcousticCorrectionForRoute(newRoute)
            if (gen != routeChangeGeneration) return@launch  // superseded during resolve
            sendspinManager.setRouteAcousticExtraUs(correctionUs)
            applySyncDelayForRoute(newRoute)
            if (gen != routeChangeGeneration) return@launch  // superseded during apply
            sendspinManager.onOutputRouteChanged("$oldRoute->$newRoute")
            currentBtRouteKey = if (newRoute == OutputRoute.BT) resolveBtRouteKey() else ""
            currentBtSinkIdentity = if (newRoute == OutputRoute.BT) resolveBtSinkIdentity() else null
            if (newRoute == OutputRoute.BT) volumeCoordinator.onRouteChanged()
        }
    }

    // ===== External-sink loss: silence at once, pause only on durable loss =====
    //
    // When an external sink (BT/wired/USB) drops to the phone speaker the output
    // is muted and frozen immediately, so nothing leaks to the speaker, and the
    // pause is committed only if the route is still off every external sink after
    // ROUTE_LOSS_SETTLE_MS. An active sink does flap mid-playback: on Android Auto
    // every message notification moved the output to the speaker and back within
    // 2 to 3 s (issue #68), and the old immediate pause left the music stopped
    // until the listener pressed play. If a real loss later reconnects,
    // autoPlayOnBtConnect (driven by the A2DP device-added callback) resumes.

    // The pending confirmation of a route loss, and the mute that was in force
    // before the hold silenced the output. Main thread only (device callbacks, the
    // noisy receiver and the engine's routing callback all run there).
    private var routeLossConfirmJob: Job? = null
    private var mutedBeforeRouteLossHold = false

    private fun holdForRouteLoss(source: String) {
        if (sendspinPlayerId == null) return
        if (routeLossConfirmJob?.isActive == true) return
        // The device being lost, remembered only when the listener wanted playback: its return
        // may resume what it interrupted. Read now, while the identity still names it.
        val lostSink = currentBtSinkIdentity.takeIf { _userIntent.value }
        val pausesAtHold = listenerPauseGeneration
        mutedBeforeRouteLossHold = sendspinManager.isMuted
        sendspinManager.setMuted(true)
        freezeOutput("route")
        Log.i(TAG, "External sink lost ($source): output silenced, pausing if it is still gone in ${ROUTE_LOSS_SETTLE_MS}ms")
        routeLossConfirmJob = scope.launch(Dispatchers.Main.immediate) {
            delay(ROUTE_LOSS_SETTLE_MS)
            routeLossConfirmJob = null
            if (resolveOutputRoute().isExternal) {
                restoreAfterRouteLossHold()
                Log.i(TAG, "External sink back by the deadline: no pause")
                // No device callback reported the return, so currentRoute still
                // reads SPEAKER; this runs the relock for the route we are on.
                checkRouteChange()
            } else if (
                AudioFocusPolicy.onSinkLossConfirmed(owedResume) ==
                AudioFocusPolicy.SinkLoss.KEEP_INTERRUPTION_RESUME
            ) {
                // An interruption already paused playback, so there is nothing to stop. Its
                // resume stays owed, and the focus gain decides from the route (#68).
                owedResume = OwedResume.INTERRUPTION_SINK_LOST
                Log.i(TAG, "External sink still gone after ${ROUTE_LOSS_SETTLE_MS}ms during an interruption: the focus gain decides")
                applyRouteTiming(OutputRoute.SPEAKER)
                restoreAfterRouteLossHold()
                volumeCoordinator.onRouteChanged()
            } else {
                Log.i(TAG, "External sink still gone after ${ROUTE_LOSS_SETTLE_MS}ms: pausing")
                // Read before pauseForRouteLoss drops the intent. A pause the listener made
                // during the hold must not leave a ticket: it cleared the intent, or, when the
                // transport was not ready, it only moved the pause generation on.
                pauseForRouteLoss(
                    AutoResumePolicy.ticketAfterRouteLoss(
                        lostSink = lostSink,
                        intentAtDeadline = _userIntent.value,
                        pausesAtHold = pausesAtHold,
                        pausesAtDeadline = listenerPauseGeneration,
                    )
                )
                applyRouteTiming(OutputRoute.SPEAKER)
                // pauseForRouteLoss returns early without a player id, which would
                // leave this hold's freeze in place; releasing it is a no-op otherwise.
                unfreezeOutput("route")
                sendspinManager.setMuted(mutedBeforeRouteLossHold)
            }
        }
    }

    /** The route came back to an external sink while a loss was being confirmed. */
    private fun releaseRouteLossHold(reason: String) {
        val job = routeLossConfirmJob ?: return
        job.cancel()
        routeLossConfirmJob = null
        restoreAfterRouteLossHold()
        Log.i(TAG, "External sink loss not confirmed ($reason): playing on")
    }

    private fun restoreAfterRouteLossHold() {
        unfreezeOutput("route")
        sendspinManager.setMuted(mutedBeforeRouteLossHold)
    }
    /**
     * Drop the listener's intent to play, and with it any start owed to the next
     * audio-focus gain.
     *
     * Every stop except [pauseForTransientFocusLoss] is a decision to stay
     * stopped, so it has to clear [owedResume] as well. Clearing only
     * `_userIntent` is not enough, because the focus-gain branch deliberately
     * overrides the intent gate when a start is owed: a headphone pulled out
     * during a transient interruption, or a pause pressed while it lasted, would
     * otherwise be undone the moment the interrupting app handed focus back,
     * possibly onto the phone speaker.
     *
     * The one caller that must NOT use this is the playback-intent collector.
     * Every pause funnels through it, including the focus pause itself, so
     * clearing the owed start there would cancel it immediately.
     */
    private fun abandonPlaybackIntent() {
        _userIntent.value = false
        resumeTicket = null
        cancelOwedResume()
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
    private fun cancelOwedResume() {
        sinkReturnWindow.cancel()
        val owed = owedResume ?: return
        owedResume = null
        if (owed == OwedResume.DEFERRED_PLAY) {
            Log.i(TAG, "Delayed play cancelled: withdrawing the queued focus request")
            abandonAudioFocus()
        }
    }

    private fun pauseForRouteLoss(lostSink: String?) {
        val id = sendspinPlayerId ?: return
        // Silence locally first (mute + freeze) so the brief window before the
        // pause lands cannot leak audio to the phone speaker. pauseAudio() stops
        // the native output immediately, so it is safe to clear the freeze/mute
        // right after, leaving a clean paused stream.
        sendspinManager.setMuted(true)
        freezeOutput("route")
        Log.i(TAG, "External sink lost -> clean pause (resume ticket: ${identityForm(lostSink)})")
        abandonPlaybackIntent()
        resumeTicket = lostSink
        sendspinManager.pauseAudio()
        unfreezeOutput("route")
        sendspinManager.setMuted(false)
        // Debounced release of any car-audio selection lock (a flap reconnect
        // cancels it, so transport stays on the phone through the gap).
        volumeCoordinator.onRouteChanged()
        scope.launch { playerRepository.pause(id) }
    }

    /**
     * The route's measured output latency beyond getTimestamp (the output
     * calibration, see AcousticCalibrationCoordinator), or null when the route
     * has not been calibrated. Wired and USB outputs are never calibrated.
     */
    private suspend fun resolveAcousticCorrectionForRoute(route: OutputRoute): Long? {
        val calibrations = settingsRepository.acousticRouteCalibrations.first()
        val routeKey = when (route) {
            OutputRoute.SPEAKER -> AcousticCalibrationCoordinator.SPEAKER_ROUTE_KEY
            OutputRoute.BT -> resolveBtRouteKey()
            OutputRoute.WIRED, OutputRoute.USB, OutputRoute.UNKNOWN -> return null
        }
        val correctionUs = calibrations[routeKey]?.correctionUs
        Log.d(TAG, "Output calibration for $routeKey: ${correctionUs?.div(1000)?.let { "${it}ms" } ?: "not calibrated"}")
        return correctionUs
    }

    /** Gives the engine the sync delay for [route]: the output's fine-tune, 0 when it has none. */
    private suspend fun applySyncDelayForRoute(route: OutputRoute) {
        val routeKey = routeKeyFor(route)
        val fineTuneMs = routeKey?.let { settingsRepository.outputFineTuneMs.first()[it] } ?: 0
        Log.d(TAG, "Sync delay for ${routeKey ?: route}: fine-tune ${fineTuneMs}ms")
        sendspinManager.setSyncDelayMs(fineTuneMs)
    }

    /**
     * Applies [route]'s calibration and sync delay without a relock. A
     * confirmed route loss pauses on the speaker and no route change follows,
     * so without this the lost output's values would stay applied to the next
     * play on the speaker.
     */
    private fun applyRouteTiming(route: OutputRoute) {
        val gen = routeChangeGeneration
        scope.launch {
            val correctionUs = resolveAcousticCorrectionForRoute(route)
            if (gen != routeChangeGeneration) return@launch  // a route change applies its own
            sendspinManager.setRouteAcousticExtraUs(correctionUs)
            applySyncDelayForRoute(route)
        }
    }

    // In-flight reconnect reconciliation, kept so a later reconnect supersedes it.
    private var reconnectReassertJob: Job? = null

    // Watches an active duck so the gain is restored when the interrupting sound
    // ends, rather than on a fixed timer. See [duckUntilInterrupterEnds].
    private var duckWatchJob: Job? = null

    // Set while a start is owed to the next AUDIOFOCUS_GAIN: either another app
    // asked us to stop and we paused, or our own focus request came back DELAYED
    // and we have not started yet. Needed because both states leave `_userIntent`
    // unable to answer on its own. Every other stop clears it through
    // [abandonPlaybackIntent], or the gain would restart playback that the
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
        sinkIsBack = { externalSinkConnected() && resolveOutputRoute().isExternal },
        onResume = {
            val owed = owedResume
            val id = sendspinPlayerId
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

    /**
     * A start is under way, so nothing is owed to a later focus gain, and a wait for the
     * external sink closes with it.
     */
    private fun forgetOwedResume() {
        sinkReturnWindow.cancel()
        owedResume = null
    }

    // The play or pause sent from here that the server has not answered yet. While a pause
    // is pending, a server report of PLAYING is older than that pause and must not be read
    // as someone pressing play elsewhere. Local commands write it before the server
    // answers, so this needs only latency, not reordering. See [PendingTransportPolicy].
    private val pendingTransport = MutableStateFlow<PendingTransport>(PendingTransport.None)

    // This phone's player while a pause made here may not have reached the server, or
    // null. Marked when a pause is made during a dropped connection, sent again when MA
    // reconnects, and cleared by a local play or by the server reporting the player as no
    // longer playing. See [AudioFocusPolicy.pauseOwedToServer].
    @Volatile
    private var pauseOwedToServer: String? = null

    // Moves on every clear of [pauseOwedToServer] and on stop(), so a pause command that
    // fails after a play has cleared the debt does not mark it again.
    @Volatile
    private var pauseOwedGeneration = 0L

    // The MA connection was up and is down now. Sendspin can rejoin before MA does, and a
    // stream it brings while the listener here has paused is held until MA is back; see
    // AudioFocusPolicy.StreamStart.HOLD_UNTIL_MA_RETURNS.
    @Volatile
    private var maDownAfterDrop = false

    // Locks
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    // ===== Playback intent / state =====
    //
    // `_userIntent` is the SINGLE source of truth for "does the user want
    // Sendspin to be playing right now". It is mutated only by explicit user-
    // level actions: the local play/pause handlers, the playbackIntent flow
    // from the repository (UI-driven), the noisy receiver (BT unplug), the
    // BT-to-speaker fallback, permanent audio focus loss, and stop(). Reactive
    // signals from the Sendspin server/transport never touch it.
    //
    // `_currentIsPlaying` is DERIVED in start() via combine() over userIntent,
    // selected player, transport state, sync state, and server metadata. It
    // reflects "is the user wanting to play AND is the system actually
    // delivering audio right now". This is what we report to the MediaSession
    // and what handlePlayPause toggles against.
    //
    // Auto-resume on MA reconnect still checks userIntent + sendspinSelected
    // explicitly, because user intent survives a player-selection switch (you
    // can be enjoying Sendspin and open the JBL screen to control it) but
    // auto-resume must NOT fire on a player the user is no longer using.
    private val _userIntent = MutableStateFlow(false)
    private val _currentIsPlaying = MutableStateFlow(false)
    private val currentIsPlaying: Boolean get() = _currentIsPlaying.value

    // State
    private var currentArt: Bitmap? = null
    private var currentArtUrl: String? = null
    @Volatile var isStreaming = false; private set
    @Volatile var isReady = false; private set
    @Volatile private var transportState = SendspinState.DISCONNECTED
    @Volatile private var localSyncState = SyncState.IDLE
    private var currentTrackUri: String? = null
    private var currentTitle = ""
    private var currentArtist = ""
    private var currentAlbum = ""
    private var currentDurationMs = 0L
    private var currentPositionMs = 0L
    var sendspinPlayerId: String? = null; private set

    // The player id this start planned (planStart), null until then. The group checks wait for it
    // rather than read the stored id: on the first Noise start the stored id is still the legacy
    // one, whose player MA keeps listing for minutes, and its groups are not ours.
    private val plannedPlayerId = MutableStateFlow<String?>(null)
    private val collectorJobs = mutableListOf<Job>()
    private var autoRecoveryJob: Job? = null
    private var reconnectJob: Deferred<Boolean>? = null
    private var lastObservedInGroup: Boolean? = null
    private var groupObserverStartedAtMs = 0L
    private var lastGroupJoinRelockAtMs = 0L
    private var groupJoinRelockJob: Job? = null
    // Whether this phone led the group it was last seen in; only then does it keep
    // playing its own queue when the group breaks up.
    private var ledLastGroup = false
    // One-shot timer that commits the deferred initial solo verdict. The players
    // flow is distinctUntilChanged, so once it has emitted "solo" it will NOT
    // re-emit when streaming starts — without this the deferred verdict would
    // never commit and a solo phone would stay in SYNC (correcting + audible
    // resampling warble) forever instead of downgrading to DIRECT.
    private var deferredSoloJob: Job? = null

    /** Use MA player timeline as source of truth (matches seek command target). */
    private fun serverPositionMs(rawPositionMs: Long): Long {
        return rawPositionMs.coerceAtLeast(0L)
    }

    /**
     * Commit the deferred initial solo verdict after the startup grace. The
     * players flow is distinctUntilChanged and won't re-emit when streaming
     * starts, so the deferral (which keeps the SYNC default while group
     * membership is still unconfirmed) would otherwise never resolve and a solo
     * phone would stay in SYNC forever. If no group was observed by the time the
     * grace elapses, commit solo so the engine downgrades to DIRECT.
     */
    private fun scheduleDeferredSoloCommit() {
        if (deferredSoloJob?.isActive == true) return
        deferredSoloJob = scope.launch {
            delay(GROUP_SOLO_STARTUP_GRACE_MS)
            if (lastObservedInGroup == null) {
                Log.d(TAG, "Group check: solo grace elapsed, committing DIRECT (inGroup=false)")
                lastObservedInGroup = false
                sendspinManager.setInSyncGroup(false)
            }
        }
    }

    private fun requestGroupRelock(player: net.asksakis.massdroidv2.domain.model.Player, reason: String) {
        if (!isStreaming || player.state != PlaybackState.PLAYING) return

        val now = System.currentTimeMillis()
        if (now - lastGroupJoinRelockAtMs < GROUP_JOIN_RELOCK_COOLDOWN_MS) return
        lastGroupJoinRelockAtMs = now

        val immediatePosition = relockSeekPosition(player)
        groupJoinRelockJob?.cancel()
        groupJoinRelockJob = scope.launch {
            // At a track change MA's queue position can sit past the end of the old track,
            // and a seek there stalled MA. Wait for a position inside the track instead,
            // which usually comes with the queue's move to the next one.
            val positionSec = immediatePosition ?: run {
                Log.d(TAG, "Group $reason relock: no position inside the track yet, waiting")
                withTimeoutOrNull(GroupJoinRelockPolicy.VALID_POSITION_WAIT_MS) {
                    combine(playerRepository.players, playerRepository.elapsedTime) { players, _ ->
                        players.firstOrNull { it.playerId == player.playerId }
                    }
                        .mapNotNull { latest -> latest?.let(::relockSeekPosition) }
                        .first()
                }
            }
            if (positionSec == null) {
                Log.w(TAG, "Group $reason relock skipped: no position inside the track within ${GroupJoinRelockPolicy.VALID_POSITION_WAIT_MS}ms")
                return@launch
            }
            if (!isStreaming) return@launch
            val targetPlayerId = player.activeGroup ?: player.playerId
            Log.d(TAG, "Group $reason relock: seek($targetPlayerId, ${"%.3f".format(positionSec)}s) streaming=$isStreaming")
            if (targetPlayerId != player.playerId) {
                sendspinManager.expectDiscontinuity("group-$reason")
            }
            playerRepository.seek(targetPlayerId, positionSec)
        }
    }

    /** The relock position from the freshest source, or null when it falls outside the track. */
    private fun relockSeekPosition(player: net.asksakis.massdroidv2.domain.model.Player): Double? {
        val media = player.currentMedia
        // The queue ticker moves with time. The other two are snapshots from the last
        // position event, so a join some time after it sent the group back by that long
        // (2026-10-22: a seek to 514 s on a join at 531 s).
        val tickerSec = playerRepository.elapsedTime.value
            .takeIf { playerRepository.selectedPlayer.value?.playerId == player.playerId && it > 0.0 }
        val positionSec = when {
            tickerSec != null -> tickerSec
            currentPositionMs > 0L -> currentPositionMs / 1000.0
            media != null -> media.elapsedTime
            else -> playerRepository.elapsedTime.value
        }
        val durationSec = if (currentDurationMs > 0L) currentDurationMs / 1000.0 else media?.duration ?: 0.0
        return GroupJoinRelockPolicy.seekPosition(positionSec, durationSec)
    }

    fun start() {
        currentRoute = resolveOutputRoute()
        applyRouteTiming(currentRoute)
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
        // Audio focus has to be settled before a play command reaches the server:
        // once the server opens a stream the output starts feeding it, and the
        // playback-intent collector runs too late to take it back.
        playerRepository.registerLocalPlaybackGate(object : LocalPlaybackGate {
            override fun allowsPlay(playerId: String): Boolean =
                playerId != sendspinPlayerId || hasAudioFocus || requestFocusToPlay()

            // The MA reconnect sends an owed pause, so the repository's own retry of it
            // would reach MA a second time.
            override fun ownsPause(playerId: String): Boolean = pauseOwedToServer == playerId
        })
        // And keep it a constraint afterwards: the server can open a stream we
        // never asked for (play_media, a queue that rolls on), and every new
        // stream would otherwise un-pause the output on its own.
        // Read synchronously when the engine configures a stream, so a stream that has to stay
        // silent never plays before settleFocusForStreamStart decides.
        sendspinManager.setOutputAllowed {
            hasAudioFocus && pauseOwedToServer == null && !listenerPausedWithMaDown()
        }
        // Note: volumeCoordinator is started once by SendspinCoordinator with
        // its longer-lived scope; this controller's per-start lifecycle would
        // re-arm it across restarts and lose the syncEnabled observer.
        if (collectorJobs.isNotEmpty()) {
            Log.d(TAG, "start() ignored: already running")
            return
        }
        groupObserverStartedAtMs = System.currentTimeMillis()
        deferredSoloJob?.cancel()
        lastObservedInGroup = null

        // AudioTrack routing change listener (canonical route detection from actual track)
        sendspinManager.setOnRoutingChangedCallback { checkRouteChange() }

        setupAudioFocus()
        callModeWatch?.start()
        registerNoisyReceiver()

        // Persist callback for clock offset measurements
        sendspinManager.onClockOffsetPersist = { serverMinusWallUs ->
            scope.launch { settingsRepository.setSendspinClockOffsetUs(serverMinusWallUs) }
        }
        // Eager group check so the engine starts in the correct mode. It waits for the planned id,
        // so a first Noise start does not judge by the legacy player's groups, and runs while the
        // connection comes up, before any stream starts.
        collectorJobs += scope.launch {
            val ssId = plannedPlayerId.filterNotNull().first()
            // Wait for player data (up to 5s) if empty on cold start
            val allPlayers = playerRepository.players.value.ifEmpty {
                kotlinx.coroutines.withTimeoutOrNull(5000) {
                    playerRepository.players.first { it.isNotEmpty() }
                } ?: emptyList()
            }
            val self = allPlayers.find { it.playerId == ssId }
            val selfInGroup = self?.groupChilds?.any { it != ssId } == true
            val childOfOther = allPlayers.any { it.playerId != ssId && ssId in it.groupChilds }
            if (selfInGroup || childOfOther) {
                lastObservedInGroup = true
                sendspinManager.setInSyncGroup(true)
                Log.d(TAG, "Eager group check: inGroup=true before connect")
            } else if (self != null) {
                // Our own player IS in the list -> player data is loaded and
                // reliable, and no group references it: genuinely solo. Commit
                // DIRECT now so playback does not start with a few seconds of
                // needless SYNC correction (Measuring + resampling warble)
                // before the collector downgrades. (self==null = data not yet
                // loaded -> NOT authoritative, keep SYNC default below.)
                lastObservedInGroup = false
                sendspinManager.setInSyncGroup(false)
                Log.d(TAG, "Eager group check: solo confirmed (self present, no group) -> DIRECT before connect")
            } else {
                // No reliable player data yet: keep default SYNC (safe). The
                // continuous collector + deferred-solo timer refine it.
                Log.d(TAG, "Eager group check: no player data, keeping SYNC default (collector will refine)")
            }
            ensureSendspinConnected()
        }
        scope.launch {
            val persistedOffset = settingsRepository.sendspinClockOffsetUs.first()
            sendspinManager.seedClockOffset(persistedOffset)
        }

        // Pairing with the Sendspin server and the one-time move of the old
        // player's settings, on Noise connections (MA 2.10.0+).
        collectorJobs += scope.launch { noiseConnector.superviseLink() }

        // A calibration stored or reset in the settings applies at once to the
        // route it belongs to; the calibration coordinator only stores.
        collectorJobs += scope.launch {
            settingsRepository.acousticRouteCalibrations.distinctUntilChanged().drop(1).collect {
                sendspinManager.setRouteAcousticExtraUs(resolveAcousticCorrectionForRoute(currentRoute))
            }
        }

        // A fine-tune changed: re-apply for the route we are on. Route changes
        // apply it themselves (relockForRoute).
        collectorJobs += scope.launch {
            settingsRepository.outputFineTuneMs.distinctUntilChanged().collect {
                applySyncDelayForRoute(currentRoute)
            }
        }

        collectorJobs += scope.launch {
            settingsRepository.sendspinCompressorLevel.collect { level ->
                sendspinManager.setCompressorLevel(level)
            }
        }

        collectorJobs += scope.launch {
            settingsRepository.sendspinDither.collect { enabled ->
                sendspinManager.setDither(enabled)
            }
        }

        // Collector 1: Observe connection state. Updates `isStreaming` /
        // `isReady` via `recomputeAvailability()`, manages wake/wifi locks
        // and audio-focus acquisition on the streaming edge, and asks the
        // audio engine to flush on ERROR. It does NOT touch playback
        // intent or `_currentIsPlaying` — the derived flow does that.
        collectorJobs += scope.launch {
            sendspinManager.connectionState.collect { state ->
                val wasStreaming = transportState == SendspinState.STREAMING
                val wasError = transportState == SendspinState.ERROR
                val wasUp = transportState == SendspinState.SYNCING || transportState == SendspinState.STREAMING
                transportState = state
                recomputeAvailability()
                Log.d(TAG, "Sendspin state: $state, isStreaming=$isStreaming, isReady=$isReady, sync=$localSyncState")

                // Audio focus still tracks the STREAMING transport edge. The wake
                // + Wi-Fi locks are NOT acquired here anymore: they follow the
                // manager's audioResourcesActive flow (collector below), so they
                // release once the phone stops being an actual output even though
                // the client stays connected (STREAMING) as an available player.
                // Audio focus is NOT settled here any more; it follows every
                // protocol stream/start instead. See the streamActive collector.
                if (!wasStreaming && transportState == SendspinState.STREAMING) {
                    Log.d(TAG, "Transport reached STREAMING")
                }
                if (wasStreaming && transportState != SendspinState.STREAMING) {
                    Log.d(TAG, "Sendspin dropped while streaming")
                }

                // ERROR transitions: flush the audio engine so the next ready
                // state starts from a clean baseline. The transport itself
                // recovers via SendspinClient's internal backoff (single
                // reconnect path); we do NOT schedule a controller-side
                // restart here — that was the source of issue #43's "trying
                // to enable" loop where the controller's 2s recovery raced
                // with the client's own scheduler.
                if (state == SendspinState.ERROR && !wasError) {
                    sendspinManager.onTransportFailure()
                }
                if (state == SendspinState.SYNCING && !wasUp) requestOwnPlayerIfMissing()
                notifyStateChanged()
            }
        }

        // Collector: audio-resource ownership. Wake + Wi-Fi locks are held only
        // while the phone is an actual output (a protocol stream is live). The
        // manager keeps this true across track changes and drops it after a grace
        // once playback moves elsewhere, so the locks + native Oboe output are not
        // held indefinitely while the client stays connected as an available
        // player. distinctUntilChanged so we only act on real edges.
        collectorJobs += scope.launch {
            // StateFlow is already conflated (distinct-by-equality), so collect
            // sees only real true/false edges.
            sendspinManager.audioResourcesActive.collect { active ->
                if (active) acquireLocks() else releaseLocks()
            }
        }

        // Collector: sync state drives `isReady` via recomputeAvailability().
        // The derived flow folds rebuffering / idle into `_currentIsPlaying`.
        collectorJobs += scope.launch {
            sendspinManager.syncState.collect { state ->
                localSyncState = state
                recomputeAvailability()
                notifyStateChanged()
            }
        }

        collectorJobs += scope.launch {
            sendspinManager.serverMetadata.collect { metadata ->
                if (metadata == null) return@collect

                val fields = SendspinTrackFields(
                    title = currentTitle,
                    artist = currentArtist,
                    album = currentAlbum,
                    durationMs = currentDurationMs,
                    artUrl = currentArtUrl,
                ).updatedBy(metadata, sendspinManager.wire)
                val rawPositionMs = metadata.progress?.trackProgress
                val positionMs = rawPositionMs?.let(::serverPositionMs) ?: currentPositionMs
                val artChanged = fields.artUrl != currentArtUrl

                currentTitle = fields.title
                currentArtist = fields.artist
                currentAlbum = fields.album
                currentDurationMs = fields.durationMs
                currentPositionMs = positionMs

                if (artChanged) {
                    currentArtUrl = fields.artUrl
                    currentArt = loadArt(fields.artUrl)
                }

                // playbackSpeed flows into `_currentIsPlaying` via the
                // derived combine in start(); no direct write here.
                notifyMetadataChanged()
                notifyStateChanged()
            }
        }

        collectorJobs += scope.launch {
            playerRepository.discontinuityCommands.collect { command ->
                if (command.playerId != sendspinPlayerId) return@collect
                val reason = when (command.kind) {
                    net.asksakis.massdroidv2.domain.repository.PlayerDiscontinuityCommand.Kind.NEXT -> "next"
                    net.asksakis.massdroidv2.domain.repository.PlayerDiscontinuityCommand.Kind.PREVIOUS -> "previous"
                    net.asksakis.massdroidv2.domain.repository.PlayerDiscontinuityCommand.Kind.SEEK -> "seek"
                }
                Log.d("sendspindbg", "discontinuity command: $reason buf=${sendspinManager.bufferedAudioMs()}ms")
                sendspinManager.expectDiscontinuity(reason)
            }
        }

        // Collector 2: Observe sendspin player metadata from the players list
        collectorJobs += scope.launch {
            // Keyed on the planned id as well as the list: the id is settled only once the start has
            // seen the MA version, often after the list arrived, and the list may not change again
            // for minutes. Until this runs the clock sync keeps going, which a sleeping phone corrupts.
            combine(playerRepository.players, plannedPlayerId) { list, ssId -> list to ssId }
                .map { (list, ssId) ->
                    if (ssId == null) return@map Triple<net.asksakis.massdroidv2.domain.model.Player?, Boolean, Boolean>(null, false, false)
                    val self = list.find { it.playerId == ssId }
                    // Match the eager pre-connect check exactly. MA's group_childs
                    // includes the parent ITSELF, and activeGroup is unreliable (can be
                    // null when grouped, or transiently set for a solo player on the
                    // Sendspin connect handshake). Using isNotEmpty()/activeGroup here
                    // gave a FALSE-POSITIVE "grouped" verdict for a genuinely solo player
                    // (server group_childs=[]), wrongly swapping the engine into SYNC.
                    // The true test is "are there OTHER members besides me".
                    val selfInGroup = self?.groupChilds?.any { it != ssId } == true
                    val childOfOther = list.any { it.playerId != ssId && ssId in it.groupChilds }
                    // The third value says this phone leads the group: its own queue plays on
                    // when the members leave, which a member's queue does not.
                    Triple(self, selfInGroup || childOfOther, selfInGroup)
                }
                .distinctUntilChanged()
                .collect { (player, inGroup, leadsGroup) ->
                    // Don't decide group state until player data is available
                    if (player == null) return@collect
                    Log.d(TAG, "Group check: inGroup=$inGroup player=${player.displayName}")
                    val previousGroupState = lastObservedInGroup
                    val deferInitialSoloVerdict = previousGroupState == null &&
                        !inGroup &&
                        !isStreaming &&
                        System.currentTimeMillis() - groupObserverStartedAtMs < GROUP_SOLO_STARTUP_GRACE_MS
                    if (deferInitialSoloVerdict) {
                        Log.d(TAG, "Group check: deferring initial solo verdict, keeping SYNC default")
                        scheduleDeferredSoloCommit()
                    } else {
                        // A definitive verdict (group seen, streaming, or grace
                        // elapsed via the timer) supersedes the deferral.
                        deferredSoloJob?.cancel()
                        val joinedGroup = previousGroupState == false && inGroup
                        val leftOwnGroup = previousGroupState == true && !inGroup && ledLastGroup
                        lastObservedInGroup = inGroup
                        if (inGroup) ledLastGroup = leadsGroup
                        sendspinManager.setInSyncGroup(inGroup)
                        // Both swap the engine, and the new one starts empty while the server
                        // counts what it already sent as buffered and never sends it again: a
                        // seek makes it start over with a full burst. Without it a phone back
                        // to solo after Break sync played on about 100 ms of cushion and
                        // underran on every small network delay (2026-10-22).
                        //
                        // Only when the phone leads the group, though: the stream is then its own.
                        // A phone that joins another player's group gets that group's stream/start
                        // from the server, and a seek there restarts the track for every member.
                        // MA redirects a member's seek to its group, and on 2026-10-24 that seek
                        // started an idle group at the position of the phone's own track.
                        if (joinedGroup && leadsGroup) requestGroupRelock(player, "join")
                        if (leftOwnGroup) requestGroupRelock(player, "leave")
                    }
                    // Playing-state used to be reconciled from player.state
                    // here with a 400ms transient-pause debouncer. After the
                    // derived-flow refactor the source of truth for "is
                    // Sendspin actually playing right now" is the combine in
                    // start() (userIntent + transport + sync + metadata speed
                    // + selected player). This collector keeps only
                    // group/metadata bookkeeping.
                    if (!isStreaming) return@collect
                    val media = player.currentMedia
                    val hasMeaningfulMetadata =
                        media?.title?.isNotBlank() == true ||
                        media?.artist?.isNotBlank() == true ||
                        media?.album?.isNotBlank() == true ||
                        media?.imageUrl != null
                    if (!hasMeaningfulMetadata) {
                        notifyStateChanged()
                        return@collect
                    }
                    val title = media?.title?.takeIf { it.isNotBlank() } ?: currentTitle.ifBlank { "MassDroid Speaker" }
                    val artist = media?.artist?.takeIf { it.isNotBlank() } ?: currentArtist
                    val album = media?.album?.takeIf { it.isNotBlank() } ?: currentAlbum
                    val durationMs = ((media?.duration ?: 0.0) * 1000).toLong()
                    val artUrl = media?.imageUrl

                    val artChanged = artUrl != currentArtUrl

                    currentTitle = title
                    currentArtist = artist
                    currentAlbum = album
                    currentDurationMs = durationMs
                    currentTrackUri = media?.uri ?: currentTrackUri

                    if (artChanged && artUrl != null) {
                        currentArtUrl = artUrl
                        currentArt = loadArt(artUrl)
                    }

                    currentPositionMs = serverPositionMs(((media?.elapsedTime ?: 0.0) * 1000).toLong())

                    notifyMetadataChanged()
                    notifyStateChanged()
                }
        }

        // What the media session and the widget show: a pause sent from here and not yet
        // confirmed already silenced the output, so this phone's player shows paused while
        // the server still reports PLAYING. A collector rather than a write next to each
        // update, so the carried value always ends at the latest state.
        collectorJobs += scope.launch {
            pendingTransport
                .map { PendingTransportPolicy.pauseNotYetHeard(it) }
                .distinctUntilChanged()
                .collect(sendspinManager::setLocalPausePending)
        }

        // Collector: settle audio focus on every protocol stream/start.
        //
        // This used to hang off the transport reaching STREAMING, which is the
        // wrong signal: the transport does not leave STREAMING on stream/end, so
        // a stream that starts again raises no edge. That is the ordinary restart
        // after another app took focus for good, and it left the engine paused
        // with nothing to lift it, because configure() keeps a new stream paused
        // while the output is not allowed to play.
        //
        // The counter, not the streamActive flag, is what this reads. A flag can
        // be raised and lowered faster than a collector runs, and a continuation
        // start while it is already true says nothing at all, so a start that
        // needed focus back could be missed. The counter moves on every start,
        // continuations included. It can still collapse several starts into one
        // emission, which is fine: acting once on the latest start is the whole
        // job.
        //
        // Both halves matter. A grant has to release the output, or playback the
        // server started stays silent. A refusal has to keep it paused, or the
        // same stream plays over whatever owns the output. Releasing it here is
        // safe because a stream/start means the server is playing: a pause ends
        // the stream and a resume arrives as a fresh stream/start, so this never
        // lands on playback the listener had stopped.
        //
        // Landing before configure() is fine too, and slightly better: the
        // manager counts the start before it configures the engine, so focus won
        // here means configure() never pauses the output in the first place.
        collectorJobs += scope.launch {
            // The counter is a StateFlow, so subscribing replays its latest value,
            // and the manager does not reset it on stop: only the active flag goes
            // down. Treating that replay as a start asked for focus with nothing
            // to play, which could interrupt another app. So the value present at
            // subscription is checked against the active flag rather than acted on
            // blindly, and dropping it outright would be wrong too, because a
            // controller can subscribe while a stream is genuinely live.
            var handled: Long? = null
            // No distinctUntilChanged: a StateFlow already conflates, so this only
            // runs when the counter actually moves.
            sendspinManager.streamGeneration
                .collect { generation ->
                    val needsFocus = AudioFocusPolicy.streamNeedsFocus(
                        generation = generation,
                        handled = handled,
                        // Read now, not when the counter moved: the stream may have
                        // ended in between, and then there is nothing to give focus
                        // to. The manager raises this flag before it counts the
                        // start, so a live start always reads true here.
                        streamActive = sendspinManager.streamActive.value
                    )
                    val isNew = handled == null || generation != handled
                    handled = generation
                    if (!needsFocus) {
                        if (isNew && generation != 0L) {
                            Log.d(TAG, "Stream generation $generation with no active stream: no focus asked for")
                        }
                        return@collect
                    }
                    settleFocusForStreamStart()
                }
        }

        // Choosing another player is a decision about where the music plays, so a Bluetooth
        // reconnect must not bring it back to this phone afterwards.
        collectorJobs += scope.launch {
            playerRepository.selectedPlayer.collect { selected ->
                val id = selected?.playerId ?: return@collect
                if (id != sendspinPlayerId) resumeTicket = null
            }
        }

        // The server's last word on this phone's player, kept for the resume after an MA
        // reconnect; see AutoResumePolicy.recordServerReport for which reports count.
        collectorJobs += scope.launch {
            combine(playerRepository.players, sendspinManager.connectionState, ::Pair)
                .collect { (players, transport) ->
                    val transportUp = transport == SendspinState.SYNCING || transport == SendspinState.STREAMING
                    val id = sendspinPlayerId
                    val reported = players.firstOrNull { it.playerId == id && it.available }?.state
                    val now = SystemClock.elapsedRealtime()
                    serverPlaybackRecord.update { AutoResumePolicy.recordServerReport(it, transportUp, reported, now) }
                }
        }

        // Collector: immediate audio pause/resume when the UI (or any other
        // caller of `playerRepository.play()/pause()`) targets the sendspin
        // player. This is the canonical UI-driven path for user intent —
        // both this and `handlePlay`/`handlePause` route through
        // `playerRepository.play()/pause()`, so writes here cover both.
        collectorJobs += scope.launch {
            playerRepository.playbackIntent.collect { intent ->
                // The commanded player decides, not the selected one: the players list can
                // pause a speaker while this device's player is selected, or start this
                // device's player while a speaker is.
                if (intent.playerId != sendspinPlayerId) return@collect
                if (intent.willPlay) {
                    _userIntent.value = true
                    resumeTicket = null
                    // Playback is starting, so nothing is owed to a later focus
                    // gain and no pause is waiting to be confirmed any more. A duck
                    // in place is kept: a play pressed while another app speaks
                    // stays quiet under it, and the duck ends with the focus gain or
                    // with the sound, see [duckUntilInterrupterEnds].
                    forgetOwedResume()
                    pendingTransport.value = PendingTransportPolicy.afterLocalPlay(SystemClock.elapsedRealtime())
                    clearPauseOwedToServer("play")
                    if (!hasAudioFocus && !requestFocusToPlay()) return@collect
                    if (isReady) {
                        sendspinManager.resumeAudio()
                    } else {
                        ensureSendspinConnected()
                    }
                } else {
                    // A pause has been sent and the server has not answered yet, so
                    // any PLAYING report still in flight describes the play BEFORE
                    // this pause and must not be adopted as remote playback.
                    val serverState = reportedServerState(intent.playerId)
                    val now = SystemClock.elapsedRealtime()
                    pendingTransport.update { PendingTransportPolicy.afterLocalPause(it, serverState, now) }
                    // A pause sent again decides nothing new: a resume owed to an
                    // interruption stays owed. The output is held down as before, in
                    // case the server streamed to it before the repeat arrived.
                    if (intent.cause == PlaybackIntentCause.REPEAT) {
                        if (isReady && !_userIntent.value) sendspinManager.pauseAudio()
                        return@collect
                    }
                    // Every pause funnels through here, including the one this
                    // controller issues when another app takes focus, so the two
                    // can only be told apart by the cause the command carried. A
                    // pause the listener asked for cancels the resume that the
                    // interruption was holding; the focus pause has to keep it, and so
                    // does a car's own pause while the interruption lasts.
                    // Now Playing calls the repository directly rather than
                    // handlePause(), so this is the only place that sees it.
                    if (AudioFocusPolicy.pauseIsListenerDecision(intent.cause, owedResume, hasAudioFocus && !heldForCallMode)) {
                        cancelOwedResume()
                        listenerPauseGeneration++
                    } else if (intent.cause == PlaybackIntentCause.EXTERNAL_CONTROL) {
                        Log.i(TAG, "External pause during an interruption: the resume stays owed")
                    }
                    if (!isReady) {
                        // During a dropped connection the transport is down while the
                        // buffer still plays, so a pause from anywhere, the app's own
                        // buttons included, has to stop it here and be owed to the
                        // server, which cannot hear it.
                        if (!isStreamHeldThroughDrop()) {
                            // Nothing plays here, but the server may still be playing this
                            // player, and with MA down it cannot hear the pause either. Owed,
                            // the reconnect sends it again, and the pending pause above ends
                            // with the server's answer instead of showing paused over a
                            // stream MA starts later; the same as handlePause.
                            sendspinPlayerId?.let { markPauseIfServerMayMissIt(it) }
                            return@collect
                        }
                        Log.i(TAG, "Pause with the stream up and the transport not ready (${intent.cause}): pausing the buffered audio")
                        _userIntent.value = false
                        sendspinManager.pauseAudio()
                        sendspinPlayerId?.let { markPauseIfServerMayMissIt(it) }
                        return@collect
                    }
                    _userIntent.value = false
                    sendspinManager.pauseAudio()
                    // The phone can pause its own playback with MA down (the app's play/pause
                    // button lets that pause through), and then MA has to hear it later.
                    sendspinPlayerId?.let { markPauseIfServerMayMissIt(it) }
                }
            }
        }

        // Derived flow: `_currentIsPlaying` = user intent AND sendspin is the
        // selected player AND audio is actually flowing (the transport streams,
        // or a stream is held through a dropped connection while its buffer
        // plays; not syncing/error/idle) AND the server-reported playback speed
        // is > 0. See [LocalPlayingPolicy]. Replaces the 17 imperative writes the
        // previous design scattered across collectors and handlers. Writes only
        // `_currentIsPlaying` and fires `notifyStateChanged()` on each emission so
        // MediaSession tracks the same canonical state as our internal consumers.
        //
        // Two chained combines because the 5-ary overload's lambda inference
        // trips on the heterogeneous nullable flow types here.
        collectorJobs += scope.launch {
            val transportFlow = combine(
                sendspinManager.connectionState,
                sendspinManager.syncState,
                sendspinManager.serverMetadata,
            ) { transport, sync, metadata ->
                val syncOk = sync != SyncState.SYNC_ERROR_REBUFFERING &&
                    sync != SyncState.IDLE
                // Treat unknown/missing speed as "not paused": the server
                // omits the field on first frames and on some transports.
                val speedOk = (metadata?.progress?.playbackSpeed ?: 1) > 0
                Triple(transport == SendspinState.STREAMING, syncOk, speedOk)
            }
            combine(
                _userIntent,
                playerRepository.selectedPlayer,
                transportFlow,
                sendspinManager.streamActive,
            ) { intent, selected, (streaming, syncOk, speedOk), streamActive ->
                LocalPlayingPolicy.playing(
                    intent = intent,
                    localPlayerId = sendspinPlayerId,
                    selectedPlayerId = selected?.playerId,
                    transportStreaming = streaming,
                    streamActive = streamActive,
                    outputSynced = syncOk,
                    serverSpeedPositive = speedOk,
                )
            }
                .distinctUntilChanged()
                .collect { playing ->
                    _currentIsPlaying.value = playing
                    notifyStateChanged()
                }
        }

        // Collector 4: Read settings and start sendspin
        collectorJobs += scope.launch {
            val url = settingsRepository.serverUrl.first()
            if (url.isBlank()) {
                Log.e(TAG, "No server URL, cannot start sendspin")
                return@launch
            }

            // The protocol and the player id depend on the MA version, which the plan waits for.
            val plan = try {
                noiseConnector.planStart()
            } catch (e: java.io.IOException) {
                Log.e(TAG, "Sendspin identity unavailable, cannot start", e)
                return@launch
            }
            val clientId = plan.clientId

            sendspinPlayerId = clientId
            plannedPlayerId.value = clientId
            val ssState = sendspinManager.connectionState.value
            if (ssState == SendspinState.DISCONNECTED || ssState == SendspinState.ERROR) {
                // Seed the Sendspin player volume so the server doesn't reset
                // to 100% on connect. The coordinator picks the right source:
                // sync ON → derive from STREAM_MUSIC; sync OFF → use the
                // last-known MA volume (STREAM_MUSIC may be pinned at 100%
                // for car BT and we don't want that echoed into MA).
                val seedVolume = volumeCoordinator.seedStartupVolume()
                sendspinManager.setVolume(seedVolume)
                sendspinManager.start(
                    clientId,
                    clientName,
                    noiseSessionFactory = plan.noiseSessionFactory,
                    credentialsProvider = buildCredentialsProvider(plan.serverId),
                )
                Log.d(TAG, "Sendspin started, playerId=$clientId noise=${plan.noiseSessionFactory != null} seedVol=$seedVolume")
            } else {
                Log.d(TAG, "Sendspin already $ssState, skipping redundant start")
            }

        }

        // Collector: choosing another player cancels a resume owed to this phone.
        //
        // This is the single case the focus-gain conditions were trying to cover,
        // and trying to answer it at the moment of the gain went wrong three times.
        // Moving to another speaker sends NO pause to the player being left, so
        // nothing else clears the owed resume, and the gain would then start this
        // phone alongside the speaker the listener actually chose. Answered here,
        // when the choice is made, it needs no guessing afterwards.
        //
        // A null selection is ignored on purpose: it means the player list has not
        // arrived, which happens on every reconnect, and treating that as a
        // decision is how an earlier version lost 16 resumes out of 41.
        collectorJobs += scope.launch {
            playerRepository.selectedPlayer
                .map { it?.playerId }
                .distinctUntilChanged()
                .collect { selectedId ->
                    if (owedResume == null) return@collect
                    if (!AudioFocusPolicy.selectionCancelsOwedResume(selectedId, sendspinPlayerId)) {
                        return@collect
                    }
                    Log.i(TAG, "Another player was chosen: dropping the resume owed to this phone")
                    cancelOwedResume()
                }
        }

        // Collector: adopt playback the SERVER started as the listener's intent.
        //
        // Intent is written locally by play and pause, so playback nobody started
        // from this phone leaves it false: the MA player was left playing before
        // the app restarted, or someone pressed play in Music Assistant. Two
        // things then go wrong. The derived currentIsPlaying stays false, so the
        // media session shows paused while music plays. And a later interruption
        // refuses to resume, because the gain reads the same false intent, which
        // kills the playback silently.
        //
        // This used to run once at startup behind an eight second window, which
        // covered the restart case and missed every later one, the restart after a
        // permanent focus loss included.
        //
        // The server's own report is the right source and needs no guard against a
        // local pause racing it. This reacts to the TRANSITION into PLAYING, and a
        // pause the listener presses produces no such transition: the state is
        // already PLAYING and moves to PAUSED. So intent is never resurrected
        // behind a pause, and the focus-loss handlers stay the only writers of
        // false.
        collectorJobs += scope.launch {
            playerRepository.players
                .map { list -> list.firstOrNull { it.playerId == sendspinPlayerId }?.state }
                .distinctUntilChanged()
                .collect { state ->
                    // No player at all is not a report, because the list is emptied while
                    // the MA connection is down. Read as a confirmation, it cleared the
                    // wait for a pause that had not reached the server, so the pause was
                    // not owed when the connection was found dead.
                    if (state == null) return@collect
                    // The report ends a pending pause when it is anything but PLAYING (the
                    // server caught up with it, so a later PLAYING can be adopted) and a
                    // pending play when it is PLAYING; see PendingTransportPolicy.
                    val pending = pendingTransport.updateAndGet { PendingTransportPolicy.afterServerReport(it, state) }
                    if (state != PlaybackState.PLAYING) {
                        // The same report settles a pause owed after a drop.
                        clearPauseOwedToServer("server reports $state")
                        return@collect
                    }
                    val pausePending = pending == PendingTransport.Pause
                    val adopt = AudioFocusPolicy.adoptRemotePlaying(
                        localIntent = _userIntent.value,
                        pauseAwaitingConfirmation = pausePending
                    )
                    if (!adopt) {
                        if (pausePending) {
                            Log.i(TAG, "Ignoring a PLAYING report older than the pause just sent")
                        }
                        return@collect
                    }
                    Log.i(TAG, "Adopting server-started playback as the listener's intent")
                    _userIntent.value = true
                    if (!hasAudioFocus) requestAudioFocus()
                }
        }

        // Collector 6: Refresh Sendspin transport when MA reconnects, and
        // auto-resume playback if the user wanted to play. The auto-resume
        // gate is the canonical `_userIntent` (cleared by noisy receiver on
        // BT disconnect, by handlePause, and by permanent audio focus loss).
        // This honours the BT-disconnect-pause contract: when the user
        // leaves the car, music does not silently come back on the phone
        // speaker; it stays paused until they explicitly play.
        //
        // We also explicitly require Sendspin to be the currently selected
        // player. User intent survives a player-selection switch (you can
        // be enjoying Sendspin in the kitchen and open the JBL screen to
        // control your living-room speaker), but auto-resume must never
        // fire on a player the user has stepped away from.
        //
        // The manager.refresh() call is a graceful reconnect through the
        // client's single state machine — no stop+start race with the
        // client's own backoff scheduler.
        collectorJobs += scope.launch {
            var connectedBefore = false
            var connectedNow = false
            wsClient.connectionState.collect { state ->
                val isConnected = state is ConnectionState.Connected
                if (connectedNow && !isConnected) oweUnconfirmedPause()
                connectedNow = isConnected
                maDownAfterDrop = connectedBefore && !isConnected
                if (isConnected && connectedBefore) {
                    val currentSsState = sendspinManager.connectionState.value
                    val sendspinIsSelected =
                        playerRepository.selectedPlayer.value?.playerId == sendspinPlayerId
                    val intent = _userIntent.value
                    // Resume only what the network cut; see AutoResumePolicy.reconnectResumes.
                    val readAt = SystemClock.elapsedRealtime()
                    val serverState = serverPlaybackRecord
                        .updateAndGet { AutoResumePolicy.consumedByReconnect(it, readAt) }
                        .state
                    // A pause made during the drop wins over the resume: the
                    // listener or an interruption stopped the music while the
                    // server could not hear it.
                    val pauseOwed = pauseOwedToServer != null
                    val wantToResume = !pauseOwed &&
                        AutoResumePolicy.reconnectResumes(intent, sendspinIsSelected, serverState)
                    Log.d(
                        TAG,
                        "MA reconnected, sendspin is $currentSsState, refreshing " +
                            "(wantToResume=$wantToResume, userIntent=$intent, pauseOwed=$pauseOwed, " +
                            "sendspinIsSelected=$sendspinIsSelected, serverState=$serverState)"
                    )
                    // Supersede an in-flight run. Moving `refresh()` off the
                    // collector means a second reconnect within the ack wait
                    // could otherwise refresh the Sendspin transport while the
                    // first run's pause was still unconfirmed, which is exactly
                    // the ordering this is here to guarantee. Cancelling only
                    // abandons the WAIT: that pause has already been written to
                    // the socket, and this run sends its own.
                    reconnectReassertJob?.cancel()
                    reconnectReassertJob =
                        launch { resumeOrReassertPause(wantToResume, intent, sendspinIsSelected) }
                }
                if (isConnected) connectedBefore = true
            }
        }
    }

    /**
     * Reconcile with the server after the MA connection comes back, then refresh
     * the Sendspin transport.
     *
     * The pause we send when an external sink disappears is fire-and-forget, and
     * a sink disappears exactly when a car is switched off, which is often the
     * same moment the phone loses the network. A command written into a socket
     * whose peer is already unreachable is buffered locally and then discarded
     * with the connection, with no error: the app believes it paused while the
     * server keeps the queue playing. When the connection returns, the server
     * pushes a `stream/start` for the still-playing queue and the engine plays it
     * out of whatever sink now exists, which is the phone speaker. That is how a
     * drive ended with the music continuing in the room for eight minutes.
     *
     * So when the user does not want playback and the output would land on the
     * phone speaker, re-assert the pause and wait for the server's answer before
     * refreshing the Sendspin transport. Waiting is the part that keeps it
     * silent: the two run on separate sockets, so refreshing first lets the
     * handshake and the `stream/start` overtake the pause and leak a few hundred
     * milliseconds of audio.
     *
     * The wait is best effort, not a guarantee. It is bounded, a failure is
     * caught, and either way the refresh goes ahead, because leaving the
     * transport unrefreshed is worse; the next reconnect re-asserts. Nor does the
     * ack prove delivery, see [PlayerRepository.pauseConfirmed].
     *
     * The condition mixes live and snapshot state: the route and `_userIntent`
     * are read here, while `intent`, `sendspinIsSelected` and `wantToResume` are
     * what the reconnect observed. The pause is sent without first asking whether
     * the server agrees, because pausing an already-paused queue is a no-op.
     * Being on the phone speaker is what makes it safe: a sink the user chose
     * (car, headphones) never takes this path, so a head unit that sends its own
     * play is unaffected.
     */
    private suspend fun resumeOrReassertPause(
        wantToResume: Boolean,
        intent: Boolean,
        sendspinIsSelected: Boolean,
    ) {
        val id = sendspinPlayerId
        // A pause made during the drop is sent whatever the route: the listener or an
        // interruption chose it, and the server never heard it. It is re-read here
        // because a play in the gap before this coroutine runs clears it.
        val pauseOwed = id != null && pauseOwedToServer == id
        // Paused, and the output would land on the phone speaker. `_userIntent` is
        // re-read on top of the `intent` the reconnect logged because the user can
        // press play in the gap before this coroutine runs, and a pause sent after
        // that would stop the playback they just asked for. The route is resolved
        // last, being the only expensive check.
        if (id != null && (pauseOwed || !intent && !_userIntent.value && sendspinIsSelected &&
                !resolveOutputRoute().isExternal)
        ) {
            Log.d(
                TAG,
                if (pauseOwed) {
                    "Reconnected with a pause the server has not heard -> sending it before refresh"
                } else {
                    "Reconnected paused on the phone speaker -> re-asserting pause before refresh"
                }
            )
            try {
                val answered = withTimeoutOrNull(PAUSE_REASSERT_TIMEOUT_MS) {
                    // Both branches repeat a pause made earlier. Sent as the listener's,
                    // it cancelled the resume owed to a call that was still going on.
                    playerRepository.pauseConfirmed(id, PlaybackIntentCause.REPEAT)
                }
                if (answered == null) {
                    Log.w(TAG, "Pause re-assert not answered within ${PAUSE_REASSERT_TIMEOUT_MS}ms")
                } else if (pauseOwed) {
                    clearPauseOwedToServer("server answered the pause")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Pause re-assert failed: ${e.message}")
            }
        }
        sendspinManager.refresh()
        if (!wantToResume) return
        val ready = withTimeoutOrNull(15_000) {
            sendspinManager.connectionState
                .first { it == SendspinState.SYNCING || it == SendspinState.STREAMING }
        }
        if (ready == null) {
            Log.w(TAG, "Auto-resume aborted: Sendspin not ready within 15s")
            return
        }
        val resumeId = sendspinPlayerId ?: return
        // The wait above can be long enough for a pause to be made in the meantime.
        if (pauseOwedToServer != null || !_userIntent.value) {
            Log.d(TAG, "Auto-resume dropped: paused while Sendspin came back")
            return
        }
        Log.d(TAG, "Auto-resuming play after MA reconnect")
        try {
            playerRepository.play(resumeId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Auto-resume play failed: ${e.message}")
        }
    }

    fun stop() {
        // Registered again by start(). Left in place, a Bluetooth sink dropping while Sendspin
        // was off still ran the route-loss hold and sent MA a pause for this phone's player.
        try { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) } catch (_: Exception) {}
        playerRepository.registerLocalPlaybackGate(null)
        sendspinManager.setOutputAllowed { true }
        for (job in collectorJobs) job.cancel(CancellationException("Sendspin stop"))
        collectorJobs.clear()
        groupJoinRelockJob?.cancel()
        groupJoinRelockJob = null
        // The next start plans again, possibly for another server.
        plannedPlayerId.value = null
        autoRecoveryJob?.cancel()
        autoRecoveryJob = null
        // A duck left in place would be a silent player on the next start, and
        // nothing else restores the gain once this watch is gone.
        reconnectReassertJob?.cancel()
        reconnectReassertJob = null
        clearDuck()
        callModeWatch?.stop()
        heldForCallMode = false
        cancelHeldCallGain()
        cancelCallModeCheck()
        routeLossConfirmJob?.let {
            it.cancel()
            routeLossConfirmJob = null
            sendspinManager.setMuted(mutedBeforeRouteLossHold)
        }
        reconnectJob?.cancel()
        reconnectJob = null
        abandonAudioFocus()
        unregisterNoisyReceiver()
        releaseLocks()
        // volumeCoordinator outlives this controller — stopped by SendspinCoordinator.
        sendspinManager.stop()
        // Collectors are cancelled above so the derived flow no longer runs;
        // reset both flows explicitly so a subsequent start() begins clean.
        abandonPlaybackIntent()
        pauseOwedToServer = null
        pauseOwedGeneration++
        maDownAfterDrop = false
        pendingTransport.value = PendingTransport.None
        sendspinManager.setLocalPausePending(false)
        serverPlaybackRecord.value = ServerPlaybackRecord()
        _currentIsPlaying.value = false
        clearAllFreezes()
        isReady = false
        isStreaming = false
        sendspinPlayerId = null
        notifyStateChanged()
        Log.d(TAG, "Sendspin controller stopped")
    }

    fun destroy() {
        stop()
        scope.cancel()
    }

    // region Public playback commands

    fun handlePlay() {
        val id = sendspinPlayerId ?: return

        playerRepository.selectPlayer(id)
        _userIntent.value = true
        resumeTicket = null
        forgetOwedResume()
        if (!hasAudioFocus && !requestFocusToPlay()) return
        if (isReady) sendspinManager.resumeAudio()
        scope.launch {
            if (!isReady && !ensureSendspinConnected()) {
                abandonPlaybackIntent()
                return@launch
            }
            sendLocalPlay(id, "play")
        }
    }

    /**
     * Auto-start playback once a Bluetooth sink has CONNECTED AND STABILIZED (e.g.
     * getting in the car), so we don't depend on the head unit sending its own play
     * (some don't, or send it before Sendspin is ready — the source of the "connects
     * but no audio" race).
     *
     * It waits for the route to actually settle on BT — present and with no route
     * change for a quiet window — rather than a fixed delay, because the A2DP
     * handshake flaps speaker<->bt for a few seconds on connect. Then:
     * - Skipped when a phone call / Teams / Meet / any VoIP session is active
     *   (MODE_IN_CALL/IN_COMMUNICATION/RINGTONE) so connecting BT for a call never
     *   forces music on.
     * - Skipped when already playing (`_userIntent` set, e.g. a transient flap kept
     *   it going); this only kicks in after a real pause/idle.
     * - Skipped unless the device is the one whose loss paused the music the listener
     *   wanted ([resumeTicket]), so headphones connected after a deliberate pause stay
     *   silent. The device is identified from the output's routed device id. The
     *   engine reports a change of that id through checkRouteChange, but the stored
     *   identity is recomputed only when the name-based route key changes; two devices
     *   with one name then keep the first one's identity, and the mismatch means no
     *   auto-play, never a wrong one.
     */
    fun autoPlayOnBtConnect() {
        if (sendspinPlayerId == null) return
        scope.launch {
            if (!awaitBtRouteStable()) {
                Log.d(TAG, "BT connect auto-play skipped: route did not stabilize on BT")
                return@launch
            }
            // Poke the unified car-route evaluation once BT re-stabilizes. The connect-time A2DP
            // flap re-binds the sink under a new AAudio device id (same product) via this native
            // reopen path, which does not fire a checkRouteChange transition; without this poke the
            // coordinator's settle re-check still aborts the exit (Oboe is routed to the car again),
            // but poking here re-affirms promptly. Idempotent: never re-pins.
            volumeCoordinator.onRouteChanged()
            if (_userIntent.value) {
                resumeTicket = null
                return@launch  // already playing / intending to
            }
            // Only the device whose loss paused the listener's music resumes it. Any other
            // connect, or one after a deliberate pause, leaves playback as it is.
            val connected = resolveBtSinkIdentity()
            val ticket = resumeTicket
            if (!AutoResumePolicy.bluetoothConnectResumes(ticket, connected)) {
                Log.d(
                    TAG,
                    "BT connect auto-play skipped: device ${identityForm(connected)} does not match " +
                        "the ticket (${identityForm(ticket)})"
                )
                return@launch
            }
            if (isInActiveCall()) {
                Log.d(TAG, "BT connect auto-play skipped: active call/communication")
                return@launch
            }
            resumeTicket = null
            Log.d(TAG, "BT route stabilized -> the lost device is back (${identityForm(connected)}): resuming")
            handlePlay()
        }
    }

    /**
     * Suspend until the output route has settled on BT: it reads BT and the route
     * generation does not change across a quiet window (the connect handshake bumps
     * the generation on every speaker<->bt flap). Returns false on timeout (BT never
     * stabilized — failed connect / immediate disconnect).
     */
    private suspend fun awaitBtRouteStable(): Boolean {
        val deadline = System.currentTimeMillis() + BT_STABILIZE_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (resolveOutputRoute() == OutputRoute.BT) {
                val genBefore = routeChangeGeneration
                delay(BT_STABILIZE_QUIET_MS)
                if (routeChangeGeneration == genBefore && resolveOutputRoute() == OutputRoute.BT) {
                    return true
                }
            } else {
                delay(BT_STABILIZE_POLL_MS)
            }
        }
        return false
    }

    /**
     * Pause from outside the app's own screens. [cause] is
     * [PlaybackIntentCause.EXTERNAL_CONTROL] for a car, a watch, a media key or a TV
     * remote, and [PlaybackIntentCause.LISTENER] for the media notification and the
     * sleep timer, which always mean "stay stopped".
     */
    fun handlePause(cause: PlaybackIntentCause = PlaybackIntentCause.LISTENER) {
        val id = sendspinPlayerId ?: return

        // Logged because a pause reaches the server from five places and the log
        // could not say which: an interruption that produced several commands
        // was indistinguishable from one handler firing repeatedly.
        Log.i(TAG, "Pause from an external control (session, car or watch), cause=$cause")
        if (!AudioFocusPolicy.pauseIsListenerDecision(cause, owedResume, hasAudioFocus && !heldForCallMode)) {
            // The interruption already paused the output and the server, so there is
            // nothing to stop, and its resume stays owed.
            Log.i(TAG, "External pause during an interruption: the resume stays owed")
            return
        }
        abandonPlaybackIntent()
        sendspinManager.pauseAudio()
        pauseOnServer(id, cause)
    }

    fun handlePlayPause() {
        val id = sendspinPlayerId ?: return
        // Toggle off actual playback state, not intent: external controllers
        // (car HMI, watch) show MediaSession's currentIsPlaying, so a click
        // means "do what the icon implies".
        val wantPlay = !currentIsPlaying
        if (wantPlay) {
            _userIntent.value = true
            resumeTicket = null
            forgetOwedResume()
            if (!hasAudioFocus && !requestFocusToPlay()) return
            if (isReady) sendspinManager.resumeAudio()
        } else {
            abandonPlaybackIntent()
            sendspinManager.pauseAudio()
            // An explicit pause rather than the server's play_pause toggle: the icon
            // showed playing, so pause is what the click meant, and a toggle sent to
            // a server whose state differs from the icon would start playback.
            pauseOnServer(id, PlaybackIntentCause.LISTENER)
            return
        }
        scope.launch {
            if (!isReady && !ensureSendspinConnected()) {
                abandonPlaybackIntent()
                return@launch
            }
            // An explicit play, as handlePlay sends: the icon showed paused. The toggle
            // reads the server's state, which a pause made during a dropped connection
            // left at PLAYING, so it turned this play into a second pause.
            sendLocalPlay(id, "play from an external control")
        }
    }

    // Only external controls call these (media keys, the media session, the TV service), so they
    // follow the external skip setting on audiobooks and podcast episodes.
    fun handleNext() {
        val id = sendspinPlayerId ?: return
        scope.launch { playerRepository.externalSkip(id, forward = true) }
    }

    fun handlePrev() {
        val id = sendspinPlayerId ?: return
        scope.launch { playerRepository.externalSkip(id, forward = false) }
    }

    fun handleSeek(posMs: Long) {
        val id = sendspinPlayerId ?: return
        scope.launch { playerRepository.seek(id, posMs / 1000.0) }
    }

    // endregion

    // region Audio focus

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
    private fun setupAudioFocus() {
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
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
                        Log.i(TAG, "Audio focus gained, isStreaming=$isStreaming isReady=$isReady userIntent=${_userIntent.value}")
                        hasAudioFocus = true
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
                        hasAudioFocus = false
                        heldForCallMode = false
                        cancelHeldCallGain()
                        cancelCallModeCheck()
                        clearDuck()
                        // Align intent with the permanent loss: another app
                        // has taken over, the user is no longer "trying to
                        // play". Without this, a later AUDIOFOCUS_GAIN would
                        // resume against the user's wish, and the start owed by
                        // a transient loss no longer applies either.
                        abandonPlaybackIntent()
                        // A stream held through a dropped connection still plays, and
                        // the server has to hear this pause as well.
                        if (isStreaming || isStreamHeldThroughDrop()) {
                            sendspinPlayerId?.let { pauseOnServer(it, PlaybackIntentCause.LISTENER) }
                        }
                        sendspinManager.pauseAudio()
                        // After the pause, which empties the ring, so a solo output
                        // does not fade the frozen audio back in first.
                        unfreezeOutput("focus")
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        hasAudioFocus = false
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
                            listenerWantsPlayback = _userIntent.value,
                            localStreamActive = sendspinManager.streamActive.value,
                        )
                        if (transientLoss == AudioFocusPolicy.TransientLoss.NOTHING_PLAYING) {
                            Log.i(TAG, "Focus lost while nothing was playing: nothing to pause, no resume owed")
                            clearDuck()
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
                                clearDuck()
                                freezeOutput("focus")
                            }
                            AudioFocusPolicy.InterruptionHold.FREEZE_AND_CHECK_FOR_CALL -> {
                                Log.i(TAG, "Audio focus lost transiently (grouped): frozen, call check in ${CALL_MODE_SETTLE_MS}ms")
                                clearDuck()
                                freezeOutput("focus")
                                startCallModeCheck()
                            }
                        }
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        Log.i(TAG, "Audio focus: ducking (pre-duck vol=${sendspinManager.currentVolume})")
                        // A duck replaces a pending call check: the loss it was
                        // judging is over, so its freeze goes too.
                        if (cancelCallModeCheck()) unfreezeOutput("focus")
                        duckUntilInterrupterEnds()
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
        clearDuck()
        // We paused because another app was about to play. Pausing
        // the MA player cleared `_userIntent`, so the intent gate
        // below would refuse to resume; put the intent back and
        // play, which is what the listener asked for before the
        // interruption.
        val owed = owedResume
        if (owed != null) {
            val resumeId = sendspinPlayerId
            val route = resolveOutputRoute()
            when (AudioFocusPolicy.onFocusGain(owed, route, externalSinkConnected())) {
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
        if (unfreezeOutput("focus")) {
            Log.i(TAG, "Focus regained: unfroze output, buffer preserved")
            reconnectMaAfterInterruption()
            return
        }
        // Resume is gated on `_userIntent` — the canonical
        // user-level intent flow. Noisy receiver, BT-to-speaker
        // fallback, and permanent focus loss all clear it, so the
        // route-change focus-shuffle that follows a BT disconnect
        // will not silently hand audio off to the phone speaker.
        if (!_userIntent.value) {
            Log.i(TAG, "Focus gained but intent is paused, staying paused")
            return
        }
        if (isStreaming) {
            sendspinManager.resumeAudio()
        } else {
            // Not streaming: during a long interruption (e.g. a
            // phone call routes audio to the earpiece, the Oboe
            // stream disconnects and the server ends the idle
            // stream) the engine drops to IDLE. Re-trigger
            // playback so the server restarts the stream and
            // audio comes back; reconnect first if the transport
            // is no longer ready.
            reconnectMaAfterInterruption()
            sendspinManager.resumeAudio()
            val id = sendspinPlayerId
            if (id != null) {
                scope.launch {
                    if (!isReady) ensureSendspinConnected()
                    playerRepository.play(id)
                }
            }
        }
    }

    /** Start the playback [owed] was holding, on the player [resumeId]. */
    private fun resumeOwedPlayback(owed: OwedResume, resumeId: String) {
        owedResume = null
        reconnectMaAfterInterruption()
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
        _userIntent.value = true
        sendspinManager.resumeAudio()
        scope.launch {
            if (!isReady) ensureSendspinConnected()
            sendLocalPlay(resumeId, "resume after the interruption")
        }
    }

    /**
     * The end of a phone call or another interruption lands in [handleFocusGain]. On mobile data
     * a call suspends the data, and the MA socket may have dropped and spent its retry budget
     * meanwhile; reconnect now so the resume does not wait for an idle retry minutes away
     * (2026-10-12). Not called after a duck: navigation prompts duck many times an hour, and a
     * server that is really down would then be retried without end.
     */
    private fun reconnectMaAfterInterruption() {
        if (wsClient.connectionState.value !is ConnectionState.Connected) wsClient.reconnectNow("Audio focus back")
    }

    // Only in the car build: a phone always takes the focus for a call.
    private val callModeWatch: CallModeWatch? = if (isAutomotive) {
        CallModeWatch(audioManager, ContextCompat.getMainExecutor(context), ::holdForCallMode, ::releaseCallModeHold)
    } else {
        null
    }

    // True while a call holds the playback although we still have the focus. The next
    // focus change takes over from it. Main thread only, like the focus listener.
    private var heldForCallMode = false

    /**
     * Hold the playback for a call that did not take the audio focus.
     *
     * A call normally arrives as a focus loss, which pauses us before or after the
     * mode changes. If a car only changes the mode, nothing stopped the music. That
     * was seen on the emulator and fits the report in issue #96, where a redial from
     * the car's phone app never paused.
     */
    private fun holdForCallMode() {
        if (!hasAudioFocus) return
        val transientLoss = AudioFocusPolicy.onTransientLoss(
            listenerWantsPlayback = _userIntent.value,
            localStreamActive = sendspinManager.streamActive.value,
        )
        if (transientLoss == AudioFocusPolicy.TransientLoss.NOTHING_PLAYING) return
        Log.i(TAG, "Call started without a focus loss (mode=${audioManager.mode}): holding the playback")
        heldForCallMode = true
        if (isGroupedForCallFreeze()) {
            clearDuck()
            freezeOutput("focus")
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

    // The mode listener waiting to act on a gain that arrived during a call, or null.
    // Typed as Any because the listener class only exists from API 31.
    private var heldCallGainListener: Any? = null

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
            if (!hasAudioFocus) return@OnModeChangedListener
            Log.i(TAG, "Call ended while a focus gain was held: acting on it now")
            handleFocusGain()
        }
        heldCallGainListener = listener
        audioManager.addOnModeChangedListener(context.mainExecutor, listener)
    }

    // The pending check of whether a grouped transient focus loss was a call, or null.
    // Main thread only, like the focus listener that starts it.
    private var callModeCheckJob: Job? = null

    /**
     * A call freezes only a phone that is in a group and runs the SYNC engine, whose
     * unfreeze skips forward to the live group position. Membership not observed yet
     * counts as solo, which keeps the pause that solo playback has always used.
     */
    private fun isGroupedForCallFreeze(): Boolean =
        lastObservedInGroup == true && sendspinManager.isSyncEngineActive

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
                unfreezeOutput("focus")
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
     * Settle audio focus for a stream that is starting, and release or hold the
     * output accordingly.
     *
     * Both halves matter. A grant has to release the output, which configure()
     * left paused, or playback the server started stays silent. A refusal has to
     * keep it paused, or the same stream plays over whatever owns the output.
     */
    private fun settleFocusForStreamStart() {
        val outcome = AudioFocusPolicy.onStreamStart(
            holdsFocus = hasAudioFocus,
            pauseOwedToServer = pauseOwedToServer != null,
            listenerPausedWithMaDown = listenerPausedWithMaDown(),
        ) { requestAudioFocus() }
        when (outcome) {
            AudioFocusPolicy.StreamStart.PLAY ->
                sendspinManager.resumeAudio()
            AudioFocusPolicy.StreamStart.WAIT_FOR_GAIN -> {
                Log.i(TAG, "Stream started while the focus grant is delayed: silent until it arrives")
                owedResume = OwedResume.DEFERRED_PLAY
                sendspinManager.pauseAudio()
            }
            AudioFocusPolicy.StreamStart.STAY_SILENT -> {
                Log.w(TAG, "Stream started without audio focus: keeping the output paused")
                abandonPlaybackIntent()
                sendspinManager.pauseAudio()
            }
            AudioFocusPolicy.StreamStart.HOLD_UNTIL_MA_RETURNS -> {
                Log.i(TAG, "Stream started while MA is down and the listener has paused: keeping the output paused until MA is back")
                sendspinManager.pauseAudio()
            }
            AudioFocusPolicy.StreamStart.HOLD_FOR_SERVER_PAUSE -> {
                Log.i(TAG, "Stream restarted before the server heard the pause made during the drop: keeping the output paused")
                // Only silence: the MA reconnect is the one sender of an owed pause. A
                // second send from here reached MA together with the reconnect's.
                sendspinManager.pauseAudio()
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
    private fun clearDuck() {
        // Only the watcher's own two endings log, so a duck ended from here left
        // no trace at all: sixteen ducks in a field day, three of them accounted
        // for in the log. A duck that stays quiet is a fault we have already had
        // in the car, and it cannot be chased in a log that does not record the
        // release.
        if (duckWatchJob?.isActive == true) {
            Log.i(TAG, "Duck: released before the interrupting sound ended")
        }
        duckWatchJob?.cancel()
        duckWatchJob = null
        sendspinManager.restoreVolume()
    }

    /**
     * Send the play a local control asked for, once the wait for the transport is over.
     *
     * A pause owed to the server is settled only here, when the play really goes out:
     * cleared at the press, a play that timed out waiting for a dropped connection left
     * the server playing with no pause owed, and the rejoin then streamed into a phone
     * that showed paused. MA hears the owed pause on the reconnect and this play after it.
     * A pause pressed during the wait has cleared the intent, and then nothing is sent.
     */
    private suspend fun sendLocalPlay(id: String, reason: String) {
        if (!_userIntent.value) {
            Log.i(TAG, "Play dropped: paused while it waited for the connection ($reason)")
            return
        }
        clearPauseOwedToServer(reason)
        playerRepository.play(id)
    }

    /**
     * Send a pause for this phone's player, and keep it owed when it may not reach the
     * server, see [AudioFocusPolicy.pauseOwedToServer]. The command is still sent at
     * once, because the MA connection is often alive when only the Sendspin socket
     * dropped.
     */
    private fun pauseOnServer(id: String, cause: PlaybackIntentCause) {
        markPauseIfServerMayMissIt(id)
        val generation = pauseOwedGeneration
        scope.launch {
            try {
                playerRepository.pause(id, cause)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Pause not sent: ${e.message}")
                // A play or a stop in the meantime has settled the debt; marking it again
                // would make the next reconnect pause that play.
                val state = reportedServerState(id)
                if (pauseOwedGeneration == generation && (state == null || state == PlaybackState.PLAYING)) {
                    markPauseOwedToServer(id)
                }
            }
        }
    }

    /** The listener here has paused, and the MA connection that was up is down. */
    private fun listenerPausedWithMaDown(): Boolean = maDownAfterDrop && !_userIntent.value

    /**
     * The MA connection was lost: a pause MA has not confirmed may have been written into
     * the dead socket, so it is owed; see [PendingTransportPolicy.pauseOwedAtConnectionLoss].
     */
    private fun oweUnconfirmedPause() {
        val id = sendspinPlayerId ?: return
        val owed = PendingTransportPolicy.pauseOwedAtConnectionLoss(
            pending = pendingTransport.value,
            lastServerState = serverPlaybackRecord.value.state,
        )
        if (!owed) return
        Log.i(TAG, "MA connection lost before it confirmed the pause")
        markPauseOwedToServer(id)
    }

    private fun markPauseIfServerMayMissIt(id: String) {
        val owed = AudioFocusPolicy.pauseOwedToServer(
            maConnected = wsClient.connectionState.value is ConnectionState.Connected,
            streamHeldThroughDrop = isStreamHeldThroughDrop(),
            serverState = reportedServerState(id),
        )
        if (owed) markPauseOwedToServer(id)
    }

    private fun markPauseOwedToServer(id: String) {
        if (pauseOwedToServer == id) return
        pauseOwedToServer = id
        // An owed pause is a pause awaiting MA's confirmation. It is set here and not left to
        // the intent collector, which runs later: without it, a PLAYING report from the player
        // list reloaded on the reconnect, older than this pause, is adopted as intent.
        pendingTransport.value = PendingTransport.Pause
        Log.i(TAG, "Pause owed to the server until MA confirms it")
    }

    private fun clearPauseOwedToServer(reason: String) {
        pauseOwedGeneration++
        if (pauseOwedToServer == null) return
        pauseOwedToServer = null
        Log.i(TAG, "Pause no longer owed to the server: $reason")
    }

    /** What MA last reported for [id], or null while the player list is empty. */
    private fun reportedServerState(id: String): PlaybackState? =
        playerRepository.players.value.firstOrNull { it.playerId == id }?.state

    /** The connection dropped mid-stream and the buffered audio still plays. */
    private fun isStreamHeldThroughDrop(): Boolean =
        sendspinManager.streamActive.value && transportState != SendspinState.STREAMING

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
     * Pausing the MA player clears `_userIntent`, which is the flag the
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
        clearDuck()
        if (owedResume != null) return
        owedResume = OwedResume.INTERRUPTION
        // The intent collector clears this only while the transport is up, and during a
        // dropped connection it is not. A stale intent would let the next MA reconnect
        // auto-resume over the app that took focus; the owed resume carries the playback
        // across, and the gain sets the intent again.
        _userIntent.value = false
        sendspinManager.pauseAudio()
        val id = sendspinPlayerId ?: return
        pauseOnServer(id, PlaybackIntentCause.AUDIO_FOCUS)
    }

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
    private fun duckUntilInterrupterEnds() {
        // Cancel BEFORE ducking: the other order leaves a window in which the
        // previous watch restores full gain right after this duck applied it.
        duckWatchJob?.cancel()
        sendspinManager.duck()
        duckWatchJob = scope.launch(Dispatchers.Main.immediate) {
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
     * Whether any other app is playing something with an [INTERRUPTER_USAGES]
     * usage. Emits the current answer on collection, then again on every playback
     * configuration change.
     */
    private fun interrupterActive(): Flow<Boolean> = callbackFlow {
        fun isActive(configs: List<android.media.AudioPlaybackConfiguration>) =
            AudioFocusPolicy.interrupterAudible(
                interrupterUsagePresent = configs.any {
                    it.audioAttributes.usage in INTERRUPTER_USAGES
                },
                mediaPlayerCount = configs.count {
                    it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA
                }
            )

        val callback = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>) {
                trySend(isActive(configs))
            }
        }
        audioManager.registerAudioPlaybackCallback(callback, null)
        // Seed with the state at registration time, so a sound that started (or
        // stopped) before we began listening is not waited for forever.
        trySend(isActive(audioManager.activePlaybackConfigurations))
        awaitClose { audioManager.unregisterAudioPlaybackCallback(callback) }
    }.distinctUntilChanged()

    /**
     * Request audio focus for ANY output path (BT, speaker, Android Auto, wired…).
     * Distinguishes the three platform results instead of collapsing them to
     * "denied":
     *  - GRANTED: we hold focus now.
     *  - DELAYED: accepted but queued (common on Samsung's per-device MultiFocus
     *    stack during a BT route transition). We do NOT hold focus yet, but the
     *    system delivers AUDIOFOCUS_GAIN when it frees up and the listener resumes
     *    then — so this is benign, not a real denial.
     *  - FAILED: genuinely refused (another app holds non-yielding focus).
     * Returns true only when focus is held right now; the engine plays regardless
     * (focus is advisory for our own output), the result just drives ducking/resume.
     */
    private fun requestAudioFocus(): FocusRequestResult {
        val result = when (audioManager.requestAudioFocus(focusRequest)) {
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
        hasAudioFocus = result == FocusRequestResult.GRANTED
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
    private fun requestFocusToPlay(): Boolean = when (requestAudioFocus()) {
        FocusRequestResult.GRANTED -> true
        FocusRequestResult.DELAYED -> {
            Log.i(TAG, "Play deferred: focus grant delayed, starting when the gain arrives")
            owedResume = OwedResume.DEFERRED_PLAY
            false
        }
        FocusRequestResult.FAILED -> {
            Log.w(TAG, "Play refused: audio focus denied")
            abandonPlaybackIntent()
            false
        }
    }

    // True while a phone call is ringing or active. A transient focus blip
    // mid-call (ringing -> active transition, call-waiting, speakerphone
    // toggle, or the Oboe stream reconnecting) can deliver AUDIOFOCUS_GAIN
    // while the call is still up; resuming then plays music over the call. We
    // gate the focus-driven resume on this and wait for the real post-call GAIN.
    private fun isInActiveCall(): Boolean = isCallMode(audioManager.mode)

    private fun abandonAudioFocus() {
        if (!::focusRequest.isInitialized) return
        audioManager.abandonAudioFocusRequest(focusRequest)
        hasAudioFocus = false
        Log.d(TAG, "Audio focus abandoned")
    }

    // endregion

    // region Noisy receiver

    private fun registerNoisyReceiver() {
        if (!noisyReceiverRegistered) {
            ContextCompat.registerReceiver(
                context,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            noisyReceiverRegistered = true
        }
    }

    private fun unregisterNoisyReceiver() {
        if (noisyReceiverRegistered) {
            try {
                context.unregisterReceiver(noisyReceiver)
            } catch (_: Exception) {}
            noisyReceiverRegistered = false
        }
    }

    // endregion

    // region Locks

    private fun acquireLocks() {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MassDroid::Sendspin")
        wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)

        @Suppress("DEPRECATION")
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(wifiMode, "MassDroid::Sendspin")
        wifiLock?.acquire()
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    // endregion

    // region Format + connection helpers

    // region Sendspin connection helpers

    /**
     * Credentials lookup used by the SendspinClient on every (re)connect attempt, for a start
     * planned for the MA server [plannedServerId]; see [sendspinCredentials].
     */
    private fun buildCredentialsProvider(
        plannedServerId: String
    ): suspend () -> SendspinClient.Credentials? = {
        sendspinCredentials(
            maState = wsClient.connectionState.value,
            lastSession = wsClient.lastSession,
            plannedServerId = plannedServerId
        )
    }

    /**
     * Ensure Sendspin is in a playable state. Three cases:
     *
     *  1. Already SYNCING/STREAMING -> immediate true.
     *  2. Mid-connect (CONNECTING/AUTHENTICATING/HANDSHAKING) -> wait for
     *     SYNCING/STREAMING with a timeout.
     *  3. DISCONNECTED/ERROR -> apply preferred network format, then nudge
     *     the client to retry now via refresh(). The client's own backoff
     *     scheduler owns the reconnect loop; we just kick it.
     */
    private suspend fun ensureSendspinConnected(): Boolean {
        reconnectJob?.let { existing ->
            if (existing.isActive) {
                Log.d(TAG, "Reconnect already in progress, waiting")
                return existing.await()
            }
            reconnectJob = null
        }

        val state = sendspinManager.connectionState.value
        if (state == SendspinState.SYNCING || state == SendspinState.STREAMING) return true

        if (state != SendspinState.DISCONNECTED && state != SendspinState.ERROR) {
            Log.d(TAG, "Sendspin is $state, waiting for ready")
            return waitForReady(timeoutMs = 10_000)
        }

        val clientId = sendspinPlayerId ?: return false

        val job = scope.async {
            val latestState = sendspinManager.connectionState.value
            if (latestState == SendspinState.SYNCING || latestState == SendspinState.STREAMING) {
                return@async true
            }
            Log.d(TAG, "Nudging sendspin reconnect (was $state, latest=$latestState)")
            sendspinManager.refresh()
            waitForReady(timeoutMs = 10_000)
        }
        reconnectJob = job
        return try {
            job.await()
        } finally {
            if (reconnectJob === job) reconnectJob = null
        }
    }

    private suspend fun waitForReady(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            sendspinManager.connectionState
                .first { it == SendspinState.SYNCING || it == SendspinState.STREAMING }
        } != null

    // endregion

    // endregion

    // region Art loading

    private suspend fun loadArt(url: String?): Bitmap? {
        if (url == null) return null
        return withContext(Dispatchers.IO) {
            try {
                val client = wsClient.getImageClient()
                val request = okhttp3.Request.Builder().url(url).build()
                val response = client.newCall(request).execute()
                // Report a refusal instead of decoding it. Music Assistant answers an
                // unresolvable image with 404 (verified, and with an empty body), which
                // decodes to null and left a missing cover with no explanation at all.
                if (!response.isSuccessful) {
                    Log.w(TAG, "Album art rejected by server: HTTP ${response.code} for $url")
                    response.close()
                    return@withContext null
                }
                response.body?.byteStream()?.use { BitmapFactory.decodeStream(it) }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load album art (${e.javaClass.simpleName}: ${e.message}): $url")
                null
            }
        }
    }

    // endregion

    // region Notification callbacks

    private fun notifyMetadataChanged() {
        onMetadataChanged(
            SendspinMetadata(
                title = currentTitle,
                artist = currentArtist,
                album = currentAlbum,
                durationMs = currentDurationMs,
                positionMs = currentPositionMs,
                art = currentArt,
                artUrl = currentArtUrl,
                trackUri = currentTrackUri
            )
        )
    }

    private fun notifyStateChanged() {
        onStateChanged(isReady, isStreaming, currentIsPlaying)
    }

    /**
     * Asks for the player list again when it lacks this phone's own player once Sendspin is up.
     *
     * An account with a player filter sees its own Sendspin player only after MA has tied the
     * Sendspin connection to the app's WebSocket, which happens when Sendspin connects. The app
     * reads players/all before that, and a player that stayed registered from the previous run
     * brings no PLAYER_ADDED, so the phone was missing from Players until some later update of
     * it, or for good (2026-10-27, the Play review account on the mass-test server).
     */
    private fun requestOwnPlayerIfMissing() {
        val ownId = plannedPlayerId.value ?: return
        if (playerRepository.players.value.any { it.playerId == ownId }) return
        Log.d(TAG, "Own player $ownId not in the player list after Sendspin came up; reading players again")
        scope.launch { playerRepository.refreshPlayers() }
    }

    private fun recomputeAvailability() {
        isStreaming = transportState == SendspinState.STREAMING
        isReady = (transportState == SendspinState.SYNCING || transportState == SendspinState.STREAMING) &&
            localSyncState != SyncState.SYNC_ERROR_REBUFFERING && localSyncState != SyncState.IDLE
    }

    // endregion
}

/**
 * The address and token a Sendspin connection uses, always from one session, so the address of
 * one server is never paired with the token of another: the live MA connection's while MA is
 * connected, else the last connection of this process ([lastSession]). The saved pair is never
 * used: it is written to two stores one after the other, and a read in between mixes them.
 *
 * A start is planned for one MA server ([plannedServerId]), and its player id and protocol
 * belong to that server. A session of another server gives null, so a controller that a server
 * change is about to replace never connects to the new server with the old plan. No session at
 * all gives null too: a plan is made only once MA connected, so none left means Sign out or a
 * refused token.
 */
internal fun sendspinCredentials(
    maState: ConnectionState,
    lastSession: AuthenticatedSession?,
    plannedServerId: String
): SendspinClient.Credentials? {
    val session = (maState as? ConnectionState.Connected)?.session ?: lastSession ?: return null
    if (session.serverId != plannedServerId) return null
    return SendspinClient.Credentials(session.url, session.token)
}
