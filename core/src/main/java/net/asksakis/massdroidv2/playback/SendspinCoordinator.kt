package net.asksakis.massdroidv2.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.data.sendspin.SendspinVolumeCoordinator
import net.asksakis.massdroidv2.data.sendspin.SendspinManager
import net.asksakis.massdroidv2.data.sendspin.SendspinNoiseConnector
import net.asksakis.massdroidv2.data.sendspin.SendspinState
import net.asksakis.massdroidv2.data.sendspin.SendspinWire
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.model.SendspinAudioFormat
import net.asksakis.massdroidv2.domain.discover.MixLauncher
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.shortcut.ShortcutAction
import net.asksakis.massdroidv2.domain.shortcut.ShortcutActionDispatcher

class SendspinCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sendspinManager: SendspinManager,
    private val settingsRepository: SettingsRepository,
    private val playerRepository: PlayerRepository,
    private val wsClient: MaWebSocketClient,
    private val volumeCoordinator: SendspinVolumeCoordinator,
    private val noiseConnector: SendspinNoiseConnector,
    private val shortcutDispatcher: ShortcutActionDispatcher,
    // Shared Smart Mix / Genre Radio build+play engine. Only the headless car uses
    // it (the phone/TV drive mixes from DiscoverViewModel); null where unused (TV).
    private val mixLauncher: MixLauncher? = null,
    // Sendspin player name for this device; defaults to "MassDroid" (phone).
    private val clientName: String = "MassDroid",
    // Android Automotive OS build: the device IS the car speaker, so Sendspin is
    // the one and only player. Output is the built-in car audio HAL, NOT BT A2DP,
    // so the BT-gated auto-select / routing used on the phone never fires in the
    // car. In automotive we therefore force Sendspin enabled, auto-select it
    // unconditionally, and route all transport to it regardless of BT state.
    private val isAutomotive: Boolean = false,
    private val onConnectionStateChanged: () -> Unit,
    private val onTargetChanged: (reason: String) -> Unit,
    private val onActive: (reason: String) -> Unit,
    private val onInactive: (reason: String) -> Unit,
    private val onWifiConnected: (reason: String) -> Unit,
    // Optional now-playing surface hooks (used by the TV front-end to drive a
    // MediaSession). Default no-op so the phone wiring is unaffected.
    private val onMetadata: (SendspinMetadata) -> Unit = {},
    private val onPlayingChanged: (playing: Boolean) -> Unit = {},
    // The stream is over for good: stream/end (or a dropped connection) with no new
    // stream/start inside [STREAM_END_GRACE_MS]. A track change is stream/end followed by
    // stream/start within seconds and does not fire this; neither does a pause. Distinct
    // from onInactive, which means Sendspin was disabled or the coordinator destroyed.
    private val onStreamEnded: () -> Unit = {},
    // A protocol stream began (stream/start). Fires on every start, including the one that
    // follows a track change; front-ends use it to know that metadata now belongs to a
    // live stream rather than to one that has ended.
    private val onStreamStarted: () -> Unit = {},
) {
    companion object {
        private const val TAG = "SendspinCoord"
        // Hidden but long-stable AudioManager broadcast: sent only on a volume change
        // (carries stream type + new/old value), unlike a Settings.System observer
        // which also wakes on unrelated changes. String literals because the
        // constants are @hide.
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        /** Longer than the 1 to 3 s stream/end to stream/start gap of a track change. */
        private const val STREAM_END_GRACE_MS = 5_000L
    }

    private var streamEndJob: Job? = null

    var playerId: String? = null
        private set

    var isActive: Boolean = false
        private set

    var controller: SendspinAudioController? = null
        private set

    // The MA server and protocol the running controller planned its start for.
    private var startedFor: SendspinServerKey? = null

    /**
     * What a Sendspin start depends on: the transport and the player id are picked once per
     * start from the MA server and its version, so a reconnect to another server, or to the same
     * server upgraded across 2.10.0 or downgraded below it, needs a new start.
     */
    private data class SendspinServerKey(val serverId: String, val noise: Boolean)

    private fun ConnectionState.Connected.sendspinKey() =
        SendspinServerKey(serverInfo.serverId, SendspinNoiseConnector.supportsNoise(serverInfo.serverVersion))

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkLossWatch: NetworkLossWatch? = null
    private var volumeReceiver: BroadcastReceiver? = null
    private var btAudioCallback: AudioDeviceCallback? = null

    fun start() {
        createController()
        volumeCoordinator.start(scope)
        // Car build: Sendspin is the sole output, so force it on. There is no
        // in-car UI to enable it, and the user setting is irrelevant here.
        // Also lock the engine to DIRECT (solo): a car is never part of a
        // multi-room sync group, so the group-detection heuristic must never be
        // allowed to swap us into the getTimestamp-dependent SYNC engine.
        if (isAutomotive) {
            scope.launch { settingsRepository.setSendspinEnabled(true) }
            sendspinManager.setForceSolo(true)
        }
        observePlayerId()
        observeSendspinPlayerListed()
        observeEnabled()
        observeConnectionState()
        observeStreamLifecycle()
        observeAudioFormatPreference()
        observeConnectionPathLost()
        observeSendspinFormatChoice()
        observeShortcutActions()
        observePhoneVolume()
        registerBtAudioDeviceCallback()
    }

    fun destroy() {
        unregisterBtAudioDeviceCallback()
        unregisterPhoneVolumeObserver()
        unregisterNetworkCallback()
        networkLossWatch?.cancel()
        volumeCoordinator.stop()
        controller?.destroy()
        controller = null
        isActive = false
        onInactive("destroy")
    }

    fun shouldRouteToSendspin(): Boolean =
        if (isAutomotive) {
            // The car device is the speaker; whenever Sendspin is up, every
            // transport command drives it directly (the proven BT-routed path),
            // independent of which player is "selected" or any BT state.
            isActive && playerId != null
        } else {
            isBtA2dpActive() && isActive && playerId != null &&
                playerRepository.selectedPlayer.value?.playerId != playerId
        }

    fun shouldBlockProximitySelectionForBt(): Boolean =
        isBtA2dpActive() && isActive && playerId != null

    private fun createController() {
        controller = SendspinAudioController(
            context = context,
            sendspinManager = sendspinManager,
            settingsRepository = settingsRepository,
            playerRepository = playerRepository,
            wsClient = wsClient,
            volumeCoordinator = volumeCoordinator,
            noiseConnector = noiseConnector,
            // Car build registers as a distinct MA player name so it is obvious which
            // entry is the head unit (the phone/TV also register as "MassDroid").
            clientName = if (isAutomotive) "$clientName AAOS" else clientName,
            isAutomotive = isAutomotive,
            onMetadataChanged = { onMetadata(it) },
            onStateChanged = { _, _, playing ->
                onConnectionStateChanged()
                onPlayingChanged(playing)
            }
        )
    }

    private fun observePlayerId() {
        scope.launch {
            settingsRepository.sendspinClientId.collect { id ->
                val changed = playerId != id
                playerId = id
                if (changed && id != null) {
                    onTargetChanged("sendspin_id_loaded")
                    autoSelectSendspinForBt("sendspin_id_loaded")
                }
            }
        }
    }

    // The selection triggers (id loaded, WebSocket connected, BT callback) can all fire before
    // the Sendspin player is registered on the server, which takes seconds over Noise and longer
    // on a slow network. The repository then drops the selection because the server does not
    // list the player yet, and nothing selected it again when it appeared, so the car had no
    // player and browse playback found no queue (#37). Selecting once the player is listed
    // closes that gap. The car always takes it, because it is the car's only player; the phone
    // and the TV take it only on BT A2DP with nothing selected, so a user's choice is kept.
    private fun observeSendspinPlayerListed() {
        scope.launch {
            combine(settingsRepository.sendspinClientId, playerRepository.players) { id, players ->
                id?.takeIf { players.any { it.playerId == id } }
            }
                .distinctUntilChanged()
                .collect { listed ->
                    listed ?: return@collect
                    val selected = playerRepository.selectedPlayer.value?.playerId
                    if (selected == listed) return@collect
                    if (!isAutomotive && (selected != null || !isBtA2dpActive())) return@collect
                    Log.d(TAG, "Sendspin player listed, selecting it (was $selected)")
                    playerRepository.selectPlayer(listed)
                }
        }
    }

    private fun observeEnabled() {
        scope.launch {
            settingsRepository.sendspinEnabled.collect { enabled ->
                Log.d(TAG, "Sendspin enabled: $enabled")
                if (enabled) {
                    startIfConnected("sendspin_active")
                } else if (isActive) {
                    isActive = false
                    controller?.stop()
                    onInactive("sendspin_disabled")
                }
            }
        }
    }

    private fun observeStreamLifecycle() {
        scope.launch {
            // Starts come from the generation counter, which moves on every stream/start
            // (a continuation start does not flip streamActive). The first value seen is
            // the current one, not an event.
            var handledGeneration = sendspinManager.streamGeneration.value
            sendspinManager.streamGeneration.collect { generation ->
                if (generation == handledGeneration) return@collect
                handledGeneration = generation
                streamEndJob?.cancel()
                streamEndJob = null
                if (isActive) onStreamStarted()
            }
        }
        scope.launch {
            sendspinManager.streamActive.collect { active ->
                streamEndJob?.cancel()
                streamEndJob = null
                if (active || !isActive) return@collect
                streamEndJob = launch {
                    delay(STREAM_END_GRACE_MS)
                    if (!sendspinManager.streamActive.value) onStreamEnded()
                }
            }
        }
    }

    private fun observeConnectionState() {
        scope.launch {
            wsClient.connectionState.collect { state ->
                onConnectionStateChanged()
                if (state is ConnectionState.Connected && settingsRepository.sendspinEnabled.first()) {
                    stopIfServerChanged(state)
                    startIfConnected("ws_connected")
                }
            }
        }
    }

    /** Stops a controller whose start was planned for another MA server or protocol. */
    private fun stopIfServerChanged(state: ConnectionState.Connected) {
        val key = state.sendspinKey()
        if (!isActive || startedFor == null || startedFor == key) return
        Log.i(TAG, "MA server changed ($startedFor -> $key), restarting Sendspin")
        isActive = false
        controller?.stop()
        onInactive("ma_server_changed")
    }

    private fun startIfConnected(reason: String) {
        if (isActive) return
        val connected = wsClient.connectionState.value as? ConnectionState.Connected ?: return
        isActive = true
        startedFor = connected.sendspinKey()
        controller?.start()
        onActive(reason)
        autoSelectSendspinForBt(reason)
    }

    /**
     * The network path to MA is gone, so the Sendspin socket on the same path is dead too,
     * though it has noticed nothing. A refresh closes it without a goodbye and reconnects,
     * which is the drop path a lost socket takes: the stream is held for the audio still
     * buffered, a pause made meanwhile is owed to the server, and the rejoin splices. On a
     * slow network that did not answer the probe in time it costs one rejoin.
     */
    private fun observeConnectionPathLost() {
        scope.launch {
            wsClient.connectionPathLost.collect {
                if (!isActive) return@collect
                Log.d(TAG, "Path to MA lost: restarting the Sendspin connection")
                sendspinManager.refresh()
            }
        }
    }

    private fun observeAudioFormatPreference() {
        val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
        val wifiState = MutableStateFlow(isOnWifi(connectivityManager))
        // Seed the transport before the first Sendspin hello, which orders its
        // formats by it; the callback below only reports later changes in time.
        sendspinManager.setCellularHint(!wifiState.value)
        // Tracks the initial transport — the first onCapabilitiesChanged is the
        // baseline (already-active network at registration), not a transition,
        // so we skip handover handling for it. Subsequent toggles trigger the
        // WS + connection-pool reset path.
        var lastWifiSeen: Boolean? = null
        // The default network itself, so a switch between two networks of the same kind (one
        // Wi-Fi to another, a car hotspot to the home Wi-Fi) is a handover too.
        var lastNetwork: Network? = null
        var lastWasVpn = false
        val lossWatch = NetworkLossWatch(
            scope = scope,
            hasDefaultNetwork = { connectivityManager.activeNetwork != null },
            onLossConfirmed = {
                Log.d(TAG, "Network lost and nothing replaced it in ${NetworkLossWatch.GRACE_MS}ms")
                wsClient.checkPathAfterNetworkLoss()
            },
        )
        networkLossWatch = lossWatch

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = lossWatch.cancel()

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                lossWatch.cancel()
                // Treat wired Ethernet as a local high-bandwidth network too (Shield/TV).
                val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                if (wifi != wifiState.value) {
                    Log.d(TAG, "Network changed: ${if (wifi) "WiFi" else "Mobile"}")
                    if (wifi) onWifiConnected("wifi-connected")
                }
                // On a handover, evict the OkHttp connection pool, so Coil and new requests
                // do not reuse idle connections bound to the old network (visible as missing
                // album art after the switch). The open MA WebSocket is then asked to answer
                // within a few seconds and is closed only if it does not, which also restarts
                // Sendspin; one that survived the switch keeps playing.
                // A new default network of the same kind is a handover too. A VPN coming up
                // or going down also changes the default network while the path underneath
                // stays alive, so it is left out.
                val transportFlipped = lastWifiSeen != null && lastWifiSeen != wifi
                val networkSwitched = lastNetwork != null && network != lastNetwork && !vpn && !lastWasVpn
                if (transportFlipped || networkSwitched) {
                    Log.d(
                        TAG,
                        "Network handover (wifi=$lastWifiSeen → $wifi, switched=$networkSwitched), evicting the connection pool"
                    )
                    wsClient.handleTransportChange()
                }
                lastNetwork = network
                lastWasVpn = vpn
                lastWifiSeen = wifi
                wifiState.value = wifi
                sendspinManager.setCellularHint(!wifi)
            }

            override fun onLost(network: Network) {
                val wifi = isOnWifi(connectivityManager)
                Log.d(TAG, "Network lost, fallback: ${if (wifi) "WiFi" else "Mobile/None"}")
                wifiState.value = wifi
                lossWatch.onLost()
            }
        }
        networkCallback = callback
        connectivityManager.registerDefaultNetworkCallback(callback)
    }

    /**
     * Writes the listener's format choice from this app (Settings, the car and TV
     * screens) to this player's server config, and moves a legacy "Smart" over to
     * "automatic" once. Only a change made here is written: a format picked on the
     * server, in MA's own UI, is never overwritten on reconnect. With "automatic" the
     * server takes the first format of our hello, ordered by the wanted codec
     * (`preferredSendspinCodec`: FLAC in a group or on Wi-Fi, Opus solo on mobile
     * data). When that changes on a live connection (a network switch the socket
     * survives, as over a VPN, or a group join or leave), the change is requested
     * with `stream/request-format`, and only while the server is on "automatic".
     * On the rc1 wire the manager sends the wanted codec as the `format` of
     * every `client/state` instead, and the server applies an explicit format first.
     */
    private fun observeSendspinFormatChoice() {
        scope.launch {
            wsClient.connectionState.first { it is ConnectionState.Connected }
            if (settingsRepository.sendspinAudioFormat.first() == SendspinAudioFormat.LEGACY_SMART) {
                if (writeSendspinFormat(SendspinAudioFormat.AUTOMATIC, reason = "legacy Smart")) {
                    settingsRepository.setSendspinAudioFormat(SendspinAudioFormat.AUTOMATIC.name)
                }
            }
        }
        scope.launch {
            settingsRepository.sendspinAudioFormat
                .distinctUntilChanged()
                .drop(1)
                .collect { stored ->
                    if (wsClient.connectionState.value !is ConnectionState.Connected) return@collect
                    val format = SendspinAudioFormat.fromStored(stored)
                    if (writeSendspinFormat(format, reason = "choice") && format == SendspinAudioFormat.AUTOMATIC) {
                        // The server now takes the codec from our last hello, which
                        // may predate a network or group change since.
                        requestPreferredCodecIfAutomatic(reason = "automatic chosen")
                    }
                }
        }
        scope.launch {
            // Also on each Sendspin state change: a change that lands between the hello
            // and SYNCING would otherwise wait for the next network or group change.
            combine(sendspinManager.preferredCodec, sendspinManager.connectionState) { codec, _ -> codec }
                .collect { requestPreferredCodecIfAutomatic(reason = "network or group") }
        }
    }

    private suspend fun requestPreferredCodecIfAutomatic(reason: String) {
        // On the rc1 wire the wanted codec travels as the `format` of every client/state, and the
        // server applies an explicit MA format first by itself, so there is nothing to request
        // and no config to read (owner decision, 2026-10-24).
        if (sendspinManager.wire == SendspinWire.RC1) return
        val wanted = sendspinManager.preferredCodec.value
        val announced = sendspinManager.announcedCodec ?: return // no hello yet: it will carry it
        if (wanted == announced) return
        if (wsClient.connectionState.value !is ConnectionState.Connected) return
        // Only past the hello: before it the hello carries the order, and on a closed
        // socket the request would go nowhere while being recorded as sent.
        val sendspinState = sendspinManager.connectionState.value
        if (sendspinState != SendspinState.SYNCING && sendspinState != SendspinState.STREAMING) return
        val playerId = settingsRepository.sendspinClientId.first() ?: return
        val serverFormat = try {
            playerRepository.getPlayerConfig(playerId)?.sendspinFormat
        } catch (e: Exception) {
            Log.w(TAG, "Sendspin format read failed ($reason): ${e.message}")
            return
        }
        if (serverFormat != SendspinAudioFormat.SERVER_AUTOMATIC) return // an explicit choice wins
        Log.d(TAG, "Automatic: requesting $wanted ($reason, was $announced)")
        sendspinManager.requestFormat(wanted)
    }

    /** Returns whether the server now holds [format]. */
    private suspend fun writeSendspinFormat(format: SendspinAudioFormat, reason: String): Boolean {
        val playerId = settingsRepository.sendspinClientId.first() ?: return false
        return try {
            val config = playerRepository.getPlayerConfig(playerId) ?: return false
            val key = config.sendspinFormatKey ?: return false
            if (config.sendspinFormat == format.serverValue) return true
            playerRepository.savePlayerConfig(playerId, mapOf(key to format.serverValue))
            Log.d(TAG, "Sendspin format ${format.serverValue} ($reason, was=${config.sendspinFormat})")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Sendspin format write failed ($reason): ${e.message}")
            false
        }
    }

    private fun observeShortcutActions() {
        scope.launch {
            shortcutDispatcher.pendingAction
                .filterNotNull()
                .collect { action ->
                    when (action) {
                        is ShortcutAction.PlayNow -> {
                            shortcutDispatcher.consume()
                            Log.d(TAG, "PlayNow shortcut: sendspinActive=$isActive")
                            val sendspinOn = settingsRepository.sendspinEnabled.first()
                            if (!sendspinOn) {
                                settingsRepository.setSendspinEnabled(true)
                            } else {
                                startIfConnected("shortcut_play_now")
                            }
                            val targetId = playerId ?: settingsRepository.sendspinClientId.first()
                            if (targetId != null) {
                                controller?.handlePlay()
                            }
                        }
                        // Smart Mix / Genre Radio: on the phone the app shortcuts reach the
                        // DiscoverViewModel, and Android Auto starts its mixes through the
                        // MixLauncher directly. In the headless car there is no Discover UI, so
                        // the coordinator starts them on the car's Sendspin player.
                        is ShortcutAction.SmartMix -> if (isAutomotive) {
                            shortcutDispatcher.consume()
                            buildCarMix(action)
                        }
                        is ShortcutAction.GenreRadio -> if (isAutomotive) {
                            shortcutDispatcher.consume()
                            buildCarMix(action)
                        }
                    }
                }
        }
    }

    // Headless (car) Smart Mix / Genre Radio: resolve the Sendspin player id and hand the mix
    // to the shared launcher, which builds it and replaces the queue (MA then plays it on the
    // car). Launched off the collector so turning Sendspin on does not stall later shortcut
    // events; the launcher runs one mix at a time.
    private fun buildCarMix(action: ShortcutAction) {
        val launcher = mixLauncher ?: return
        scope.launch {
            val sendspinOn = settingsRepository.sendspinEnabled.first()
            if (!sendspinOn) settingsRepository.setSendspinEnabled(true)
            val queueId = playerId ?: settingsRepository.sendspinClientId.first() ?: return@launch
            when (action) {
                is ShortcutAction.SmartMix -> launcher.startSmartMix(queueId)
                is ShortcutAction.GenreRadio -> launcher.startGenreRadio(queueId, action.genre)
                else -> Unit
            }
            Log.d(TAG, "Car mix shortcut $action started on $queueId")
        }
    }

    private fun observePhoneVolume() {
        // Listen for the dedicated volume-changed broadcast instead of a
        // Settings.System ContentObserver. The observer watched the WHOLE URI and so
        // also woke on unrelated changes (notably screen-on), which could be misread
        // as a user volume change and bounced to MA (the "jumped to 100% on
        // screen-on" bug). This broadcast fires ONLY on a real volume change and
        // carries the stream type, so we react solely to STREAM_MUSIC.
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (!isActive) return
                val stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
                if (stream != AudioManager.STREAM_MUSIC) return
                // The coordinator reads the STREAM_MUSIC index itself and decides
                // (index-based dedup) whether this is a real user change or its own
                // mirror write.
                volumeCoordinator.onPhoneStreamVolumeChanged()
            }
        }
        volumeReceiver = receiver
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(VOLUME_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun registerBtAudioDeviceCallback() {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        btAudioCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                val btAdded = addedDevices.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
                if (btAdded) {
                    val deviceName = addedDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    }?.productName
                    autoSelectSendspinForBt("bt_device_added", deviceName)
                    // Start playback on connect (gated on no active call/meeting,
                    // inside the controller). Only when Sendspin is the active path.
                    if (isActive) controller?.autoPlayOnBtConnect()
                }
            }
        }
        audioManager.registerAudioDeviceCallback(btAudioCallback, null)
        autoSelectSendspinForBt("bt_callback_registered")
    }

    private fun autoSelectSendspinForBt(reason: String, deviceName: CharSequence? = null) {
        scope.launch {
            // Phone/TV: only hijack selection when audio is actually going out
            // over BT A2DP. Car: Sendspin is the only player, so always select it
            // (the car's audio HAL is not a BT A2DP device).
            if (!isAutomotive && !isBtA2dpActive()) return@launch
            val target = playerId ?: settingsRepository.sendspinClientId.first() ?: return@launch
            val currentSelected = playerRepository.selectedPlayer.value?.playerId
            if (currentSelected == target) return@launch
            Log.d(
                TAG,
                "BT A2DP active${deviceName?.let { " ($it)" } ?: ""}, auto-selecting Sendspin player ($reason)"
            )
            playerRepository.selectPlayer(target)
        }
    }

    private fun unregisterBtAudioDeviceCallback() {
        val callback = btAudioCallback ?: return
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.unregisterAudioDeviceCallback(callback)
        btAudioCallback = null
    }

    private fun unregisterPhoneVolumeObserver() {
        volumeReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        volumeReceiver = null
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        try {
            context.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        networkCallback = null
    }

    // "Local high-bandwidth" network: Wi-Fi OR wired Ethernet (Android TV /
    // Shield is frequently on Ethernet). Both pick the lossless FLAC path and
    // skip the cellular recovery buffers; only true mobile data falls back to
    // Opus. Named isOnWifi for historical continuity.
    private fun isOnWifi(connectivityManager: ConnectivityManager): Boolean {
        val caps = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun isBtA2dpActive(): Boolean {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
    }
}
