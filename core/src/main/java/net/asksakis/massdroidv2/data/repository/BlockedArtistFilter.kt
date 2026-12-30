package net.asksakis.massdroidv2.data.repository

import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.data.repository.queue.QueueItemsCoordinator
import net.asksakis.massdroidv2.data.websocket.DeleteQueueItemArgs
import net.asksakis.massdroidv2.data.websocket.MaCommands
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.data.websocket.sendCommand
import net.asksakis.massdroidv2.domain.model.QueueState
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.LIBRARY_URI_PREFIX
import net.asksakis.massdroidv2.domain.recommendation.MediaIdentity
import net.asksakis.massdroidv2.domain.recommendation.suppressedArtistUris
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository

private const val TAG = "PlayerRepo"
private const val AUTO_SKIP_COOLDOWN_MS = 2_500L
private const val QUEUE_CLEANUP_COOLDOWN_MS = 2_000L

/**
 * Keeps the blocked artists out of what plays, and on a queue the app generated the artists that
 * Smart Listening suppressed as well. It skips a track of theirs that starts, and removes theirs
 * from the rest of the active queue.
 */
internal class BlockedArtistFilter(
    private val scope: CoroutineScope,
    private val wsClient: MaWebSocketClient,
    private val settingsRepository: SettingsRepository,
    private val smartListeningRepository: SmartListeningRepository,
    private val queueItemsCoordinator: QueueItemsCoordinator,
    private val generatedQueues: GeneratedQueues,
    private val libraryArtists: LibraryArtistUris,
    private val queueState: StateFlow<QueueState?>,
    private val smartListeningEnabled: () -> Boolean,
    private val selectedPlayerId: () -> String?,
    /** The queue the selected player plays: its group's while it is in one. */
    private val activeQueueId: () -> String?,
    private val currentTrack: (queueId: String) -> Track?,
    private val skipToNext: suspend (queueId: String) -> Unit,
) {
    @Volatile
    private var blockedUris: Set<String> = emptySet()

    @Volatile
    private var suppressedUris: Set<String> = emptySet()
    private val lastAutoSkip = ConcurrentHashMap<String, Pair<String, Long>>()
    private var cleanupJob: Job? = null
    private val pacer = BlockedCleanupPacer(
        scope = scope,
        cooldownMs = QUEUE_CLEANUP_COOLDOWN_MS,
        now = System::currentTimeMillis,
        run = ::startCleanup
    )

    /** Takes the blocked artists from the settings, before anything asks about them. */
    fun setBlocked(artistUris: Set<String>) {
        blockedUris = artistUris
    }

    fun any(): Boolean = blockedUris.isNotEmpty()

    fun isUriBlocked(artistUri: String): Boolean = artistUri in blockedUris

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
    fun isBlocked(artistName: String, artistUri: String): Boolean {
        if (artistUri in blockedUris) return true
        if (artistUri.startsWith(LIBRARY_URI_PREFIX)) return false
        return libraryArtists.resolve(artistName, artistUri) in blockedUris
    }

    /** Whether [track] is filtered out of a queue. */
    fun filters(queueId: String, track: Track): Boolean {
        val filtered = filteredArtists(queueId)
        if (filtered.isEmpty()) return false
        return artistFilterKeys(track).any { it in filtered }
    }

    fun skipIfFiltered(
        queueId: String,
        track: Track?,
        artistUris: List<String>,
        trigger: String
    ) {
        // Accept the selected player id OR its active (group) queue id: for a
        // synced member the caller passes the group queue, and `next` is sent to
        // that queue/group player, which advances the shared playback.
        if (queueId != selectedPlayerId() && queueId != activeQueueId()) return
        val currentTrack = track ?: return
        if (currentTrack.uri.isBlank()) return
        val filteredArtists = filteredArtists(queueId)
        if (filteredArtists.isEmpty()) return

        val distinctUris = artistUris
            .mapNotNull { MediaIdentity.canonicalArtistKey(uri = it) }
            .distinct()
        if (distinctUris.none { it in filteredArtists }) return

        val now = System.currentTimeMillis()
        val last = lastAutoSkip[queueId]
        if (last != null && last.first == currentTrack.uri && now - last.second < AUTO_SKIP_COOLDOWN_MS) {
            return
        }
        lastAutoSkip[queueId] = currentTrack.uri to now

        scope.launch {
            try {
                skipToNext(queueId)
                Log.d(TAG, "Auto-skipped blocked track (${currentTrack.uri}) via $trigger")
            } catch (e: Exception) {
                Log.w(TAG, "Auto-skip blocked track failed: ${e.message}")
            }
        }
    }

    /** Removes the tracks of filtered artists from the rest of the active queue. */
    fun requestCleanup(requestedId: String, reason: String, force: Boolean = false) {
        // Normalise to the selected player's ACTIVE queue id. For a synced group
        // member that is the GROUP queue (e.g. syncgroup_*), not the member's own
        // id. Callers pass either the selected player id (select / filter /
        // blocked-update) or an event queue id; both are accepted but the cleanup
        // and its forced coordinator refresh always run against the canonical
        // queue. Keying the shared coordinator snapshot by a member id (the old
        // behaviour) raced the debounced trigger snapshot and left the Queue
        // screen stuck on the spinner / showing a stale member queue.
        val queueId = activeQueueId() ?: return
        if (requestedId != selectedPlayerId() && requestedId != queueId) return
        pacer.request(queueId, reason, force)
    }

    /** Run by [pacer], at once or when its cooldown ends. */
    private fun startCleanup(queueId: String, reason: String) {
        // A run that waited out the cooldown checks again: the selection may have moved on.
        if (activeQueueId() != queueId) return
        cleanupJob?.cancel()
        cleanupJob = scope.launch {
            purge(queueId, reason)
        }
    }

    private suspend fun purge(queueId: String, reason: String) {
        val blocked = blockedUris
        val suppressed = try {
            if (generatedQueues.filtersSuppressedArtists(queueId)) {
                smartListeningRepository.suppressedArtistUris(settingsRepository)
            } else {
                emptySet()
            }
        } catch (_: Exception) {
            emptySet()
        }
        suppressedUris = suppressed
        val filteredArtists = blocked + suppressed
        if (filteredArtists.isEmpty()) return

        try {
            val currentTrackUri = currentTrack(queueId)?.uri
                ?: queueState.value?.currentItem?.track?.uri
            // MA refuses to delete anything the player already holds, and answers with a
            // warning we never see because these go out without awaiting a response. Asking
            // anyway meant re-sending the same doomed deletes on every queue event: five of
            // them, forever, for blocked tracks sitting behind the playhead of a 477 item
            // queue. The boundary is the server's own (helpers.committed_index).
            val queueForBoundary = queueState.value?.takeIf { it.queueId == queueId }
            val committedIndex = queueForBoundary?.let { qs ->
                qs.indexInBuffer?.let { maxOf(qs.currentIndex, it) } ?: qs.currentIndex
            }
            // The rest of the queue, not only the page the screens read. A blocked track sitting
            // past the first page used to survive the cleanup and play, which only became
            // reachable once a playlist started going to the server as a container with the
            // blocked tracks still in it. The first page comes from the shared snapshot.
            val queueItems = queueItemsCoordinator.itemsAfter(queueId, index = committedIndex ?: -1)
            val removeQueueItemIds = queueItems.mapNotNull { item ->
                val track = item.track ?: return@mapNotNull null
                val trackUri = track.uri.takeIf { it.isNotBlank() }
                if (!currentTrackUri.isNullOrBlank() && trackUri == currentTrackUri) {
                    return@mapNotNull null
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
                    "(mode=${generatedQueues.modeOf(queueId) ?: PlayerRepository.QueueFilterMode.NORMAL}, " +
                    "blocked=${blocked.size}, suppressed=${suppressed.size})"
            )
        } catch (e: Exception) {
            Log.w(TAG, "purge of the blocked artists failed: ${e.message}")
        }
    }

    private fun filteredArtists(queueId: String): Set<String> {
        val blocked = blockedUris
        if (!smartListeningEnabled() || !generatedQueues.filtersSuppressedArtists(queueId)) {
            return blocked
        }
        return blocked + suppressedUris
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
                libraryArtists.resolve(track.artistNames, rawKey).takeIf { it != rawKey }
            }
        }
    }

    fun forget(queueId: String) {
        lastAutoSkip.remove(queueId)
        pacer.forget(queueId)
    }

    /** At a disconnect and at an account switch: ends a cleanup that runs or waits. The blocked artists stay. */
    fun reset() {
        lastAutoSkip.clear()
        pacer.reset()
        cleanupJob?.cancel()
        suppressedUris = emptySet()
    }
}
