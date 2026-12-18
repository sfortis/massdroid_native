package net.asksakis.massdroidv2.service

import net.asksakis.massdroidv2.playback.SendspinAudioController
import net.asksakis.massdroidv2.playback.LocalPlayingPolicy
import net.asksakis.massdroidv2.playback.MediaKeyRoutePolicy
import net.asksakis.massdroidv2.domain.car.CarNowPlayingLinks

import android.app.PendingIntent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.asksakis.massdroidv2.auto.AaMetrics
import net.asksakis.massdroidv2.auto.AaProjectionObserver
import net.asksakis.massdroidv2.data.sendspin.SendspinManager
import net.asksakis.massdroidv2.data.sendspin.SendspinState
import net.asksakis.massdroidv2.data.sendspin.SyncState
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.player.ExternalSkipMode
import net.asksakis.massdroidv2.domain.player.externalSeekModeApplies
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlaybackIntentCause
import net.asksakis.massdroidv2.domain.repository.PlaybackPosition
import net.asksakis.massdroidv2.domain.repository.PlayerSelectionLock
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.player.TransportCommand
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Opted in for the whole class, for the same reason as the browse controller beside it:
 * a Media3 player and session are built almost entirely from APIs the library marks
 * unstable.
 */
@OptIn(UnstableApi::class)
class AndroidAutoController(
    private val service: MediaLibraryService,
    private val scope: CoroutineScope,
    private val playerRepository: PlayerRepository,
    private val musicRepository: MusicRepository,
    private val wsClient: MaWebSocketClient,
    private val sendspinManager: SendspinManager,
    private val sendspinPlayerId: () -> String?,
    private val isSendspinActive: () -> Boolean,
    private val sendspinController: () -> SendspinAudioController?,
    private val shouldRouteToSendspin: () -> Boolean,
    private val activePlayerId: () -> String?,
    private val volumeKeyController: net.asksakis.massdroidv2.domain.player.VolumeKeyController,
    private val onPlaybackStopped: (String) -> Unit,
    private val trackedBrowsePaths: () -> Set<String>,
    /**
     * Car only: true while there are no saved credentials. The car then shows the Sign in
     * prompt and an empty now playing instead of the last track of the account it signed out of.
     */
    private val signedOut: Flow<Boolean> = flowOf(false),
    /** Car only: called on a sign out, after the session shows the Sign in prompt. */
    private val onSignedOut: () -> Unit = {},
    /** The external skip setting (#94), for the repeat mode the session reports. */
    private val externalSkipMode: Flow<ExternalSkipMode> = flowOf(ExternalSkipMode.DEFAULT),
) {
    private val carSignInPrompt = if (net.asksakis.massdroidv2.BuildConfig.IS_AUTOMOTIVE) CarSignInPrompt(service) else null
    private var session: MediaLibraryService.MediaLibrarySession? = null
    private var remotePlayer: RemoteControlPlayer? = null
    /** The session's application thread: the session player is built on the main looper. */
    private val mainHandler = Handler(Looper.getMainLooper())
    private var aaProjectionObserver: AaProjectionObserver? = null
    private val isAaProjecting = MutableStateFlow(false)

    // Source-of-truth flows that feed the master combine. All side-channel
    // updates (artwork download, queue fetch, AA-initiated volume tap) write
    // into these instead of pushing to remotePlayer directly. The single
    // master observer in observeAaState() consumes them coherently.
    private val artworkData = MutableStateFlow<LoadedArtwork?>(null)
    private val queueSnapshot = MutableStateFlow(AutoQueueSnapshot.Empty)
    /**
     * AA-originated optimistic volume bump: (volume, expiresAtMs). The
     * combine prefers this value over the server-reported volume until
     * expiresAtMs has elapsed, so the AA slider doesn't snap back during the
     * MA round-trip.
     */
    private val volumeOverride = MutableStateFlow<Pair<Int, Long>?>(null)

    /**
     * [signedOut] as the combine in observeAaState sees it. Only observeCarSignIn writes it, so
     * the combine reacts to a sign in or a sign out at the point that collector chooses, after the
     * prompt has been set or cleared. A second subscription to [signedOut] would run in no fixed
     * order against that collector.
     */
    private val shownSignedOut = MutableStateFlow(false)

    private var cachedArtworkKey: String? = null
    // The last AaCompleteState we applied, so the master observer can diff
    // and dispatch only the channel that actually changed (playback / queue /
    // media buttons). Mutated only inside the combine collector — single
    // coroutine, no synchronization needed.
    private var lastAaState: AaCompleteState? = null
    @Volatile private var lastPlaybackSnapshot: AutoPlaybackSnapshot = AutoPlaybackSnapshot.Empty

    fun start(libraryCallback: MediaLibraryService.MediaLibrarySession.Callback) {
        remotePlayer = createRemotePlayer()
        createMediaSession(libraryCallback)
        observeProjection()
        observeAaState()
        observePosition()
        observeServerPositionUpdates()
        observeQueueItems()
        observeWsForBrowseInvalidation()
        observeCarSignIn()
    }

    /** Called from the session's onPostConnect. */
    fun onControllerConnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
        carSignInPrompt?.onConnected(session, controller)
    }

    /** Car only: true while there are no saved credentials, read by the browse tree. */
    fun isCarSignedOut(): Boolean = carSignInPrompt?.isSignedOut == true

    fun getSession(): MediaLibraryService.MediaLibrarySession? = session

    fun stop() {
        remotePlayer?.release()
        remotePlayer = null
        session?.release()
        session = null
        aaProjectionObserver = null
    }

    fun onSendspinTargetChanged(reason: String) {
        updateSendspinSelectionLock(reason)
    }

    fun onSendspinActive(reason: String) {
        updateSendspinSelectionLock(reason)
    }

    fun onSendspinInactive(reason: String) {
        updateSendspinSelectionLock(reason)
    }

    fun handleCustomCommand(action: String): Boolean {
        return when (action) {
            AndroidAutoMediaCommands.ACTION_TOGGLE_FAVORITE -> {
                toggleFavorite()
                true
            }
            AndroidAutoMediaCommands.ACTION_TOGGLE_SHUFFLE -> {
                toggleShuffle()
                true
            }
            else -> false
        }
    }

    private fun observeProjection() {
        val observer = AaProjectionObserver(service.applicationContext)
        aaProjectionObserver = observer
        scope.launch {
            observer.isProjecting.collect { projecting ->
                isAaProjecting.value = projecting
                updateSendspinSelectionLock(if (projecting) "projection_started" else "projection_stopped")
            }
        }
    }

    /**
     * When the WS connection transitions to Connected, fire notifyChildrenChanged
     * for every browse path the AA host has queried or subscribed to. This fixes
     * the cold-start race: AA binds and queries onGetChildren before the WS has
     * authed with MA, so musicRepository returns empty lists and AA caches them.
     * Without this re-broadcast, the user sees empty tabs until force-stop.
     *
     * Pattern: map to Connected-or-not, distinctUntilChanged, filter for the
     * positive edge only. Fires once per Disconnected/Error/Connecting → Connected
     * transition, including the initial transition when AA may have arrived before
     * the WS. Empty tracked-paths set is harmless (no notifies fired).
     */
    private fun observeWsForBrowseInvalidation() {
        scope.launch {
            wsClient.connectionState
                .map { it is ConnectionState.Connected }
                .distinctUntilChanged()
                .filter { it }
                .collect { invalidateBrowsePaths("WS connected") }
        }
    }

    /**
     * Car: shows the Sign in prompt while there are no saved credentials and clears it once a
     * sign-in has saved its token. Both edges also invalidate the browse tree. A sign out would
     * otherwise leave the tree cached from the account that signed out. A sign in saves its token
     * only after the connection is up, so the media center can ask again in between, while the
     * tabs are still empty, and nothing else would make it ask once more.
     *
     * The order matters on both edges. While the session carries a playback exception, Media3
     * 1.8.1 keeps the platform session's metadata and queue as they were
     * (MediaSessionLegacyStub.skipLegacySessionPlaybackStateUpdates), and clearing the exception
     * re-sends neither. The player's own listener hands a change to the platform session at once
     * (dispatchRemoteControllerTaskToLegacyStub). So a sign out empties now playing before it
     * sets the error, and a sign in clears the error before the real state is applied. Recheck
     * both on a Media3 bump.
     */
    private fun observeCarSignIn() {
        val prompt = carSignInPrompt ?: return
        scope.launch {
            signedOut.collect { out ->
                val s = session ?: return@collect
                if (out) {
                    showNothingPlaying()
                    prompt.update(s, signedOut = true)
                    shownSignedOut.value = true
                    onSignedOut()
                    invalidateBrowsePaths("Signed out")
                } else {
                    prompt.update(s, signedOut = false)
                    shownSignedOut.value = false
                    invalidateBrowsePaths("Signed in")
                }
            }
        }
    }

    // The same empty state the combine in observeAaState produces while signed out, applied here
    // before the error is set; the combine's own Empty that follows is then no change. Both run on
    // the main thread.
    private fun showNothingPlaying() {
        updateArtwork(null)
        applyAaState(lastAaState, AaCompleteState.Empty)
        lastAaState = AaCompleteState.Empty
        lastPlaybackSnapshot = AaCompleteState.Empty.playback
    }

    private fun invalidateBrowsePaths(reason: String) {
        val paths = trackedBrowsePaths()
        if (paths.isEmpty()) return
        val s = session ?: return
        Log.d(TAG, "$reason, invalidating ${paths.size} AA browse paths: ${paths.joinToString()}")
        paths.forEach { parentId ->
            s.notifyChildrenChanged(parentId, Int.MAX_VALUE, null)
        }
    }

    private fun updateSendspinSelectionLock(reason: String) {
        val target = sendspinPlayerId()
        // Phone/TV: lock selection to Sendspin only while Android Auto is
        // projecting (so car transport can't leak to a remote player). Car
        // (AAOS native): there is no projection signal and Sendspin is the only
        // player, so lock it permanently whenever it is active.
        val shouldLock = (net.asksakis.massdroidv2.BuildConfig.IS_AUTOMOTIVE || isAaProjecting.value) &&
            isSendspinActive() && target != null
        val currentLock = playerRepository.selectionLock.value
        when {
            shouldLock && currentLock?.playerId != target -> {
                playerRepository.setSelectionLock(PlayerSelectionLock(target, "android_auto:$reason"))
            }
            !shouldLock && currentLock?.reason?.startsWith("android_auto:") == true -> {
                playerRepository.setSelectionLock(null)
            }
        }
    }

    /**
     * Route a transport request the way every external controller's is routed: to the
     * phone's own output while Sendspin is the active output, otherwise to the selected
     * player. The widget comes in here so it can never pick a different target.
     */
    /**
     * Run one transport command for an external controller.
     *
     * These are the only calls the car head unit, the watch and the widget make,
     * and they reach a repository that throws when the socket is down. The scope
     * they run in belongs to [PlaybackService] and carries no exception handler,
     * so an uncaught failure here takes the whole service with it. There is also
     * nothing useful to do about one: the controller has already drawn its own
     * button state and the next server echo corrects it.
     */
    private fun transport(what: String, block: suspend () -> Unit) {
        scope.launch {
            runCatching { block() }
                .onFailure { Log.w(TAG, "$what failed: ${it.message}") }
        }
    }

    /**
     * Whether a transport command goes to the phone's own Sendspin player instead of the selected
     * one. Besides the coordinator's Bluetooth rule, a command from the Android Auto host goes there
     * whenever Sendspin is up. The selection lock says the same once projection is seen, but
     * CarConnection reports projection asynchronously: Android Auto's autoplay on connect arrived
     * 60 ms before the lock and started the previously selected cast group at home (2026-10-14).
     * Must run on the application thread, inside the request, like every player callback.
     */
    private fun routeToSendspin(): Boolean {
        if (shouldRouteToSendspin()) return true
        val sendspinId = sendspinPlayerId() ?: return false
        return requestFromCarHost() && isSendspinActive() &&
            playerRepository.selectedPlayer.value?.playerId != sendspinId
    }

    private fun requestFromCarHost(): Boolean =
        session?.controllerForCurrentRequest?.packageName in MediaKeyRoutePolicy.CAR_HOST_PACKAGES

    fun dispatchTransport(command: TransportCommand) {
        val sendspin = if (routeToSendspin()) sendspinController() else null
        when (command) {
            TransportCommand.PLAY_PAUSE -> {
                if (sendspin != null) return sendspin.handlePlay()
                val id = activePlayerId() ?: return
                transport("playPause") { playerRepository.playPause(id) }
            }
            TransportCommand.NEXT -> {
                if (sendspin != null) return sendspin.handleNext()
                val id = activePlayerId() ?: return
                transport("next") { playerRepository.externalSkip(id, forward = true) }
            }
            TransportCommand.PREVIOUS -> {
                if (sendspin != null) return sendspin.handlePrev()
                val id = activePlayerId() ?: return
                transport("previous") { playerRepository.externalSkip(id, forward = false) }
            }
        }
    }

    private fun createRemotePlayer(): RemoteControlPlayer {
        return RemoteControlPlayer(
            Looper.getMainLooper(),
            onPlay = {
                if (routeToSendspin()) {
                    sendspinController()?.handlePlay()
                } else {
                    val id = activePlayerId() ?: return@RemoteControlPlayer
                    transport("play") { playerRepository.play(id) }
                }
            },
            onPause = {
                val cause = sessionPauseCause()
                if (routeToSendspin()) {
                    sendspinController()?.handlePause(cause)
                } else {
                    val id = activePlayerId() ?: return@RemoteControlPlayer
                    transport("pause") { playerRepository.pause(id, cause) }
                }
            },
            onNext = { dispatchTransport(TransportCommand.NEXT) },
            onPrevious = { dispatchTransport(TransportCommand.PREVIOUS) },
            onSeekToMediaItem = { mediaItemIndex ->
                playQueueIndex(mediaItemIndex, reason = "seek_to_media_item")
            },
            onSeek = { positionMs ->
                remotePlayer?.publishPosition(positionMs)
                val id = if (routeToSendspin()) sendspinPlayerId() else activePlayerId()
                id ?: return@RemoteControlPlayer
                transport("seek") { playerRepository.seek(id, positionMs / 1000.0) }
            },
            // An active REMOTE-volume session captures the hardware rocker
            // system-wide, so these fire whenever the app is not in front - the
            // same presses MainActivity handles when it is. They therefore go
            // through the same controller: it owns the step, the group vs player
            // command, the unmute and the pacing. This path once had its own
            // copy of all that and no pacing at all, which sent 18 group_volume
            // commands in 700 ms and dropped a group from 36 to 0.
            onVolumeUp = { noteVolume(volumeKeyController.step(up = true)) },
            onVolumeDown = { noteVolume(volumeKeyController.step(up = false)) },
            onVolumeSet = { volume -> noteVolume(volumeKeyController.setLevel(volume)) },
            commandSource = ::currentCommandSource,
        )
    }

    /**
     * The sender of a media key that Media3 is running on the session player. Media3 runs such a
     * key as its media notification controller, so without this a watch's pause would read as
     * the notification's. Set before the key's command runs, in the same main-thread message, and
     * cleared by a message posted behind it, so it cannot reach a later request.
     */
    private var mediaKeySource: String? = null

    fun noteMediaKeySource(sourcePackage: String) {
        mediaKeySource = sourcePackage
        mainHandler.post { mediaKeySource = null }
    }

    /** The cause a session pause carries, see [MediaKeyRoutePolicy.pauseCause]. */
    private fun sessionPauseCause(): PlaybackIntentCause = MediaKeyRoutePolicy.pauseCause(currentCommandSource())

    /** Who sent the session command being handled, see [MediaKeyRoutePolicy.commandSource]. */
    private fun currentCommandSource(): String? {
        val session = session ?: return null
        val controller = session.controllerForCurrentRequest ?: return null
        return MediaKeyRoutePolicy.commandSource(
            isNotificationController = session.isMediaNotificationController(controller),
            controllerPackage = controller.packageName,
            mediaKeySource = mediaKeySource
        )
    }

    /**
     * Optimistic AA-side update: bump the override flow so the master combine
     * emits with the new value and the AA/MediaSession device volume settles
     * immediately. The MA echo arrives via PLAYER_UPDATED and takes over once
     * the override expires. Null means there was no player to act on.
     */
    private fun noteVolume(level: Int?) {
        val volume = level ?: return
        volumeOverride.value = volume to (System.currentTimeMillis() + VOLUME_OVERRIDE_MS)
    }

    private fun playQueueIndex(index: Int, reason: String) {
        if (index < 0) return
        // An audiobook is ONE queue item; its AA "queue rows" are chapters, so a
        // row tap is a chapter selection, not a queue-index jump. A raw
        // play_media index on the single item bypasses the discontinuity signal
        // and wedges the Sendspin gate (same class as the next/previous freeze).
        // Route it to a seek (which emits the SEEK discontinuity itself and gets
        // a fresh stream), consistent with PlayerRepositoryImpl.audiobookChapterSkip.
        val track = playerRepository.queueState.value?.currentItem?.track
        if (track?.mediaType == MediaType.AUDIOBOOK) {
            val target = track.chapters.getOrNull(index) ?: return
            val id = if (routeToSendspin()) sendspinPlayerId() else activePlayerId()
            id ?: return
            scope.launch {
                try {
                    playerRepository.seek(id, target.start)
                } catch (e: Exception) {
                    Log.e(TAG, "AA chapter seek failed: index=$index start=${target.start}", e)
                }
            }
            return
        }
        val queueState = playerRepository.queueState.value ?: return
        // Warn Sendspin of the discontinuity whenever it is the active output
        // (directly selected OR BT-routed), not only when it is the selected
        // player — otherwise a routed queue jump leaves the gate un-warned.
        if (isSendspinActive() &&
            (routeToSendspin() || playerRepository.selectedPlayer.value?.playerId == sendspinPlayerId())
        ) {
            sendspinManager.expectDiscontinuity(reason)
        }
        scope.launch(Dispatchers.IO) {
            try {
                musicRepository.playQueueIndex(queueState.queueId, index)
            } catch (e: Exception) {
                Log.e(TAG, "AA playQueueIndex failed: queue=${queueState.queueId} index=$index", e)
            }
        }
    }

    private fun createMediaSession(libraryCallback: MediaLibraryService.MediaLibrarySession.Callback) {
        // The session activity is the "open the app" target of the now-playing surface and the dock.
        val pendingIntent = PendingIntent.getActivity(
            service,
            0,
            carOrPhoneLaunchIntent(service),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        session = MediaLibraryService.MediaLibrarySession.Builder(service, remotePlayer!!, libraryCallback)
            .setSessionActivity(pendingIntent)
            .setBitmapLoader(SyncBitmapLoader())
            .setPeriodicPositionUpdateEnabled(false)
            .build()
        Log.d(TAG, "MediaLibrarySession created")
    }

    /**
     * Single source-of-truth observer for the AA host state. Combines every
     * input that affects what AA sees (selected player, queue structure,
     * Sendspin engine transitions, artwork, queue items list, optimistic
     * volume) into one coherent AaCompleteState. The collector diffs against
     * the previously applied state and dispatches only the channel that
     * actually changed: updatePlayback / updateQueue / setMediaButtonPreferences.
     *
     * Why a single observer: each side-channel push path used to produce its
     * own AA invalidate. On a track change three independent observers all
     * fired within ~100ms, triggering three gearhead state re-queries with
     * partially-stale snapshots and occasionally racing against artwork that
     * arrived asynchronously. Funnelling everything through one combine makes
     * artwork updates ride the same coroutine as state updates, naturally
     * coalesces simultaneous changes via distinctUntilChanged, and keeps
     * lastAaState consistent under a single mutator.
     *
     * Position is intentionally not part of this state — it changes at 2 Hz
     * via the local ticker and needs a different push policy (silent sync for
     * the ticker, invalidate for server-confirmed updates). It rides its own
     * dedicated observers below.
     */
    private fun observeAaState() {
        scope.launch {
            // The whole current track is compared, not only its uri: buildAaState reads its
            // title, artwork, favorite flag and chapters, and a change to any of them on the
            // same queue item (a Favorite tap, metadata arriving later) must reach the session.
            val structuralQueue = playerRepository.queueState.distinctUntilChanged { a, b ->
                a?.queueId == b?.queueId &&
                    a?.shuffleEnabled == b?.shuffleEnabled &&
                    a?.repeatMode == b?.repeatMode &&
                    a?.currentIndex == b?.currentIndex &&
                    a?.currentItem?.queueItemId == b?.currentItem?.queueItemId &&
                    a?.currentItem?.imageUrl == b?.currentItem?.imageUrl &&
                    a?.currentItem?.track == b?.currentItem?.track
            }
            combine(
                playerRepository.selectedPlayer,
                structuralQueue,
                sendspinManager.connectionState,
                sendspinManager.syncState,
                artworkData,
                queueSnapshot,
                volumeOverride,
                sendspinManager.streamActive,
                sendspinManager.localPausePending,
                shownSignedOut,
                externalSkipMode.distinctUntilChanged(),
            ) { values: Array<*> ->
                // Signed out, the car shows nothing playing. A missing player alone keeps the
                // last state instead, because it is also missing for a moment on every connect.
                if (values[9] as Boolean) return@combine AaCompleteState.Empty
                @Suppress("UNCHECKED_CAST")
                buildAaState(
                    player = values[0] as net.asksakis.massdroidv2.domain.model.Player?,
                    queue = values[1] as net.asksakis.massdroidv2.domain.model.QueueState?,
                    ssConn = values[2] as SendspinState,
                    ssSync = values[3] as SyncState,
                    artwork = values[4] as LoadedArtwork?,
                    queueEntries = values[5] as AutoQueueSnapshot,
                    volumeOv = values[6] as Pair<Int, Long>?,
                    ssStreamActive = values[7] as Boolean,
                    localPausePending = values[8] as Boolean,
                    skipMode = values[10] as ExternalSkipMode,
                )
            }
                .filterNotNull()
                .distinctUntilChanged()
                .collect { newState ->
                    if (!newState.playback.isPlaying) onPlaybackStopped("playback-stopped")
                    // Side-effect: start an artwork download when the source
                    // image URL changes. This writes back into artworkData,
                    // which re-enters the combine.
                    updateArtwork(newState.imageUrl)
                    applyAaState(lastAaState, newState)
                    lastAaState = newState
                    lastPlaybackSnapshot = newState.playback
                    clearExpiredVolumeOverride()
                }
        }
    }

    private fun buildAaState(
        player: net.asksakis.massdroidv2.domain.model.Player?,
        queue: net.asksakis.massdroidv2.domain.model.QueueState?,
        ssConn: SendspinState,
        ssSync: SyncState,
        artwork: LoadedArtwork?,
        queueEntries: AutoQueueSnapshot,
        volumeOv: Pair<Int, Long>?,
        ssStreamActive: Boolean,
        localPausePending: Boolean,
        skipMode: ExternalSkipMode,
    ): AaCompleteState? {
        player ?: return null
        val currentTrack = queue?.currentItem?.track
        val trackUri = currentTrack?.uri ?: player.currentMedia?.uri
        val currentIndex = queue?.currentIndex ?: 0
        val isSendspinSelected = player.playerId == sendspinPlayerId()
        // Audio actually flowing: for Sendspin we have engine-level truth
        // (STREAMING, or a stream held through a dropped connection while its
        // buffer plays, + (SYNCHRONIZED || HOLDOVER)); for remote MA players we
        // trust the server-reported PLAYING state. STATE_BUFFERING in
        // RemoteControlPlayer.getState() reads this to pause the AA bar
        // during seeks / track-changes / sync transitions and when a drop
        // outlasts the buffer.
        val audioFlowing = if (isSendspinSelected) {
            LocalPlayingPolicy.flowing(ssConn == SendspinState.STREAMING, ssStreamActive) &&
                (ssSync == SyncState.SYNCHRONIZED ||
                    ssSync == SyncState.HOLDOVER_PLAYING_FROM_BUFFER)
        } else {
            player.state == PlaybackState.PLAYING
        }
        // Report the group volume for a group (its own volume_level is null), so the
        // MediaSession/AA device-volume reads and the rocker base off the right value.
        val volumeLevel = effectiveVolume(player.groupVolume ?: player.volumeLevel, volumeOv)
        val imageUrl = currentTrack?.imageUrl ?: queue?.currentItem?.imageUrl ?: player.currentMedia?.imageUrl
        val links = CarNowPlayingLinks.forTrack(currentTrack)
        val playback = AutoPlaybackSnapshot(
            // A pause made here that MA has not confirmed yet: the server still says
            // PLAYING, but the phone is paused, which is not buffering.
            isPlaying = LocalPlayingPolicy.shownPlaying(
                serverPlaying = player.state == PlaybackState.PLAYING,
                localPlayerSelected = isSendspinSelected,
                localPausePending = localPausePending,
            ),
            audioFlowing = audioFlowing,
            queueItemId = queue?.currentItem?.queueItemId,
            trackUri = trackUri,
            title = currentTrack?.name ?: player.currentMedia?.title ?: "",
            artist = currentTrack?.artistNames ?: player.currentMedia?.artist ?: "",
            album = currentTrack?.albumName ?: player.currentMedia?.album ?: "",
            durationMs = ((currentTrack?.duration
                ?: queue?.currentItem?.duration
                ?: player.currentMedia?.duration
                ?: 0.0) * 1000).toLong(),
            currentIndex = currentIndex,
            // Only bytes fetched for the current image are used. The collector starts the next
            // download after this state is built, so on a track change the bytes still belong to
            // the previous track, and the car showed that cover under the new title (#84).
            artworkData = artwork?.takeIf { it.key == imageUrl?.toArtworkKey() }?.bytes,
            // Car only: give the AAOS media center a content:// artworkUri it can load
            // itself (it ignores artworkData). Phone/TV/AA stay on artworkData (null here).
            artworkUri = if (net.asksakis.massdroidv2.BuildConfig.IS_AUTOMOTIVE) {
                imageUrl?.let { carArtworkUri(service, it, CAR_ARTWORK_NOW_PLAYING_PX) }
            } else {
                null
            },
            volumeLevel = volumeLevel,
            isMuted = player.volumeMuted,
            isRemotePlayback = !isSendspinSelected,
            chapters = if (currentTrack?.mediaType == MediaType.AUDIOBOOK) currentTrack.chapters else emptyList(),
            albumLinkId = links.albumMediaId,
            artistLinkId = links.artistMediaId,
            // Whether a session next or previous will seek. externalSkip seeks only on the
            // selected player once its own queue has arrived, so the same gate applies here. On
            // the routeToSendspin path the press goes to the Sendspin player instead; when that
            // is not the selected player, externalSkip falls back to next or previous, and ALL
            // reported here only lets that press through on the last item.
            externalSeekMode = externalSeekModeApplies(
                playerRepository.currentItemOfPlayer(player.playerId)?.track?.mediaType,
                skipMode,
            ),
        )
        return AaCompleteState(
            playback = playback,
            queue = queueEntries,
            isFavorite = currentTrack?.favorite == true,
            shuffleEnabled = queue?.shuffleEnabled == true,
            imageUrl = imageUrl,
        )
    }

    private fun applyAaState(prev: AaCompleteState?, new: AaCompleteState) {
        val rp = remotePlayer ?: return
        val playbackChanged = prev?.playback != new.playback
        val trackChanged = prev?.playback?.trackUri != null &&
            (prev.playback.trackUri != new.playback.trackUri ||
                prev.playback.currentIndex != new.playback.currentIndex)
        if (playbackChanged) {
            val positionMs = if (trackChanged) 0L else currentPositionMs(new.playback)
            AaMetrics.traceUpdateState(
                positionMs = positionMs,
                isPlaying = new.playback.isPlaying,
                title = new.playback.title,
                queueId = new.queue.queueId,
            )
            rp.updatePlayback(new.playback, positionMs)
        }
        if (prev?.queue != new.queue) {
            rp.updateQueue(new.queue)
        }
        if (prev?.isFavorite != new.isFavorite || prev?.shuffleEnabled != new.shuffleEnabled) {
            session?.setMediaButtonPreferences(
                AndroidAutoMediaCommands.buttons(service, new.isFavorite, new.shuffleEnabled)
            )
        }
    }

    private fun effectiveVolume(serverVolume: Int, override: Pair<Int, Long>?): Int {
        if (override == null) return serverVolume
        // Pure read: an expired override is simply ignored. Clearing it is a side
        // effect that belongs in the collector (clearExpiredVolumeOverride), not
        // in this combine transform.
        if (System.currentTimeMillis() > override.second) return serverVolume
        return override.first
    }

    /** Clear an expired optimistic volume override so the combine re-settles to
     *  the server value. Runs in the state collector, never inside the mapper. */
    private fun clearExpiredVolumeOverride() {
        val ov = volumeOverride.value ?: return
        if (System.currentTimeMillis() > ov.second) volumeOverride.value = null
    }

    private fun toggleFavorite() {
        val track = playerRepository.queueState.value?.currentItem?.track ?: return
        val newFavorite = !track.favorite
        // Optimistic state push: update the source-of-truth favorite flag in
        // the repository — the master combine reads queueState.currentItem
        // and re-emits AaCompleteState with the new favorite, which flips the
        // media buttons via applyAaState. No direct session push from here.
        playerRepository.updateCurrentTrackFavorite(newFavorite)
        scope.launch(Dispatchers.IO) {
            try {
                // The item's own type: the current item can be an audiobook, not a track.
                musicRepository.setFavorite(track.uri, track.mediaType, track.itemId, newFavorite)
            } catch (e: Exception) {
                Log.w(TAG, "AA favorite toggle failed: ${e.message}")
                if (playerRepository.queueState.value?.currentItem?.track?.uri == track.uri) {
                    playerRepository.updateCurrentTrackFavorite(track.favorite)
                }
            }
        }
    }

    private fun toggleShuffle() {
        val queue = playerRepository.queueState.value ?: return
        val enabled = !queue.shuffleEnabled
        // Optimistic shuffle: master combine watches structuralQueue (which
        // includes shuffleEnabled). MA echo via QUEUE_UPDATED arrives shortly
        // and confirms / corrects. No direct session push here.
        scope.launch(Dispatchers.IO) {
            try {
                musicRepository.shuffleQueue(queue.queueId, enabled)
            } catch (e: Exception) {
                Log.w(TAG, "AA shuffle toggle failed: ${e.message}")
            }
        }
    }

    private fun observePosition() {
        scope.launch {
            playerRepository.playbackPosition.collect { position ->
                if (position == null || !position.matches(lastPlaybackSnapshot)) return@collect
                // Silent sync for every emission. This includes the 500ms local
                // interpolation ticker — we don't invalidate on these because
                // gearhead reacts to frequent invalidates by rebuilding the
                // queue (the original #20 regression). AA does its own 1x
                // interpolation; we just keep our internal positionMs aligned
                // so the next invalidate (from observeServerPositionUpdates or
                // observePlayback) carries the freshest value.
                remotePlayer?.syncPosition((position.position * 1000).toLong())
            }
        }
    }

    /**
     * Push AA invalidate on every server-confirmed position event
     * (QUEUE_TIME_UPDATED). These arrive only when MA actually broadcasts new
     * truth — seek, track-end clamp, normal forward progress (every 1-2s) —
     * not on the local 500ms interpolation ticker. That keeps the AA host's
     * progress bar synced to ground truth without flooding it with invalidates
     * that would re-trigger gearhead's queue rebuild.
     */
    private fun observeServerPositionUpdates() {
        scope.launch {
            playerRepository.serverPositionUpdates.collect { position ->
                if (!position.matches(lastPlaybackSnapshot)) return@collect
                remotePlayer?.publishPosition((position.position * 1000).toLong())
            }
        }
    }

    private fun currentPositionMs(snapshot: AutoPlaybackSnapshot): Long {
        val position = playerRepository.playbackPosition.value ?: return 0L
        if (!position.matches(snapshot)) return 0L
        return (position.position * 1000).toLong()
    }

    private fun PlaybackPosition.matches(snapshot: AutoPlaybackSnapshot): Boolean {
        val snapshotQueueItemId = snapshot.queueItemId
        if (!snapshotQueueItemId.isNullOrBlank() && !queueItemId.isNullOrBlank()) {
            return snapshotQueueItemId == queueItemId
        }
        val snapshotTrackUri = snapshot.trackUri
        if (!snapshotTrackUri.isNullOrBlank() && !trackUri.isNullOrBlank()) {
            return snapshotTrackUri == trackUri
        }
        return false
    }

    /**
     * Subscribe to the canonical queue-items snapshot owned by
     * `QueueItemsCoordinator` (exposed through
     * `PlayerRepository.queueItems`). The coordinator already debounces
     * the two upstream signals (`queueItemsChanged` and
     * `queueState.queueId`) and runs a single mutex-guarded
     * `player_queues/items` RPC per change, so AA just consumes that
     * shared result instead of issuing its own RPC.
     */
    private fun observeQueueItems() {
        scope.launch {
            playerRepository.queueItems
                .filterNotNull()
                .collectLatest { snapshot ->
                    if (snapshot.queueId != playerRepository.queueState.value?.queueId) {
                        Log.d(TAG, "Dropping stale queue items for ${snapshot.queueId}")
                        return@collectLatest
                    }
                    val entries = snapshot.items.map { qi ->
                        val art = qi.track?.imageUrl ?: qi.imageUrl
                        QueueEntry(
                            id = qi.queueItemId.toStableLongId(),
                            title = qi.track?.name ?: qi.name,
                            artist = qi.track?.artistNames ?: "",
                            album = qi.track?.albumName ?: "",
                            durationMs = ((qi.track?.duration ?: qi.duration) * 1000).toLong(),
                            artworkUri = art?.let { carArtworkUri(service, it) },
                        )
                    }
                    // Feed the queue snapshot into the master combine.
                    // applyAaState diffs and calls remotePlayer.updateQueue
                    // only if the queue actually changed structurally.
                    queueSnapshot.value = AutoQueueSnapshot(queueId = snapshot.queueId, entries = entries)
                    AaMetrics.traceUpdateQueue(snapshot.queueId, entries.size)
                    Log.d(TAG, "Queue updated: ${entries.size} items for ${snapshot.queueId}")
                }
        }
    }

    private fun updateArtwork(imageUrl: String?) {
        val artworkKey = imageUrl?.toArtworkKey()
        if (imageUrl != null && artworkKey != null && artworkKey != cachedArtworkKey) {
            cachedArtworkKey = artworkKey
            artworkData.value = null
            scope.launch(Dispatchers.IO) { downloadArtwork(imageUrl, artworkKey) }
        } else if (imageUrl == null && cachedArtworkKey != null) {
            cachedArtworkKey = null
            artworkData.value = null
        }
    }

    private suspend fun downloadArtwork(url: String, artworkKey: String) {
        try {
            val request = Request.Builder().url(url).build()
            val call = wsClient.getImageClient().newCall(request).apply {
                // Bound the blocking fetch so a slow/stuck image server cannot pin
                // this IO thread indefinitely on a track change.
                timeout().timeout(ARTWORK_FETCH_TIMEOUT_S, TimeUnit.SECONDS)
            }
            val rawBytes = call.execute().use { response ->
                if (response.isSuccessful) {
                    response.body?.bytes()
                } else {
                    // A refusal is an answer about the image, not a transport failure, and
                    // the two are diagnosed differently: an imageproxy 404 means the
                    // provider art could not be resolved, where an exception means the host
                    // was not reached. Music Assistant answers 404 with an empty body
                    // (verified), which the isEmpty() check below discarded without a word,
                    // so a server-side refusal produced no log line at all.
                    //
                    // The body also stops here rather than reaching resizeArtwork, which
                    // returns undecodable bytes unchanged: a reverse proxy that answers with
                    // an HTML error page would otherwise become the car's artwork.
                    Log.w(TAG, "Artwork rejected by server: HTTP ${response.code} for $url")
                    null
                }
            }
            if (rawBytes == null || rawBytes.isEmpty()) return
            val resized = resizeArtwork(rawBytes)
            // Feed artwork into the master combine. It re-emits with the new
            // bytes in AutoPlaybackSnapshot, applyAaState detects the change
            // (only the artwork differs) and calls updatePlayback once.
            // The check runs on Main with updateArtwork, so a download that finishes after a
            // newer track change cannot write, and a second download of the same image is
            // dropped.
            withContext(Dispatchers.Main) {
                if (artworkKey == cachedArtworkKey && artworkData.value?.key != artworkKey) {
                    artworkData.value = LoadedArtwork(artworkKey, resized)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Name the exception in the message, not only in the stack trace. Shared
            // logs are routinely trimmed to the single matching line, and without the
            // type an unreachable host, a TLS rejection and a timeout all read the
            // same, which is what made the first report of this unactionable.
            Log.e(TAG, "Artwork download failed (${e.javaClass.simpleName}: ${e.message}): $url", e)
        }
    }

    private fun String.toArtworkKey(): String {
        val uri = runCatching { Uri.parse(this) }.getOrNull() ?: return this
        if (uri.lastPathSegment == "imageproxy") {
            uri.getQueryParameter("path")
                ?.decodeRepeatedly()
                ?.takeIf { it.isNotBlank() }
                ?.let { return it }
        }
        return this
    }

    private fun String.decodeRepeatedly(maxPasses: Int = 3): String {
        var value = this
        repeat(maxPasses) {
            val decoded = Uri.decode(value)
            if (decoded == value) return value
            value = decoded
        }
        return value
    }

    private fun resizeArtwork(rawBytes: ByteArray, maxSize: Int = 320): ByteArray {
        val original = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return rawBytes
        val scale = maxSize.toFloat() / maxOf(original.width, original.height)
        if (scale >= 1f) {
            original.recycle()
            return rawBytes
        }
        val scaled = Bitmap.createScaledBitmap(
            original,
            (original.width * scale).toInt(),
            (original.height * scale).toInt(),
            true
        )
        original.recycle()
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 75, out)
        scaled.recycle()
        return out.toByteArray()
    }

    private companion object {
        private const val TAG = "AndroidAutoController"
        // MA-volume units added/removed per hardware-rocker press. Independent of
        // the device-volume mapping (now 1:1 with MA), so it can be tuned freely.
        private const val VOLUME_OVERRIDE_MS = 15_000L
        private const val ARTWORK_FETCH_TIMEOUT_S = 8L
    }

    /**
     * The complete AA host state, computed coherently from all input flows
     * in observeAaState(). applyAaState() diffs successive emissions and
     * dispatches only the channel that actually changed.
     */
    private data class AaCompleteState(
        val playback: AutoPlaybackSnapshot,
        val queue: AutoQueueSnapshot,
        val isFavorite: Boolean,
        val shuffleEnabled: Boolean,
        /** Source image URL for the current track; used by updateArtwork(). */
        val imageUrl: String?,
    ) {
        companion object {
            val Empty = AaCompleteState(
                playback = AutoPlaybackSnapshot.Empty,
                queue = AutoQueueSnapshot.Empty,
                isFavorite = false,
                shuffleEnabled = false,
                imageUrl = null,
            )
        }
    }

    /** Downloaded artwork, with the key of the image it was fetched for. */
    private class LoadedArtwork(val key: String, val bytes: ByteArray)
}
