package net.asksakis.massdroidv2.data.repository

import net.asksakis.massdroidv2.domain.model.indexAt
import kotlinx.coroutines.flow.filterNotNull
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import net.asksakis.massdroidv2.data.websocket.*
import net.asksakis.massdroidv2.data.image.ImageUrlResolver
import net.asksakis.massdroidv2.domain.model.*
import net.asksakis.massdroidv2.data.musicbrainz.MusicBrainzGenreResolver
import net.asksakis.massdroidv2.data.repository.queue.QueueItemsCoordinator
import net.asksakis.massdroidv2.domain.model.QueueItemsSnapshot
import net.asksakis.massdroidv2.domain.player.clampSeekPosition
import net.asksakis.massdroidv2.domain.player.ExternalSkipAction
import net.asksakis.massdroidv2.domain.player.externalSkipAction
import net.asksakis.massdroidv2.domain.repository.CommandNotSentException
import net.asksakis.massdroidv2.domain.repository.LocalPlaybackGate
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.PlaybackIntent
import net.asksakis.massdroidv2.domain.repository.PlaybackIntentCause
import net.asksakis.massdroidv2.domain.repository.PlaybackPosition
import net.asksakis.massdroidv2.domain.repository.PlayerDiscontinuityCommand
import net.asksakis.massdroidv2.domain.repository.PlayerSelectionLock
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.QueuePosition
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import net.asksakis.massdroidv2.util.tryOrElse
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlayerRepositoryImpl @Inject constructor(
    private val wsClient: MaWebSocketClient,
    private val imageResolver: net.asksakis.massdroidv2.data.image.ImageUrlResolver,
    private val json: Json,
    private val playHistoryRepository: PlayHistoryRepository,
    private val settingsRepository: SettingsRepository,
    private val smartListeningRepository: SmartListeningRepository,
    private val musicBrainzGenreResolver: MusicBrainzGenreResolver,
    private val sessionEventBus: SessionEventBus,
    private val queueItemsCoordinator: QueueItemsCoordinator,
) : PlayerRepository {

    companion object {
        private const val TAG = "PlayerRepo"
        // MA RPC error code for "no more tracks available" (queue exhausted).
        private const val NO_MORE_TRACKS_CODE = 11
        /**
         * How long after a pause command a second one counts as the same
         * interruption rather than a new decision. Long enough to cover the
         * handlers a single event wakes (42 ms apart in the field), short enough
         * that a listener pressing pause again is never swallowed.
         */
        private const val PAUSE_BURST_WINDOW_MS = 500L
        private const val RECONNECT_QUEUE_REFRESH_ATTEMPTS = 3
        private const val RECONNECT_QUEUE_REFRESH_DELAY_MS = 450L
        // Debounce for the authoritative players/all resync after a burst of
        // PLAYER_ADDED/REMOVED events (e.g. an MA server restart re-registering
        // players one by one). Long enough to collapse the burst into one refresh.
        private const val PLAYER_RESYNC_DEBOUNCE_MS = 2_500L
        // Bounded wait for the saved player to (re)appear after a reconnect/reboot
        // before selecting it. players/all can return empty/partial while the
        // server is still registering players, which then arrive later (via a
        // players/all resync, PLAYER_ADDED, or PLAYER_UPDATED). A one-shot
        // "present?" check + PLAYER_ADDED-only deferral could leave the player
        // set-but-never-selected (ghost: selected id set, _selectedPlayer null,
        // queue coordinator never fetches). We wait for it to actually show up in
        // the player list, then select it for real.
        private const val PLAYER_RESTORE_WAIT_MS = 15_000L
        // Distance from the track end below which we still consider a seek
        // "into the track" rather than "to the end". 1.0 s is plenty:
        // playback always stops short of the very last sample anyway, and
        // float-rounding in the slider range can push values by ~0.2 s. MA
        // treats positions at/past duration as end-of-track and advances to
        // the next item instead of issuing a Sendspin stream/clear, so this
        // margin is what keeps the current track playing on a seek-to-end.
        private const val SEEK_END_MARGIN_S = 1.0
        // Audiobook chapter navigation (external transport controls). A press
        // already past this many seconds into the current chapter rewinds to
        // the chapter start instead of jumping to the previous chapter (matches
        // the in-app NowPlaying behavior).
        private const val PREVIOUS_CHAPTER_RESTART_THRESHOLD_S = 3.0
        // A seek target counts as the base of the next external press for this long, or until
        // the reported position comes within PENDING_SEEK_CAUGHT_UP_S of it (#94).
        private const val PENDING_SEEK_TTL_MS = 3_000L
        private const val PENDING_SEEK_CAUGHT_UP_S = 1.5
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _players = MutableStateFlow<List<Player>>(emptyList())
    override val players: StateFlow<List<Player>> = _players.asStateFlow()

    private val _selectedPlayer = MutableStateFlow<Player?>(null)
    override val selectedPlayer: StateFlow<Player?> = _selectedPlayer.asStateFlow()

    private val _selectionLock = MutableStateFlow<PlayerSelectionLock?>(null)
    override val selectionLock: StateFlow<PlayerSelectionLock?> = _selectionLock.asStateFlow()

    private val _queueState = MutableStateFlow<QueueState?>(null)
    override val queueState: StateFlow<QueueState?> = _queueState.asStateFlow()

    private val _elapsedTime = MutableStateFlow(0.0)
    override val elapsedTime: StateFlow<Double> = _elapsedTime.asStateFlow()

    private val _playbackPosition = MutableStateFlow<PlaybackPosition?>(null)
    override val playbackPosition: StateFlow<PlaybackPosition?> = _playbackPosition.asStateFlow()

    private val _serverPositionUpdates = MutableSharedFlow<PlaybackPosition>(extraBufferCapacity = 4)
    override val serverPositionUpdates: SharedFlow<PlaybackPosition> = _serverPositionUpdates.asSharedFlow()

    private val _volumeOsd = MutableStateFlow<PlayerRepository.VolumeOsdState?>(null)
    override val volumeOsd: StateFlow<PlayerRepository.VolumeOsdState?> = _volumeOsd.asStateFlow()
    private var volumeOsdHideJob: Job? = null
    private val volumeOsdTokenCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val volumeOsdHideMs = 2500L

    override fun showVolumeOsd(playerName: String, volume: Int, isGroup: Boolean, isMuted: Boolean) {
        _volumeOsd.value = PlayerRepository.VolumeOsdState(
            playerName = playerName,
            volume = volume.coerceIn(0, 100),
            isGroup = isGroup,
            isMuted = isMuted,
            token = volumeOsdTokenCounter.incrementAndGet(),
        )
        volumeOsdHideJob?.cancel()
        volumeOsdHideJob = scope.launch {
            delay(volumeOsdHideMs)
            _volumeOsd.value = null
        }
    }

    private val _playbackIntent = MutableSharedFlow<PlaybackIntent>(extraBufferCapacity = 1)
    override val playbackIntent: SharedFlow<PlaybackIntent> = _playbackIntent.asSharedFlow()

    // Consulted before a play command reaches the server, so the local output can
    // settle audio focus first, and before a pause is retried. Null whenever that output
    // is not running.
    @Volatile
    private var localPlaybackGate: LocalPlaybackGate? = null

    // The latest play or pause issued for each player, so a retry of an older one is
    // dropped; see [PlayerCommandRetry].
    private val transportGenerations = ConcurrentHashMap<String, Long>()

    private val _queueItemsChanged = MutableSharedFlow<String>(extraBufferCapacity = 1)
    override val queueItemsChanged: SharedFlow<String> = _queueItemsChanged.asSharedFlow()

    private val _noPlayerSelectedEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val noPlayerSelectedEvent: SharedFlow<Unit> = _noPlayerSelectedEvent.asSharedFlow()

    private val _queueEndedEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val queueEndedEvent: SharedFlow<Unit> = _queueEndedEvent.asSharedFlow()

    private val _discontinuityCommands = MutableSharedFlow<PlayerDiscontinuityCommand>(extraBufferCapacity = 4)
    override val discontinuityCommands: SharedFlow<PlayerDiscontinuityCommand> = _discontinuityCommands.asSharedFlow()

    override fun signalDiscontinuity(playerId: String, kind: PlayerDiscontinuityCommand.Kind) {
        Log.d(TAG, "WS>>> discontinuity ${kind.name.lowercase()}($playerId)")
        playHistory.markManualTransition(effectiveQueueId(playerId) ?: playerId)
        _discontinuityCommands.tryEmit(PlayerDiscontinuityCommand(playerId, kind))
    }

    override fun requireSelectedPlayerId(): String? {
        val id = selectedPlayer.value?.playerId
        if (id == null) _noPlayerSelectedEvent.tryEmit(Unit)
        return id
    }

    @Volatile private var selectedPlayerId: String? = null

    /**
     * The id of the queue whose events/items belong to the selected player.
     *
     * When the selected player is a synced group member, the authoritative
     * queue/time events arrive under the GROUP queue id, not the member's, and
     * the member's OWN queue is stale (often stuck at end-of-track -> the seek
     * bar pins to the end, or a single leftover track shows instead of the
     * group's list).
     *
     * `active_source` is the authoritative field here: for a solo player it
     * equals its own id, and for a grouped member it is the active GROUP queue
     * id (verified against the server for both cast and ad-hoc sync groups).
     *
     * Fallback order matters. After `active_source`, prefer `active_group` (the
     * group-player id, which OWNS the active queue) over `synced_to`: in a cast/
     * universal group `synced_to` points at a member sync-LEADER whose OWN queue
     * is NOT the group queue, so using it would surface the wrong (often stale,
     * single-track) queue. `synced_to` is kept last as the ad-hoc-sync fallback
     * (there the leader's own queue IS the shared queue), and `id` covers solo.
     */
    private fun effectiveQueueId(playerId: String? = selectedPlayerId): String? {
        val id = playerId ?: return null
        val player = _players.value.find { it.playerId == id }
        return player?.activeSource?.takeIf { it.isNotEmpty() }
            ?: player?.activeGroup?.takeIf { it.isNotEmpty() }
            ?: player?.syncedTo?.takeIf { it.isNotEmpty() }
            ?: id
    }
    private val _awaitedPlayerId = MutableStateFlow<String?>(null)
    override val awaitedPlayerId: StateFlow<String?> = _awaitedPlayerId.asStateFlow()
    private var pendingRestoredPlayerId: String?
        get() = _awaitedPlayerId.value
        set(value) {
            _awaitedPlayerId.value = value
        }

    // Position tracking for smooth seek bar updates
    @Volatile private var positionBaseTime = 0.0
    @Volatile private var positionBaseTimestamp = 0L
    @Volatile private var isPlaying = false
    // Written from the QUEUE_UPDATED event collector, read from the ticker
    // coroutine — both on the multi-threaded IO pool — so it must be volatile to
    // match positionBaseTime/positionBaseTimestamp (the other position hot-path
    // fields) and avoid a stale clamp bound on a tick.
    @Volatile private var trackDuration = 0.0
    private var positionTickJob: Job? = null
    // Start and stop run from the event collector on IO and from queue refreshes on Main. Without
    // a lock two starts could each launch a job while only one was kept, and the lost one went
    // on publishing the position for the rest of the session, even after a disconnect. Declared
    // before the init blocks, which start collectors that can reach the ticker at once.
    private val tickerLock = Any()
    // In-flight saved-player restore await (see the Connected branch). Held so a
    // reconnect flap cancels the previous wait instead of stacking stale ones
    // that could re-select an out-of-date player.
    private var restoreSelectionJob: Job? = null
    private var favoriteOverride: Boolean? = null
    private var favoriteOverrideUri: String? = null

    /** The wall clock of the play history, which a test moves. */
    @VisibleForTesting
    internal var clock: () -> Long = System::currentTimeMillis

    private val generatedQueues = GeneratedQueues()
    private val libraryArtists = LibraryArtistUris(scope, playHistoryRepository)
    private val playGenres = PlayGenreResolver(wsClient, json, musicBrainzGenreResolver)
    private val playHistory: PlayHistoryRecorder = PlayHistoryRecorder(
        scope = scope,
        imageResolver = imageResolver,
        playHistoryRepository = playHistoryRepository,
        smartListeningRepository = smartListeningRepository,
        genres = playGenres,
        libraryArtists = libraryArtists,
        generatedQueues = generatedQueues,
        smartListeningEnabled = { smartListeningEnabledSnapshot },
        clock = { clock() },
        onTrackStarted = { queueId, track, artistUris ->
            blockedArtists.skipIfFiltered(queueId, track, artistUris, trigger = "queue_update")
        }
    )
    private val blockedArtists: BlockedArtistFilter = BlockedArtistFilter(
        scope = scope,
        wsClient = wsClient,
        settingsRepository = settingsRepository,
        smartListeningRepository = smartListeningRepository,
        queueItemsCoordinator = queueItemsCoordinator,
        generatedQueues = generatedQueues,
        libraryArtists = libraryArtists,
        queueState = queueState,
        smartListeningEnabled = { smartListeningEnabledSnapshot },
        selectedPlayerId = { selectedPlayerId },
        activeQueueId = { effectiveQueueId() },
        currentTrack = { queueId -> playHistory.current(queueId)?.track },
        skipToNext = { queueId -> playerCmd("next", queueId) }
    )

    // Debounced authoritative player resync. PLAYER_ADDED/REMOVED events carry
    // each player's can_group_with as of ITS registration; when players register
    // at staggered times (notably an MA server restart, where players re-appear
    // one by one), the cross-references are incomplete and the server does not
    // re-emit them. After the burst settles, one full players/all refresh rebuilds
    // authoritative can_group_with for everyone so the group/"sync with" sheet is
    // correct. Debounced so a registration storm triggers a single refresh.
    private var playerResyncJob: Job? = null
    @Volatile
    private var smartListeningEnabledSnapshot: Boolean = false

    override val queueItems: StateFlow<QueueItemsSnapshot?> get() = queueItemsCoordinator.queueItems

    override suspend fun refreshQueueItems(queueId: String) {
        queueItemsCoordinator.refresh(queueId)
    }

    init {
        // Wire the coordinator to our flows so it can run the single
        // debounced fetcher for every consumer that needs queue items.
        queueItemsCoordinator.bind(
            queueState = _queueState.asStateFlow(),
            queueItemsChanged = _queueItemsChanged.asSharedFlow(),
        )
        scope.launch { observeEvents() }
        scope.launch {
            sessionEventBus.resets.collect { resetForAccountSwitch() }
        }
        scope.launch {
            // A cached MusicBrainz answer turned out to name another artist: genres read
            // from it this session would write it straight back into the next play.
            musicBrainzGenreResolver.identityChanges.collect { playGenres.clear() }
        }
        scope.launch {
            settingsRepository.smartListeningEnabled.collect { enabled ->
                smartListeningEnabledSnapshot = enabled
            }
        }
        // A changed queue is cleaned from its new snapshot, not from the server's event: that
        // event comes before both the snapshot and the queue's new position, so a cleanup
        // started by it read the list that had just been replaced.
        scope.launch {
            queueItems.filterNotNull().collect { blockedArtists.requestCleanup(it.queueId, reason = "queue_items") }
        }
        scope.launch {
            smartListeningRepository.blockedArtistUris.collect { blocked ->
                blockedArtists.setBlocked(blocked)
                // Operate on the ACTIVE queue id. For a synced group member that
                // is the group queue, and the play history is keyed by it too;
                // using the member's own id here found nothing, so blocking an
                // artist while it played on a group never skipped the current
                // track (the queue purge below still cleaned the rest).
                val activeQueueId = effectiveQueueId() ?: return@collect
                val current = playHistory.current(activeQueueId)
                blockedArtists.skipIfFiltered(
                    queueId = activeQueueId,
                    track = current?.track,
                    artistUris = current?.artists?.map { it.first }.orEmpty(),
                    trigger = "blocked_update"
                )
                blockedArtists.requestCleanup(activeQueueId, reason = "blocked_update")
            }
        }
        scope.launch {
            wsClient.connectionState.collect { state ->
                when (state) {
                    is ConnectionState.Disconnected,
                    is ConnectionState.Connecting,
                    is ConnectionState.Error -> {
                        // Error covers the network-handover path: handleTransportChange()
                        // cancels the WS which fires onFailure → Error state. Without
                        // this branch, the position ticker keeps interpolating during
                        // the reconnect window and creates a visible "jump back" when
                        // the next QUEUE_TIME_UPDATED rebaselines after reconnect.
                        pendingRestoredPlayerId = selectedPlayerId
                        _players.value = emptyList()
                        resetPosition()
                        stopPositionTicker()
                        playHistory.clear()
                        playGenres.clear()
                        blockedArtists.reset()
                        generatedQueues.setAside()
                    }
                    is ConnectionState.Connected -> {
                        scope.launch { libraryArtists.fill() }
                        // Clear stale queue snapshot immediately after reconnect so the UI
                        // falls back to fresh player media instead of showing pre-restart data.
                        clearNowPlaying()
                        val restoredPlayerId = settingsRepository.selectedPlayerId.first()
                        pendingRestoredPlayerId = restoredPlayerId
                        selectedPlayerId = restoredPlayerId
                        refreshPlayers()
                        restoreSelectionJob?.cancel()
                        restoreSelectionJob = restoredPlayerId?.let { id ->
                            // Don't treat "not in _players yet" as final. After a
                            // (re)connect or server reboot, players/all can return an
                            // empty/partial list and the saved player then appears LATER
                            // by any of: a players/all resync populating the list with no
                            // per-player event, a PLAYER_ADDED (full reconnect / reboot
                            // re-registers from empty — the common path), or a
                            // PLAYER_UPDATED (quick "hello changed" reconnect). The old
                            // one-shot present-check + PLAYER_ADDED-only deferral missed
                            // the first two, leaving the player set-but-never-selected
                            // (ghost UI: _selectedPlayer null + queue never fetched, even
                            // though queueState/title stay live off selectedPlayerId).
                            // Waiting on the players list itself covers all three; the
                            // PLAYER_UPDATED consumer below is the belt-and-suspenders for
                            // the quick-reconnect case. selectPlayer fans out to
                            // refreshQueueForPlayerWithRetry.
                            scope.launch {
                                val appeared = withTimeoutOrNull(PLAYER_RESTORE_WAIT_MS) {
                                    players.first { list -> list.any { it.playerId == id } }
                                }
                                // Only while the selection is still the saved player: a player
                                // the user picked during the wait, or during refreshPlayers()
                                // above before this job existed, must keep the selection.
                                if (appeared != null && selectedPlayerId == id) {
                                    // Always through selectPlayer: refreshPlayers() has usually
                                    // filled _selectedPlayer by now, but the queue has not been
                                    // fetched, and skipping here left the position unanchored
                                    // until the next QUEUE_UPDATED (a cold open showed the wall
                                    // clock as the elapsed time). selectPlayer() itself skips the
                                    // work only when a queue snapshot is already present.
                                    selectPlayer(id)
                                    Log.d(TAG, "Restored saved player: $id")
                                } else if (appeared == null) {
                                    Log.d(TAG, "Restored player $id not present within ${PLAYER_RESTORE_WAIT_MS}ms")
                                }
                            }
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    /**
     * Wipes all per-account state. The default disconnect path intentionally
     * keeps the last selectedPlayer and queue snapshot around so the mini
     * player remains visible during a flap; that is wrong when the account
     * itself changes, because the cached entities belong to a different user.
     */
    private fun resetForAccountSwitch() {
        Log.d(TAG, "Session reset: dropping cached player and queue state")
        playerResyncJob?.cancel()
        playerResyncJob = null
        clearNowPlaying()
        selectedPlayerId = null
        pendingRestoredPlayerId = null
        positionBaseTime = 0.0
        positionBaseTimestamp = 0L
        isPlaying = false
        _players.value = emptyList()
        _selectedPlayer.value = null
        playHistory.clear()
        playGenres.clear()
        libraryArtists.clear()
        blockedArtists.reset()
        generatedQueues.clear()
        volumeOverride.clear()
    }

    private suspend fun observeEvents() {
        wsClient.events.collect { event ->
            when (event.event) {
                EventType.PLAYER_UPDATED -> {
                    val serverPlayer = event.data?.let {
                        json.decodeFromJsonElement<ServerPlayer>(it)
                    } ?: return@collect
                    // Use the cached queue-track image ONLY when it belongs to the
                    // track now playing. A PLAYER_UPDATED can arrive before the
                    // matching QUEUE_UPDATED refreshes the play history, so a blind
                    // cache read would pin the PREVIOUS track's art on the new
                    // track (fresh title/artist, stale image). Mismatch -> fall
                    // back to the player's own fresh image in toDomain.
                    val trackImg = playHistory.current(serverPlayer.playerId)
                        ?.takeIf { it.track.uri == serverPlayer.currentMedia?.uri }
                        ?.track?.imageUrl
                    var player = serverPlayer.toDomain(imageResolver, trackImg)
                    if (player.activeGroup != null || player.groupChilds.isNotEmpty()) {
                        Log.d(TAG, "Player ${player.displayName} group: activeGroup=${player.activeGroup} childs=${player.groupChilds}")
                    }
                    // Value-confirmation for THIS specific player's volume: while an
                    // optimistic override is pending, preserve the local value until
                    // the server echoes it back (then it has caught up - clear and
                    // accept its events again). A non-matching echo is stale and is
                    // suppressed regardless of how late it arrives. The cap clears a
                    // never-confirmed override (server clamp/group average). Other
                    // players' echoes still flow through (group fan-out to children).
                    volumeOverride[player.playerId]?.let { ov ->
                        val confirmed = player.volumeLevel == ov.value || player.groupVolume == ov.value
                        when {
                            // Cap reached: stop suppressing, accept the server value
                            // (covers a genuine clamp/group-average that never echoes
                            // the exact value).
                            System.currentTimeMillis() >= ov.capMs ->
                                volumeOverride.remove(player.playerId)
                            // Non-sticky (normal slider/HW change): a matching echo
                            // means the server caught up - clear and accept.
                            confirmed && !ov.sticky ->
                                volumeOverride.remove(player.playerId)
                            // Sticky (car-audio restore) holds the value until the cap
                            // even after a confirm, so a late/out-of-order stale echo
                            // (the pinned 100%) on the now-idle player can't bounce it
                            // back. Non-confirmed events are preserved regardless.
                            else -> {
                                val local = _players.value.firstOrNull { it.playerId == player.playerId }
                                if (local != null) {
                                    player = player.copy(
                                        volumeLevel = local.volumeLevel,
                                        groupVolume = local.groupVolume ?: player.groupVolume
                                    )
                                }
                            }
                        }
                    }
                    _players.update { list ->
                        list.map { if (it.playerId == player.playerId) player else it }
                    }
                    // A quick ("hello changed") reconnect re-announces an
                    // already-registered player via PLAYER_UPDATED rather than
                    // PLAYER_ADDED, so complete a pending saved-player restore here
                    // too. (Full reconnect / server reboot re-register from empty and
                    // come through PLAYER_ADDED; the bounded wait in the Connected
                    // branch covers a players/all resync with no per-player event.)
                    if (player.playerId == pendingRestoredPlayerId) {
                        selectPlayer(player.playerId)
                        pendingRestoredPlayerId = null
                        Log.d(TAG, "Restored saved player via update: ${player.playerId}")
                    }
                    if (player.playerId == selectedPlayerId) {
                        if (!player.available) {
                            Log.d(TAG, "Selected player became unavailable, deselecting: ${player.displayName}")
                            pendingRestoredPlayerId = player.playerId
                            selectedPlayerId = null
                            _selectedPlayer.value = null
                            clearNowPlaying()
                        } else {
                            _selectedPlayer.value = player
                            val wasPlaying = isPlaying
                            // Read before isPlaying changes: the position advances only while playing.
                            val shownPosition = interpolatedPosition()
                            isPlaying = player.state == PlaybackState.PLAYING
                            if (isPlaying && !wasPlaying) {
                                // Re-anchor to now so the ticker resumes from the
                                // paused position instead of adding the paused
                                // wall-clock gap (the base timestamp is frozen at
                                // the pre-pause update; without this the position
                                // jumps forward by the whole pause duration).
                                positionBaseTimestamp = System.currentTimeMillis()
                                startPositionTicker()
                            } else if (!isPlaying && wasPlaying) {
                                // Freeze where the bar stood. The base is the last server
                                // update, which MA 2.9+ sends rarely, so a resume from it moved
                                // the bar back by however long had passed since that update.
                                positionBaseTime = shownPosition
                                positionBaseTimestamp = System.currentTimeMillis()
                                stopPositionTicker()
                            }
                        }
                    }
                }
                EventType.PLAYER_ADDED -> {
                    Log.d(TAG, "PLAYER_ADDED event: objectId=${event.objectId}, hasData=${event.data != null}")
                    val serverPlayer = event.data?.let {
                        json.decodeFromJsonElement<ServerPlayer>(it)
                    } ?: return@collect
                    val player = serverPlayer.toDomain(imageResolver)
                    Log.d(TAG, "PLAYER_ADDED: ${player.displayName} (${player.playerId})")
                    _players.update { list ->
                        if (list.any { it.playerId == player.playerId }) {
                            list.map { if (it.playerId == player.playerId) player else it }
                        } else list + player
                    }
                    // Auto-select if this is the saved player and nothing is selected yet.
                    if (player.playerId == pendingRestoredPlayerId) {
                        // selectPlayer already fans out to refreshQueueForPlayerWithRetry
                        // inside its own scope.launch — no second call needed here.
                        selectPlayer(player.playerId)
                        pendingRestoredPlayerId = null
                        Log.d(TAG, "Auto-selected late-arriving player: ${player.displayName}")
                    }
                    scheduleAuthoritativePlayerResync()
                }
                EventType.PLAYER_REMOVED -> {
                    Log.d(TAG, "PLAYER_REMOVED event: ${event.objectId}")
                    val id = event.objectId ?: return@collect
                    _players.update { list -> list.filter { it.playerId != id } }
                    playHistory.forget(id)
                    blockedArtists.forget(id)
                    generatedQueues.forget(id)
                    if (selectedPlayerId == id) {
                        selectedPlayerId = null
                        _selectedPlayer.value = null
                        clearNowPlaying()
                        // Kept as the saved choice and restored when it comes back, like a
                        // player that went unavailable. MA removes and adds players again when a
                        // provider reloads; clearing the saved choice here lost it for good.
                        pendingRestoredPlayerId = id
                    }
                    scheduleAuthoritativePlayerResync()
                }
                EventType.QUEUE_UPDATED -> {
                    val serverQueue = event.data?.let {
                        json.decodeFromJsonElement<ServerQueue>(it)
                    } ?: return@collect

                    generatedQueues.observe(serverQueue)
                    // Play history: track all queues, not just selected
                    playHistory.onQueueUpdated(serverQueue)

                    if (serverQueue.queueId == effectiveQueueId()) {
                        val previousState = _queueState.value
                        var domainState = preserveCurrentAudioFormat(
                            previous = previousState,
                            incoming = serverQueue.toDomain(imageResolver)
                        )
                        val currentItemChanged = hasCurrentItemChanged(previousState, domainState)
                        // Apply favorite override if current track matches
                        val override = favoriteOverride
                        val overrideUri = favoriteOverrideUri
                        val currentUri = domainState.currentItem?.track?.uri
                        if (override != null && overrideUri != null && currentUri == overrideUri) {
                            domainState = domainState.copy(
                                currentItem = domainState.currentItem?.copy(
                                    track = domainState.currentItem.track?.copy(favorite = override)
                                )
                            )
                        } else {
                            favoriteOverride = null
                            favoriteOverrideUri = null
                        }
                        // On a track change, reset the displayed position BEFORE
                        // publishing the new queue state. Position (_elapsedTime) and
                        // duration (queueState.currentItem.duration) are separate
                        // flows; if the new — often shorter — duration emits while
                        // _elapsedTime still holds the previous track's end position,
                        // the UI flashes e.g. "9:54 / 4:11" for a frame. Resetting
                        // first makes the only possible transient "0:00 / old-duration"
                        // (harmless); updatePosition below re-publishes 0 consistently.
                        if (currentItemChanged) publishPosition(0.0)
                        _queueState.value = domainState
                        // The cleanup reads the queue after the playing item only. A jump back
                        // makes items upcoming again that it has not looked at.
                        if (previousState?.queueId == domainState.queueId &&
                            domainState.currentIndex < previousState.currentIndex
                        ) {
                            blockedArtists.requestCleanup(serverQueue.queueId, reason = "queue_moved_back")
                        }
                        trackDuration = serverQueue.currentItem?.duration ?: 0.0
                        // The server's elapsed is authoritative on a track change too.
                        // A new item does NOT reach us at 0: on a Sendspin group the
                        // QUEUE_UPDATED lands once the stream is already running, and
                        // the server reports several seconds in (5.8 s measured here,
                        // captured 86 ms before the event arrived). Anchoring to 0
                        // regardless started the ticker behind the real position, and
                        // the first QUEUE_TIME_UPDATED a second later jumped the seek
                        // bar forward by that gap.
                        val resolved = serverQueue.elapsedTime
                        // Translate the server-side capture timestamp into a
                        // local-monotonic value via the WS round-trip clock.
                        // Falls back to "now" when the server omits the field.
                        val capturedAtMs = serverQueue.elapsedTimeLastUpdated
                            ?.let { wsClient.serverWallSecondsToLocalMs(it) }
                            ?: System.currentTimeMillis()
                        Log.d(
                            "PosDbg",
                            "QUEUE_UPDATED ${serverQueue.queueId} itemChanged=$currentItemChanged " +
                                "serverElapsed=${serverQueue.elapsedTime} last_updated=${serverQueue.elapsedTimeLastUpdated} " +
                                "-> resolved=$resolved capturedAt=$capturedAtMs (prev=${_elapsedTime.value}) duration=$trackDuration"
                        )
                        updatePosition(
                            serverElapsed = resolved,
                            serverElapsedAtMs = capturedAtMs,
                            // Always (re)start the local ticker — startPositionTicker
                            // no-ops when not playing. MA 2.9 emits position updates
                            // very sparsely (no frequent queue_time_updated; verified
                            // none in 12 s of playback), so the ticker is the primary
                            // position driver. Leaving it stopped (the old behaviour)
                            // froze the position until the next sparse QUEUE_UPDATED,
                            // which can be a minute away.
                            startTicker = true
                        )
                    }
                }
                EventType.QUEUE_ITEMS_UPDATED -> {
                    val queueId = event.objectId ?: return@collect
                    if (queueId == effectiveQueueId()) {
                        _queueItemsChanged.tryEmit(queueId)
                    }
                }
                EventType.QUEUE_TIME_UPDATED -> {
                    if (event.objectId != effectiveQueueId()) return@collect
                    val elapsed = event.data?.jsonPrimitive?.doubleOrNull ?: return@collect
                    // Fires ~1/sec during playback; commented out to avoid logcat spam in debug.
                    // Log.d("PosDbg", "QUEUE_TIME_UPDATED ${event.objectId} elapsed=$elapsed (prev=${_elapsedTime.value})")
                    updatePosition(elapsed)
                }
            }
        }
    }

    /**
     * Update the local position model from a server event.
     *
     * @param serverElapsed the elapsed_time the server reports (seconds).
     * @param serverElapsedAtMs the local-monotonic timestamp (ms since boot
     *   epoch) corresponding to when `serverElapsed` was actually taken on
     *   the server. Pass [System.currentTimeMillis] for events that don't
     *   carry a server timestamp (QUEUE_TIME_UPDATED). For QUEUE_UPDATED
     *   the caller should translate `elapsed_time_last_updated` into local
     *   time and pass it here so stale events interpolate correctly instead
     *   of jumping the ticker.
     */
    private fun updatePosition(
        serverElapsed: Double,
        serverElapsedAtMs: Long = System.currentTimeMillis(),
        startTicker: Boolean = true,
    ) {
        // Mirror MA's web UI (helpers/elapsed.ts): the displayed position is a
        // continuous function of (elapsed_time, elapsed_time_last_updated, now)
        // while PLAYING, and frozen at elapsed_time otherwise. We therefore anchor
        // the base to the SERVER CAPTURE time (not "now"), so the ticker re-derives
        // the same value every event arrives — no backward/forward jump when sparse
        // QUEUE_UPDATEDs land. Projecting only while playing means we never advance
        // over paused/stopped time (no over-count past the track end). The
        // paused->play boundary re-anchors the timestamp to "now" (see the
        // PLAYER_UPDATED resume branch) so a stale capture can't jump the position.
        positionBaseTime = serverElapsed
        positionBaseTimestamp = serverElapsedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        publishPosition(interpolatedPosition())
        // Emit a server-confirmed position event distinct from the 500ms
        // interpolation ticker. AndroidAutoController subscribes to this to
        // invalidate the AA host's state on every authoritative update,
        // without the ticker (which only re-derives an interpolated value)
        // spamming AA with re-queries that risk the gearhead queue rebuild.
        _playbackPosition.value?.let { _serverPositionUpdates.tryEmit(it) }
        if (startTicker) startPositionTicker() else stopPositionTicker()
    }

    /**
     * The current position derived from the server anchor: advance from the
     * captured elapsed by the wall-clock delta ONLY while playing (frozen
     * otherwise), clamped to the track duration. Single source of truth for both
     * the immediate publish and the ticker, so they never disagree (no jumps).
     */
    private fun interpolatedPosition(): Double {
        val advanced = if (isPlaying) {
            positionBaseTime + ((System.currentTimeMillis() - positionBaseTimestamp) / 1000.0).coerceAtLeast(0.0)
        } else {
            positionBaseTime
        }
        return (if (trackDuration > 0) advanced.coerceAtMost(trackDuration) else advanced).coerceAtLeast(0.0)
    }

    private fun publishPosition(position: Double) {
        _elapsedTime.value = position
        _playbackPosition.value = currentPlaybackPosition(position)
    }

    /** Forgets what the selected player plays: its queue, position, duration and pending favorite. */
    private fun clearNowPlaying() {
        _queueState.value = null
        resetPosition()
        trackDuration = 0.0
        favoriteOverride = null
        favoriteOverrideUri = null
        stopPositionTicker()
    }

    private fun resetPosition() {
        _elapsedTime.value = 0.0
        _playbackPosition.value = null
    }

    private fun currentPlaybackPosition(position: Double): PlaybackPosition {
        val queue = _queueState.value
        val item = queue?.currentItem
        return PlaybackPosition(
            queueId = queue?.queueId,
            queueItemId = item?.queueItemId,
            trackUri = item?.track?.uri,
            position = position
        )
    }

    private fun preserveCurrentAudioFormat(
        previous: QueueState?,
        incoming: QueueState
    ): QueueState {
        val prevItem = previous?.currentItem ?: return incoming
        val nextItem = incoming.currentItem ?: return incoming
        if (nextItem.audioFormat != null) return incoming

        val sameQueueItem = prevItem.queueItemId.isNotBlank() && prevItem.queueItemId == nextItem.queueItemId
        val prevTrackUri = prevItem.track?.uri
        val nextTrackUri = nextItem.track?.uri
        val sameTrack = !prevTrackUri.isNullOrBlank() && prevTrackUri == nextTrackUri
        if (!sameQueueItem && !sameTrack) return incoming

        val preserved = prevItem.audioFormat ?: return incoming
        return incoming.copy(
            currentItem = nextItem.copy(audioFormat = preserved)
        )
    }

    private fun hasCurrentItemChanged(previous: QueueState?, incoming: QueueState): Boolean {
        val previousItem = previous?.currentItem ?: return false
        val nextItem = incoming.currentItem ?: return false

        val previousQueueItemId = previousItem.queueItemId
        val nextQueueItemId = nextItem.queueItemId
        if (previousQueueItemId.isNotBlank() && nextQueueItemId.isNotBlank()) {
            return previousQueueItemId != nextQueueItemId
        }

        val previousTrackUri = previousItem.track?.uri
        val nextTrackUri = nextItem.track?.uri
        if (!previousTrackUri.isNullOrBlank() && !nextTrackUri.isNullOrBlank()) {
            return previousTrackUri != nextTrackUri
        }

        return false
    }

    private fun startPositionTicker() = synchronized(tickerLock) {
        positionTickJob?.cancel()
        if (!isPlaying) {
            Log.d("PosDbg", "ticker skip start (not playing)")
            return
        }
        // A ticker started before any server anchor arrived (connect-time restore of a
        // playing player) must count from now, not from 1970: with a zero base timestamp
        // the interpolation returned the wall clock in seconds as the elapsed time.
        if (positionBaseTimestamp == 0L) positionBaseTimestamp = System.currentTimeMillis()
        Log.d("PosDbg", "ticker start base=$positionBaseTime")
        positionTickJob = scope.launch {
            while (isActive) {
                delay(500)
                publishPosition(interpolatedPosition())
            }
        }
    }

    private fun stopPositionTicker() = synchronized(tickerLock) {
        if (positionTickJob != null) Log.d("PosDbg", "ticker stop")
        positionTickJob?.cancel()
        positionTickJob = null
    }

    override suspend fun refreshPlayers() {
        try {
            val result = wsClient.sendCommand(MaCommands.Players.ALL)
            val serverPlayers = result?.let { json.decodeFromJsonElement<List<ServerPlayer>>(it) } ?: emptyList()
            Log.d(TAG, "Loaded ${serverPlayers.size} players")
            val fromServer = serverPlayers.map { sp ->
                // Only trust the cached queue-track image when it matches the
                // track currently playing (see PLAYER_UPDATED note); else use the
                // player's own fresh image so art never lags a track change.
                val trackImg = playHistory.current(sp.playerId)
                    ?.takeIf { it.track.uri == sp.currentMedia?.uri }
                    ?.track?.imageUrl
                sp.toDomain(imageResolver, trackImg)
            }
            // Merge: server snapshot + recently event-added players not yet in snapshot
            val serverIds = fromServer.map { it.playerId }.toSet()
            val retained = _players.value.filter { it.playerId !in serverIds && it.available }
            if (retained.isNotEmpty()) {
                Log.d(TAG, "Retaining ${retained.size} event-added players: ${retained.map { it.displayName }}")
            }
            _players.value = fromServer + retained

            if (selectedPlayerId != null) {
                val refreshedSelected = _players.value.find { it.playerId == selectedPlayerId }
                if (refreshedSelected != null) {
                    _selectedPlayer.value = refreshedSelected
                    // Re-sync the playing flag from the authoritative snapshot and
                    // (re)start the ticker. Closes the launch race where selectPlayer
                    // ran against a stale not-playing state, leaving isPlaying false
                    // and the position frozen until the next sparse event.
                    val wasPlaying = isPlaying
                    isPlaying = refreshedSelected.state == PlaybackState.PLAYING
                    if (isPlaying && !wasPlaying) startPositionTicker()
                    else if (!isPlaying && wasPlaying) stopPositionTicker()
                    if (pendingRestoredPlayerId == refreshedSelected.playerId) {
                        pendingRestoredPlayerId = null
                    }
                } else if (pendingRestoredPlayerId == selectedPlayerId) {
                    Log.d(TAG, "Selected player not in refresh snapshot yet, waiting for late-arriving player: $selectedPlayerId")
                } else {
                    clearSelectedPlayer("Selected player missing after refresh")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to refresh players: ${e.message}", e)
        }
    }

    /**
     * Debounced full player resync after the player set changes via incremental
     * events. refreshPlayers() merges the authoritative players/all snapshot
     * (correct can_group_with for every player) over the event-added entries, so
     * the group / "sync with" sheet reflects the real server topology even when
     * players registered at staggered times (e.g. an MA server restart). The
     * debounce collapses a registration burst into one refresh; refreshPlayers
     * retains event-added players missing from the snapshot, so a refresh that
     * lands mid-boot (server still returning a partial list) never drops anyone.
     */
    private fun scheduleAuthoritativePlayerResync() {
        playerResyncJob?.cancel()
        playerResyncJob = scope.launch {
            delay(PLAYER_RESYNC_DEBOUNCE_MS)
            if (wsClient.connectionState.value is ConnectionState.Connected) {
                refreshPlayers()
            }
        }
    }

    private fun clearSelectedPlayer(reason: String) {
        Log.d(TAG, reason)
        selectedPlayerId = null
        pendingRestoredPlayerId = null
        _selectedPlayer.value = null
        clearNowPlaying()
        scope.launch { settingsRepository.setSelectedPlayerId(null) }
    }

    override fun selectPlayer(playerId: String): Boolean {
        val lockedPlayerId = _selectionLock.value?.playerId
        val effectivePlayerId = lockedPlayerId ?: playerId
        if (lockedPlayerId != null && playerId != lockedPlayerId) {
            Log.d(TAG, "Selection locked to $lockedPlayerId; ignored selectPlayer($playerId)")
            return false
        }
        // Choosing another player ends a pending restore of the saved one. Left pending, the saved
        // player's later arrival (the restore wait, PLAYER_ADDED or PLAYER_UPDATED) took the
        // selection back from the player the user had just picked.
        val pending = pendingRestoredPlayerId
        if (pending != null && pending != effectivePlayerId) {
            Log.d(TAG, "Selecting $effectivePlayerId drops the pending restore of $pending")
            pendingRestoredPlayerId = null
            restoreSelectionJob?.cancel()
        }
        val player = _players.value.find { it.playerId == effectivePlayerId }
        // refreshPlayers() can populate _selectedPlayer.value during a
        // restore-from-settings sequence before selectPlayer runs.
        // Skip the body only when we already have a queue snapshot for
        // this player; otherwise we must still fan out to
        // refreshQueueForPlayerWithRetry so the queue state isn't
        // stuck at null forever.
        if (
            selectedPlayerId == effectivePlayerId &&
            _selectedPlayer.value?.playerId == effectivePlayerId &&
            _queueState.value?.queueId == effectivePlayerId
        ) {
            return true
        }

        selectedPlayerId = effectivePlayerId
        pendingRestoredPlayerId = if (pendingRestoredPlayerId == effectivePlayerId) null else pendingRestoredPlayerId
        _selectedPlayer.value = player
        isPlaying = player?.state == PlaybackState.PLAYING
        stopPositionTicker()
        scope.launch {
            settingsRepository.setSelectedPlayerId(effectivePlayerId)
            refreshQueueForPlayerWithRetry(effectivePlayerId)
            blockedArtists.requestCleanup(effectivePlayerId, reason = "select_player", force = true)
        }
        return true
    }

    override fun setSelectionLock(lock: PlayerSelectionLock?) {
        val previous = _selectionLock.value
        if (previous == lock) return
        _selectionLock.value = lock
        if (lock != null && selectedPlayerId != lock.playerId) {
            Log.d(TAG, "Applying selection lock to ${lock.playerId} (${lock.reason})")
            selectPlayer(lock.playerId)
        } else if (lock == null && previous != null) {
            Log.d(TAG, "Selection lock cleared (${previous.reason})")
        }
    }

    override fun setQueueFilterMode(playerId: String, mode: PlayerRepository.QueueFilterMode) {
        // Key the filter mode by the player's ACTIVE queue id, the same id the
        // cleanup/auto-skip read paths use (`effectiveQueueId()`). For a synced
        // group member that is the group queue, not the member's own id; storing
        // under the own id (the old behaviour) meant the grouped read missed and
        // Smart Mix / Genre Radio suppressed-artist filtering silently fell back
        // to NORMAL on a sync group. Solo is unchanged (active queue id == own id).
        val queueId = effectiveQueueId(playerId) ?: playerId
        generatedQueues.set(queueId, mode)
        if (playerId == selectedPlayerId) {
            blockedArtists.requestCleanup(queueId, reason = "queue_filter_mode", force = true)
        }
    }

    override fun prepareQueueFilterMode(
        playerId: String,
        mode: PlayerRepository.QueueFilterMode,
        delivered: List<Track>,
        name: String?
    ): PlayerRepository.QueueFilterMode? =
        generatedQueues.prepare(effectiveQueueId(playerId) ?: playerId, mode, delivered, name)

    override fun isGeneratedQueue(playerId: String, mode: PlayerRepository.QueueFilterMode): Boolean =
        generatedQueues.playing(effectiveQueueId(playerId) ?: playerId, mode) != null

    override fun generatedQueue(playerId: String, mode: PlayerRepository.QueueFilterMode): PlayerRepository.GeneratedQueue? =
        generatedQueues.playing(effectiveQueueId(playerId) ?: playerId, mode)
            ?.let { PlayerRepository.GeneratedQueue(it.name, it.orderedUris) }

    /** The stored mode of a queue, for tests of what the generated-queue check leaves untouched. */
    @VisibleForTesting
    internal fun filterModeOf(queueId: String): PlayerRepository.QueueFilterMode? = generatedQueues.modeOf(queueId)

    override fun endGeneratedQueue(playerId: String, mode: PlayerRepository.QueueFilterMode) {
        val queueId = effectiveQueueId(playerId) ?: playerId
        if (generatedQueues.modeOf(queueId) == mode) setQueueFilterMode(playerId, PlayerRepository.QueueFilterMode.NORMAL)
    }

    override fun extendGeneratedQueue(playerId: String, tracks: List<Track>) =
        generatedQueues.extend(effectiveQueueId(playerId) ?: playerId, tracks)

    override fun commitQueueFilterMode(playerId: String) {
        val queueId = effectiveQueueId(playerId) ?: playerId
        generatedQueues.delivered(queueId)
        if (playerId == selectedPlayerId) {
            blockedArtists.requestCleanup(queueId, reason = "queue_filter_mode", force = true)
        }
    }

    override fun revertQueueFilterMode(playerId: String, previous: PlayerRepository.QueueFilterMode?) =
        generatedQueues.revert(effectiveQueueId(playerId) ?: playerId, previous)

    override suspend fun refreshActiveQueue() {
        val id = effectiveQueueId() ?: return
        refreshQueueForPlayerWithRetry(id)
    }

    override suspend fun fetchQueuePosition(playerId: String): QueuePosition? = tryOrElse({ e ->
        Log.w(TAG, "fetchQueuePosition($playerId) failed: ${e.message}")
        null
    }) {
        val result = wsClient.sendCommand(
            MaCommands.PlayerQueues.GET_ACTIVE_QUEUE,
            ActiveQueueArgs(playerId = playerId)
        )
        result?.let { json.decodeFromJsonElement<ServerQueue>(it) }?.let { queue ->
            queue.positionAt(
                nowMs = System.currentTimeMillis(),
                capturedAtMs = queue.elapsedTimeLastUpdated?.let(wsClient::serverWallSecondsToLocalMs),
                playing = _players.value.find { it.playerId == playerId }?.state == PlaybackState.PLAYING
            )
        }
    }

    private suspend fun refreshQueueForPlayer(playerId: String) {
        // The selection this fetch is for. Every caller fetches for the current selection, and an
        // answer that arrives after the user switched players belongs to the old one: written,
        // it showed the old player's track, duration and position on the new one.
        val selectionAtStart = selectedPlayerId
        try {
            val result = wsClient.sendCommand(
                MaCommands.PlayerQueues.GET_ACTIVE_QUEUE,
                ActiveQueueArgs(playerId = playerId)
            )
            if (selectedPlayerId != selectionAtStart) {
                Log.d(TAG, "Queue of $playerId arrived after the selection moved on; dropped")
                return
            }
            val serverQueue = result?.let { json.decodeFromJsonElement<ServerQueue>(it) }
            _queueState.value = serverQueue?.toDomain(imageResolver)
            if (serverQueue != null) {
                trackDuration = serverQueue.currentItem?.duration ?: 0.0
                // Re-sync the playing flag from the freshly-known player state so the
                // ticker actually runs on open/select. The isPlaying snapshot can be
                // stale (e.g. captured as not-playing at restore while the player is
                // really playing), which left the ticker doing "skip start (not
                // playing)" and the position frozen until the next sparse event.
                _players.value.find { it.playerId == selectedPlayerId }?.let {
                    isPlaying = it.state == PlaybackState.PLAYING
                }
                // Anchor to the server capture time (not "now") so the fetched
                // position lands continuous with the running ticker — no jump when
                // the full player opens / a player is (re)selected.
                val capturedAtMs = serverQueue.elapsedTimeLastUpdated
                    ?.let { wsClient.serverWallSecondsToLocalMs(it) }
                    ?: System.currentTimeMillis()
                updatePosition(serverQueue.elapsedTime, capturedAtMs)
            } else {
                resetPosition()
                trackDuration = 0.0
            }
        } catch (e: Exception) {
            Log.w(TAG, "refreshQueueForPlayer($playerId) failed: ${e.message}")
            throw e
        }
    }

    private suspend fun refreshQueueForPlayerWithRetry(playerId: String) {
        val selectionAtStart = selectedPlayerId
        repeat(RECONNECT_QUEUE_REFRESH_ATTEMPTS) { attempt ->
            // A retry for a selection the user already left would only fetch the old queue again.
            if (selectedPlayerId != selectionAtStart) return
            try {
                refreshQueueForPlayer(playerId)
                return
            } catch (_: Exception) {
                if (attempt == RECONNECT_QUEUE_REFRESH_ATTEMPTS - 1) return@repeat
                delay(RECONNECT_QUEUE_REFRESH_DELAY_MS * (attempt + 1))
            }
        }
    }

    /**
     * When a pause command for a player last reached the server.
     *
     * One interruption arrives at several handlers. A phone call takes audio
     * focus, the output route disappears and the media session gets its own
     * callback, and each of those paths pauses on its own. Four identical
     * commands went out in 42 ms for a single incoming call on 2026-09-17, and
     * twelve of the day's thirty-nine player commands were repeats like that.
     * The first command is the one that pauses the queue, so the repeats behind
     * it are dropped.
     */
    private val lastPauseSentAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Monotonic milliseconds for the burst window above.
     *
     * Not the wall clock: an NTP correction after a long doze steps it backwards,
     * and a negative age would read as "just sent" and wedge pause off for that
     * player until the next play. Replaceable so a test can move time, because
     * the real SystemClock answers 0 forever under
     * `unitTests.isReturnDefaultValues` and a frozen clock would let the window
     * pass a test while measuring nothing.
     */
    @VisibleForTesting
    internal var elapsedMs: () -> Long = SystemClock::elapsedRealtime

    override suspend fun play(playerId: String) {
        if (!allowedToPlay(playerId)) return
        _playbackIntent.tryEmit(PlaybackIntent(playerId, willPlay = true))
        // Playing again ends the burst: the next pause is a new decision, however
        // soon it follows.
        lastPauseSentAt.remove(playerId)
        playerCmd("play", playerId, transport = nextTransport(playerId, pauses = false))
    }

    override suspend fun pause(playerId: String, cause: PlaybackIntentCause) {
        _playbackIntent.tryEmit(PlaybackIntent(playerId, willPlay = false, cause = cause))
        // The handlers a single interruption wakes each pause from their own
        // coroutine on the IO pool, so the decision and the stamp have to be one
        // atomic step. Reading first and stamping after the command would let
        // every one of them pass the gate while the first is still waiting on a
        // socket that is reconnecting, which is the burst this exists to stop.
        val at = elapsedMs()
        var droppedAfterMs: Long? = null
        lastPauseSentAt.compute(playerId) { _, previous ->
            val age = previous?.let { at - it }
            if (age != null && age < PAUSE_BURST_WINDOW_MS) {
                droppedAfterMs = age
                previous
            } else {
                at
            }
        }
        val dropped = droppedAfterMs
        if (dropped != null) {
            Log.d(TAG, "pause($cause) dropped for $playerId: one was sent ${dropped}ms ago")
            return
        }
        playerCmd("pause", playerId, transport = nextTransport(playerId, pauses = true))
    }

    /**
     * Re-assert a pause and wait for the answer. Never dropped as a repeat:
     * insisting is the point, and the caller is waiting for the acknowledgement.
     * Only the local player's controller calls this, so its retry is never left to
     * the controller (it is the controller), and a retry dropped because a newer play
     * or pause came in throws instead of returning as if MA had answered.
     */
    override suspend fun pauseConfirmed(playerId: String, cause: PlaybackIntentCause) {
        _playbackIntent.tryEmit(PlaybackIntent(playerId, willPlay = false, cause = cause))
        lastPauseSentAt[playerId] = elapsedMs()
        val transport = nextTransport(playerId, pauses = true, sentByController = true)
        if (!playerCmd("pause", playerId, awaitAck = true, transport = transport)) {
            throw CommandNotSentException("pause for $playerId not sent: a newer play or pause was issued")
        }
    }

    override suspend fun playPause(playerId: String) {
        val willPlay = _selectedPlayer.value?.state != PlaybackState.PLAYING
        if (willPlay && !allowedToPlay(playerId)) return
        _playbackIntent.tryEmit(PlaybackIntent(playerId, willPlay = willPlay))
        if (willPlay) lastPauseSentAt.remove(playerId) else lastPauseSentAt[playerId] = elapsedMs()
        playerCmd("play_pause", playerId, transport = nextTransport(playerId, pauses = !willPlay))
    }

    /**
     * A play or pause about to be sent: its generation, whether it stops playback, and
     * whether the local player's controller sent it itself.
     */
    private class TransportCommand(val generation: Long, val pauses: Boolean, val sentByController: Boolean)

    private fun nextTransport(playerId: String, pauses: Boolean, sentByController: Boolean = false): TransportCommand =
        TransportCommand(transportGenerations.merge(playerId, 1L, Long::plus) ?: 1L, pauses, sentByController)

    /** Whether a transient failure of [transport] for [playerId] is sent again. */
    private fun transportRetry(playerId: String, transport: TransportCommand): PlayerCommandRetry.Decision =
        PlayerCommandRetry.decide(
            sentGeneration = transport.generation,
            currentGeneration = transportGenerations[playerId],
            pause = transport.pauses,
            sentByController = transport.sentByController,
            controllerOwnsPause = localPlaybackGate?.ownsPause(playerId) == true,
        )

    /**
     * Whether a play command may be sent for [playerId].
     *
     * The phone-as-speaker output has to hold audio focus before the server opens
     * a stream for it, because once that stream arrives the output starts feeding
     * it and nothing downstream asks again. Refusing here is the only point where
     * the answer still changes the outcome.
     */
    private fun allowedToPlay(playerId: String): Boolean {
        val gate = localPlaybackGate ?: return true
        if (gate.allowsPlay(playerId)) return true
        Log.d(TAG, "play($playerId) not sent: the local output may not start yet")
        return false
    }

    override fun notifyPlaybackIntent(playerId: String, willPlay: Boolean) {
        _playbackIntent.tryEmit(PlaybackIntent(playerId, willPlay = willPlay))
    }

    override fun registerLocalPlaybackGate(gate: LocalPlaybackGate?) {
        localPlaybackGate = gate
    }

    /**
     * Whether this queue item is filtered out of the active queue.
     *
     * Callers need this because filtering cannot be left to the server. MA will not delete
     * an item the player already holds, so a blocked track behind the playhead stays in the
     * queue for good, and anything that walks the queue has to step over it itself.
     */
    override fun isQueueItemFiltered(item: QueueItem): Boolean {
        val track = item.track ?: return false
        val queueId = effectiveQueueId() ?: return false
        return blockedArtists.filters(queueId, track)
    }

    override fun isArtistUriBlocked(artistUri: String): Boolean =
        blockedArtists.isUriBlocked(artistUri)

    override fun isArtistBlocked(artistName: String, artistUri: String): Boolean =
        blockedArtists.isBlocked(artistName, artistUri)

    override fun hasBlockedArtists(): Boolean = blockedArtists.any()

    override suspend fun next(playerId: String) {
        if (audiobookChapterSkip(playerId, forward = true)) return
        Log.d(TAG, "WS>>> next($playerId)")
        playHistory.recordManualSkip(effectiveQueueId(playerId) ?: playerId)
        advanceToNext(playerId)
    }

    override suspend fun skipWithoutSignal(playerId: String) {
        if (audiobookChapterSkip(playerId, forward = true)) return
        Log.d(TAG, "WS>>> skipWithoutSignal($playerId)")
        // The caller has already said what it thinks of the track. Filing a
        // skip on top would count one judgement twice.
        playHistory.markManualTransition(effectiveQueueId(playerId) ?: playerId)
        advanceToNext(playerId)
    }

    private suspend fun advanceToNext(playerId: String) {
        _discontinuityCommands.tryEmit(PlayerDiscontinuityCommand(playerId, PlayerDiscontinuityCommand.Kind.NEXT))
        playerCmd("next", playerId)
    }

    override suspend fun previous(playerId: String) {
        if (audiobookChapterSkip(playerId, forward = false)) return
        Log.d(TAG, "WS>>> previous($playerId)")
        playHistory.markManualTransition(effectiveQueueId(playerId) ?: playerId)
        _discontinuityCommands.tryEmit(PlayerDiscontinuityCommand(playerId, PlayerDiscontinuityCommand.Kind.PREVIOUS))
        playerCmd("previous", playerId)
    }

    /**
     * The last seek sent, whose position the server may not have reported yet. Every seek records
     * it, so an external press counts from the slider, a quick-skip button, a car scrub or an
     * earlier press rather than from a position that is about to change (#94).
     */
    private data class PendingSeek(
        val playerId: String,
        val queueItemId: String?,
        val targetSeconds: Double,
        val atMs: Long,
    )

    @Volatile private var pendingSeek: PendingSeek? = null

    /** One external press at a time, so each one counts from the target of the one before. */
    private val externalSkipMutex = Mutex()

    override suspend fun externalSkip(playerId: String, forward: Boolean) {
        externalSkipMutex.withLock { externalSkipLocked(playerId, forward) }
    }

    private suspend fun externalSkipLocked(playerId: String, forward: Boolean) {
        val mode = settingsRepository.externalSkipMode.first()
        // The queue, the position and the duration held here belong to the selected player, and
        // only once its own queue answer has arrived. A press for another player (Sendspin routed
        // while a remote player is selected), or one in the moment after a switch, cannot be
        // measured against them, so it keeps the usual next or previous.
        val item = currentItemOfPlayer(playerId)
        val action = externalSkipAction(
            mediaType = item?.track?.mediaType,
            mode = mode,
            forward = forward,
            baseSeconds = externalSeekBase(playerId, item?.queueItemId),
            durationSeconds = currentTrackDurationFor(playerId),
        )
        val direction = if (forward) "next" else "previous"
        when (action) {
            ExternalSkipAction.QueueSkip -> if (forward) next(playerId) else previous(playerId)
            ExternalSkipAction.Ignore ->
                Log.d(TAG, "external $direction ignored: seek mode with an unknown duration")
            is ExternalSkipAction.Seek -> {
                // A seek, never a queue command: on an audiobook a queue next wedges the Sendspin
                // gate (see audiobookChapterSkip), and seek() stops short of the end.
                Log.d(
                    TAG,
                    "external $direction on ${item?.track?.mediaType} ($mode) -> seek ${action.positionSeconds}s"
                )
                sendSeek(playerId, action.positionSeconds)
            }
        }
    }

    override fun currentItemOfPlayer(playerId: String): QueueItem? {
        if (playerId != selectedPlayerId) return null
        val queue = _queueState.value ?: return null
        // Right after a switch the held queue is still the previous player's until the new
        // queue answer arrives. The player's own queue is its active source or group, as for
        // the other queue commands, so a grouped Sendspin child still matches its leader's queue.
        if (queue.queueId != effectiveQueueId(playerId)) return null
        return queue.currentItem
    }

    /**
     * Where an external press counts from: the target of the last seek while it has not landed,
     * otherwise the reported position. Without this, three quick presses at 100 s all asked for
     * 130 s, and a press right after a slider drag counted from before the drag.
     */
    private fun externalSeekBase(playerId: String, queueItemId: String?): Double {
        val elapsed = _elapsedTime.value
        val pending = pendingSeek ?: return elapsed
        val fresh = pending.playerId == playerId &&
            pending.queueItemId == queueItemId &&
            System.currentTimeMillis() - pending.atMs < PENDING_SEEK_TTL_MS
        val caughtUp = kotlin.math.abs(elapsed - pending.targetSeconds) <= PENDING_SEEK_CAUGHT_UP_S
        if (!fresh || caughtUp) {
            pendingSeek = null
            return elapsed
        }
        return pending.targetSeconds
    }

    /**
     * An audiobook is ONE queue item; chapters are seek targets within it. A
     * queue next/previous on it has no next item, so MA never opens a fresh
     * stream and the Sendspin gate ([awaitingFreshStream]) wedges -> frozen
     * playback. External transport controls (Android Auto, MediaSession, AVRCP,
     * watch, voice) reach next()/previous() through [externalSkip] when its seek
     * mode does not apply, and the mini player and the Players screen call them
     * directly, so route them to a chapter seek here, matching the in-app
     * NowPlaying behavior. The Now Playing screen calls its own chapter
     * navigation, so it never reaches this path.
     *
     * Returns true when the current item is an audiobook (handled here; caller
     * must NOT fall through to the queue command). A skip past the last chapter
     * (or on an audiobook with no chapter marks) is a deliberate no-op rather
     * than a queue advance, so it can never trigger the wedge.
     */
    private suspend fun audiobookChapterSkip(playerId: String, forward: Boolean): Boolean {
        val track = _queueState.value?.currentItem?.track ?: return false
        if (track.mediaType != MediaType.AUDIOBOOK) return false
        val chapters = track.chapters
        if (chapters.isEmpty()) return true
        val elapsed = _elapsedTime.value
        val current = chapters.indexAt(elapsed)
        val targetStart: Double? = if (forward) {
            chapters.getOrNull(current + 1)?.start
        } else {
            val restartCurrent = current > 0 &&
                elapsed - chapters[current].start > PREVIOUS_CHAPTER_RESTART_THRESHOLD_S
            val target = when {
                current == 0 -> 0
                restartCurrent -> current
                else -> current - 1
            }
            chapters[target].start
        }
        targetStart?.let {
            Log.d(TAG, "audiobook ${if (forward) "next" else "previous"} chapter -> seek ${it}s")
            seek(playerId, it)
        }
        return true
    }

    override suspend fun seek(playerId: String, position: Double) {
        sendSeek(playerId, position)
    }

    /** Sends a clamped seek and records it as [pendingSeek] once it went out. */
    private suspend fun sendSeek(playerId: String, position: Double) {
        // Cleared first, so a send that fails after its retry leaves no target behind.
        pendingSeek = null
        // Clamp to [0, duration - SEEK_END_MARGIN_S]. The MA server treats a
        // position at or past the track end as "end of track" and advances to
        // the next item instead of issuing a stream/clear — exactly what the
        // Sendspin spec defines for a seek operation. Sliders use a floating
        // point range capped at `duration.toFloat()`, which loses precision
        // (e.g. duration 314.0 sec → slider max 314.0f → reported as
        // 314.1953125 in the WS payload), so clamping in the float UI layer
        // alone is unreliable. Doing it here protects every caller (now-
        // playing slider, lyrics jump, AA, MediaSession, voice commands).
        val durationSec = currentTrackDurationFor(playerId)
        val clamped = clampSeekPosition(position, durationSec, SEEK_END_MARGIN_S)
        if (clamped != position) {
            Log.d(TAG, "seek clamp: $position → $clamped (duration=$durationSec)")
        }
        Log.d(TAG, "WS>>> seek($playerId, ${clamped}s)")
        _discontinuityCommands.tryEmit(PlayerDiscontinuityCommand(playerId, PlayerDiscontinuityCommand.Kind.SEEK))
        sendPlayerCommandWithRetry(
            MaCommands.Players.CMD_SEEK,
            SeekArgs(playerId = playerId, position = clamped)
        )
        pendingSeek = PendingSeek(
            playerId = playerId,
            queueItemId = currentItemOfPlayer(playerId)?.queueItemId,
            targetSeconds = clamped,
            atMs = System.currentTimeMillis(),
        )
    }

    private fun currentTrackDurationFor(playerId: String): Double {
        // Trust the active queue first regardless of whether the playerId
        // matches its queueId. In a Sendspin group setup the queue belongs
        // to the group leader while the slider seeks against the child
        // playerId, so a strict `queueId == playerId` check would miss the
        // duration and `_players[child].currentMedia.duration` is often
        // 0 for non-leader children — leaving the clamp to coerce every
        // seek to 0. The repository only tracks one active queue at a
        // time, so the queue's currentItem.duration is the right source
        // for both solo and grouped Sendspin.
        val fromQueue = _queueState.value?.currentItem?.duration
        if (fromQueue != null && fromQueue > 0.0) return fromQueue
        return _players.value.find { it.playerId == playerId }
            ?.currentMedia?.duration
            ?: 0.0
    }

    // Per-player cooldowns so that an optimistic update on one player doesn't
    // suppress server echoes for OTHER players. Group volume fans out to
    // children — we need their echoes to arrive.
    /**
     * Pending optimistic volume for a player: the value we last pushed plus a
     * hard expiry. The override holds until the server ECHOES BACK [value] (it has
     * caught up — accept its events again), not for a fixed time window: a late
     * stale echo can no longer outlast a short timer and yank the slider back to a
     * value the user already moved past (the 50->30->50->30 flash). [capMs] is only
     * a safety fallback for when the exact value never returns (server clamp, group
     * averaging) so the override can't latch forever.
     */
    private data class VolumeOverride(val value: Int, val capMs: Long, val sticky: Boolean = false)

    private val volumeOverride = java.util.concurrent.ConcurrentHashMap<String, VolumeOverride>()

    // Fallback cap: if the server never echoes the exact pushed value (clamp/group
    // average), stop preserving the optimistic value after this long.
    private val volumeOverrideCapMs = 2_000L

    /**
     * Synchronous optimistic volume update. Call from the UI thread BEFORE
     * launching the async WS command to prevent PLAYER_UPDATED echoes from
     * flickering the slider; the override is cleared on server value confirmation.
     *
     * For group-type players we also update [Player.groupVolume] so that the
     * hardware rocker keeps incrementing from the new basis instead of the
     * stale server average.
     */
    override fun applyVolumeOptimistic(playerId: String, volumeLevel: Int, holdMs: Long, sticky: Boolean) {
        val cap = System.currentTimeMillis() + (if (holdMs > 0L) holdMs else volumeOverrideCapMs)
        volumeOverride[playerId] = VolumeOverride(volumeLevel, cap, sticky)
        _players.update { list ->
            list.map {
                if (it.playerId != playerId) return@map it
                val patched = it.copy(volumeLevel = volumeLevel)
                if (it.groupVolume != null) patched.copy(groupVolume = volumeLevel) else patched
            }
        }
        if (_selectedPlayer.value?.playerId == playerId) {
            _selectedPlayer.update {
                val s = it ?: return@update null
                val patched = s.copy(volumeLevel = volumeLevel)
                if (s.groupVolume != null) patched.copy(groupVolume = volumeLevel) else patched
            }
        }
    }

    override suspend fun setVolume(playerId: String, volumeLevel: Int) {
        applyVolumeOptimistic(playerId, volumeLevel, holdMs = 0L, sticky = false)
        wsClient.sendCommand(
            MaCommands.Players.CMD_VOLUME_SET,
            VolumeSetArgs(playerId = playerId, volumeLevel = volumeLevel)
        )
    }

    override suspend fun setGroupVolume(parentId: String, volume: Int) {
        // Delegate to the server-side group-volume command. It handles the fan-out
        // to members while preserving their current volume ratios, for both
        // proper group players (type=GROUP) and ad-hoc sync leaders.
        applyVolumeOptimistic(parentId, volume, holdMs = 0L, sticky = false)
        wsClient.sendCommand(
            MaCommands.Players.CMD_GROUP_VOLUME,
            VolumeSetArgs(playerId = parentId, volumeLevel = volume)
        )
    }

    override fun updateGroupMemberOffset(parentId: String, memberId: String, volume: Int) {
        // No-op: group volume ratios are now tracked server-side. Individual
        // member volume changes go straight through setVolume() and the server
        // preserves the new ratio on the next group-volume command.
    }

    override suspend fun toggleMute(playerId: String, muted: Boolean) {
        wsClient.sendCommand(
            MaCommands.Players.CMD_VOLUME_MUTE,
            VolumeMuteArgs(playerId = playerId, muted = muted)
        )
    }

    override suspend fun setPower(playerId: String, powered: Boolean) {
        // Optimistic local flip so the switch in Player Settings reacts
        // immediately; the authoritative value lands with the next
        // PLAYER_UPDATED event.
        _players.update { list ->
            list.map { if (it.playerId == playerId) it.copy(powered = powered) else it }
        }
        if (_selectedPlayer.value?.playerId == playerId) {
            _selectedPlayer.update { it?.copy(powered = powered) }
        }
        wsClient.sendCommand(
            MaCommands.Players.CMD_POWER,
            PowerArgs(playerId = playerId, powered = powered)
        )
    }

    override suspend fun updatePlayerIcon(playerId: String, icon: String) {
        wsClient.sendCommand(
            MaCommands.ConfigPlayers.SAVE,
            ConfigPlayerSaveArgs(
                playerId = playerId,
                values = buildJsonObject { put("icon", icon) }
            )
        )
        // Update local state immediately
        _players.update { list ->
            list.map { if (it.playerId == playerId) it.copy(icon = icon) else it }
        }
        if (selectedPlayerId == playerId) {
            _selectedPlayer.update { it?.copy(icon = icon) }
        }
    }

    override suspend fun renamePlayer(playerId: String, name: String) {
        wsClient.sendCommand(
            MaCommands.ConfigPlayers.SAVE,
            ConfigPlayerSaveArgs(
                playerId = playerId,
                values = buildJsonObject { put("name", name) }
            )
        )
        _players.update { list ->
            list.map { if (it.playerId == playerId) it.copy(displayName = name) else it }
        }
        if (selectedPlayerId == playerId) {
            _selectedPlayer.update { it?.copy(displayName = name) }
        }
    }

    override suspend fun getPlayerConfig(playerId: String): PlayerConfig? {
        val result = wsClient.sendCommand(
            MaCommands.ConfigPlayers.GET,
            ConfigPlayerGetArgs(playerId = playerId)
        )
        return (result as? JsonObject)?.let(PlayerConfigParser::parse)
    }

    override suspend fun savePlayerConfig(playerId: String, values: Map<String, Any>) {
        wsClient.sendCommand(
            MaCommands.ConfigPlayers.SAVE,
            ConfigPlayerSaveArgs(
                playerId = playerId,
                values = buildJsonObject {
                    values.forEach { (key, value) ->
                        when (value) {
                            is String -> put(key, value)
                            is Boolean -> put(key, value)
                            is Int -> put(key, value)
                            else -> put(key, value.toString())
                        }
                    }
                }
            )
        )
    }

    override fun updateCurrentTrackFavorite(favorite: Boolean) {
        favoriteOverride = favorite
        favoriteOverrideUri = _queueState.value?.currentItem?.track?.uri
        _queueState.update { qs ->
            qs?.copy(currentItem = qs.currentItem?.copy(
                track = qs.currentItem.track?.copy(favorite = favorite)
            ))
        }
    }

    override fun notifyQueueReplacement(queueId: String) = playHistory.markReplacement(queueId)

    override fun withdrawQueueReplacement(queueId: String) = playHistory.withdrawReplacement(queueId)

    override suspend fun getGroupCapableProviders(): List<GroupProviderOption> {
        val result = wsClient.sendCommand(MaCommands.Providers.LIST) ?: return emptyList()
        return try {
            val instances = json.decodeFromJsonElement(
                kotlinx.serialization.builtins.ListSerializer(ProviderInstance.serializer()),
                result
            )
            instances
                .filter { it.type == "player" && "create_group_player" in it.supportedFeatures }
                .map { GroupProviderOption(instanceId = it.instanceId, domain = it.domain, name = it.name) }
        } catch (e: Exception) {
            Log.w(TAG, "getGroupCapableProviders parse failed: ${e.message}")
            emptyList()
        }
    }

    override suspend fun createGroupPlayer(provider: String, name: String, memberIds: List<String>) {
        wsClient.sendCommand(
            MaCommands.Players.CREATE_GROUP,
            CreateGroupPlayerArgs(provider = provider, name = name, members = memberIds)
        )
    }

    override suspend fun setGroupMembers(targetPlayerId: String, addIds: List<String>?, removeIds: List<String>?) {
        wsClient.sendCommand(
            MaCommands.Players.CMD_SET_MEMBERS,
            SetMembersArgs(targetPlayer = targetPlayerId, playerIdsToAdd = addIds, playerIdsToRemove = removeIds)
        )
    }

    override suspend fun ungroupPlayer(playerId: String) {
        wsClient.sendCommand(
            MaCommands.Players.UNGROUP,
            UngroupArgs(playerId = playerId)
        )
    }

    override suspend fun ungroupPlayers(playerIds: List<String>) {
        if (playerIds.isEmpty()) return
        wsClient.sendCommand(
            MaCommands.Players.UNGROUP_MANY,
            UngroupManyArgs(playerIds = playerIds)
        )
    }

    override suspend fun removeGroupPlayer(playerId: String) {
        wsClient.sendCommand(
            MaCommands.Players.REMOVE_GROUP,
            RemoveGroupPlayerArgs(playerId = playerId)
        )
    }

    /** Returns false when a play or pause was not sent because its retry was dropped. */
    private suspend fun playerCmd(
        cmd: String,
        playerId: String,
        awaitAck: Boolean = false,
        transport: TransportCommand? = null,
    ): Boolean {
        try {
            val sent = sendPlayerCommandWithRetry(
                MaCommands.Players.cmd(cmd),
                PlayerIdArgs(playerId = playerId),
                awaitAck = awaitAck,
                retryDecision = transport?.let { { transportRetry(playerId, it) } },
            )
            if (!sent) return false
            Log.d(TAG, "playerCmd sent: $cmd($playerId)")
        } catch (e: MaApiException) {
            // MA keeps the last track as current_media for display even when the
            // queue is exhausted, so play/next here fails with "no more tracks
            // available" (code 11). Surface a notice instead of letting the play
            // button fail silently; the command itself is a no-op in that case.
            if (e.code == NO_MORE_TRACKS_CODE ||
                e.message?.contains("no more tracks", ignoreCase = true) == true
            ) {
                Log.d(TAG, "playerCmd $cmd: queue exhausted (code=${e.code})")
                _queueEndedEvent.tryEmit(Unit)
                return true
            }
            throw e
        }
        return true
    }

    /**
     * Send [command], and once more when the socket was down. A timeout is not repeated here: the
     * command may have run, and a second "next" skips two tracks. [retryDecision], given for a
     * play or pause, is asked just before that second attempt; returns false when it dropped the
     * retry, true when the command went out.
     */
    private suspend fun sendPlayerCommandWithRetry(
        command: String,
        args: MaCommandArgs,
        awaitAck: Boolean = false,
        retryDecision: (() -> PlayerCommandRetry.Decision)? = null,
    ): Boolean = wsClient.sendCommandWithRetry(
        command = command,
        args = args,
        awaitResponse = awaitAck,
        stillWanted = { retryDecision == null || isRetryWanted(command, retryDecision()) },
        retryOn = MaApiException::isConnectionLost
    )

    private fun isRetryWanted(command: String, decision: PlayerCommandRetry.Decision): Boolean {
        when (decision) {
            PlayerCommandRetry.Decision.RETRY -> return true
            PlayerCommandRetry.Decision.SUPERSEDED ->
                Log.d(TAG, "'$command' not retried: a newer play or pause for the player was issued")
            PlayerCommandRetry.Decision.PAUSE_OWNED_BY_CONTROLLER ->
                Log.d(TAG, "'$command' not retried: the pause is owed and is sent on the MA reconnect")
        }
        return false
    }
}

/**
 * Where the queue is at [nowMs]: the position the server captured at [capturedAtMs], moved on by
 * the time since then while the player plays.
 */
internal fun ServerQueue.positionAt(nowMs: Long, capturedAtMs: Long?, playing: Boolean): QueuePosition {
    val sinceCaptureMs = if (playing && capturedAtMs != null) (nowMs - capturedAtMs).coerceAtLeast(0L) else 0L
    return QueuePosition(
        position = elapsedTime + sinceCaptureMs / 1000.0,
        duration = currentItem?.duration ?: 0.0
    )
}

fun ServerPlayer.toDomain(
    imageResolver: ImageUrlResolver,
    queueTrackImageUrl: String? = null
): Player = Player(
    playerId = playerId,
    displayName = displayName.ifBlank { name },
    provider = provider,
    type = when (type) {
        "group" -> PlayerType.GROUP
        "stereo_pair" -> PlayerType.STEREO_PAIR
        else -> PlayerType.PLAYER
    },
    available = available,
    state = when (state) {
        "playing" -> PlaybackState.PLAYING
        "paused" -> PlaybackState.PAUSED
        else -> PlaybackState.IDLE
    },
    powered = powered,
    volumeLevel = volumeLevel,
    // Only expose group_volume for an ACTUAL group (a group player, or an ad-hoc
    // sync leader with members). The server keeps sending a stale group_volume for
    // solo players too; since the volume slider shows `groupVolume ?: volumeLevel`,
    // a stale group_volume would make a solo player's slider display the wrong
    // (lagging) value and never settle on what the user just set.
    groupVolume = if (type == "group" || groupChilds.isNotEmpty()) groupVolume else null,
    volumeMuted = volumeMuted,
    activeGroup = activeGroup,
    activeSource = activeSource,
    syncedTo = syncedTo,
    groupChilds = groupChilds,
    staticGroupMembers = staticGroupMembers,
    supportedFeatures = supportedFeatures.toSet(),
    canGroupWith = canGroupWith,
    currentMedia = currentMedia?.let {
        NowPlaying(
            queueId = it.queueId,
            title = it.title ?: "",
            artist = it.artist ?: "",
            album = it.album ?: "",
            imageUrl = queueTrackImageUrl
                ?: it.imageUrl?.let { url -> imageResolver.rehostImageproxyUrl(url) }
                ?: it.image?.let { img -> imageResolver.resolve(img) },
            duration = it.duration ?: 0.0,
            elapsedTime = it.elapsedTime ?: 0.0,
            uri = it.uri
        )
    },
    icon = icon?.let { value ->
        when {
            value.startsWith("/") -> imageResolver.fromPath(value)
            value.contains("://") -> value
            else -> value // MDI name, pass through
        }
    },
    outputProtocols = outputProtocols
        .filter { it.id.isNotEmpty() }
        .map { OutputProtocol(it.id, it.domain, it.derivedFrom) },
    activeOutputProtocol = activeOutputProtocol,
)

/**
 * Map MA `metadata.chapters` (audiobook/podcast) to domain [Chapter]s.
 *
 * Deduplicated by start time and sorted by start: some files/providers emit each chapter
 * twice (observed: 12 chapters delivered as 24 with repeated positions/starts), which would
 * both crash the chapter LazyColumn on duplicate keys and break chapter navigation.
 */
fun ServerMediaItem.toChapters(): List<Chapter> =
    metadata?.chapters
        ?.map { Chapter(position = it.position, name = it.name, start = it.start, end = it.end) }
        ?.distinctBy { it.start }
        ?.sortedBy { it.start }
        ?: emptyList()

fun ServerQueue.toDomain(imageResolver: ImageUrlResolver): QueueState = QueueState(
    queueId = queueId,
    active = active,
    shuffleEnabled = shuffleEnabled,
    repeatMode = RepeatMode.fromApi(repeatMode),
    elapsedTime = elapsedTime,
    currentIndex = currentIndex,
    indexInBuffer = indexInBuffer,
    // The first source only. The server models this as a list because several things can
    // be handed over at once, but a queue loaded that way has no single place it came
    // from, and naming one of them would be picking arbitrarily.
    source = sources.singleOrNull()?.let { item ->
        MediaType.fromApi(item.mediaType)?.let { type ->
            QueueSource(uri = item.uri, name = item.name, mediaType = type)
        }
    },
    totalItems = items,
    autoplayEnabled = autoplayEnabled,
    crossfadeEnabled = crossfadeEnabled == true,
    isDynamic = isDynamic,
    currentItem = currentItem?.let { item ->
        QueueItem(
            queueItemId = item.queueItemId,
            name = item.name,
            duration = item.duration,
            track = item.mediaItem?.let { mi ->
                mi.toDomainTrack(imageResolver.resolveItemWithAlbumFallback(mi))
            },
            imageUrl = item.mediaItem?.let { imageResolver.resolveItem(it) }
                ?: item.image?.let { img -> imageResolver.resolve(img) },
            audioFormat = item.streamdetails?.audioFormat?.let { format ->
                AudioFormatInfo(
                    contentType = format.contentType,
                    sampleRate = format.sampleRate,
                    bitDepth = format.bitDepth,
                    bitRate = format.bitRate,
                    channels = format.channels
                )
            }
        )
    }
)
