package net.asksakis.massdroidv2.ui.screens.search

import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import net.asksakis.massdroidv2.ui.components.MdSearchField
import net.asksakis.massdroidv2.ui.components.MdIconButton
import net.asksakis.massdroidv2.ui.components.MdTextButton
import net.asksakis.massdroidv2.ui.components.hapticClickable
import net.asksakis.massdroidv2.ui.components.rememberVoiceInput

import androidx.compose.foundation.layout.*
import net.asksakis.massdroidv2.ui.components.LocalMiniPlayerPadding
import net.asksakis.massdroidv2.ui.components.fadingEdges
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.asksakis.massdroidv2.domain.search.MIN_SEARCH_QUERY_LENGTH
import net.asksakis.massdroidv2.domain.model.*
import net.asksakis.massdroidv2.domain.repository.SearchResult
import net.asksakis.massdroidv2.domain.repository.SearchScope
import net.asksakis.massdroidv2.ui.components.ActionSheetItem
import net.asksakis.massdroidv2.ui.components.MediaActionSheet
import net.asksakis.massdroidv2.ui.components.MediaItemGrid
import net.asksakis.massdroidv2.ui.components.MediaItemRow
import net.asksakis.massdroidv2.ui.components.RemoveFromLibraryDialog
import net.asksakis.massdroidv2.ui.components.LocalProviderManifestCache
import net.asksakis.massdroidv2.ui.components.formatAlbumTypeYear

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    onArtistClick: (Artist) -> Unit,
    onAlbumClick: (Album) -> Unit,
    onPlaylistClick: (Playlist) -> Unit,
    onPodcastClick: (Podcast) -> Unit,
    viewModel: SearchViewModel = hiltViewModel()
) {
    // One value rather than four flows, so the field, the grid and the progress line
    // are always drawn from the same moment of the search.
    val session by viewModel.session.collectAsStateWithLifecycle()
    val query = session.query
    val results = session.results
    val isSearching = session.isSearching
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val focusRequester = remember { FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    // Spoken words are a finished query, so they are searched at once and the keyboard makes room.
    val startVoice = rememberVoiceInput(prompt = "Say an artist, album, track or playlist") { heard ->
        viewModel.searchAgain(heard)
        focusManager.clearFocus()
    }
    var selectedProviders by remember { mutableStateOf(emptySet<String>()) }
    val gridMode by viewModel.gridMode.collectAsStateWithLifecycle()
    val recentSearches by viewModel.recentSearches.collectAsStateWithLifecycle()
    val resultsQuery = session.resultsQuery
    val deepening = session.deepening
    val searchScope = session.scope
    val players by viewModel.players.collectAsStateWithLifecycle()
    // Sheets and dialogs keep only the item uri, so they survive rotation. The item is
    // rebuilt from the results (a uri names its media type) and closes if it is gone.
    var actionSheetUri by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingLibraryRemoveUri by rememberSaveable { mutableStateOf<String?>(null) }
    fun resultItem(uri: String?): ActionSheetItem? = uri?.let { wanted ->
        results.artists.firstOrNull { it.uri == wanted }?.toActionSheetItem()
            ?: results.albums.firstOrNull { it.uri == wanted }?.toActionSheetItem()
            ?: results.tracks.firstOrNull { it.uri == wanted }?.toActionSheetItem()
            ?: results.genres.firstOrNull { it.uri == wanted }?.toActionSheetItem()
    }
    val actionSheetItem = resultItem(actionSheetUri)
    val pendingLibraryRemove = resultItem(pendingLibraryRemoveUri)
    val snackbarHostState = remember { SnackbarHostState() }

    // Failures reach the listener here or nowhere. The flow existed and carried the
    // failure of every play and queue action on this screen, but nothing collected it,
    // so those were lost too.
    LaunchedEffect(Unit) {
        viewModel.error.collect { message ->
            snackbarHostState.showSnackbar(message, duration = SnackbarDuration.Short)
        }
    }

    // Dismiss the soft keyboard once the user starts scrolling the results.
    val dismissKeyboardOnScroll = remember(focusManager) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y != 0f) focusManager.clearFocus()
                return Offset.Zero
            }
        }
    }

    val providerCache = LocalProviderManifestCache.current

    // Focus once, when the screen is first opened. Coming back from an artist or
    // an album re-enters composition, and asking for focus again there popped the
    // keyboard back up over the results the listener had just returned to.
    var autoFocused by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!autoFocused) {
            autoFocused = true
            focusRequester.requestFocus()
        }
    }

    // Reset filter when results change
    LaunchedEffect(results) {
        if (selectedProviders.isNotEmpty()) {
            val availableProviders = collectProviderCounts(results).keys
            val stillValid = selectedProviders.filter { it in availableProviders }.toSet()
            if (stillValid != selectedProviders) selectedProviders = stillValid
        }
    }

    val providerCounts = remember(results) { collectProviderCounts(results) }
    val libraryCount = remember(results) { countLibraryItems(results) }
    val hasResults = !results.isEmpty
    val totalCount = providerCounts.values.sum()
    // In the library scope the row holds the chip that turns it off, so it stays up while the
    // library is searched and when it has nothing.
    val showSourceChips = (hasResults && !isSearching) || searchScope == SearchScope.LIBRARY
    val allSelected = selectedProviders.isEmpty() && searchScope == SearchScope.ALL
    val librarySelected = searchScope == SearchScope.LIBRARY
    val selectAll = {
        selectedProviders = emptySet()
        viewModel.setSearchScope(SearchScope.ALL)
    }
    val toggleLibrary = {
        viewModel.setSearchScope(if (librarySelected) SearchScope.ALL else SearchScope.LIBRARY)
    }

    val filtered = if (selectedProviders.isEmpty()) results else filterByProviders(results, selectedProviders)

    // Type filter (issue #65): one tap shows just the albums (or tracks, ...)
    // instead of scrolling past every other section. Modeled as chips like the
    // Music Assistant web UI, and stacked ON TOP of the provider filter so the
    // counts always describe what is actually visible.
    var selectedType by remember { mutableStateOf<SearchTypeFilter?>(null) }
    LaunchedEffect(filtered) {
        val st = selectedType
        if (st != null && st.count(filtered) == 0) selectedType = null
    }
    val typed = selectedType?.slice(filtered) ?: filtered

    // Sorted provider list for chips
    val sortedProviders = remember(providerCounts) {
        providerCounts.entries.sortedBy { it.key }.map { it.key to it.value }
    }

    // Color mapping
    val providerColors = providerBadgeColors(sortedProviders.map { it.first })
    val showBadges = providerCounts.size > 1

    Column(modifier = Modifier.fillMaxSize().statusBarsPadding()) {
        if (isLandscape) {
            // Landscape: search bar + chips + grid toggle in one row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val hasChips = showSourceChips
                MdSearchField(
                    value = query,
                    onValueChange = { viewModel.updateQuery(it) },
                    placeholder = "Global search...",
                    onSearch = {
                        viewModel.submitQuery()
                        focusManager.clearFocus()
                    },
                    onClear = {
                        viewModel.updateQuery("")
                        focusRequester.requestFocus()
                    },
                    onVoice = startVoice,
                    modifier = Modifier
                        .then(if (hasChips) Modifier.widthIn(min = 200.dp, max = 320.dp) else Modifier.weight(1f))
                        .focusRequester(focusRequester)
                )
                if (showSourceChips) {
                    Spacer(modifier = Modifier.width(8.dp))
                    LazyRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        item {
                            FilterChip(
                                selected = allSelected,
                                onClick = selectAll,
                                label = { Text("All $totalCount") },
                                colors = if (allSelected) FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                ) else FilterChipDefaults.filterChipColors()
                            )
                        }
                        item {
                            FilterChip(
                                selected = librarySelected,
                                onClick = toggleLibrary,
                                label = { Text("Library $libraryCount") }
                            )
                        }
                        items(sortedProviders) { (provider, count) ->
                            val isSelected = provider in selectedProviders
                            FilterChip(
                                selected = isSelected,
                                onClick = {
                                    selectedProviders = if (isSelected) {
                                        val s = selectedProviders - provider; if (s.isEmpty()) emptySet() else s
                                    } else selectedProviders + provider
                                },
                                label = { Text("${formatProviderName(provider)} $count") }
                            )
                        }
                    }
                    MdIconButton(onClick = { viewModel.toggleGridMode() }, modifier = Modifier.size(32.dp)) {
                        @Suppress("DEPRECATION")
                        Icon(
                            if (gridMode) Icons.Default.ViewList else Icons.Default.GridView,
                            contentDescription = "Toggle view", modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
            if (hasResults && !isSearching) {
                TypeFilterChips(
                    result = filtered,
                    selected = selectedType,
                    deepening = deepening,
                    onSelect = {
                        selectedType = it
                        it?.let { t -> viewModel.deepenSearch(t.mediaType) }
                    }
                )
            }
        } else {
            // Portrait: search bar with the layout toggle at its right, chips in
            // two clean rows below (providers, then types). The toggle used to sit
            // at the end of the provider-chip row, which squeezed the chips and
            // hid it whenever there were no results to toggle.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
            MdSearchField(
                value = query,
                onValueChange = { viewModel.updateQuery(it) },
                placeholder = "Global search...",
                onSearch = {
                    viewModel.submitQuery()
                    focusManager.clearFocus()
                },
                onClear = {
                    viewModel.updateQuery("")
                    focusRequester.requestFocus()
                },
                onVoice = startVoice,
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester)
            )
            Spacer(Modifier.width(4.dp))
            MdIconButton(onClick = { viewModel.toggleGridMode() }) {
                @Suppress("DEPRECATION")
                Icon(
                    if (gridMode) Icons.Default.ViewList else Icons.Default.GridView,
                    contentDescription = "Toggle view"
                )
            }
            }

            if (showSourceChips) {
                Row(
                    modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                LazyRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                // "All" chip
                item {
                    FilterChip(
                        selected = allSelected,
                        onClick = selectAll,
                        label = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("All")
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    "$totalCount",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                )
                            }
                        },
                        colors = if (allSelected) {
                            FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        } else {
                            FilterChipDefaults.filterChipColors()
                        }
                    )
                }
                // The Library chip changes the search itself, not only what is shown.
                item {
                    FilterChip(
                        selected = librarySelected,
                        onClick = toggleLibrary,
                        label = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Library")
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    "$libraryCount",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                )
                            }
                        }
                    )
                }
                // Provider chips
                items(sortedProviders) { (provider, count) ->
                    val isSelected = provider in selectedProviders
                    FilterChip(
                        selected = isSelected,
                        onClick = {
                            selectedProviders = if (isSelected) {
                                val newSet = selectedProviders - provider
                                if (newSet.isEmpty()) emptySet() else newSet
                            } else {
                                selectedProviders + provider
                            }
                        },
                        label = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(formatProviderName(provider))
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    "$count",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                )
                            }
                        }
                    )
                }
            }
            }
            TypeFilterChips(
                result = filtered,
                selected = selectedType,
                deepening = deepening,
                onSelect = {
                    selectedType = it
                    // Narrowing to one category is the moment to fetch more of it.
                    it?.let { t -> viewModel.deepenSearch(t.mediaType) }
                }
            )
            }
        }

        // A search takes about a second on a query the server has not answered
        // before, so it needs to show progress. The line keeps the results that
        // are already on screen instead of replacing them with a spinner.
        if (isSearching) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(2.dp))
        } else {
            Spacer(Modifier.height(2.dp))
        }

        // Content
        Box(modifier = Modifier.fillMaxSize().nestedScroll(dismissKeyboardOnScroll)) {
            // The history is what the screen falls back to while the query is too
            // short to search. A query the search key submitted is short and
            // searched, so its results, or the answer that it matched nothing,
            // come first.
            val showHistory = query.length < MIN_SEARCH_QUERY_LENGTH && !hasResults &&
                recentSearches.isNotEmpty()
            when {
                // Only once the server has answered this exact query: an empty
                // field and a query still settling both have no results either.
                !hasResults && query.isNotEmpty() && resultsQuery == query -> Box(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            if (librarySelected) "No results in your library" else "No results for \"$query\"",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        if (librarySelected) {
                            MdTextButton(onClick = { viewModel.setSearchScope(SearchScope.ALL) }) {
                                Text("Search everywhere")
                            }
                        }
                    }
                }
                // Nothing has been searched yet, so the screen offers the last
                // searches instead of an empty page.
                showHistory -> RecentSearches(
                    queries = recentSearches,
                    onSelect = {
                        viewModel.searchAgain(it)
                        focusManager.clearFocus()
                    },
                    onRemove = { viewModel.removeRecentSearch(it) },
                    onClearAll = { viewModel.clearRecentSearches() }
                )
                gridMode -> SearchResultsGrid(
                    typed, providerCache, onArtistClick, onAlbumClick,
                    onPlaylistClick, { viewModel.playTrack(it) }, { viewModel.playRadio(it) },
                    onAudiobookClick = { viewModel.playUri(it.uri) },
                    onPodcastClick = onPodcastClick,
                    onGenreClick = { viewModel.playUri(it.uri) },
                    onLongPress = { actionSheetUri = it.uri }
                )
                else -> SearchResultsList(
                    typed, providerCache, onArtistClick, onAlbumClick,
                    onPlaylistClick, { viewModel.playTrack(it) }, { viewModel.playRadio(it) },
                    onAudiobookClick = { viewModel.playUri(it.uri) },
                    onPodcastClick = onPodcastClick,
                    onGenreClick = { viewModel.playUri(it.uri) },
                    onLongPress = { actionSheetUri = it.uri }
                )
            }
            SnackbarHost(
                snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = LocalMiniPlayerPadding.current)
            )
        }
    }

    actionSheetItem?.let { target ->
        // A genre result offers playing only. A genre exists only in the server's library,
        // so there is nothing to add or remove, and favourites and radio are left out.
        val isGenre = target.mediaType == MediaType.GENRE
        MediaActionSheet(
            title = target.title,
            subtitle = target.subtitle,
            imageUrl = target.imageUrl,
            players = players,
            selectedPlayerId = players.firstOrNull()?.playerId,
            favorite = target.favorite,
            onToggleFavorite = if (isGenre) null else {
                { viewModel.toggleFavorite(target.uri, target.mediaType, target.itemId, target.favorite) }
            },
            inLibrary = target.inLibrary,
            onToggleLibrary = if (isGenre) null else {
                {
                    if (target.inLibrary) {
                        pendingLibraryRemoveUri = target.uri
                    } else {
                        viewModel.toggleLibrary(target.uri, target.mediaType, target.itemId, false)
                    }
                    actionSheetUri = null
                }
            },
            onPlayNow = { viewModel.playUri(target.uri) },
            onPlayOnPlayer = { player -> viewModel.playOnPlayer(target.uri, player.playerId) },
            onPlayNext = { viewModel.enqueueNext(target.uri) },
            onAddToQueue = { viewModel.enqueue(target.uri) },
            onStartRadio = if (target.mediaType == MediaType.RADIO || isGenre) null else {
                { viewModel.startRadio(target.uri) }
            },
            onDismiss = { actionSheetUri = null }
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
}

/**
 * The remembered searches, newest first, each one tappable to run it again.
 *
 * It takes the place of the results while the field is still too short to
 * search, which is exactly when the screen would otherwise be blank.
 */
@Composable
private fun RecentSearches(
    queries: List<String>,
    onSelect: (String) -> Unit,
    onRemove: (String) -> Unit,
    onClearAll: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().fadingEdges(),
        contentPadding = PaddingValues(bottom = LocalMiniPlayerPadding.current)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Recent searches",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                MdTextButton(onClick = onClearAll) { Text("Clear all") }
            }
        }
        items(queries, key = { it }) { recent ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .hapticClickable { onSelect(recent) }
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.History,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    recent,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 16.dp, top = 14.dp, bottom = 14.dp)
                )
                MdIconButton(onClick = { onRemove(recent) }) {
                    Icon(
                        Icons.Default.Clear,
                        contentDescription = "Remove \"$recent\" from recent searches",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchResultsList(
    filtered: SearchResult,
    providerCache: net.asksakis.massdroidv2.data.provider.ProviderManifestCache,
    onArtistClick: (Artist) -> Unit,
    onAlbumClick: (Album) -> Unit,
    onPlaylistClick: (Playlist) -> Unit,
    onTrackClick: (Track) -> Unit,
    onRadioClick: (Radio) -> Unit,
    onAudiobookClick: (Track) -> Unit,
    onPodcastClick: (Podcast) -> Unit,
    onGenreClick: (Genre) -> Unit,
    onLongPress: (ActionSheetItem) -> Unit
) {
    LazyColumn(modifier = Modifier.fillMaxSize().fadingEdges(), contentPadding = PaddingValues(bottom = LocalMiniPlayerPadding.current)) {
        // First, because a genre shows up only when the query names it, and then it is the
        // result the listener meant.
        if (filtered.genres.isNotEmpty()) {
            item { SectionHeader("Genres") }
            items(filtered.genres, key = { it.uri }) { genre ->
                MediaItemRow(
                    title = genre.name, subtitle = genre.subtitle, imageUrl = genre.imageUrl,
                    onClick = { onGenreClick(genre) },
                    onLongClick = { onLongPress(genre.toActionSheetItem()) },
                    fallbackIcon = Icons.Default.Category
                )
            }
        }
        if (filtered.artists.isNotEmpty()) {
            item { SectionHeader("Artists") }
            items(filtered.artists, key = { it.uri }) { artist ->
                MediaItemRow(
                    title = artist.name, subtitle = "", imageUrl = artist.imageUrl,
                    onClick = { onArtistClick(artist) },
                    onLongClick = { onLongPress(artist.toActionSheetItem()) },
                    inLibrary = artist.uri.startsWith("library://"),
                    providerDomains = artist.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.Default.Person
                )
            }
        }
        if (filtered.albums.isNotEmpty()) {
            item { SectionHeader("Albums") }
            items(filtered.albums, key = { it.uri }) { album ->
                MediaItemRow(
                    title = album.name,
                    subtitle = albumSearchSubtitle(album),
                    imageUrl = album.imageUrl, onClick = { onAlbumClick(album) },
                    onLongClick = { onLongPress(album.toActionSheetItem()) },
                    inLibrary = album.uri.startsWith("library://"),
                    providerDomains = album.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.Default.Album
                )
            }
        }
        if (filtered.tracks.isNotEmpty()) {
            item { SectionHeader("Tracks") }
            items(filtered.tracks, key = { it.uri }) { track ->
                MediaItemRow(
                    title = track.name, subtitle = track.artistNames, imageUrl = track.imageUrl,
                    onClick = { onTrackClick(track) },
                    onLongClick = { onLongPress(track.toActionSheetItem()) },
                    inLibrary = track.uri.startsWith("library://"),
                    providerDomains = track.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.Default.MusicNote
                )
            }
        }
        if (filtered.playlists.isNotEmpty()) {
            item { SectionHeader("Playlists") }
            @Suppress("DEPRECATION")
            items(filtered.playlists, key = { it.uri }) { playlist ->
                MediaItemRow(
                    title = playlist.name, subtitle = "", imageUrl = playlist.imageUrl,
                    onClick = { onPlaylistClick(playlist) },
                    providerDomains = playlist.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.Default.QueueMusic
                )
            }
        }
        if (filtered.radios.isNotEmpty()) {
            item { SectionHeader("Radios") }
            items(filtered.radios, key = { it.uri }) { radio ->
                MediaItemRow(
                    title = radio.name, subtitle = "", imageUrl = radio.imageUrl,
                    onClick = { onRadioClick(radio) },
                    providerDomains = radio.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.Default.Radio
                )
            }
        }
        if (filtered.audiobooks.isNotEmpty()) {
            item { SectionHeader("Audiobooks") }
            items(filtered.audiobooks, key = { it.uri }) { book ->
                MediaItemRow(
                    title = book.name, subtitle = book.authors.joinToString(", "),
                    imageUrl = book.imageUrl,
                    onClick = { onAudiobookClick(book) },
                    providerDomains = book.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.AutoMirrored.Filled.MenuBook
                )
            }
        }
        if (filtered.podcasts.isNotEmpty()) {
            item { SectionHeader("Podcasts") }
            items(filtered.podcasts, key = { it.uri }) { podcast ->
                MediaItemRow(
                    title = podcast.name, subtitle = podcast.publisher ?: "",
                    imageUrl = podcast.imageUrl,
                    onClick = { onPodcastClick(podcast) },
                    providerDomains = podcast.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.Default.Podcasts
                )
            }
        }
    }
}

@Composable
private fun SearchResultsGrid(
    filtered: SearchResult,
    providerCache: net.asksakis.massdroidv2.data.provider.ProviderManifestCache,
    onArtistClick: (Artist) -> Unit,
    onAlbumClick: (Album) -> Unit,
    onPlaylistClick: (Playlist) -> Unit,
    onTrackClick: (Track) -> Unit,
    onRadioClick: (Radio) -> Unit,
    onAudiobookClick: (Track) -> Unit,
    onPodcastClick: (Podcast) -> Unit,
    onGenreClick: (Genre) -> Unit,
    onLongPress: (ActionSheetItem) -> Unit
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 120.dp),
        modifier = Modifier.fillMaxSize().fadingEdges(),
        contentPadding = PaddingValues(start = 8.dp, top = 8.dp, end = 8.dp, bottom = LocalMiniPlayerPadding.current),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (filtered.genres.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { SectionHeader("Genres") }
            items(filtered.genres, key = { it.uri }) { genre ->
                MediaItemGrid(
                    title = genre.name, subtitle = genre.subtitle, imageUrl = genre.imageUrl,
                    onClick = { onGenreClick(genre) },
                    onLongClick = { onLongPress(genre.toActionSheetItem()) },
                    fallbackIcon = Icons.Default.Category
                )
            }
        }
        if (filtered.artists.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { SectionHeader("Artists") }
            items(filtered.artists, key = { it.uri }) { artist ->
                MediaItemGrid(
                    title = artist.name, subtitle = "", imageUrl = artist.imageUrl,
                    onClick = { onArtistClick(artist) },
                    onLongClick = { onLongPress(artist.toActionSheetItem()) },
                    providerDomains = artist.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.Default.Person
                )
            }
        }
        if (filtered.albums.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { SectionHeader("Albums") }
            items(filtered.albums, key = { it.uri }) { album ->
                MediaItemGrid(
                    title = album.name,
                    subtitle = albumSearchSubtitle(album),
                    imageUrl = album.imageUrl, onClick = { onAlbumClick(album) },
                    onLongClick = { onLongPress(album.toActionSheetItem()) },
                    providerDomains = album.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.Default.Album
                )
            }
        }
        if (filtered.tracks.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { SectionHeader("Tracks") }
            items(filtered.tracks, key = { it.uri }) { track ->
                MediaItemGrid(
                    title = track.name, subtitle = track.artistNames, imageUrl = track.imageUrl,
                    onClick = { onTrackClick(track) },
                    onLongClick = { onLongPress(track.toActionSheetItem()) },
                    providerDomains = track.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.Default.MusicNote
                )
            }
        }
        if (filtered.playlists.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { SectionHeader("Playlists") }
            @Suppress("DEPRECATION")
            items(filtered.playlists, key = { it.uri }) { playlist ->
                MediaItemGrid(
                    title = playlist.name, subtitle = "", imageUrl = playlist.imageUrl,
                    onClick = { onPlaylistClick(playlist) },
                    providerDomains = playlist.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.Default.QueueMusic
                )
            }
        }
        if (filtered.radios.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { SectionHeader("Radios") }
            items(filtered.radios, key = { it.uri }) { radio ->
                MediaItemGrid(
                    title = radio.name, subtitle = "", imageUrl = radio.imageUrl,
                    onClick = { onRadioClick(radio) },
                    providerDomains = radio.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.Default.Radio
                )
            }
        }
        if (filtered.audiobooks.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { SectionHeader("Audiobooks") }
            items(filtered.audiobooks, key = { it.uri }) { book ->
                MediaItemGrid(
                    title = book.name, subtitle = book.authors.joinToString(", "),
                    imageUrl = book.imageUrl,
                    onClick = { onAudiobookClick(book) },
                    providerDomains = book.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.AutoMirrored.Filled.MenuBook
                )
            }
        }
        if (filtered.podcasts.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { SectionHeader("Podcasts") }
            items(filtered.podcasts, key = { it.uri }) { podcast ->
                MediaItemGrid(
                    title = podcast.name, subtitle = podcast.publisher ?: "",
                    imageUrl = podcast.imageUrl,
                    onClick = { onPodcastClick(podcast) },
                    providerDomains = podcast.providerDomains, providerCache = providerCache,
                    fallbackIcon = Icons.Default.Podcasts
                )
            }
        }
    }
}

