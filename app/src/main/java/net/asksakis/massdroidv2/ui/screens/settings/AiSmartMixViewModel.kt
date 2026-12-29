package net.asksakis.massdroidv2.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.data.ai.AiConnectionTestResult
import net.asksakis.massdroidv2.data.ai.AiConnectionTester
import net.asksakis.massdroidv2.data.ai.AiError
import net.asksakis.massdroidv2.data.ai.AiKeyResult
import net.asksakis.massdroidv2.data.ai.AiMixSettings
import net.asksakis.massdroidv2.data.ai.AiMixSettingsStore
import net.asksakis.massdroidv2.data.ai.AiModel
import net.asksakis.massdroidv2.data.ai.AiProviderPreset
import net.asksakis.massdroidv2.data.ai.AiReasoningEffort
import net.asksakis.massdroidv2.data.ai.AiResult
import net.asksakis.massdroidv2.data.ai.OpenAiCompatClient
import net.asksakis.massdroidv2.data.ai.chatModels
import net.asksakis.massdroidv2.data.ai.recommendedModelIn
import javax.inject.Inject

/** The provider's model list as the model picker shows it. */
sealed interface AiModelListState {
    data object Idle : AiModelListState
    data object Loading : AiModelListState
    /** [models] are the ones to show, in order. [recommendedId] is the entry to mark, or null. */
    data class Loaded(val models: List<AiModel>, val recommendedId: String?) : AiModelListState
    data class Failed(val message: String) : AiModelListState
}

/** The last connection test of the current configuration. */
sealed interface AiTestState {
    data object Idle : AiTestState
    data object Running : AiTestState
    data class Passed(val elapsedMs: Long) : AiTestState
    data class Failed(val message: String) : AiTestState
}

/**
 * The AI Smart Mix settings page. The engine is turned on only by a connection test that
 * passes, and the store turns it off again on any change to the connection, so "on" always
 * means "tested as configured".
 */
