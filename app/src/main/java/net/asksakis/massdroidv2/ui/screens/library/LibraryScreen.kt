package net.asksakis.massdroidv2.ui.screens.library

import net.asksakis.massdroidv2.domain.recommendation.MediaUri
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import net.asksakis.massdroidv2.ui.components.MdSearchField
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import net.asksakis.massdroidv2.ui.components.MdIconButton
import net.asksakis.massdroidv2.ui.components.MdTextButton

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Nfc
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.*
import net.asksakis.massdroidv2.ui.components.MdPullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.domain.model.*
import net.asksakis.massdroidv2.domain.recommendation.blocksArtist
import net.asksakis.massdroidv2.ui.components.ActionSheetItem
import net.asksakis.massdroidv2.ui.components.formatAlbumTypeYear
import net.asksakis.massdroidv2.ui.components.AddToPlaylistDialog
import net.asksakis.massdroidv2.ui.components.AddToSmartPlaylistDialog
import net.asksakis.massdroidv2.ui.components.MediaActionSheet
import net.asksakis.massdroidv2.ui.components.MediaActionSheetExtraAction
import net.asksakis.massdroidv2.domain.nfc.NfcTagAction
import net.asksakis.massdroidv2.ui.nfc.NfcWriteChoice
import net.asksakis.massdroidv2.ui.nfc.NfcWriteSheet
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.ui.components.LocalProviderManifestCache
import net.asksakis.massdroidv2.ui.components.ProviderBadges
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.ui.components.LocalMiniPlayerPadding
import net.asksakis.massdroidv2.ui.components.fadingEdges
import net.asksakis.massdroidv2.ui.components.MediaItemGrid
import net.asksakis.massdroidv2.ui.components.MediaItemRow
import net.asksakis.massdroidv2.ui.components.RemoveFromLibraryDialog
import net.asksakis.massdroidv2.ui.components.SheetDefaults

private const val TAB_ARTISTS = 0
private const val TAB_ALBUMS = 1
private const val TAB_TRACKS = 2
private const val TAB_PLAYLISTS = 3
private const val TAB_RADIOS = 4
private const val TAB_AUDIOBOOKS = 5
private const val TAB_PODCASTS = 6
private const val TAB_BROWSE = 7

/**
 * Sort options offered per tab. Which ones a tab can ask the server for is a property of the
 * media type rather than of this screen, so the list comes from the domain model.
 */
