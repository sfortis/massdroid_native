package net.asksakis.massdroidv2.ui.screens.nowplaying

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import net.asksakis.massdroidv2.domain.info.AboutText
import net.asksakis.massdroidv2.ui.shared.FadingAutoScrollText
import net.asksakis.massdroidv2.ui.shared.fadingAutoScrollTextHeight
import net.asksakis.massdroidv2.ui.components.isTablet
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.AboutSheet
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.NowPlayingSize
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.artworkBottomInsetPx
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.artworkEdgePx
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.portraitArtSurfaceHeightPx
import net.asksakis.massdroidv2.ui.components.MdIconButton

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.util.Log
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.isSystemInDarkTheme
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.blue
import androidx.core.graphics.green
import androidx.core.graphics.red
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.palette.graphics.Palette
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.Dispatchers
import androidx.compose.animation.core.FastOutSlowInEasing
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.landscapeArtSurfaceHeight
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.KeepScreenOn
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.PlayerOptionsSheet
import net.asksakis.massdroidv2.ui.screens.party.PartyOverlay
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.QualityActionRow
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.SeekBar
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.SendspinStatusSheet
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.TrackInfoSection
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.TransportControls
import net.asksakis.massdroidv2.playback.SleepTimerBridge
import net.asksakis.massdroidv2.ui.components.SleepTimerSheet
import net.asksakis.massdroidv2.ui.permissions.AppPermissionRationales
import net.asksakis.massdroidv2.ui.permissions.rememberNotificationPermissionAsk
import androidx.compose.material.icons.filled.Bedtime
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.QueueSource
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.model.AudioFormatInfo
import net.asksakis.massdroidv2.domain.model.skipAvailability
import net.asksakis.massdroidv2.domain.recommendation.MediaIdentity
import net.asksakis.massdroidv2.ui.components.AddToPlaylistDialog
import net.asksakis.massdroidv2.ui.components.AddToSmartPlaylistDialog
import net.asksakis.massdroidv2.ui.components.SheetDefaults
import net.asksakis.massdroidv2.domain.nfc.NfcTagAction
import net.asksakis.massdroidv2.ui.nfc.NfcWriteChoice
import net.asksakis.massdroidv2.ui.nfc.NfcWriteSheet
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.LyricsSheet
import net.asksakis.massdroidv2.ui.screens.nowplaying.components.SwipeableAlbumArt
import net.asksakis.massdroidv2.ui.shared.AlbumArtBackdrop
import net.asksakis.massdroidv2.ui.shared.backdropGrainAlpha
import net.asksakis.massdroidv2.ui.shared.grain
import net.asksakis.massdroidv2.ui.shared.rememberSettledArtwork

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowPlayingScreen(
    onBack: () -> Unit,
    onNavigateToArtist: (itemId: String, provider: String, name: String) -> Unit = { _, _, _ -> },
    onNavigateToAlbum: (itemId: String, provider: String, name: String) -> Unit = { _, _, _ -> },
    isForeground: Boolean = true,
    /**
     * Insets the top bar keeps clear of. Zero inside the expanding player sheet, which
     * starts below the status bar on its own; the status bar when this screen is a
     * navigation destination (Players screen, a widget tap), where nothing else pads it.
     */
    topBarInsets: WindowInsets = WindowInsets(0, 0, 0, 0),
    viewModel: NowPlayingViewModel = hiltViewModel()
) {
    var showQueueSheet by rememberSaveable { mutableStateOf(false) }
    var showParty by rememberSaveable { mutableStateOf(false) }
    val player by viewModel.selectedPlayer.collectAsStateWithLifecycle()
    val queueState by viewModel.queueState.collectAsStateWithLifecycle()
    // The position is read only where it is shown (the seek bar and the lyrics), so the
    // 500 ms ticker recomposes those and not the whole screen.
    val liveElapsedTime = viewModel.elapsedTime.collectAsStateWithLifecycle()
    val optimisticElapsed = viewModel.optimisticElapsed.collectAsStateWithLifecycle()
    val elapsedTime: () -> Double = remember(liveElapsedTime, optimisticElapsed) {
        {
            val live = liveElapsedTime.value
            val optimistic = optimisticElapsed.value
            if (live > 0.0 || optimistic == null) live else optimistic
        }
    }
    val blockedArtistUris by viewModel.blockedArtistUris.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val isLoadingPlaylists by viewModel.isLoadingPlaylists.collectAsStateWithLifecycle()
    val addingToPlaylistId by viewModel.addingToPlaylistId.collectAsStateWithLifecycle()
    val playlistContainsTrack by viewModel.playlistContainsTrack.collectAsStateWithLifecycle()
    val smartPlaylistsAvailable by viewModel.smartPlaylistsAvailable.collectAsStateWithLifecycle()
    val partyAvailable by viewModel.partyAvailable.collectAsStateWithLifecycle()
    val smartPlaylistSeed by viewModel.smartPlaylistSeed.collectAsStateWithLifecycle()
    val smartPlaylists by viewModel.smartPlaylists.collectAsStateWithLifecycle()
    val isLoadingSmartPlaylists by viewModel.isLoadingSmartPlaylists.collectAsStateWithLifecycle()
    val smartPlaylistPendingId by viewModel.smartPlaylistPendingId.collectAsStateWithLifecycle()

    val currentTrack = queueState?.currentItem?.track
    val currentArtistUri = MediaIdentity.canonicalArtistKey(
        itemId = currentTrack?.artistItemId,
        uri = currentTrack?.artistUri
    )
    val artistBlocked = currentArtistUri?.let { it in blockedArtistUris } ?: false
    val canToggleArtistBlock = currentArtistUri != null
    val allPlayers by viewModel.allPlayers.collectAsStateWithLifecycle()
    var showPlayerMenu by rememberSaveable { mutableStateOf(false) }
    // Whether the tag sheet is open is saved; its choices are captured below.
    var showNfcWrite by rememberSaveable { mutableStateOf(false) }
    // Offered only where there is a chip to write with.
    val nfcContext = androidx.compose.ui.platform.LocalContext.current
    val hasNfc = remember(nfcContext) {
        nfcContext.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_NFC)
    }
    var showTransferSheet by rememberSaveable { mutableStateOf(false) }
    var showLyricsSheet by rememberSaveable { mutableStateOf(false) }
    val lyrics by viewModel.lyrics.collectAsStateWithLifecycle()
    val isLoadingLyrics by viewModel.isLoadingLyrics.collectAsStateWithLifecycle()
    val about by viewModel.about.collectAsStateWithLifecycle()
    val showAboutText by viewModel.showAboutText.collectAsStateWithLifecycle()
    // The sheet keeps the last text it was opened on, so it does not empty while the next
    // track's text is looked up.
    var showAboutSheet by rememberSaveable { mutableStateOf(false) }
    var lastAbout by remember { mutableStateOf<AboutText.Shown?>(null) }
    LaunchedEffect(about) { (about as? AboutText.Shown)?.let { lastAbout = it } }
    val lyricsTimingOffsetMs by viewModel.lyricsTimingOffsetMs.collectAsStateWithLifecycle(initialValue = 0)
    val isSendspinPlayer by viewModel.isSendspinPlayer.collectAsStateWithLifecycle()
    val cachedTrackDisplay by viewModel.cachedTrackDisplay.collectAsStateWithLifecycle()
    val adjacentArtwork by viewModel.adjacentArtwork.collectAsStateWithLifecycle()
    val isAudiobook by viewModel.isAudiobook.collectAsStateWithLifecycle()
    val chapters by viewModel.chapters.collectAsStateWithLifecycle()
    val currentChapterIndex by viewModel.currentChapterIndex.collectAsStateWithLifecycle()
    val title = currentTrack?.name ?: player?.currentMedia?.title
        ?: cachedTrackDisplay?.title ?: "No track"
    // For an audiobook the artist/album lines carry author + chapter progress.
    val artist = if (isAudiobook && currentTrack?.authors?.isNotEmpty() == true) {
        currentTrack.authors.joinToString(", ")
    } else {
        currentTrack?.artistNames ?: player?.currentMedia?.artist
            ?: cachedTrackDisplay?.artist ?: ""
    }
    val album = if (isAudiobook && chapters.isNotEmpty() && currentChapterIndex >= 0) {
        "Chapter ${currentChapterIndex + 1} of ${chapters.size}"
    } else {
        currentTrack?.albumName ?: player?.currentMedia?.album
            ?: cachedTrackDisplay?.album ?: ""
    }
    // What the tag could be written with, captured when the action is tapped. Reading it
    // live let the track advance underneath an open sheet, which silently retargeted the
    // tag, and left the sheet to reopen by itself on the next track that had one. After a
    // rotation the open sheet's choices are rebuilt once from the track playing then.
    var nfcWriteChoices by remember {
        mutableStateOf(
            if (showNfcWrite) nfcWriteChoicesFor(queueState?.source, currentTrack, album) else emptyList()
        )
    }
    val imageUrl = currentTrack?.imageUrl ?: queueState?.currentItem?.imageUrl
        ?: player?.currentMedia?.imageUrl ?: cachedTrackDisplay?.imageUrl
    val duration = currentTrack?.duration ?: queueState?.currentItem?.duration
        ?: player?.currentMedia?.duration ?: cachedTrackDisplay?.duration ?: 0.0
    val audioFormat = queueState?.currentItem?.audioFormat
    val playPauseButton by viewModel.playPauseButton.collectAsStateWithLifecycle()
    val isPlaying = playPauseButton.shownPlaying
    val sleepTimerState by viewModel.sleepTimerBridge.state.collectAsStateWithLifecycle()
    val sleepTimerRemainingMs = viewModel.sleepTimerBridge.remainingMs()
    val sleepTimerRemainingMin = (sleepTimerRemainingMs / 60_000).toInt()
    val sleepTimerActive = sleepTimerState !is SleepTimerBridge.State.Idle
    val sleepTimerLabel = when {
        sleepTimerRemainingMin >= 60 -> "${sleepTimerRemainingMin / 60}h ${sleepTimerRemainingMin % 60}min"
        sleepTimerRemainingMin > 0 -> "${sleepTimerRemainingMin}min"
        sleepTimerRemainingMs > 0 -> "${sleepTimerRemainingMs / 1000}s"
        else -> ""
    }
    var showPlaylistDialog by rememberSaveable { mutableStateOf(false) }
    var showPlayerSettingsDialog by rememberSaveable { mutableStateOf(false) }
    var showSendspinStatusSheet by rememberSaveable { mutableStateOf(false) }
    var showSleepTimerDialog by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(isForeground) {
        if (isForeground) {
            // Pull fresh active-queue state on open. MA pushes position/queue
            // events sparsely, so a freshly-opened player must fetch rather than
            // show stale/empty state until the next (possibly far-off) event.
            viewModel.refreshNowPlaying()
        } else {
            showQueueSheet = false
            showPlayerMenu = false
            showTransferSheet = false
            showLyricsSheet = false
            showPlaylistDialog = false
            showPlayerSettingsDialog = false
            showSendspinStatusSheet = false
            showSleepTimerDialog = false
        }
    }
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    LaunchedEffect(imageUrl, adjacentArtwork.previousImageUrl, adjacentArtwork.nextImageUrl) {
        val imageLoader = context.imageLoader
        listOfNotNull(imageUrl, adjacentArtwork.previousImageUrl, adjacentArtwork.nextImageUrl)
            .distinct()
            .forEach { url ->
                imageLoader.enqueue(
                    ImageRequest.Builder(context)
                        .data(url)
                        .size(768)
                        .crossfade(false)
                        .memoryCachePolicy(CachePolicy.ENABLED)
                        .diskCachePolicy(CachePolicy.ENABLED)
                        .build()
                )
            }
    }

    LaunchedEffect(Unit) {
        viewModel.error.collectLatest { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    // A dislike buries the track permanently and skips past it, so it needs a
    // way back: it is one tap next to the heart and the two are easy to confuse.
    LaunchedEffect(Unit) {
        viewModel.dislikeUndo.collectLatest { undo ->
            val result = snackbarHostState.showSnackbar(
                message = "Won't play \"${undo.trackName}\" again",
                actionLabel = "Undo",
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) viewModel.undoDislike(undo)
        }
    }

    val isDark = isSystemInDarkTheme()
    val surfaceColor = MaterialTheme.colorScheme.surface
    // Follows the track the server has confirmed, and only once it has stayed on
    // it. Skipping through tracks would otherwise repaint the whole screen for
    // each one on the way, and a colour that is about to be replaced is not
    // worth showing. Colouring from the cover the swipe was carrying had the
    // same fault: it started the change with the gesture, so every step of a
    // burst turned the background over.
    val settledArtwork = rememberSettledArtwork(imageUrl)
    val dominantColor by extractDominantColor(settledArtwork, isDark)
    // Kept as a State and read in the draw phase below, so the colour animation on a track
    // change repaints the backdrop without recomposing the screen every frame.
    val animatedColor = animateColorAsState(
        targetValue = dominantColor,
        // Slow enough to read as the background settling rather than switching.
        // A whole screen changing colour needs longer than a control does.
        animationSpec = tween(durationMillis = BACKGROUND_COLOR_DURATION_MS, easing = FastOutSlowInEasing),
        label = "bg_color"
    )
    val gradientAlpha = if (isDark) 0.35f else 0.25f
    // Read from the settled cover, which is what the backdrop draws. Taking it from the
    // live url instead said there was artwork while the backdrop still had none, and the
    // screen sat on a bare scrim for the whole settle delay.
    val hasArtwork = !settledArtwork.isNullOrBlank()

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    // On a tablet every control takes the large size; on a phone each keeps its own (#89).
    val tabletSize = NowPlayingSize.Large.takeIf { isTablet() }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            if (!isLandscape) {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                player?.displayName ?: "Now Playing",
                                style = MaterialTheme.typography.titleMedium
                            )
                            if (sleepTimerActive) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Icon(
                                    Icons.Default.Bedtime,
                                    contentDescription = "Sleep timer active",
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    },
                    navigationIcon = {
                        MdIconButton(onClick = onBack, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Close")
                        }
                    },
                    actions = {
                        MdIconButton(onClick = { showPlayerMenu = true }, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Player options", modifier = Modifier.size(22.dp))
                        }
                    },
                    expandedHeight = 48.dp,
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                    windowInsets = topBarInsets
                )
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        containerColor = Color.Transparent
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(surfaceColor)
        ) {
            if (hasArtwork) {
                // The settled cover, not the live one, for the same reason the colour
                // uses it: skipping through tracks would turn the whole background over
                // for each one passed on the way.
                AlbumArtBackdrop(imageUrl = settledArtwork, isDark = isDark, surfaceColor = surfaceColor)
            } else {
                // No artwork to take the colour from, so fall back to the tint the
                // screen has always had rather than leaving a flat surface.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            drawRect(
                                Brush.verticalGradient(
                                    colors = listOf(animatedColor.value.copy(alpha = gradientAlpha), surfaceColor)
                                )
                            )
                        }
                        .grain(backdropGrainAlpha(isDark))
                )
            }
            if (isLandscape) {
                NowPlayingLandscape(
                    paddingValues = paddingValues,
                    tabletSize = tabletSize,
                    imageUrl = imageUrl,
                    previousImageUrl = adjacentArtwork.previousImageUrl,
                    nextImageUrl = adjacentArtwork.nextImageUrl,
                    title = title,
                    artist = artist,
                    album = album,
                    audioFormat = audioFormat,
                    isPlaying = isPlaying,
                    currentTrack = currentTrack,
                    queueState = queueState,
                    elapsedTime = elapsedTime,
                    duration = duration,
                    player = player,
                    controlsEnabled = player != null,
                    isSendspinPlayer = isSendspinPlayer,
                    sleepTimerActive = sleepTimerActive,
                    viewModel = viewModel,
                    onBack = onBack,
                    onNavigateToQueue = { showQueueSheet = true },
                    onShowPlaylistDialog = {
                        showPlaylistDialog = true
                        viewModel.loadPlaylists(force = true)
                    },
                    onShowLyrics = {
                        Log.d(
                            "LyricsDbg",
                            "request open portrait uri=${currentTrack?.uri} title=${currentTrack?.name} isForeground=$isForeground"
                        )
                        showLyricsSheet = true
                        viewModel.loadLyrics()
                    },
                    onShowSendspinStatus = { showSendspinStatusSheet = true },
                    onShowPlayerMenu = { showPlayerMenu = true },
                    onNavigateToArtist = onNavigateToArtist,
                    onNavigateToAlbum = onNavigateToAlbum
                )
            } else {
                NowPlayingPortrait(
                    paddingValues = paddingValues,
                    tabletSize = tabletSize,
                    imageUrl = imageUrl,
                    previousImageUrl = adjacentArtwork.previousImageUrl,
                    nextImageUrl = adjacentArtwork.nextImageUrl,
                    title = title,
                    artist = artist,
                    album = album,
                    audioFormat = audioFormat,
                    isPlaying = isPlaying,
                    currentTrack = currentTrack,
                    queueState = queueState,
                    elapsedTime = elapsedTime,
                    duration = duration,
                    player = player,
                    controlsEnabled = player != null,
                    isSendspinPlayer = isSendspinPlayer,
                    viewModel = viewModel,
                    onShowPlaylistDialog = {
                        showPlaylistDialog = true
                        viewModel.loadPlaylists(force = true)
                    },
                    onShowLyrics = {
                        Log.d(
                            "LyricsDbg",
                            "request open landscape uri=${currentTrack?.uri} title=${currentTrack?.name} isForeground=$isForeground"
                        )
                        showLyricsSheet = true
                        viewModel.loadLyrics()
                    },
                    onShowSendspinStatus = { showSendspinStatusSheet = true },
                    onNavigateToQueue = { showQueueSheet = true },
                    onNavigateToArtist = onNavigateToArtist,
                    // Switched off in the player options, the text closes as when there is none.
                    about = if (showAboutText) about else AboutText.Absent,
                    onShowAbout = { showAboutSheet = true },
                    onNavigateToAlbum = onNavigateToAlbum
                )
            }
        }
    }

    if (showPlaylistDialog) {
        AddToPlaylistDialog(
            playlists = playlists,
            isLoading = isLoadingPlaylists,
            addingToPlaylistId = addingToPlaylistId,
            onDismiss = { showPlaylistDialog = false },
            onRetry = { viewModel.loadPlaylists(force = true) },
            onPlaylistsVisible = viewModel::onPlaylistsVisible,
            onPlaylistClick = { playlist ->
                viewModel.addCurrentTrackToPlaylist(playlist) {}
            },
            onCreatePlaylist = { name ->
                viewModel.createPlaylistAndAddTrack(name) {
                    showPlaylistDialog = false
                }
            },
            onRemoveFromPlaylist = { playlist ->
                viewModel.removeCurrentTrackFromPlaylist(playlist) {}
            },
            containsTrack = playlistContainsTrack
        )
    }

    if (smartPlaylistSeed != null) {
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

    if (showPlayerMenu) {
        val otherPlayers = allPlayers.filter { it.available && it.playerId != player?.playerId }
        PlayerOptionsSheet(
            artistBlocked = artistBlocked,
            canToggleArtistBlock = canToggleArtistBlock,
            hasOtherPlayers = otherPlayers.isNotEmpty(),
            sleepTimerActive = sleepTimerActive,
            sleepTimerLabel = sleepTimerLabel,
            chapterCount = if (isAudiobook) chapters.size else 0,
            onShowChapters = { showQueueSheet = true },
            onDismiss = { showPlayerMenu = false },
            onPlayerSettings = {
                showPlayerMenu = false
                showPlayerSettingsDialog = true
            },
            onTransferQueue = {
                showPlayerMenu = false
                showTransferSheet = true
            },
            onSleepTimer = { showSleepTimerDialog = true },
            onStartSongRadio = currentTrack?.uri?.let { uri ->
                { viewModel.startSongRadio(uri) }
            },
            onAddToSmartPlaylist = if (smartPlaylistsAvailable && currentTrack?.isSmartPlaylistSeed() == true) {
                {
                    showPlayerMenu = false
                    viewModel.openSmartPlaylistPicker()
                }
            } else {
                null
            },
            // The album, not the track: a tag is worth a sitting's worth of music, and a
            // single track would be a queue of one. A track whose album the server did not
            // name leaves nothing to write, so the option is not offered at all.
            // Two things can be meant here and neither is obviously the one: the playlist
            // or album the queue is playing from, which the server names in the queue's
            // source, and the album of the track itself. Both are offered when they differ.
            onWriteNfcTag = nfcWriteChoicesFor(queueState?.source, currentTrack, album)
                .takeIf { it.isNotEmpty() && hasNfc }
                ?.let { choices ->
                    {
                        nfcWriteChoices = choices
                        showNfcWrite = true
                    }
                },
            // The join QR never goes on a car display, where this screen shows while parked.
            onOpenParty = { showParty = true }.takeIf { partyAvailable && !net.asksakis.massdroidv2.BuildConfig.IS_AUTOMOTIVE },
            showAboutText = showAboutText,
            onShowAboutTextChange = viewModel::setShowAboutText,
            onClick = {
                showPlayerMenu = false
                viewModel.toggleCurrentArtistBlocked()
            }
        )
    }

    if (showNfcWrite && nfcWriteChoices.isNotEmpty()) {
        NfcWriteSheet(
            choices = nfcWriteChoices,
            onDismiss = {
                nfcWriteChoices = emptyList()
                showNfcWrite = false
            }
        )
    }

    if (showTransferSheet) {
        val otherPlayers = allPlayers.filter { it.available && it.playerId != player?.playerId }
            .sortedBy { it.displayName.lowercase() }
        ModalBottomSheet(
            sheetMaxWidth = SheetDefaults.maxWidth(),
            onDismissRequest = { showTransferSheet = false },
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
                    ListItem(
                        colors = SheetDefaults.listItemColors(),
                        headlineContent = { Text(target.displayName) },
                        leadingContent = {
                            Icon(
                                imageVector = Icons.Default.Speaker,
                                contentDescription = null,
                                tint = if (target.state == PlaybackState.PLAYING) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        },
                        modifier = Modifier.clickable {
                            viewModel.transferQueue(target.playerId)
                            showTransferSheet = false
                        }
                    )
                }
            }
        }
    }

    player?.let { currentPlayer ->
        if (showPlayerSettingsDialog) {
            val ssClientId by viewModel.sendspinClientId.collectAsStateWithLifecycle(initialValue = viewModel.cachedSendspinClientId)
            val audioFormat by viewModel.sendspinAudioFormat.collectAsStateWithLifecycle(initialValue = viewModel.cachedSendspinAudioFormat)
            val autoplayStates by viewModel.queueAutoplayStates.collectAsStateWithLifecycle()
            val dynamicSources by viewModel.queueDynamicSources.collectAsStateWithLifecycle()
            val crossfadeStates by viewModel.queueCrossfadeStates.collectAsStateWithLifecycle()
            val proximityConfig by viewModel.proximityConfig.collectAsStateWithLifecycle()

            net.asksakis.massdroidv2.ui.components.PlayerSettingsDialog(
                player = currentPlayer,
                initialAutoplayEnabled = autoplayStates[currentPlayer.playerId] ?: false,
                dynamicSource = dynamicSources[currentPlayer.playerId],
                isSendspinPlayer = currentPlayer.provider == "sendspin",
                isLocalPlayer = ssClientId != null && currentPlayer.playerId == ssClientId,
                initialAudioFormat = net.asksakis.massdroidv2.domain.model.SendspinAudioFormat.fromStored(audioFormat),
                onLoadConfig = { viewModel.getPlayerConfig(it) },
                onSave = { id, values -> viewModel.savePlayerConfig(id, values) },
                onAutoplayEnabledChanged = { viewModel.setAutoplayEnabled(currentPlayer.playerId, it) },
                onLoadQueueSettings = { queueId -> viewModel.getQueueSettings(queueId) },
                onAutoplayChanged = { mode, playlistUri ->
                    viewModel.setAutoplayConfig(currentPlayer.playerId, mode, playlistUri)
                },
                initialCrossfadeEnabled = crossfadeStates[currentPlayer.playerId],
                onCrossfadeEnabledChanged = {
                    viewModel.setCrossfadeEnabled(currentPlayer.playerId, it)
                },
                onQueueConfigChanged = { key, value ->
                    viewModel.setQueueConfigValue(currentPlayer.playerId, key, value)
                },
                onAudioFormatChanged = { viewModel.setAudioFormat(it) },
                acoustic = viewModel.acoustic,
                rooms = proximityConfig.rooms,
                onAssignRoom = { roomId ->
                    viewModel.assignPlayerToRoom(roomId, currentPlayer)
                },
                onDismiss = { showPlayerSettingsDialog = false }
            )
        }
    }

    if (showAboutSheet) {
        lastAbout?.let { shown -> AboutSheet(about = shown, onDismiss = { showAboutSheet = false }) }
    }

    if (showLyricsSheet && isForeground) {
        KeepScreenOn()
        Log.d("LyricsDbg", "sheet open content=${lyrics::class.simpleName} loading=$isLoadingLyrics")
        LyricsSheet(
            lyrics = lyrics,
            isLoading = isLoadingLyrics,
            elapsedTime = elapsedTime,
            title = title,
            artist = artist,
            lyricsTimingOffsetMs = lyricsTimingOffsetMs,
            onLyricsTimingOffsetChanged = { viewModel.setLyricsTimingOffsetMs(it) },
            onLyricsTimingOffsetDelta = { viewModel.adjustLyricsTimingOffsetBy(it) },
            onSeekToLyricsPosition = { viewModel.seek(it) },
            onDismiss = { showLyricsSheet = false }
        )
    }

    if (showSendspinStatusSheet) {
        SendspinStatusSheetHost(
            viewModel = viewModel,
            inputAudioFormat = audioFormat,
            onDismiss = { showSendspinStatusSheet = false }
        )
    }

    // Asked here rather than in the sheet: the sheet closes when a timer starts.
    val askNotificationsForTimer = rememberNotificationPermissionAsk(AppPermissionRationales.sleepTimer)
    if (showSleepTimerDialog) {
        SleepTimerSheet(
            isActive = sleepTimerActive,
            remainingMinutes = sleepTimerRemainingMin,
            onStart = { minutes ->
                val targetId = player?.playerId
                if (targetId != null) {
                    viewModel.sleepTimerBridge.requestStart(minutes, targetId)
                    askNotificationsForTimer()
                }
            },
            onCancel = { viewModel.sleepTimerBridge.requestCancel() },
            onDismiss = { showSleepTimerDialog = false }
        )
    }

    // Party opens over this screen rather than as a destination of its own, so closing it
    // reveals the player exactly as it was, in the expanding sheet and on the full-screen
    // route alike.
    PartyOverlay(visible = showParty, onClose = { showParty = false })

    if (showQueueSheet) {
        net.asksakis.massdroidv2.ui.screens.queue.QueueSheet(
            onDismiss = { showQueueSheet = false }
        )
    }
}

