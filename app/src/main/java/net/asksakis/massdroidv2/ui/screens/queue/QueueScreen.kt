package net.asksakis.massdroidv2.ui.screens.queue

import net.asksakis.massdroidv2.ui.components.MdIconButton

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.SheetValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Velocity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import kotlinx.coroutines.flow.distinctUntilChanged
import net.asksakis.massdroidv2.domain.model.displayName
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.PartyMark
import net.asksakis.massdroidv2.domain.model.QueueItem
import net.asksakis.massdroidv2.ui.components.MediaItemRow
import net.asksakis.massdroidv2.ui.components.PlayerNameWithBadge
import net.asksakis.massdroidv2.ui.components.SheetDefaults
import net.asksakis.massdroidv2.ui.components.SoundWaveIcon
import net.asksakis.massdroidv2.ui.screens.home.PlayerIcon
import net.asksakis.massdroidv2.ui.util.formatPlaybackTime
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

private data class QueueActionItem(
    val queueItemId: String,
    val name: String,
    val artistNames: String,
    val imageUrl: String?,
    val index: Int
)

private fun QueueItem.toActionItem(index: Int) = QueueActionItem(
    queueItemId = queueItemId,
    name = track?.name ?: name,
    artistNames = track?.artistNames ?: "",
    imageUrl = track?.imageUrl ?: imageUrl,
    index = index
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(
    onDismiss: () -> Unit,
    viewModel: QueueViewModel = hiltViewModel()
) {
    val sheetState = SheetDefaults.sheetState()
    val items by viewModel.queueItems.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val isLoadingMore by viewModel.isLoadingMore.collectAsStateWithLifecycle()
    val hasMore by viewModel.hasMore.collectAsStateWithLifecycle()
    val totalCount by viewModel.totalCount.collectAsStateWithLifecycle()
    val source by viewModel.source.collectAsStateWithLifecycle()
    val aiMix by viewModel.aiMix.collectAsStateWithLifecycle()
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val currentQueueItemId by viewModel.currentQueueItemId.collectAsStateWithLifecycle()
    val isAudiobook by viewModel.isAudiobook.collectAsStateWithLifecycle()
    val chapters by viewModel.chapters.collectAsStateWithLifecycle()
    val currentChapterIndex by viewModel.currentChapterIndex.collectAsStateWithLifecycle()
    val audiobookTitle by viewModel.audiobookTitle.collectAsStateWithLifecycle()
    val audiobookDurationSec by viewModel.audiobookDurationSec.collectAsStateWithLifecycle()
    val chapterMode = isAudiobook && chapters.isNotEmpty()
    val players by viewModel.players.collectAsStateWithLifecycle()
    val sendspinClientId by viewModel.sendspinClientId.collectAsStateWithLifecycle(initialValue = null)
    // Saved by queue item id so the sheet survives rotation; it closes if the item left the queue.
    var actionSheetItemId by rememberSaveable { mutableStateOf<String?>(null) }
    val actionSheetItem = actionSheetItemId?.let { id ->
        val index = items.indexOfFirst { it.queueItemId == id }
        items.getOrNull(index)?.toActionItem(index)
    }
    var showQueueMenu by rememberSaveable { mutableStateOf(false) }
    var showSaveQueueDialog by rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val haptic = LocalHapticFeedback.current
    val displayItems = remember { mutableStateListOf<QueueItem>() }
    var dragStartIndex by remember { mutableIntStateOf(-1) }
    var draggingQueueItemId by remember { mutableStateOf<String?>(null) }
    val lazyListState = rememberLazyListState()
    var hasScrolledInitially by remember { mutableStateOf(false) }
    val effectiveItems = if (draggingQueueItemId != null) displayItems else items

    // Keyed on BOTH the list and the current id: on a cold launch the first page
    // can arrive before queueState populates currentQueueItemId, so keying on
    // items alone left the effect unable to re-fire once the id landed (worked
    // only on the 2nd open). Re-evaluating on either change fixes the first open.
    LaunchedEffect(items, currentQueueItemId) {
        if (!hasScrolledInitially && items.isNotEmpty()) {
            val idx = items.indexOfFirst { it.queueItemId == currentQueueItemId }
            if (idx >= 0) {
                lazyListState.scrollToItem(index = idx, scrollOffset = -200)
                hasScrolledInitially = true
            } else if (hasMore && currentQueueItemId != null) {
                // The playing track sits on a page past the first (queue larger
                // than one page): page forward so it loads, then this effect
                // re-fires on the grown list and scrolls to it.
                viewModel.loadMore()
            }
        }
    }

    LaunchedEffect(currentQueueItemId) {
        if (hasScrolledInitially) {
            val idx = items.indexOfFirst { it.queueItemId == currentQueueItemId }
            if (idx >= 0) {
                val visible = lazyListState.layoutInfo.visibleItemsInfo.any { it.index == idx }
                if (!visible) {
                    lazyListState.animateScrollToItem(index = idx, scrollOffset = -200)
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        viewModel.error.collect { message ->
            snackbarHostState.showSnackbar(message, duration = SnackbarDuration.Short)
        }
    }

    val reorderableLazyListState = rememberReorderableLazyListState(
        lazyListState = lazyListState,
        onMove = { from, to ->
            displayItems.move(from.index, to.index)
        }
    )

    ModalBottomSheet(
        sheetMaxWidth = SheetDefaults.maxWidth(),
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        // Cap the sheet just short of full height so the top never rides up under
        // the status bar / camera cutout on a fully-expanded sheet.
        Column(modifier = Modifier.fillMaxWidth().fillMaxHeight(0.9f)) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 4.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MdIconButton(onClick = onDismiss) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Close")
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        // Named after what it is playing from, the same way chapter mode
                        // is named after its audiobook. "Queue" says nothing a listener
                        // does not already know, while the playlist they started is the
                        // one thing the items on screen cannot tell them.
                        text = when {
                            chapterMode -> audiobookTitle ?: "Chapters"
                            // An AI mix has a name of its own, for as long as the queue is that mix.
                            aiMix != null -> aiMix?.name ?: source?.name ?: "Queue"
                            else -> source?.name ?: "Queue"
                        },
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (chapterMode) {
                            val dur = if (audiobookDurationSec > 0) {
                                " · " + formatPlaybackTime(audiobookDurationSec)
                            } else ""
                            "${chapters.size} chapters$dur"
                        } else {
                            // Whole-queue total from the server, not just the
                            // fetched page; fall back to the loaded size until it
                            // arrives (with a "+" if more pages are pending).
                            val count = when {
                                totalCount > 0 -> "$totalCount tracks"
                                hasMore -> "${items.size}+ tracks"
                                else -> "${items.size} tracks"
                            }
                            // The kind of thing leads, so the line reads as a description
                            // of the title above it rather than as a second title.
                            when {
                                aiMix != null -> "AI mix · $count"
                                else -> source?.let { "${sourceLabel(it.mediaType)} · $count" } ?: count
                            }
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row {
                    // Chapters aren't reorderable/save-able, so in audiobook mode only
                    // the transport-relevant transfer action remains.
                    if (!chapterMode) {
                        MdIconButton(onClick = {
                            viewModel.getPlaylists()
                            showSaveQueueDialog = true
                        }) {
                            Icon(
                                Icons.Default.PlaylistAdd,
                                contentDescription = if (aiMix != null) "Save mix as playlist" else "Save queue to playlist"
                            )
                        }
                    }
                    MdIconButton(onClick = { showQueueMenu = true }) {
                        Icon(Icons.Default.SwapHoriz, contentDescription = "Transfer queue")
                    }
                    if (!chapterMode) {
                        MdIconButton(onClick = { viewModel.clearQueue() }) {
                            Icon(Icons.Default.DeleteSweep, contentDescription = "Clear queue")
                        }
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(top = 8.dp))

            // Snackbar host
            SnackbarHost(snackbarHostState)

            // Queue list
            if (isLoading) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            } else if (chapterMode) {
                ChapterList(
                    chapters = chapters,
                    currentChapterIndex = currentChapterIndex,
                    isPlaying = isPlaying,
                    onChapterClick = {
                        if (sheetState.targetValue != SheetValue.Hidden) viewModel.seekToChapter(it)
                    }
                )
            } else {
                QueueInfiniteScrollHandler(
                    listState = lazyListState,
                    itemCount = effectiveItems.size,
                    onLoadMore = { viewModel.loadMore() }
                )
                val stopAtTop = remember(lazyListState) { StopAtTopOfSheet(lazyListState) }
                LazyColumn(
                    state = lazyListState,
                    modifier = Modifier
                        .fillMaxSize()
                        .then(stopAtTop.modifier)
                        .windowInsetsPadding(WindowInsets.navigationBars)
                ) {
                    val currentIndex = effectiveItems.indexOfFirst { it.queueItemId == currentQueueItemId }
                    itemsIndexed(effectiveItems, key = { _, item -> item.queueItemId }) { index, item ->
                        val isPlayed = currentIndex >= 0 && index < currentIndex
                        ReorderableItem(
                            state = reorderableLazyListState,
                            key = item.queueItemId
                        ) { isDragging ->
                            Surface(
                                tonalElevation = if (isDragging) 8.dp else 0.dp,
                                shadowElevation = if (isDragging) 12.dp else 0.dp,
                                color = if (isDragging) {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                } else {
                                    Color.Transparent
                                },
                                modifier = Modifier
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                    .then(if (isPlayed) Modifier.alpha(0.5f) else Modifier)
                            ) {
                                MediaItemRow(
                                    title = item.track?.name ?: item.name,
                                    subtitle = item.track?.artistNames ?: "",
                                    imageUrl = item.track?.imageUrl ?: item.imageUrl,
                                    // A tap that lands while the sheet is closing must not start a track.
                                    onClick = {
                                        if (sheetState.targetValue != SheetValue.Hidden) viewModel.playIndex(index)
                                    },
                                    titleColor = if (item.queueItemId == currentQueueItemId) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        Color.Unspecified
                                    },
                                    showEqualizer = item.queueItemId == currentQueueItemId && isPlaying,
                                    infoLabel = item.partyMark?.let { mark -> { PartyBadge(mark) } },
                                    onMoreClick = { actionSheetItemId = item.queueItemId },
                                    dragHandle = {
                                        Icon(
                                            Icons.Default.DragHandle,
                                            contentDescription = "Reorder",
                                            tint = if (isDragging) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            modifier = Modifier
                                                .size(28.dp)
                                                .longPressDraggableHandle(
                                                    onDragStarted = {
                                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                        displayItems.clear()
                                                        displayItems.addAll(items)
                                                        dragStartIndex = index
                                                        draggingQueueItemId = item.queueItemId
                                                    },
                                                    onDragStopped = {
                                                        val queueItemId = draggingQueueItemId
                                                        val fromIndex = dragStartIndex
                                                        val toIndex = queueItemId?.let { id ->
                                                            displayItems.indexOfFirst { it.queueItemId == id }
                                                        } ?: -1

                                                        draggingQueueItemId = null
                                                        dragStartIndex = -1

                                                        if (queueItemId != null &&
                                                            fromIndex >= 0 &&
                                                            toIndex >= 0 &&
                                                            fromIndex != toIndex
                                                        ) {
                                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                            viewModel.moveItem(queueItemId, fromIndex, toIndex)
                                                        }
                                                    }
                                                )
                                        )
                                    }
                                )
                            }
                        }
                    }
                    if (isLoadingMore) {
                        item(key = "queue_loading_more") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    // Track action sheet
    actionSheetItem?.let { item ->
        ModalBottomSheet(
            sheetMaxWidth = SheetDefaults.maxWidth(),
            onDismissRequest = { actionSheetItemId = null },
            sheetState = SheetDefaults.sheetState(),
            containerColor = SheetDefaults.containerColor()
        ) {
            Column(modifier = Modifier.padding(bottom = 24.dp)) {
                Row(
                    modifier = Modifier.padding(
                        horizontal = SheetDefaults.HeaderHorizontalPadding,
                        vertical = SheetDefaults.HeaderVerticalPadding
                    ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AsyncImage(
                        model = item.imageUrl,
                        contentDescription = null,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(MaterialTheme.shapes.small),
                        contentScale = ContentScale.Crop
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 12.dp)
                    ) {
                        Text(
                            text = item.name,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (item.artistNames.isNotBlank()) {
                            Text(
                                text = item.artistNames,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))

                ListItem(
                    colors = SheetDefaults.listItemColors(),
                    headlineContent = { Text("Play Now") },
                    leadingContent = { Icon(Icons.Default.PlayArrow, contentDescription = null) },
                    modifier = Modifier.clickable {
                        viewModel.playIndex(item.index)
                        actionSheetItemId = null
                    }
                )

                // Offer "Play Next" only for items below the slot that already
                // plays next (i.e. strictly after currentIndex + 1).
                val playingIndex = items.indexOfFirst { it.queueItemId == currentQueueItemId }
                if (item.index > playingIndex + 1) {
                    ListItem(
                        colors = SheetDefaults.listItemColors(),
                        headlineContent = { Text("Play Next") },
                        leadingContent = { Icon(Icons.Default.SkipNext, contentDescription = null) },
                        modifier = Modifier.clickable {
                            viewModel.playNext(item.queueItemId)
                            actionSheetItemId = null
                        }
                    )
                }

                if (item.index > 0) {
                    ListItem(
                        colors = SheetDefaults.listItemColors(),
                        headlineContent = { Text("Move Up") },
                        leadingContent = { Icon(Icons.Default.ArrowUpward, contentDescription = null) },
                        modifier = Modifier.clickable {
                            viewModel.moveItemUp(item.queueItemId)
                            actionSheetItemId = null
                        }
                    )
                }

                if (item.index < items.size - 1) {
                    ListItem(
                        colors = SheetDefaults.listItemColors(),
                        headlineContent = { Text("Move Down") },
                        leadingContent = { Icon(Icons.Default.ArrowDownward, contentDescription = null) },
                        modifier = Modifier.clickable {
                            viewModel.moveItemDown(item.queueItemId)
                            actionSheetItemId = null
                        }
                    )
                }

                ListItem(
                    colors = SheetDefaults.listItemColors(),
                    headlineContent = { Text("Remove") },
                    leadingContent = {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                    },
                    modifier = Modifier.clickable {
                        viewModel.removeItem(item.queueItemId)
                        actionSheetItemId = null
                    }
                )
            }
        }
    }

    // Transfer queue sheet
    if (showQueueMenu) {
        val otherPlayers = players.filter { it.available && it.playerId != viewModel.selectedPlayerId }
            .sortedBy { it.displayName.lowercase() }

        ModalBottomSheet(
            sheetMaxWidth = SheetDefaults.maxWidth(),
            onDismissRequest = { showQueueMenu = false },
            sheetState = SheetDefaults.sheetState(),
            containerColor = SheetDefaults.containerColor()
        ) {
            Column(modifier = Modifier.padding(bottom = 24.dp)) {
                Column {
                    SheetDefaults.HeaderTitle(
                        text = "Transfer queue to",
                        modifier = Modifier.padding(
                            horizontal = SheetDefaults.HeaderHorizontalPadding,
                            vertical = SheetDefaults.HeaderVerticalPadding
                        )
                    )
                    HorizontalDivider(modifier = Modifier.padding(top = 6.dp, bottom = 4.dp))
                }
                otherPlayers.forEach { target ->
                    val isPlaying = target.state == PlaybackState.PLAYING
                    val iconTint = if (isPlaying) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    ListItem(
                        colors = SheetDefaults.listItemColors(),
                        headlineContent = {
                            PlayerNameWithBadge(
                                name = target.displayName,
                                isLocalPlayer = sendspinClientId != null && target.playerId == sendspinClientId
                            )
                        },
                        leadingContent = {
                            SoundWaveIcon(
                                isPlaying = isPlaying,
                                waveColor = iconTint
                            ) {
                                PlayerIcon(
                                    player = target,
                                    modifier = Modifier.size(32.dp),
                                    tint = iconTint
                                )
                            }
                        },
                        modifier = Modifier.clickable {
                            viewModel.transferQueue(target.playerId)
                            showQueueMenu = false
                        }
                    )
                }
            }
        }
    }

    // Save queue to playlist dialog
    if (showSaveQueueDialog) {
        val playlists by viewModel.playlists.collectAsStateWithLifecycle()

        net.asksakis.massdroidv2.ui.components.AddToPlaylistDialog(
            playlists = playlists,
            isLoading = false,
            addingToPlaylistId = null,
            onDismiss = { showSaveQueueDialog = false },
            onRetry = { viewModel.getPlaylists() },
            onPlaylistClick = { playlist ->
                viewModel.saveQueueToPlaylist(playlist)
                showSaveQueueDialog = false
            },
            onCreatePlaylist = { name ->
                viewModel.saveQueueToNewPlaylist(name)
                showSaveQueueDialog = false
            },
            suggestedName = viewModel.suggestedPlaylistName()
        )
    }
}

private fun <T> MutableList<T>.move(fromIndex: Int, toIndex: Int) {
    if (fromIndex == toIndex || fromIndex !in indices || toIndex !in indices) return
    val item = removeAt(fromIndex)
    add(toIndex, item)
}

/** Marks a song a Party guest added, in Music Assistant's words. */
@Composable
private fun PartyBadge(mark: PartyMark) {
    val (label, container, content) = when (mark) {
        PartyMark.GUEST -> Triple(
            "Guest",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
        PartyMark.BOOSTED -> Triple(
            "Boosted",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
    }
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = content,
        maxLines = 1,
        modifier = Modifier
            .clip(MaterialTheme.shapes.extraSmall)
            .background(container)
            .padding(horizontal = 6.dp, vertical = 1.dp)
    )
}

/**
 * Keeps scroll and fling momentum that reaches the top of a list inside the list, so that it
 * does not carry on into the sheet around it and close the sheet.
 *
 * The bottom sheet takes whatever downward scroll and fling the list leaves over. A drag that
 * starts with the list already at the top is meant for the sheet, and it still pulls the sheet
 * down. A drag or a fling that started lower in the list and reaches the top on the way stops
 * there: the listener was scrolling the list, and the sheet used to close under a finger that
 * only meant to reach the first track. Material 1.3 has no switch for the sheet's own drag,
 * so this sits on the list, between the list and the sheet.
 */
private class StopAtTopOfSheet(private val listState: LazyListState) : NestedScrollConnection {

    /** Whether the list was at the top when the current gesture's first finger went down. */
    private var startedAtTop = true

    val modifier: Modifier = Modifier
        .pointerInput(Unit) {
            awaitEachGesture {
                // The initial pass sees the touch before the rows do and consumes nothing,
                // so taps, the reorder handle and scrolling behave as before.
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                startedAtTop = !listState.canScrollBackward
            }
        }
        .nestedScroll(this)

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
        if (startedAtTop || available.y <= 0f) Offset.Zero else Offset(0f, available.y)

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
        if (startedAtTop || available.y <= 0f) Velocity.Zero else Velocity(0f, available.y)
}

/**
 * Chapter list for an audiobook (the queue's single item). Each row seeks to the
 * chapter start. The current chapter is highlighted with the primary color and the
 * shared EqualizerBars indicator (same pattern as the now-playing queue row); past
 * chapters are dimmed.
 */
@Composable
private fun ChapterList(
    chapters: List<net.asksakis.massdroidv2.domain.model.Chapter>,
    currentChapterIndex: Int,
    isPlaying: Boolean,
    onChapterClick: (net.asksakis.massdroidv2.domain.model.Chapter) -> Unit
) {
    val lazyListState = rememberLazyListState()
    var hasScrolled by remember { mutableStateOf(false) }
    LaunchedEffect(currentChapterIndex, chapters.size) {
        if (!hasScrolled && currentChapterIndex >= 0 && chapters.isNotEmpty()) {
            lazyListState.scrollToItem(currentChapterIndex.coerceIn(0, chapters.size - 1), scrollOffset = -200)
            hasScrolled = true
        }
    }
    val stopAtTop = remember(lazyListState) { StopAtTopOfSheet(lazyListState) }
    LazyColumn(
        state = lazyListState,
        modifier = Modifier
            .fillMaxSize()
            .then(stopAtTop.modifier)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        // Key by list index, not chapter.position: positions are not guaranteed unique
        // across providers and a collision crashes LazyColumn measure. Index is always unique.
        itemsIndexed(chapters, key = { index, _ -> index }) { index, chapter ->
            val isCurrent = index == currentChapterIndex
            val isPast = currentChapterIndex >= 0 && index < currentChapterIndex
            ListItem(
                colors = SheetDefaults.listItemColors(),
                modifier = Modifier
                    .clickable { onChapterClick(chapter) }
                    .then(if (isPast) Modifier.alpha(0.5f) else Modifier),
                leadingContent = {
                    Box(
                        modifier = Modifier.size(40.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isCurrent && isPlaying) {
                            net.asksakis.massdroidv2.ui.components.EqualizerBars(
                                modifier = Modifier.height(16.dp),
                                barWidth = 2.dp,
                                spacing = 1.dp,
                                barCount = 4,
                                bpm = 90
                            )
                        } else {
                            Text(
                                text = "${index + 1}",
                                style = MaterialTheme.typography.titleMedium,
                                color = if (isCurrent) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                },
                headlineContent = {
                    Text(
                        text = chapterDisplayName(chapter, index),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = if (isCurrent) MaterialTheme.colorScheme.primary else Color.Unspecified
                    )
                },
                supportingContent = {
                    Text(
                        text = formatPlaybackTime(chapter.start),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
        }
    }
}

@Composable
private fun QueueInfiniteScrollHandler(
    listState: LazyListState,
    itemCount: Int,
    onLoadMore: () -> Unit
) {
    LaunchedEffect(listState, itemCount) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .distinctUntilChanged()
            .collect { lastVisible ->
                if (itemCount > 0 && lastVisible >= itemCount - 5) {
                    onLoadMore()
                }
            }
    }
}

private fun chapterDisplayName(chapter: net.asksakis.massdroidv2.domain.model.Chapter, index: Int): String =
    chapter.displayName(index)

/** How a queue's source is described under its name. */
private fun sourceLabel(mediaType: MediaType): String = when (mediaType) {
    MediaType.PLAYLIST -> "Playlist"
    MediaType.ALBUM -> "Album"
    MediaType.ARTIST -> "Artist"
    MediaType.RADIO -> "Radio"
    MediaType.PODCAST -> "Podcast"
    MediaType.AUDIOBOOK -> "Audiobook"
    MediaType.GENRE -> "Genre"
    else -> "Queue"
}