private fun availableSortOptions(tab: Int): List<SortOption> =
    sortOptionsFor(LibraryTabKey.fromIndex(tab) ?: LibraryTabKey.ARTISTS)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    onArtistClick: (Artist) -> Unit,
    onAlbumClick: (Album) -> Unit,
    onPlaylistClick: (Playlist) -> Unit,
    onPodcastClick: (Podcast) -> Unit,
    viewModel: LibraryViewModel = hiltViewModel()
) {
    val selectedTab by viewModel.currentTab.collectAsStateWithLifecycle()
    val tabs = listOf("Artists", "Albums", "Tracks", "Playlists", "Radios", "Audiobooks", "Podcasts", "Browse")

    val artists by viewModel.artists.collectAsStateWithLifecycle()
    val albums by viewModel.albums.collectAsStateWithLifecycle()
    val tracks by viewModel.tracks.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val pinnedPlaylistUris by viewModel.pinnedPlaylistUris.collectAsStateWithLifecycle()
    val playlistTypeFilter by viewModel.playlistTypeFilter.collectAsStateWithLifecycle()
    val accountName by viewModel.accountName.collectAsStateWithLifecycle()
    val radios by viewModel.radios.collectAsStateWithLifecycle()
    val audiobooks by viewModel.audiobooks.collectAsStateWithLifecycle()
    val podcasts by viewModel.podcasts.collectAsStateWithLifecycle()
    val browseItems by viewModel.browseItems.collectAsStateWithLifecycle()
    val browsePath by viewModel.browsePath.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val isLoadingMore by viewModel.isLoadingMore.collectAsStateWithLifecycle()
    val isRefreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val sortOption by viewModel.sortOption.collectAsStateWithLifecycle()
    val displayMode by viewModel.displayMode.collectAsStateWithLifecycle()
    val displayModesByTab by viewModel.displayModesByTab.collectAsStateWithLifecycle()
    val sortDescending by viewModel.sortDescending.collectAsStateWithLifecycle()
    val favoritesOnly by viewModel.favoritesOnly.collectAsStateWithLifecycle()
    val albumArtistsOnly by viewModel.albumArtistsOnly.collectAsStateWithLifecycle()
    val albumTypes by viewModel.albumTypes.collectAsStateWithLifecycle()

    val selectedProviders by viewModel.selectedProviders.collectAsStateWithLifecycle()
    val providerCache = LocalProviderManifestCache.current
    val allMusicProviders by providerCache.musicProvidersFlow.collectAsStateWithLifecycle()
    val musicProviders = remember(allMusicProviders, selectedTab) {
        providerCache.musicProvidersForTab(selectedTab)
    }

    val settingsLoaded by viewModel.settingsLoaded.collectAsStateWithLifecycle()
    val blockedArtistUris by viewModel.blockedArtistUris.collectAsStateWithLifecycle()
    val smartPlaylistsAvailable by viewModel.smartPlaylistsAvailable.collectAsStateWithLifecycle()
    // Every message here answers something the listener did on this screen.
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        viewModel.error.collect { snackbarHostState.showSnackbar(it) }
    }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val isBrowseTab = selectedTab == TAB_BROWSE
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var showControlsSheet by rememberSaveable { mutableStateOf(false) }
    var landscapeSearchExpanded by remember { mutableStateOf(false) }

    // Single pager state shared by the tab chips and the content, so the chip highlight tracks the
    // swipe live (no jump-after-settle) and the chip row scrolls the active tab into view.
    val pagerScope = rememberCoroutineScope()
    val tabRowState = rememberLazyListState()
    val pagerState = rememberPagerState(
        initialPage = selectedTab.coerceIn(0, tabs.lastIndex),
        pageCount = { tabs.size }
    )
    LaunchedEffect(pagerState.currentPage) {
        // Only scroll the chip row when the active tab is off-screen or clipped; if it is already
        // fully visible, leave the row where it is (no pointless jump on every tab tap).
        val info = tabRowState.layoutInfo
        val chip = info.visibleItemsInfo.firstOrNull { it.index == pagerState.currentPage }
        val fullyVisible = chip != null &&
            chip.offset >= info.viewportStartOffset &&
            chip.offset + chip.size <= info.viewportEndOffset
        if (!fullyVisible) {
            tabRowState.animateScrollToItem(pagerState.currentPage)
        }
    }

    // Reload pending changes when screen becomes visible again
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                viewModel.onScreenVisible()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val context = androidx.compose.ui.platform.LocalContext.current

    // Action sheet state. Only the item's uri and the tab it was opened from are saved, so
    // the sheet and the dialogs it leads to survive rotation. The item is rebuilt from that
    // tab's list, and whatever is open closes if the item is no longer there.
    var sheetTab by rememberSaveable { mutableIntStateOf(TAB_ARTISTS) }
    var actionSheetUri by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingLibraryRemoveUri by rememberSaveable { mutableStateOf<String?>(null) }
    var showCreatePlaylistDialog by rememberSaveable { mutableStateOf(false) }
    var deletePlaylistUri by rememberSaveable { mutableStateOf<String?>(null) }
    var addToPlaylistTrackUri by rememberSaveable { mutableStateOf<String?>(null) }
    var nfcWriteUri by rememberSaveable { mutableStateOf<String?>(null) }
    fun sheetItem(uri: String?): ActionSheetItem? = uri?.let { wanted ->
        when (sheetTab) {
            TAB_ARTISTS -> artists.firstOrNull { it.uri == wanted }?.toActionSheetItem()
            TAB_ALBUMS -> albums.firstOrNull { it.uri == wanted }?.toActionSheetItem()
            TAB_TRACKS -> tracks.firstOrNull { it.uri == wanted }?.toActionSheetItem()
            TAB_PLAYLISTS -> playlists.firstOrNull { it.uri == wanted }?.toActionSheetItem()
            TAB_RADIOS -> radios.firstOrNull { it.uri == wanted }?.toActionSheetItem()
            TAB_AUDIOBOOKS -> audiobooks.firstOrNull { it.uri == wanted }?.toAudiobookSheetItem()
            TAB_PODCASTS -> podcasts.firstOrNull { it.uri == wanted }?.toActionSheetItem()
            TAB_BROWSE -> browseItems.firstOrNull { it.uri == wanted }?.toActionSheetItem()
            else -> null
        }
    }
    fun openActionSheet(tab: Int, item: ActionSheetItem?) {
        if (item == null) return
        sheetTab = tab
        actionSheetUri = item.uri
    }
    val actionSheetItem = sheetItem(actionSheetUri)
    val pendingLibraryRemove = sheetItem(pendingLibraryRemoveUri)
    val deletePlaylistTarget = sheetItem(deletePlaylistUri)
    val nfcWriteTarget = sheetItem(nfcWriteUri)
    // Offered only where there is a chip to write with, so the action does not appear on a
    // phone that can never carry it out.
    val hasNfc = remember(context) {
        context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_NFC)
    }

    val initConnectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    LaunchedEffect(selectedTab, settingsLoaded, initConnectionState) {
        if (!settingsLoaded) return@LaunchedEffect
        if (initConnectionState !is ConnectionState.Connected) return@LaunchedEffect
        when (selectedTab) {
            TAB_ARTISTS -> if (artists.isEmpty()) viewModel.loadArtists()
            TAB_ALBUMS -> if (albums.isEmpty()) viewModel.loadAlbums()
            TAB_TRACKS -> if (tracks.isEmpty()) viewModel.loadTracks()
            TAB_PLAYLISTS -> if (playlists.isEmpty()) viewModel.loadPlaylists()
            TAB_RADIOS -> if (radios.isEmpty()) viewModel.loadRadios()
            TAB_AUDIOBOOKS -> if (audiobooks.isEmpty()) viewModel.loadAudiobooks()
            TAB_PODCASTS -> if (podcasts.isEmpty()) viewModel.loadPodcasts()
            TAB_BROWSE -> if (browseItems.isEmpty()) viewModel.loadBrowse()
        }
        // Warm the neighbouring tabs so the next swipe shows content immediately.
        viewModel.preloadAdjacentTabs(selectedTab)
    }

    Column(modifier = Modifier.fillMaxSize().statusBarsPadding()) {
        if (isLandscape) {
            LibraryCompactHeader(
                searchExpanded = landscapeSearchExpanded,
                searchQuery = searchQuery,
                searchPlaceholder = when (selectedTab) {
                    TAB_ARTISTS -> "Search artists..."
                    TAB_ALBUMS -> "Search albums..."
                    TAB_TRACKS -> "Search tracks..."
                    TAB_PLAYLISTS -> "Search playlists..."
                    TAB_RADIOS -> "Search radios..."
                    TAB_AUDIOBOOKS -> "Search audiobooks..."
                    TAB_PODCASTS -> "Search podcasts..."
                    else -> "Search..."
                },
                onSearchChange = { viewModel.updateSearch(it) },
                onClearSearch = {
                    viewModel.updateSearch("")
                    landscapeSearchExpanded = false
                },
                onSearchIme = { focusManager.clearFocus() },
                onToggleSearch = { landscapeSearchExpanded = !landscapeSearchExpanded },
                onOpenControls = { showControlsSheet = true }
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MdSearchField(
                    value = searchQuery,
                    onValueChange = { viewModel.updateSearch(it) },
                    placeholder = when (selectedTab) {
                        TAB_ARTISTS -> "Search artists..."
                        TAB_ALBUMS -> "Search albums..."
                        TAB_TRACKS -> "Search tracks..."
                        TAB_PLAYLISTS -> "Search playlists..."
                        TAB_RADIOS -> "Search radios..."
                        TAB_AUDIOBOOKS -> "Search audiobooks..."
                        TAB_PODCASTS -> "Search podcasts..."
                        else -> "Search..."
                    },
                    onSearch = { focusManager.clearFocus() },
                    modifier = Modifier.weight(1f)
                )
                FilledTonalIconButton(
                    onClick = { showControlsSheet = true },
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(Icons.Default.Tune, contentDescription = "Library options")
                }
            }
        }

        LazyRow(
            state = tabRowState,
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(tabs) { index, title ->
                FilterChip(
                    selected = pagerState.currentPage == index,
                    onClick = { pagerScope.launch { pagerState.animateScrollToPage(index) } },
                    label = { Text(title) }
                )
            }
        }

        val isDisconnected = initConnectionState is ConnectionState.Disconnected ||
            initConnectionState is ConnectionState.Error
        if (isDisconnected && !isLoading) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Default.CloudOff,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text("Not connected to Music Assistant", style = MaterialTheme.typography.bodyLarge)
                }
            }
        } else {
            // A settled swipe (or chip tap) commits the tab: drives data load + persistence.
            LaunchedEffect(pagerState) {
                snapshotFlow { pagerState.settledPage }.collect { page ->
                    if (page != selectedTab) viewModel.setCurrentTab(page)
                }
            }
            // Spinner shows only over the active tab while its list is still empty; the pager stays
            // mounted across tab changes so transitions slide smoothly instead of flashing a spinner.
            val currentTabEmpty = when (selectedTab) {
                TAB_ARTISTS -> artists.isEmpty()
                TAB_ALBUMS -> albums.isEmpty()
                TAB_TRACKS -> tracks.isEmpty()
                TAB_PLAYLISTS -> playlists.isEmpty()
                TAB_RADIOS -> radios.isEmpty()
                TAB_AUDIOBOOKS -> audiobooks.isEmpty()
                TAB_PODCASTS -> podcasts.isEmpty()
                TAB_BROWSE -> browseItems.isEmpty()
                else -> false
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                key = { it },
                beyondViewportPageCount = 1
            ) { page ->
                // Each page renders with its own display mode (defaults differ per tab), so the
                // destination layout is correct mid-swipe and never flips after the page settles.
                val pageMode = displayModesByTab[page]
                    ?: LibraryTabKey.fromIndex(page)?.defaultDisplayMode
                    ?: LibraryDisplayMode.LIST
                @OptIn(ExperimentalMaterial3Api::class)
                val refreshState = rememberPullToRefreshState()
                val refreshingHere = isRefreshing && page == selectedTab
                MdPullToRefreshBox(
                    isRefreshing = refreshingHere,
                    onRefresh = { viewModel.refresh() },
                    state = refreshState,
                    modifier = Modifier.fillMaxSize()
                ) {
                    when (page) {
                        TAB_ARTISTS -> MediaList(
                            items = artists,
                            displayMode = pageMode,
                            isLoadingMore = isLoadingMore && page == selectedTab,
                            onLoadMore = { viewModel.loadMoreArtists() },
                            key = { it.uri },
                            title = { it.name },
                            subtitle = { "" },
                            imageUrl = { it.imageUrl },
                            favorite = { it.favorite },
                            onClick = { onArtistClick(it) },
                            onLongClick = { openActionSheet(page, it.toActionSheetItem()) },
                            onPlayClick = { if (!blockedArtistUris.blocksArtist(it.uri)) viewModel.quickPlay(it.uri) },
                            isBlocked = { blockedArtistUris.blocksArtist(it.uri) },
                            providerDomains = { it.providerDomains }
                        )
                        TAB_ALBUMS -> MediaList(
                            items = albums,
                            displayMode = pageMode,
                            isLoadingMore = isLoadingMore && page == selectedTab,
                            onLoadMore = { viewModel.loadMoreAlbums() },
                            key = { it.uri },
                            title = { it.name },
                            subtitle = {
                                formatAlbumTypeYear(it.albumType, it.year).ifBlank { it.artistNames }
                            },
                            imageUrl = { it.imageUrl },
                            favorite = { it.favorite },
                            onClick = { onAlbumClick(it) },
                            onLongClick = { openActionSheet(page, it.toActionSheetItem()) },
                            onPlayClick = { album ->
                                val artistUri = album.artists.firstOrNull()?.uri
                                if (!blockedArtistUris.blocksArtist(artistUri)) viewModel.quickPlay(album.uri)
                            },
                            providerDomains = { it.providerDomains }
                        )
                        TAB_TRACKS -> MediaList(
                            items = tracks,
                            displayMode = pageMode,
                            isLoadingMore = isLoadingMore && page == selectedTab,
                            onLoadMore = { viewModel.loadMoreTracks() },
                            key = { it.uri },
                            title = { it.name },
                            subtitle = { "${it.artistNames} - ${it.albumName}".trimEnd(' ', '-') },
                            imageUrl = { it.imageUrl },
                            favorite = { it.favorite },
                            onClick = { track ->
                                val albumItemId = track.albumItemId
                                val albumProvider = track.albumProvider
                                if (albumItemId != null && albumProvider != null) {
                                    onAlbumClick(Album(itemId = albumItemId, provider = albumProvider, name = track.albumName, uri = ""))
                                } else {
                                    viewModel.playTrack(track)
                                }
                            },
                            onLongClick = { openActionSheet(page, it.toActionSheetItem()) },
                            onPlayClick = { viewModel.quickPlay(it.uri) },
                            providerDomains = { it.providerDomains }
                        )
                        TAB_PLAYLISTS -> Box(modifier = Modifier.fillMaxSize()) {
                            // Pinned first, in their own group, then everything else in
                            // whatever order the tab is sorted by. A pin for a playlist
                            // that is not here (deleted elsewhere, provider down) simply
                            // draws nothing.
                            // Remembered: this runs in the composition of a pager page, and
                            // after an exhaustive load the list can hold thousands, so two
                            // filters per recomposition is a cost a scrolling tab pays for
                            // nothing.
                            val (pinned, rest) = remember(playlists, pinnedPlaylistUris) {
                                playlists.partition { it.uri in pinnedPlaylistUris }
                            }
                            MediaList(
                                items = playlists,
                                groups = if (pinned.isEmpty()) {
                                    null
                                } else {
                                    listOf(
                                        MediaListGroup("Pinned", pinned),
                                        MediaListGroup("All playlists", rest)
                                    )
                                },
                                typeIcon = { p ->
                                    Icons.Default.AutoAwesome.takeIf { p.isDynamic }
                                },
                                typeIconDescription = "Rebuilt on play",
                                displayMode = pageMode,
                                isLoadingMore = isLoadingMore && page == selectedTab,
                                onLoadMore = { viewModel.loadMorePlaylists() },
                                key = { it.uri },
                                title = { it.name },
                                // Only when someone else made it: a listener's own name on
                                // every row of their own library says nothing.
                                subtitle = { p ->
                                    p.owner.takeIf {
                                        it.isNotBlank() && !it.equals(accountName, ignoreCase = true)
                                    }.orEmpty()
                                },
                                imageUrl = { it.imageUrl },
                                favorite = { it.favorite },
                                onClick = { onPlaylistClick(it) },
                                onLongClick = { openActionSheet(page, it.toActionSheetItem()) },
                                onPlayClick = { viewModel.quickPlay(it.uri) },
                                providerDomains = { it.providerDomains }
                            )
                            FloatingActionButton(
                                onClick = { showCreatePlaylistDialog = true },
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(16.dp),
                                containerColor = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Icon(Icons.Default.Add, contentDescription = "New Playlist")
                            }
                        }
                        TAB_RADIOS -> MediaList(
                            items = radios,
                            displayMode = pageMode,
                            isLoadingMore = isLoadingMore && page == selectedTab,
                            onLoadMore = { viewModel.loadMoreRadios() },
                            key = { it.uri },
                            title = { it.name },
                            subtitle = { "" },
                            imageUrl = { it.imageUrl },
                            favorite = { it.favorite },
                            onClick = { viewModel.quickPlay(it.uri) },
                            onLongClick = { openActionSheet(page, it.toActionSheetItem()) },
                            onPlayClick = { viewModel.quickPlay(it.uri) },
                            providerDomains = { it.providerDomains }
                        )
                        TAB_AUDIOBOOKS -> MediaList(
                            items = audiobooks,
                            displayMode = pageMode,
                            isLoadingMore = isLoadingMore && page == selectedTab,
                            onLoadMore = { viewModel.loadMoreAudiobooks() },
                            key = { it.uri },
                            title = { it.name },
                            subtitle = { it.authors.joinToString(", ") },
                            imageUrl = { it.imageUrl },
                            favorite = { it.favorite },
                            onClick = { viewModel.quickPlay(it.uri) },
                            onLongClick = { openActionSheet(page, it.toAudiobookSheetItem()) },
                            onPlayClick = { viewModel.quickPlay(it.uri) },
                            providerDomains = { it.providerDomains }
                        )
                        TAB_PODCASTS -> MediaList(
                            items = podcasts,
                            displayMode = pageMode,
                            isLoadingMore = isLoadingMore && page == selectedTab,
                            onLoadMore = { viewModel.loadMorePodcasts() },
                            key = { it.uri },
                            title = { it.name },
                            subtitle = { it.publisher ?: "" },
                            imageUrl = { it.imageUrl },
                            favorite = { it.favorite },
                            onClick = { onPodcastClick(it) },
                            onLongClick = { openActionSheet(page, it.toActionSheetItem()) },
                            onPlayClick = { onPodcastClick(it) },
                            providerDomains = { it.providerDomains }
                        )
                        TAB_BROWSE -> BrowseList(
                            items = browseItems,
                            isLoading = isLoading,
                            browsePath = browsePath,
                            onFolderClick = { viewModel.browseTo(it.path ?: it.uri) },
                            onItemClick = { item ->
                                when (item.mediaType) {
                                    "artist" -> onArtistClick(Artist(
                                        itemId = item.itemId, provider = item.provider,
                                        name = item.name, uri = item.uri, imageUrl = item.imageUrl
                                    ))
                                    "album" -> onAlbumClick(Album(
                                        itemId = item.itemId, provider = item.provider,
                                        name = item.name, uri = item.uri, imageUrl = item.imageUrl
                                    ))
                                    "playlist" -> onPlaylistClick(Playlist(
                                        itemId = item.itemId, provider = item.provider,
                                        name = item.name, uri = item.uri, imageUrl = item.imageUrl
                                    ))
                                    else -> viewModel.quickPlay(item.uri)
                                }
                            },
                            onPlayClick = { viewModel.quickPlay(it.uri) },
                            onPlayFolder = { viewModel.playBrowseFolder(it) },
                            onLongClick = { openActionSheet(page, it.toActionSheetItem()) },
                            onBack = { viewModel.browseBack() }
                        )
                    }
                }
            }
            if (isLoading && !isRefreshing && currentTabEmpty) {
                Box(modifier = Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            SnackbarHost(
                snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = LocalMiniPlayerPadding.current)
            )
            }
        }
    }

    // Action sheet
    actionSheetItem?.let { target ->
        val isRadio = target.mediaType == MediaType.RADIO
            val isPlaylist = target.mediaType == MediaType.PLAYLIST
        val players by viewModel.players.collectAsStateWithLifecycle()
        // Library tracks and artists only; a seed must be an item the server can resolve.
        val seedKind = when {
            !smartPlaylistsAvailable -> null
            sheetTab == TAB_TRACKS && target.mediaType == MediaType.TRACK -> SmartPlaylistSeedKind.TRACK
            sheetTab == TAB_ARTISTS && target.mediaType == MediaType.ARTIST -> SmartPlaylistSeedKind.ARTIST
            else -> null
        }
        val smartPlaylistActions = seedKind?.let { kind ->
            listOf(
                MediaActionSheetExtraAction(
                    title = "Add to Smart Playlist",
                    icon = { Icon(Icons.Default.AutoAwesome, contentDescription = null) },
                    onClick = {
                        viewModel.openSmartPlaylistPicker(SmartPlaylistSeed(kind, target.uri, target.title))
                        actionSheetUri = null
                    }
                )
            )
        }.orEmpty()
        // Only whole containers are worth a tag. A single track played from one would be a
        // queue of one, and a radio or an artist is not what a tap is meant to start.
        val nfcActions = if (hasNfc && (target.mediaType == MediaType.ALBUM || isPlaylist)) {
            listOf(
                MediaActionSheetExtraAction(
                    title = "Write NFC tag",
                    icon = { Icon(Icons.Default.Nfc, contentDescription = null) },
                    onClick = {
                        nfcWriteUri = target.uri
                        actionSheetUri = null
                    }
                )
            )
        } else {
            emptyList()
        }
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
            onViewInfo = when (target.mediaType) {
                MediaType.ARTIST -> {
                    { onArtistClick(Artist(
                        itemId = target.itemId,
                        provider = target.uri.substringBefore("://"),
                        name = target.title,
                        uri = target.uri,
                        imageUrl = target.imageUrl
                    )) }
                }
                MediaType.ALBUM -> {
                    { onAlbumClick(Album(
                        itemId = target.itemId,
                        provider = target.uri.substringBefore("://"),
                        name = target.title,
                        uri = target.uri,
                        imageUrl = target.imageUrl,
                        artistNames = target.subtitle
                    )) }
                }
                MediaType.TRACK -> target.primaryArtistUri?.let { artistUri ->
                    {
                        val ref = MediaUri.parse(artistUri)
                        onArtistClick(Artist(
                            itemId = ref?.itemId.orEmpty(),
                            provider = ref?.provider.orEmpty(),
                            name = target.primaryArtistName.orEmpty(),
                            uri = artistUri
                        ))
                    }
                }
                MediaType.PLAYLIST -> {
                    { onPlaylistClick(Playlist(
                        itemId = target.itemId,
                        provider = target.uri.substringBefore("://"),
                        name = target.title,
                        uri = target.uri,
                        imageUrl = target.imageUrl
                    )) }
                }
                else -> null
            },
            inLibrary = target.inLibrary,
            onToggleLibrary = if (isPlaylist) null else {
                {
                    if (isRadio && !target.inLibrary) {
                        viewModel.addRadioToLibrary(
                            Radio(
                                itemId = target.itemId,
                                provider = target.uri.substringBefore("://"),
                                name = target.title,
                                uri = target.uri,
                                imageUrl = target.imageUrl,
                                inLibrary = false
                            )
                        )
                    } else {
                        pendingLibraryRemoveUri = target.uri
                    }
                    actionSheetUri = null
                }
            },
            extraActions = when (target.mediaType) {
                MediaType.TRACK -> listOf(
                    MediaActionSheetExtraAction(
                        title = "Add to Playlist",
                        icon = { Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null) },
                        onClick = {
                            addToPlaylistTrackUri = target.uri
                            viewModel.loadEditablePlaylists(target.uri)
                            actionSheetUri = null
                        }
                    )
                )
                MediaType.PLAYLIST -> {
                    val isPinned = target.uri in pinnedPlaylistUris
                    listOf(
                        MediaActionSheetExtraAction(
                            title = if (isPinned) "Unpin" else "Pin to top",
                            icon = {
                                Icon(
                                    if (isPinned) Icons.Default.PushPin else Icons.Outlined.PushPin,
                                    contentDescription = null
                                )
                            },
                            onClick = {
                                viewModel.setPlaylistPinned(target.uri, !isPinned)
                                actionSheetUri = null
                            }
                        )
                    )
                }
                else -> emptyList()
            } + smartPlaylistActions + nfcActions,
            onPlayNow = { viewModel.playUri(target.uri) },
            onPlayOnPlayer = { player -> viewModel.playOnPlayer(target.uri, player.playerId) },
            onPlayNext = { viewModel.enqueueNext(target.uri) },
            onAddToQueue = { viewModel.enqueue(target.uri) },
            onStartRadio = if (isRadio) null else {
                { viewModel.startRadio(target.uri) }
            },
            onDelete = if (isPlaylist) {
                {
                    deletePlaylistUri = target.uri
                    actionSheetUri = null
                }
            } else null,
            onDismiss = { actionSheetUri = null }
        )
    }

    nfcWriteTarget?.let { target ->
        NfcWriteSheet(
            choices = listOf(
                NfcWriteChoice(
                    action = NfcTagAction.PlayMedia(target.uri),
                    title = target.title,
                    detail = nfcKindOf(target.mediaType),
                    tagLabel = target.title
                )
            ),
            onDismiss = { nfcWriteUri = null }
        )
    }

    addToPlaylistTrackUri?.let { trackUri ->
        val editablePlaylists by viewModel.editablePlaylists.collectAsStateWithLifecycle()
        val isLoadingEditablePlaylists by viewModel.isLoadingEditablePlaylists.collectAsStateWithLifecycle()
        val addingToPlaylistId by viewModel.addingToPlaylistId.collectAsStateWithLifecycle()
        val playlistContainsTrack by viewModel.playlistContainsTrack.collectAsStateWithLifecycle()
        AddToPlaylistDialog(
            playlists = editablePlaylists,
            isLoading = isLoadingEditablePlaylists,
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

    val smartPlaylistSeed by viewModel.smartPlaylistSeed.collectAsStateWithLifecycle()
    if (smartPlaylistSeed != null) {
        val smartPlaylists by viewModel.smartPlaylists.collectAsStateWithLifecycle()
        val isLoadingSmartPlaylists by viewModel.isLoadingSmartPlaylists.collectAsStateWithLifecycle()
        val smartPlaylistPendingId by viewModel.smartPlaylistPendingId.collectAsStateWithLifecycle()
        AddToSmartPlaylistDialog(
            playlists = smartPlaylists,
            isLoading = isLoadingSmartPlaylists,
            pendingPlaylistId = smartPlaylistPendingId,
            suggestedName = "",
            onDismiss = viewModel::closeSmartPlaylistPicker,
            onRetry = viewModel::reloadSmartPlaylists,
            onPlaylistClick = viewModel::addSeedToSmartPlaylist,
            onCreatePlaylist = viewModel::createSmartPlaylist
        )
    }

    pendingLibraryRemove?.let { target ->
        RemoveFromLibraryDialog(
            itemTitle = target.title,
            onConfirm = {
                viewModel.removeFromLibrary(target.mediaType, target.itemId, target.uri)
            },
            onDismiss = { pendingLibraryRemoveUri = null }
        )
    }

    deletePlaylistTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deletePlaylistUri = null },
            title = { Text("Delete Playlist") },
            text = { Text("Delete \"${target.title}\"?") },
            confirmButton = {
                MdTextButton(onClick = {
                    viewModel.removeFromLibrary(MediaType.PLAYLIST, target.itemId, target.uri)
                    deletePlaylistUri = null
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                MdTextButton(onClick = { deletePlaylistUri = null }) { Text("Cancel") }
            }
        )
    }

    if (showCreatePlaylistDialog) {
        var playlistName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreatePlaylistDialog = false },
            title = { Text("New Playlist") },
            text = {
                OutlinedTextField(
                    value = playlistName,
                    onValueChange = { playlistName = it },
                    placeholder = { Text("Playlist name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                MdTextButton(
                    onClick = {
                        if (playlistName.isNotBlank()) {
                            viewModel.createPlaylist(playlistName.trim())
                            showCreatePlaylistDialog = false
                        }
                    },
                    enabled = playlistName.isNotBlank()
                ) { Text("Create") }
            },
            dismissButton = {
                MdTextButton(onClick = { showCreatePlaylistDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showControlsSheet) {
        LibraryControlsSheet(
            isBrowseTab = isBrowseTab,
            sortOptions = availableSortOptions(selectedTab),
            musicProviders = musicProviders,
            selectedProviders = selectedProviders,
            providerCache = providerCache,
            sortOption = sortOption,
            sortDescending = sortDescending,
            favoritesOnly = favoritesOnly,
            displayMode = displayMode,
            // Only the Playlists tab has a type to filter by; null hides the whole group.
            playlistTypeFilter = playlistTypeFilter.takeIf { selectedTab == TAB_PLAYLISTS },
            onPlaylistTypeSelect = { viewModel.setPlaylistTypeFilter(it) },
            // The album-artist filter belongs to Artists and the album types to Albums.
            albumArtistsOnly = albumArtistsOnly.takeIf { selectedTab == TAB_ARTISTS },
            onToggleAlbumArtistsOnly = { viewModel.toggleAlbumArtistsOnly() },
            albumTypes = albumTypes.takeIf { selectedTab == TAB_ALBUMS },
            onToggleAlbumType = { viewModel.toggleAlbumType(it) },
            onToggleProvider = { viewModel.toggleProviderFilter(it) },
            onClearProviders = { viewModel.clearProviderFilter() },
            onSortSelect = { viewModel.updateSort(it) },
            onToggleSortDirection = { viewModel.toggleSortDirection() },
            onToggleFavorites = { viewModel.toggleFavoritesFilter() },
            onToggleDisplayMode = { viewModel.toggleLibraryDisplayMode() },
            onDismiss = { showControlsSheet = false }
        )
    }
}

@Composable
private fun LibraryCompactHeader(
    searchExpanded: Boolean,
    searchQuery: String,
    searchPlaceholder: String,
    onSearchChange: (String) -> Unit,
    onClearSearch: () -> Unit,
    onSearchIme: () -> Unit,
    onToggleSearch: () -> Unit,
    onOpenControls: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, top = 6.dp, end = 12.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Persistent search in landscape
        MdSearchField(
            value = searchQuery,
            onValueChange = onSearchChange,
            placeholder = searchPlaceholder,
            onSearch = { onSearchIme() },
            modifier = Modifier.weight(1f)
        )
        FilledTonalIconButton(
            onClick = onOpenControls,
            modifier = Modifier.size(38.dp)
        ) {
            Icon(Icons.Default.Tune, contentDescription = "Library options")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun LibraryControlsSheet(
    isBrowseTab: Boolean,
    sortOptions: List<SortOption>,
    musicProviders: List<net.asksakis.massdroidv2.data.provider.MusicProvider>,
    selectedProviders: Set<String>,
    providerCache: net.asksakis.massdroidv2.data.provider.ProviderManifestCache,
    sortOption: SortOption,
    sortDescending: Boolean,
    favoritesOnly: Boolean,
    playlistTypeFilter: PlaylistTypeFilter?,
    onPlaylistTypeSelect: (PlaylistTypeFilter) -> Unit,
    albumArtistsOnly: Boolean?,
    onToggleAlbumArtistsOnly: () -> Unit,
    albumTypes: Set<AlbumType>?,
    onToggleAlbumType: (AlbumType) -> Unit,
    displayMode: LibraryDisplayMode,
    onToggleProvider: (String) -> Unit,
    onClearProviders: () -> Unit,
    onSortSelect: (SortOption) -> Unit,
    onToggleSortDirection: () -> Unit,
    onToggleFavorites: () -> Unit,
    onToggleDisplayMode: () -> Unit,
    onDismiss: () -> Unit
) {
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = SheetDefaults.sheetState(),
        sheetMaxWidth = SheetDefaults.maxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Text(
                text = "Library options",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Sort",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SortDropdown(
                        selected = sortOption,
                        onSelect = onSortSelect,
                        options = sortOptions
                    )
                    // Random has no reverse on the server, so a direction would mean nothing.
                    if (sortOption.reversible) {
                        FilterChip(
                            selected = sortDescending,
                            onClick = onToggleSortDirection,
                            label = { Text("Descending") }
                        )
                    }
                }
            }

            if (!isBrowseTab) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Display",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = displayMode == LibraryDisplayMode.LIST,
                            onClick = { if (displayMode != LibraryDisplayMode.LIST) onToggleDisplayMode() },
                            label = { Text("List") }
                        )
                        FilterChip(
                            selected = displayMode == LibraryDisplayMode.GRID,
                            onClick = { if (displayMode != LibraryDisplayMode.GRID) onToggleDisplayMode() },
                            label = { Text("Grid") }
                        )
                    }
                    // Favorites filter is library-only (the Browse folder tree has no favorites).
                    if (!isBrowseTab) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilterChip(
                                selected = favoritesOnly,
                                onClick = onToggleFavorites,
                                label = { Text("Favorites only") }
                            )
                            albumArtistsOnly?.let { selected ->
                                FilterChip(
                                    selected = selected,
                                    onClick = onToggleAlbumArtistsOnly,
                                    label = { Text("Album artists only") }
                                )
                            }
                        }
                    }
                }
            }

            playlistTypeFilter?.let { selectedType ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Playlist type",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PlaylistTypeFilter.entries.forEach { type ->
                            FilterChip(
                                selected = selectedType == type,
                                onClick = { onPlaylistTypeSelect(type) },
                                label = { Text(type.label) }
                            )
                        }
                    }
                    Text(
                        "Smart playlists are rebuilt by the server each time they play.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            albumTypes?.let { selectedTypes ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Album types",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        AlbumType.entries.forEach { type ->
                            FilterChip(
                                selected = type in selectedTypes,
                                onClick = { onToggleAlbumType(type) },
                                label = { Text(type.label) }
                            )
                        }
                    }
                    Text(
                        "With none chosen, every album shows.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (!isBrowseTab && musicProviders.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Providers",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    ProviderFilterDropdown(
                        providers = musicProviders,
                        selectedIds = selectedProviders,
                        cache = providerCache,
                        onToggle = onToggleProvider,
                        onClear = onClearProviders
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun SortDropdown(
    selected: SortOption,
    onSelect: (SortOption) -> Unit,
    options: List<SortOption> = SortOption.entries
) {
    var expanded by remember { mutableStateOf(false) }

    Box {
        FilterChip(
            selected = true,
            onClick = { expanded = true },
            label = { Text(selected.label) },
            leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = null, modifier = Modifier.size(18.dp)) }
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label) },
                    onClick = {
                        onSelect(option)
                        expanded = false
                    },
                    trailingIcon = {
                        if (option == selected) {
                            Icon(Icons.Default.Check, contentDescription = null)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun ProviderFilterDropdown(
    providers: List<net.asksakis.massdroidv2.data.provider.MusicProvider>,
    selectedIds: Set<String>,
    cache: net.asksakis.massdroidv2.data.provider.ProviderManifestCache,
    onToggle: (String) -> Unit,
    onClear: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val hasFilter = selectedIds.isNotEmpty()
    val dark = androidx.compose.foundation.isSystemInDarkTheme()

    Box {
        FilterChip(
            selected = hasFilter,
            onClick = { expanded = true },
            label = {
                Text(
                    if (hasFilter) "${selectedIds.size} selected" else "All providers"
                )
            },
            leadingIcon = {
                Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (hasFilter) {
                DropdownMenuItem(
                    text = { Text("Show all") },
                    onClick = {
                        onClear()
                        expanded = false
                    }
                )
                HorizontalDivider()
            }
            providers.forEach { provider ->
                val isSelected = provider.instanceId in selectedIds
                DropdownMenuItem(
                    text = { Text(provider.name) },
                    onClick = { onToggle(provider.instanceId) },
                    leadingIcon = {
                        ProviderBadges(
                            providerDomains = listOf(provider.domain),
                            cache = cache,
                            iconSize = 20.dp,
                            maxIcons = 1
                        )
                    },
                    trailingIcon = {
                        if (isSelected) {
                            Icon(Icons.Default.Check, contentDescription = null)
                        }
                    }
                )
            }
        }
    }
}

/**
 * A labelled run of items inside a [MediaList], for a tab that shows more than one group.
 * A null [label] draws no header, which is how the ungrouped case is expressed.
 */
private data class MediaListGroup<T>(val label: String?, val items: List<T>)

@Composable
private fun GroupHeader(label: String) {
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)
    )
}

@Composable
private fun <T> MediaList(
    items: List<T>,
    displayMode: LibraryDisplayMode,
    isLoadingMore: Boolean,
    onLoadMore: () -> Unit,
    key: (T) -> Any,
    title: (T) -> String,
    subtitle: (T) -> String,
    imageUrl: (T) -> String?,
    favorite: (T) -> Boolean = { false },
    onClick: (T) -> Unit,
    onLongClick: (T) -> Unit,
    onMoreClick: ((T) -> Unit)? = null,
    onPlayClick: ((T) -> Unit)? = null,
    isBlocked: (T) -> Boolean = { false },
    providerDomains: (T) -> List<String> = { emptyList() },
    typeIcon: (T) -> androidx.compose.ui.graphics.vector.ImageVector? = { null },
    typeIconDescription: String? = null,
    /**
     * Groups to draw instead of one flat list, in order, each with an optional header.
     * Null keeps the flat behaviour every other tab uses.
     */
    groups: List<MediaListGroup<T>>? = null
) {
    val providerCache = LocalProviderManifestCache.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val sections = groups ?: listOf(MediaListGroup(null, items))
    // The handlers compare a LAYOUT index against this count, and a header occupies a slot
    // in the layout without being an item, so the headers have to be counted too. Without
    // this, load-more fires one slot early per header present.
    val slotCount = items.size + sections.count { it.label != null }
    when (displayMode) {
        LibraryDisplayMode.LIST -> {
            val listState = rememberLazyListState()
            InfiniteListHandler(listState, slotCount, threshold = 5, onLoadMore = onLoadMore)
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize().fadingEdges(), contentPadding = PaddingValues(bottom = LocalMiniPlayerPadding.current)) {
                sections.forEach { section ->
                section.label?.let { label ->
                    item(key = "header_$label") { GroupHeader(label) }
                }
                items(
                    items = section.items,
                    // The URI, unprefixed. Groups are a partition of one list, so a key
                    // cannot repeat, and prefixing it with the group would change every
                    // row's identity the moment something is pinned: the list would then
                    // dispose and rebuild every visible row and lose the scroll anchor.
                    key = { key(it) },
                    contentType = { "library_list_item" }
                ) { item ->
                    MediaItemRow(
                        title = title(item),
                        subtitle = subtitle(item),
                        imageUrl = imageUrl(item),
                        onClick = { onClick(item) },
                        favorite = favorite(item),
                        onLongClick = { onLongClick(item) },
                        onMoreClick = onMoreClick?.let { { it(item) } },
                        onPlayClick = onPlayClick?.let { { it(item) } },
                        isBlocked = isBlocked(item),
                        providerDomains = providerDomains(item),
                        providerCache = providerCache,
                        typeIcon = typeIcon(item),
                        typeIconDescription = typeIconDescription
                    )
                }
                }
                if (isLoadingMore) {
                    item { LoadingIndicator() }
                }
            }
        }
        LibraryDisplayMode.GRID -> {
            val gridState = rememberLazyGridState()
            InfiniteGridHandler(gridState, slotCount, threshold = 6, onLoadMore = onLoadMore)
            LazyVerticalGrid(
                state = gridState,
                modifier = Modifier.fillMaxSize().fadingEdges(),
                // Sized to match Discover's cards. Adaptive cannot hit an exact width, so
                // the minimum picks the column count: 90dp gives four columns of about
                // 93dp upright, where 120dp gave three of 127dp, and 76dp gives nine of
                // about 82dp in landscape.
                columns = GridCells.Adaptive(minSize = if (isLandscape) 76.dp else 90.dp),
                contentPadding = PaddingValues(start = 8.dp, top = 8.dp, end = 8.dp, bottom = LocalMiniPlayerPadding.current),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                sections.forEach { section ->
                section.label?.let { label ->
                    item(key = "header_$label", span = { GridItemSpan(maxLineSpan) }) {
                        GroupHeader(label)
                    }
                }
                items(
                    items = section.items,
                    key = { key(it) },
                    contentType = { "library_grid_item" }
                ) { item ->
                    MediaItemGrid(
                        title = title(item),
                        subtitle = subtitle(item),
                        imageUrl = imageUrl(item),
                        onClick = { onClick(item) },
                        onLongClick = { onLongClick(item) },
                        isBlocked = isBlocked(item),
                        providerDomains = providerDomains(item),
                        providerCache = providerCache,
                        typeIcon = typeIcon(item),
                        typeIconDescription = typeIconDescription,
                        compact = isLandscape
                    )
                }
                }
                if (isLoadingMore) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        LoadingIndicator()
                    }
                }
            }
        }
    }
}

