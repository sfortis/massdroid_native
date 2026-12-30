package net.asksakis.massdroidv2.presentation.playersettings

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.asksakis.massdroidv2.data.repository.QueueTogglesCache
import net.asksakis.massdroidv2.domain.model.AutoplayConfig
import net.asksakis.massdroidv2.domain.model.CrossfadeMode
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.domain.model.PlayerConfig
import net.asksakis.massdroidv2.domain.model.QueueChoice
import net.asksakis.massdroidv2.domain.model.QueueSettings
import net.asksakis.massdroidv2.domain.model.SendspinAudioFormat
import net.asksakis.massdroidv2.domain.player.QueueToggleActions
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.presentation.autoplayFailureMessage
import net.asksakis.massdroidv2.presentation.failureMessage
import javax.inject.Inject

private const val TAG = "PlayerSettings"

/**
 * Loads, changes and saves the settings of one player.
 *
 * The player settings wait for [save]. The delays, the queue settings and the queue switches are
 * sent when they change. They show at once, and one that the server refuses goes back to what it
 * was, because an account that is not an admin may read these settings but not write them.
 *
 * Everything sent runs in the scope the editor was made with, so it outlives a dialog that closes.
 */
class PlayerSettingsEditor private constructor(
    private val player: Player,
    private val scope: CoroutineScope,
    private val report: (String) -> Unit,
    private val sources: Factory,
) {
    /** Makes the editor of one player. What the listener must be told goes to its `report`. */
    class Factory @Inject constructor(
        internal val playerRepository: PlayerRepository,
        internal val musicRepository: MusicRepository,
        internal val settingsRepository: SettingsRepository,
        internal val queueToggles: QueueTogglesCache,
        internal val toggleActions: QueueToggleActions,
    ) {
        fun create(player: Player, scope: CoroutineScope, report: (String) -> Unit) =
            PlayerSettingsEditor(player, scope, report, this)
    }

    private val _state = MutableStateFlow(PlayerSettingsState(name = player.displayName))
    val state: StateFlow<PlayerSettingsState> = _state.asStateFlow()

    val queueSwitches: Flow<QueueSwitches> = with(sources.queueToggles) {
        combine(autoplayStates, crossfadeStates, dynamicSources) { autoplay, crossfade, dynamic ->
            QueueSwitches(
                autoplayOn = autoplay[player.playerId] ?: false,
                crossfadeOn = crossfade[player.playerId],
                dynamicSource = dynamic[player.playerId],
            )
        }.distinctUntilChanged()
    }

    /** The settings as the server gave them, which is what [save] compares with. */
    private var loaded = _state.value

    /** The queue settings the server holds, which a refused change goes back to. */
    private var acceptedQueue: QueueSettings? = null
    private var staticDelay: DelayWriter? = null
    private var syncDelay: DelayWriter? = null

    /**
     * Reads the player config and the queue settings. They come separately, because from MA 2.10
     * some settings belong to the queue: a server without them, or an account that may not read
     * them, leaves only that part out.
     */
    suspend fun load() = coroutineScope {
        launch { loadPlayerConfig() }
        launch {
            val queue = sources.musicRepository.getQueueSettings(player.playerId)
            acceptedQueue = queue
            _state.update { it.copy(queue = queue) }
        }
        Unit
    }

    private suspend fun loadPlayerConfig() {
        val isLocal = player.playerId == sources.settingsRepository.sendspinClientId.first()
        val config = readConfig()
        _state.update { shown ->
            val base = shown.copy(isLocalPlayer = isLocal, loading = false)
            config?.let { base.with(it, isSendspinPlayer = player.provider == SENDSPIN_PROVIDER) } ?: base
        }
        loaded = _state.value
        staticDelay = config?.sendspinStaticDelayKey?.let { key ->
            loaded.staticDelayMs?.let { DelayWriter(key, it, { staticDelayMs }) { ms -> copy(staticDelayMs = ms) } }
        }
        syncDelay = config?.sendspinSyncDelayKey?.let { key ->
            loaded.syncDelayMs?.let { DelayWriter(key, it, { syncDelayMs }) { ms -> copy(syncDelayMs = ms) } }
        }
    }

    private suspend fun readConfig(): PlayerConfig? = try {
        sources.playerRepository.getPlayerConfig(player.playerId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "player config not loaded: ${e.message}")
        null
    }

    fun setName(name: String) = _state.update { it.copy(name = name) }

    fun setCrossfadeMode(mode: CrossfadeMode) = _state.update { it.copy(crossfadeMode = mode) }

    fun setVolumeNormalization(on: Boolean) = _state.update { it.copy(volumeNormalization = on) }

    fun setSendspinFormat(value: String) =
        _state.update { it.copy(sendspinFormat = it.sendspinFormat?.copy(value = value)) }

    fun setOutputCodec(value: String) =
        _state.update { it.copy(outputCodec = it.outputCodec?.copy(value = value)) }

    fun setOutputChannels(value: String) =
        _state.update { it.copy(outputChannels = it.outputChannels?.copy(value = value)) }

    fun setStaticDelay(ms: Int) {
        staticDelay?.set(ms)
    }

    fun setSyncDelay(ms: Int) {
        syncDelay?.set(ms)
    }

    /** Sends the player settings that changed. With none changed it sends nothing. */
    fun save() {
        val now = _state.value
        if (now.loading) return
        val changes = now.configChangesSince(loaded)
        val name = now.name.trim().takeIf { it.isNotBlank() && it != loaded.name }
        scope.launch {
            if (now.isLocalPlayer) {
                now.sendspinFormat?.let { SendspinAudioFormat.fromServerValue(it.value) }
                    ?.let { sources.settingsRepository.setSendspinAudioFormat(it.name) }
            }
            try {
                if (changes.isNotEmpty()) sources.playerRepository.savePlayerConfig(player.playerId, changes)
                if (name != null) sources.playerRepository.renamePlayer(player.playerId, name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "save failed: ${e.message}")
                report(e.failureMessage(SAVE_FAILED))
            }
        }
    }

    fun setAutoplay(enabled: Boolean) {
        scope.launch {
            sources.toggleActions.setAutoplay(player.playerId, enabled)
                .onFailure { report(it.autoplayFailureMessage(enabled)) }
        }
    }

    /** Needs no admin rights: it is queue state, not a setting. */
    fun setCrossfade(enabled: Boolean) {
        scope.launch { sources.toggleActions.setCrossfade(player.playerId, enabled) }
    }

    fun setQueueChoice(choice: QueueChoice, value: String) {
        if (value == choice.value) return
        val changed = choice.copy(value = value)
        showQueue { it.with(changed) }
        scope.launch {
            if (sources.musicRepository.setQueueConfigValue(player.playerId, choice.key, value)) {
                acceptedQueue = acceptedQueue?.with(changed)
                return@launch
            }
            // Only this setting goes back, and only while it still shows the refused value: the
            // listener may have changed it, or another one, while the call was in flight.
            val accepted = acceptedQueue?.choices?.firstOrNull { it.key == choice.key } ?: return@launch
            showQueue { if (changed in it.choices) it.with(accepted) else it }
        }
    }

    fun setAutoplaySource(config: AutoplayConfig, mode: String, playlistUri: String?) {
        val changed = config.copy(mode = mode, playlistUri = playlistUri)
        showQueue { it.copy(autoplay = changed) }
        scope.launch {
            if (sources.musicRepository.setAutoplayConfig(player.playerId, mode, playlistUri)) {
                acceptedQueue = acceptedQueue?.copy(autoplay = changed)
                return@launch
            }
            val accepted = acceptedQueue?.autoplay
            showQueue { if (it.autoplay == changed) it.copy(autoplay = accepted) else it }
        }
    }

    private fun showQueue(change: (QueueSettings) -> QueueSettings) =
        _state.update { it.copy(queue = it.queue?.let(change)) }

    /**
     * Sends a delay once its slider or stepper has been still for a moment. MA applies it to the
     * running stream, so it can be tuned by ear.
     */
    private inner class DelayWriter(
        private val key: String,
        private var accepted: Int,
        private val shown: PlayerSettingsState.() -> Int?,
        private val show: PlayerSettingsState.(Int) -> PlayerSettingsState,
    ) {
        private var pending: Job? = null

        fun set(ms: Int) {
            if (ms == _state.value.shown()) return
            _state.update { it.show(ms) }
            pending?.cancel()
            pending = scope.launch {
                delay(DELAY_WRITE_PAUSE_MS)
                // A newer value replaces this one only until it is sent.
                withContext(NonCancellable) { send(ms) }
            }
        }

        private suspend fun send(ms: Int) {
            try {
                sources.playerRepository.savePlayerConfig(player.playerId, mapOf(key to ms))
                accepted = ms
            } catch (e: Exception) {
                Log.w(TAG, "delay not saved: ${e.message}")
                _state.update { if (it.shown() == ms) it.show(accepted) else it }
                report(e.failureMessage(SAVE_FAILED))
            }
        }
    }

    private companion object {
        const val SENDSPIN_PROVIDER = "sendspin"
        const val DELAY_WRITE_PAUSE_MS = 250L
        const val SAVE_FAILED = "Couldn't save the settings"
    }
}
