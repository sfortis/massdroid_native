package net.asksakis.massdroidv2.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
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
    // True in the Android Automotive build, see PlaybackInterruptions.
    isAutomotive: Boolean = false,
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
        // How long a reconnect waits for the server to answer the re-asserted
        // pause before refreshing the Sendspin transport anyway. Bounded because
        // an unrefreshed transport is a worse outcome than the short leak the
        // ordering is there to prevent, and because a missing answer means the
        // connection is broken again, in which case the refresh fails too.
        private const val PAUSE_REASSERT_TIMEOUT_MS = 5_000L
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, e ->
        Log.e(TAG, "Coroutine exception: ${e.message}")
    }
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher + exceptionHandler)

    // Audio focus
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val outputFreeze = OutputFreeze(sendspinManager)

    // How this phone's playback pauses and resumes when [interruptions] says so.
    private val interruptedPlayback = object : InterruptedPlayback {
        override val listenerWants: Boolean get() = _userIntent.value
        override val isGrouped: Boolean get() = lastObservedInGroup == true
        override val localPlayerId: String? get() = sendspinPlayerId

        override fun outputRoute(): OutputRoute = resolveOutputRoute()
        override fun externalSinkConnected(): Boolean = this@SendspinAudioController.externalSinkConnected()

        override fun pauseForInterruption() {
            // The intent collector clears this only while the transport is up, and during a
            // dropped connection it is not. A stale intent would let the next MA reconnect
            // auto-resume over the app that took focus; the owed resume carries the playback
            // across, and the gain sets the intent again.
            _userIntent.value = false
            sendspinManager.pauseAudio()
            val id = sendspinPlayerId ?: return
            pauseOnServer(id, PlaybackIntentCause.AUDIO_FOCUS)
        }

        override fun stopForGood() {
            // Align intent with the permanent loss: another app has taken over, the
            // user is no longer "trying to play". Without this, a later focus gain
            // would resume against the user's wish, and the start owed by a transient
            // loss no longer applies either.
            abandonPlaybackIntent()
            // A stream held through a dropped connection still plays, and
            // the server has to hear this pause as well.
            if (isStreaming || isStreamHeldThroughDrop()) {
                sendspinPlayerId?.let { pauseOnServer(it, PlaybackIntentCause.LISTENER) }
            }
            sendspinManager.pauseAudio()
        }

        override fun resumeAfterInterruption(playerId: String) {
            reconnectAfterInterruption()
            _userIntent.value = true
            sendspinManager.resumeAudio()
            scope.launch {
                if (!isReady) ensureSendspinConnected()
                sendLocalPlay(playerId, "resume after the interruption")
            }
        }

        override fun resumeWanted() {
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
                reconnectAfterInterruption()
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

        // On mobile data a call suspends the data, and the MA socket may have dropped and
        // spent its retry budget meanwhile; reconnect now so the resume does not wait for an
        // idle retry minutes away (2026-10-12). Not called after a duck: navigation prompts
        // duck many times an hour, and a server that is really down would then be retried
        // without end.
        override fun reconnectAfterInterruption() {
            if (wsClient.connectionState.value !is ConnectionState.Connected) wsClient.reconnectNow("Audio focus back")
        }

        override fun abandonIntent() = abandonPlaybackIntent()
    }

    private val interruptions = PlaybackInterruptions(
        audioManager = audioManager,
        mainExecutor = ContextCompat.getMainExecutor(context),
        sendspinManager = sendspinManager,
        scope = scope,
        isAutomotive = isAutomotive,
        freeze = outputFreeze,
        playback = interruptedPlayback,
    )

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
                    if (newRoute.isExternal) routeLossHold.release("route returned to $newRoute")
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
        // this. Checked on every call, because the route may have reached the external sink in an
        // earlier call that the gain's reading lagged behind.
        if (newRoute.isExternal) interruptions.onSinkReturned()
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

    private val routeLossHold = RouteLossHold(
        scope = scope,
        sendspinManager = sendspinManager,
        freeze = outputFreeze,
        sinkIsBack = { resolveOutputRoute().isExternal },
        // No device callback reported the return, so currentRoute still
        // reads SPEAKER; this runs the relock for the route we are on.
        onSinkBackUnreported = ::checkRouteChange,
    )

    private fun holdForRouteLoss(source: String) {
        if (sendspinPlayerId == null || routeLossHold.isPending) return
        // The device being lost, remembered only when the listener wanted playback: its return
        // may resume what it interrupted. Read now, while the identity still names it.
        val lostSink = currentBtSinkIdentity.takeIf { _userIntent.value }
        val pausesAtHold = listenerPauseGeneration
        routeLossHold.begin(source) { onRouteLossConfirmed(lostSink, pausesAtHold) }
    }

    private fun onRouteLossConfirmed(lostSink: String?, pausesAtHold: Long) {
        if (interruptions.keepsResumeAfterSinkLoss()) {
            // An interruption already paused playback, so there is nothing to stop.
            Log.i(TAG, "External sink still gone during an interruption: the focus gain decides")
            applyRouteTiming(OutputRoute.SPEAKER)
            routeLossHold.restoreOutput()
            volumeCoordinator.onRouteChanged()
            return
        }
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
        routeLossHold.restoreOutput()
    }

    /**
     * Drop the listener's intent to play, and with it any start owed to the next
     * audio-focus gain.
     *
     * Every stop except [pauseForTransientFocusLoss] is a decision to stay
     * stopped, so it has to clear the owed resume as well. Clearing only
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
        interruptions.cancelOwedResume()
    }

    private fun pauseForRouteLoss(lostSink: String?) {
        val id = sendspinPlayerId ?: return
        // Silence locally first (mute + freeze) so the brief window before the
        // pause lands cannot leak audio to the phone speaker. pauseAudio() stops
        // the native output immediately, so it is safe to clear the freeze/mute
        // right after, leaving a clean paused stream.
        sendspinManager.setMuted(true)
        outputFreeze.freeze(OutputFreeze.Reason.ROUTE_LOSS)
        Log.i(TAG, "External sink lost -> clean pause (resume ticket: ${identityForm(lostSink)})")
        abandonPlaybackIntent()
        resumeTicket = lostSink
        sendspinManager.pauseAudio()
        outputFreeze.release(OutputFreeze.Reason.ROUTE_LOSS)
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
                playerId != sendspinPlayerId || interruptions.mayPlay()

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
            interruptions.holdsFocus && pauseOwedToServer == null && !listenerPausedWithMaDown()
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

        interruptions.start()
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
                    interruptions.forgetOwedResume()
                    pendingTransport.value = PendingTransportPolicy.afterLocalPlay(SystemClock.elapsedRealtime())
                    clearPauseOwedToServer("play")
                    if (!interruptions.mayPlay()) return@collect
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
                    if (interruptions.pauseIsListenerDecision(intent.cause)) {
                        interruptions.cancelOwedResume()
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
                .collect(interruptions::onPlayerSelected)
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
                    interruptions.takeFocus()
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
        reconnectReassertJob?.cancel()
        reconnectReassertJob = null
        interruptions.stop()
        routeLossHold.stop()
        reconnectJob?.cancel()
        reconnectJob = null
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
        outputFreeze.clear()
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
        interruptions.forgetOwedResume()
        if (!interruptions.mayPlay()) return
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
            if (interruptions.isInActiveCall()) {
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
        if (!interruptions.pauseIsListenerDecision(cause)) {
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
            interruptions.forgetOwedResume()
            if (!interruptions.mayPlay()) return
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
     * Settle audio focus for a stream that is starting, and release or hold the
     * output accordingly.
     *
     * Both halves matter. A grant has to release the output, which configure()
     * left paused, or playback the server started stays silent. A refusal has to
     * keep it paused, or the same stream plays over whatever owns the output.
     */
    private fun settleFocusForStreamStart() {
        val outcome = interruptions.onStreamStart(
            pauseOwedToServer = pauseOwedToServer != null,
            listenerPausedWithMaDown = listenerPausedWithMaDown(),
        )
        when (outcome) {
            AudioFocusPolicy.StreamStart.PLAY ->
                sendspinManager.resumeAudio()
            AudioFocusPolicy.StreamStart.WAIT_FOR_GAIN -> {
                Log.i(TAG, "Stream started while the focus grant is delayed: silent until it arrives")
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
