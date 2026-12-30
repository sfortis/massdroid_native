package net.asksakis.massdroidv2.data.repository.queue

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.asksakis.massdroidv2.domain.model.QueueItem
import net.asksakis.massdroidv2.domain.model.QueueItemsSnapshot
import net.asksakis.massdroidv2.domain.model.QueueState
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Canonical owner of "items in the currently-selected queue". Replaces
 * the historic pattern where the AA controller, NowPlaying adjacent
 * artwork lookup, the Queue screen, and the blocked-artist cleanup
 * each issued their own `player_queues/items` RPC for the same
 * `queue_id` within milliseconds of each other (three to five
 * duplicates per queue change in production logs).
 *
 * Lifecycle: the coordinator is a `@Singleton`. `bind()` is called once
 * by `PlayerRepositoryImpl` after its own flows are constructed, which
 * starts the trigger collectors. After bind, the coordinator runs a
 * single mutex-guarded fetch per debounced trigger and fans the result
 * out via [queueItems].
 *
 * Two trigger sources merged:
 *  - `queueItemsChanged` (SharedFlow<String>): emitted on every
 *    server-side QUEUE_ITEMS_UPDATED / QUEUE_UPDATED for the selected
 *    queue. Lots of these arrive on cold-start and after `play_media`.
 *  - `queueState.queueId` (distinct): emitted when the user switches
 *    players or the saved selection is restored on Connected.
 *
 * The 200 ms debounce collapses the cold-start burst into one fetch
 * without dropping legitimate later updates (a follow-up
 * QUEUE_ITEMS_UPDATED >200 ms after the last one fires its own
 * fetch). The [fetchMutex] guarantees that even if two collectors
 * race past the debounce, only one RPC is in flight at a time.
 *
 * The shared snapshot holds one page of [FETCH_LIMIT] items, which is
 * well above what any screen renders. A consumer that must look at the
 * WHOLE queue rather than at what is on screen calls [itemsAfter], which
 * pages without disturbing the snapshot.
 */