/**
 * The Sendspin status sheet with its own collection of the status, which changes many
 * times a second while the phone streams. Collected here, it recomposes only the open
 * sheet; at the screen root it recomposed the whole player even with the sheet closed.
 */
@Composable
private fun SendspinStatusSheetHost(
    viewModel: NowPlayingViewModel,
    inputAudioFormat: AudioFormatInfo?,
    onDismiss: () -> Unit,
) {
    val status by viewModel.sendspinStatus.collectAsStateWithLifecycle()
    val syncHistory by viewModel.sendspinSyncHistory.collectAsStateWithLifecycle()
    val snapshot = status ?: return
    SendspinStatusSheet(
        status = snapshot,
        inputAudioFormat = inputAudioFormat,
        syncHistory = syncHistory,
        onDismiss = onDismiss
    )
}

@Composable
private fun NowPlayingPortrait(
    paddingValues: PaddingValues,
    tabletSize: NowPlayingSize?,
    imageUrl: String?,
    previousImageUrl: String?,
    nextImageUrl: String?,
    title: String,
    artist: String,
    album: String,
    audioFormat: AudioFormatInfo?,
    isPlaying: Boolean,
    currentTrack: net.asksakis.massdroidv2.domain.model.Track?,
    queueState: net.asksakis.massdroidv2.domain.model.QueueState?,
    elapsedTime: () -> Double,
    duration: Double,
    player: net.asksakis.massdroidv2.domain.model.Player?,
    controlsEnabled: Boolean,
    isSendspinPlayer: Boolean,
    viewModel: NowPlayingViewModel,
    onShowPlaylistDialog: () -> Unit,
    onShowLyrics: () -> Unit,
    onShowSendspinStatus: () -> Unit,
    onNavigateToQueue: () -> Unit,
    onNavigateToArtist: (String, String, String) -> Unit,
    onNavigateToAlbum: (String, String, String) -> Unit,
    about: AboutText,
    onShowAbout: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    // The free space is split a quarter above the cover, a quarter between the cover and the
    // controls, and a half below the controls. The about text, when it shows, does not move
    // the controls: its room comes out of the space above the cover, so the cover rises, and
    // only what that space cannot give comes out of the gap above the controls. The cover may
    // rise into the empty band its own surface leaves above it, short of the top bar.
    //
    // The gaps are worked out from measured heights rather than weights, because weights would
    // share the text's room out of all three gaps and push the controls down. Before the first
    // measure they fall back to the same weights, which give the same split, so nothing jumps.
    var columnHeight by remember { mutableIntStateOf(0) }
    var coverHeight by remember { mutableIntStateOf(0) }
    var controlsHeight by remember { mutableIntStateOf(0) }
    var aboutBlockHeight by remember { mutableIntStateOf(0) }
    val aboutStyle = MaterialTheme.typography.bodyMedium.copy(
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    // The text starts just under the cover, inside the band the cover's surface leaves below
    // it for the shadow, so that band is not room it takes.
    val coverBandPx = artworkBottomInsetPx(coverHeight)
    val measured = columnHeight > 0 && coverHeight > 0 && controlsHeight > 0
    val freePx = (columnHeight - coverHeight - controlsHeight).coerceAtLeast(0)
    val topGapPx = freePx / 4
    val middleGapPx = freePx / 4
    val coverLiftLimitPx = topGapPx + (coverBandPx - with(density) { COVER_TOP_CLEARANCE.roundToPx() }).coerceAtLeast(0)
    val aboutFullPx = with(density) {
        (fadingAutoScrollTextHeight(aboutStyle, ABOUT_LINES) + ABOUT_GAP).roundToPx()
    } - coverBandPx
    val minMiddlePx = with(density) { ABOUT_MIN_SPARE.roundToPx() }
    val aboutFits = measured && aboutFullPx <= coverLiftLimitPx + middleGapPx - minMiddlePx
    // What the text takes while it opens or closes, out of the top first.
    val liftPx = aboutBlockHeight.coerceAtMost(coverLiftLimitPx)
    val fromMiddlePx = aboutBlockHeight - liftPx
    val shownTopGapPx = topGapPx - liftPx
    // The cover is as large as the full width allows, unless the column is too short for it and
    // the controls together, as on the inner screen of a foldable (#93). Then it takes what the
    // controls and PORTRAIT_MIN_FREE_SPACE leave over, so the controls stay on screen.
    //
    // The cap is worked out from the window, not from the column. The player sheet measures
    // this screen at its animated size on every frame of an open or a close, so a cap taken
    // from the column shrank the cover to nothing and back on each one. Once the sheet is open
    // it fills the window, so the window less this screen's own padding is the column's height.
    //
    // The free space it leaves covers the navigation bar twice, because the bottom gap is half
    // of it and this column runs under the bar: so the transport clears a taskbar, like the
    // one on a Galaxy Fold's inner screen, by PORTRAIT_MIN_FREE_SPACE / 2.
    //
    // The cap never goes below half the full-width cover. A window shorter than that, such as
    // a small split screen, lets the controls run off the bottom as before instead of losing
    // the cover.
    val windowSize = LocalWindowInfo.current.containerSize
    val navBarBottomPx = WindowInsets.navigationBars.getBottom(density)
    val coverMaxHeight = if (controlsHeight > 0 && windowSize.height > 0) {
        with(density) {
            val openColumnPx = windowSize.height -
                (paddingValues.calculateTopPadding() + paddingValues.calculateBottomPadding()).roundToPx()
            val floorPx = portraitArtSurfaceHeightPx(windowSize.width) / 2
            val minFreePx = PORTRAIT_MIN_FREE_SPACE.roundToPx() + 2 * navBarBottomPx
            (openColumnPx - controlsHeight - minFreePx).coerceAtLeast(floorPx).toDp()
        }
    } else {
        Dp.Unspecified
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(paddingValues)
            .onSizeChanged { columnHeight = it.height },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (measured) {
            Spacer(modifier = Modifier.height(with(density) { shownTopGapPx.coerceAtLeast(0).toDp() }))
        } else {
            Spacer(modifier = Modifier.weight(0.5f))
        }

        // The only child that runs the full width of the screen. A swipe has to bring a
        // cover in from an edge and take one out at an edge, and the surface this is
        // clipped to is what decides where that edge is. Everything below is inset
        // instead, which is where the screen's margin moved to.
        SwipeableAlbumArt(
            imageUrl = imageUrl,
            previousImageUrl = previousImageUrl,
            nextImageUrl = nextImageUrl,
            onNext = { if (controlsEnabled) viewModel.next() },
            onPrevious = { if (controlsEnabled) viewModel.previousTrack() },
            canSwipePrevious = controlsEnabled && (queueState?.currentIndex ?: 0) > 0,
            canSwipeNext = controlsEnabled && queueState.skipAvailability().next,
            onHaptic = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
            portraitMaxHeight = coverMaxHeight,
            // A negative top gap lifts the cover into its surface's own top band.
            modifier = Modifier
                .overlapAbove((-shownTopGapPx).coerceAtLeast(0))
                .onSizeChanged { coverHeight = it.height }
        )

        AboutUnderCover(
            about = about,
            fits = aboutFits,
            style = aboutStyle,
            overlapPx = coverBandPx,
            // As wide as the cover, so the text lines up with its edges.
            widthPx = artworkEdgePx(coverHeight),
            onOpen = onShowAbout,
            modifier = Modifier.onSizeChanged { aboutBlockHeight = it.height }
        )

        if (measured) {
            Spacer(modifier = Modifier.height(with(density) { (middleGapPx - fromMiddlePx).coerceAtLeast(0).toDp() }))
        } else {
            Spacer(modifier = Modifier.weight(0.5f))
        }

        // Everything under the artwork carries the screen margin that the column
        // used to apply to all of its children, the artwork included.
        //
        // Measured without a height limit, so the cover's cap above comes from the controls'
        // full height even in a pass where the cover left them too little room.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .wrapContentHeight(align = Alignment.Top, unbounded = true)
                .onSizeChanged { controlsHeight = it.height },
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            QualityActionRow(
                audioFormat = audioFormat,
                currentTrack = currentTrack,
                viewModel = viewModel,
                onShowPlaylistDialog = onShowPlaylistDialog,
                onShowLyrics = onShowLyrics,
                onNavigateToQueue = onNavigateToQueue,
                onShowSendspinStatus = onShowSendspinStatus,
                isSendspinPlayer = isSendspinPlayer,
                enabled = controlsEnabled,
                size = tabletSize ?: NowPlayingSize.Regular
            )

            Spacer(modifier = Modifier.height(28.dp))

            TrackInfoSection(
                title = title,
                artist = artist,
                album = album,
                currentTrack = currentTrack,
                onNavigateToArtist = onNavigateToArtist,
                onNavigateToAlbum = onNavigateToAlbum,
                size = tabletSize ?: NowPlayingSize.Regular
            )

            Spacer(modifier = Modifier.height(28.dp))

            SeekBar(
                elapsedProvider = elapsedTime,
                duration = duration,
                onSeek = { if (controlsEnabled) viewModel.seek(it) },
                enabled = controlsEnabled,
                size = tabletSize ?: NowPlayingSize.Compact
            )

            Spacer(modifier = Modifier.height(8.dp))

            TransportControls(
                isPlaying = isPlaying,
                queueState = queueState,
                viewModel = viewModel,
                enabled = controlsEnabled,
                size = tabletSize ?: NowPlayingSize.Regular,
                onHaptic = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
            )
        }

        Spacer(modifier = Modifier.weight(1f))
    }
}

