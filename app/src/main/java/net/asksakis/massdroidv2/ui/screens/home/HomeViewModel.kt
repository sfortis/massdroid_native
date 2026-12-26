package net.asksakis.massdroidv2.ui.screens.home

import net.asksakis.massdroidv2.ui.failureMessage
import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import net.asksakis.massdroidv2.data.sendspin.MemberDelay
import net.asksakis.massdroidv2.data.sendspin.MemberDelayResolver
import net.asksakis.massdroidv2.data.sendspin.OutputFineTune
import net.asksakis.massdroidv2.data.sendspin.SyncMemberSetup
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.asksakis.massdroidv2.data.repository.DynamicQueueSource
import net.asksakis.massdroidv2.data.repository.QueueTogglesCache
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.needsConnect
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.playback.SleepTimerBridge
import net.asksakis.massdroidv2.data.proximity.RoomDetector
import net.asksakis.massdroidv2.auto.AaProjectionObserver
import net.asksakis.massdroidv2.domain.model.GroupProviderOption
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.domain.player.RowPlayPause
import net.asksakis.massdroidv2.domain.player.rowPlayPause
import net.asksakis.massdroidv2.domain.model.PlayerConfig
import net.asksakis.massdroidv2.domain.player.QueueTransfer
import net.asksakis.massdroidv2.domain.player.QueueTransferOutcome
import net.asksakis.massdroidv2.domain.player.userMessage
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import javax.inject.Inject
import net.asksakis.massdroidv2.data.proximity.withRoomPlayer

