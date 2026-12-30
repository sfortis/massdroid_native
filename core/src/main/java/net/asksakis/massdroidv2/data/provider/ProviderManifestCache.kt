package net.asksakis.massdroidv2.data.provider

import net.asksakis.massdroidv2.data.websocket.ServerInfo
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.caverock.androidsvg.SVG
import kotlinx.serialization.json.Json
import net.asksakis.massdroidv2.data.websocket.EventType
import net.asksakis.massdroidv2.data.websocket.MaCommands
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.data.websocket.ProviderInstance
import net.asksakis.massdroidv2.data.websocket.ProviderManifest
import net.asksakis.massdroidv2.data.websocket.sendCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

data class MusicProvider(
    val instanceId: String,
    val domain: String,
    val name: String,
    val features: Set<String> = emptySet()
)

@Singleton
class ProviderManifestCache @Inject constructor() {

    private val manifests = ConcurrentHashMap<String, ProviderManifest>()

    /** The server the manifests came from, as its id and version. They only change with it. */
    @Volatile private var manifestsOf: Pair<String, String>? = null

    data class IconKey(val domain: String, val dark: Boolean)

    /** The icons rendered so far, read through [iconOf]. */
    private val _icons = MutableStateFlow<Map<IconKey, ImageBitmap>>(emptyMap())
    val icons: StateFlow<Map<IconKey, ImageBitmap>> = _icons.asStateFlow()
    private val requestedIcons = ConcurrentHashMap.newKeySet<IconKey>()
    private val iconScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _musicProviders = MutableStateFlow<List<MusicProvider>>(emptyList())
    val musicProviders: List<MusicProvider> get() = _musicProviders.value
    val musicProvidersFlow: StateFlow<List<MusicProvider>> = _musicProviders.asStateFlow()

    /**
     * The domains of every provider instance the server has loaded, plugins included. A
     * plugin's API commands exist only while it is loaded, so this is how a feature that
     * needs one (smart_playlist) knows whether to show itself, without sending a probe.
     */
    private val _loadedDomains = MutableStateFlow<Set<String>>(emptySet())
    val loadedDomains: StateFlow<Set<String>> = _loadedDomains.asStateFlow()

    // The first loaded instance of each domain, for the commands that take an instance id.
    @Volatile private var instanceIds: Map<String, String> = emptyMap()

    // Each read of the instance list is numbered when it starts.
    private val instanceReadsStartedCount = AtomicInteger(0)
    private val _instancesRead = MutableStateFlow(0)

    /**
     * The number of the latest read of the instance list that has completed, numbered in the
     * order the reads started. A caller waits for a value above [instanceReadsStarted], taken
     * at the right moment, to see a read that started after that moment.
     */
    val instancesRead: StateFlow<Int> = _instancesRead.asStateFlow()

    /** The number of reads of the instance list started so far. */
    val instanceReadsStarted: Int get() = instanceReadsStartedCount.get()

    /** The instance id of the loaded provider of [domain], or null when none is loaded. */
    fun instanceIdOf(domain: String): String? = instanceIds[domain]

    /**
     * Reads the providers of the connected [server]. The manifests are read only when they can
     * differ from the ones held: another server, another version, or a loaded provider without one.
     */
    suspend fun refresh(wsClient: MaWebSocketClient, json: Json, server: ServerInfo) {
        val source = server.serverId to server.serverVersion
        val upToDate = manifestsOf == source
        if (!upToDate) fetchManifests(wsClient, json, source)
        refreshInstances(wsClient, json)
        if (upToDate && _loadedDomains.value.any { !manifests.containsKey(it) }) {
            fetchManifests(wsClient, json, source)
            requestConfiguredIcons()
        }
    }

    private suspend fun fetchManifests(wsClient: MaWebSocketClient, json: Json, source: Pair<String, String>) {
        try {
            val result = wsClient.sendCommand(MaCommands.Providers.MANIFESTS) ?: return
            val list = json.decodeFromJsonElement(
                kotlinx.serialization.builtins.ListSerializer(ProviderManifest.serializer()),
                result
            )
            manifests.clear()
            list.associateByTo(manifests) { it.domain }
            _icons.value = emptyMap()
            requestedIcons.clear()
            manifestsOf = source
            Log.d(TAG, "Loaded ${manifests.size} provider manifests")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch provider manifests: ${e.message}")
        }
    }

    /**
     * Reads the provider list again whenever the server loads or unloads a provider, until
     * cancelled, so [loadedDomains] follows a plugin turned on or off without a reconnect.
     *
     * The list is fetched again rather than read from the event: MA 2.10.9 sends the event
     * with every provider, without the music provider filter of a non-admin user, which the
     * `providers` command applies. A server start sends a burst of these events, so a fetch
     * runs [PROVIDER_CHANGE_SETTLE_MS] after the last of them.
     */
    suspend fun followProviderChanges(wsClient: MaWebSocketClient, json: Json) {
        wsClient.events
            .filter { it.event == EventType.PROVIDERS_UPDATED }
            .collectLatest {
                delay(PROVIDER_CHANGE_SETTLE_MS)
                refreshInstances(wsClient, json)
            }
    }