/**
 * A few words about the album, or the artist, rolling slowly under the cover in three lines;
 * a tap opens the whole text. It opens and closes with the cover moving to make room, and
 * keeps its place while the next album's text is looked up, so the cover does not bounce on
 * every album change.
 */
@Composable
private fun AboutUnderCover(
    about: AboutText,
    fits: Boolean,
    style: TextStyle,
    overlapPx: Int,
    widthPx: Int,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val width = with(LocalDensity.current) { widthPx.toDp() }
    var withAbout by remember { mutableStateOf(false) }
    LaunchedEffect(about) {
        when (about) {
            is AboutText.Shown -> withAbout = true
            AboutText.Absent -> withAbout = false
            AboutText.Loading -> Unit
        }
    }
    AnimatedVisibility(
        visible = withAbout && fits,
        modifier = modifier,
        // Not clipped while it opens: the text sits partly above its own bounds (see overlapAbove).
        enter = expandVertically(tween(ABOUT_RESIZE_MS, easing = FastOutSlowInEasing), clip = false) +
            fadeIn(tween(ABOUT_RESIZE_MS)),
        exit = shrinkVertically(tween(ABOUT_RESIZE_MS, easing = FastOutSlowInEasing), clip = false) +
            fadeOut(tween(ABOUT_RESIZE_MS))
    ) {
        Column(
            modifier = Modifier
                .overlapAbove(overlapPx)
                .width(width)
        ) {
            Spacer(modifier = Modifier.height(ABOUT_GAP))
            // The old album's text fades out while the next one is looked up, and the new one
            // fades in, inside a box that keeps its size.
            Crossfade(
                targetState = (about as? AboutText.Shown)?.text,
                animationSpec = tween(ABOUT_RESIZE_MS),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(fadingAutoScrollTextHeight(style, ABOUT_LINES))
                    .clickable(onClick = onOpen),
                label = "about"
            ) { text ->
                if (text != null) {
                    FadingAutoScrollText(
                        text = text,
                        style = style,
                        visibleLines = ABOUT_LINES,
                        speed = ABOUT_SCROLL_SPEED
                    )
                }
            }
        }
    }
}

