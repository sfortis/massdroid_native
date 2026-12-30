package net.asksakis.massdroidv2.data.websocket

import net.asksakis.massdroidv2.domain.connection.displayAddressOf
import net.asksakis.massdroidv2.domain.recommendation.MediaIdentity
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import okhttp3.*
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.io.IOException
import javax.net.ssl.*
import kotlin.math.min

/**
 * The client's connection. [Connected] and [Error] carry the generation of the socket they
 * belong to (see [MaWebSocketClient.connect]), so a caller waiting for its own connection is not
 * misled by the state an earlier socket left behind.
 */
sealed class ConnectionState {
    data object Disconnected : ConnectionState()
    data object Connecting : ConnectionState()
    data class Connected(
        val serverInfo: ServerInfo,
        val generation: Int = 0,
        // What this connection signed in with, fixed when it connected; see authenticatedSession.
        val session: AuthenticatedSession? = null
    ) : ConnectionState()
    data class Error(val message: String, val generation: Int = 0) : ConnectionState()
}

/**
 * True when a lifecycle-driven auto-connect should fire.
 *
 * [ConnectionState.Error] counts, not just a clean [ConnectionState.Disconnected]: a
 * spent retry budget parks the client in Error, and every auto-connect entry point
 * must be able to revive it from there. Checking only Disconnected meant an app
 * launch could not recover a connection the retry loop had abandoned.
 */
fun ConnectionState.needsConnect(): Boolean =
    this is ConnectionState.Disconnected || this is ConnectionState.Error

