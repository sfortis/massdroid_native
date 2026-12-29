package net.asksakis.massdroidv2.ui.screens.home

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.data.websocket.SessionEventBus
import net.asksakis.massdroidv2.domain.discover.DiscoverFeedStore
import net.asksakis.massdroidv2.domain.discover.MixLauncher
import net.asksakis.massdroidv2.domain.recommendation.MixPlaybackOrchestrator.MixResult
import net.asksakis.massdroidv2.domain.recommendation.ai.sanitizeMixRequest
import net.asksakis.massdroidv2.presentation.discover.userMessage
import net.asksakis.massdroidv2.domain.recommendation.DiscoverSection
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.shortcut.ShortcutAction
import net.asksakis.massdroidv2.domain.shortcut.ShortcutActionDispatcher
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import net.asksakis.massdroidv2.data.websocket.MaApiException

private const val TAG = "DiscoverVM"
private const val CONNECTION_PING_SAMPLES = 3
private const val CONNECTION_PING_TIMEOUT_MS = 3_000L
private const val CONNECTION_PING_INTERVAL_MS = 1_200L
private const val CONNECTION_PING_HISTORY_LIMIT = 24

/** How long the name of an AI mix that just started stays over Home. */
private const val MIX_NAME_SHOWN_MS = 1_500L

data class ConnectionProbeState(
    val inProgress: Boolean = false,
    val samplesMs: List<Long> = emptyList(),
    val historyMs: List<Long> = emptyList(),
    val failedSamples: Int = 0,
    val probeMethod: String? = null,
    val error: String? = null,
    val updatedAtMs: Long = 0L
)

/**
 * The phone's Home. The feed comes from the shared [DiscoverFeedStore] and the mixes start
 * through the shared [MixLauncher], the same ones the TV and Android Auto use; this class keeps
 * only what belongs to the phone screen: the connect on launch, the update check, the
 * connection probe, the app shortcuts and the message under the Smart Mix button.
 */