/**
 * Lays the content [px] higher than where it is placed and takes [px] less height, so it
 * overlaps whatever is above it by that much: here the empty band under the cover.
 */
private fun Modifier.overlapAbove(px: Int): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, (placeable.height - px).coerceAtLeast(0)) { placeable.place(0, -px) }
}

/**
 * How fast the about text rolls on the phone: faster than the TV's 7 dp/s, which suited the
 * sofa but read slowly in the hand (owner, 2026-10-23).
 */
private val ABOUT_SCROLL_SPEED = 10.dp

/** Lines of the about text in view under the cover. */
private const val ABOUT_LINES = 3

/** Space between the cover and the about text; 12 dp sat a passing line against the cover. */
private val ABOUT_GAP = 20.dp

/** How close a cover lifted for the about text may come to the top bar. */
private val COVER_TOP_CLEARANCE = 12.dp

/** Free space the about text leaves for the gaps around the cover, so they never close up. */
private val ABOUT_MIN_SPARE = 16.dp

/**
 * The least free space a portrait screen keeps for the gaps around the cover and under the
 * controls when the cover has to shrink to fit (#93), on top of what the navigation bar takes.
 */
private val PORTRAIT_MIN_FREE_SPACE = 48.dp

/** One resize, cover and text together, as on the TV player. */
private const val ABOUT_RESIZE_MS = 600

