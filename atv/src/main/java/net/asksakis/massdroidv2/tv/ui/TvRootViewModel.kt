package net.asksakis.massdroidv2.tv.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import javax.inject.Inject

/**
 * Decides the top-level TV destination and owns connection lifecycle.
 *
 * With a saved server it auto-connects and KEEPS RETRYING on transient failures
 * (e.g. a local/split-horizon hostname that briefly fails to resolve on the TV
 * right after wake), showing a "connecting" state instead of dumping the user
 * back to the login form. The login form only appears when there is no saved
 * server, or when the user explicitly chooses to change it.
 *
 * The saved server is followed as a flow, not read once at start: a sign-in on the
 * onboarding screen saves one, and until then a later drop showed an empty login form
 * and nothing retried.
 */
@HiltViewModel
class TvRootViewModel @Inject constructor(
    private val wsClient: MaWebSocketClient,
    private val settingsRepository: SettingsRepository,
    playbackStarter: TvPlaybackStarter,
) : ViewModel() {

    val connectionState: StateFlow<ConnectionState> = wsClient.connectionState

    /** Why a play did not start; see [TvPlaybackStarter]. */
    val playbackMessages: SharedFlow<String> = playbackStarter.messages

    private val _hasSavedServer = MutableStateFlow(false)
    val hasSavedServer: StateFlow<Boolean> = _hasSavedServer.asStateFlow()

    private val _changeServerRequested = MutableStateFlow(false)
    val changeServerRequested: StateFlow<Boolean> = _changeServerRequested.asStateFlow()

    // False until saved config is read; prevents flashing the login form during
    // the brief cold-launch window before we know whether a server is saved.
    private val _initialized = MutableStateFlow(false)
    val initialized: StateFlow<Boolean> = _initialized.asStateFlow()

    // True once this session has reached Connected, until the user changes server. A
    // drop after that keeps the screens and the navigation, with a reconnect notice on
    // top, instead of tearing the graph down and starting again at Home.
    private val _sessionEstablished = MutableStateFlow(false)
    val sessionEstablished: StateFlow<Boolean> = _sessionEstablished.asStateFlow()

    @Volatile private var savedUrl: String = ""

    init {
        viewModelScope.launch {
            wsClient.connectionState.collect { state ->
                if (state is ConnectionState.Connected) _sessionEstablished.value = true
            }
        }
        viewModelScope.launch {
            wsClient.startupReady.first { it }
            combine(settingsRepository.serverUrl, settingsRepository.authToken, ::Pair)
                .collectLatest { (url, token) ->
                    savedUrl = url
                    _hasSavedServer.value = url.isNotBlank() && token.isNotBlank()
                    _initialized.value = true
                    if (_hasSavedServer.value) keepConnected(url, token)
                }
        }
    }

    /**
     * Connect, then retry on Error/Disconnected with a bounded backoff until
     * connected. While the user is changing server, it waits until Change server closes
     * instead of giving up for the rest of the session. A connection while it is open is
     * not the end of it: a failed sign-in connects to the previous server again, and the
     * screen stays to show why.
     *
     * Only this screen's own Change server holds it back. The client's userDisconnected
     * flag outlives the activity: Change server, then leaving the app with BACK and opening
     * it again, left a fresh screen on "Connecting to Music Assistant" for good, waiting for
     * a sign-in nobody was making, with the saved server never tried.
     */
    private suspend fun keepConnected(url: String, token: String) {
        while (currentCoroutineContext().isActive) {
            if (_changeServerRequested.value) {
                // Waits for a sign-in to the new server, or for the user to go back to this one.
                _changeServerRequested.first { !it }
                continue
            }
            when (wsClient.connectionState.value) {
                is ConnectionState.Connected -> {
                    // Stay connected; the WS client handles drops itself.
                    wsClient.connectionState.first { it !is ConnectionState.Connected }
                }
                is ConnectionState.Connecting -> delay(RETRY_DELAY_MS)
                else -> {
                    wsClient.connect(url, token, MaWebSocketClient.ConnectOrigin.SAVED_CREDENTIALS)
                    delay(RETRY_DELAY_MS)
                }
            }
        }
    }

    fun serverLabel(): String = savedUrl

    /**
     * Change server closes: a sign-in from it saved its server, or the user left it with BACK
     * on the server list. The saved server, the new one or the old one, is connected again.
     */
    fun closeChangeServer() {
        _changeServerRequested.value = false
    }

    /** User chose to enter a different server: stop retrying and show onboarding. */
    fun changeServer() {
        _changeServerRequested.value = true
        _sessionEstablished.value = false
        wsClient.disconnect()
    }

    private companion object {
        const val RETRY_DELAY_MS = 3_000L
    }
}