@Composable
private fun InfiniteListHandler(
    listState: LazyListState,
    itemCount: Int,
    threshold: Int,
    onLoadMore: () -> Unit
) {
    LaunchedEffect(listState, itemCount) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .distinctUntilChanged()
            .collect { lastVisible ->
                if (itemCount > 0 && lastVisible >= itemCount - threshold) {
                    onLoadMore()
                }
            }
    }
}

@Composable
private fun InfiniteGridHandler(
    gridState: LazyGridState,
    itemCount: Int,
    threshold: Int,
    onLoadMore: () -> Unit
) {
    LaunchedEffect(gridState, itemCount) {
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .distinctUntilChanged()
            .collect { lastVisible ->
                if (itemCount > 0 && lastVisible >= itemCount - threshold) {
                    onLoadMore()
                }
            }
    }
}

@Composable
private fun LoadingIndicator() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
    }
}

// "Play all" applies only to filesystem folders (real directory trees of music files). Provider
// roots and navigation categories (Genres, Deezer, RadioBrowser, ORF, ...) are not playable trees.
private fun BrowseItem.isPlayableFolder(): Boolean =
    isFolder && (provider.startsWith("filesystem_local") || provider.startsWith("filesystem_smb"))

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun BrowseList(
    items: List<BrowseItem>,
    isLoading: Boolean,
    browsePath: String?,
    onFolderClick: (BrowseItem) -> Unit,
    onItemClick: (BrowseItem) -> Unit,
    onPlayClick: (BrowseItem) -> Unit,
    onPlayFolder: (BrowseItem) -> Unit,
    onLongClick: (BrowseItem) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(enabled = browsePath != null) { onBack() }

    Column(modifier = Modifier.fillMaxSize()) {
        if (browsePath != null) {
            ListItem(
                headlineContent = { Text("..") },
                leadingContent = {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back"
                    )
                },
                modifier = Modifier.clickable { onBack() }
            )
        }
        if (isLoading && items.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize().fadingEdges(), contentPadding = PaddingValues(bottom = LocalMiniPlayerPadding.current)) {
                items(items, key = { it.uri.ifBlank { it.name } }) { item ->
                    ListItem(
                        headlineContent = {
                            Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        leadingContent = {
                            if (item.isFolder) {
                                Icon(Icons.Default.Folder, contentDescription = null)
                            } else if (item.imageUrl != null) {
                                coil.compose.AsyncImage(
                                    model = item.imageUrl,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(MaterialTheme.shapes.small),
                                    contentScale = ContentScale.Crop
                                )
                            } else {
                                Icon(
                                    when (item.mediaType) {
                                        "artist" -> Icons.Default.Person
                                        "album" -> Icons.Default.Album
                                        "track" -> Icons.Default.MusicNote
                                        "playlist" -> Icons.AutoMirrored.Filled.QueueMusic
                                        "radio" -> Icons.Default.Radio
                                        else -> Icons.Default.MusicNote
                                    },
                                    contentDescription = null
                                )
                            }
                        },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (item.isPlayable) {
                                    MdIconButton(onClick = { onPlayClick(item) }) {
                                        Icon(Icons.Default.PlayArrow, contentDescription = "Play")
                                    }
                                } else if (item.isPlayableFolder()) {
                                    // Play the whole folder/tree (e.g. an entire album).
                                    MdIconButton(onClick = { onPlayFolder(item) }) {
                                        Icon(Icons.Default.PlayArrow, contentDescription = "Play all")
                                    }
                                }
                                if (item.isFolder) {
                                    Icon(Icons.Default.ChevronRight, contentDescription = null)
                                }
                            }
                        },
                        modifier = Modifier.combinedClickable(
                            onClick = {
                                if (item.isFolder) onFolderClick(item) else onItemClick(item)
                            },
                            onLongClick = if (!item.isFolder && item.isPlayable) {
                                { onLongClick(item) }
                            } else null
                        )
                    )
                }
            }
        }
    }
}