@HiltViewModel
class DiscoverViewModel @Inject constructor(
    private val savedCredentialsConnector: net.asksakis.massdroidv2.data.websocket.SavedCredentialsConnector,
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
    private val settingsRepository: SettingsRepository,
    private val wsClient: MaWebSocketClient,
    private val feedStore: DiscoverFeedStore,
    private val mixLauncher: MixLauncher,
    private val shortcutDispatcher: ShortcutActionDispatcher,
    private val appUpdateChecker: net.asksakis.massdroidv2.data.update.AppUpdateChecker,
    private val sessionEventBus: SessionEventBus,
    aiMixSettingsStore: net.asksakis.massdroidv2.data.ai.AiMixSettingsStore,
) : ViewModel() {

    val sections: StateFlow<List<DiscoverSection>> = feedStore.state.map { it.sections }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), feedStore.state.value.sections)
    val isLoading: StateFlow<Boolean> = feedStore.state.map { it.isLoading }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), feedStore.state.value.isLoading)
    val isRefreshing: StateFlow<Boolean> = feedStore.state.map { it.isRefreshing }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    // The mix this screen started, if it is still building or its outcome is still owed. Home
    // shows the overlay and the message only for its own mixes, not for one started from the car.
    private val ownMix = MutableStateFlow<MixLauncher.Mix?>(null)
    private val ownActivity = combine(mixLauncher.activity, ownMix) { building, own ->
        building?.takeIf { it == own }
    }
    val radioOverlayGenre: StateFlow<String?> = ownActivity
        .map { (it as? MixLauncher.Mix.GenreRadio)?.genre }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val isBuildingSmartMix: StateFlow<Boolean> = ownActivity
        .map { it == MixLauncher.Mix.SmartMix }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val isAiBuildingSmartMix: StateFlow<Boolean> = mixLauncher.aiBuilding
    /**
     * True while the AI engine is on, which is when a long press on the Smart Mix button opens
     * the dialog for a described mix. A settings read that fails reads as off.
     */
    val canDescribeMix: StateFlow<Boolean> = aiMixSettingsStore.settings
        .map { it.enabled }
        .catch { emit(false) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Whether a described mix can be about the listener's own library and listening, which decides the examples shown. */
    val mixLooksUpLibrary: StateFlow<Boolean> = aiMixSettingsStore.settings
        .map { it.preset.looksUpLibrary }
        .catch { emit(false) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** The last requests that built a mix, newest first, offered for reuse in the dialog. */
    val recentMixRequests: StateFlow<List<String>> = aiMixSettingsStore.recentRequests
        .catch { emit(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The name of the AI mix that just started, shown over Home until [clearStartedMixName]. */
    private val _startedMixName = MutableStateFlow<String?>(null)
    val startedMixName: StateFlow<String?> = _startedMixName.asStateFlow()
    private val _smartMixMessage = MutableStateFlow<String?>(null)
    val smartMixMessage: StateFlow<String?> = _smartMixMessage.asStateFlow()
    val connectionState: StateFlow<ConnectionState> = wsClient.connectionState
    private val _connectionProbe = MutableStateFlow(ConnectionProbeState())
    val connectionProbe: StateFlow<ConnectionProbeState> = _connectionProbe.asStateFlow()

    private var connectionProbeJob: Job? = null

    init {
        viewModelScope.launch { savedCredentialsConnector.connectIfNeeded() }
        feedStore.activate()
        viewModelScope.launch { checkForUpdatesOnConnect() }
        viewModelScope.launch {
            mixLauncher.outcomes.collect { outcome ->
                if (outcome.mix != ownMix.value) return@collect
                ownMix.value = null
                showStartedMixName((outcome.result as? MixResult.AiStarted)?.name)
                outcome.userMessage()?.let { _smartMixMessage.value = it }
            }
        }
        viewModelScope.launch {
            sessionEventBus.resets.collect {
                connectionProbeJob?.cancel()
                ownMix.value = null
                clearStartedMixName()
                _smartMixMessage.value = null
                _connectionProbe.value = ConnectionProbeState()
            }
        }
        viewModelScope.launch {
            shortcutDispatcher.pendingAction
                .filterNotNull()
                .collect { action ->
                    when (action) {
                        is ShortcutAction.SmartMix -> {
                            shortcutDispatcher.consume()
                            makePlaylistForMe()
                        }
                        is ShortcutAction.GenreRadio -> {
                            shortcutDispatcher.consume()
                            startGenreRadio(action.genre)
                        }
                        else -> {}
                    }
                }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun checkForUpdatesOnConnect() {
        if (!net.asksakis.massdroidv2.BuildConfig.ENABLE_UPDATE_CHECK) return
        wsClient.connectionState.collect { state ->
            if (state !is ConnectionState.Connected) return@collect
            try {
                val beta = settingsRepository.includeBetaUpdates.first()
                appUpdateChecker.checkForUpdates(force = false, includePrerelease = beta)
            } catch (_: Exception) { /* best-effort */ }
        }
    }

    fun refresh() = feedStore.refresh()

    fun makePlaylistForMe() {
        val queueId = playerRepository.selectedPlayer.value?.playerId
        if (queueId.isNullOrBlank()) {
            _smartMixMessage.value = "Select a player first"
            return
        }
        claimOwnMix(MixLauncher.Mix.SmartMix) { mixLauncher.startSmartMix(queueId) }
    }

    /**
     * Builds an AI mix to [request], what the listener typed. A request that is empty once it is
     * cleaned ([sanitizeMixRequest]) starts nothing.
     */
    fun describeMix(request: String) {
        val text = sanitizeMixRequest(request)
        if (text.isEmpty()) return
        val queueId = playerRepository.selectedPlayer.value?.playerId
        if (queueId.isNullOrBlank()) {
            _smartMixMessage.value = "Select a player first"
            return
        }
        val started = claimOwnMix(MixLauncher.Mix.SmartMix) { mixLauncher.startSmartMix(queueId, text) }
        // The press is ignored while another mix builds, and the typed request would be lost unseen.
        if (!started) _smartMixMessage.value = "Another mix is being built. Try again when it plays."
    }

    fun clearStartedMixName() {
        startedNameJob?.cancel()
        _startedMixName.value = null
    }

    /**
     * Shows [name] for [MIX_NAME_SHOWN_MS] and clears it. The timer runs here and not in the
     * overlay, so a name is not shown again minutes later when Home returns to the screen.
     */
    private fun showStartedMixName(name: String?) {
        startedNameJob?.cancel()
        _startedMixName.value = name
        if (name != null) {
            startedNameJob = viewModelScope.launch {
                delay(MIX_NAME_SHOWN_MS)
                _startedMixName.value = null
            }
        }
    }

    private var startedNameJob: Job? = null

    fun startGenreRadio(genre: String) {
        val queueId = playerRepository.requireSelectedPlayerId() ?: return
        claimOwnMix(MixLauncher.Mix.GenreRadio(genre)) { mixLauncher.startGenreRadio(queueId, genre) }
    }

    // Recorded before the start, because a refusal (no matching artists, no player) is published
    // at once; an ignored press (another mix is building) puts back the mix this screen owned.
    private inline fun claimOwnMix(mix: MixLauncher.Mix, start: () -> Boolean): Boolean {
        val previous = ownMix.value
        ownMix.value = mix
        return start().also { if (!it) ownMix.value = previous }
    }

    fun clearSmartMixMessage() {
        _smartMixMessage.value = null
    }

    fun startContinuousConnectionProbe(sampleCount: Int = CONNECTION_PING_SAMPLES) {
        connectionProbeJob?.cancel()
        connectionProbeJob = viewModelScope.launch {
            while (true) {
                val currentState = wsClient.connectionState.value
                if (currentState !is ConnectionState.Connected) {
                    _connectionProbe.value = _connectionProbe.value.copy(
                        inProgress = false,
                        samplesMs = emptyList(),
                        failedSamples = 0,
                        error = "Not connected",
                        updatedAtMs = System.currentTimeMillis()
                    )
                    delay(CONNECTION_PING_INTERVAL_MS)
                    continue
                }

                _connectionProbe.value = _connectionProbe.value.copy(
                    inProgress = true,
                    error = null
                )

                val samples = mutableListOf<Long>()
                var failed = 0
                val probeCommand = "players/all"
                val probeMethod = "WS RPC"
                repeat(sampleCount.coerceAtLeast(1)) { index ->
                    if (index > 0) delay(140)
                    val startNs = System.nanoTime()
                    try {
                        wsClient.sendCommand(
                            command = probeCommand,
                            awaitResponse = true,
                            timeoutMs = CONNECTION_PING_TIMEOUT_MS
                        )
                        samples += ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                    } catch (e: Exception) {
                        failed++
                        Log.w(TAG, "probeConnection failed: ${e.message}")
                    }
                }

                val updatedHistory = (
                    _connectionProbe.value.historyMs +
                        samples +
                        List(failed) { 0L }
                    ).takeLast(CONNECTION_PING_HISTORY_LIMIT)

                _connectionProbe.value = ConnectionProbeState(
                    inProgress = false,
                    samplesMs = samples,
                    historyMs = updatedHistory,
                    failedSamples = failed,
                    probeMethod = probeMethod,
                    error = if (samples.isEmpty()) "Ping failed" else null,
                    updatedAtMs = System.currentTimeMillis()
                )
                delay(CONNECTION_PING_INTERVAL_MS)
            }
        }
    }

    fun stopContinuousConnectionProbe() {
        connectionProbeJob?.cancel()
        connectionProbeJob = null
        _connectionProbe.value = _connectionProbe.value.copy(inProgress = false)
    }

    /** Plays [uri] on the selected player; the server applies its default for the type. */
    @Suppress("TooGenericExceptionCaught")
    fun play(uri: String) {
        val queueId = playerRepository.requireSelectedPlayerId() ?: return
        viewModelScope.launch {
            try {
                playerRepository.setQueueFilterMode(queueId, PlayerRepository.QueueFilterMode.NORMAL)
                musicRepository.playMedia(queueId, uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "play failed: ${e.message}")
                // A play the server is still resolving can start after the timeout.
                if (!(e is MaApiException && e.isTimeout)) _smartMixMessage.value = "Couldn't play that"
            }
        }
    }
}