    private suspend fun refreshInstances(wsClient: MaWebSocketClient, json: Json) {
        val readNumber = instanceReadsStartedCount.incrementAndGet()
        try {
            val result = wsClient.sendCommand(MaCommands.Providers.LIST) ?: return
            val instances = json.decodeFromJsonElement(
                kotlinx.serialization.builtins.ListSerializer(ProviderInstance.serializer()),
                result
            )
            instanceIds = instances.groupBy { it.domain }.mapValues { (_, list) -> list.first().instanceId }
            _loadedDomains.value = instances.mapTo(HashSet()) { it.domain }
            _instancesRead.update { maxOf(it, readNumber) }
            val refreshedMusicProviders = instances
                .filter { it.type == "music" && it.domain != "builtin" }
                .map { MusicProvider(it.instanceId, it.domain, it.name, it.supportedFeatures.toSet()) }

            if (refreshedMusicProviders.isEmpty() && _musicProviders.value.isNotEmpty()) {
                Log.w(
                    TAG,
                    "Provider list refresh returned no music providers; keeping cached set: " +
                        _musicProviders.value.map { it.name }
                )
                return
            }

            _musicProviders.value = refreshedMusicProviders
            requestConfiguredIcons()
            Log.d(TAG, "Music providers: ${musicProviders.map { it.name }}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch provider instances: ${e.message}")
        }
    }

    /**
     * The providers that can fill a library tab, by the feature the server says they have.
     *
     * The audiobook and podcast tabs were missing here, so their provider filter was always
     * empty and could not be used at all: a listener with more than one audiobook source had
     * no way to narrow the tab to one of them. The server reports `library_audiobooks` and
     * `library_podcasts` exactly as it reports the others.
     */
    fun musicProvidersForTab(tab: Int): List<MusicProvider> {
        val requiredFeature = when (tab) {
            0 -> "library_artists"
            1 -> "library_albums"
            2 -> "library_tracks"
            3 -> "library_playlists"
            4 -> "library_radios"
            5 -> "library_audiobooks"
            6 -> "library_podcasts"
            else -> return emptyList()
        }
        return musicProviders.filter { requiredFeature in it.features }
    }

    /** The icon of [domain] in [icons], or null while there is none; see [requestIcons]. */
    fun iconOf(domain: String, dark: Boolean, icons: Map<IconKey, ImageBitmap>): ImageBitmap? =
        manifestOf(domain)?.let { icons[IconKey(it.domain, dark)] }

    /** Renders the icons of [domains] that were not rendered yet, off the calling thread. */
    fun requestIcons(domains: Collection<String>, dark: Boolean) {
        val wanted = domains.mapNotNull(::manifestOf).filter { requestedIcons.add(IconKey(it.domain, dark)) }
        if (wanted.isEmpty()) return
        iconScope.launch {
            val rendered = wanted.mapNotNull { manifest ->
                renderIcon(manifest, dark)?.let { IconKey(manifest.domain, dark) to it }
            }
            if (rendered.isNotEmpty()) _icons.update { it + rendered }
        }
    }

    /** The user's own providers, whose icons nearly every screen shows. A server knows over a hundred. */
    private fun requestConfiguredIcons() {
        val domains = musicProviders.map { it.domain }
        requestIcons(domains, dark = false)
        requestIcons(domains, dark = true)
    }

    fun getName(domain: String): String? =
        manifestOf(domain)?.name

    fun getFallbackIconName(domain: String): String? =
        manifestOf(domain)?.icon

    /** The manifest of [domain], which may be an instance id such as "deezer--x7Yz". */
    private fun manifestOf(domain: String): ProviderManifest? =
        manifests[domain] ?: manifests[domain.substringBefore("--")]

    private fun renderIcon(manifest: ProviderManifest, dark: Boolean): ImageBitmap? {
        val svgString = (if (dark) manifest.iconSvgDark ?: manifest.iconSvg else manifest.iconSvg)
            ?: return null
        return try {
            val svg = SVG.getFromString(svgString)
            svg.documentWidth = ICON_SIZE.toFloat()
            svg.documentHeight = ICON_SIZE.toFloat()
            val bitmap = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            svg.renderToCanvas(canvas)
            bitmap.asImageBitmap()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to render SVG for ${manifest.domain}: ${e.message}")
            null
        }
    }

    companion object {
        private const val TAG = "ProviderCache"
        private const val ICON_SIZE = 48
        private const val PROVIDER_CHANGE_SETTLE_MS = 1_000L
    }
}