/** How a long pressed library item is described on the NFC write sheet. */
private fun nfcKindOf(mediaType: MediaType): String =
    if (mediaType == MediaType.PLAYLIST) "Playlist" else "Album"

private fun Artist.toActionSheetItem() = ActionSheetItem(
    title = name,
    subtitle = "",
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.ARTIST,
    itemId = itemId,
    primaryArtistUri = uri,
    primaryArtistName = name
)

private fun Album.toActionSheetItem() = ActionSheetItem(
    title = name,
    subtitle = artistNames,
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.ALBUM,
    itemId = itemId,
    primaryArtistUri = artists.firstOrNull()?.uri,
    primaryArtistName = artists.firstOrNull()?.name
)

private fun Track.toActionSheetItem() = ActionSheetItem(
    title = name,
    subtitle = artistNames,
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.TRACK,
    itemId = itemId,
    primaryArtistUri = artistUri,
    primaryArtistName = trackFirstArtistName(this)
)

private fun Track.toAudiobookSheetItem() = ActionSheetItem(
    title = name,
    subtitle = authors.joinToString(", "),
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.AUDIOBOOK,
    itemId = itemId,
    inLibrary = uri.startsWith("library://")
)

private fun Playlist.toActionSheetItem() = ActionSheetItem(
    title = name,
    subtitle = "",
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.PLAYLIST,
    itemId = itemId
)

private fun Radio.toActionSheetItem() = ActionSheetItem(
    title = name,
    subtitle = "",
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.RADIO,
    itemId = itemId,
    inLibrary = inLibrary
)

private fun Podcast.toActionSheetItem() = ActionSheetItem(
    title = name,
    subtitle = publisher ?: "",
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.PODCAST,
    itemId = itemId,
    inLibrary = uri.startsWith("library://")
)

private fun BrowseItem.toActionSheetItem(): ActionSheetItem? = MediaType.fromApi(mediaType)?.let { type ->
    ActionSheetItem(
        title = name,
        uri = uri,
        imageUrl = imageUrl,
        favorite = false,
        mediaType = type,
        itemId = itemId
    )
}