@Composable
private fun NowPlayingLandscape(
    paddingValues: PaddingValues,
    tabletSize: NowPlayingSize?,
    imageUrl: String?,
    previousImageUrl: String?,
    nextImageUrl: String?,
    title: String,
    artist: String,
    album: String,
    audioFormat: AudioFormatInfo?,
    isPlaying: Boolean,
    currentTrack: net.asksakis.massdroidv2.domain.model.Track?,
    queueState: net.asksakis.massdroidv2.domain.model.QueueState?,
    elapsedTime: () -> Double,
    duration: Double,
    player: net.asksakis.massdroidv2.domain.model.Player?,
    controlsEnabled: Boolean,
    isSendspinPlayer: Boolean,
    sleepTimerActive: Boolean,
    viewModel: NowPlayingViewModel,
    onBack: () -> Unit,
    onNavigateToQueue: () -> Unit,
    onShowPlaylistDialog: () -> Unit,
    onShowLyrics: () -> Unit,
    onShowSendspinStatus: () -> Unit,
    onShowPlayerMenu: () -> Unit,
    onNavigateToArtist: (String, String, String) -> Unit,
    onNavigateToAlbum: (String, String, String) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .padding(paddingValues)
            // The camera cutout is not taken off the sides here: it would push the whole row
            // away from that edge and move both halves off the screen's middle (#89). Each side
            // takes it where it matters instead: the right half for the controls and the menu,
            // the close row for itself. The cover is centred on the physical half and clears it.
            .windowInsetsPadding(
                WindowInsets.systemBars.union(WindowInsets.displayCutout.only(WindowInsetsSides.Vertical))
            )
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
    // The row is split into two equal halves, the cover centred in the left one and the
    // controls in the right one (#89). Only a screen too narrow for the controls' floor gives
    // the right half more and the cover less. The surface is as tall as the row allows, unless
    // the width of its half runs out first, so it always fits and never spills over the controls.
    val rightHalfWidth = (maxWidth / 2).coerceAtLeast(
        if (tabletSize != null) INFO_COLUMN_MIN_TABLET else INFO_COLUMN_MIN
    )
    val infoColumnWidth = rightHalfWidth.coerceAtMost(
        if (tabletSize != null) INFO_COLUMN_MAX_TABLET else INFO_COLUMN_MAX
    )
    val surfaceHeight = landscapeArtSurfaceHeight(
        availableHeight = maxHeight - COVER_COLUMN_VERTICAL_INSET,
        availableWidth = maxWidth - rightHalfWidth - COVER_COLUMN_HORIZONTAL_INSET
    )
    Row(
        modifier = Modifier.fillMaxSize(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left half: close/name overlay + the album art centred in it.
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                // No inset at the top: the close button and the player name are the first
                // thing under the status bar, and the row's own 40dp button already centres
                // the name well clear of it. With 8dp here as well the name sat 29dp below
                // the status bar and read as hanging in the middle of nothing.
                .padding(start = 8.dp, end = 8.dp, bottom = 8.dp)
        ) {
            // Album art (true center). The inset is what is left for the close button and
            // the player name above it, so it stays only as deep as that row needs.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                SwipeableAlbumArt(
                    imageUrl = imageUrl,
                    previousImageUrl = previousImageUrl,
                    nextImageUrl = nextImageUrl,
                    onNext = { if (controlsEnabled) viewModel.next() },
                    onPrevious = { if (controlsEnabled) viewModel.previousTrack() },
                    canSwipePrevious = controlsEnabled && (queueState?.currentIndex ?: 0) > 0,
                    canSwipeNext = controlsEnabled && queueState.skipAvailability().next,
                    onHaptic = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                    landscapeHeight = surfaceHeight
                )
            }

            // Close + player name (overlay, doesn't affect art centering). Declared after the
            // art so that it is on top for touch as well: the swipe surface reaches up beside
            // this row, and a tap on the lower half of the close button went to the surface
            // and did nothing (#89).
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopStart)
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Left)),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MdIconButton(onClick = onBack, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Close")
                }
                Text(
                    text = player?.displayName ?: "Now Playing",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (sleepTimerActive) {
                    Icon(
                        Icons.Default.Bedtime,
                        contentDescription = "Sleep timer active",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        // Right half: the track info and controls in a column centred in it, never narrower
        // than its icon row needs and never wider than the controls can use, and the menu at
        // its top right. The half keeps clear of a camera cutout on its own edge, which on a
        // narrow phone in reverse landscape would otherwise sit over the seek bar's times.
        Box(
            modifier = Modifier
                .width(rightHalfWidth)
                .fillMaxHeight()
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Right))
        ) {
            Box(
                modifier = Modifier
                    .width(infoColumnWidth)
                    .fillMaxHeight()
                    .align(Alignment.Center)
                    .padding(start = 16.dp, end = 8.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    // Keep metadata, seekbar, actions, and transport controls on the same
                    // visual centerline in landscape.
                    Column(
                        modifier = Modifier.fillMaxWidth(0.94f),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        TrackInfoSection(
                            title = title,
                            artist = artist,
                            album = album,
                            currentTrack = currentTrack,
                            onNavigateToArtist = onNavigateToArtist,
                            onNavigateToAlbum = onNavigateToAlbum,
                            size = tabletSize ?: NowPlayingSize.Compact
                        )

                        Spacer(modifier = Modifier.height(28.dp))

                        SeekBar(
                            elapsedProvider = elapsedTime,
                            duration = duration,
                            onSeek = { if (controlsEnabled) viewModel.seek(it) },
                            enabled = controlsEnabled,
                            size = tabletSize ?: NowPlayingSize.Regular
                        )

                        // Action row (playlist, lyrics, badges, queue) below seekbar
                        QualityActionRow(
                            audioFormat = audioFormat,
                            currentTrack = currentTrack,
                            viewModel = viewModel,
                            onShowPlaylistDialog = onShowPlaylistDialog,
                            onShowLyrics = onShowLyrics,
                            onNavigateToQueue = onNavigateToQueue,
                            onShowSendspinStatus = onShowSendspinStatus,
                            isSendspinPlayer = isSendspinPlayer,
                            enabled = controlsEnabled,
                            size = tabletSize ?: NowPlayingSize.Regular
                        )

                        Spacer(modifier = Modifier.height(20.dp))

                        TransportControls(
                            isPlaying = isPlaying,
                            queueState = queueState,
                            viewModel = viewModel,
                            enabled = controlsEnabled,
                            size = tabletSize ?: NowPlayingSize.Regular,
                            onHaptic = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
                        )
                    }
                }
            }

            // Menu overlay at the top right of the half (doesn't affect centering), declared
            // after the controls so it stays on top for touch where the two meet. The same
            // 40dp as the close button opposite it, so the two sit on one line: at 36dp its
            // centre landed 3dp above the player name beside it, which reads as a misalignment
            // across the top of the screen. The portrait top bar uses 40dp for both as well.
            MdIconButton(
                onClick = onShowPlayerMenu,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = 8.dp)
                    .size(40.dp)
            ) {
                Icon(Icons.Default.MoreVert, contentDescription = "Player options", modifier = Modifier.size(22.dp))
            }
        }
    }
    }
}