@Singleton
class QueueItemsCoordinator @Inject constructor(
    private val musicRepository: dagger.Lazy<MusicRepository>,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _queueItems = MutableStateFlow<QueueItemsSnapshot?>(null)
    val queueItems: StateFlow<QueueItemsSnapshot?> = _queueItems.asStateFlow()

    private val fetchMutex = Mutex()

    /** When the request behind the current snapshot was sent. Read and written under [fetchMutex]. */
    private var snapshotAskedAt = 0L

    /** A reason to read [queueId]; a snapshot asked for at [notBefore] or later already covers it. */
    private class Trigger(val queueId: String, val notBefore: Long)

    @Volatile
    private var bound = false

    /**
     * Wire the coordinator to the owning repository's flows. Must be
     * called exactly once from `PlayerRepositoryImpl.init`; subsequent
     * calls are ignored. Kept as a post-construction hook rather than
     * a constructor parameter so the coordinator does not need a
     * `dagger.Lazy<PlayerRepository>` reference (which would form a
     * dependency cycle with the repository, since the repository
     * already injects this coordinator).
     */
    @OptIn(FlowPreview::class)
    fun bind(
        queueState: StateFlow<QueueState?>,
        queueItemsChanged: SharedFlow<String>,
    ) {
        if (bound) return
        bound = true

        scope.launch {
            merge(
                queueItemsChanged.map { Trigger(it, notBefore = System.currentTimeMillis()) },
                queueState
                    .map { it?.queueId }
                    .filterNotNull()
                    .distinctUntilChanged()
                    .map { Trigger(it, notBefore = System.currentTimeMillis() - DEDUP_WINDOW_MS) },
            )
                .debounce(DEBOUNCE_MS)
                .collectLatest { fetchSnapshot(it.queueId, reason = "trigger", notBefore = it.notBefore) }
        }

        // Drop the snapshot when the queue clears so consumers don't
        // keep showing stale items for a queue that no longer exists.
        scope.launch {
            queueState
                .map { it?.queueId }
                .distinctUntilChanged()
                .collect { queueId ->
                    if (queueId == null) _queueItems.value = null
                }
        }
    }

    /**
     * Force an immediate refresh, bypassing the debounce. Used by code
     * paths that explicitly need a fresh snapshot (e.g. blocked-artist
     * cleanup after `select_player`) and cannot wait for the next
     * server event.
     */
    suspend fun refresh(queueId: String): QueueItemsSnapshot? {
        fetchSnapshot(queueId, reason = "refresh", notBefore = System.currentTimeMillis() - DEDUP_WINDOW_MS)
        return _queueItems.value?.takeIf { it.queueId == queueId }
    }

    /**
     * Every item of the queue after position [index], paged, for a caller that has to see all of
     * them. Pass -1 for the whole queue.
     *
     * The shared snapshot is one page, which is all a screen ever shows, and the
     * blocked-artist cleanup used to read it alone. That silently left a blocked track
     * beyond the first page in the queue, where it would eventually play. It only started
     * to matter once a playlist was handed to the server whole instead of being expanded
     * with the blocked tracks already removed.
     *
     * [queueItems] is left untouched, so screens keep reading the single page they want.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun itemsAfter(queueId: String, index: Int): List<QueueItem> {
        val start = index + 1
        val found = mutableListOf<QueueItem>()
        var offset = start
        if (start < FETCH_LIMIT) {
            val firstPage = (
                _queueItems.value?.takeIf { it.queueId == queueId } ?: refresh(queueId)
                )?.items ?: return emptyList()
            found += firstPage.drop(start)
            if (firstPage.size < FETCH_LIMIT) return found
            offset = FETCH_LIMIT
        }
        try {
            while (found.size < MAX_PAGED_ITEMS) {
                val page = musicRepository.get()
                    .getQueueItems(queueId, limit = FETCH_LIMIT, offset = offset)
                found += page
                offset += page.size
                if (page.size < FETCH_LIMIT) break
            }
        } catch (e: Exception) {
            // Whatever arrived is still worth acting on, and the caller only ever removes
            // items, so a short read costs a later pass rather than a wrong one.
            Log.w(TAG, "Paged read of $queueId stopped at $offset: ${e.message}")
        }
        Log.d(TAG, "Paged read: $queueId (${found.size} items from $start)")
        return found
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun fetchSnapshot(queueId: String, reason: String, notBefore: Long) {
        fetchMutex.withLock {
            // Skip the RPC when the snapshot we hold was asked for recently enough, e.g. the
            // blocked-cleanup path called refresh() and the debounced trigger lands for the
            // same change of queue. A change of the items is only covered by a request sent
            // after it: an earlier answer holds the list the change replaced.
            val askedAt = System.currentTimeMillis()
            if (_queueItems.value?.queueId == queueId && snapshotAskedAt >= notBefore) {
                Log.d(TAG, "Snapshot fetch skipped (dedup): $queueId, reason=$reason")
                return@withLock
            }
            try {
                val items = musicRepository.get()
                    .getQueueItems(queueId, limit = FETCH_LIMIT, offset = 0)
                _queueItems.value = QueueItemsSnapshot(
                    queueId = queueId,
                    items = items,
                    fetchedAt = System.currentTimeMillis(),
                )
                snapshotAskedAt = askedAt
                Log.d(TAG, "Snapshot updated: $queueId (${items.size} items, reason=$reason)")
            } catch (e: Exception) {
                // Keep the previous snapshot visible. The next server
                // event will re-trigger the fetch, so a single failed
                // attempt should not leave consumers with empty data.
                Log.w(TAG, "Snapshot fetch failed for $queueId (reason=$reason): ${e.message}")
            }
        }
    }

    companion object {
        private const val TAG = "QueueItemsCoord"
        private const val DEBOUNCE_MS = 200L
        private const val FETCH_LIMIT = 500

        /**
         * A stop for [itemsAfter], so a server that keeps answering with full pages cannot
         * hold the cleanup in a loop. Far above any real queue.
         */
        private const val MAX_PAGED_ITEMS = 10_000
        /**
         * Two trigger paths can land on the same `queueId` within
         * milliseconds of each other (forced refresh from
         * blocked-cleanup + a change of the selected queue). Skip the
         * second fetch when the snapshot we just stored is still this
         * fresh.
         */
        private const val DEDUP_WINDOW_MS = 500L
    }
}