class MaWebSocketClient(
    private val baseOkHttpClient: OkHttpClient,
    private val json: Json,
    private val accountNoticeReporter: net.asksakis.massdroidv2.data.util.AccountNoticeReporter? = null,
    // Application context for the default-network callback that auto-revives the
    // WS when connectivity returns after the retry budget is exhausted. Nullable
    // so non-Android callers/tests can construct the client without it.
    private val appContext: Context? = null,
    // The server the user signed in to; automatic reconnects send credentials only to it.
    private val trustedServers: net.asksakis.massdroidv2.domain.repository.TrustedServerStore? = null,
    // How long a sign-in waits for the answer to `auth` or `auth/login`, as any command does.
    private val authCommandTimeoutMs: Long = 30_000L,
    // Tests only: awaited at the start of every auth command, before the request is built and
    // registered, with its socket's generation.
    private val beforeAuthSend: (suspend (generation: Int) -> Unit)? = null,
) {
    companion object {
        private const val TAG = "MaWsClient"
        private const val AGGRESSIVE_RETRY_MS = 1_000L
        private const val AGGRESSIVE_RETRY_COUNT = 30
        private const val PATIENT_RETRY_MS = 5_000L
        private const val PATIENT_RETRY_COUNT = 30
        private const val MAX_RETRY_COUNT = AGGRESSIVE_RETRY_COUNT + PATIENT_RETRY_COUNT
        /**
         * Cadence once the retry budget is spent. Slow enough that a long outage costs
         * a handful of radio wake-ups per hour, frequent enough that the client comes
         * back on its own when the server returns without any network transition.
         */
        private const val IDLE_RETRY_MS = 15 * 60_000L
        private const val STABLE_CONNECTION_RESET_MS = 30_000L
        // Coalesce the burst of network callbacks a single transition emits
        // (onAvailable + repeated onLinkPropertiesChanged) into one revive.
        private const val NETWORK_REVIVE_DEBOUNCE_MS = 1_000L
        private const val COMMAND_RETRY_DELAY_MS = 140L
        /**
         * Backstop for a socket that opens but never sends the `server_id`
         * handshake. Generous enough to cover a slow (up to 10 s connectTimeout)
         * TCP + upgrade plus the handshake that follows, short enough that a
         * permanently stalled server surfaces a clear error instead of an
         * indefinite "Connecting...".
         */
        private const val HANDSHAKE_TIMEOUT_MS = 20_000L
        /**
         * How long a socket may take to answer after a network switch. A live one answers
         * `info` in well under a second even on mobile data; a half-open one never does.
         */
        private const val HANDOVER_PROBE_TIMEOUT_MS = 5_000L
        // music_assistant_models InsufficientPermissions (admin-gated command, MA 2.9.0+).
        private const val ERROR_INSUFFICIENT_PERMISSIONS = MaApiException.INSUFFICIENT_PERMISSIONS_CODE

        /**
         * Admin-gated commands the app sends without the user asking for them, so a refusal is
         * not worth a notice: a pull-to-refresh asks for a library sync on the side, and for a
         * non-admin account the notice came up on every refresh (2026-10-12).
         */
        private val UNPROMPTED_COMMANDS = setOf(MaCommands.Music.SYNC)
        /** Argument values never written to the log; see [redactSecrets]. */
        private val SENSITIVE_ARG_KEYS = setOf("password", "token", "pairing_token")
        private const val ARGS_LOG_LIMIT = 120
    }

    private var okHttpClient: OkHttpClient = baseOkHttpClient
    @Volatile private var webSocket: WebSocket? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var handoverProbeJob: Job? = null

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _isReconnecting = MutableStateFlow(false)
    /**
     * Whether a failed connect is retried and revived by a network change. True once a connection
     * has authenticated, or when the credentials are saved ones ([ConnectOrigin.SAVED_CREDENTIALS]):
     * those worked before, so a failure is far more likely the network than the address.
     */
    @VisibleForTesting
    @Volatile internal var retriesEnabled = false

    /**
     * Whether the current connection was started by the user signing in (credentials, OAuth or
     * a token entered in Settings). Such a connection trusts the server that answers; reconnects
     * after it are automatic and may only send credentials to that trusted server.
     */
    @Volatile private var explicitSignIn = false
    /** True when a reconnect attempt is scheduled or in-flight. */
    val isReconnecting: StateFlow<Boolean> = _isReconnecting.asStateFlow()

    private val _events = MutableSharedFlow<ServerEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<ServerEvent> = _events.asSharedFlow()

    private val _rejectedTokens = MutableSharedFlow<RejectedToken>(extraBufferCapacity = 4)

    /**
     * A token the server refused, with the server that refused it. Its owner forgets exactly
     * that token: reading the state after an error could not tell a refused token from a
     * password sign-in that failed while another server's token was saved.
     */
    val rejectedTokens: SharedFlow<RejectedToken> = _rejectedTokens.asSharedFlow()

    private val _connectionPathLost = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * The network path to the server is gone: a probe after a network change got no answer
     * and the MA socket was dropped, or the default network was lost with MA already down.
     * The Sendspin socket shares that path and sees nothing either way: behind an always-on
     * VPN it stayed open and silent for the whole outage (26 s on the S25, 2026-11-05), so
     * SendspinCoordinator restarts it on this event and the drop path starts at once.
     */
    val connectionPathLost: SharedFlow<Unit> = _connectionPathLost.asSharedFlow()
    private val _startupReady = MutableStateFlow(false)
    val startupReady: StateFlow<Boolean> = _startupReady.asStateFlow()

    @VisibleForTesting
    internal val pendingRequests = ConcurrentHashMap<String, CompletableDeferred<JsonElement?>>()
    // Message ids of pending UNPROMPTED_COMMANDS, whose permission refusal raises no notice.
    private val unpromptedRequests = ConcurrentHashMap.newKeySet<String>()
    private val partialResults = ConcurrentHashMap<String, MutableList<JsonElement>>()

    /**
     * Rolling 1-second counter of outbound WS commands. Logs a summary
     * whenever the rate exceeds 5/sec so spam from the volume / playback
     * paths is immediately visible in logcat. Survives across reconnects.
     */
    private val commandRateTracker = CommandRateTracker()

    private class CommandRateTracker {
        private val windowMs = 1_000L
        private val warnThreshold = 5
        private val timestamps = ArrayDeque<Long>()
        private val perCommand = HashMap<String, Int>()

        @Synchronized
        fun tick(command: String) {
            val now = System.currentTimeMillis()
            timestamps.addLast(now)
            perCommand.merge(command, 1) { a, b -> a + b }
            while (timestamps.isNotEmpty() && now - timestamps.first() > windowMs) {
                timestamps.removeFirst()
            }
            val size = timestamps.size
            if (size >= warnThreshold) {
                val summary = perCommand.entries
                    .sortedByDescending { it.value }
                    .take(4)
                    .joinToString(", ") { "${it.key}=${it.value}" }
                Log.w("WSOut", "Burst: ${size}/s — $summary")
            }
            // Reset per-command counts roughly every window so it stays
            // representative; small inaccuracy at the edges is fine for
            // diagnostic logging.
            if (timestamps.size <= 1) perCommand.clear()
        }
    }

    @Volatile var serverInfo: ServerInfo? = null
        private set
    @Volatile var authToken: String? = null
        private set
    @Volatile private var serverUrl: String? = null
    // Taken by connect, connectWithLogin and disconnect, and by the socket callbacks that write
    // the state, so a check of the generation and the write that depends on it go together.
    private val connectLock = Any()
    // The server_id a token saved for one server was stored under; see connect().
    @Volatile private var expectedServerId: String? = null
    @Volatile private var pendingLogin: Pair<String, String>? = null
    @Volatile private var savedCredentials: Pair<String, String>? = null
    @Volatile private var onTokenReceived: ((String) -> Unit)? = null
    @Volatile var userDisconnected = false
        private set
    @Volatile private var reconnectJob: Job? = null
    // The reconnect job while it sleeps out its delay; after that it only runs doConnect.
    @Volatile private var sleepingReconnectJob: Job? = null

    /** Consumed retry budget; drives the aggressive -> patient -> give-up escalation. */
    @VisibleForTesting
    internal var reconnectAttempts = 0
    /**
     * Guards the window between opening the socket and receiving the server
     * handshake (`server_id`). OkHttp's connectTimeout only covers the TCP +
     * WebSocket upgrade; once the socket is open, a server that never sends its
     * handshake would leave us in [ConnectionState.Connecting] forever with no
     * error. Cancelled the moment the handshake arrives (auth then governs via
     * its own per-command timeout).
     */
    @Volatile private var handshakeWatchdogJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastNetworkReviveMs = 0L
    @Volatile
    private var connectionGeneration = 0
    // The last generation whose socket closed or failed; see doConnect.
    @Volatile
    private var endedGeneration = 0

    /**
     * When the current connection authenticated, or 0 once that has been consumed
     * by a disconnect. Read from the OkHttp callback threads, written from the auth
     * coroutine, hence volatile. See [consumeStableConnectionBackoffReset].
     */
    @VisibleForTesting
    @Volatile
    internal var lastAuthenticatedAtMs = 0L

    fun setSavedCredentials(username: String, password: String) {
        if (username.isNotBlank() && password.isNotBlank()) {
            savedCredentials = username to password
        }
    }

    /**
     * Forgets the password kept for the token fallback. Called on sign-out and on a
     * sign-in that uses no password, so a failing token on the next server cannot
     * fall back to the previous account's password.
     */
    fun clearSavedCredentials() {
        savedCredentials = null
    }

    /**
     * Convert a server-supplied UTC timestamp (seconds since epoch, fractional)
     * into a local-monotonic value compatible with [System.currentTimeMillis].
     *
     * MA's `elapsed_time_last_updated` is a wall-clock value reported by the
     * server. If the client's clock is close to the server's (NTP-synced
     * devices), the simple `* 1000` conversion is accurate enough for our
     * interpolation needs (we only care about the delta vs. "now"). When the
     * resulting value would land in the future relative to the current local
     * clock, we clamp to "now" — that's the same defensive behaviour the MA
     * frontend's [computeElapsedTime] uses to avoid negative deltas.
     */
    fun serverWallSecondsToLocalMs(serverWallSeconds: Double): Long {
        val candidate = (serverWallSeconds * 1000.0).toLong()
        val now = System.currentTimeMillis()
        return if (candidate > now) now else candidate
    }

    fun configureMtls(privateKey: PrivateKey, certChain: Array<X509Certificate>) {
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("client", privateKey, charArrayOf(), certChain)
        }

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, charArrayOf())
        }

        // Trust all server certs (the server cert validation is handled by the system)
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(null as KeyStore?)
        }

        val sslContext = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, tmf.trustManagers, null)
        }

        val trustManager = tmf.trustManagers.first() as X509TrustManager

        okHttpClient = baseOkHttpClient.newBuilder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()

        Log.d(TAG, "mTLS configured with client certificate")
    }

    fun clearMtls() {
        okHttpClient = baseOkHttpClient
        Log.d(TAG, "mTLS cleared")
    }

    fun markStartupReady() {
        _startupReady.value = true
    }

    /** Where the credentials of a [connect] come from; decides whether a first failure is retried. */
    enum class ConnectOrigin {
        /**
         * Saved after an earlier sign-in. A failure is retried like a lost connection. A process
         * started in the background (Android Auto on mobile data) can connect before a VPN such
         * as Tailscale is up, and that first failure used to leave the client dead until the app
         * was opened (issue #78).
         */
        SAVED_CREDENTIALS,

        /** Just entered by the user. A failure is reported and not retried, since it is most likely a wrong address. */
        SIGN_IN,
    }

    /**
     * Connects to [url] with [token]. When [expectedServerId] is given, the token is sent only
     * to the server whose greeting carries that `server_id`: a token saved for one server must
     * not reach another machine that answers at the same address.
     */
    fun connect(url: String, token: String, origin: ConnectOrigin, expectedServerId: String? = null): Int =
        synchronized(connectLock) { connectLocked(url, token, origin, expectedServerId) }

    private fun connectLocked(url: String, token: String, origin: ConnectOrigin, expectedServerId: String?): Int {
        // A pending retry suppresses this call, EXCEPT an idle-phase sleep: that one
        // is up to IDLE_RETRY_MS away, and a caller asking to connect now (the user
        // opening the app, an auto-connect site seeing a dead client) must not be
        // told to wait it out. Measured in the field: after the retry budget was
        // spent, opening the app logged "connect() ignored: connection already
        // active/connecting" and every command then failed on the auth timeout,
        // leaving force-stop as the only way back.
        val hasOngoingReconnect = reconnectJob?.isActive == true && !isIdleRetrySleeping()
        val sameEndpoint = serverUrl == url && authToken == token
        val isActiveOrConnecting = webSocket != null ||
                _connectionState.value is ConnectionState.Connecting ||
                _connectionState.value is ConnectionState.Connected
        if (!userDisconnected && sameEndpoint && (isActiveOrConnecting || hasOngoingReconnect)) {
            Log.d(TAG, "connect() ignored: connection already active/connecting for ${displayAddressOf(url)}")
            return connectionGeneration
        }
        // Set both ways: a successful session turns retries on, and a sign-in to a mistyped
        // address afterwards kept retrying it instead of showing one error. Set only after the
        // check above, so a sign-in to the server already connected does not turn off the
        // retries of the connection it leaves in place.
        retriesEnabled = origin == ConnectOrigin.SAVED_CREDENTIALS
        explicitSignIn = origin == ConnectOrigin.SIGN_IN
        this.expectedServerId = expectedServerId
        serverUrl = url
        authToken = token
        pendingLogin = null
        userDisconnected = false
        ensureNetworkCallback()
        cancelReconnect()
        return doConnect(url)
    }

    /**
     * Signs in to [url] with a username and password and returns the generation of the
     * connection, as [connect] does. [expectedServerId] works as there: a password the app
     * filled in for one server goes only to that server. [onToken] receives the token the
     * server issues; a caller that reads it from [authenticatedSession] passes none.
     */
    fun connectWithLogin(
        url: String,
        username: String,
        password: String,
        expectedServerId: String? = null,
        onToken: ((String) -> Unit)? = null
    ): Int = synchronized(connectLock) {
        // Same idle-sleep exception as [connect].
        val hasOngoingReconnect = reconnectJob?.isActive == true && !isIdleRetrySleeping()
        val sameEndpoint = serverUrl == url && pendingLogin == (username to password)
        val isActiveOrConnecting = webSocket != null ||
                _connectionState.value is ConnectionState.Connecting ||
                _connectionState.value is ConnectionState.Connected
        if (!userDisconnected && sameEndpoint && (isActiveOrConnecting || hasOngoingReconnect)) {
            Log.d(TAG, "connectWithLogin() ignored: connection already active/connecting for ${displayAddressOf(url)}")
            return@synchronized connectionGeneration
        }
        serverUrl = url
        authToken = null
        explicitSignIn = true
        // A sign-in that fails shows one error; it does not keep retrying the address.
        retriesEnabled = false
        this.expectedServerId = expectedServerId
        pendingLogin = username to password
        onTokenReceived = onToken
        userDisconnected = false
        ensureNetworkCallback()
        cancelReconnect()
        doConnect(url)
    }

    /** Opens a new socket to [url] and returns its generation. */
    private fun doConnect(url: String): Int = synchronized(connectLock) { doConnectLocked(url) }

    private fun doConnectLocked(url: String): Int {
        // Close any existing connection first
        webSocket?.close(1000, null)
        webSocket = null

        // Warn about HTTP on non-private networks
        if (url.startsWith("http://", ignoreCase = true)) {
            val host = try { java.net.URI(url).host } catch (_: Exception) { null }
            if (host != null && !isPrivateHost(host)) {
                Log.w(TAG, "Using insecure HTTP for non-local host: $host. Consider HTTPS.")
            }
        }

        val gen = ++connectionGeneration
        _connectionState.value = ConnectionState.Connecting
        startHandshakeWatchdog(gen)
        val wsUrl = webSocketUrl(url, "ws")

        val client = httpClientFor(url)

        val request = try {
            Request.Builder().url(wsUrl).build()
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid server URL: ${displayAddressOf(wsUrl)} (${e.javaClass.simpleName})")
            _connectionState.value = errorState("Invalid server URL. Include http:// or https://", gen)
            return gen
        }
        val socket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (gen != connectionGeneration) return
                Log.d(TAG, "WebSocket opened")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != connectionGeneration) return
                try {
                    handleMessage(text, webSocket, gen)
                } catch (e: Exception) {
                    Log.e(TAG, "handleMessage error: ${e.message}")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (gen != connectionGeneration) return
                Log.d(TAG, "WebSocket closing: $code $reason")
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (gen != connectionGeneration) return
                Log.d(TAG, "WebSocket closed: $code $reason")
                cancelHandshakeWatchdog()
                endedGeneration = gen
                this@MaWebSocketClient.webSocket = null
                synchronized(connectLock) {
                    if (gen == connectionGeneration) _connectionState.value = ConnectionState.Disconnected
                }
                consumeStableConnectionBackoffReset()
                failAllPending("Connection closed")
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (gen != connectionGeneration) return
                Log.e(TAG, "WebSocket failure: ${t.message}")
                cancelHandshakeWatchdog()
                endedGeneration = gen
                this@MaWebSocketClient.webSocket = null
                failAllPending("Connection lost")

                if (isPermanentSslError(t)) {
                    Log.e(TAG, "Permanent SSL/TLS error, not retrying")
                    writeError(
                        "TLS certificate mismatch. The server certificate doesn't match this hostname.",
                        gen
                    )
                    return
                }

                writeError(describeConnectionFailure(t, url, signingIn = explicitSignIn), gen)
                consumeStableConnectionBackoffReset()
                scheduleReconnect()
            }
        })
        // OkHttp can call onFailure before newWebSocket returns: an unresolvable host fails in
        // milliseconds from the DNS cache. Assigning unconditionally then kept a dead socket,
        // and connect() refused to replace it ("ignored") until the next retry. The listener
        // marks the generation ended before it clears the field, and the field is written here
        // before the mark is read, so either this check sees the mark or the listener's clear
        // comes after this write.
        webSocket = socket
        if (endedGeneration == gen && webSocket === socket) webSocket = null
        return gen
    }

    /**
     * Fail an attempt that opened the socket but never received the server
     * handshake. Only fires while this attempt is still the current generation
     * and still [ConnectionState.Connecting]; a completed handshake cancels it
     * ([cancelHandshakeWatchdog]), so it never preempts a slow auth. Mirrors the
     * [onFailure] path (surface an error, then let [scheduleReconnect]'s
     * `retriesEnabled` guard decide whether to retry).
     */
    private fun startHandshakeWatchdog(gen: Int) {
        handshakeWatchdogJob?.cancel()
        handshakeWatchdogJob = scope.launch {
            delay(HANDSHAKE_TIMEOUT_MS)
            if (gen != connectionGeneration) return@launch
            if (_connectionState.value !is ConnectionState.Connecting) return@launch
            Log.e(TAG, "Handshake timeout: no server response within ${HANDSHAKE_TIMEOUT_MS}ms")
            webSocket?.close(1000, "handshake timeout")
            webSocket = null
            failAllPending("Handshake timeout")
            writeError(
                "Server not responding. Check the address and that Music Assistant is reachable on this network.",
                gen
            )
            consumeStableConnectionBackoffReset()
            scheduleReconnect()
        }
    }

    private fun cancelHandshakeWatchdog() {
        handshakeWatchdogJob?.cancel()
        handshakeWatchdogJob = null
    }

    // Written directly only where the caller already owns its generation: the invalid-URL write
    // in doConnectLocked, under the lock, and the retry budget in scheduleReconnect. Socket
    // callbacks go through [writeError].
    private fun errorState(message: String, gen: Int) = ConnectionState.Error(message, gen)

    /** Writes the error of socket [gen], unless a newer socket has replaced it meanwhile. */
    private fun writeError(message: String, gen: Int) = synchronized(connectLock) {
        if (gen == connectionGeneration) _connectionState.value = errorState(message, gen)
    }

    /**
     * What the last connection of this process signed in with, kept after it ends, so a caller
     * that reconnects while MA is down still uses one server's address and token together.
     * Null before the first connection of the process, after Sign out ([forgetLastSession]),
     * and after its token was refused.
     */
    @Volatile var lastSession: AuthenticatedSession? = null
        private set

    /**
     * Forgets [lastSession], unless it belongs to [keepServerId]. Sign out forgets it outright,
     * so nothing reconnects with the old account. An attempt that is not saved forgets a session
     * of any server but the one the app returns to, so nothing keeps connecting to a server the
     * user did not stay on.
     */
    fun forgetLastSession(keepServerId: String? = null) {
        if (keepServerId == null || lastSession?.serverId != keepServerId) lastSession = null
    }

    /**
     * What the connection [generation] signed in with, while it is the current connected one,
     * or null. The URL, the token and the server are fixed together when it connected, so a
     * caller that saves them never mixes them with a newer connection's.
     */
    fun authenticatedSession(generation: Int): AuthenticatedSession? {
        val state = _connectionState.value as? ConnectionState.Connected ?: return null
        if (state.generation != generation || generation != connectionGeneration) return null
        return state.session
    }

    fun disconnect() = synchronized(connectLock) {
        // A new generation, so an answer that the old socket's sign-in gets after this cannot
        // write Connected over Disconnected or keep a session.
        connectionGeneration++
        userDisconnected = true
        retriesEnabled = false
        lastAuthenticatedAtMs = 0L
        cancelReconnect()
        cancelHandshakeWatchdog()
        webSocket?.close(1000, "User disconnect")
        webSocket = null
        _connectionState.value = ConnectionState.Disconnected
        failAllPending("Disconnected")
    }

    /**
     * Called when the device's active network transport changes (WiFi ↔ cellular,
     * roaming, captive portal exit, etc.). Evicts the OkHttp connection pool so
     * subsequent image (Coil) and HTTP API requests pick up fresh connections on
     * the new route — without this, the pool hands out idle keep-alive entries
     * bound to the previous transport's dead local IP, visible as missing cover
     * art after a network change.
     *
     * evictAll() does not touch the open MA WebSocket, and it is not closed blindly
     * either: SendspinAudioController restarts Sendspin on every MA reconnect (see
     * Collector 6), which cuts the audio, and a socket that survived the switch should
     * keep streaming. It is asked a question instead ([probeAfterHandover]), and closed
     * only when no answer comes.
     */
    fun handleTransportChange() {
        Log.d(TAG, "Transport change: evicting connection pool")
        okHttpClient.connectionPool.evictAll()
        probeAfterHandover()
    }

    /**
     * A socket left half open by a network switch carries nothing in either direction, and
     * OkHttp's ping notices only after 30 to 60 s, while MA and the Sendspin stream sit dead
     * (2026-07-25: a ping timeout 30 s after a handover, with the network up the whole time).
     * One small command with a short deadline tells the two cases apart within
     * [HANDOVER_PROBE_TIMEOUT_MS]. No answer closes the socket, and the usual failure path
     * reconnects, which restarts Sendspin as well. One probe at a time, since a single switch
     * fires a burst of network callbacks.
     */
    private fun probeAfterHandover() {
        if (_connectionState.value !is ConnectionState.Connected) return
        if (handoverProbeJob?.isActive == true) return
        val socket = webSocket ?: return
        handoverProbeJob = scope.launch {
            val error = try {
                sendCommand(
                    MaCommands.Server.INFO,
                    timeoutMs = HANDOVER_PROBE_TIMEOUT_MS,
                    retryAfterTimeout = false,
                )
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            if (isAnswerFromServer(error)) {
                Log.d(TAG, "Handover: the connection answered, keeping it")
                return@launch
            }
            // A reconnect that already replaced the socket needs nothing more.
            if (webSocket !== socket) return@launch
            Log.w(TAG, "Handover: no answer within ${HANDOVER_PROBE_TIMEOUT_MS}ms (${error?.message}), dropping the connection")
            socket.cancel()
            _connectionPathLost.tryEmit(Unit)
        }
    }

    /**
     * The default network was lost and none replaced it. A socket on it may stay open with
     * nothing behind it until its ping times out, so the same question as after a handover is
     * asked. With MA already down there is nothing to ask, and only the path event is sent.
     * Runs on this client's IO scope whatever thread calls it: evicting the pool closes TLS
     * sockets, which is network I/O and must not run on the main thread.
     */
    fun checkPathAfterNetworkLoss() {
        scope.launch {
            okHttpClient.connectionPool.evictAll()
            if (_connectionState.value is ConnectionState.Connected) {
                Log.d(TAG, "Network lost with no replacement: probing the connection")
                probeAfterHandover()
            } else {
                Log.d(TAG, "Network lost with no replacement while MA is down")
                _connectionPathLost.tryEmit(Unit)
            }
        }
    }

    /**
     * Register a process-lifetime default-network callback so the WS auto-revives
     * when usable connectivity returns. The retry budget ([MAX_RETRY_COUNT]) is
     * finite: a long outage (e.g. roaming onto an AP whose subnet can't route to
     * the server) exhausts it, the client gives up into [ConnectionState.Error],
     * and nothing else re-triggers it. This covers the missing wake-up:
     *  - onAvailable: a new default network (WiFi<->mobile handover).
     *  - onLinkPropertiesChanged: a same-network DHCP/subnet change (a roam that
     *    swaps the local IP onto a subnet that can finally reach the server) —
     *    this one fires no onAvailable, so it was previously invisible.
     * Idempotent; a no-op when constructed without a Context.
     */
    private fun ensureNetworkCallback() {
        if (networkCallback != null) return
        val cm = appContext?.getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onNetworkAvailable("available")
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) =
                onNetworkAvailable("link-change")
        }
        networkCallback = cb
        try {
            cm.registerDefaultNetworkCallback(cb)
            Log.d(TAG, "Network callback registered (auto-revive)")
        } catch (e: Exception) {
            Log.w(TAG, "registerDefaultNetworkCallback failed: ${e.message}")
            networkCallback = null
        }
    }

    /**
     * Connectivity (re)appeared. Evict pooled connections bound to the old route,
     * then revive the WS if it isn't live: reset the backoff to aggressive and
     * reconnect, even out of the terminal Error state the exhausted retry budget
     * left us in. No-op while connected/connecting, after a user disconnect, or
     * while retries are off (a fresh sign-in that has not connected yet; a VPN
     * coming up revives a saved-credentials client that never connected).
     * Debounced so one transition's callback burst yields one revive.
     */
    private fun onNetworkAvailable(reason: String) {
        scope.launch {
            handleTransportChange()
            revive("Network $reason", ReviveBudget.FULL)
        }
    }

    /**
     * Connect now if the connection is down: something says the server is likely reachable
     * again, or the user is waiting on it. A phone call on mobile data suspends the data and
     * ends without any network event, so after a long call the retry budget is spent and the
     * next idle probe can be up to [IDLE_RETRY_MS] away. Called when audio focus returns after
     * an interruption (the end of a call) and when a player command finds the socket down.
     *
     * Unlike a network revive this does not refill the whole retry budget, because nothing says
     * the server is reachable again and the callers can repeat often. A pending short retry is
     * left alone. From the idle phase it connects at once and, if that fails, runs one patient
     * cycle ([PATIENT_RETRY_COUNT] retries at [PATIENT_RETRY_MS]) before going idle again.
     */
    fun reconnectNow(reason: String) {
        scope.launch { revive(reason, ReviveBudget.PATIENT_CYCLE) }
    }

    /** How much of the retry budget a revive grants, as the attempts it counts as spent. */
    @VisibleForTesting
    internal enum class ReviveBudget(val attemptsSpent: Int) {
        /** The network changed: the server may well be reachable, start from the fast retries. */
        FULL(0),

        /** Only a hint that it may be: one round of the slower retries. */
        PATIENT_CYCLE(AGGRESSIVE_RETRY_COUNT),
    }

    /** What a revive does: connect now, or leave a pending short retry to run. */
    @VisibleForTesting
    internal sealed interface ReviveAction {
        /** The retry counter after the revive. */
        val attempts: Int

        data class ConnectNow(override val attempts: Int) : ReviveAction
        data class KeepPendingRetry(override val attempts: Int) : ReviveAction
    }

    /**
     * An idle-phase sleep can be [IDLE_RETRY_MS] long: a fresh reason to connect must preempt it
     * rather than wait out the window. A short retry is left to run; a network change still
     * restarts its budget, a [ReviveBudget.PATIENT_CYCLE] leaves it as it is.
     */
    @VisibleForTesting
    internal fun reviveAction(budget: ReviveBudget, shortRetryPending: Boolean, attempts: Int): ReviveAction =
        when {
            !shortRetryPending -> ReviveAction.ConnectNow(budget.attemptsSpent)
            budget == ReviveBudget.FULL -> ReviveAction.KeepPendingRetry(budget.attemptsSpent)
            else -> ReviveAction.KeepPendingRetry(attempts)
        }

    private fun revive(reason: String, budget: ReviveBudget) {
        if (userDisconnected || !retriesEnabled) return
        val url = serverUrl ?: return
        val state = _connectionState.value
        if (state is ConnectionState.Connected || state is ConnectionState.Connecting) return
        val now = System.currentTimeMillis()
        if (now - lastNetworkReviveMs < NETWORK_REVIVE_DEBOUNCE_MS) return
        lastNetworkReviveMs = now
        val shortRetryPending = reconnectJob?.isActive == true && !isIdleRetrySleeping()
        val action = reviveAction(budget, shortRetryPending, reconnectAttempts)
        reconnectAttempts = action.attempts
        when (action) {
            is ReviveAction.KeepPendingRetry ->
                Log.d(TAG, "$reason: retry already in flight (attempts=${action.attempts})")
            is ReviveAction.ConnectNow -> {
                reconnectJob?.cancel()
                Log.d(TAG, "$reason: reviving WS connection")
                doConnect(url)
            }
        }
    }

    private fun scheduleReconnect() {
        if (userDisconnected) return
        if (!retriesEnabled) return // a first sign-in that fails is not retried
        val url = serverUrl ?: return
        if (authToken == null && pendingLogin == null && savedCredentials == null) return
        // Only a job still sleeping is a pending retry. A job that has woken is inside
        // doConnect, and a connect can fail before that call returns: an unresolvable host
        // fails in milliseconds from the DNS cache. Returning here then left no retry at all.
        // Measured in the field (2026-10-12): mobile data dropped during two phone calls, the
        // tenth attempt failed 5 ms after it started, and the app stayed offline for ten
        // minutes until it was reopened.
        if (sleepingReconnectJob?.isActive == true) return

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val attempt = reconnectAttempts + 1
            if (attempt == MAX_RETRY_COUNT + 1) {
                // Budget spent. Settle into the idle phase: surface the plain error and
                // stop advertising an active retry, but keep probing slowly instead of
                // giving up outright (see retryDelayBaseMs).
                Log.w(TAG, "Retry budget ($MAX_RETRY_COUNT) spent, dropping to idle retries")
                _connectionState.value = errorState("Connection lost. Check server and retry.", connectionGeneration)
            }
            _isReconnecting.value = attempt <= MAX_RETRY_COUNT
            val jitterFactor = ThreadLocalRandom.current().nextDouble(0.85, 1.15)
            val delayMs = (retryDelayBaseMs(attempt) * jitterFactor).toLong()
            val phase = if (attempt > MAX_RETRY_COUNT) "idle" else "$attempt/$MAX_RETRY_COUNT"
            Log.d(TAG, "Reconnecting in ${delayMs}ms (attempt=$phase)")
            // Pinned BEFORE the sleep, not after.
            //
            // This is what tells everyone else which phase we are in, and an idle
            // sleep is up to IDLE_RETRY_MS long, so the counter has to be right
            // WHILE we sleep rather than once we wake. Updating it afterwards left
            // `reconnectAttempts` at MAX_RETRY_COUNT during the idle sleep, so
            // `isIdleRetrySleeping` read false and returning connectivity was
            // dismissed as "retry already in flight": measured in the field, the
            // network came back 88 seconds into a 992-second sleep and the app sat
            // there for the remaining 15 minutes.
            //
            // Coerced to the sentinel so the counter cannot run away over a long
            // outage.
            reconnectAttempts = pinnedAttemptCounter(attempt)
            // Cleared only by this job: a cancelled job's finally can run after its successor
            // has started sleeping.
            val self = coroutineContext.job
            sleepingReconnectJob = self
            try {
                delay(delayMs)
            } finally {
                if (sleepingReconnectJob === self) sleepingReconnectJob = null
            }
            if (userDisconnected) return@launch
            doConnect(url)
        }
    }

    /**
     * Retry cadence: aggressive (~1 s) for the first [AGGRESSIVE_RETRY_COUNT] attempts,
     * patient (~5 s) up to [MAX_RETRY_COUNT], then idle ([IDLE_RETRY_MS]) forever.
     *
     * The idle phase exists because giving up outright stranded the client: on the
     * outage that motivated this, ConnectivityManager reported NO network transition
     * for 4 hours (the device had a network, just no route to the server), so
     * [onNetworkAvailable] never fired and nothing else re-triggered a connect. The
     * client would have stayed in [ConnectionState.Error] until an app restart, taking
     * Sendspin and Follow Me down with it. A ~15 min probe costs a handful of radio
     * wake-ups per hour instead of the ~3600 the unbounded aggressive loop caused.
     */
    @VisibleForTesting
    internal fun retryDelayBaseMs(attempt: Int): Long = when {
        attempt <= AGGRESSIVE_RETRY_COUNT -> AGGRESSIVE_RETRY_MS
        attempt <= MAX_RETRY_COUNT -> PATIENT_RETRY_MS
        else -> IDLE_RETRY_MS
    }

    private fun cancelReconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
        _isReconnecting.value = false
        resetReconnectBackoff()
    }

    private fun resetReconnectBackoff() {
        reconnectAttempts = 0
    }

    /**
     * Whether a reconnect job is currently sleeping out an IDLE-phase delay, i.e. a
     * wait of up to [IDLE_RETRY_MS] rather than the seconds an aggressive or patient
     * retry takes.
     *
     * The distinction decides whether a fresh reason to connect (returning
     * connectivity, or the user opening the app) should preempt the pending retry.
     * Interrupting a 1-second aggressive retry buys nothing and reopens the
     * reconnect-storm risk the retry budget exists to prevent; leaving a 15-minute
     * idle sleep in place means the app looks broken for a quarter of an hour after
     * the network is already back.
     */
    private fun isIdleRetrySleeping(): Boolean =
        reconnectJob?.isActive == true && isIdleRetryPhase(reconnectAttempts)

    /**
     * Whether [attempts] is past the retry budget, i.e. the next wait is an
     * [IDLE_RETRY_MS] one. Separate from [isIdleRetrySleeping] so the threshold can
     * be pinned by a test without a live reconnect job: the field failure was
     * exactly an off-by-one here, with the counter still reading [MAX_RETRY_COUNT]
     * during the first idle sleep instead of the sentinel above it.
     */
    @VisibleForTesting
    internal fun isIdleRetryPhase(attempts: Int): Boolean = attempts > MAX_RETRY_COUNT

    /** The value [scheduleReconnect] pins the counter to for a given attempt. */
    @VisibleForTesting
    internal fun pinnedAttemptCounter(attempt: Int): Int = attempt.coerceAtMost(MAX_RETRY_COUNT + 1)

    private fun handleMessage(text: String, socket: WebSocket, gen: Int) {
        try {
            val obj = json.parseToJsonElement(text).jsonObject

            when {
                "server_id" in obj -> {
                    // Handshake arrived: auth now governs its own bounded timeout.
                    cancelHandshakeWatchdog()
                    val info = json.decodeFromJsonElement<ServerInfo>(obj)
                    serverInfo = info
                    Log.d(TAG, "Server: ${info.serverVersion}")
                    authenticate(socket, info, gen)
                }

                "message_id" in obj -> {
                    val messageId = obj["message_id"]!!.jsonPrimitive.content

                    if ("error" in obj || "error_code" in obj) {
                        val errorCode = obj["error_code"]?.jsonPrimitive?.intOrNull
                        // The server can repeat the address it could not play, login included, and
                        // this text goes to the logs and to the screen.
                        val errorMsg = MediaIdentity.withoutAddressLogins(
                            obj["error"]?.jsonPrimitive?.contentOrNull
                                ?: obj["details"]?.jsonPrimitive?.contentOrNull
                                ?: "Unknown error"
                        )
                        Log.e(TAG, "RPC error [$messageId]: $errorMsg (code=$errorCode)")
                        // MA 2.9.0+ gates some write commands (create/remove group, save player
                        // config, ...) behind an admin role and returns InsufficientPermissions
                        // for everyone else. Surface a single friendly app-level notice from this
                        // one choke point so every admin-gated command is covered.
                        if (errorCode == ERROR_INSUFFICIENT_PERMISSIONS && messageId !in unpromptedRequests) {
                            accountNoticeReporter?.reportPermissionDenied()
                        }
                        pendingRequests.remove(messageId)?.completeExceptionally(
                            MaApiException(errorMsg, errorCode ?: -1)
                        )
                        return
                    }

                    val result = obj["result"]
                    val partial = obj["partial"]?.jsonPrimitive?.booleanOrNull ?: false

                    if (partial) {
                        // Ignore unsolicited partial chunks for commands we did not await.
                        if (!pendingRequests.containsKey(messageId) && !partialResults.containsKey(messageId)) {
                            return
                        }
                        val list = partialResults.getOrPut(messageId) { mutableListOf() }
                        if (result is JsonArray) list.addAll(result) else if (result != null) list.add(result)
                    } else {
                        val deferred = pendingRequests.remove(messageId)
                        val accumulated = partialResults.remove(messageId)
                        if (accumulated != null) {
                            if (result is JsonArray) accumulated.addAll(result) else if (result != null) accumulated.add(result)
                            deferred?.complete(JsonArray(accumulated))
                        } else {
                            deferred?.complete(result)
                        }
                    }
                }

                "event" in obj -> {
                    val event = json.decodeFromJsonElement<ServerEvent>(obj)
                    if (!_events.tryEmit(event)) {
                        scope.launch {
                            _events.emit(event)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Parse error: ${e.message}")
        }
    }

    /**
     * Signs in on [socket], the socket of generation [gen] that greeted as [info]. Every auth
     * command goes out on that socket, not on whichever socket is current, so a sign-in that a
     * newer socket replaced cannot carry a token or a password to the newer socket's server, and a
     * refusal is that server's answer.
     */
    private fun authenticate(socket: WebSocket, info: ServerInfo, gen: Int) {
        scope.launch {
            // The token this sign-in sent and the server refused, judged by the token's own
            // answer: a refused password fallback after a token that only timed out says nothing
            // about the token.
            var refusedToken: String? = null
            // Written after the sign-in, outside its try: a storage failure there is not a
            // refused token.
            var trustServer: String? = null
            val offered = info.serverId
            try {
                val trusted = trustedServers?.trustedServerId?.first()
                // Read with the generation, after the suspension above, so a newer connect cannot
                // hand this sign-in its own credentials.
                val signIn = synchronized(connectLock) {
                    if (gen != connectionGeneration) {
                        null
                    } else {
                        SignInInputs(pendingLogin, authToken, savedCredentials, expectedServerId, explicitSignIn)
                    }
                }
                if (signIn == null) {
                    Log.d(TAG, "Sign-in of a replaced socket dropped before sending credentials")
                    return@launch
                }
                val gates = credentialGates(signIn.expectedServerId, signIn.explicitSignIn, trusted, offered)
                if (!gates.credentials) {
                    // Another machine answers at the saved address, typically a device on a
                    // foreign network at the same private IP. Neither the token nor the password
                    // goes to it; a retrying client tries again later, and the real server
                    // signs in as usual once the phone is back on its network.
                    Log.w(TAG, "Server at ${serverUrl?.let(::displayAddressOf)} is not the one signed in to; not sending credentials")
                    writeError(DIFFERENT_SERVER_MESSAGE, gen)
                    if (retriesEnabled) socket.close(1000, "different server")
                    return@launch
                }
                val login = signIn.pendingLogin
                val token = signIn.token
                val creds = signIn.savedCredentials
                if (login != null) {
                    loginOn(socket, gen, login.first, login.second)
                } else when (automaticSignIn(token, creds != null, gates.passwordFallback)) {
                    AutomaticSignIn.TOKEN -> {
                        // Try token auth first, fallback to saved credentials if it fails
                        try {
                            authorizeOn(socket, token!!, gen)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (!isTransientAuthFailure(e)) refusedToken = token
                            // The fallback was decided for this socket's server; a replaced
                            // socket sends nothing more.
                            if (gen != connectionGeneration) throw e
                            Log.w(TAG, "Token auth failed: ${e.message}, trying saved credentials")
                            if (creds != null && gates.passwordFallback) {
                                loginOn(socket, gen, creds.first, creds.second)
                            } else {
                                throw e  // No fallback available
                            }
                        }
                    }
                    AutomaticSignIn.PASSWORD -> {
                        Log.d(TAG, "No saved token, signing in with the saved password")
                        loginOn(socket, gen, creds!!.first, creds.second)
                    }
                    AutomaticSignIn.NONE -> {
                        writeError("No token or credentials available", gen)
                        return@launch
                    }
                }

                Log.d(TAG, "Authenticated")
                val current = synchronized(connectLock) {
                    (gen == connectionGeneration).also {
                        if (it) {
                            lastAuthenticatedAtMs = System.currentTimeMillis()
                            val session = authToken?.takeIf { t -> t.isNotBlank() }?.let { t ->
                                serverUrl?.let { url -> AuthenticatedSession(url, t, info.serverId) }
                            }
                            _connectionState.value = ConnectionState.Connected(info, gen, session)
                            if (session != null) lastSession = session
                        }
                    }
                }
                if (!current) return@launch
                retriesEnabled = true
                explicitSignIn = false
                if (trusted != info.serverId) trustServer = info.serverId
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val refused = refusedToken
                if (refused != null) {
                    // The token went out on this socket only, so the refusal is the answer of
                    // the server that greeted it, even when a newer socket has replaced it.
                    if (lastSession?.token == refused) lastSession = null
                    _rejectedTokens.tryEmit(RejectedToken(offered, refused))
                    // Not resent on the next reconnect, whatever ended the password after it.
                    synchronized(connectLock) { if (gen == connectionGeneration) authToken = null }
                }
                if (gen != connectionGeneration) {
                    Log.d(TAG, "Auth of a replaced socket ended: ${e.message}")
                    return@launch
                }
                if (isTransientAuthFailure(e)) {
                    // No answer is not a rejection. The token stays, so the app is not signed
                    // out by a handover or a slow server; a retrying client drops this socket
                    // and the normal reconnect signs in again.
                    Log.w(TAG, "Auth interrupted: ${e.message}; keeping the token")
                    writeError("No answer to sign-in: ${e.message}", gen)
                    if (retriesEnabled) socket.close(1000, "auth interrupted")
                } else {
                    Log.e(TAG, "Auth failed: ${e.message}")
                    writeError("Authentication failed: ${e.message}", gen)
                }
            }
            trustServer?.takeIf { gen == connectionGeneration }?.let { id ->
                try {
                    trustedServers?.setTrustedServerIdIf(id) { gen == connectionGeneration }
                } catch (e: IOException) {
                    Log.w(TAG, "Could not save the trusted server: ${e.message}")
                }
            }
        }
    }

    /** What a sign-in reads from the client, together, for the socket it belongs to. */
    private class SignInInputs(
        val pendingLogin: Pair<String, String>?,
        val token: String?,
        val savedCredentials: Pair<String, String>?,
        val expectedServerId: String?,
        val explicitSignIn: Boolean
    )

    /**
     * A connection that just dropped after having been authenticated for at least
     * [STABLE_CONNECTION_RESET_MS] earns a fresh retry budget: that drop is a
     * one-off (server restart, roam) rather than an unreachable server.
     *
     * Called from the disconnect paths only, and it CONSUMES the marker. Without
     * clearing [lastAuthenticatedAtMs] the elapsed time kept growing after the
     * socket died, so every subsequent failure also looked "stable" and reset the
     * budget again. That pinned `attempt` at 1 ([AGGRESSIVE_RETRY_MS]) forever, so
     * an unreachable server (observed: DNS failing while off-VPN on cellular)
     * produced a ~1 retry/s storm that never exhausted [MAX_RETRY_COUNT] and kept
     * the mobile radio awake for hours. [onNetworkAvailable] remains the way a
     * genuinely new route revives an exhausted budget.
     */
    @VisibleForTesting
    internal fun consumeStableConnectionBackoffReset(nowMs: Long = System.currentTimeMillis()) {
        val authenticatedAtMs = lastAuthenticatedAtMs
        lastAuthenticatedAtMs = 0L
        if (authenticatedAtMs <= 0L) return
        val connectedForMs = nowMs - authenticatedAtMs
        if (connectedForMs >= STABLE_CONNECTION_RESET_MS) {
            Log.d(TAG, "Stable connection lasted ${connectedForMs}ms, resetting reconnect backoff")
            resetReconnectBackoff()
        }
    }

    /**
     * Logs in on [socket] and signs in with the token the server returns. The token becomes the
     * client's only while [gen] is still the current generation.
     */
    private suspend fun loginOn(socket: WebSocket, gen: Int, username: String, password: String) {
        Log.d(TAG, "Logging in with saved credentials")
        val loginResult = sendOn(socket, gen, MaCommands.Auth.LOGIN, buildJsonObject {
            put("username", username)
            put("password", password)
            put("device_name", "MassDroid")
        })
        val loginObj = loginResult?.jsonObject
        val success = loginObj?.get("success")?.jsonPrimitive?.booleanOrNull ?: false
        val token = loginObj?.get("access_token")?.jsonPrimitive?.contentOrNull
        val error = loginObj?.get("error")?.jsonPrimitive?.contentOrNull

        if (!success || token.isNullOrBlank()) {
            throw MaApiException(error ?: "Login failed", -1)
        }

        val onToken = synchronized(connectLock) {
            if (gen != connectionGeneration) {
                throw MaApiException("Replaced by a newer connection", MaApiException.CONNECTION_LOST_CODE)
            }
            authToken = token
            pendingLogin = null
            onTokenReceived.also { onTokenReceived = null }
        }
        onToken?.invoke(token)
        Log.d(TAG, "Login successful")
        authorizeOn(socket, token, gen)
    }

    private suspend fun authorizeOn(socket: WebSocket, token: String, gen: Int) {
        sendOn(socket, gen, MaCommands.Auth.AUTH, buildJsonObject {
            put("token", token)
            put("device_name", "MassDroid")
        })
    }

    /**
     * Sends an auth command on [socket], of generation [gen], and waits for its answer. Auth
     * commands are sent once and never on another socket: the answer only counts from the server
     * the sign-in checked. A newer connect can complete between the sign-in's last check of the
     * generation and this send, and the shared socket field then names the newer server's socket.
     */
    private suspend fun sendOn(socket: WebSocket, gen: Int, command: String, args: JsonObject): JsonElement? {
        beforeAuthSend?.invoke(gen)
        val messageId = newMessageId()
        val deferred = CompletableDeferred<JsonElement?>().also { pendingRequests[messageId] = it }
        val msg = buildJsonObject {
            put("command", command)
            put("message_id", messageId)
            put("args", args)
        }
        Log.d("WSOut", "→ $command args=${redactSecrets(command, args)}")
        commandRateTracker.tick(command)
        try {
            if (!socket.send(msg.toString())) {
                throw MaApiException("WebSocket not connected", MaApiException.CONNECTION_LOST_CODE)
            }
            return withTimeout(authCommandTimeoutMs) { deferred.await() }
        } catch (_: TimeoutCancellationException) {
            throw MaApiException("Request timed out", MaApiException.TIMEOUT_CODE)
        } finally {
            pendingRequests.remove(messageId)
            partialResults.remove(messageId)
        }
    }

    private fun newMessageId(): String = UUID.randomUUID().toString().replace("-", "").take(12)

    /**
     * @param retryAfterTimeout whether a timed-out attempt is worth sending again. Safety is
     *   decided separately by [shouldRetryCommand]; this is for a command the server already
     *   handles slowness for on its own, where a second attempt only delays the answer or the
     *   failure. `music/search` is the case: the server deduplicates concurrent identical
     *   searches, so the retry waits on the very task the first attempt started.
     */
    suspend fun sendCommand(
        command: String,
        args: JsonObject? = null,
        awaitResponse: Boolean = true,
        timeoutMs: Long = 30_000,
        retryAfterTimeout: Boolean = true,
    ): JsonElement? {
        waitUntilReadyForCommand(command = command, awaitResponse = awaitResponse, timeoutMs = timeoutMs)
        // Not connected after the wait above gave the reconnect its chance. This
        // throws rather than returning `null` for the same reason [failAllPending]
        // does: `null` is the server saying "nothing", and a command that was never
        // sent must not be reported as one the server answered.
        if (_connectionState.value !is ConnectionState.Connected) {
            throw MaApiException("WebSocket not connected", MaApiException.CONNECTION_LOST_CODE)
        }
        // Two distinct retries live below, and they are safe in different cases.
        // A failed SEND never reached the server, so repeating it is safe for every
        // command, transport included. A TIMEOUT did reach it and may already have
        // taken effect, so only commands that can be repeated harmlessly get that one.
        val maxAttempts = 2
        val mayRetryAfterTimeout = retryAfterTimeout && shouldRetryCommand(command)
        var attempt = 1
        while (attempt <= maxAttempts) {
            val messageId = newMessageId()
            val deferred = if (awaitResponse) {
                CompletableDeferred<JsonElement?>().also { pendingRequests[messageId] = it }
                    .also { if (command in UNPROMPTED_COMMANDS) unpromptedRequests += messageId }
            } else {
                null
            }

            val msg = buildJsonObject {
                put("command", command)
                put("message_id", messageId)
                if (args != null) put("args", args)
            }

            // Per-command outbound trace. Tagged separately so it can be
            // grepped under "WSOut" regardless of which subsystem fired it.
            // Credentials are removed, not merely truncated: `auth/login` sends
            // `{"username":…,"password":…,"device_name":"MassDroid"}`, which is
            // about 82 characters, so the password used to land in the log whole.
            // Users are asked to attach these logs to bug reports. See
            // [redactSecrets]; args summary still capped to keep the line
            // scannable.
            Log.d("WSOut", "→ $command args=${redactSecrets(command, args)}")
            commandRateTracker.tick(command)
            val ws = webSocket
            if (ws == null || !ws.send(msg.toString())) {
                pendingRequests.remove(messageId)
                if (attempt < maxAttempts) {
                    Log.w(TAG, "sendCommand('$command') send failed on attempt $attempt, retrying")
                    delay(COMMAND_RETRY_DELAY_MS)
                    waitUntilReadyForCommand(command = command, awaitResponse = awaitResponse, timeoutMs = timeoutMs)
                    attempt++
                    continue
                }
                throw MaApiException("WebSocket not connected", MaApiException.CONNECTION_LOST_CODE)
            }
            if (!awaitResponse) return null

            try {
                return withTimeout(timeoutMs) { deferred!!.await() }
            } catch (_: TimeoutCancellationException) {
                if (attempt < maxAttempts && mayRetryAfterTimeout) {
                    Log.w(TAG, "sendCommand('$command') timed out on attempt $attempt, retrying")
                    delay(COMMAND_RETRY_DELAY_MS)
                    waitUntilReadyForCommand(command = command, awaitResponse = awaitResponse, timeoutMs = timeoutMs)
                    attempt++
                    continue
                }
                throw MaApiException("Request timed out", MaApiException.TIMEOUT_CODE)
            } finally {
                // Ensure no stale pending/partial state remains if request times out or caller is canceled.
                pendingRequests.remove(messageId)
                partialResults.remove(messageId)
                unpromptedRequests.remove(messageId)
            }
        }

        throw MaApiException("Command failed", -1)
    }

    private suspend fun waitUntilReadyForCommand(
        command: String,
        awaitResponse: Boolean,
        timeoutMs: Long
    ) {
        if (_connectionState.value is ConnectionState.Connected) return

        val waitTimeoutMs = if (awaitResponse) {
            min(timeoutMs, 5_000L)
        } else {
            min(timeoutMs, 2_000L)
        }

        try {
            withTimeout(waitTimeoutMs) {
                connectionState.first { it is ConnectionState.Connected }
            }
        } catch (_: TimeoutCancellationException) {
            Log.w(TAG, "sendCommand aborted: WebSocket not authenticated within timeout")
            return
        }
    }

    private fun isAuthCommand(command: String): Boolean {
        return command == MaCommands.Auth.AUTH || command == MaCommands.Auth.LOGIN
    }

    /**
     * Render a command's arguments for the log with anything identifying removed.
     *
     * The whole argument object is dropped for the two auth commands rather than
     * cleaned field by field: `auth/login` carries the username as well as the
     * password, and `auth` carries the token, and none of those values help
     * diagnose anything that the command name does not already tell us. For every
     * other command only the values of [SENSITIVE_ARG_KEYS] are replaced, keeping
     * the keys so the trace still shows the command's shape. A radio station added by
     * its address can carry a login in that address, which is removed as well.
     *
     * This matters because the Share logs button sends a day of retained history
     * as a bug-report attachment, so a value written here leaves the device.
     */
    @VisibleForTesting
    internal fun redactSecrets(command: String, args: JsonObject?): String? {
        if (args == null) return null
        if (isAuthCommand(command)) return "<redacted>"
        val cleaned = buildJsonObject {
            for ((key, value) in args) {
                put(key, if (key in SENSITIVE_ARG_KEYS) JsonPrimitive("<redacted>") else value)
            }
        }
        return MediaIdentity.withoutAddressLogins(cleaned.toString()).take(ARGS_LOG_LIMIT)
    }

    private fun shouldRetryCommand(command: String): Boolean = isRetryableCommand(command)

    /**
     * Abandon every command still waiting for an answer, because the socket is gone.
     *
     * These complete exceptionally rather than with `null`. A `null` result is a
     * legitimate answer from the server, meaning "done, nothing to return", and
     * callers read it that way: [MusicRepositoryImpl.search] turns it into an empty
     * [SearchResult], `getQueueItems` into an empty list. Completing a dropped
     * command with `null` therefore told the screen that the server had answered
     * and had nothing, when in truth it was never asked. Measured on 2026-09-20:
     * with both radios off, a search sat for 27 s and then displayed no results.
     *
     * [MaApiException.CONNECTION_LOST_CODE] is what tells a caller that the command may be sent
     * again after the reconnect (see [sendCommandWithRetry]); [reason] is only for people.
     */
    @VisibleForTesting
    internal fun failAllPending(reason: String) {
        pendingRequests.keys.toList().forEach { id ->
            pendingRequests.remove(id)?.completeExceptionally(
                MaApiException(reason, MaApiException.CONNECTION_LOST_CODE)
            )
        }
        partialResults.clear()
    }

    // Image URL building (proxy_id route, legacy form, host rewrite) now lives in ImageUrlResolver.
    // The WS client only exposes the connection-context it owns: the external server URL and the
    // off-LAN host check, both of which depend on the live serverUrl set during connect.

    /** The user-configured external server URL (not the server's internal base_url). */
    fun externalServerUrl(): String? = serverUrl

    /**
     * MA API schema version from the server hello (`server_id` message), or null before connect.
     * Schema 31 is the MA 2.9 line: the imageproxy `proxy_id` era where the legacy
     * `/imageproxy?path=` route rejects private/LAN and non-http paths with HTTP 400.
     */
    fun serverSchemaVersion(): Int? = serverInfo?.schemaVersion

    /**
     * The release the connected server reports, such as "2.10.7". Needed where a behaviour
     * changed inside one release line without a schema change: every 2.10 release reports
     * schema 65.
     */
    fun serverVersion(): String? = serverInfo?.serverVersion

    /**
     * True when [host] is a private/LAN address that is NOT the host we reach the server through.
     * A "remotely accessible" image on such a host is only reachable on that LAN, so off-LAN
     * (cellular) or via a different remote/VPN endpoint it must be fetched through imageproxy
     * (the server resolves it on the LAN and serves it from whatever host we already reach).
     */
    fun isOffLanImageHost(host: String): Boolean {
        if (!isPrivateHost(host)) return false
        val serverHost = runCatching { java.net.URI(serverUrl).host }.getOrNull()
        return serverHost == null || !host.equals(serverHost, ignoreCase = true)
    }

    /** Expose current OkHttpClient so Coil can use same mTLS config */
    fun getHttpClient(): OkHttpClient = okHttpClient

    /**
     * The client a connection to [url] uses: the client certificate when one is set, and no
     * hostname check for a private or local host, whose certificate may not match the local
     * name. The sign-in screens check a server with it, so the check answers the way the
     * connection would.
     */
    fun httpClientFor(url: String): OkHttpClient {
        val host = try { java.net.URI(url).host } catch (_: Exception) { null }
        return if (host != null && isPrivateHost(host)) {
            okHttpClient.newBuilder()
                .hostnameVerifier { _, _ -> true }
                .build()
        } else {
            okHttpClient
        }
    }

    /** Client with finite timeouts for image/API downloads (inherits mTLS + connection pool) */
    fun getImageClient(): OkHttpClient = okHttpClient.newBuilder()
        .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    private fun isPermanentSslError(t: Throwable): Boolean {
        val cause = t.cause ?: t
        return cause is javax.net.ssl.SSLPeerUnverifiedException ||
            (cause is javax.net.ssl.SSLHandshakeException &&
                cause.message?.contains("not verified", ignoreCase = true) == true)
    }
}

/**
 * Whether [host] is on a private network: a private or loopback IPv4 address, the CGNAT range
 * Tailscale uses, localhost, or a .local, .lan or .ts.net name.
 */
internal fun isPrivateHost(host: String): Boolean {
    if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".ts.net")) return true
    val parts = host.split(".")
    if (parts.size != 4) return false
    val nums = parts.mapNotNull { it.toIntOrNull() }
    if (nums.size != 4) return false
    return when {
        nums[0] == 10 -> true
        nums[0] == 172 && nums[1] in 16..31 -> true
        nums[0] == 192 && nums[1] == 168 -> true
        nums[0] == 127 -> true
        nums[0] == 100 && nums[1] in 64..127 -> true // CGNAT / Tailscale
        else -> false
    }
}

/**
 * Whether the client may send the token or the password to the server that offered [offered].
 * An explicit sign-in may; an automatic reconnect only to the [trusted] server, or to any server
 * while none has been trusted yet (the first connection after an update).
 */
internal fun credentialsAllowedFor(explicitSignIn: Boolean, trusted: String?, offered: String?): Boolean =
    explicitSignIn || trusted == null || offered == null || offered == trusted

/** Whether a sign-in may send its credentials, and whether a refused token may fall back to the password. */
internal class CredentialGates(val credentials: Boolean, val passwordFallback: Boolean)

/**
 * The credential gates for a socket that greeted as [offered]. A connect that names its server
 * ([expected]) decides both by that alone: the return to the previous server must work while
 * the attempt's server is still trusted. Otherwise [credentialsAllowedFor] and
 * [passwordFallbackAllowedFor] decide against the [trusted] server.
 */
internal fun credentialGates(expected: String?, explicitSignIn: Boolean, trusted: String?, offered: String?): CredentialGates {
    if (expected != null) return (offered == expected).let { CredentialGates(it, it) }
    return CredentialGates(credentialsAllowedFor(explicitSignIn, trusted, offered), passwordFallbackAllowedFor(trusted, offered))
}

/**
 * Whether a refused token may fall back to the saved password. The password belongs to the
 * [trusted] server, so even an explicit sign-in to another address does not send it there;
 * with no trusted server yet (the first connection after an update) it may.
 */
internal fun passwordFallbackAllowedFor(trusted: String?, offered: String?): Boolean =
    credentialsAllowedFor(explicitSignIn = false, trusted = trusted, offered = offered)

/** What a signed-in connection used; see [MaWebSocketClient.authenticatedSession]. */
class AuthenticatedSession(val url: String, val token: String, val serverId: String) {
    override fun toString(): String = "AuthenticatedSession(${url.substringAfter("://")}, $serverId)"
}

/** A token [serverId] refused; see [MaWebSocketClient.rejectedTokens]. */
class RejectedToken(val serverId: String?, val token: String) {
    override fun toString(): String = "RejectedToken($serverId)"
}

internal const val DIFFERENT_SERVER_MESSAGE =
    "This address answered as a different Music Assistant server, so the app did not sign in. " +
        "Sign in again in Settings if it is yours."

/**
 * Whether a failed sign-in only lacked an answer (a timeout, or the socket went away) rather
 * than being refused. Only a refusal may clear the saved token.
 */
internal fun isTransientAuthFailure(e: Throwable): Boolean =
    e is MaApiException && e.mayHaveTakenEffect

/** How a connection that no sign-in screen started proves who the user is. */
internal enum class AutomaticSignIn { TOKEN, PASSWORD, NONE }

/**
 * The saved token when there is one, else the saved password. A token the server refused is
 * cleared, and so is a blank one read from storage, so without the password branch every
 * later reconnect stopped at "No token or credentials available" until the user signed in
 * again by hand (issue #80, seen in a car moving between networks). The password goes only
 * where [passwordAllowed] says the token could fall back to it.
 */
internal fun automaticSignIn(token: String?, hasSavedPassword: Boolean, passwordAllowed: Boolean): AutomaticSignIn =
    when {
        !token.isNullOrBlank() -> AutomaticSignIn.TOKEN
        hasSavedPassword && passwordAllowed -> AutomaticSignIn.PASSWORD
        else -> AutomaticSignIn.NONE
    }

class MaApiException(message: String, val code: Int) : Exception(message) {
    /**
     * True when no answer arrived before the deadline.
     *
     * Worth separating from a refusal: a refusal is the server's answer and says the
     * command did not take effect, while a timeout says nothing at all. The command may
     * have run and simply been answered late, so a caller must not assume it can be
     * repeated or worked around item by item.
     */
    val isTimeout: Boolean get() = code == TIMEOUT_CODE

    /**
     * True when the socket went away before an answer arrived, or before the
     * command could be sent at all.
     *
     * Distinct from [isTimeout] in what it licenses the caller to do. A timeout
     * means the command may have run and been answered late, so repeating it is
     * only safe for an idempotent one. A lost connection means the transport is
     * down: whether the server saw the command depends on which side of the send
     * the socket died, so the caller still may not assume it took effect, but it
     * does know that waiting longer will not help and that a reconnect is coming.
     */
    val isConnectionLost: Boolean get() = code == CONNECTION_LOST_CODE

    /**
     * True when the command may have run although the call failed: no answer came in time, or
     * the socket went away. False for a refusal, which says the command did not take effect.
     */
    val mayHaveTakenEffect: Boolean get() = isTimeout || isConnectionLost

    /**
     * True when the same command may well succeed a moment later: no answer came in time, the
     * socket went away, or the server said that something it needs is busy right now. Only a
     * command that is harmless to repeat may be sent again on this, see [mayHaveTakenEffect].
     */
    val isTransient: Boolean get() = mayHaveTakenEffect || code == RESOURCE_TEMPORARILY_UNAVAILABLE_CODE

    /** True when the server refused the command because the account is not an admin (MA 2.9.0+). */
    val isPermissionDenied: Boolean get() = code == INSUFFICIENT_PERMISSIONS_CODE

    /**
     * True when the server refused because the provider that owns the item is not available. The
     * server sends the same code for an instance it has never had, such as one named in a uri
     * from another server.
     */
    val isProviderUnavailable: Boolean get() = code == PROVIDER_UNAVAILABLE_CODE

    /**
     * True when the server refused because it found nothing to play or no such item. A
     * `play_media` whose start item is not in the container gets this answer before the
     * server changes the queue items, but after a replace has already recorded the
     * container as the queue's source.
     */
    val isMediaNotFound: Boolean get() = code == MEDIA_NOT_FOUND_CODE

    companion object {
        /** MA's ProviderUnavailableError error code. */
        const val PROVIDER_UNAVAILABLE_CODE = 1

        /** MA's MediaNotFoundError error code. */
        const val MEDIA_NOT_FOUND_CODE = 2

        /** MA's ResourceTemporarilyUnavailable error code. */
        const val RESOURCE_TEMPORARILY_UNAVAILABLE_CODE = 17

        /** MA's InsufficientPermissions error code. */
        const val INSUFFICIENT_PERMISSIONS_CODE = 22

        /** Marks "no response", as opposed to any error code the server itself returns. */
        const val TIMEOUT_CODE = -2

        /**
         * Marks "the socket was not there".
         *
         * This used to be reported as a successful command whose result was
         * `null`, which every caller then read as "the server answered with
         * nothing": a search showed no results, a queue opened empty. See
         * [MaWebSocketClient.failAllPending].
         */
        const val CONNECTION_LOST_CODE = -3
    }
}

/**
 * Whether a liveness probe reached the server: an answer, or a refusal, which is an answer
 * too. Only a timeout or a lost socket says the connection is gone.
 */
internal fun isAnswerFromServer(error: Throwable?): Boolean = when (error) {
    null -> true
    is MaApiException -> !error.mayHaveTakenEffect
    else -> false
}
