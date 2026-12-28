package net.asksakis.massdroidv2.data.repository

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
import net.asksakis.massdroidv2.data.database.PlayOrigin
import net.asksakis.massdroidv2.data.image.ImageUrlResolver
import net.asksakis.massdroidv2.domain.model.*
import net.asksakis.massdroidv2.data.musicbrainz.MusicBrainzGenreResolver
import net.asksakis.massdroidv2.data.repository.queue.QueueItemsCoordinator
import net.asksakis.massdroidv2.domain.model.QueueItemsSnapshot
import net.asksakis.massdroidv2.domain.player.clampSeekPosition
import net.asksakis.massdroidv2.domain.player.ExternalSkipAction
import net.asksakis.massdroidv2.domain.player.externalSkipAction
import net.asksakis.massdroidv2.domain.recommendation.MediaIdentity
import net.asksakis.massdroidv2.domain.recommendation.distinctGenres
import net.asksakis.massdroidv2.domain.recommendation.genreKey
import net.asksakis.massdroidv2.domain.recommendation.normalizeGenre
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import net.asksakis.massdroidv2.domain.recommendation.trackIdentityKey
import net.asksakis.massdroidv2.domain.repository.CommandNotSentException
import net.asksakis.massdroidv2.domain.repository.LocalPlaybackGate
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.PlaybackIntent
import net.asksakis.massdroidv2.domain.repository.PlaybackIntentCause
import net.asksakis.massdroidv2.domain.repository.PlaybackPosition
import net.asksakis.massdroidv2.domain.repository.PlayerDiscontinuityCommand
import net.asksakis.massdroidv2.domain.repository.PlayerSelectionLock
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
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
        private const val LIBRARY_URI_PREFIX = "library://"
        /** Joins a protocol sub-player id to an entry key in a universal player's config. */
        private const val PROTOCOL_KEY_SEPARATOR = "||protocol||"
        private const val SENDSPIN_PROTOCOL_CATEGORY = "protocol_sendspin"
        private const val CONFIG_ENTRY_TYPE_ALERT = "alert"
        private const val SYNC_ADJUST_KEY = "sync_adjust"
        private const val NATIVE_PROTOCOL_ID = "native"
        private const val BLOCKED_AUTO_SKIP_COOLDOWN_MS = 2_500L
        /**
         * How long after a pause command a second one counts as the same
         * interruption rather than a new decision. Long enough to cover the
         * handlers a single event wakes (42 ms apart in the field), short enough
         * that a listener pressing pause again is never swallowed.
         */
        private const val PAUSE_BURST_WINDOW_MS = 500L
        // How long the one-time blocked-alias backfill waits for a queue to
        // appear before giving up on cleaning it; the next queue event does it.
        private const val BLOCKED_BACKFILL_QUEUE_WAIT_MS = 15_000L
        private const val BLOCKED_QUEUE_CLEANUP_COOLDOWN_MS = 2_000L
        private const val BLOCKED_QUEUE_ITEMS_LIMIT = 500
        private const val HISTORY_GENRE_LOOKUP_TIMEOUT_MS = 1_200L
        private const val HISTORY_ARTIST_LOOKUP_LIMIT = 3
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
        // Tolerance so a position sampled exactly at a chapter boundary resolves
        // to that chapter, not the one before it.
        private const val CHAPTER_BOUNDARY_EPSILON_S = 0.001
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
        Log.d("sendspindbg", "WS>>> discontinuity ${kind.name.lowercase()}($playerId)")
        markManualTransition(playerId)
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

    // Play history tracking (per queue)
    private data class QueueTrackingState(
        val track: Track,
        val artists: List<Pair<String, String>>,
        val startTime: Long,
        /**
         * Why the track plays, read when it starts. A play the user asks for sets the queue's
         * mode before the server changes the track, so at the end of the track the mode already
         * belongs to the next one.
         */
        val origin: PlayOrigin
    )
    private data class MaItemRef(
        val itemId: String,
        val provider: String
    )

    /** The wall clock of the play history, which a test moves. */
    @VisibleForTesting
    internal var clock: () -> Long = System::currentTimeMillis
    private val queueTracking = ConcurrentHashMap<String, QueueTrackingState>()
    private val artistGenreCache = ConcurrentHashMap<String, List<String>>()
    private val libraryArtistUriCache = ConcurrentHashMap<String, String>()
    private val manualSkipByQueue = ConcurrentHashMap<String, String>()
    private val queueReplacementByQueue = ConcurrentHashMap<String, String>()
    private val blockedAutoSkipByQueue = ConcurrentHashMap<String, Pair<String, Long>>()
    private val queueFilterModeByQueue = ConcurrentHashMap<String, PlayerRepository.QueueFilterMode>()
    // The list the app sent to a generated queue, so a reconnect can tell whether the queue
    // still plays it (see recheckGeneratedQueue).
    private val generatedQueueContent = ConcurrentHashMap<String, GeneratedQueueContent>()
    // Generated modes set aside at a disconnect, until the queue is seen again.
    private val generatedModesAwaitingRecheck = ConcurrentHashMap<String, PlayerRepository.QueueFilterMode>()
    private var blockedQueueCleanupJob: Job? = null
    private val blockedCleanupPacer = BlockedCleanupPacer(
        scope = scope,
        cooldownMs = BLOCKED_QUEUE_CLEANUP_COOLDOWN_MS,
        now = System::currentTimeMillis,
        run = ::startBlockedQueueCleanup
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
    private var blockedArtistUrisSnapshot: Set<String> = emptySet()
    @Volatile
    private var suppressedArtistUrisSnapshot: Set<String> = emptySet()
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
            musicBrainzGenreResolver.identityChanges.collect { artistGenreCache.clear() }
        }
        scope.launch {
            settingsRepository.smartListeningEnabled.collect { enabled ->
                smartListeningEnabledSnapshot = enabled
            }
        }
        scope.launch {
            smartListeningRepository.blockedArtistUris.collect { blocked ->
                blockedArtistUrisSnapshot = blocked
                // Operate on the ACTIVE queue id. For a synced group member that
                // is the group queue, and `queueTracking` is keyed by it too;
                // using the member's own id here found nothing, so blocking an
                // artist while it played on a group never skipped the current
                // track (the queue purge below still cleaned the rest).
                val activeQueueId = effectiveQueueId() ?: return@collect
                val currentTrack = queueTracking[activeQueueId]?.track
                val artistUris = queueTracking[activeQueueId]?.artists?.map { it.first }.orEmpty()
                maybeAutoSkipBlockedTrack(
                    queueId = activeQueueId,
                    track = currentTrack,
                    artistUris = artistUris,
                    trigger = "blocked_update"
                )
                scheduleBlockedQueueCleanup(activeQueueId, reason = "blocked_update")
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
                        queueTracking.clear()
                        artistGenreCache.clear()
                        manualSkipByQueue.clear()
                        queueReplacementByQueue.clear()
                        blockedAutoSkipByQueue.clear()
                        blockedCleanupPacer.reset()
                        setAsideGeneratedModes()
                        blockedQueueCleanupJob?.cancel()
                        suppressedArtistUrisSnapshot = emptySet()
                    }
                    is ConnectionState.Connected -> {
                        scope.launch {
                            libraryArtistUriCache.putAll(
                                playHistoryRepository.getLibraryArtistUriMap()
                            )
                        }
                        // Clear stale queue snapshot immediately after reconnect so the UI
                        // falls back to fresh player media instead of showing pre-restart data.
                        _queueState.value = null
                        resetPosition()
                        trackDuration = 0.0
                        favoriteOverride = null
                        favoriteOverrideUri = null
                        stopPositionTicker()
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
        blockedQueueCleanupJob?.cancel()
        blockedQueueCleanupJob = null
        playerResyncJob?.cancel()
        playerResyncJob = null
        stopPositionTicker()
        selectedPlayerId = null
        pendingRestoredPlayerId = null
        favoriteOverride = null
        favoriteOverrideUri = null
        trackDuration = 0.0
        positionBaseTime = 0.0
        positionBaseTimestamp = 0L
        isPlaying = false
        _players.value = emptyList()
        _selectedPlayer.value = null
        _queueState.value = null
        resetPosition()
        queueTracking.clear()
        artistGenreCache.clear()
        libraryArtistUriCache.clear()
        manualSkipByQueue.clear()
        queueReplacementByQueue.clear()
        blockedAutoSkipByQueue.clear()
        blockedCleanupPacer.reset()
        queueFilterModeByQueue.clear()
        generatedQueueContent.clear()
        generatedModesAwaitingRecheck.clear()
        volumeOverride.clear()
        suppressedArtistUrisSnapshot = emptySet()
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
                    // matching QUEUE_UPDATED refreshes queueTracking, so a blind
                    // cache read would pin the PREVIOUS track's art on the new
                    // track (fresh title/artist, stale image). Mismatch -> fall
                    // back to the player's own fresh image in toDomain.
                    val trackImg = queueTracking[serverPlayer.playerId]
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
                            _queueState.value = null
                            resetPosition()
                            trackDuration = 0.0
                            favoriteOverride = null
                            favoriteOverrideUri = null
                            stopPositionTicker()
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
                    queueTracking.remove(id)
                    blockedAutoSkipByQueue.remove(id)
                    blockedCleanupPacer.forget(id)
                    queueFilterModeByQueue.remove(id)
                    generatedQueueContent.remove(id)
                    generatedModesAwaitingRecheck.remove(id)
                    if (selectedPlayerId == id) {
                        selectedPlayerId = null
                        _selectedPlayer.value = null
                        _queueState.value = null
                        resetPosition()
                        trackDuration = 0.0
                        favoriteOverride = null
                        favoriteOverrideUri = null
                        stopPositionTicker()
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

                    observeGeneratedQueue(serverQueue)
                    // Play history: track all queues, not just selected
                    trackPlayHistory(serverQueue)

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
                        scheduleBlockedQueueCleanup(queueId, reason = "queue_items_updated")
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

    private fun trackPlayHistory(serverQueue: ServerQueue) {
        val mediaItem = serverQueue.currentItem?.mediaItem ?: return
        val trackUri = mediaItem.uri.takeIf { it.isNotBlank() } ?: return
        val queueId = serverQueue.queueId
        val now = clock()
        generatedModesAwaitingRecheck.remove(queueId)?.let { mode ->
            recheckGeneratedQueue(queueId, mode, trackUri, mediaItem.artists?.firstOrNull()?.name, mediaItem.name)
        }

        val prev = queueTracking[queueId]
        if (prev != null && prev.track.uri != trackUri) {
            val listenedMs = now - prev.startTime
            val wasManualSkip = manualSkipByQueue.remove(queueId) == prev.track.uri
            val wasQueueReplacement = queueReplacementByQueue.remove(queueId) == prev.track.uri
            if (shouldRecordPlay(listenedMs, wasManualSkip, wasQueueReplacement)) {
                scope.launch {
                    try {
                        val enrichedTrack = enrichTrackGenresForHistory(prev.track, prev.artists)
                        playHistoryRepository.recordPlay(
                            enrichedTrack, queueId, listenedMs, prev.artists,
                            origin = prev.origin
                        )
                        smartListeningRepository.recordListen(
                            track = enrichedTrack,
                            artists = prev.artists,
                            listenedMs = listenedMs,
                            origin = prev.origin
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Play history failed: ${e.message}")
                    }
                }
            }
        }

        if (prev == null || prev.track.uri != trackUri) {
            Log.d(TAG, "New track: $trackUri")
            val artists = mediaItem.artists
                ?.mapNotNull { a ->
                    val rawKey = MediaIdentity.canonicalArtistKey(itemId = a.itemId, uri = a.uri)
                        ?: return@mapNotNull null
                    val key = if (!rawKey.startsWith("library://")) {
                        resolveLibraryArtistUri(a.name, rawKey)
                    } else {
                        rawKey
                    }
                    key to a.name
                } ?: emptyList()

            // Start with track-level metadata genres when present, then enrich from artist cache.
            val trackMetadataGenres = normalizeGenres(mediaItem.metadata?.genres)

            // Resolve genres from cache immediately if available. The primary artist's only,
            // see enrichTrackGenresForHistory.
            val primaryArtist = mediaItem.artists?.firstOrNull()
            val cachedGenres = primaryArtist?.let { artistGenreCache[it.uri] }.orEmpty()
            val initialGenres = distinctGenres(trackMetadataGenres + cachedGenres)

            val track = Track(
                itemId = mediaItem.itemId,
                provider = mediaItem.provider,
                name = mediaItem.name,
                uri = mediaItem.uri,
                duration = mediaItem.duration,
                artistNames = mediaItem.artists?.joinToString(", ") { it.name } ?: "",
                albumName = mediaItem.album?.name ?: "",
                imageUrl = imageResolver.resolveItemWithAlbumFallback(mediaItem),
                artistItemId = mediaItem.artists?.firstOrNull()?.itemId,
                artistProvider = mediaItem.artists?.firstOrNull()?.provider,
                albumItemId = mediaItem.album?.itemId,
                albumProvider = mediaItem.album?.provider,
                artistUri = mediaItem.artists?.firstOrNull()?.let { a ->
                    val rawKey = MediaIdentity.canonicalArtistKey(itemId = a.itemId, uri = a.uri)
                    if (rawKey != null && !rawKey.startsWith("library://")) {
                        resolveLibraryArtistUri(a.name, rawKey)
                    } else rawKey
                },
                artistUris = mediaItem.artists
                    ?.mapNotNull { artist ->
                        val rawKey = MediaIdentity.canonicalArtistKey(itemId = artist.itemId, uri = artist.uri)
                            ?: return@mapNotNull null
                        if (!rawKey.startsWith("library://")) {
                            resolveLibraryArtistUri(artist.name, rawKey)
                        } else rawKey
                    }
                    ?.distinct()
                    ?: emptyList(),
                albumUri = MediaIdentity.canonicalAlbumKey(
                    itemId = mediaItem.album?.itemId,
                    uri = mediaItem.album?.uri
                ),
                genres = initialGenres,
                year = sanitizeYear(mediaItem.album?.year ?: mediaItem.year),
                lyrics = mediaItem.metadata?.lyrics,
                lrcLyrics = mediaItem.metadata?.lrcLyrics
            )
            queueTracking[queueId] = QueueTrackingState(track, artists, now, playOriginForQueue(queueId))
            maybeAutoSkipBlockedTrack(
                queueId = queueId,
                track = track,
                artistUris = artists.map { it.first },
                trigger = "queue_update"
            )
            scheduleBlockedQueueCleanup(queueId, reason = "queue_update")

            // Fetch genres async when the primary artist's are not cached
            if (primaryArtist != null && primaryArtist.uri.isNotBlank() &&
                !artistGenreCache.containsKey(primaryArtist.uri)
            ) {
                scope.launch { fetchAndApplyGenres(primaryArtist, queueId, trackUri, track.name) }
            }
        }
    }

    /**
     * MusicBrainz genres for an artist name, resolving live when they are not
     * cached yet. Safe to call live ONLY from the background scope: the resolver
     * is rate-limited to one request per second. [trackName] is a recording of
     * this artist, which tells it apart from a namesake: "Aes Dana" alone found a
     * black metal band, while the ambient project's own recording finds it.
     */
    private suspend fun musicBrainzGenres(name: String, trackName: String?): List<String> =
        try {
            musicBrainzGenreResolver.resolve(name, trackHint = trackName)
        } catch (e: Exception) {
            Log.w(TAG, "MusicBrainz lookup failed for '$name': ${e.message}")
            emptyList()
        }

    @VisibleForTesting
    internal suspend fun enrichTrackGenresForHistory(
        track: Track,
        artists: List<Pair<String, String>>
    ): Track {
        // MusicBrainz first: a curated taxonomy tied to an artist ENTITY, where
        // Last.fm gave free-text crowd tags matched on a name. This runs on a
        // background scope (see the caller), so MusicBrainz's 1 req/s ceiling
        // costs nothing - a track lasts minutes, this needs a second.
        //
        // The PRIMARY artist's genres only, here and in every fallback below. The play
        // is recorded with these genres on the track and on its primary artist, so a
        // guest's genres became the primary artist's own: Gunship collected Dave
        // Lombardo's death metal from one song. Credited artists get their own genres
        // from the enricher.
        val primary = artists.firstOrNull()
        primary?.let { (_, name) ->
            val tags = musicBrainzGenres(name, track.name)
            if (tags.isNotEmpty()) {
                Log.d(TAG, "History genres from MusicBrainz '$name': $tags")
                return track.copy(genres = tags)
            }
        }

        // Fall back to MA provider genres + artist cache
        val mergedGenres = LinkedHashSet<String>()
        mergedGenres.addAll(normalizeGenres(track.genres))
        primary?.let { (artistUri, _) ->
            artistGenreCache[artistUri]?.let { mergedGenres.addAll(normalizeGenres(it)) }
        }
        if (mergedGenres.isNotEmpty()) {
            return track.copy(genres = mergedGenres.toList())
        }

        // Fall back to MA metadata chain
        val trackMeta = fetchMediaItem(
            command = MaCommands.Music.TRACKS_GET,
            ref = trackRef(track)
        )
        mergedGenres.addAll(normalizeGenres(trackMeta?.metadata?.genres))
        if (mergedGenres.isNotEmpty()) {
            Log.d(TAG, "History genres from track metadata for ${track.uri}: $mergedGenres")
            return track.copy(genres = mergedGenres.toList())
        }

        val albumMeta = fetchMediaItem(
            command = MaCommands.Music.ALBUMS_GET,
            ref = albumRef(track, trackMeta)
        )
        mergedGenres.addAll(normalizeGenres(albumMeta?.metadata?.genres))
        if (mergedGenres.isNotEmpty()) {
            Log.d(TAG, "History genres from album metadata for ${track.uri}: $mergedGenres")
            return track.copy(genres = mergedGenres.toList())
        }

        val artistRefs = primaryArtistRefs(track, trackMeta, primary)
        artistRefs.forEach { ref ->
            val artistMeta = fetchMediaItem(
                command = MaCommands.Music.ARTISTS_GET,
                ref = ref
            )
            val artistGenres = normalizeGenres(artistMeta?.metadata?.genres)
            if (artistGenres.isNotEmpty()) {
                mergedGenres.addAll(artistGenres)
            }
        }
        if (mergedGenres.isNotEmpty()) {
            Log.d(TAG, "History genres from MA artist metadata for ${track.uri}: $mergedGenres")
        } else {
            Log.d(TAG, "No genres found (MA + MusicBrainz) for ${track.uri}")
        }
        return track.copy(genres = mergedGenres.toList())
    }

    private suspend fun fetchMediaItem(command: String, ref: MaItemRef?): ServerMediaItem? {
        if (ref == null) return null
        return try {
            val result = wsClient.sendCommand(
                command = command,
                args = ItemRefLazyArgs(
                    itemId = ref.itemId,
                    provider = ref.provider,
                    lazy = true
                ),
                timeoutMs = HISTORY_GENRE_LOOKUP_TIMEOUT_MS
            )
            result?.let { json.decodeFromJsonElement<ServerMediaItem>(it) }
        } catch (e: Exception) {
            Log.d(TAG, "History genre lookup failed for $command ${ref.provider}/${ref.itemId}: ${e.message}")
            null
        }
    }

    private fun trackRef(track: Track): MaItemRef? {
        if (!track.itemId.isBlank() && !track.provider.isBlank()) {
            return MaItemRef(itemId = track.itemId, provider = track.provider)
        }
        return parseMaItemRef(track.uri)
    }

    private fun albumRef(track: Track, trackMeta: ServerMediaItem?): MaItemRef? {
        val fromTrackMeta = trackMeta?.album?.let { album ->
            if (album.itemId.isNotBlank() && album.provider.isNotBlank()) {
                MaItemRef(itemId = album.itemId, provider = album.provider)
            } else null
        }
        if (fromTrackMeta != null) return fromTrackMeta

        if (!track.albumItemId.isNullOrBlank() && !track.albumProvider.isNullOrBlank()) {
            return MaItemRef(itemId = track.albumItemId, provider = track.albumProvider)
        }
        return parseMaItemRef(track.albumUri)
    }

    /** The primary artist's refs as each source names it (several providers can know it). */
    private fun primaryArtistRefs(
        track: Track,
        trackMeta: ServerMediaItem?,
        primary: Pair<String, String>?
    ): List<MaItemRef> {
        val refs = linkedSetOf<MaItemRef>()

        trackMeta?.artists?.firstOrNull()
            ?.let { artist ->
                if (artist.itemId.isNotBlank() && artist.provider.isNotBlank()) {
                    MaItemRef(itemId = artist.itemId, provider = artist.provider)
                } else parseMaItemRef(artist.uri)
            }
            ?.let { refs.add(it) }

        primary?.let { (uri, _) -> parseMaItemRef(uri) }?.let { refs.add(it) }

        if (!track.artistItemId.isNullOrBlank() && !track.artistProvider.isNullOrBlank()) {
            refs.add(MaItemRef(itemId = track.artistItemId, provider = track.artistProvider))
        } else {
            parseMaItemRef(track.artistUri)?.let { refs.add(it) }
        }

        return refs.take(HISTORY_ARTIST_LOOKUP_LIMIT)
    }

    private fun parseMaItemRef(uri: String?): MaItemRef? {
        val raw = uri?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val provider = raw.substringBefore("://", "").trim()
        if (provider.isEmpty()) return null
        val path = raw.substringAfter("://", "")
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
        if (path.isEmpty()) return null
        val itemId = path.substringAfterLast('/').trim()
        if (itemId.isEmpty()) return null
        return MaItemRef(itemId = itemId, provider = provider)
    }

    private fun resolveLibraryArtistUri(name: String, fallback: String): String {
        libraryArtistUriCache[name]?.let { return it }
        // Async resolve for next time
        scope.launch {
            val resolved = playHistoryRepository.resolveLibraryArtistUri(name)
            if (resolved != null) libraryArtistUriCache[name] = resolved
        }
        return fallback
    }

    /**
     * Normalized names, one per genre. Duplicates are judged by [genreKey], the
     * rule Music Assistant uses, so a provider reporting both "synth-pop" and
     * "synthpop" yields one genre; the first spelling is kept.
     */
    private fun normalizeGenres(genres: List<String>?): List<String> {
        if (genres.isNullOrEmpty()) return emptyList()
        val seen = linkedSetOf<String>()
        val result = mutableListOf<String>()
        genres.forEach { raw ->
            val value = normalizeGenre(raw)
            if (value.isEmpty()) return@forEach
            if (seen.add(genreKey(value))) {
                result.add(value)
            }
        }
        return result
    }

    private fun sanitizeYear(year: Int?): Int? = year?.takeIf { it > 0 }

    private fun maybeAutoSkipBlockedTrack(
        queueId: String,
        track: Track?,
        artistUris: List<String>,
        trigger: String
    ) {
        // Accept the selected player id OR its active (group) queue id: for a
        // synced member the caller passes the group queue, and `next` is sent to
        // that queue/group player, which advances the shared playback.
        if (queueId != selectedPlayerId && queueId != effectiveQueueId()) return
        val currentTrack = track ?: return
        if (currentTrack.uri.isBlank()) return
        val filteredArtists = currentFilteredArtists(queueId)
        if (filteredArtists.isEmpty()) return

        val distinctUris = artistUris
            .mapNotNull { MediaIdentity.canonicalArtistKey(uri = it) }
            .distinct()
        if (distinctUris.none { it in filteredArtists }) return

        val now = System.currentTimeMillis()
        val last = blockedAutoSkipByQueue[queueId]
        if (last != null && last.first == currentTrack.uri && now - last.second < BLOCKED_AUTO_SKIP_COOLDOWN_MS) {
            return
        }
        blockedAutoSkipByQueue[queueId] = currentTrack.uri to now

        scope.launch {
            try {
                playerCmd("next", queueId)
                Log.d(TAG, "Auto-skipped blocked track (${currentTrack.uri}) via $trigger")
            } catch (e: Exception) {
                Log.w(TAG, "Auto-skip blocked track failed: ${e.message}")
            }
        }
    }

    private fun scheduleBlockedQueueCleanup(requestedId: String, reason: String, force: Boolean = false) {
        // Normalise to the selected player's ACTIVE queue id. For a synced group
        // member that is the GROUP queue (e.g. syncgroup_*), not the member's own
        // id. Callers pass either the selected player id (select / filter /
        // blocked-update) or an event queue id; both are accepted but the cleanup
        // and its forced coordinator refresh always run against the canonical
        // queue. Keying the shared coordinator snapshot by a member id (the old
        // behaviour) raced the debounced trigger snapshot and left the Queue
        // screen stuck on the spinner / showing a stale member queue.
        val queueId = effectiveQueueId() ?: return
        if (requestedId != selectedPlayerId && requestedId != queueId) return
        blockedCleanupPacer.request(queueId, reason, force)
    }

    /** Run by [blockedCleanupPacer], at once or when its cooldown ends. */
    private fun startBlockedQueueCleanup(queueId: String, reason: String) {
        // A run that waited out the cooldown checks again: the selection may have moved on.
        if (effectiveQueueId() != queueId) return
        blockedQueueCleanupJob?.cancel()
        blockedQueueCleanupJob = scope.launch {
            purgeBlockedTracksFromQueue(queueId, reason)
        }
    }

    private suspend fun purgeBlockedTracksFromQueue(queueId: String, reason: String) {
        val blocked = blockedArtistUrisSnapshot
        val suppressed = try {
            val smartEnabled = settingsRepository.smartListeningEnabled.first()
            if (smartEnabled && shouldApplySuppressedFiltering(queueId)) {
                smartListeningRepository.getSuppressedArtistUris(days = 120)
            } else {
                emptySet()
            }
        } catch (_: Exception) {
            emptySet()
        }
        suppressedArtistUrisSnapshot = suppressed
        val filteredArtists = blocked + suppressed
        if (filteredArtists.isEmpty()) return

        try {
            // Source items from the canonical snapshot when it covers
            // the queue we're operating on. The coordinator's debounced
            // fetcher already issues one player_queues/items RPC per
            // queue change, so cleanup just consumes that data instead
            // of triggering a parallel RPC. If the snapshot is missing
            // or stale (different queueId), force a refresh through the
            // coordinator so we still get a single RPC per attempt and
            // the result is shared with future readers.
            // The whole queue, not the page the screens read. A blocked track sitting past
            // the first page used to survive the cleanup and play, which only became
            // reachable once a playlist started going to the server as a container with the
            // blocked tracks still in it.
            val queueItems = queueItemsCoordinator.allItems(
                queueId,
                total = _queueState.value?.takeIf { it.queueId == queueId }?.totalItems
            )
            if (queueItems.isEmpty()) return

            val currentTrackUri = queueTracking[queueId]?.track?.uri
                ?: _queueState.value?.currentItem?.track?.uri
            // MA refuses to delete anything the player already holds, and answers with a
            // warning we never see because these go out without awaiting a response. Asking
            // anyway meant re-sending the same doomed deletes on every queue event: five of
            // them, forever, for blocked tracks sitting behind the playhead of a 477 item
            // queue. The boundary is the server's own (helpers.committed_index).
            val queueForBoundary = _queueState.value?.takeIf { it.queueId == queueId }
            val committedIndex = queueForBoundary?.let { qs ->
                qs.indexInBuffer?.let { maxOf(qs.currentIndex, it) } ?: qs.currentIndex
            }
            val removeQueueItemIds = queueItems.mapIndexedNotNull { index, item ->
                if (committedIndex != null && index <= committedIndex) return@mapIndexedNotNull null
                val track = item.track ?: return@mapIndexedNotNull null
                val trackUri = track.uri.takeIf { it.isNotBlank() }
                if (!currentTrackUri.isNullOrBlank() && trackUri == currentTrackUri) {
                    return@mapIndexedNotNull null
                }
                if (artistFilterKeys(track).any { it in filteredArtists }) item.queueItemId else null
            }
            if (removeQueueItemIds.isEmpty()) return

            removeQueueItemIds.forEach { itemId ->
                wsClient.sendCommand(
                    MaCommands.PlayerQueues.DELETE_ITEM,
                    DeleteQueueItemArgs(queueId = queueId, itemIdOrIndex = itemId),
                    awaitResponse = false
                )
            }
            Log.d(
                TAG,
                "Removed ${removeQueueItemIds.size} filtered track(s) from queue $queueId via $reason " +
                    "(mode=${queueFilterModeByQueue[queueId] ?: PlayerRepository.QueueFilterMode.NORMAL}, blocked=${blocked.size}, suppressed=${suppressed.size})"
            )
        } catch (e: Exception) {
            Log.w(TAG, "purgeBlockedTracksFromQueue failed: ${e.message}")
        }
    }

    private fun currentFilteredArtists(queueId: String): Set<String> {
        val blocked = blockedArtistUrisSnapshot
        if (!smartListeningEnabledSnapshot || !shouldApplySuppressedFiltering(queueId)) {
            return blocked
        }
        return blocked + suppressedArtistUrisSnapshot
    }

    private fun shouldApplySuppressedFiltering(queueId: String): Boolean {
        return when (queueFilterModeByQueue[queueId] ?: PlayerRepository.QueueFilterMode.NORMAL) {
            PlayerRepository.QueueFilterMode.NORMAL -> false
            PlayerRepository.QueueFilterMode.SMART_GENERATED,
            PlayerRepository.QueueFilterMode.RADIO_SMART,
            PlayerRepository.QueueFilterMode.AI_GENERATED -> true
        }
    }

    /** Genres of a track's PRIMARY artist for the tracked item (see enrichTrackGenresForHistory). */
    private suspend fun fetchAndApplyGenres(
        artist: ServerMediaItem,
        queueId: String,
        trackUri: String,
        trackName: String
    ) {
        Log.d(TAG, "fetchAndApplyGenres: ${artist.name}(${artist.itemId})")
        val allGenres = mutableSetOf<String>()
        // MusicBrainz first, then the MA server (see enrichTrackGenresForHistory).
        val tags = musicBrainzGenres(artist.name, trackName)
        if (tags.isNotEmpty()) {
            Log.d(TAG, "MusicBrainz genres for ${artist.name}: $tags")
            allGenres.addAll(tags)
            artistGenreCache[artist.uri] = tags
        } else {
            // Fall back to MA server if MusicBrainz returned nothing
            try {
                val result = wsClient.sendCommand(
                    MaCommands.Music.ARTISTS_GET,
                    ItemRefLazyArgs(
                        itemId = artist.itemId,
                        provider = artist.provider,
                        lazy = true
                    )
                )
                val genres = normalizeGenres(
                    result?.let {
                        json.decodeFromJsonElement<ServerMediaItem>(it)
                    }?.metadata?.genres
                )
                Log.d(TAG, "MA genres for ${artist.name}: $genres")
                artistGenreCache[artist.uri] = genres
                allGenres.addAll(genres)
            } catch (e: Exception) {
                Log.w(TAG, "MA genre fetch failed for ${artist.name}: ${e.message}")
                artistGenreCache[artist.uri] = emptyList()
            }
        }
        // Include already-known genres already attached to the tracked item (track metadata / previous cache).
        queueTracking[queueId]?.track?.genres?.let { allGenres.addAll(it) }
        if (allGenres.isNotEmpty()) {
            queueTracking.computeIfPresent(queueId) { _, state ->
                if (state.track.uri == trackUri) {
                    state.copy(track = state.track.copy(genres = allGenres.toList()))
                } else state
            }
            Log.d(TAG, "Genres resolved for $trackUri: $allGenres")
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
                val trackImg = queueTracking[sp.playerId]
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
        _queueState.value = null
        resetPosition()
        trackDuration = 0.0
        favoriteOverride = null
        favoriteOverrideUri = null
        stopPositionTicker()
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
            scheduleBlockedQueueCleanup(effectivePlayerId, reason = "select_player", force = true)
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

    /**
     * Why a play from [queueId] happened, derived from the queue's own filter mode.
     *
     * No new bookkeeping is needed for this: a generated queue already marks itself
     * as such so that blocked/suppressed filtering applies to it, and every manual
     * play path (library, artist, album, search, Android Auto) sets the mode back to
     * NORMAL. So the mode is exactly the question "did the engine put this here?".
     *
     * A mode we have never seen for this queue reads as UNKNOWN rather than ORGANIC:
     * claiming an unproven play as real taste is the mistake this column exists to
     * stop.
     */
    private fun playOriginForQueue(queueId: String): PlayOrigin = playOriginOf(queueFilterModeByQueue[queueId])

    override fun setQueueFilterMode(playerId: String, mode: PlayerRepository.QueueFilterMode) {
        // Key the filter mode by the player's ACTIVE queue id, the same id the
        // cleanup/auto-skip read paths use (`effectiveQueueId()`). For a synced
        // group member that is the group queue, not the member's own id; storing
        // under the own id (the old behaviour) meant the grouped read missed and
        // Smart Mix / Genre Radio suppressed-artist filtering silently fell back
        // to NORMAL on a sync group. Solo is unchanged (active queue id == own id).
        val queueId = effectiveQueueId(playerId) ?: playerId
        queueFilterModeByQueue[queueId] = mode
        // Whatever the app put on this queue now, it is no longer a list it generated.
        generatedQueueContent.remove(queueId)
        if (playerId == selectedPlayerId) {
            scheduleBlockedQueueCleanup(queueId, reason = "queue_filter_mode", force = true)
        }
    }

    override fun prepareQueueFilterMode(
        playerId: String,
        mode: PlayerRepository.QueueFilterMode,
        delivered: List<Track>,
        name: String?
    ): PlayerRepository.QueueFilterMode? {
        val queueId = effectiveQueueId(playerId) ?: playerId
        if (delivered.isEmpty()) {
            generatedQueueContent.remove(queueId)
        } else {
            generatedQueueContent[queueId] = GeneratedQueueContent.of(delivered, name)
        }
        return queueFilterModeByQueue.put(queueId, mode)
    }

    override fun isGeneratedQueue(playerId: String, mode: PlayerRepository.QueueFilterMode): Boolean {
        val queueId = effectiveQueueId(playerId) ?: playerId
        val content = generatedQueueContent[queueId] ?: return false
        return queueFilterModeByQueue[queueId] == mode && content.playback != GeneratedQueuePlayback.LOST
    }

    override fun generatedQueue(playerId: String, mode: PlayerRepository.QueueFilterMode): PlayerRepository.GeneratedQueue? {
        if (!isGeneratedQueue(playerId, mode)) return null
        val content = generatedQueueContent[effectiveQueueId(playerId) ?: playerId] ?: return null
        return PlayerRepository.GeneratedQueue(content.name, content.orderedUris)
    }

    /**
     * Follows, from the queue's own updates, whether a queue still plays the list the app
     * generated for it. Only [isGeneratedQueue] reads the result. The mode and the list are not
     * changed here, so the filtering of a mix and its handling at a disconnect stay as they are.
     */
    private fun observeGeneratedQueue(serverQueue: ServerQueue) {
        generatedQueueContent.computeIfPresent(serverQueue.queueId) { _, content ->
            val item = serverQueue.currentItem?.mediaItem
            val held = item?.let { content.holds(it.uri, trackIdentityKey(it.artists?.firstOrNull()?.name, it.name)) }
            content.observed(hasItems = serverQueue.items > 0, currentItemHeld = held)
        }
    }

    /** The stored mode of a queue, for tests of what the generated-queue check leaves untouched. */
    @VisibleForTesting
    internal fun filterModeOf(queueId: String): PlayerRepository.QueueFilterMode? = queueFilterModeByQueue[queueId]

    override fun endGeneratedQueue(playerId: String, mode: PlayerRepository.QueueFilterMode) {
        val queueId = effectiveQueueId(playerId) ?: playerId
        if (queueFilterModeByQueue[queueId] == mode) setQueueFilterMode(playerId, PlayerRepository.QueueFilterMode.NORMAL)
    }

    override fun extendGeneratedQueue(playerId: String, tracks: List<Track>) {
        val queueId = effectiveQueueId(playerId) ?: playerId
        generatedQueueContent.computeIfPresent(queueId) { _, content -> content.plus(tracks) }
    }

    override fun commitQueueFilterMode(playerId: String) {
        val queueId = effectiveQueueId(playerId) ?: playerId
        // Only what the queue reports from here on says whether it plays the list: an update
        // that arrived while the replace was on its way may still describe the old queue.
        generatedQueueContent.computeIfPresent(queueId) { _, content -> content.with(GeneratedQueuePlayback.UNCONFIRMED) }
        if (playerId == selectedPlayerId) {
            scheduleBlockedQueueCleanup(queueId, reason = "queue_filter_mode", force = true)
        }
    }

    override fun revertQueueFilterMode(playerId: String, previous: PlayerRepository.QueueFilterMode?) {
        val queueId = effectiveQueueId(playerId) ?: playerId
        generatedQueueContent.remove(queueId)
        if (previous == null) queueFilterModeByQueue.remove(queueId) else queueFilterModeByQueue[queueId] = previous
    }

    /**
     * At a disconnect, sets aside the mode of every queue holding a list the app generated, and
     * forgets the others as before.
     *
     * The mode used to be forgotten for every queue, so after a network handover the rest of a
     * mix was recorded as UNKNOWN and its suppressed artists were no longer removed. Keeping it
     * outright is not safe either: while the app was away another client may have put the
     * listener's own music on the queue, and filtering that as a mix would remove tracks from
     * it. So the mode is held back, with no effect, until [recheckGeneratedQueue] sees the
     * queue again.
     */
    private fun setAsideGeneratedModes() {
        moveGeneratedModesAside(queueFilterModeByQueue, generatedQueueContent.keys, generatedModesAwaitingRecheck)
    }

    /**
     * The first sight of a queue after a reconnect: its mode comes back only if the current
     * track is one the app sent, matched by uri or by recording, since the server may play
     * another version of a requested track. Anything else means the queue was replaced.
     */
    private fun recheckGeneratedQueue(
        queueId: String,
        mode: PlayerRepository.QueueFilterMode,
        trackUri: String,
        leadArtist: String?,
        trackName: String?
    ) {
        val content = generatedQueueContent[queueId]
        if (content != null && content.holds(trackUri, trackIdentityKey(leadArtist, trackName))) {
            queueFilterModeByQueue[queueId] = mode
            Log.d(TAG, "Reconnect: $queueId still plays its generated list, keeping $mode")
        } else {
            generatedQueueContent.remove(queueId)
            Log.d(TAG, "Reconnect: $queueId no longer plays its generated list, dropping $mode")
        }
    }

    override suspend fun refreshActiveQueue() {
        val id = effectiveQueueId() ?: return
        refreshQueueForPlayerWithRetry(id)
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
     * Every artist key a track can be filtered under.
     *
     * The name-resolved library uri is an ADDITION, never a replacement. It used to
     * substitute for the provider uri, so a stale name to library mapping (the cache is
     * filled once per connect, and library ids get reused) threw away the very uri the
     * block was stored under: a blocked artist kept a track in the queue because their
     * provider uri resolved to a library id that now belongs to somebody else.
     */
    private fun artistFilterKeys(track: Track): List<String> {
        val raw = buildList {
            track.artistUri?.let { add(it) }
            addAll(track.artistUris)
            track.artistItemId?.let { id ->
                MediaIdentity.canonicalArtistKey(itemId = id, uri = track.artistUri)?.let { add(it) }
            }
        }
        return raw + raw.mapNotNull { rawKey ->
            if (rawKey.startsWith(LIBRARY_URI_PREFIX)) {
                null
            } else {
                resolveLibraryArtistUri(track.artistNames, rawKey).takeIf { it != rawKey }
            }
        }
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
        val filtered = currentFilteredArtists(queueId)
        if (filtered.isEmpty()) return false
        return artistFilterKeys(track).any { it in filtered }
    }

    override fun isArtistUriBlocked(artistUri: String): Boolean =
        artistUri in blockedArtistUrisSnapshot

    /**
     * Whether this artist is blocked, under the uri given OR under the library uri their name
     * resolves to.
     *
     * The name-resolved uri is an ADDITION, never a replacement. Replacing threw away the very
     * uri the block was stored under: on this library "Various Artists" is blocked as
     * `deezer://artist/5080` and `library://artist/177`, while the name cache resolves the name
     * to `library://artist/189`, so every check answered no and the first three tracks of a
     * compilation played before the queue cleanup caught them. That cleanup already keeps both
     * keys, which is why it kept working and hid this.
     */
    override fun isArtistBlocked(artistName: String, artistUri: String): Boolean {
        if (artistUri in blockedArtistUrisSnapshot) return true
        if (artistUri.startsWith(LIBRARY_URI_PREFIX)) return false
        return resolveLibraryArtistUri(artistName, artistUri) in blockedArtistUrisSnapshot
    }

    override fun hasBlockedArtists(): Boolean =
        blockedArtistUrisSnapshot.isNotEmpty()

    override suspend fun next(playerId: String) {
        if (audiobookChapterSkip(playerId, forward = true)) return
        Log.d("sendspindbg", "WS>>> next($playerId)")
        maybeRecordManualSkip(playerId)
        advanceToNext(playerId)
    }

    override suspend fun skipWithoutSignal(playerId: String) {
        if (audiobookChapterSkip(playerId, forward = true)) return
        Log.d("sendspindbg", "WS>>> skipWithoutSignal($playerId)")
        // The caller has already said what it thinks of the track. Filing a
        // skip on top would count one judgement twice.
        markManualTransition(playerId)
        advanceToNext(playerId)
    }

    private suspend fun advanceToNext(playerId: String) {
        _discontinuityCommands.tryEmit(PlayerDiscontinuityCommand(playerId, PlayerDiscontinuityCommand.Kind.NEXT))
        playerCmd("next", playerId)
    }

    override suspend fun previous(playerId: String) {
        if (audiobookChapterSkip(playerId, forward = false)) return
        Log.d("sendspindbg", "WS>>> previous($playerId)")
        markManualTransition(playerId)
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
                Log.d("sendspindbg", "external $direction ignored: seek mode with an unknown duration")
            is ExternalSkipAction.Seek -> {
                // A seek, never a queue command: on an audiobook a queue next wedges the Sendspin
                // gate (see audiobookChapterSkip), and seek() stops short of the end.
                Log.d(
                    "sendspindbg",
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
        val current = chapters.indexOfLast { elapsed + CHAPTER_BOUNDARY_EPSILON_S >= it.start }.coerceAtLeast(0)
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
            Log.d("sendspindbg", "audiobook ${if (forward) "next" else "previous"} chapter -> seek ${it}s")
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
            Log.d("sendspindbg", "seek clamp: $position → $clamped (duration=$durationSec)")
        }
        Log.d("sendspindbg", "WS>>> seek($playerId, ${clamped}s)")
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
        return try {
            val obj = result?.jsonObject ?: return null
            val values = obj["values"]?.jsonObject
            fun JsonElement.configValue(): String? = when (this) {
                is JsonPrimitive -> contentOrNull
                is JsonObject -> this["value"]?.jsonPrimitive?.contentOrNull
                else -> null
            }
            fun JsonElement.configBool(): Boolean? = when (this) {
                is JsonPrimitive -> booleanOrNull
                is JsonObject -> this["value"]?.jsonPrimitive?.booleanOrNull
                else -> null
            }
            fun JsonElement.configInt(): Int? = when (this) {
                is JsonPrimitive -> intOrNull
                is JsonObject -> this["value"]?.jsonPrimitive?.intOrNull
                else -> null
            }

            val configName = obj["name"]?.jsonPrimitive?.contentOrNull
                ?: obj["default_name"]?.jsonPrimitive?.contentOrNull ?: ""

            // Like output_channels below, a universal player carries the Sendspin format once
            // per output protocol, so the key is resolved to the protocol in use.
            val formatKey = values?.let { resolveProtocolConfigKey(it, "preferred_sendspin_format") }
            val formatEntry = formatKey?.let { values[it] }
            val formatOptions = (formatEntry as? JsonObject)?.get("options")
                ?.jsonArray
                ?.mapNotNull { opt ->
                    val o = opt.jsonObject
                    val title = o["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val value = o["value"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    FormatOption(title, value)
                }
                ?: emptyList()

            // The per-player Sendspin sync-delay config key varies (plain
            // `sendspin_sync_delay`, or `<sub>||protocol||sendspin_sync_delay`
            // for a protocol-wrapped player), so match by suffix and carry the
            // exact key for the save.
            val syncDelayKey = values?.keys?.firstOrNull { it.endsWith("sendspin_sync_delay") }
            val syncDelayEntry = syncDelayKey?.let { values[it] }

            // Same as the sync-delay key: the static-delay key is plain on a plain
            // player but protocol-wrapped (`<sub>||protocol||sendspin_static_delay`)
            // on a protocol player, so match by suffix instead of an exact key (an
            // exact "sendspin_static_delay" lookup missed wrapped players entirely).
            val staticDelayKey = values?.keys?.firstOrNull { it.endsWith("sendspin_static_delay") }
            val staticDelayEntry = staticDelayKey?.let { values[it] }

            // The sync_adjust of every output that has one, by output id; the bare entry
            // belongs to the player's native output.
            val syncAdjust = values?.entries.orEmpty().mapNotNull { (key, entry) ->
                val protocolId = when {
                    key == SYNC_ADJUST_KEY -> NATIVE_PROTOCOL_ID
                    key.endsWith("$PROTOCOL_KEY_SEPARATOR$SYNC_ADJUST_KEY") ->
                        key.removeSuffix("$PROTOCOL_KEY_SEPARATOR$SYNC_ADJUST_KEY")
                    else -> return@mapNotNull null
                }
                protocolId to IntSetting(key, entry.configInt() ?: 0)
            }.toMap()


            // Generic per-provider output codec (e.g. Sonos `output_codec`: flac/mp3/aac/wav).
            val outputCodecEntry = values?.get("output_codec")
            val outputCodecOptions = outputCodecEntry.choiceOptions()

            // Output channel mix (stereo/left/right/mono). A universal player carries one
            // entry per output protocol, so the key is resolved to the protocol in use.
            val outputChannelsKey = values?.let { resolveProtocolConfigKey(it, "output_channels") }
            val outputChannelsEntry = outputChannelsKey?.let { values[it] }

            PlayerConfig(
                name = configName,
                crossfadeMode = CrossfadeMode.fromApi(
                    values?.get("smart_fades_mode")?.configValue() ?: "disabled"
                ),
                volumeNormalization = values?.get("volume_normalization")?.configBool() ?: false,
                sendspinFormat = formatEntry?.configValue(),
                sendspinFormatOptions = formatOptions,
                sendspinFormatKey = formatKey,
                outputCodec = outputCodecEntry?.configValue(),
                outputCodecOptions = outputCodecOptions,
                outputChannels = outputChannelsEntry?.configValue(),
                outputChannelsOptions = outputChannelsEntry.choiceOptions(),
                outputChannelsKey = outputChannelsKey,
                sendspinStaticDelayMs = staticDelayEntry?.configInt(),
                sendspinStaticDelayKey = staticDelayKey,
                sendspinSyncDelayKey = syncDelayKey,
                sendspinSyncDelayMs = syncDelayEntry?.configInt(),
                sendspinSyncDelayDefault =
                    (syncDelayEntry as? JsonObject)?.get("default_value")?.jsonPrimitive?.intOrNull,
                sendspinDelayWaitsForPlayback =
                    syncDelayKey == null && staticDelayKey == null &&
                        values != null && hasUnregisteredSendspinOutput(values),
                syncAdjust = syncAdjust,
            )
        } catch (e: Exception) {
            Log.w(TAG, "getPlayerConfig failed: ${e.message}")
            null
        }
    }

    /**
     * The options of a choice entry as (title, value) pairs. MA sends them as objects with
     * `value` and `title`, older entries as bare strings; a missing title falls back to the
     * value in upper case, which is how the codec names read (flac -> FLAC).
     */
    private fun JsonElement?.choiceOptions(): List<FormatOption> =
        (this as? JsonObject)?.get("options")
            ?.jsonArray
            ?.mapNotNull { opt ->
                when (opt) {
                    is JsonObject -> {
                        val value = opt["value"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        val title = opt["title"]?.jsonPrimitive?.contentOrNull ?: value.uppercase()
                        FormatOption(title, value)
                    }
                    is JsonPrimitive -> opt.contentOrNull?.let { FormatOption(it.uppercase(), it) }
                    else -> null
                }
            }
            ?: emptyList()

    /**
     * Find the key of a per-protocol config entry among a player's config values.
     *
     * A plain player has the entry under its bare [suffix]. A player that can output over
     * several protocols also has one copy per protocol, as `<protocol>||protocol||<suffix>`.
     * Music Assistant applies the rendering player's own stored value and falls back to the
     * parent's, so a protocol copy that reads differently from the bare one is an override
     * and is the value actually being applied; a copy that reads the same is only inheriting
     * and the bare key stays the one to write. Among several overrides, or when there is no
     * bare key at all, the protocol that matters is the one named by
     * `preferred_output_protocol`, else the first whose `||protocol||enabled` is true, else
     * the first found. Returns null when no entry carries the suffix.
     */
    internal fun resolveProtocolConfigKey(values: JsonObject, suffix: String): String? {
        val wrappedSuffix = "$PROTOCOL_KEY_SEPARATOR$suffix"
        val wrapped = values.keys.filter { it.endsWith(wrappedSuffix) }
        val bare = suffix.takeIf { values.containsKey(it) }
        val candidates = if (bare == null) {
            wrapped
        } else {
            val bareValue = values[bare].entryValue()
            wrapped.filter { values[it].entryValue() != bareValue }
        }
        if (candidates.isEmpty()) return bare
        fun protocolOf(key: String) = key.removeSuffix(wrappedSuffix)
        val preferred = values["preferred_output_protocol"].entryValue()
        candidates.firstOrNull { protocolOf(it) == preferred }?.let { return it }
        candidates.firstOrNull { key ->
            val enabled = values["${protocolOf(key)}${PROTOCOL_KEY_SEPARATOR}enabled"]
            when (enabled) {
                is JsonPrimitive -> enabled.booleanOrNull
                is JsonObject -> enabled["value"]?.jsonPrimitive?.booleanOrNull
                else -> null
            } == true
        }?.let { return it }
        return candidates.first()
    }

    /**
     * True when the config lists an enabled Sendspin output that MA has not registered.
     *
     * MA registers a Sendspin output bridged over another protocol (Cast, AirPlay) only while
     * that protocol plays, and only a registered output has its entries in the config, the
     * delay among them. Until then the output shows as its `||protocol||enabled` toggle and,
     * for an experimental output, a warning. A registered output without a delay (an ESPHome
     * client) still lists its other entries, so it does not count.
     */
    internal fun hasUnregisteredSendspinOutput(values: JsonObject): Boolean {
        val enabledSuffix = "${PROTOCOL_KEY_SEPARATOR}enabled"
        return values.entries.any { (key, entry) ->
            val prefix = key.removeSuffix("enabled")
            key.endsWith(enabledSuffix) &&
                entry.entryField("category") == SENDSPIN_PROTOCOL_CATEGORY &&
                entry.entryValue() == "true" &&
                values.none { (other, otherEntry) ->
                    other != key && other.startsWith(prefix) &&
                        otherEntry.entryField("type") != CONFIG_ENTRY_TYPE_ALERT
                }
        }
    }

    private fun JsonElement?.entryField(name: String): String? =
        ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.contentOrNull

    /**
     * The value of a config entry, which the server sends either as the bare value or as an
     * object carrying it under `value`.
     */
    private fun JsonElement?.entryValue(): String? = when (this) {
        is JsonPrimitive -> contentOrNull
        is JsonObject -> this["value"]?.jsonPrimitive?.contentOrNull
        else -> null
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

    override fun updateCurrentTrackLyrics(plainLyrics: String?, lrcLyrics: String?) {
        val currentUri = _queueState.value?.currentItem?.track?.uri ?: return
        _queueState.update { qs ->
            val track = qs?.currentItem?.track ?: return@update qs
            if (track.uri != currentUri) return@update qs
            qs.copy(
                currentItem = qs.currentItem.copy(
                    track = track.copy(
                        lyrics = plainLyrics,
                        lrcLyrics = lrcLyrics
                    )
                )
            )
        }
    }

    override fun notifyQueueReplacement(queueId: String) {
        val current = queueTracking[queueId] ?: return
        queueReplacementByQueue[queueId] = current.track.uri
        Log.d(TAG, "Queue replacement flagged for ${current.track.name}")
    }

    override fun withdrawQueueReplacement(queueId: String) {
        // Only the mark set for the track still playing; a later track change consumed it already.
        val current = queueTracking[queueId] ?: return
        if (queueReplacementByQueue.remove(queueId, current.track.uri)) {
            Log.d(TAG, "Queue replacement withdrawn for ${current.track.name}")
        }
    }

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

    /**
     * Marks that the listener left this track by hand, so it is not filed as a
     * play, without reading anything into why.
     *
     * This is what `previous` does: going back means "I want the one before",
     * not "I dislike this". It used to record a full skip, and since you press
     * it within a second or two of the next track starting, that filed the
     * harshest signal the engine has against a track the listener had not even
     * heard. On a real history 15% of all skips sat in that bucket.
     */
    // Both marks are keyed by the player's ACTIVE queue id, as setQueueFilterMode is: play
    // tracking is keyed by queue, and for a sync group member that is the group's queue. Keyed by
    // the member's own id they missed, and a skip on a group was recorded as a full listen.
    private fun markManualTransition(playerId: String) {
        val queueId = effectiveQueueId(playerId) ?: playerId
        val current = queueTracking[queueId] ?: return
        if (!smartListeningEnabledSnapshot) return
        manualSkipByQueue[queueId] = current.track.uri
    }

    private fun maybeRecordManualSkip(playerId: String) {
        val queueId = effectiveQueueId(playerId) ?: playerId
        val current = queueTracking[queueId] ?: return
        if (!smartListeningEnabledSnapshot) return
        manualSkipByQueue[queueId] = current.track.uri
        val listenedMs = System.currentTimeMillis() - current.startTime
        scope.launch {
            try {
                smartListeningRepository.recordSkip(current.track, current.artists, listenedMs)
            } catch (e: Exception) {
                Log.w(TAG, "Skip signal failed: ${e.message}")
            }
        }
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
     * Send [command], and once more after a transient failure. [retryDecision], given for
     * a play or pause, is asked just before that second attempt; returns false when it
     * dropped the retry, true when the command went out.
     */
    private suspend fun sendPlayerCommandWithRetry(
        command: String,
        args: MaCommandArgs,
        awaitAck: Boolean = false,
        retryDecision: (() -> PlayerCommandRetry.Decision)? = null,
    ): Boolean {
        var attempt = 0
        var lastError: MaApiException? = null
        while (attempt < 2) {
            if (attempt > 0 && retryDecision != null) {
                when (retryDecision()) {
                    PlayerCommandRetry.Decision.RETRY -> Unit
                    PlayerCommandRetry.Decision.SUPERSEDED -> {
                        Log.d(TAG, "'$command' not retried: a newer play or pause for the player was issued")
                        return false
                    }
                    PlayerCommandRetry.Decision.PAUSE_OWNED_BY_CONTROLLER -> {
                        Log.d(TAG, "'$command' not retried: the pause is owed and is sent on the MA reconnect")
                        return false
                    }
                }
            }
            try {
                wsClient.sendCommand(command, args, awaitResponse = awaitAck)
                return true
            } catch (e: MaApiException) {
                if (!isTransientWsCommandError(e)) throw e
                lastError = e
                attempt++
                if (attempt >= 2) break
                Log.d(TAG, "Transient '$command' failure, waiting for reconnect and retrying")
                // The user is waiting on this command: do not leave the connection to an idle
                // retry that may be minutes away.
                wsClient.reconnectNow("'$command' with the socket down")
                withTimeoutOrNull(2_000) {
                    wsClient.connectionState.first { it is ConnectionState.Connected }
                }
                delay(250)
            }
        }
        throw lastError ?: MaApiException("WebSocket command failed", -1)
    }

    /**
     * Whether the command failed because the transport was down, so the reconnect
     * that is already under way makes it worth sending again.
     *
     * The code is authoritative. The message check below is kept because it costs
     * nothing and still catches an error raised somewhere that does not set the
     * code, but it must not be the only test: these strings are the `reason` text
     * passed to `failAllPending`, and matching on prose breaks the moment someone
     * rewords a log line.
     */
    private fun isTransientWsCommandError(e: MaApiException): Boolean {
        if (e.isConnectionLost) return true
        val msg = e.message?.lowercase() ?: return false
        return "websocket not connected" in msg ||
                "connection lost" in msg ||
                "connection closed" in msg
    }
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
                Track(
                    itemId = mi.itemId,
                    provider = mi.provider,
                    name = mi.name,
                    uri = mi.uri,
                    duration = mi.duration,
                    artistNames = mi.artists?.joinToString(", ") { it.name } ?: "",
                    albumName = mi.album?.name ?: "",
                    imageUrl = imageResolver.resolveItemWithAlbumFallback(mi),
                    favorite = mi.favorite,
                    artistItemId = mi.artists?.firstOrNull()?.itemId,
                    artistProvider = mi.artists?.firstOrNull()?.provider,
                    albumItemId = mi.album?.itemId,
                    albumProvider = mi.album?.provider,
                    artistUri = MediaIdentity.canonicalArtistKey(
                        itemId = mi.artists?.firstOrNull()?.itemId,
                        uri = mi.artists?.firstOrNull()?.uri
                    ),
                    artistUris = mi.artists
                        ?.mapNotNull { artist ->
                            MediaIdentity.canonicalArtistKey(itemId = artist.itemId, uri = artist.uri)
                        }
                        ?.distinct()
                        ?: emptyList(),
                    albumUri = MediaIdentity.canonicalAlbumKey(
                        itemId = mi.album?.itemId,
                        uri = mi.album?.uri
                    ),
                    genres = mi.metadata?.genres ?: emptyList(),
                    year = (mi.album?.year ?: mi.year)?.takeIf { it > 0 },
                    lyrics = mi.metadata?.lyrics,
                    lrcLyrics = mi.metadata?.lrcLyrics,
                    mediaType = MediaType.fromApi(mi.mediaType) ?: MediaType.TRACK,
                    chapters = mi.toChapters(),
                    authors = mi.authors ?: emptyList(),
                    narrators = mi.narrators ?: emptyList()
                )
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

/** Below this a track was passed through, not listened to. */
private const val PLAY_HISTORY_MIN_LISTENED_MS = 30_000L

/**
 * Whether a track the queue just moved off counts as listened to.
 *
 * Top-level so it can be tested without standing up a repository: constructing
 * one starts its event collectors, and against mocked flows those throw on a
 * background dispatcher and surface as a failure in whatever test runs next.
 *
 * All three conditions matter, and the middle one is why every transport command
 * that leaves a track by hand must still mark the transition even when it
 * records no opinion: `previous` deliberately files no skip, but if it also
 * stopped marking the move, going back after half a song would be recorded as a
 * genuine play and teach the engine the opposite of what happened.
 */
@VisibleForTesting
internal fun shouldRecordPlay(
    listenedMs: Long,
    wasManualSkip: Boolean,
    wasQueueReplacement: Boolean
): Boolean = listenedMs > PLAY_HISTORY_MIN_LISTENED_MS && !wasManualSkip && !wasQueueReplacement

/**
 * The tracks of a list the app generated for a queue, by uri and by recording identity
 * ([trackIdentityKey]), for telling after a reconnect whether the queue still plays that list.
 */
internal class GeneratedQueueContent(
    /** Insertion ordered, so [orderedUris] is the order the tracks were put on the queue. */
    private val uris: LinkedHashSet<String>,
    private val identityKeys: Set<String>,
    /** Whether the queue was seen playing this list. Read only by `isGeneratedQueue`. */
    val playback: GeneratedQueuePlayback = GeneratedQueuePlayback.UNCONFIRMED,
    /** The title of the list, when it has one (an AI mix). */
    val name: String? = null,
) {
    /** The tracks in the order they were put on the queue. */
    val orderedUris: List<String> get() = uris.toList()

    /** Whether the track with [uri] and [identityKey] is one of the list's tracks. */
    fun holds(uri: String, identityKey: String): Boolean =
        uri in uris || (identityKey.isNotBlank() && identityKey in identityKeys)

    /** The list with [tracks] added, for a list that grows while it plays. */
    fun plus(tracks: List<Track>): GeneratedQueueContent =
        of(tracks).let { added ->
            GeneratedQueueContent(LinkedHashSet(uris).apply { addAll(added.uris) }, identityKeys + added.identityKeys, playback, name)
        }

    fun with(playback: GeneratedQueuePlayback): GeneratedQueueContent =
        if (playback == this.playback) this else GeneratedQueueContent(uris, identityKeys, playback, name)

    /** The list after one update of its queue, see [nextGeneratedPlayback]. */
    fun observed(hasItems: Boolean, currentItemHeld: Boolean?): GeneratedQueueContent =
        with(nextGeneratedPlayback(playback, hasItems, currentItemHeld))

    companion object {
        fun of(tracks: List<Track>, name: String? = null) = GeneratedQueueContent(
            name = name,
            uris = tracks.mapNotNullTo(LinkedHashSet()) { it.uri.takeIf(String::isNotBlank) },
            identityKeys = tracks.mapNotNullTo(mutableSetOf()) { track ->
                // The lead artist as the queue reports it: the first credited one. Cutting the
                // joined names at a comma would split "Earth, Wind & Fire".
                trackIdentityKey(trackFirstArtistName(track), track.name).takeIf(String::isNotBlank)
            }
        )
    }
}

/** The origin recorded for a play on a queue with [mode]. A queue whose mode was never seen is not claimed as organic. */
internal fun playOriginOf(mode: PlayerRepository.QueueFilterMode?): PlayOrigin = when (mode) {
    PlayerRepository.QueueFilterMode.NORMAL -> PlayOrigin.ORGANIC
    PlayerRepository.QueueFilterMode.SMART_GENERATED -> PlayOrigin.SMART_MIX
    PlayerRepository.QueueFilterMode.RADIO_SMART -> PlayOrigin.GENRE_RADIO
    PlayerRepository.QueueFilterMode.AI_GENERATED -> PlayOrigin.AI_MIX
    null -> PlayOrigin.UNKNOWN
}

/**
 * What the updates of a queue have shown about the list the app generated for it.
 *
 * It answers one question, for a mix that is still being appended to: does the queue still play
 * the mix? The stored mode cannot answer it, because a queue can lose the mix without the app
 * doing anything: another client replaces it, it is cleared, or it is transferred to another
 * player and the source queue is left empty.
 */
internal enum class GeneratedQueuePlayback {
    /**
     * No update since the list was sent has shown one of its tracks as the current item. A
     * state that was not observed is not a negative, so the list still counts as playing.
     */
    UNCONFIRMED,

    /** An update showed a track of the list as the current item. */
    PLAYING,

    /** After [PLAYING], an update showed an empty queue or a current item that is not of the list. */
    LOST,
}

/**
 * The state after one queue update. [currentItemHeld] is null when the update names no current
 * item, and otherwise says whether the current item is a track of the list.
 *
 * - While [GeneratedQueuePlayback.UNCONFIRMED], another current item is not read as a loss. The
 *   first update after the replace is not proven to carry the new current item already. The
 *   cost: a queue replaced by another client before the first update of the app's own start is
 *   missed. And when the server plays versions whose uri and recording identity both differ
 *   from what was sent, the state never leaves UNCONFIRMED, and the check is the mode and the
 *   list alone.
 * - [GeneratedQueuePlayback.LOST] is final for a list. A listener who adds a track of their own
 *   to the mix therefore ends the appends when that track plays. That is acceptable while the
 *   appends last seconds. A continuation near the end of the queue (the planned next step of
 *   the AI mix) must revisit it, or one added track would cost the listener the continuation.
 */
internal fun nextGeneratedPlayback(
    current: GeneratedQueuePlayback,
    hasItems: Boolean,
    currentItemHeld: Boolean?,
): GeneratedQueuePlayback = when (current) {
    GeneratedQueuePlayback.LOST -> GeneratedQueuePlayback.LOST
    GeneratedQueuePlayback.UNCONFIRMED ->
        if (hasItems && currentItemHeld == true) GeneratedQueuePlayback.PLAYING else GeneratedQueuePlayback.UNCONFIRMED
    // An update that names no current item says nothing about what plays, so it changes nothing.
    GeneratedQueuePlayback.PLAYING ->
        if (!hasItems || currentItemHeld == false) GeneratedQueuePlayback.LOST else GeneratedQueuePlayback.PLAYING
}

/**
 * Moves the generated modes in [active] (those of queues in [generatedQueues]) into [awaiting]
 * and forgets every mode in [active].
 *
 * It runs on every Disconnected, Connecting and Error state, so a reconnect with retries runs it
 * several times in a row. [awaiting] is therefore added to and never cleared here: the first run
 * moves the modes, and a later run, which finds [active] already empty, must not wipe them. A
 * mode set during the reconnect is newer and replaces the one set aside for its queue.
 */
internal fun moveGeneratedModesAside(
    active: MutableMap<String, PlayerRepository.QueueFilterMode>,
    generatedQueues: Set<String>,
    awaiting: MutableMap<String, PlayerRepository.QueueFilterMode>,
) {
    for ((queueId, mode) in active) {
        if (mode != PlayerRepository.QueueFilterMode.NORMAL && queueId in generatedQueues) awaiting[queueId] = mode
    }
    active.clear()
}