/** What the cover's column spends on padding at its sides, so the surface's size can be worked out in advance. */
private val COVER_COLUMN_HORIZONTAL_INSET = 16.dp

/** What the cover's column spends above and below the surface, for the same reason. */
private val COVER_COLUMN_VERTICAL_INSET = 20.dp

/**
 * The width of the controls' column in landscape, which sits centred in the right half.
 *
 * [INFO_COLUMN_MIN] is the width its icon row needs, measured at 275dp on the device with a
 * little over for the padding, below which the icons crowd; a half narrower than that is
 * widened to it. [INFO_COLUMN_MAX] stops the controls spreading across a wide half.
 * [INFO_COLUMN_MIN_TABLET] and [INFO_COLUMN_MAX_TABLET] are the same for the tablet's larger
 * controls (#89): their icon row measured about 340dp across at 440dp, which with the row's
 * margins and the column's padding needs about 400dp.
 */
private val INFO_COLUMN_MIN = 280.dp
private val INFO_COLUMN_MAX = 360.dp
private val INFO_COLUMN_MIN_TABLET = 400.dp
private val INFO_COLUMN_MAX_TABLET = 440.dp

@Composable
private fun extractDominantColor(imageUrl: String?, isDark: Boolean): State<Color> {
    val context = LocalContext.current
    return produceState(initialValue = Color.Transparent, imageUrl, isDark) {
        if (imageUrl.isNullOrBlank()) {
            value = Color.Transparent
            return@produceState
        }

        value = withContext(Dispatchers.Default) {
            try {
                val request = ImageRequest.Builder(context)
                    .data(imageUrl)
                    .size(96)
                    .allowHardware(false)
                    .crossfade(false)
                    .memoryCacheKey("palette_$imageUrl")
                    .memoryCachePolicy(CachePolicy.ENABLED)
                    .diskCachePolicy(CachePolicy.ENABLED)
                    .build()

                val result = context.imageLoader.execute(request)
                val bitmap = (result as? SuccessResult)?.drawable
                    ?.let { it as? BitmapDrawable }
                    ?.bitmap
                    ?: return@withContext Color.Transparent
                extractColor(bitmap, isDark)
            } catch (_: Exception) {
                Color.Transparent
            }
        }
    }
}