private const val TAG = "HomeVM"

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val savedCredentialsConnector: net.asksakis.massdroidv2.data.websocket.SavedCredentialsConnector,
    @ApplicationContext context: Context,
    private val playerRepository: PlayerRepository,
    private val musicRepository: MusicRepository,
    private val settingsRepository: SettingsRepository,
    private val wsClient: MaWebSocketClient,
    private val proximityConfigStore: net.asksakis.massdroidv2.data.proximity.ProximityConfigStore,
    private val roomDetector: RoomDetector,
    private val sendspinManager: net.asksakis.massdroidv2.data.sendspin.SendspinManager,
    private val queueTogglesCache: QueueTogglesCache,
    private val sleepTimerBridge: SleepTimerBridge,
    val acoustic: net.asksakis.massdroidv2.data.sendspin.AcousticCalibrationCoordinator,
    private val groupAutoSync: net.asksakis.massdroidv2.data.sendspin.GroupAutoSync,
) : ViewModel() {

    /**
     * Player id the active sleep timer targets, or null if no timer is
     * running. PlayersScreen uses this to badge the corresponding row.
     */
    val sleepTimerTargetPlayerId: StateFlow<String?> = sleepTimerBridge.state
        .map { state ->
            when (state) {
                is SleepTimerBridge.State.Running -> state.playerId
                is SleepTimerBridge.State.FadingOut -> state.playerId
                SleepTimerBridge.State.Idle -> null
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val players = playerRepository.players
    val selectedPlayer = playerRepository.selectedPlayer
    val connectionState = wsClient.connectionState
    val elapsedTime = playerRepository.elapsedTime
    val queueState = playerRepository.queueState
    val queueAutoplayStates: StateFlow<Map<String, Boolean>> = queueTogglesCache.autoplayStates
    val queueDynamicSources: StateFlow<Map<String, DynamicQueueSource>> = queueTogglesCache.dynamicSources

    /** Whether crossfade is on, per queue. Empty on a server before MA 2.10. */
    val queueCrossfadeStates: StateFlow<Map<String, Boolean>> = queueTogglesCache.crossfadeStates
    val sendspinClientId = settingsRepository.sendspinClientId
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val sendspinAudioFormat = settingsRepository.sendspinAudioFormat
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    /** The fine-tune of the output the phone plays on; null when that output cannot be named. */
    val localOutputFineTune: StateFlow<OutputFineTune?> =
        combine(acoustic.currentOutput, acoustic.outputFineTuneMs) { output, fineTunes ->
            output.routeKey?.let { OutputFineTune(it, fineTunes[it] ?: 0) }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val sendspinSyncHistory = sendspinManager.syncHistory
    val proximityConfig = proximityConfigStore.config
    val currentDetectedRoom = roomDetector.currentRoom
    val isAaProjecting: StateFlow<Boolean> = AaProjectionObserver(context)
        .isProjecting
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _isInitializing = MutableStateFlow(true)
    val isInitializing: StateFlow<Boolean> = _isInitializing.asStateFlow()
    private val _suppressConnectionPrompt = MutableStateFlow(false)
    val suppressConnectionPrompt: StateFlow<Boolean> = _suppressConnectionPrompt.asStateFlow()

    private val _error = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val error: SharedFlow<String> = _error.asSharedFlow()
    private val queueTransfer = QueueTransfer(musicRepository, playerRepository)
    private var hasConnectedOnce = false
    private var reconnectUiJob: Job? = null

    init {
        // Auto-connect on startup if we have saved credentials
        viewModelScope.launch {
            // Error counts as "needs connecting": a spent retry budget leaves the client
            // parked in Error, and opening the app must always be able to revive it.
            // The connector waits for the connection (token, then credential fallback).
            savedCredentialsConnector.connectIfNeeded()
            _isInitializing.value = false
        }

        // PlayerRepositoryImpl handles refreshPlayers + restore saved player on Connected
        viewModelScope.launch {
            wsClient.connectionState.collect { state ->
                when (state) {
                    is ConnectionState.Connected -> {
                        hasConnectedOnce = true
                        reconnectUiJob?.cancel()
                        _suppressConnectionPrompt.value = false
                    }
                    is ConnectionState.Connecting -> {
                        if (hasConnectedOnce) {
                            _suppressConnectionPrompt.value = true
                        }
                    }
                    is ConnectionState.Disconnected, is ConnectionState.Error -> {
                        if (!hasConnectedOnce) {
                            reconnectUiJob?.cancel()
                            _suppressConnectionPrompt.value = false
                            return@collect
                        }
                        reconnectUiJob?.cancel()
                        _suppressConnectionPrompt.value = true
                        reconnectUiJob = viewModelScope.launch {
                            delay(8_000)
                            val latest = wsClient.connectionState.value
                            if (latest is ConnectionState.Disconnected || latest is ConnectionState.Error) {
                                _suppressConnectionPrompt.value = false
                            }
                        }
                    }
                }
            }
        }
    }

    fun connectIfNeeded() {
        viewModelScope.launch {
            wsClient.startupReady.first { it }
            val state = wsClient.connectionState.value
            if (state.needsConnect() && !wsClient.userDisconnected) {
                val url = settingsRepository.serverUrl.first()
                val token = settingsRepository.authToken.first()
                if (url.isNotBlank() && token.isNotBlank()) {
                    wsClient.connect(url, token, MaWebSocketClient.ConnectOrigin.SAVED_CREDENTIALS)
                }
            }
        }
    }

    fun selectPlayer(player: Player) {
        playerRepository.selectPlayer(player.playerId)
    }

    fun setVolume(playerId: String, volume: Int) {
        viewModelScope.launch {
            try {
                playerRepository.setVolume(playerId, volume)
            } catch (_: Exception) {}
        }
    }

    fun setGroupVolume(parentId: String, volume: Int) {
        viewModelScope.launch {
            try {
                playerRepository.setGroupVolume(parentId, volume)
            } catch (_: Exception) {}
        }
    }

    fun onMemberVolumeChanged(parentId: String, memberId: String, volume: Int) {
        playerRepository.updateGroupMemberOffset(parentId, memberId, volume)
        viewModelScope.launch {
            try {
                playerRepository.setVolume(memberId, volume)
            } catch (_: Exception) {}
        }
    }

    /** The play/pause button on [player]'s own card, which need not be the selected player. */
    fun playPause(player: Player) {
        viewModelScope.launch {
            try {
                when (rowPlayPause(player)) {
                    RowPlayPause.PAUSE -> playerRepository.pause(player.playerId)
                    RowPlayPause.PLAY -> playerRepository.play(player.playerId)
                    RowPlayPause.NONE -> Unit
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "playPause failed: ${e.message}")
                _error.tryEmit(e.failureMessage("Couldn't change playback"))
            }
        }
    }

    fun next() {
        val player = selectedPlayer.value ?: return
        viewModelScope.launch {
            try {
                playerRepository.next(player.playerId)
            } catch (e: Exception) {
                Log.w(TAG, "next failed: ${e.message}")
                _error.tryEmit(e.failureMessage("Couldn't skip forward"))
            }
        }
    }

    fun updatePlayerIcon(playerId: String, icon: String) {
        viewModelScope.launch {
            try {
                playerRepository.updatePlayerIcon(playerId, icon)
            } catch (e: Exception) {
                Log.w(TAG, "updatePlayerIcon failed: ${e.message}")
            }
        }
    }

    suspend fun getPlayerConfig(playerId: String): PlayerConfig? {
        return try {
            playerRepository.getPlayerConfig(playerId)
        } catch (e: Exception) {
            Log.w(TAG, "getPlayerConfig failed: ${e.message}")
            null
        }
    }

    fun setAutoplayEnabled(queueId: String, enabled: Boolean) {
        queueTogglesCache.setOptimistic(queueId, enabled)
        viewModelScope.launch {
            try {
                musicRepository.setAutoplayEnabled(queueId, enabled)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Shown before the server answered, so a refused or lost command must put the
                // switch back: otherwise it claims Autoplay is on and the queue just ends.
                Log.w(TAG, "setAutoplayEnabled failed: ${e.message}")
                queueTogglesCache.setOptimistic(queueId, !enabled)
                _error.tryEmit(e.failureMessage(if (enabled) "Couldn't turn Autoplay on" else "Couldn't turn Autoplay off"))
            }
        }
    }

    /**
     * Configuration of one queue: Autoplay, crossfade type, volume normalization, smart
     * shuffle. Null on a server without queue config (MA 2.10 added it) or for an account
     * that may not read it.
     */
    suspend fun getQueueSettings(queueId: String): net.asksakis.massdroidv2.domain.model.QueueSettings? =
        musicRepository.getQueueSettings(queueId)

    /** Change how Autoplay refills the queue, reporting whether the server accepted it. */
    suspend fun setAutoplayConfig(queueId: String, mode: String, playlistUri: String?): Boolean =
        musicRepository.setAutoplayConfig(queueId, mode, playlistUri)

    /** Change one queue config value, reporting whether the server accepted it. */
    suspend fun setQueueConfigValue(queueId: String, key: String, value: String): Boolean =
        musicRepository.setQueueConfigValue(queueId, key, value)

    /** Turn crossfade on or off for the queue, showing the change before the server echo. */
    fun setCrossfadeEnabled(queueId: String, enabled: Boolean) {
        queueTogglesCache.setCrossfadeOptimistic(queueId, enabled)
        viewModelScope.launch {
            try {
                musicRepository.setCrossfadeEnabled(queueId, enabled)
            } catch (e: Exception) {
                // An RPC error here used to escape the scope and take the process with it,
                // from a switch tap. The command can genuinely be refused (an older server
                // does not have it at all), so put the switch back and say nothing louder.
                Log.w(TAG, "crossfade toggle refused for $queueId: ${e.message}")
                queueTogglesCache.setCrossfadeOptimistic(queueId, !enabled)
            }
        }
    }

    /**
     * A member of a sync group for the Sync speakers sheet: its config and the setting that
     * moves it in time, resolved from the member's outputs as they are now.
     */
    suspend fun loadSyncMember(playerId: String): SyncMemberSetup {
        val config = getPlayerConfig(playerId)
        val player = players.value.firstOrNull { it.playerId == playerId }
        val delay = player?.let { MemberDelayResolver.resolve(it, config) } ?: MemberDelay.OnDevice
        return SyncMemberSetup(config, delay)
    }

    /**
     * Saves a player config and reports whether MA accepted it. The save runs in the
     * ViewModel's scope, so a caller that goes away (a closed sheet) does not cancel a save
     * that was already sent.
     */
    suspend fun savePlayerConfigAndWait(playerId: String, values: Map<String, Any>): Boolean =
        viewModelScope.async {
            try {
                playerRepository.savePlayerConfig(playerId, values)
                true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "savePlayerConfig failed: ${e.message}")
                false
            }
        }.await()

    fun savePlayerConfig(playerId: String, values: Map<String, Any>) {
        viewModelScope.launch {
            try {
                playerRepository.savePlayerConfig(playerId, values)
                // Update local display name if changed
                val newName = values["name"] as? String
                if (newName != null) {
                    playerRepository.renamePlayer(playerId, newName)
                }
            } catch (e: Exception) {
                Log.w(TAG, "savePlayerConfig failed: ${e.message}")
            }
        }
    }

    /**
     * Point a Follow Me room at this player. Written to the proximity config immediately, the
     * way the room setup screen writes it, so the Save button of the player settings dialog has
     * nothing to do with it. The room keeps its calibration and the rooms this player already
     * served are left alone (see withRoomPlayer).
     */
    fun assignPlayerToRoom(roomId: String, player: net.asksakis.massdroidv2.domain.model.Player) {
        viewModelScope.launch {
            proximityConfigStore.update {
                it.withRoomPlayer(roomId, player.playerId, player.displayName)
            }
        }
    }

    fun setAudioFormat(format: net.asksakis.massdroidv2.domain.model.SendspinAudioFormat) {
        viewModelScope.launch {
            settingsRepository.setSendspinAudioFormat(format.name)
        }
    }

    /** Auto sync of a sync group's delays (debug builds only, see GroupAutoSync). */
    val autoSyncState = groupAutoSync.state

    /** The caller has already been granted RECORD_AUDIO. */
    fun startAutoSync(memberIds: List<String>, ourPlayerId: String) = groupAutoSync.start(memberIds, ourPlayerId)

    fun cancelAutoSync() = groupAutoSync.cancel()

    fun dismissAutoSync() = groupAutoSync.dismiss()

    fun setOutputFineTuneMs(routeKey: String, ms: Int) = acoustic.setOutputFineTuneMs(routeKey, ms)

    fun previous() {
        val player = selectedPlayer.value ?: return
        viewModelScope.launch {
            try {
                playerRepository.previous(player.playerId)
            } catch (e: Exception) {
                Log.w(TAG, "previous failed: ${e.message}")
                _error.tryEmit(e.failureMessage("Couldn't skip back"))
            }
        }
    }

    fun clearQueue(playerId: String) {
        viewModelScope.launch {
            try {
                musicRepository.clearQueue(playerId)
            } catch (e: Exception) {
                Log.w(TAG, "clearQueue failed: ${e.message}")
            }
        }
    }

    fun startSongRadio(playerId: String, trackUri: String) {
        viewModelScope.launch {
            try {
                playerRepository.setQueueFilterMode(playerId, PlayerRepository.QueueFilterMode.RADIO_SMART)
                musicRepository.playMedia(playerId, trackUri, radioMode = true)
            } catch (e: Exception) {
                Log.w(TAG, "startSongRadio failed: ${e.message}")
            }
        }
    }

    fun transferQueue(sourceId: String, targetId: String) {
        viewModelScope.launch {
            withContext(NonCancellable) {
                val outcome = queueTransfer.moveAndFollow(sourceId, targetId)
                if (outcome is QueueTransferOutcome.Failed) Log.w(TAG, "transferQueue failed: ${outcome.cause.message}")
                _error.tryEmit(outcome.userMessage())
            }
        }
    }

    suspend fun loadGroupProviders(): List<GroupProviderOption> = try {
        playerRepository.getGroupCapableProviders()
    } catch (e: Exception) {
        Log.w(TAG, "loadGroupProviders failed: ${e.message}")
        emptyList()
    }

    fun createGroup(provider: String, name: String, memberIds: List<String>) {
        Log.d(TAG, "createGroup: provider=$provider name=$name members=$memberIds")
        viewModelScope.launch {
            try {
                playerRepository.createGroupPlayer(provider, name, memberIds)
            } catch (e: Exception) {
                Log.w(TAG, "createGroup failed: ${e.message}")
            }
        }
    }

    fun deleteGroup(playerId: String) {
        Log.d(TAG, "deleteGroup: $playerId")
        viewModelScope.launch {
            try {
                // MA's remove_group_player only unregisters the group entity; it
                // leaves the underlying protocol sync between members intact, so
                // they'd keep appearing grouped. Break the protocol sync first.
                val group = players.value.find { it.playerId == playerId }
                val members = group?.groupChilds?.filter { it != playerId } ?: emptyList()
                if (members.isNotEmpty()) {
                    runCatching { playerRepository.ungroupPlayers(members) }
                        .onFailure { Log.w(TAG, "pre-delete ungroup failed: ${it.message}") }
                }
                playerRepository.removeGroupPlayer(playerId)
            } catch (e: Exception) {
                Log.w(TAG, "deleteGroup failed: ${e.message}")
            }
        }
    }

    fun breakSyncForPlayer(playerId: String) {
        Log.d(TAG, "breakSyncForPlayer: $playerId")
        viewModelScope.launch {
            try {
                // A leader keeps playing and its members leave. Ungrouping the leader
                // itself is the wrong command: MA hands the leadership and the queue to
                // a remaining member (cmd_ungroup, "Transferring leadership"), so the
                // member played on and the leader stopped. A member simply leaves.
                val player = players.value.find { it.playerId == playerId }
                val members = player?.groupChilds?.filter { it != playerId }.orEmpty()
                if (members.isNotEmpty()) {
                    playerRepository.setGroupMembers(playerId, removeIds = members)
                } else {
                    playerRepository.ungroupPlayer(playerId)
                }
            } catch (e: Exception) {
                Log.w(TAG, "breakSyncForPlayer failed: ${e.message}")
            }
        }
    }

    fun addPlayerToGroup(leaderPlayerId: String, memberPlayerId: String) {
        Log.d(TAG, "addPlayerToGroup: leader=$leaderPlayerId member=$memberPlayerId")
        viewModelScope.launch {
            try {
                playerRepository.setGroupMembers(leaderPlayerId, addIds = listOf(memberPlayerId))
            } catch (e: Exception) {
                Log.w(TAG, "addPlayerToGroup failed: ${e.message}")
            }
        }
    }

    fun setPlayerPower(playerId: String, powered: Boolean) {
        Log.d(TAG, "setPlayerPower: $playerId powered=$powered")
        viewModelScope.launch {
            try {
                playerRepository.setPower(playerId, powered)
            } catch (e: Exception) {
                Log.w(TAG, "setPlayerPower failed: ${e.message}")
            }
        }
    }

    fun applyGroupMembers(targetPlayerId: String, currentChilds: List<String>, selectedIds: List<String>) {
        Log.d(TAG, "applyGroupMembers: target=$targetPlayerId, current=$currentChilds, selected=$selectedIds")
        viewModelScope.launch {
            try {
                // MA includes the parent itself in group_childs. Filter it out of
                // both sides so we never try to "remove the leader from its own
                // group" — the server rejects that with an error.
                val currentMembers = currentChilds.filter { it != targetPlayerId }
                val selectedMembers = selectedIds.filter { it != targetPlayerId }
                val toAdd = selectedMembers.filter { it !in currentMembers }
                val toRemove = currentMembers.filter { it !in selectedMembers }
                if (selectedMembers.isEmpty() && currentMembers.isNotEmpty()) {
                    // Unsync all
                    playerRepository.setGroupMembers(targetPlayerId, removeIds = currentMembers)
                } else if (toAdd.isNotEmpty() || toRemove.isNotEmpty()) {
                    playerRepository.setGroupMembers(
                        targetPlayerId,
                        addIds = toAdd.ifEmpty { null },
                        removeIds = toRemove.ifEmpty { null }
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "applyGroupMembers failed: ${e.message}")
            }
        }
    }
}
