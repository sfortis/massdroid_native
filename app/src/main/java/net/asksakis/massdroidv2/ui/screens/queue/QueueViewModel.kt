package net.asksakis.massdroidv2.ui.screens.queue

import net.asksakis.massdroidv2.ui.failureMessage
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.asksakis.massdroidv2.domain.model.Chapter
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.domain.model.QueueItem
import net.asksakis.massdroidv2.domain.model.QueueSource
import net.asksakis.massdroidv2.domain.model.QueueItemsSnapshot
import net.asksakis.massdroidv2.domain.model.acceptsManualTracks
import net.asksakis.massdroidv2.domain.player.QueueTransfer
import net.asksakis.massdroidv2.domain.player.QueueTransferOutcome
import net.asksakis.massdroidv2.domain.player.userMessage
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixPlaylistSaver
import net.asksakis.massdroidv2.domain.recommendation.ai.AiMixSaveResult
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import java.time.LocalDate
import javax.inject.Inject

private const val TAG = "QueueVM"
private const val PAGE_SIZE = 500

@HiltViewModel
class QueueViewModel @Inject constructor(
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
    private val settingsRepository: SettingsRepository,
    private val aiMixPlaylistSaver: AiMixPlaylistSaver,
    smartListeningRepository: SmartListeningRepository
) : ViewModel() {

    private val _queueItems = MutableStateFlow<List<QueueItem>>(emptyList())

    /**
     * The queue as the listener should see it, with the filtered tracks left out.
     *
     * They are normally deleted from the queue outright, but MA refuses to delete an item
     * the player already holds, so the blocked ones behind the playhead stay on the server
     * for good. Hiding them here is what keeps a blocked artist off the screen as well as
     * out of the speakers.
     *
     * The raw list stays whole behind this, because pagination compares it against the
     * server's own pages and would lose its place against a filtered copy.
     */
    val queueItems: StateFlow<List<QueueItem>> =
        combine(_queueItems, smartListeningRepository.blockedArtistUris) { items, _ ->
            items.filterNot { playerRepository.isQueueItemFiltered(it) }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()

    private val _hasMore = MutableStateFlow(false)
    val hasMore: StateFlow<Boolean> = _hasMore.asStateFlow()

    /** True once the user (or save flow) has loaded pages beyond the coordinator snapshot. */
    private var paginatedBeyond = false

    /**
     * Serializes page fetches so the on-scroll [loadMore] and the
     * save-all [fetchAllRemainingPages] paths can't read the same
     * `offset` concurrently and waste a duplicate RPC.
     */
    private val pageMutex = Mutex()

    val isPlaying: StateFlow<Boolean> = playerRepository.selectedPlayer
        .map { it?.state == PlaybackState.PLAYING }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val currentQueueItemId: StateFlow<String?> = playerRepository.queueState
        .map { it?.currentItem?.queueItemId }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Total queue length from the server (whole queue, not just the fetched page). */
    val totalCount: StateFlow<Int> = playerRepository.queueState
        .map { it?.totalItems ?: 0 }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    /**
     * What the queue was filled from, when the server names one thing. This is the only
     * place that knows it: an item only knows its own album, so a playlist of many albums
     * is invisible from the items alone.
     */
    val source: StateFlow<QueueSource?> = playerRepository.queueState
        .map { it?.source }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * The AI mix the queue plays, or null. It is read again on every update of the queue, and
     * the repository answers null as soon as the queue is no longer that mix, so the name in the
     * header and the save of the mix end with the mix.
     */
    val aiMix: StateFlow<PlayerRepository.GeneratedQueue?> = playerRepository.queueState
        .map { state -> state?.queueId?.let(::aiMixOn) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private fun aiMixOn(queueId: String) =
        playerRepository.generatedQueue(queueId, PlayerRepository.QueueFilterMode.AI_GENERATED)

    val players: StateFlow<List<Player>> = playerRepository.players
    val sendspinClientId = settingsRepository.sendspinClientId

    /**
     * Audiobook chapter state. An audiobook is a single queue item whose chapters
     * are seek markers, so when the current item is an audiobook the queue surface
     * renders its chapters instead of the (single-row) item list.
     */
    val isAudiobook: StateFlow<Boolean> = playerRepository.queueState
        .map { it?.currentItem?.track?.mediaType == MediaType.AUDIOBOOK }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val chapters: StateFlow<List<Chapter>> = playerRepository.queueState
        .map { it?.currentItem?.track?.chapters ?: emptyList() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Index into [chapters] of the chapter containing the current position, or -1. */
    val currentChapterIndex: StateFlow<Int> =
        combine(playerRepository.elapsedTime, chapters) { elapsed, chs ->
            if (chs.isEmpty()) -1 else chs.indexOfLast { elapsed + 0.001 >= it.start }.coerceAtLeast(0)
        }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), -1)

    val audiobookTitle: StateFlow<String?> = playerRepository.queueState
        .map { it?.currentItem?.track?.takeIf { t -> t.mediaType == MediaType.AUDIOBOOK }?.name }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val audiobookDurationSec: StateFlow<Double> = playerRepository.queueState
        .map { it?.currentItem?.let { item -> item.track?.duration ?: item.duration } ?: 0.0 }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0.0)

    private val _error = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val error: SharedFlow<String> = _error.asSharedFlow()
    private val queueTransfer = QueueTransfer(musicRepository, playerRepository)

    val selectedPlayerId: String?
        get() = playerRepository.selectedPlayer.value?.playerId

    /**
     * The active queue id to render and operate on. For a solo player this is
     * its own id, but for a synced group member it is the GROUP queue id (the
     * key the coordinator snapshot is built under). Matching/operating on the
     * raw [selectedPlayerId] showed the member's stale own queue (or spun
     * forever when the snapshot never matched). Falls back to the player id
     * before the first queue state arrives.
     */
    private val queueId: String?
        get() = playerRepository.queueState.value?.queueId ?: selectedPlayerId

    /**
     * The active queue id to source and fetch. Prefer queueState.queueId (the
     * GROUP queue for a synced member); until queueState arrives (cold start
     * opened from the mini player, before the now-playing screen has loaded the
     * queue) fall back to the selected player's id so the queue still fetches
     * instead of rendering empty. queueState.queueId wins the moment it lands,
     * so a grouped member reconciles from its own id to the group queue.
     */
    private val activeQueueIdFlow: Flow<String?> = combine(
        playerRepository.queueState.map { it?.queueId },
        playerRepository.selectedPlayer.map { it?.playerId }
    ) { qid, pid -> qid ?: pid }.distinctUntilChanged()

    init {
        // Fetch the full active-queue STATE (current item, total count, index) on
        // open, from ANY entry point. Only the now-playing screen did this before,
        // so opening the queue from the mini player on a cold start (before that
        // screen was ever visited) left queueState null: no scroll-to-current and
        // the header fell back to the loaded-page count. Mirrors NowPlayingViewModel.
        viewModelScope.launch { runCatching { playerRepository.refreshActiveQueue() } }

        // Single source of truth for the displayed list + loading flag, derived
        // race-free from (canonical snapshot, active queue id). Two independent
        // collectors writing _isLoading could interleave so the loading reset ran
        // after the populate, leaving the spinner stuck on a warm snapshot.
        //
        // The active queue id is queueState.queueId (the group queue for a synced
        // member, the own id for a solo), NOT selectedPlayer.playerId: two members
        // of one group share a single queue, so switching between them keeps the
        // same queueId and must keep the list rather than flip to a never-clearing
        // loading state. [shownQueueId] tracks what the list currently represents;
        // when it changes we clear + show loading until a matching snapshot lands.
        viewModelScope.launch {
            var shownQueueId: String? = null
            combine(
                playerRepository.queueItems,
                activeQueueIdFlow
            ) { snapshot, qId -> qId to snapshot }
                .collect { (qId, snapshot) ->
                    if (qId == null) {
                        shownQueueId = null
                        _queueItems.value = emptyList()
                        _hasMore.value = false
                        paginatedBeyond = false
                        _isLoading.value = false
                        return@collect
                    }
                    if (qId != shownQueueId) {
                        shownQueueId = qId
                        _queueItems.value = emptyList()
                        _hasMore.value = false
                        paginatedBeyond = false
                        _isLoading.value = true
                    }
                    // Wait for the snapshot keyed by THIS active queue. Until then
                    // we stay in the loading state for the new queue.
                    if (snapshot == null || snapshot.queueId != qId) return@collect
                    // First page comes from the shared coordinator snapshot;
                    // additional pages are fetched on demand via [loadMore].
                    applySnapshot(snapshot)
                    _isLoading.value = false
                }
        }
        // Force the coordinator to (re)fetch on every active-queue change so a
        // missing or stale shared snapshot self-heals on open instead of leaving
        // the screen spinning. The coordinator single-flights + dedups, so this
        // collapses with its own debounced trigger into one RPC. Mirrors the TV
        // queue VM, which already followed this pattern.
        viewModelScope.launch {
            activeQueueIdFlow
                .filterNotNull()
                .collect { qId -> runCatching { playerRepository.refreshQueueItems(qId) } }
        }
    }

    /**
     * Merge a coordinator refresh into the locally paginated list. When the
     * user has scrolled beyond the first page, keep the tail as long as the
     * first-page item ids still match; otherwise reset to the snapshot only.
     */
    private fun applySnapshot(snapshot: QueueItemsSnapshot) {
        val firstPage = snapshot.items
        val current = _queueItems.value
        if (!paginatedBeyond || current.size <= firstPage.size) {
            // Not scrolled beyond page 1: replace only on a real id change so an
            // in-flight optimistic move/remove survives until the server echo lands.
            if (current.map { it.queueItemId } != firstPage.map { it.queueItemId }) {
                _queueItems.value = firstPage
            }
            paginatedBeyond = false
        } else {
            val snapshotPrefix = firstPage.map { it.queueItemId }
            val currentPrefix = current.take(firstPage.size).map { it.queueItemId }
            if (snapshotPrefix == currentPrefix) {
                _queueItems.value = firstPage + current.drop(firstPage.size)
            } else {
                _queueItems.value = firstPage
                paginatedBeyond = false
            }
        }
        _hasMore.value = firstPage.size == PAGE_SIZE
    }

    /** Load the next page when the user scrolls near the end of the list. */
    fun loadMore() {
        val id = queueId ?: return
        if (_isLoadingMore.value || !_hasMore.value) return
        viewModelScope.launch {
            _isLoadingMore.value = true
            try {
                appendNextPage(id)
            } catch (e: Exception) {
                Log.w(TAG, "loadMore failed: ${e.message}")
            } finally {
                _isLoadingMore.value = false
            }
        }
    }

    private suspend fun appendNextPage(queueId: String) {
        pageMutex.withLock {
            // Read offset and append under the lock so a concurrent caller
            // never fetches the same page twice.
            val offset = _queueItems.value.size
            val page = musicRepository.getQueueItems(queueId, limit = PAGE_SIZE, offset = offset)
            if (page.isEmpty()) {
                _hasMore.value = false
                return
            }
            val existingIds = _queueItems.value.map { it.queueItemId }.toSet()
            val newItems = page.filter { it.queueItemId !in existingIds }
            if (newItems.isNotEmpty()) {
                paginatedBeyond = true
                _queueItems.value = _queueItems.value + newItems
            }
            _hasMore.value = page.size == PAGE_SIZE
        }
    }

    private suspend fun fetchAllRemainingPages() {
        val id = queueId ?: return
        while (_hasMore.value) {
            appendNextPage(id)
        }
    }

    /**
     * Re-pull the queue snapshot from the coordinator. Used by recovery
     * paths (failed move, playNext) where the local optimistic state
     * may have drifted from the server. The coordinator runs at most
     * one in-flight fetch, so multiple recovery callers in quick
     * succession still produce a single RPC.
     */
    private fun loadQueue() {
        val id = queueId ?: return
        viewModelScope.launch {
            try {
                playerRepository.refreshQueueItems(id)
            } catch (e: Exception) {
                Log.w(TAG, "loadQueue refresh failed: ${e.message}")
            }
        }
    }

    fun playIndex(index: Int) {
        val id = queueId ?: return
        viewModelScope.launch {
            try {
                musicRepository.playQueueIndex(id, index)
            } catch (e: Exception) {
                Log.w(TAG, "playIndex failed: ${e.message}")
                _error.tryEmit(e.failureMessage("Couldn't jump to that track"))
            }
        }
    }

    /** Jump to a chapter by seeking to its start within the current audiobook item. */
    fun seekToChapter(chapter: Chapter) {
        val id = queueId ?: return
        viewModelScope.launch {
            try {
                playerRepository.seek(id, chapter.start)
            } catch (e: Exception) {
                Log.w(TAG, "seekToChapter failed: ${e.message}")
                _error.tryEmit(e.failureMessage("Couldn't jump to that chapter"))
            }
        }
    }

    fun removeItem(itemId: String) {
        val id = queueId ?: return
        viewModelScope.launch {
            try {
                musicRepository.deleteQueueItem(id, itemId)
                _queueItems.value = _queueItems.value.filter { it.queueItemId != itemId }
            } catch (e: Exception) {
                Log.w(TAG, "removeItem failed: ${e.message}")
                _error.tryEmit(e.failureMessage("Couldn't remove that track"))
            }
        }
    }

    fun moveItemUp(queueItemId: String) {
        val id = queueId ?: return
        viewModelScope.launch {
            try {
                musicRepository.moveQueueItem(id, queueItemId, -1)
                // Local swap
                val list = _queueItems.value.toMutableList()
                val idx = list.indexOfFirst { it.queueItemId == queueItemId }
                if (idx > 0) {
                    list[idx] = list[idx - 1].also { list[idx - 1] = list[idx] }
                    _queueItems.value = list
                }
            } catch (e: Exception) {
                Log.w(TAG, "moveItemUp failed: ${e.message}", e)
                _error.tryEmit(parseQueueError(e))
            }
        }
    }

    fun moveItemDown(queueItemId: String) {
        val id = queueId ?: return
        viewModelScope.launch {
            try {
                musicRepository.moveQueueItem(id, queueItemId, 1)
                // Local swap
                val list = _queueItems.value.toMutableList()
                val idx = list.indexOfFirst { it.queueItemId == queueItemId }
                if (idx >= 0 && idx < list.size - 1) {
                    list[idx] = list[idx + 1].also { list[idx + 1] = list[idx] }
                    _queueItems.value = list
                }
            } catch (e: Exception) {
                Log.w(TAG, "moveItemDown failed: ${e.message}", e)
                _error.tryEmit(parseQueueError(e))
            }
        }
    }

    fun moveItem(queueItemId: String, fromIndex: Int, toIndex: Int) {
        val id = queueId ?: return
        if (fromIndex == toIndex) return
        viewModelScope.launch {
            try {
                musicRepository.moveQueueItem(id, queueItemId, toIndex - fromIndex)
                val list = _queueItems.value.toMutableList()
                if (fromIndex in list.indices && toIndex in list.indices) {
                    val item = list.removeAt(fromIndex)
                    list.add(toIndex, item)
                    _queueItems.value = list
                }
            } catch (e: Exception) {
                Log.w(TAG, "moveItem failed: ${e.message}", e)
                _error.tryEmit(parseQueueError(e))
                loadQueue()
            }
        }
    }

    /**
     * Move an item that is already in the queue so it plays right after the
     * currently playing track.
     *
     * The server's `move_item` takes a *relative* `pos_shift`, so the target
     * slot is `currentPlayingIndex + 1`, not absolute index 1: in a queue where
     * tracks have already played the current item sits at `current_index > 0`,
     * and shifting to index 1 would bury the item in the already-played region
     * above the cursor (where it never plays next). This mirrors the same
     * `toIndex - fromIndex` convention used by drag-reorder ([moveItem]).
     */
    fun playNext(queueItemId: String) {
        val id = queueId ?: return
        val items = _queueItems.value
        val sourceIndex = items.indexOfFirst { it.queueItemId == queueItemId }
        if (sourceIndex < 0) return

        // Absolute index of the current track. Loaded-list indices are absolute
        // (page 1 is fetched at offset 0), so a found index is usable directly;
        // otherwise fall back to the server's currentIndex, which can point PAST
        // the loaded window on a queue larger than one page.
        val currentItemId = playerRepository.queueState.value?.currentItem?.queueItemId
        val loadedCurrentIndex = items.indexOfFirst { it.queueItemId == currentItemId }
        val currentIndex = loadedCurrentIndex.takeIf { it >= 0 }
            ?: playerRepository.queueState.value?.currentIndex
            ?: 0
        // The server move is a RELATIVE pos_shift over the ABSOLUTE queue. Do NOT
        // clamp the target to the loaded window: when the cursor sits past the
        // loaded pages, clamping would shift the item into the already-played
        // region above it, where it never plays next.
        val targetIndex = currentIndex + 1
        val posShift = targetIndex - sourceIndex
        if (posShift == 0) return

        viewModelScope.launch {
            try {
                musicRepository.moveQueueItem(id, queueItemId, posShift)
                // Optimistic reorder only when the destination lands inside the
                // loaded window; if the cursor is beyond the loaded pages, skip
                // the local guess and let loadQueue() reconcile from the server.
                if (targetIndex <= items.size) {
                    val list = _queueItems.value.toMutableList()
                    val from = list.indexOfFirst { it.queueItemId == queueItemId }
                    if (from >= 0) {
                        val moved = list.removeAt(from)
                        list.add(targetIndex.coerceIn(0, list.size), moved)
                        _queueItems.value = list
                    }
                }
                loadQueue()
            } catch (e: Exception) {
                Log.w(TAG, "playNext failed: ${e.message}", e)
                _error.tryEmit(parseQueueError(e))
                loadQueue()
            }
        }
    }

    fun clearQueue() {
        val id = queueId ?: return
        viewModelScope.launch {
            try {
                musicRepository.clearQueue(id)
                _queueItems.value = emptyList()
                _hasMore.value = false
                paginatedBeyond = false
            } catch (e: Exception) {
                Log.w(TAG, "clearQueue failed: ${e.message}")
                _error.tryEmit(e.failureMessage("Couldn't clear the queue"))
            }
        }
    }

    fun transferQueue(targetId: String) {
        val id = queueId ?: return
        viewModelScope.launch {
            withContext(NonCancellable) {
                val outcome = queueTransfer.moveAndFollow(id, targetId)
                if (outcome is QueueTransferOutcome.Failed) Log.w(TAG, "transferQueue failed: ${outcome.cause.message}")
                _error.tryEmit(outcome.userMessage())
            }
        }
    }

    private fun parseQueueError(e: Exception): String {
        val msg = e.message ?: return "Operation failed"
        if (msg.contains("already played/buffered", ignoreCase = true)) {
            return "Cannot move buffered track"
        }
        if (msg.contains("Timed out", ignoreCase = true)) {
            return "Server not responding"
        }
        return "Operation failed"
    }

    fun getPlaylists() = viewModelScope.launch {
        try {
            _playlists.value = musicRepository.getPlaylists().filter { it.acceptsManualTracks }
        } catch (_: Exception) { }
    }

    private val _playlists = MutableStateFlow<List<net.asksakis.massdroidv2.domain.model.Playlist>>(emptyList())
    val playlists: StateFlow<List<net.asksakis.massdroidv2.domain.model.Playlist>> = _playlists.asStateFlow()

    /**
     * Adds the queue's tracks to [playlist]. While the queue is an AI mix, only the mix's own
     * tracks are added, as for a new playlist ([saveQueueToNewPlaylist]).
     */
    fun saveQueueToPlaylist(playlist: net.asksakis.massdroidv2.domain.model.Playlist) {
        val mixUris = queueId?.let(::aiMixOn)?.trackUris
        if (mixUris == null && _queueItems.value.isEmpty() && !_hasMore.value) return
        viewModelScope.launch {
            var added = 0
            try {
                if (mixUris == null) fetchAllRemainingPages()
                val trackUris = mixUris?.distinct() ?: _queueItems.value.mapNotNull { it.track?.uri }.distinct()
                if (trackUris.isEmpty()) return@launch
                // Get existing tracks to avoid duplicates
                val existing = try {
                    musicRepository.getPlaylistTracks(playlist.itemId, playlist.provider).map { it.uri }.toSet()
                } catch (_: Exception) { emptySet() }
                val newUris = trackUris.filter { it !in existing }
                Log.d(TAG, "Save queue: ${trackUris.size} queue tracks, ${existing.size} existing, ${newUris.size} new")
                for (uri in newUris) {
                    musicRepository.addTrackToPlaylist(playlist, uri)
                    added++
                }
                val msg = if (newUris.isEmpty()) "All ${trackUris.size} tracks already in ${playlist.name}"
                    else "Added $added tracks to ${playlist.name}" +
                        if (trackUris.size > newUris.size) " (${trackUris.size - newUris.size} already existed)" else ""
                _error.tryEmit(msg)
            } catch (e: Exception) {
                Log.w(TAG, "saveQueueToPlaylist failed: ${e.message}")
                val trackCount = mixUris?.distinct()?.size ?: _queueItems.value.mapNotNull { it.track?.uri }.distinct().size
                _error.tryEmit(
                    if (added > 0) {
                        "Added $added of $trackCount tracks to ${playlist.name}, then failed"
                    } else {
                        "Failed to save queue: ${e.message}"
                    }
                )
            }
        }
    }

    /**
     * Saves the queue as a new playlist. While the queue is an AI mix, the mix is saved: its own
     * tracks in queue order, without what Don't Stop the Music or the listener added after it.
     */
    fun saveQueueToNewPlaylist(name: String) {
        val id = queueId ?: return
        val mix = aiMixOn(id)
        if (mix != null) {
            // The saver refuses a second save while one runs, also from a new screen.
            viewModelScope.launch { _error.tryEmit(aiMixPlaylistSaver.save(name, mix.trackUris, LocalDate.now()).userMessage()) }
            return
        }
        if (_queueItems.value.isEmpty()) return
        viewModelScope.launch {
            try {
                musicRepository.saveQueueAsPlaylist(id, name)
                _error.tryEmit("Created '$name' with ${_queueItems.value.size} tracks")
            } catch (e: Exception) {
                Log.w(TAG, "saveQueueToNewPlaylist failed: ${e.message}")
                _error.tryEmit(e.failureMessage("Couldn't save the queue as a playlist"))
            }
        }
    }

    fun suggestedPlaylistName(): String {
        queueId?.let(::aiMixOn)?.name?.let { return it }
        val trackName = playerRepository.queueState.value?.currentItem?.track?.name
        return if (trackName != null) "$trackName's Playlist" else "My Queue"
    }
}

private fun AiMixSaveResult.userMessage(): String = when (this) {
    is AiMixSaveResult.Saved -> when {
        !confirmed -> "Saved '$name'. The server did not confirm every track, so some may be missing."
        saved == total -> "Saved '$name' with $saved tracks"
        else -> "Saved '$name' with $saved of $total tracks"
    }
    is AiMixSaveResult.NothingSaved ->
        if (emptyPlaylistLeft) "No track could be saved. The empty playlist '$name' was left on the server."
        else "No track of the mix could be saved"
    AiMixSaveResult.NotCreated -> "Couldn't save the mix as a playlist"
    AiMixSaveResult.NoAnswer -> "No answer from the server. The playlist may have been created."
    AiMixSaveResult.Busy -> "The mix is already being saved"
}
