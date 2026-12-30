package net.asksakis.massdroidv2.ui.screens.library

import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import net.asksakis.massdroidv2.ui.util.formatPlaybackTime
import net.asksakis.massdroidv2.ui.components.TABLET_DETAIL_ART_FRACTION
import net.asksakis.massdroidv2.ui.components.TabletDetailArtMaxWidth
import net.asksakis.massdroidv2.ui.components.isTablet
import net.asksakis.massdroidv2.ui.components.MdIconButton
import net.asksakis.massdroidv2.ui.components.MdTextButton

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import net.asksakis.massdroidv2.ui.components.LocalMiniPlayerPadding
import net.asksakis.massdroidv2.ui.components.fadingEdges
import androidx.compose.foundation.combinedClickable
import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Nfc
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.PlaylistPlay
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.*
import net.asksakis.massdroidv2.ui.components.MdPullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.blocksArtist
import net.asksakis.massdroidv2.ui.components.ActionSheetItem
import net.asksakis.massdroidv2.ui.components.AddToPlaylistDialog
import net.asksakis.massdroidv2.ui.components.EqualizerBars
import net.asksakis.massdroidv2.ui.components.MediaActionSheet
import net.asksakis.massdroidv2.ui.components.MediaActionSheetExtraAction
import net.asksakis.massdroidv2.ui.components.RemoveFromLibraryDialog
import net.asksakis.massdroidv2.ui.components.icons.Bookshelf
import net.asksakis.massdroidv2.ui.components.SheetDefaults
import net.asksakis.massdroidv2.ui.components.formatAlbumTypeYear
import net.asksakis.massdroidv2.domain.nfc.NfcTagAction
import net.asksakis.massdroidv2.ui.nfc.NfcWriteChoice
import net.asksakis.massdroidv2.ui.nfc.NfcWriteSheet

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun AlbumDetailScreen(
    onBack: () -> Unit,
    onArtistClick: ((Artist) -> Unit)? = null,
    viewModel: AlbumDetailViewModel = hiltViewModel()
) {
    val album by viewModel.album.collectAsStateWithLifecycle()
    val tracks by viewModel.tracks.collectAsStateWithLifecycle()
    val albumName by viewModel.albumName.collectAsStateWithLifecycle()
    val isRefreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()
    val blockedArtistUris by viewModel.blockedArtistUris.collectAsStateWithLifecycle()
    val currentTrackUri by viewModel.currentTrackUri.collectAsStateWithLifecycle()
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val albumInLibrary by viewModel.albumInLibrary.collectAsStateWithLifecycle()

    // Sheets and dialogs keep only the track uri, so they survive rotation; the item is
    // rebuilt from the current track list and the sheet closes if the track is gone.
    var actionSheetUri by rememberSaveable { mutableStateOf<String?>(null) }
    var addToPlaylistTrackUri by rememberSaveable { mutableStateOf<String?>(null) }
    var showRemoveAlbumConfirm by rememberSaveable { mutableStateOf(false) }
    var pendingLibraryRemoveUri by rememberSaveable { mutableStateOf<String?>(null) }
    var showNfcWrite by rememberSaveable { mutableStateOf(false) }
    // Above the orientation branch, so the sheet survives the switch between layouts.
    var showPlaySheet by rememberSaveable { mutableStateOf(false) }
    fun trackSheetItem(uri: String?): ActionSheetItem? =
        uri?.let { wanted -> tracks.firstOrNull { it.uri == wanted }?.toActionSheetItem(album) }
    val actionSheetItem = trackSheetItem(actionSheetUri)
    val pendingLibraryRemove = trackSheetItem(pendingLibraryRemoveUri)
    // Offered only where there is a chip to write with.
    val context = androidx.compose.ui.platform.LocalContext.current
    val hasNfc = remember(context) {
        context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_NFC)
    }

    if (showNfcWrite) {
        album?.let { target ->
            NfcWriteSheet(
                choices = listOf(NfcWriteChoice(
                        action = NfcTagAction.PlayMedia(target.uri),
                        title = target.name,
                        detail = "Album",
                        tagLabel = target.name
                    )),
                onDismiss = { showNfcWrite = false }
            )
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = albumName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    MdIconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    MdIconButton(onClick = {
                        if (albumInLibrary) showRemoveAlbumConfirm = true
                        else viewModel.toggleAlbumLibrary()
                    }) {
                        Icon(
                            Icons.Default.Bookshelf,
                            contentDescription = if (albumInLibrary) "Remove from library" else "Add to library",
                            tint = if (albumInLibrary) MaterialTheme.colorScheme.primary
                                   else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    MdIconButton(onClick = { viewModel.toggleAlbumFavorite() }) {
                        Icon(
                            if (album?.favorite == true) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            contentDescription = "Toggle favorite",
                            tint = if (album?.favorite == true) MaterialTheme.colorScheme.error
                                   else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    // Gated on the album as well as the chip: tapping before the detail
                    // had arrived did nothing visible and then opened the sheet by itself
                    // the moment it did.
                    if (hasNfc && album != null) {
                        MdIconButton(onClick = { showNfcWrite = true }) {
                            Icon(
                                Icons.Default.Nfc,
                                contentDescription = "Write NFC tag",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                expandedHeight = 48.dp
            )
        }
    ) { paddingValues ->
        val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

        val refreshState = rememberPullToRefreshState()
        MdPullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = { viewModel.refresh() },
            state = refreshState,
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
        if (isLandscape) {
            Row(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .weight(0.4f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState())
                        .padding(
                            start = 16.dp,
                            top = 16.dp,
                            end = 16.dp,
                            bottom = LocalMiniPlayerPadding.current + 16.dp
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    AlbumHeader(
                        isLandscape = true,
                        album = album,
                        albumName = albumName,
                        tracks = tracks,
                        onArtistClick = onArtistClick,
                        viewModel = viewModel,
                        showActions = false,
                        onShowPlaySheet = { showPlaySheet = true }
                    )
                }
                LazyColumn(
                    modifier = Modifier
                        .weight(0.6f)
                        .fillMaxHeight(),
                    contentPadding = PaddingValues(bottom = LocalMiniPlayerPadding.current + 24.dp)
                ) {
                    item(key = "album-actions") {
                        AlbumPlayActions(
                            viewModel = viewModel,
                            onShowPlaySheet = { showPlaySheet = true },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.Start
                        )
                    }
                    itemsIndexed(tracks, key = { _, track -> track.uri }) { index, track ->
                        AlbumTrackItem(
                            track = track,
                            index = index,
                            isCurrent = track.uri == currentTrackUri,
                            isPlaying = isPlaying,
                            album = album,
                            onPlay = { viewModel.playTrack(track) },
                            onAction = { actionSheetUri = it.uri }
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().fadingEdges(),
                contentPadding = PaddingValues(bottom = LocalMiniPlayerPadding.current + 24.dp)
            ) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        AlbumHeader(
                            isLandscape = false,
                            album = album,
                            albumName = albumName,
                            tracks = tracks,
                            onArtistClick = onArtistClick,
                            viewModel = viewModel,
                            showActions = true,
                            onShowPlaySheet = { showPlaySheet = true }
                        )
                    }
                }
                itemsIndexed(tracks, key = { _, track -> track.uri }) { index, track ->
                    AlbumTrackItem(
                        track = track,
                        index = index,
                        isCurrent = track.uri == currentTrackUri,
                        isPlaying = isPlaying,
                        album = album,
                        onPlay = { viewModel.playTrack(track) },
                        onAction = { actionSheetUri = it.uri }
                    )
                }
            }
        }
        }
    }

    if (showPlaySheet) {
        AlbumPlaySheet(viewModel = viewModel, onDismiss = { showPlaySheet = false })
    }

    actionSheetItem?.let { target ->
        val players by viewModel.players.collectAsStateWithLifecycle()
        MediaActionSheet(
            title = target.title,
            subtitle = target.subtitle,
            imageUrl = target.imageUrl,
            players = players,
            selectedPlayerId = players.firstOrNull()?.playerId,
            favorite = target.favorite,
            artistBlocked = blockedArtistUris.blocksArtist(target.primaryArtistUri),
            onToggleFavorite = {
                viewModel.toggleFavorite(target.uri, target.mediaType, target.itemId, target.favorite)
            },
            onToggleArtistBlocked = target.primaryArtistUri?.let { uri ->
                { viewModel.toggleArtistBlocked(uri, target.primaryArtistName) }
            },
            inLibrary = target.inLibrary,
            onToggleLibrary = {
                if (target.inLibrary) {
                    pendingLibraryRemoveUri = target.uri
                } else {
                    viewModel.toggleLibrary(target.uri, target.mediaType, target.itemId, false)
                }
                actionSheetUri = null
            },
            extraActions = if (target.mediaType == MediaType.TRACK) listOf(
                MediaActionSheetExtraAction(
                    title = "Add to Playlist",
                    icon = { Icon(Icons.Default.PlaylistAdd, contentDescription = null) },
                    onClick = {
                        addToPlaylistTrackUri = target.uri
                        viewModel.loadEditablePlaylists(target.uri)
                        actionSheetUri = null
                    }
                )
            ) else emptyList(),
            onPlayNow = { viewModel.playUri(target.uri) },
            onPlayOnPlayer = { player -> viewModel.playOnPlayer(target.uri, player.playerId) },
            onPlayNext = { viewModel.enqueueNext(target.uri) },
            onAddToQueue = { viewModel.enqueue(target.uri) },
            onStartRadio = { viewModel.startRadio(target.uri) },
            onDismiss = { actionSheetUri = null }
        )
    }

    if (showRemoveAlbumConfirm) {
        RemoveFromLibraryDialog(
            itemTitle = albumName,
            onConfirm = { viewModel.toggleAlbumLibrary() },
            onDismiss = { showRemoveAlbumConfirm = false }
        )
    }

    pendingLibraryRemove?.let { target ->
        RemoveFromLibraryDialog(
            itemTitle = target.title,
            onConfirm = {
                viewModel.toggleLibrary(target.uri, target.mediaType, target.itemId, true)
            },
            onDismiss = { pendingLibraryRemoveUri = null }
        )
    }

    addToPlaylistTrackUri?.let { trackUri ->
        val editablePlaylists by viewModel.editablePlaylists.collectAsStateWithLifecycle()
        val isLoadingPlaylists by viewModel.isLoadingEditablePlaylists.collectAsStateWithLifecycle()
        val addingToPlaylistId by viewModel.addingToPlaylistId.collectAsStateWithLifecycle()
        val playlistContainsTrack by viewModel.playlistContainsTrack.collectAsStateWithLifecycle()
        AddToPlaylistDialog(
            playlists = editablePlaylists,
            isLoading = isLoadingPlaylists,
            addingToPlaylistId = addingToPlaylistId,
            onDismiss = { addToPlaylistTrackUri = null },
            onRetry = { viewModel.reloadEditablePlaylists() },
            onPlaylistClick = { playlist -> viewModel.addTrackToPlaylist(playlist, trackUri) },
            onCreatePlaylist = { name -> viewModel.createPlaylistAndAddTrack(name, trackUri) },
            onRemoveFromPlaylist = { playlist -> viewModel.removeTrackFromPlaylist(playlist, trackUri) },
            containsTrack = playlistContainsTrack,
            onPlaylistsVisible = viewModel::onPlaylistsVisible
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AlbumHeader(
    isLandscape: Boolean,
    album: Album?,
    albumName: String,
    tracks: List<Track>,
    onArtistClick: ((Artist) -> Unit)?,
    viewModel: AlbumDetailViewModel,
    showActions: Boolean,
    onShowPlaySheet: () -> Unit
) {
    val imageUrl = album?.imageUrl ?: tracks.firstOrNull()?.imageUrl
    val configuration = LocalConfiguration.current

    val artModifier = if (isLandscape && isTablet()) {
        Modifier.fillMaxWidth(TABLET_DETAIL_ART_FRACTION).widthIn(max = TabletDetailArtMaxWidth).aspectRatio(1f)
    } else if (isLandscape) {
        Modifier.widthIn(max = 120.dp).aspectRatio(1f)
    } else {
        val artSize = (configuration.screenWidthDp.dp * 0.52f)
            .coerceAtMost(configuration.screenHeightDp.dp * 0.24f)
            .coerceAtMost(220.dp)
            .coerceAtLeast(148.dp)
        Modifier.size(artSize)
    }

    AsyncImage(
        model = imageUrl,
        contentDescription = "Album art",
        modifier = artModifier.clip(MaterialTheme.shapes.medium),
        contentScale = ContentScale.Crop
    )
    Spacer(modifier = Modifier.height(16.dp))

    Text(
        text = albumName,
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold
    )

    val artistDisplayName = album?.artistNames?.ifBlank { null }
        ?: tracks.firstOrNull()?.artistNames?.ifBlank { null }
    val clickableArtist = album?.artists?.firstOrNull()
    if (artistDisplayName != null) {
        Spacer(modifier = Modifier.height(4.dp))
        if (clickableArtist != null && onArtistClick != null) {
            Text(
                text = artistDisplayName,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable { onArtistClick(clickableArtist) }
            )
        } else {
            Text(
                text = artistDisplayName,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    val metaParts = mutableListOf<String>()
    val typeYear = formatAlbumTypeYear(album?.albumType, album?.year)
    if (typeYear.isNotBlank()) metaParts.add(typeYear)
    val genres = album?.genres ?: emptyList()
    if (genres.isNotEmpty()) metaParts.add(genres.take(2).joinToString(", "))
    album?.label?.let { if (it.isNotBlank()) metaParts.add(it) }
    if (metaParts.isNotEmpty()) {
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = metaParts.joinToString(" \u00b7 "),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    val description = album?.description
    if (!description.isNullOrBlank()) {
        var expanded by remember { mutableStateOf(false) }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (expanded) Int.MAX_VALUE else 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.animateContentSize()
        )
        Text(
            text = if (expanded) "Show less" else "Show more",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .padding(top = 4.dp)
                .clickable { expanded = !expanded }
        )
    }

    if (showActions) {
        Spacer(modifier = Modifier.height(12.dp))
        AlbumPlayActions(viewModel = viewModel, onShowPlaySheet = onShowPlaySheet)
    }

    if (tracks.isNotEmpty()) {
        val totalSeconds = tracks.mapNotNull { it.duration }.sum()
        val durationText = if (totalSeconds > 0) formatPlaybackTime(totalSeconds) else null
        val infoParts = mutableListOf("${tracks.size} tracks")
        durationText?.let { infoParts.add(it) }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = infoParts.joinToString(" \u00b7 "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AlbumPlayActions(
    viewModel: AlbumDetailViewModel,
    onShowPlaySheet: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.Center
) {
    val sending by viewModel.sending.collectAsStateWithLifecycle()

    Row(
        modifier = modifier,
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = Alignment.CenterVertically
    ) {
        MdTextButton(
            onClick = { viewModel.playAll() },
            // Held while the server builds the queue, as on the playlist screen.
            enabled = !sending,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
        ) {
            if (sending) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = LocalContentColor.current
                )
            } else {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text("Play All")
        }
        MdTextButton(
            onClick = onShowPlaySheet,
            contentPadding = PaddingValues(horizontal = 8.dp)
        ) {
            Icon(Icons.Default.ArrowDropDown, contentDescription = "More options")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AlbumPlaySheet(
    viewModel: AlbumDetailViewModel,
    onDismiss: () -> Unit
) {
    val playSheetState = SheetDefaults.sheetState()
    ModalBottomSheet(
        sheetMaxWidth = SheetDefaults.maxWidth(),
        onDismissRequest = onDismiss,
        sheetState = playSheetState,
        containerColor = SheetDefaults.containerColor()
    ) {
        Column(modifier = Modifier.padding(bottom = 32.dp)) {
            ListItem(
                colors = SheetDefaults.listItemColors(),
                headlineContent = { Text("Play Next") },
                supportingContent = { Text("Insert after current track") },
                leadingContent = { Icon(Icons.Default.SkipNext, contentDescription = null) },
                modifier = Modifier.clickable {
                    onDismiss()
                    viewModel.playAllNext()
                }
            )
            ListItem(
                colors = SheetDefaults.listItemColors(),
                headlineContent = { Text("Add to Queue") },
                supportingContent = { Text("Add to end of queue") },
                leadingContent = { Icon(Icons.Default.QueueMusic, contentDescription = null) },
                modifier = Modifier.clickable {
                    onDismiss()
                    viewModel.addAllToQueue()
                }
            )
            ListItem(
                colors = SheetDefaults.listItemColors(),
                headlineContent = { Text("Replace Queue") },
                supportingContent = { Text("Replace queue without playing") },
                leadingContent = { Icon(Icons.Default.PlaylistPlay, contentDescription = null) },
                modifier = Modifier.clickable {
                    onDismiss()
                    viewModel.replaceQueue()
                }
            )
            ListItem(
                colors = SheetDefaults.listItemColors(),
                headlineContent = { Text("Start Radio") },
                supportingContent = { Text("Play similar tracks") },
                leadingContent = { Icon(Icons.Default.Radio, contentDescription = null) },
                modifier = Modifier.clickable {
                    onDismiss()
                    viewModel.startRadioAll()
                }
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumTrackItem(
    track: Track,
    index: Int,
    isCurrent: Boolean,
    isPlaying: Boolean,
    album: Album?,
    onPlay: () -> Unit,
    onAction: (ActionSheetItem) -> Unit
) {
    ListItem(
        headlineContent = {
            Text(
                track.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (isCurrent) MaterialTheme.colorScheme.primary else Color.Unspecified
            )
        },
        supportingContent = {
            Text(track.artistNames, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        leadingContent = {
            if (isCurrent && isPlaying) {
                EqualizerBars(modifier = Modifier.size(24.dp))
            } else {
                Text(
                    // The number on the sleeve, which on a release of several discs is not the
                    // position within the album: there the second disc starts again at one
                    // while the position keeps counting. Falls back to the position, and then
                    // to the row, when the server does not carry the number.
                    "${track.trackNumber?.takeIf { it > 0 }
                        ?: track.position?.takeIf { it > 0 }
                        ?: (index + 1)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isCurrent) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                track.duration?.let { dur ->
                    Text(
                        formatPlaybackTime(dur),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                MdIconButton(
                    onClick = {
                        onAction(
                            track.toActionSheetItem(album)
                        )
                    },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = "More actions",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        },
        modifier = Modifier
            .padding(horizontal = 8.dp)
            .combinedClickable(
                onClick = onPlay,
                onLongClick = {
                    onAction(
                        track.toActionSheetItem(album)
                    )
                }
            )
    )
}

private fun Track.toActionSheetItem(album: Album?) = ActionSheetItem(
    title = name,
    subtitle = artistNames,
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.TRACK,
    itemId = itemId,
    inLibrary = uri.startsWith("library://"),
    primaryArtistUri = artistUri ?: album?.artists?.firstOrNull()?.uri,
    primaryArtistName = trackFirstArtistName(this)
        .ifBlank { album?.artists?.firstOrNull()?.name ?: "Artist" }
)