@HiltViewModel
class AiSmartMixViewModel @Inject constructor(
    private val store: AiMixSettingsStore,
    private val client: OpenAiCompatClient,
    private val tester: AiConnectionTester,
) : ViewModel() {

    val settings: StateFlow<AiMixSettings?> =
        store.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    private val _models = MutableStateFlow<AiModelListState>(AiModelListState.Idle)
    val models: StateFlow<AiModelListState> = _models.asStateFlow()

    private val _test = MutableStateFlow<AiTestState>(AiTestState.Idle)
    val test: StateFlow<AiTestState> = _test.asStateFlow()

    /** True after a settings change turned a running engine off, until the user turns it on or off again. */
    private val _turnedOffByChange = MutableStateFlow(false)
    val turnedOffByChange: StateFlow<Boolean> = _turnedOffByChange.asStateFlow()

    private var modelsJob: Job? = null
    private var testJob: Job? = null

    fun setPreset(preset: AiProviderPreset) = change { store.setPreset(preset) }

    /** Stores the address. One with a user name or a password in it is refused, and the test row says why. */
    fun setBaseUrl(baseUrl: String) = change {
        if (!store.setBaseUrl(baseUrl)) _test.value = AiTestState.Failed(URL_WITH_CREDENTIALS)
    }

    fun setModel(modelId: String) = change(forgetModels = false) { store.setModelId(modelId) }

    fun setEffort(effort: AiReasoningEffort) = change(forgetModels = false) { store.setReasoningEffort(effort) }

    /** Not a change to the connection: the engine stays on and the test result stays valid. */
    fun setWebSearch(allowed: Boolean) {
        viewModelScope.launch { store.setWebSearch(allowed) }
    }

    /** Stores the key; a blank one removes it. A key that was not stored is reported in the test row. */
    fun setApiKey(key: String) = change {
        when (store.setApiKey(key)) {
            AiKeyResult.STORED, AiKeyResult.REMOVED -> Unit
            AiKeyResult.INVALID -> _test.value = AiTestState.Failed(AiError.InvalidKey.userMessage())
            AiKeyResult.SERVER_CHANGED -> _test.value = AiTestState.Failed("The provider changed while the key was being saved. Enter the key again.")
            AiKeyResult.NOT_ENCRYPTED -> _test.value = AiTestState.Failed("This device could not store the key securely.")
        }
    }

    /** Turning the engine on runs the connection test first; it stays off when the test fails. */
    fun setEnabled(enabled: Boolean) {
        _turnedOffByChange.value = false
        if (enabled) runTest(enableOnPass = true) else viewModelScope.launch { store.setEnabled(false) }
    }

    fun testConnection() = runTest(enableOnPass = false)

    fun loadModels() {
        modelsJob?.cancel()
        modelsJob = viewModelScope.launch {
            _models.value = AiModelListState.Loading
            val connection = store.connection()
            _models.value = when (val result = client.listModels(connection)) {
                is AiResult.Success -> chatModels(connection.preset, result.value).let { shown ->
                    AiModelListState.Loaded(shown, recommendedModelIn(connection.preset, shown))
                }
                is AiResult.Failure -> AiModelListState.Failed(result.error.userMessage())
            }
        }
    }

    private fun runTest(enableOnPass: Boolean) {
        testJob?.cancel()
        testJob = viewModelScope.launch {
            _test.value = AiTestState.Running
            // Read before the configuration, so a change that lands in between is noticed below.
            val revision = store.revision()
            val current = store.settings.first()
            val connection = store.connectionFor(current)
            if (connection == null) {
                _test.value = AiTestState.Failed(SETTINGS_CHANGED)
                return@launch
            }
            val result = tester.test(connection, current.modelId, current.effort)
            val state = when (result) {
                is AiConnectionTestResult.Passed -> AiTestState.Passed(result.elapsedMs)
                is AiConnectionTestResult.Failed -> AiTestState.Failed(result.error.userMessage())
                AiConnectionTestResult.NoModel -> AiTestState.Failed("Choose a model first.")
                AiConnectionTestResult.TimedOut -> AiTestState.Failed("The model did not answer in time.")
            }
            // Enable only the configuration that was tested, the key included.
            val refused = enableOnPass && state is AiTestState.Passed && !store.enableIfUnchanged(revision, current)
            _test.value = if (refused) AiTestState.Failed(SETTINGS_CHANGED) else state
        }
    }

    /** A change to the connection makes the last test result, and usually the model list, out of date. */
    private fun change(forgetModels: Boolean = true, block: suspend () -> Unit) {
        testJob?.cancel()
        _test.value = AiTestState.Idle
        if (forgetModels) {
            modelsJob?.cancel()
            _models.value = AiModelListState.Idle
        }
        viewModelScope.launch {
            val wasEnabled = store.settings.first().enabled
            block()
            if (wasEnabled && !store.settings.first().enabled) _turnedOffByChange.value = true
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val SETTINGS_CHANGED = "The settings changed during the test. Try again."
        const val URL_WITH_CREDENTIALS =
            "The address must not hold a user name or a password. Put the key in the API key field."
    }
}

internal fun AiError.userMessage(): String = when (this) {
    AiError.InvalidUrl -> "The server address is not a valid URL."
    AiError.InsecureUrl -> "The address must start with https://. Plain http:// works only for a server with a private address."
    AiError.KeyOverHttp -> "An API key is never sent over plain http://. Use an https:// address, or remove the key."
    AiError.InvalidKey -> "The API key holds a character that cannot be sent. Paste it again without spaces or special characters."
    AiError.Malformed -> "The server answered, but not in the expected format."
    is AiError.Network -> "Could not reach the server."
    is AiError.Http -> when {
        !message.isNullOrBlank() -> "The provider answered $status: $message"
        status == HTTP_UNAUTHORIZED -> "The provider rejected the API key."
        else -> "The provider answered with error $status."
    }
}

private const val HTTP_UNAUTHORIZED = 401