/**
 * WHOSE album. The subtitle used to show type/year INSTEAD of the artist whenever
 * type/year existed, so a search for a common album title gave a wall of covers
 * reading "Album • 2016" with no way to tell them apart. The listener's ask was
 * explicit: the artist name, exactly as track results do, with the type/year kept
 * only as the fallback when the artist is unknown.
 */
private fun albumSearchSubtitle(album: Album): String =
    album.artistNames.ifBlank { formatAlbumTypeYear(album.albumType, album.year) }

/**
 * The result sections, as a one-tap filter (issue #65). Each knows how to
 * count itself in and cut a [SearchResult] down to itself, so the chip row and
 * the renderers cannot disagree about what a selection means.
 */
private enum class SearchTypeFilter(val label: String, val mediaType: MediaType) {
    GENRES("Genres", MediaType.GENRE) {
        override fun count(r: SearchResult) = r.genres.size
        override fun slice(r: SearchResult) = SearchResult(genres = r.genres)
    },
    ARTISTS("Artists", MediaType.ARTIST) {
        override fun count(r: SearchResult) = r.artists.size
        override fun slice(r: SearchResult) = SearchResult(artists = r.artists)
    },
    ALBUMS("Albums", MediaType.ALBUM) {
        override fun count(r: SearchResult) = r.albums.size
        override fun slice(r: SearchResult) = SearchResult(albums = r.albums)
    },
    TRACKS("Tracks", MediaType.TRACK) {
        override fun count(r: SearchResult) = r.tracks.size
        override fun slice(r: SearchResult) = SearchResult(tracks = r.tracks)
    },
    PLAYLISTS("Playlists", MediaType.PLAYLIST) {
        override fun count(r: SearchResult) = r.playlists.size
        override fun slice(r: SearchResult) = SearchResult(playlists = r.playlists)
    },
    RADIOS("Radios", MediaType.RADIO) {
        override fun count(r: SearchResult) = r.radios.size
        override fun slice(r: SearchResult) = SearchResult(radios = r.radios)
    },
    AUDIOBOOKS("Audiobooks", MediaType.AUDIOBOOK) {
        override fun count(r: SearchResult) = r.audiobooks.size
        override fun slice(r: SearchResult) = SearchResult(audiobooks = r.audiobooks)
    },
    PODCASTS("Podcasts", MediaType.PODCAST) {
        override fun count(r: SearchResult) = r.podcasts.size
        override fun slice(r: SearchResult) = SearchResult(podcasts = r.podcasts)
    };