private fun extractColor(bitmap: Bitmap, isDark: Boolean): Color {
    val palette = Palette.from(bitmap).generate()

    val swatch = if (isDark) {
        palette.darkMutedSwatch ?: palette.mutedSwatch ?: palette.dominantSwatch
    } else {
        palette.mutedSwatch ?: palette.lightMutedSwatch ?: palette.dominantSwatch
    }

    if (swatch == null) return Color.Transparent

    val r = swatch.rgb.red
    val g = swatch.rgb.green
    val b = swatch.rgb.blue

    val hsl = FloatArray(3)
    ColorUtils.RGBToHSL(r, g, b, hsl)

    // Clamp lightness to avoid too bright or too dark colors
    hsl[2] = hsl[2].coerceIn(0.2f, 0.6f)
    hsl[1] = hsl[1].coerceIn(0.3f, 0.7f)

    val clamped = ColorUtils.HSLToColor(hsl)

    return Color(clamped)
}

/**
 * How long the background takes to settle on a new track's colour. The whole
 * screen is changing, so it needs longer than a control would; at 320 ms the
 * change read as a switch rather than as a fade.
 */
private const val BACKGROUND_COLOR_DURATION_MS = 900

/**
 * What a tag written from the player could start.
 *
 * The queue's source comes first when there is one, because it is what the listener put on
 * and the one thing the tracks on screen cannot tell them. The current track's album
 * follows, and is left out when it is the same container.
 */
