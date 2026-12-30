package net.asksakis.massdroidv2.data.repository

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.EventType
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What feeds a dynamic queue. [name] is the source's title, null when the server did not
 * name one.
 */
data class DynamicQueueSource(val name: String?)

/**
 * The part of a queue that [QueueTogglesCache] reads. An update arrives for every queue on every
 * change of any of them, and a full queue carries its current and next item with all metadata.
 */
@Serializable
internal data class QueueToggles(
    @SerialName("queue_id") val queueId: String,
    /** The key from before MA 2.10, which later versions still send next to `autoplay_enabled`. */
    @SerialName("dont_stop_the_music_enabled") val autoplayEnabled: Boolean = false,
    /** Null before MA 2.10, which does not send it: unknown, not off. */
    @SerialName("crossfade_enabled") val crossfadeEnabled: Boolean? = null,
    @SerialName("is_dynamic") val isDynamic: Boolean = false,
    val sources: List<Source> = emptyList(),
) {
    @Serializable
    data class Source(val name: String = "", @SerialName("media_type") val mediaType: String = "")

    // Only a playlist or a radio can feed a queue on demand, and the server does not mark
    // which of the sources does (`is_dynamic` is absent on them). An album or a plain
    // playlist added to a dynamic queue becomes a source too, so the feed is named only
    // while it is the one playlist or radio among them.
    fun dynamicSource(): DynamicQueueSource? {
        if (!isDynamic) return null
        val feed = sources.filter { it.mediaType == "playlist" || it.mediaType == "radio" }.singleOrNull()
        return DynamicQueueSource(feed?.name?.takeIf { it.isNotBlank() })
    }
}

/**
 * Tracks the on/off toggles of every queue, not just the currently selected player's.
 * PlayerRepository only owns the selected player's full QueueState, so settings dialogs
 * for other players would read a stale flag without this cache.
 *
 * Autoplay and crossfade are both queue properties rather than configuration, both arrive
 * on the same QUEUE_UPDATED event, and both are seeded from the same `player_queues/all`,
 * so one cache serves them instead of two doing the same work.
 */
@Singleton
class QueueTogglesCache @Inject constructor(
    wsClient: MaWebSocketClient,
    private val json: Json
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _autoplay = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val autoplayStates: StateFlow<Map<String, Boolean>> = _autoplay.asStateFlow()

    /**
     * Whether crossfade is on, per queue. Empty on a server before MA 2.10, which does not
     * send the field, and the caller then shows its older player-config control instead.
     */
    private val _crossfade = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val crossfadeStates: StateFlow<Map<String, Boolean>> = _crossfade.asStateFlow()

    /**
     * The dynamic queues and what feeds them; a queue that is not dynamic has no entry.
     * The server refills such a queue from its source whether Autoplay is on or not, so
     * the Autoplay switch has nothing to do there.
     */
    private val _dynamicSources = MutableStateFlow<Map<String, DynamicQueueSource>>(emptyMap())
    val dynamicSources: StateFlow<Map<String, DynamicQueueSource>> = _dynamicSources.asStateFlow()

    init {
        scope.launch {
            wsClient.events.collect { event ->
                if (event.event != EventType.QUEUE_UPDATED) return@collect
                val queue = event.data?.let {
                    runCatching { json.decodeFromJsonElement<QueueToggles>(it) }.getOrNull()
                } ?: return@collect
                _autoplay.update { it + (queue.queueId to queue.autoplayEnabled) }
                _dynamicSources.update { sources ->
                    queue.dynamicSource()?.let { sources + (queue.queueId to it) } ?: (sources - queue.queueId)
                }
                // Recorded only when the server actually said: the field is absent before
                // MA 2.10, and a default of false would make the map claim "crossfade is
                // off" for every queue on every older server.
                queue.crossfadeEnabled?.let { on ->
                    _crossfade.update { it + (queue.queueId to on) }
                }
            }
        }
        scope.launch {
            wsClient.connectionState.collect { state ->
                when (state) {
                    is ConnectionState.Connected -> refreshAll(wsClient)
                    is ConnectionState.Disconnected -> {
                        _autoplay.value = emptyMap()
                        _crossfade.value = emptyMap()
                        _dynamicSources.value = emptyMap()
                    }
                    else -> {}
                }
            }
        }
    }

    /** Optimistic update so the UI reflects a toggle immediately, before the server echo. */
    fun setOptimistic(queueId: String, enabled: Boolean) {
        _autoplay.update { it + (queueId to enabled) }
    }

    /** Optimistic update of the crossfade toggle, for the same reason. */
    fun setCrossfadeOptimistic(queueId: String, enabled: Boolean) {
        _crossfade.update { it + (queueId to enabled) }
    }

    private suspend fun refreshAll(wsClient: MaWebSocketClient) {
        try {
            val result: JsonElement = wsClient.sendCommand("player_queues/all") ?: return
            val queues = runCatching {
                json.decodeFromJsonElement<List<QueueToggles>>(result)
            }.getOrNull() ?: return
            _autoplay.value = queues.associate { it.queueId to it.autoplayEnabled }
            _crossfade.value = queues.mapNotNull { q -> q.crossfadeEnabled?.let { q.queueId to it } }.toMap()
            _dynamicSources.value = queues.mapNotNull { q -> q.dynamicSource()?.let { q.queueId to it } }.toMap()
            Log.d(TAG, "Seeded queue toggles from ${queues.size} queues")
        } catch (e: Exception) {
            Log.w(TAG, "refreshAll failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "QueueTogglesCache"
    }
}