    abstract fun count(r: SearchResult): Int
    abstract fun slice(r: SearchResult): SearchResult
}

/**
 * One chip per non-empty section, plus All. Single-select on purpose: the ask
 * behind it is "jump me to the albums", not set arithmetic, and tapping the
 * active chip (or All) returns to everything.
 */
@Composable
private fun TypeFilterChips(
    result: SearchResult,
    selected: SearchTypeFilter?,
    deepening: Set<MediaType>,
    onSelect: (SearchTypeFilter?) -> Unit
) {
    val present = SearchTypeFilter.entries.filter { it.count(result) > 0 }
    // With one section there is nothing to filter; the row would be noise.
    if (present.size < 2) return
    LazyRow(
        modifier = Modifier.padding(start = 16.dp, end = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        item {
            FilterChip(
                selected = selected == null,
                onClick = { onSelect(null) },
                label = { Text("All") },
                colors = if (selected == null) FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                ) else FilterChipDefaults.filterChipColors()
            )
        }
        items(present) { type ->
            val isSelected = selected == type
            val loading = type.mediaType in deepening
            FilterChip(
                selected = isSelected,
                onClick = { onSelect(if (isSelected) null else type) },
                modifier = if (loading) {
                    Modifier.semantics { stateDescription = "Loading more" }
                } else {
                    Modifier
                },
                label = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(type.label)
                        Spacer(Modifier.width(4.dp))
                        // The count is about to change while more of the category loads.
                        // The spinner sits over it, so the chip keeps its width and the
                        // chips beside it stay put.
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                "${type.count(result)}",
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                    alpha = if (loading) 0f else 0.7f
                                )
                            )
                            if (loading) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(12.dp),
                                    color = LocalContentColor.current,
                                    strokeWidth = 2.dp
                                )
                            }
                        }
                    }
                }
            )
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 4.dp)
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        )
        HorizontalDivider(
            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.3f),
            thickness = 1.dp
        )
    }
}

