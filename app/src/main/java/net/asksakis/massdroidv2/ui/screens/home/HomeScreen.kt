package net.asksakis.massdroidv2.ui.screens.home

import net.asksakis.massdroidv2.ui.components.LaunchedWhileVisible
import net.asksakis.massdroidv2.ui.components.MiniPlayerGeometry
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalConfiguration
import android.content.res.Configuration
import net.asksakis.massdroidv2.ui.components.SearchFieldDefaults
import net.asksakis.massdroidv2.ui.components.dropShadow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Surface
import net.asksakis.massdroidv2.ui.components.MdButton
import net.asksakis.massdroidv2.ui.components.MdIconButton
import net.asksakis.massdroidv2.ui.components.MdTextButton

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import net.asksakis.massdroidv2.ui.components.rememberConnectionGuard
import net.asksakis.massdroidv2.ui.components.LocalMiniPlayerPadding
import net.asksakis.massdroidv2.ui.components.fadingEdges
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import net.asksakis.massdroidv2.ui.components.MdPullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.Immutable
import androidx.compose.material3.TopAppBarDefaults
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.delay
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.GenreItem
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.model.Playlist
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.presentation.discover.genrePalette
import net.asksakis.massdroidv2.domain.recommendation.DiscoverSection
import net.asksakis.massdroidv2.ui.components.formatAlbumTypeYear
import net.asksakis.massdroidv2.ui.components.EqualizerBars
import net.asksakis.massdroidv2.ui.components.MediaArtwork
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.domain.recommendation.ai.MAX_MIX_REQUEST_CHARS
import net.asksakis.massdroidv2.domain.recommendation.ai.cutWhole
import net.asksakis.massdroidv2.domain.recommendation.ai.sanitizeMixRequest
import net.asksakis.massdroidv2.domain.model.BrowseItem
import net.asksakis.massdroidv2.domain.model.HomeItemTap
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.homeTap
import net.asksakis.massdroidv2.domain.model.toAlbum
import net.asksakis.massdroidv2.domain.model.toArtist
import net.asksakis.massdroidv2.domain.model.toPlaylist
import net.asksakis.massdroidv2.domain.model.typeLabel
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.MusicNote

private val radioStartPhrases = listOf(
    "Tuning the airwaves...",
    "Mixing the perfect blend...",
    "Finding hidden gems...",
    "Crafting your vibe...",
    "Summoning the beat...",
    "Spinning up the groove...",
    "Consulting the music gods...",
    "Connecting sonic dots...",
    "Warming up the speakers...",
    "Shuffling the universe...",
    "Dialing in the frequency...",
    "Unleashing the rhythm..."
)

/** One fixed line while the AI engine works: the rotating phrases describe what the classic engine does. */
private const val AI_MIX_PHRASE = "The AI is choosing your tracks..."

/** The line under the name of an AI mix that has just started. */
private const val AI_MIX_STARTED_PHRASE = "Your AI mix is playing"

private val smartMixPhrases = listOf(
    "Analyzing your taste...",
    "Picking your favorites...",
    "Building the perfect mix...",
    "Studying your history...",
    "Balancing the genres...",
    "Curating tracks for you...",
    "Reading your mood...",
    "Assembling the playlist...",
    "Scoring every track...",
    "Finding the sweet spot..."
)

/**
 * The sizes of everything in a Discover row, one set per orientation.
 *
 * Landscape has its own set because the screen is about 400dp tall there, and the portrait
 * cards fit one and a half rows above the player. The text shrinks less than the artwork:
 * scaling it with the cards would put titles near 8sp, which nobody can read.
 */
@Immutable
private data class DiscoverCardMetrics(
    val artistImage: Dp,
    val albumImage: Dp,
    val genreWidth: Dp,
    val genreLabelLines: Int,
    val trackImage: Dp,
    val trackWidth: Dp,
    val title: TextStyle,
    val subtitle: TextStyle,
    val genreLabel: TextStyle,
    val genreLabelPadding: Dp,
    val sectionSpacing: Dp
) {
    val genreHeight: Dp get() = genreWidth / 2
}

/**
 * Each row's fixed height, which the LazyColumn needs to prefetch without re-measuring.
 *
 * They are worked out from the text's line height in sp rather than written down in dp, so a
 * larger font scale makes the row taller instead of clipping the card's last line.
 */
private data class DiscoverRowHeights(
    val artist: Dp,
    val album: Dp,
    val playlist: Dp,
    val track: Dp,
    val genre: Dp
)

private val CardTextGap = 4.dp

@Composable
private fun rememberDiscoverCardMetrics(isLandscape: Boolean): DiscoverCardMetrics {
    val typography = MaterialTheme.typography
    return remember(isLandscape, typography) {
        if (isLandscape) {
            DiscoverCardMetrics(
                artistImage = 64.dp,
                albumImage = 76.dp,
                genreWidth = 100.dp,
                genreLabelLines = 2,
                trackImage = 34.dp,
                trackWidth = 150.dp,
                title = typography.labelSmall.copy(lineHeight = 14.sp),
                subtitle = typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 13.sp),
                // Two lines so "alternative rock" wraps at its space; 11sp so a single word
                // such as "downtempo" still fits on one line instead of breaking inside it.
                genreLabel = typography.labelSmall.copy(lineHeight = 14.sp),
                genreLabelPadding = 8.dp,
                sectionSpacing = 16.dp
            )
        } else {
            DiscoverCardMetrics(
                artistImage = 90.dp,
                albumImage = 110.dp,
                genreWidth = 140.dp,
                genreLabelLines = 1,
                trackImage = 48.dp,
                trackWidth = 200.dp,
                title = typography.labelMedium,
                subtitle = typography.labelSmall,
                genreLabel = typography.titleSmall,
                genreLabelPadding = 12.dp,
                sectionSpacing = 24.dp
            )
        }
    }
}