private fun nfcWriteChoicesFor(
    source: QueueSource?,
    currentTrack: Track?,
    albumName: String
): List<NfcWriteChoice> {
    val fromSource = source
        ?.takeIf { it.uri.isNotBlank() && it.name.isNotBlank() }
        ?.let {
            NfcWriteChoice(
                action = NfcTagAction.PlayMedia(it.uri),
                title = it.name,
                detail = sourceKindLabel(it.mediaType),
                tagLabel = it.name
            )
        }
    val fromTrack = currentTrack?.albumUri
        ?.takeIf { it.isNotBlank() && it != fromSource?.mediaUriOrNull() }
        ?.let { uri ->
            val name = currentTrack.albumName.takeIf { it.isNotBlank() } ?: albumName
            NfcWriteChoice(
                action = NfcTagAction.PlayMedia(uri),
                title = name,
                detail = "Album of the current track",
                tagLabel = name
            )
        }
    return listOfNotNull(fromSource, fromTrack)
}

private fun sourceKindLabel(mediaType: MediaType): String = when (mediaType) {
    MediaType.PLAYLIST -> "Playlist, what is playing now"
    MediaType.ALBUM -> "Album, what is playing now"
    MediaType.ARTIST -> "Artist, what is playing now"
    MediaType.RADIO -> "Radio, what is playing now"
    MediaType.PODCAST -> "Podcast, what is playing now"
    MediaType.AUDIOBOOK -> "Audiobook, what is playing now"
    MediaType.GENRE -> "Genre, what is playing now"
    else -> "What is playing now"
}

/** The uri a choice plays, when it plays one. */
private fun NfcWriteChoice.mediaUriOrNull(): String? =
    (action as? NfcTagAction.PlayMedia)?.uri