private fun formatProviderName(provider: String): String {
    val name = provider.substringBefore("--").replace("_", " ")
    return name.replaceFirstChar { it.uppercase() }
        .take(16)
        .let { if (it.length < name.length) "$it..." else it }
}

private fun collectProviderCounts(results: SearchResult): Map<String, Int> {
    val counts = mutableMapOf<String, Int>()
    fun addDomains(domains: List<String>) {
        for (d in domains) {
            val key = d.substringBefore("--")
            counts[key] = (counts[key] ?: 0) + 1
        }
    }
    results.artists.forEach { addDomains(it.providerDomains) }
    results.albums.forEach { addDomains(it.providerDomains) }
    results.tracks.forEach { addDomains(it.providerDomains) }
    results.playlists.forEach { addDomains(it.providerDomains) }
    results.radios.forEach { addDomains(it.providerDomains) }
    // Audiobooks and podcasts count towards the source chips as well. Left out, a provider
    // that only carries them, such as Audiobookshelf, never appeared as a source at all,
    // which is half of what issue #77 reported.
    results.audiobooks.forEach { addDomains(it.providerDomains) }
    results.podcasts.forEach { addDomains(it.providerDomains) }
    return counts
}

/** The results that are in the library, which is every result in the library scope. */
private fun countLibraryItems(results: SearchResult): Int {
    fun inLibrary(uri: String) = uri.startsWith("library://")
    return results.artists.count { inLibrary(it.uri) } +
        results.albums.count { inLibrary(it.uri) } +
        results.tracks.count { inLibrary(it.uri) } +
        results.playlists.count { inLibrary(it.uri) } +
        results.radios.count { inLibrary(it.uri) } +
        results.audiobooks.count { inLibrary(it.uri) } +
        results.podcasts.count { inLibrary(it.uri) }
}