@Composable
private fun rememberDiscoverRowHeights(metrics: DiscoverCardMetrics): DiscoverRowHeights {
    val density = LocalDensity.current
    return remember(metrics, density) {
        with(density) {
            val title = metrics.title.lineHeight.toDp()
            val subtitle = metrics.subtitle.lineHeight.toDp()
            DiscoverRowHeights(
                artist = metrics.artistImage + CardTextGap + title,
                album = metrics.albumImage + CardTextGap + title + subtitle,
                // A playlist name may take two lines and has no subtitle under it.
                playlist = metrics.albumImage + CardTextGap + title * 2,
                track = maxOf(metrics.trackImage, title + subtitle),
                genre = metrics.genreHeight
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onArtistClick: (Artist) -> Unit,
    onAlbumClick: (Album) -> Unit,
    onPlaylistClick: (Playlist) -> Unit,
    onPodcastClick: (BrowseItem) -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToSearch: () -> Unit,
    onConfigureServer: () -> Unit = onNavigateToSettings,
    viewModel: DiscoverViewModel = hiltViewModel()
) {
    val sections by viewModel.sections.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val isRefreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()
    val radioOverlayGenre by viewModel.radioOverlayGenre.collectAsStateWithLifecycle()
    val isBuildingSmartMix by viewModel.isBuildingSmartMix.collectAsStateWithLifecycle()
    val isAiBuildingSmartMix by viewModel.isAiBuildingSmartMix.collectAsStateWithLifecycle()
    val smartMixMessage by viewModel.smartMixMessage.collectAsStateWithLifecycle()
    val canDescribeMix by viewModel.canDescribeMix.collectAsStateWithLifecycle()
    val recentMixRequests by viewModel.recentMixRequests.collectAsStateWithLifecycle()
    val startedMixName by viewModel.startedMixName.collectAsStateWithLifecycle()
    var showDescribeMixDialog by rememberSaveable { mutableStateOf(false) }
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val connectionProbe by viewModel.connectionProbe.collectAsStateWithLifecycle()
    val pullToRefreshState = rememberPullToRefreshState()
    var showConnectionDialog by rememberSaveable { mutableStateOf(false) }
    val guard = rememberConnectionGuard()
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val cardMetrics = rememberDiscoverCardMetrics(isLandscape)
    val rowHeights = rememberDiscoverRowHeights(cardMetrics)
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        floatingActionButton = {
            if (connectionState is ConnectionState.Connected) {
                SmartMixFab(
                    isBusy = isBuildingSmartMix,
                    message = smartMixMessage,
                    onMessageShown = { viewModel.clearSmartMixMessage() },
                    onClick = { guard { viewModel.makePlaylistForMe() } },
                    // Only with the AI engine on: the classic engine cannot follow a description.
                    onLongClick = if (canDescribeMix) ({ guard { showDescribeMixDialog = true } }) else null,
                    // Beside the centred player in landscape there is room for the icon
                    // only: the label, the margin and the camera cutout together need more
                    // than the space the player leaves, so the two used to touch.
                    compact = isLandscape,
                    modifier = Modifier.padding(bottom = smartMixBottomInset())
                )
            }
        },
        topBar = {
            TopAppBar(
                // The mark and the app's name used to sit here. They cost a full app bar
                // on the start destination to tell somebody which app they had just
                // opened, and the search this replaced them with is the thing people
                // reach for most and used to need a trip to another tab.
                title = { SearchEntryField(onClick = onNavigateToSearch) },
                // The bar's own 64dp is a sixth of a landscape screen; the field in it is
                // 44dp, so 52dp still gives it air above and below.
                expandedHeight = if (isLandscape) 52.dp else TopAppBarDefaults.TopAppBarExpandedHeight,
                actions = {
                    MdIconButton(onClick = { showConnectionDialog = true }) {
                        ConnectionStatusIcon(connectionState = connectionState)
                    }
                    MdIconButton(onClick = onNavigateToSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                }
            )
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            val isDisconnected = connectionState is ConnectionState.Disconnected ||
                connectionState is ConnectionState.Error
            if (isLoading && sections.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            } else if (sections.isEmpty() && isDisconnected) {
                EmptyStateView(onConfigureServer)
            } else {
                MdPullToRefreshBox(
                    isRefreshing = isRefreshing,
                    onRefresh = { viewModel.refresh() },
                    state = pullToRefreshState,
                    modifier = Modifier.fillMaxSize()
                ) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().fadingEdges(),
                        verticalArrangement = Arrangement.spacedBy(cardMetrics.sectionSpacing),
                        contentPadding = PaddingValues(top = 8.dp, bottom = LocalMiniPlayerPadding.current + 96.dp)
                    ) {
                        itemsIndexed(
                            items = sections,
                            key = { _, section -> sectionKey(section) },
                            contentType = { _, section -> section::class.simpleName ?: "section" }
                        ) { _, section ->
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                when (section) {
                                    is DiscoverSection.ArtistSection -> {
                                        SectionHeader(section.title)
                                        ArtistRow(
                                            artists = section.artists,
                                            onArtistClick = onArtistClick,
                                            metrics = cardMetrics,
                                            modifier = Modifier.height(rowHeights.artist)
                                        )
                                    }
                                    is DiscoverSection.AlbumSection -> {
                                        SectionHeader(section.title)
                                        AlbumRow(
                                            albums = section.albums,
                                            onAlbumClick = onAlbumClick,
                                            metrics = cardMetrics,
                                            modifier = Modifier.height(rowHeights.album)
                                        )
                                    }
                                    is DiscoverSection.PlaylistSection -> {
                                        SectionHeader(section.title)
                                        PlaylistRow(
                                            playlists = section.playlists,
                                            onPlaylistClick = onPlaylistClick,
                                            metrics = cardMetrics,
                                            modifier = Modifier.height(rowHeights.playlist)
                                        )
                                    }
                                    is DiscoverSection.TrackSection -> {
                                        SectionHeader(section.title)
                                        TrackRow(
                                            tracks = section.tracks,
                                            onTrackClick = { track -> viewModel.play(track.uri) },
                                            metrics = cardMetrics,
                                            modifier = Modifier.height(rowHeights.track)
                                        )
                                    }
                                    is DiscoverSection.GenreRadioSection -> {
                                        SectionHeader(section.title)
                                        GenreRow(
                                            genres = section.genres,
                                            onGenreClick = { genre ->
                                                guard { viewModel.startGenreRadio(genre.name) }
                                            },
                                            metrics = cardMetrics,
                                            modifier = Modifier.height(rowHeights.genre)
                                        )
                                    }
                                    is DiscoverSection.BrowseSection -> {
                                        SectionHeader(section.title)
                                        BrowseRow(
                                            items = section.items,
                                            onItemClick = { item ->
                                                when (item.homeTap(PHONE_PAGE_TYPES)) {
                                                    HomeItemTap.PLAY -> guard { viewModel.play(item.uri) }
                                                    HomeItemTap.GENRE_RADIO ->
                                                        guard { viewModel.startGenreRadio(item.name) }
                                                    HomeItemTap.OPEN -> when (MediaType.fromApi(item.mediaType)) {
                                                        MediaType.ARTIST -> onArtistClick(item.toArtist())
                                                        MediaType.ALBUM -> onAlbumClick(item.toAlbum())
                                                        MediaType.PLAYLIST -> onPlaylistClick(item.toPlaylist())
                                                        MediaType.PODCAST -> onPodcastClick(item)
                                                        else -> Unit
                                                    }
                                                }
                                            },
                                            metrics = cardMetrics,
                                            modifier = Modifier.height(rowHeights.album)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Radio start overlay
            if (radioOverlayGenre != null) {
                RadioStartOverlay(genre = radioOverlayGenre ?: "")
            }

            // Smart mix overlay
            if (isBuildingSmartMix || startedMixName != null) {
                SmartMixOverlay(
                    byAi = isAiBuildingSmartMix,
                    startedName = startedMixName.takeIf { !isBuildingSmartMix },
                    onNameShown = viewModel::clearStartedMixName
                )
            }
        }
    }

    if (showDescribeMixDialog) {
        DescribeMixDialog(
            recentRequests = recentMixRequests,
            onDismiss = { showDescribeMixDialog = false },
            onConfirm = { request ->
                showDescribeMixDialog = false
                viewModel.describeMix(request)
            }
        )
    }

    LaunchedEffect(showConnectionDialog) {
        if (showConnectionDialog) {
            viewModel.startContinuousConnectionProbe()
        } else {
            viewModel.stopContinuousConnectionProbe()
        }
    }

    if (showConnectionDialog) {
        ConnectionStatusDialog(
            connectionState = connectionState,
            probeState = connectionProbe,
            onDismiss = { showConnectionDialog = false }
        )
    }
}

@Composable
private fun EmptyStateView(onConfigureServer: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                Icons.Default.CloudOff,
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                "Not connected to Music Assistant",
                style = MaterialTheme.typography.bodyLarge
            )
            Spacer(modifier = Modifier.height(16.dp))
            MdButton(onClick = onConfigureServer) {
                Text("Configure Server")
            }
        }
    }
}

@Composable
private fun SmartMixFab(
    isBusy: Boolean,
    message: String?,
    onMessageShown: () -> Unit,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    compact: Boolean,
    modifier: Modifier = Modifier
) {
    val sparkleScale = remember { Animatable(1f) }
    val idle = !isBusy && message.isNullOrBlank()

    // The Material button takes a click only, so the long press is read from its interactions.
    // A press held for the platform's long press time opens the dialog and marks the press, and
    // the click that follows when the finger lifts is then dropped. A press that ends or is
    // cancelled earlier (the finger left the button, a scroll took over) stops the wait, so it
    // opens nothing. The mark is cleared by the click it drops, by a cancel (the dialog took
    // over the press, so no click follows), or by the next press, not by the release, because
    // the click of a press may arrive after its release. An accessibility click comes with no
    // press, so it finds the mark cleared.
    val interactions = remember { MutableInteractionSource() }
    val longPressed = remember { mutableStateOf(false) }
    val longPressMs = LocalViewConfiguration.current.longPressTimeoutMillis
    val haptics = LocalHapticFeedback.current
    val currentOnLongClick by rememberUpdatedState(onLongClick)
    val currentIdle by rememberUpdatedState(idle)
    LaunchedEffect(interactions) {
        var waiting: Job? = null
        interactions.interactions.collect { interaction ->
            when (interaction) {
                is PressInteraction.Press -> {
                    longPressed.value = false
                    waiting?.cancel()
                    waiting = launch {
                        delay(longPressMs)
                        val open = currentOnLongClick
                        if (open != null && currentIdle) {
                            longPressed.value = true
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            open()
                        }
                    }
                }
                is PressInteraction.Release -> waiting?.cancel()
                // A press the dialog took over ends with a cancel and no click, so its mark goes here.
                is PressInteraction.Cancel -> {
                    waiting?.cancel()
                    longPressed.value = false
                }
            }
        }
    }

    // Keep the message visible in the FAB for a bit, then collapse back to "Smart Mix"
    // by asking the ViewModel to clear it. Calling onMessageShown BEFORE the delay would
    // cancel this LaunchedEffect (message key changes to null), leaving the FAB stuck.
    LaunchedEffect(message) {
        if (!message.isNullOrBlank()) {
            delay(SMART_MIX_MESSAGE_MS)
            onMessageShown()
        }
    }
    val displayMessage = message?.takeIf { it.isNotBlank() }

    LaunchedWhileVisible(isBusy, displayMessage) {
        if (!isBusy && displayMessage == null) {
            val framesPerPulse = 24          // 24 * 50ms = 1.2s per pulse
            val pi = Math.PI.toFloat()
            while (true) {
                repeat(2) {                  // 2 magnify pulses
                    repeat(framesPerPulse) { i ->
                        delay(50)            // ~20fps, Choreographer-independent
                        val t = kotlin.math.sin(pi * i / framesPerPulse)
                        sparkleScale.snapTo(1f + t * 0.15f)  // 1.0 → 1.15 → 1.0
                    }
                }
                sparkleScale.snapTo(1f)
                delay(3000)
            }
        } else {
            sparkleScale.snapTo(1f)
        }
    }

    val displayLabel = displayMessage ?: "Smart Mix"
    // A compact button still opens out for a message, which is short-lived and is the only
    // way the result of a build reaches the screen.
    val expanded = !compact || displayMessage != null

    ExtendedFloatingActionButton(
        onClick = {
            if (longPressed.value) {
                longPressed.value = false
            } else if (!isBusy && displayMessage == null) {
                onClick()
            }
        },
        interactionSource = interactions,
        // No animateContentSize here: it clips to the rectangular layout bounds,
        // which cuts the FAB's real elevation shadow at the rounded corners (ugly
        // in light mode). The label's AnimatedContent already animates the width
        // smoothly via its SizeTransform, and the elevation shadow now renders in
        // full (like the mini player's).
        // The elevation below is what the platform draws, and in this theme it is black
        // under a button that is nearly black, so it disappears. This one is drawn and
        // set by its own colour, and it lands on album art rather than on the background,
        // which is where a shadow has something to darken.
        modifier = modifier
            .dropShadow(
                shape = CircleShape,
                color = FAB_SHADOW_COLOR,
                blurRadius = FAB_SHADOW_BLUR
            )
            // The long press has no visible hint, so a screen reader gets it as an action.
            .semantics {
                if (onLongClick != null && idle) {
                    customActions = listOf(CustomAccessibilityAction("Describe a mix") { onLongClick(); true })
                }
            },
        expanded = expanded,
        shape = CircleShape,
        containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(3.dp),
        contentColor = MaterialTheme.colorScheme.onSurface,
        elevation = androidx.compose.material3.FloatingActionButtonDefaults.elevation(
            defaultElevation = 6.dp
        ),
        icon = {
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = Color(0xFFD8D8D8)
                )
            } else {
                Icon(
                    Icons.Default.AutoAwesome,
                    // The label says it while it shows; collapsed, the icon is all there is.
                    contentDescription = if (expanded) null else displayLabel,
                    modifier = Modifier.graphicsLayer {
                        scaleX = sparkleScale.value
                        scaleY = sparkleScale.value
                    }
                )
            }
        },
        text = {
            AnimatedContent(
                targetState = displayLabel,
                transitionSpec = {
                    (fadeIn(tween(220)) + slideInHorizontally(tween(260)) { width -> width / 3 })
                        .togetherWith(
                            fadeOut(tween(180)) + slideOutHorizontally(tween(200)) { width -> -width / 3 }
                        )
                },
                label = "SmartMixFabText"
            ) { text ->
                Text(
                    text = text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    )
}

private const val SMART_MIX_MESSAGE_MS = 3_500L

/**
 * Asks what the listener wants to hear, for a described AI mix. The last requests that built a
 * mix are offered below the field; a tap puts one into it.
 */
@Composable
private fun DescribeMixDialog(
    recentRequests: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Describe your mix") },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = cutWhole(it, MAX_MIX_REQUEST_CHARS) },
                    label = { Text("What do you want to hear?") },
                    placeholder = { Text("Trip hop like Massive Attack and Tricky") },
                    supportingText = { Text("${text.length} / $MAX_MIX_REQUEST_CHARS") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                if (recentRequests.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Recent",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    recentRequests.forEach { request ->
                        Text(
                            text = request,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { text = request }
                                .padding(vertical = 8.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Your text is sent to the AI provider. The last five requests are kept on this device.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            MdTextButton(onClick = { onConfirm(text) }, enabled = sanitizeMixRequest(text).isNotEmpty()) { Text("Create mix") }
        },
        dismissButton = { MdTextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/**
 * Connection indicator in the top bar.
 *
 * The MA server cannot tell us it is restarting: it emits `core_state_updated status=stopping` but
 * tears the socket down before that frame is delivered (verified on device, only `status=running`
 * ever arrives, after reconnect). So the only observable signal is the connection itself. We blink
 * the cloud red while the server is unreachable *after having been connected once* (a real drop,
 * which is what a restart looks like from here), and on the way back we flash it green once.
 *
 * Animations use the project fixed-step pattern (no infinite transitions); animated values are read
 * only in the draw phase via `graphicsLayer` (this icon is not elevated, so no offscreen compositing).
 */
@Composable
private fun ConnectionStatusIcon(connectionState: ConnectionState) {
    val isConnected = connectionState is ConnectionState.Connected
    val successGreen = Color(0xFF4CAF50)

    // Only react to a drop, never to the first connect on launch.
    var everConnected by remember { mutableStateOf(false) }
    var wasDown by remember { mutableStateOf(false) }
    var returnFlash by remember { mutableStateOf(0) }
    LaunchedEffect(isConnected) {
        if (isConnected) {
            if (everConnected && wasDown) returnFlash++   // came back after a drop
            everConnected = true
            wasDown = false
        } else if (everConnected) {
            wasDown = true
        }
    }
    val down = everConnected && !isConnected

    // Red blink while unreachable.
    val pulse = remember { Animatable(1f) }
    LaunchedWhileVisible(down) {
        if (down) {
            val frames = 20              // 20 * 50ms = 1s per cycle, ~20fps
            val pi = Math.PI.toFloat()
            while (true) {
                repeat(frames) { i ->
                    delay(50)            // Choreographer-independent
                    pulse.snapTo(1f - kotlin.math.sin(pi * i / frames) * 0.7f)  // 1.0 -> 0.3 -> 1.0
                }
            }
        } else {
            pulse.snapTo(1f)
        }
    }

    // One-shot green "back online" flash when the connection returns after a drop.
    val flash = remember { Animatable(0f) }
    LaunchedEffect(returnFlash) {
        if (returnFlash > 0) {
            val frames = 12
            val pi = Math.PI.toFloat()
            repeat(2) {                  // two quick pulses, ~1.2s total
                repeat(frames) { i ->
                    delay(50)
                    flash.snapTo(kotlin.math.sin(pi * i / frames))   // 0 -> 1 -> 0
                }
            }
            flash.snapTo(0f)
        }
    }

    if (down) {
        Icon(
            Icons.Default.CloudOff,
            contentDescription = "Server unreachable",
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.graphicsLayer { alpha = pulse.value }
        )
        return
    }

    val flashing = flash.value > 0.01f
    val (icon, tint) = when (connectionState) {
        is ConnectionState.Connected ->
            Icons.Default.Cloud to if (flashing) successGreen else MaterialTheme.colorScheme.primary
        is ConnectionState.Connecting -> Icons.Default.CloudSync to MaterialTheme.colorScheme.tertiary
        is ConnectionState.Disconnected -> Icons.Default.CloudOff to MaterialTheme.colorScheme.error
        is ConnectionState.Error -> Icons.Default.CloudOff to MaterialTheme.colorScheme.error
    }
    Icon(
        icon,
        contentDescription = "Connection status",
        tint = tint,
        modifier = Modifier.graphicsLayer {
            val s = 1f + flash.value * 0.3f   // brief scale pop on the green flash
            scaleX = s
            scaleY = s
        }
    )
}

@Composable
private fun ConnectionStatusDialog(
    connectionState: ConnectionState,
    probeState: ConnectionProbeState,
    onDismiss: () -> Unit
) {
    val statusText = when (connectionState) {
        is ConnectionState.Connected -> "Connected (v${connectionState.serverInfo.serverVersion})"
        is ConnectionState.Connecting -> "Reconnecting..."
        is ConnectionState.Disconnected -> "Server unreachable"
        is ConnectionState.Error -> "Server unreachable: ${connectionState.message}"
    }
    val statusColor = when (connectionState) {
        is ConnectionState.Connected -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.error
    }
    val historySamples = probeState.historyMs.filter { it > 0L }
    val avgMs = if (historySamples.isNotEmpty()) historySamples.average().toInt() else null
    val hasGraphData = historySamples.isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Connection Status") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(statusText, style = MaterialTheme.typography.bodyMedium, color = statusColor)

                if (hasGraphData) {
                    ConnectionLatencyGraph(samples = probeState.historyMs)
                } else if (probeState.error != null) {
                    Text(
                        text = probeState.error,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    Text("No RTT data yet", style = MaterialTheme.typography.bodyMedium)
                }

                if (avgMs != null) {
                    Text(
                        text = "Roundtrip: avg ${avgMs}ms",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }

                if (probeState.failedSamples > 0) {
                    Text(
                        text = "Failed samples: ${probeState.failedSamples}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            MdTextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun ConnectionLatencyGraph(samples: List<Long>) {
    val filtered = samples.takeLast(24)
    if (filtered.size < 2) return

    val validSamples = filtered.filter { it > 0L }
    val maxSample = (validSamples.maxOrNull() ?: 1L).toFloat().coerceAtLeast(1f)
    val minSample = (validSamples.minOrNull() ?: 0L)
    val currentSample = validSamples.lastOrNull()
    val lineColor = MaterialTheme.colorScheme.primary
    val fillColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
    val errorColor = MaterialTheme.colorScheme.error.copy(alpha = 0.35f)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(84.dp)
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 34.dp, end = 40.dp)
        ) {
            val stepX = size.width / (filtered.lastIndex.coerceAtLeast(1))
            val topInset = 6.dp.toPx()
            val bottomInset = 6.dp.toPx()
            val graphHeight = (size.height - topInset - bottomInset).coerceAtLeast(1f)

            val smoothedSamples = filtered.mapIndexed { index, sample ->
                if (sample <= 0L) {
                    0f
                } else {
                    val prev = filtered.getOrNull(index - 1)?.takeIf { it > 0L }?.toFloat() ?: sample.toFloat()
                    val next = filtered.getOrNull(index + 1)?.takeIf { it > 0L }?.toFloat() ?: sample.toFloat()
                    ((prev * 0.2f) + (sample.toFloat() * 0.6f) + (next * 0.2f))
                }
            }

            val points = smoothedSamples.mapIndexed { index, sample ->
                val x = stepX * index
                val normalized = if (sample <= 0f) 0f else (sample / maxSample).coerceIn(0f, 1f)
                val y = size.height - bottomInset - (normalized * graphHeight)
                Offset(x, y)
            }

            val linePath = Path()
            val fillPath = Path()
            linePath.moveTo(points.first().x, points.first().y)
            fillPath.moveTo(points.first().x, size.height - bottomInset)
            fillPath.lineTo(points.first().x, points.first().y)

            for (i in 1 until points.size) {
                val previous = points[i - 1]
                val current = points[i]
                val midX = (previous.x + current.x) / 2f
                val midY = (previous.y + current.y) / 2f
                linePath.quadraticTo(previous.x, previous.y, midX, midY)
                fillPath.quadraticTo(previous.x, previous.y, midX, midY)
            }

            linePath.lineTo(points.last().x, points.last().y)
            fillPath.lineTo(points.last().x, points.last().y)

            fillPath.lineTo(points.last().x, size.height - bottomInset)
            fillPath.close()

            drawPath(path = fillPath, color = fillColor)
            drawPath(
                path = linePath,
                color = lineColor,
                style = Stroke(width = 3.dp.toPx())
            )

            filtered.forEachIndexed { index, sample ->
                if (sample <= 0L) {
                    val x = stepX * index
                    drawLine(
                        color = errorColor,
                        start = Offset(x, topInset),
                        end = Offset(x, size.height - bottomInset),
                        strokeWidth = 2.dp.toPx()
                    )
                }
            }
        }

        Text(
            text = "${maxSample.toInt()}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.TopStart)
        )
        Text(
            text = "${minSample}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.BottomStart)
        )
        currentSample?.let {
            Text(
                text = "${it}ms",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.align(Alignment.CenterEnd)
            )
        }
    }
}

@Composable
private fun RadioStartOverlay(genre: String) {
    var phrase by remember { mutableStateOf(radioStartPhrases.random()) }

    LaunchedEffect(genre) {
        while (true) {
            delay(800)
            phrase = radioStartPhrases.random()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            EqualizerBars(
                modifier = Modifier.height(48.dp),
                barWidth = 6.dp,
                spacing = 4.dp,
                barCount = 5,
                bpm = 120,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = "Tuning into $genre Radio",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = phrase,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * The overlay of a Smart Mix that is being built. With [startedName], the name of an AI mix
 * that has just started, it shows that name until the ViewModel clears it; a tap closes it at
 * once through [onNameShown].
 */
@Composable
private fun SmartMixOverlay(byAi: Boolean, startedName: String? = null, onNameShown: () -> Unit = {}) {
    var phrase by remember { mutableStateOf(smartMixPhrases.random()) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(800)
            phrase = smartMixPhrases.random()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f))
            .then(if (startedName != null) Modifier.clickable(onClick = onNameShown) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            EqualizerBars(
                modifier = Modifier.height(48.dp),
                barWidth = 6.dp,
                spacing = 4.dp,
                barCount = 5,
                bpm = 120,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = startedName ?: if (byAi) "Creating AI Smart Mix" else "Creating Smart Mix",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = when {
                    startedName != null -> AI_MIX_STARTED_PHRASE
                    byAi -> AI_MIX_PHRASE
                    else -> phrase
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * How far above the bottom the Smart Mix button sits.
 *
 * In portrait it clears the collapsed player, which runs the full width. In landscape the
 * player stops at a readable width and centres, leaving the space beside it free, so the
 * button moves down into that space and lines up with the player's own middle instead of
 * floating above a bar that is no longer under it.
 *
 * The Scaffold already keeps its button [SCAFFOLD_FAB_SPACING] above the bottom, so that
 * part is taken back out. Leaving it in put the button 16dp above the player's middle.
 *
 * With no player on screen there is nothing to clear or line up with, and the value is
 * zero either way.
 */
@Composable
private fun smartMixBottomInset(): Dp {
    val playerInset = LocalMiniPlayerPadding.current
    if (playerInset == 0.dp) return 0.dp
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    return if (isLandscape) {
        MiniPlayerGeometry.Margin - SCAFFOLD_FAB_SPACING +
            (MiniPlayerGeometry.CollapsedHeight - EXTENDED_FAB_HEIGHT) / 2
    } else {
        playerInset
    }
}

/** What an `ExtendedFloatingActionButton` measures, which Material does not expose. */
private val EXTENDED_FAB_HEIGHT = 56.dp

/** The gap Material's Scaffold leaves under its button, which it does not expose either. */
private val SCAFFOLD_FAB_SPACING = 16.dp

/**
 * The way into search from the start destination.
 *
 * It is a button dressed as the field on the search screen, not a field of its own: tapping
 * it opens that screen, which already focuses its input when it opens. A real field here
 * would mean a second copy of the search rules, and those were rewritten and covered with
 * tests only after they reached a reporter, so there is no version of this worth having
 * twice.
 */
@Composable
private fun SearchEntryField(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .height(SearchFieldDefaults.Height)
            .semantics { contentDescription = "Search" }
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(horizontal = 14.dp)
        ) {
            Icon(
                Icons.Default.Search,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Search",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(horizontal = 16.dp)
    )
}

private fun sectionKey(section: DiscoverSection): String {
    return "${section::class.simpleName}:${section.title}"
}

@Composable
private fun rememberSizedImageModel(
    url: String?,
    widthPx: Int,
    heightPx: Int = widthPx
): Any? {
    if (url == null) return null
    val context = LocalContext.current
    return remember(url, widthPx, heightPx, context) {
        ImageRequest.Builder(context)
            .data(url)
            .size(widthPx, heightPx)
            .crossfade(false)
            .build()
    }
}

@Composable
private fun ArtistRow(
    artists: List<Artist>,
    onArtistClick: (Artist) -> Unit,
    metrics: DiscoverCardMetrics,
    modifier: Modifier = Modifier
) {
    LazyRow(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(artists, key = { it.uri }) { artist ->
            ArtistCard(artist = artist, metrics = metrics, onClick = { onArtistClick(artist) })
        }
    }
}

@Composable
private fun ArtistCard(
    artist: Artist,
    metrics: DiscoverCardMetrics,
    onClick: () -> Unit
) {
    val density = LocalDensity.current
    val interactionSource = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .width(metrics.artistImage)
            .semantics { contentDescription = artist.name }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            ),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        AsyncImage(
            model = rememberSizedImageModel(
                artist.imageUrl,
                widthPx = with(density) { metrics.artistImage.roundToPx() }
            ),
            contentDescription = null,
            modifier = Modifier
                .size(metrics.artistImage)
                .clip(CircleShape)
                .background(Color(0x1F888888), CircleShape),
            contentScale = ContentScale.Crop
        )
        Spacer(modifier = Modifier.height(CardTextGap))
        Text(
            text = artist.name,
            style = metrics.title,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun AlbumRow(
    albums: List<Album>,
    onAlbumClick: (Album) -> Unit,
    metrics: DiscoverCardMetrics,
    modifier: Modifier = Modifier
) {
    LazyRow(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(albums, key = { it.uri }) { album ->
            AlbumCard(album = album, metrics = metrics, onClick = { onAlbumClick(album) })
        }
    }
}

@Composable
private fun AlbumCard(
    album: Album,
    metrics: DiscoverCardMetrics,
    onClick: () -> Unit
) {
    val density = LocalDensity.current
    val interactionSource = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .width(metrics.albumImage)
            .semantics {
                contentDescription = if (album.artistNames.isNotBlank()) {
                    "${album.name}, ${album.artistNames}"
                } else {
                    album.name
                }
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
    ) {
        MediaArtwork(
            model = rememberSizedImageModel(
                album.imageUrl,
                widthPx = with(density) { metrics.albumImage.roundToPx() }
            ),
            contentDescription = null,
            fallbackIcon = Icons.Default.Album,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
        )
        Spacer(modifier = Modifier.height(CardTextGap))
        Text(
            text = album.name,
            style = metrics.title,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = formatAlbumTypeYear(album.albumType, album.year).ifBlank {
                album.artistNames.ifBlank { "\u00A0" }
            },
            style = metrics.subtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun PlaylistRow(
    playlists: List<Playlist>,
    onPlaylistClick: (Playlist) -> Unit,
    metrics: DiscoverCardMetrics,
    modifier: Modifier = Modifier
) {
    LazyRow(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(playlists, key = { it.uri }) { playlist ->
            // A playlist without art (MA's own system playlists among them) gets the app's
            // placeholder rather than an empty square.
            SquareCard(
                title = playlist.name,
                subtitle = null,
                imageUrl = playlist.imageUrl,
                fallbackIcon = Icons.AutoMirrored.Filled.QueueMusic,
                metrics = metrics,
                onClick = { onPlaylistClick(playlist) }
            )
        }
    }
}

/** The pages the phone has for an item of a home row; every other type plays. */
private val PHONE_PAGE_TYPES = setOf(MediaType.ARTIST, MediaType.ALBUM, MediaType.PLAYLIST, MediaType.PODCAST)

private fun fallbackIconFor(item: BrowseItem): ImageVector = when (MediaType.fromApi(item.mediaType)) {
    MediaType.RADIO -> Icons.Default.Radio
    MediaType.AUDIOBOOK -> Icons.AutoMirrored.Filled.MenuBook
    MediaType.PODCAST, MediaType.PODCAST_EPISODE -> Icons.Default.Podcasts
    MediaType.ARTIST -> Icons.Default.Person
    MediaType.ALBUM -> Icons.Default.Album
    MediaType.PLAYLIST -> Icons.AutoMirrored.Filled.QueueMusic
    else -> Icons.Default.MusicNote
}

@Composable
private fun BrowseRow(
    items: List<BrowseItem>,
    onItemClick: (BrowseItem) -> Unit,
    metrics: DiscoverCardMetrics,
    modifier: Modifier = Modifier
) {
    LazyRow(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(items, key = { it.uri }) { item ->
            SquareCard(
                title = item.name,
                subtitle = item.typeLabel,
                imageUrl = item.imageUrl,
                fallbackIcon = fallbackIconFor(item),
                metrics = metrics,
                onClick = { onItemClick(item) }
            )
        }
    }
}

/** A square cover with its name; the name takes two lines when there is no [subtitle]. */
@Composable
private fun SquareCard(
    title: String,
    subtitle: String?,
    imageUrl: String?,
    fallbackIcon: ImageVector,
    metrics: DiscoverCardMetrics,
    onClick: () -> Unit
) {
    val density = LocalDensity.current
    val interactionSource = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .width(metrics.albumImage)
            .semantics { contentDescription = listOfNotNull(title, subtitle).joinToString(", ") }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
    ) {
        MediaArtwork(
            model = rememberSizedImageModel(
                imageUrl,
                widthPx = with(density) { metrics.albumImage.roundToPx() }
            ),
            contentDescription = null,
            fallbackIcon = fallbackIcon,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
        )
        Spacer(modifier = Modifier.height(CardTextGap))
        Text(
            text = title,
            style = metrics.title,
            maxLines = if (subtitle == null) 2 else 1,
            overflow = TextOverflow.Ellipsis
        )
        if (subtitle != null) {
            Text(
                text = subtitle,
                style = metrics.subtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TrackRow(
    tracks: List<Track>,
    onTrackClick: (Track) -> Unit,
    metrics: DiscoverCardMetrics,
    modifier: Modifier = Modifier
) {
    LazyRow(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(tracks, key = { it.uri }) { track ->
            TrackCard(track = track, metrics = metrics, onClick = { onTrackClick(track) })
        }
    }
}

@Composable
private fun TrackCard(
    track: Track,
    metrics: DiscoverCardMetrics,
    onClick: () -> Unit
) {
    val density = LocalDensity.current
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .width(metrics.trackWidth)
            .semantics {
                contentDescription = if (track.artistNames.isNotBlank()) {
                    "${track.name}, ${track.artistNames}"
                } else {
                    track.name
                }
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AsyncImage(
            model = rememberSizedImageModel(
                track.imageUrl,
                widthPx = with(density) { metrics.trackImage.roundToPx() }
            ),
            contentDescription = null,
            modifier = Modifier
                .size(metrics.trackImage)
                .clip(MaterialTheme.shapes.small)
                .background(Color(0x1F888888), MaterialTheme.shapes.small),
            contentScale = ContentScale.Crop
        )
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.name,
                style = metrics.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = track.artistNames.ifBlank { "\u00A0" },
                style = metrics.subtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun GenreRow(
    genres: List<GenreItem>,
    onGenreClick: (GenreItem) -> Unit,
    metrics: DiscoverCardMetrics,
    modifier: Modifier = Modifier
) {
    LazyRow(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(genres, key = { it.name }) { genre ->
            GenreChip(genre = genre, metrics = metrics, onClick = { onGenreClick(genre) })
        }
    }
}

@Composable
private fun GenreChip(
    genre: GenreItem,
    metrics: DiscoverCardMetrics,
    onClick: () -> Unit
) {
    val density = LocalDensity.current
    val interactionSource = remember { MutableInteractionSource() }
    val (bgA, bgB, glow) = remember(genre.name) { genrePalette(genre.name) }
    ElevatedCard(
        shape = MaterialTheme.shapes.medium
    ) {
        Box(
            modifier = Modifier
                .width(metrics.genreWidth)
                .height(metrics.genreHeight)
                .background(
                    brush = Brush.linearGradient(
                        colors = listOf(bgA, bgB)
                    )
                )
                .semantics { contentDescription = genre.name }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick
                ),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        drawContent()
                        drawCircle(
                            color = glow,
                            radius = size.minDimension * 0.42f,
                            center = Offset(size.width * 0.18f, size.height * 0.24f)
                        )
                        drawCircle(
                            color = glow.copy(alpha = glow.alpha * 0.55f),
                            radius = size.minDimension * 0.34f,
                            center = Offset(size.width * 0.82f, size.height * 0.78f)
                        )
                    }
            )
            genre.imageUrl?.let { url ->
                AsyncImage(
                    model = rememberSizedImageModel(
                        url = url,
                        widthPx = with(density) { metrics.genreWidth.roundToPx() },
                        heightPx = with(density) { metrics.genreHeight.roundToPx() }
                    ),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    alpha = 0.3f
                )
            }
            Text(
                text = genre.name,
                style = metrics.genreLabel.copy(
                    shadow = Shadow(
                        color = Color.Black.copy(alpha = 0.35f),
                        blurRadius = 12f
                    )
                ),
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = metrics.genreLabelLines,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = metrics.genreLabelPadding, vertical = 4.dp)
            )
        }
    }
}

/**
 * The Smart Mix button's shade, which falls on whatever art it is floating over.
 *
 * It has no offset, so it sits evenly around the shape rather than below it. A shadow with
 * a direction reads as a light source, and this one and the player's were falling opposite
 * ways on the same screen, which made two parts of the same surface look unrelated.
 */
private val FAB_SHADOW_BLUR = 12.dp
private val FAB_SHADOW_COLOR = Color.Black.copy(alpha = 0.7f)