private fun filterByProviders(results: SearchResult, selected: Set<String>): SearchResult {
    fun <T> filter(items: List<T>, domains: (T) -> List<String>): List<T> =
        items.filter { item ->
            val d = domains(item)
            d.isEmpty() || d.any { domain ->
                domain.substringBefore("--") in selected
            }
        }
    return results.copy(
        artists = filter(results.artists) { it.providerDomains },
        albums = filter(results.albums) { it.providerDomains },
        tracks = filter(results.tracks) { it.providerDomains },
        playlists = filter(results.playlists) { it.providerDomains },
        radios = filter(results.radios) { it.providerDomains },
        audiobooks = filter(results.audiobooks) { it.providerDomains },
        podcasts = filter(results.podcasts) { it.providerDomains }
    )
}

@Composable
private fun providerBadgeColors(providers: List<String>): Map<String, Pair<Color, Color>> {
    val palette = listOf(
        MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer,
        MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer,
        MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer,
        MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    )
    return providers.mapIndexed { i, p -> p to palette[i % palette.size] }.toMap()
}

private fun Artist.toActionSheetItem() = ActionSheetItem(
    title = name, subtitle = "", uri = uri, imageUrl = imageUrl,
    favorite = favorite, mediaType = MediaType.ARTIST, itemId = itemId,
    inLibrary = uri.startsWith("library://")
)

private fun Album.toActionSheetItem() = ActionSheetItem(
    title = name, subtitle = artistNames, uri = uri, imageUrl = imageUrl,
    favorite = favorite, mediaType = MediaType.ALBUM, itemId = itemId,
    inLibrary = uri.startsWith("library://")
)

private fun Track.toActionSheetItem() = ActionSheetItem(
    title = name, subtitle = artistNames, uri = uri, imageUrl = imageUrl,
    favorite = favorite, mediaType = MediaType.TRACK, itemId = itemId,
    inLibrary = uri.startsWith("library://"),
    primaryArtistUri = artistUri,
    primaryArtistName = trackFirstArtistName(this)
)

/**
 * The server's description of a genre, which it writes in lower case ("umbrella category of
 * music genres of metal branch, ..."), with its first letter raised to read as a subtitle.
 */
private val Genre.subtitle: String
    get() = description.orEmpty().replaceFirstChar { it.uppercase() }

private fun Genre.toActionSheetItem() = ActionSheetItem(
    title = name, subtitle = subtitle, uri = uri, imageUrl = imageUrl,
    favorite = false, mediaType = MediaType.GENRE, itemId = itemId
)
