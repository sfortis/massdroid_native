package net.asksakis.massdroidv2.service

import net.asksakis.massdroidv2.domain.recommendation.MediaIdentity
import net.asksakis.massdroidv2.playback.SendspinAudioController

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.asksakis.massdroidv2.auto.AutoBrowseExtras
import net.asksakis.massdroidv2.auto.PackageValidator
import net.asksakis.massdroidv2.domain.car.CarArtistPage
import net.asksakis.massdroidv2.domain.car.CarMediaId
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.model.BrowseItem
import net.asksakis.massdroidv2.domain.model.Playlist
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.DiscoverSection
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.util.tryOrElse
import net.asksakis.massdroidv2.domain.repository.PlaybackIntentCause
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SearchResult
import net.asksakis.massdroidv2.domain.shortcut.ShortcutAction
import net.asksakis.massdroidv2.playback.MediaKeyRoutePolicy
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.toAlbum
import net.asksakis.massdroidv2.domain.model.toArtist
import net.asksakis.massdroidv2.domain.model.toPlaylist
import net.asksakis.massdroidv2.domain.model.typeLabel

/**
 * Opted in for the whole class. Nearly everything Media3 offers a media library session is
 * marked unstable, from the connection result's command set to the error a sign-in prompt
 * is sent as, and annotating each use separately said the same thing twenty-six times.
 */
@OptIn(UnstableApi::class)
class AndroidAutoBrowseController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
    private val genreRepository: net.asksakis.massdroidv2.data.genre.GenreRepository,
    private val discoverFeedStore: net.asksakis.massdroidv2.domain.discover.DiscoverFeedStore,
    /** Starts a Smart Mix or Genre Radio the car asked for on the given queue. */
    private val startMix: (queueId: String, mix: ShortcutAction) -> Unit,
    private val activeQueueId: () -> String?,
    private val isSendspinActive: () -> Boolean,
    private val sendspinController: () -> SendspinAudioController?,
    /** The coordinator's rule for sending a command to Sendspin instead of the selected player. */
    private val shouldRouteToSendspin: () -> Boolean,
    private val onCustomCommand: (String) -> Boolean,
    /**
     * Called with a key's sender before Media3 runs the key on the session player, which it does
     * as the media notification controller.
     */
    private val onKeyToSessionPlayer: (sourcePackage: String) -> Unit,
    /** Called once a controller has connected; the car shows its Sign in prompt from here. */
    private val onControllerConnected: (MediaSession, MediaSession.ControllerInfo) -> Unit = { _, _ -> },
    /** Car only: true while there are no saved credentials; see onGetChildren. */
    private val isSignedOut: () -> Boolean = { false },
    /** Opens the MA connection if nothing has; see onGetLibraryRoot. */
    private val connectIfNeeded: () -> Unit = {},
) {
    // Keyed by the query that produced it: onGetSearchResult must never serve a
    // previous query's results when the host requests a newer one.
    @Volatile private var cachedSearch: Pair<String, SearchResult>? = null

    /** Forgets the last search, so a car that signed out cannot show another account's results. */
    fun clearSearchCache() {
        cachedSearch = null
    }

    // Tracks parentIds the AA host has ever queried or subscribed to during this
    // session. Used by AndroidAutoController to broadcast notifyChildrenChanged
    // on WS reconnect, so AA invalidates any empty results cached during a cold
    // start race (WS not yet connected when AA first browsed). Thread-safe: the
    // Media3 host may call onGetChildren/onSubscribe from arbitrary threads.
    private val knownParentIds: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Snapshot of parentIds the AA host has queried/subscribed to so far. */
    fun trackedParentIds(): Set<String> = knownParentIds.toSet()

    /** Clear tracked subscriptions on session stop. */
    fun clearTrackedParentIds() {
        knownParentIds.clear()
    }

    val callback: MediaLibraryService.MediaLibrarySession.Callback =
        object : MediaLibraryService.MediaLibrarySession.Callback {

            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                if (!PackageValidator.isKnownCaller(context, controller)) {
                    Log.w(TAG, "onConnect: unknown caller ${controller.packageName} (uid=${controller.uid}): transport only")
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(SessionCommands.EMPTY)
                        .setAvailablePlayerCommands(TRANSPORT_COMMANDS)
                        .build()
                }
                Log.d(TAG, "onConnect: ${controller.packageName} (trusted=${controller.isTrusted})")
                val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                    .buildUpon()
                    .add(AndroidAutoMediaCommands.ToggleFavorite)
                    .add(AndroidAutoMediaCommands.ToggleShuffle)
                    .build()
                val playerCommands = Player.Commands.Builder().addAllCommands().build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setAvailablePlayerCommands(playerCommands)
                    .setMediaButtonPreferences(
                        AndroidAutoMediaCommands.buttons(context, isFavorite = false, shuffleEnabled = false)
                    )
                    .build()
            }

            override fun onPostConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ) {
                // The car's Sign in prompt is a session error kept on the media notification
                // controller while there are no saved credentials (CarSignInPrompt). It must not
                // key off the live connection: on a cold start the car binds before the
                // connection is up, and a signed-in car would get the prompt.
                onControllerConnected(session, controller)
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                val handled = onCustomCommand(customCommand.customAction)
                // SessionError, not the deprecated SessionResult.RESULT_ERROR_*: the values
                // are the same but only these are in the set the API accepts.
                val result = if (handled) SessionResult.RESULT_SUCCESS else SessionError.ERROR_NOT_SUPPORTED
                return Futures.immediateFuture(SessionResult(result))
            }

            @OptIn(UnstableApi::class)
            override fun onMediaButtonEvent(
                session: MediaSession,
                controllerInfo: MediaSession.ControllerInfo,
                intent: Intent
            ): Boolean {
                val keyEvent: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                }
                val fromMediaNotification = MediaKeyRoutePolicy.isNotificationKey(
                    isNotificationController = session.isMediaNotificationController(controllerInfo),
                    hasIntentData = intent.data != null
                )
                val ctrl = sendspinController()
                val route = MediaKeyRoutePolicy.route(
                    sourcePackage = controllerInfo.packageName,
                    appPackage = context.packageName,
                    fromMediaNotification = fromMediaNotification,
                    sendspinActive = ctrl != null && isSendspinActive(),
                    sendspinPlayerId = ctrl?.sendspinPlayerId,
                    selectedPlayerId = playerRepository.selectedPlayer.value?.playerId,
                    shouldRouteToSendspin = shouldRouteToSendspin()
                )
                // Media3 hands this callback key-down events only. Logged before acting, so a key
                // that arrives and is dropped can be told apart from one that never reached the app.
                if ((keyEvent?.repeatCount ?: 0) == 0) {
                    val key = keyEvent?.let { KeyEvent.keyCodeToString(it.keyCode) } ?: "with no key"
                    Log.i(TAG, "Media button $key from ${controllerInfo.packageName}: ${route.logLabel()}")
                }
                if (MediaKeyRoutePolicy.recordsKeySource(route, fromMediaNotification)) {
                    onKeyToSessionPlayer(controllerInfo.packageName)
                }
                val sendspin = when (route) {
                    MediaKeyRoutePolicy.Route.SESSION_PLAYER -> return false
                    MediaKeyRoutePolicy.Route.DROPPED -> return true
                    // Sendspin is the target only while its controller is up.
                    MediaKeyRoutePolicy.Route.SENDSPIN -> checkNotNull(ctrl)
                }

                keyEvent ?: return false
                // A held key repeats; only its first press toggles Sendspin.
                if (keyEvent.repeatCount > 0) return true

                when (keyEvent.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY -> sendspin.handlePlay()
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> sendspin.handlePause(PlaybackIntentCause.EXTERNAL_CONTROL)
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> sendspin.handlePlayPause()
                    KeyEvent.KEYCODE_MEDIA_NEXT -> sendspin.handleNext()
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> sendspin.handlePrev()
                    else -> return false
                }
                return true
            }

            override fun onGetLibraryRoot(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: MediaLibraryService.LibraryParams?
            ): ListenableFuture<LibraryResult<MediaItem>> {
                // A browser is about to ask for content, and Android Auto may have started the
                // process with no screen to open the connection (#30, #78). The system's media
                // resumption asks for the recent root only and needs no connection.
                if (params?.isRecent != true) connectIfNeeded()
                val root = MediaItem.Builder()
                    .setMediaId(CarMediaId.Folder.ROOT.text)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .setTitle("MassDroid")
                            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                            .build()
                    )
                    .build()
                val rootParams = MediaLibraryService.LibraryParams.Builder()
                    .setExtras(AutoBrowseExtras.rootExtras())
                    .build()
                return Futures.immediateFuture(LibraryResult.ofItem(root, rootParams))
            }

            /**
             * The item behind a browse id. The car's playing screen asks for it when the album or
             * the artist line is tapped (#86, see CarNowPlayingLinks), so only those ids answer.
             */
            override fun onGetItem(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                mediaId: String
            ): ListenableFuture<LibraryResult<MediaItem>> {
                val target = (CarMediaId.parse(mediaId) as? CarMediaId.Item)
                    ?.takeIf { it.kind == CarMediaId.Kind.ARTIST || it.kind == CarMediaId.Kind.ALBUM }
                    ?: return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_NOT_SUPPORTED))
                return scope.future(Dispatchers.IO) {
                    try {
                        val item = withTimeoutOrNull(GET_ITEM_TIMEOUT_MS) {
                            if (target.kind == CarMediaId.Kind.ARTIST) {
                                musicRepository.getArtist(target.itemId, target.provider)?.toBrowsableMediaItem()
                            } else {
                                musicRepository.getAlbum(target.itemId, target.provider)?.toBrowsableMediaItem()
                            }
                        }
                        Log.i(TAG, "onGetItem(${MediaIdentity.withoutAddressLogins(mediaId)}): ${if (item != null) "found" else "not found"}")
                        // The item answers under the id the car asked for. MA answers a provider
                        // id with the library item when the artist or album is in the library, and
                        // the media center drops a link whose item comes back under another id
                        // ("ID mismatch" in its MediaLinkHandler), so the tap did nothing (#86).
                        item?.let { LibraryResult.ofItem(it.buildUpon().setMediaId(mediaId).build(), null) }
                            ?: LibraryResult.ofError(SessionError.ERROR_IO)
                    } catch (e: Exception) {
                        Log.e(TAG, "onGetItem(${MediaIdentity.withoutAddressLogins(mediaId)}) failed", e)
                        LibraryResult.ofError(SessionError.ERROR_IO)
                    }
                }
            }

            override fun onGetChildren(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: MediaLibraryService.LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                knownParentIds.add(parentId)
                // Signed out, the car's tabs are empty, read from the flag rather than from the
                // stores, which a sign out clears a moment after the browse tree is invalidated.
                // The root keeps its static tabs: an error there poisons the media center's
                // browse cache until its data is cleared.
                if (parentId != CarMediaId.Folder.ROOT.text && isSignedOut()) {
                    Log.d(TAG, "onGetChildren(${MediaIdentity.withoutAddressLogins(parentId)}): signed out, no items")
                    return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(), params))
                }
                // Android Auto asks for a whole list at once (pageSize = Int.MAX_VALUE), and the
                // size goes to MA as the limit: a large library came back as one JSON message
                // big enough to run the heap out (#78), and as more items than a binder
                // transaction can carry back to the host.
                val effectivePageSize = if (pageSize > 0) pageSize.coerceAtMost(PAGE_SIZE_MAX) else PAGE_SIZE_DEFAULT
                return scope.future(Dispatchers.IO) {
                    try {
                        val items = children(parentId, page, effectivePageSize)
                        if (net.asksakis.massdroidv2.BuildConfig.IS_AUTOMOTIVE) {
                            Log.d(TAG, "onGetChildren(${MediaIdentity.withoutAddressLogins(parentId)}): ${items.size} items")
                        }
                        LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
                    } catch (e: Exception) {
                        // Return an error, NOT an empty list: the AA host caches a
                        // successful empty result and never re-queries, so a
                        // transient RPC failure (timeout, one provider poisoning
                        // music/search) while the WS is still connected would leave
                        // the tab permanently blank. An error lets the host retry.
                        Log.e(TAG, "onGetChildren(${MediaIdentity.withoutAddressLogins(parentId)}) failed", e)
                        LibraryResult.ofError(SessionError.ERROR_IO)
                    }
                }
            }

            override fun onSubscribe(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                params: MediaLibraryService.LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                knownParentIds.add(parentId)
                return Futures.immediateFuture(LibraryResult.ofVoid())
            }

            override fun onSearch(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: MediaLibraryService.LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                if (isSignedOut()) {
                    session.notifySearchResultChanged(browser, query, 0, params)
                    return Futures.immediateFuture(LibraryResult.ofVoid())
                }
                scope.launch(Dispatchers.IO) {
                    try {
                        val result = musicRepository.search(query)
                        // A search that started before a sign out must not refill the cache it cleared.
                        if (!isSignedOut()) cachedSearch = query to result
                        val totalCount = result.artists.size + result.albums.size +
                            result.tracks.size + result.playlists.size
                        session.notifySearchResultChanged(browser, query, totalCount, params)
                    } catch (e: Exception) {
                        Log.e(TAG, "onSearch($query) failed", e)
                        // The host was told the search started; without a result count it keeps
                        // waiting, so report an empty result.
                        session.notifySearchResultChanged(browser, query, 0, params)
                    }
                }
                return Futures.immediateFuture(LibraryResult.ofVoid())
            }

            override fun onGetSearchResult(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: MediaLibraryService.LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                if (isSignedOut()) return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(), params))
                return scope.future(Dispatchers.IO) {
                    val cached = cachedSearch?.takeIf { it.first == query }?.second
                    val result = cached ?: runCatching { musicRepository.search(query) }
                        .onFailure { Log.e(TAG, "onGetSearchResult($query) failed", it) }
                        .getOrDefault(SearchResult())
                    val grouped = buildList {
                        addAll(result.artists.map { it.toBrowsableMediaItem(groupTitle = "Artists") })
                        addAll(result.albums.map { it.toBrowsableMediaItem(groupTitle = "Albums") })
                        addAll(result.tracks.map { it.toPlayableMediaItem(groupTitle = "Tracks") })
                        addAll(result.playlists.map { it.toBrowsableMediaItem(groupTitle = "Playlists") })
                    }
                    val effectivePageSize = if (pageSize > 0) pageSize else PAGE_SIZE_DEFAULT
                    val paged = grouped.drop(page * effectivePageSize).take(effectivePageSize)
                    LibraryResult.ofItemList(ImmutableList.copyOf(paged), params)
                }
            }

            @OptIn(UnstableApi::class)
            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: List<MediaItem>
            ): ListenableFuture<List<MediaItem>> {
                val queueId = activeQueueId()
                if (queueId == null) {
                    Log.w(TAG, "onAddMediaItems: no active queue")
                    return Futures.immediateFuture(emptyList())
                }
                scope.launch(Dispatchers.IO) {
                    mediaItems.forEach { item -> handleAddMediaItem(queueId, item) }
                }
                return Futures.immediateFuture(mediaItems)
            }
        }

    private suspend fun children(parentId: String, page: Int, pageSize: Int): List<MediaItem> =
        when (val id = CarMediaId.parse(parentId)) {
            is CarMediaId.Folder -> folderChildren(id, page, pageSize)
            is CarMediaId.ServerFolder -> loadServerBrowse(id.path)
            is CarMediaId.Genre -> loadGenreArtists(id.name)
            is CarMediaId.Item -> loadSubItems(id, page, pageSize)
            else -> emptyList()
        }

    private suspend fun folderChildren(folder: CarMediaId.Folder, page: Int, pageSize: Int): List<MediaItem> =
        when (folder) {
            CarMediaId.Folder.ROOT -> buildRootCategories()
            CarMediaId.Folder.DISCOVER -> buildDiscoverItems()
            CarMediaId.Folder.LIBRARY -> buildLibraryCategories()
            CarMediaId.Folder.MIXES -> buildSmartMixesItems()
            CarMediaId.Folder.ARTISTS -> loadArtists(page, pageSize)
            CarMediaId.Folder.ALBUMS -> loadAlbums(page, pageSize)
            CarMediaId.Folder.PLAYLISTS -> loadPlaylists(page, pageSize)
            CarMediaId.Folder.TRACKS -> loadTracks(page, pageSize)
            CarMediaId.Folder.AUDIOBOOKS -> loadAudiobooks(page, pageSize)
            CarMediaId.Folder.GENRES -> buildGenreList()
            CarMediaId.Folder.SERVER_BROWSE -> loadServerBrowse(null)
        }

    private suspend fun handleAddMediaItem(queueId: String, item: MediaItem) {
        val searchQuery = item.requestMetadata.searchQuery?.trim()
        if (searchQuery != null && item.mediaId.isEmpty()) {
            if (searchQuery.isBlank()) startMix(queueId, ShortcutAction.SmartMix) else handleVoiceSearch(queueId, searchQuery)
            return
        }
        when (val id = CarMediaId.parse(item.mediaId)) {
            CarMediaId.SmartMix -> startMix(queueId, ShortcutAction.SmartMix)
            is CarMediaId.GenreRadio -> startMix(queueId, ShortcutAction.GenreRadio(id.genre))
            // Checked before the request URI, which on these rows is the bare track's.
            is CarMediaId.FeedTrack -> playFromCar(queueId, id.text) {
                musicRepository.playTrackThenFeed(queueId, id.trackUri, id.feedUri)
            }
            is CarMediaId.ContainerTrack -> playFromCar(queueId, id.text) {
                musicRepository.playContainerFrom(queueId, id.containerUri, id.trackUri)
            }
            else -> {
                val uri = item.requestMetadata.mediaUri?.toString()
                    ?: (id as? CarMediaId.Direct)?.uri
                    ?: (id as? CarMediaId.Item)?.uri
                if (uri == null) {
                    Log.w(TAG, "onAddMediaItems: could not resolve mediaId=${MediaIdentity.withoutAddressLogins(item.mediaId)}")
                    return
                }
                playFromCar(queueId, uri) { musicRepository.playMedia(queueId, uri, option = "replace") }
            }
        }
    }

    private suspend fun playFromCar(queueId: String, what: String, play: suspend () -> Unit) {
        tryOrElse({ Log.e(TAG, "Playing ${MediaIdentity.withoutAddressLogins(what)} failed", it) }) {
            playerRepository.setQueueFilterMode(queueId, PlayerRepository.QueueFilterMode.NORMAL)
            play()
        }
    }

    private suspend fun handleVoiceSearch(queueId: String, query: String) {
        try {
            val results = musicRepository.search(query)
            val targetUri = results.playlists.firstOrNull()?.uri
                ?: results.albums.firstOrNull()?.uri
                ?: results.tracks.firstOrNull()?.uri
                ?: results.artists.firstOrNull()?.let { artist ->
                    musicRepository.getArtistTracks(artist.itemId, artist.provider).firstOrNull()?.uri
                }
            if (targetUri == null) {
                Log.w(TAG, "Voice search: no playable result for '$query'")
                return
            }
            playerRepository.setQueueFilterMode(queueId, PlayerRepository.QueueFilterMode.NORMAL)
            musicRepository.playMedia(queueId, targetUri, option = "replace")
        } catch (e: Exception) {
            Log.e(TAG, "Voice search failed for '$query'", e)
        }
    }

    // The AAOS media center renders root browsable children as TOP TABS and hard-caps
    // them at ~4 (no scroll, no "More" overflow - extra roots just vanish). Android Auto
    // gets four: Discover (the engine-driven landing feed, like the phone app), Library
    // (nests the collection categories), Browse (server browse) and Mixes (Play Smart Mix +
    // every genre radio in one tab). The car gets three, with Browse moved into Library:
    // the tabs have a fixed width, and on a 1024dp wide screen the fourth one ran under
    // the search icon whatever its title.
    private fun buildRootCategories(): List<MediaItem> = listOfNotNull(
        // Discover children render as cover-art TILES (grid content style), so each
        // feed section becomes a horizontally-scrollable row of tiles grouped under
        // its title - the phone-app carousel look (the host lays the grid out).
        browseFolder(
            CarMediaId.Folder.DISCOVER,
            "Discover",
            MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
            net.asksakis.massdroidv2.auto.R.drawable.ic_tab_discover,
            gridChildren = true
        ),
        browseFolder(
            CarMediaId.Folder.LIBRARY,
            "Library",
            MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
            net.asksakis.massdroidv2.auto.R.drawable.ic_tab_library,
            listItem = true
        ),
        browseRootFolder().takeUnless { net.asksakis.massdroidv2.BuildConfig.IS_AUTOMOTIVE },
        browseFolder(
            CarMediaId.Folder.MIXES,
            "Mixes",
            MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
            net.asksakis.massdroidv2.auto.R.drawable.ic_tab_smart_mix,
            listItem = true
        ),
    )

    // The "Mixes" tab: the one-tap Smart Mix generator followed by a radio for
    // every genre a radio can start from. "smart_mix" -> ShortcutAction.SmartMix, "genre_radio|<g>" ->
    // ShortcutAction.GenreRadio (both via handleAddMediaItem).
    private suspend fun buildSmartMixesItems(): List<MediaItem> = buildList {
        add(
            playableItem(
                CarMediaId.SmartMix,
                "Play Smart Mix",
                MediaMetadata.MEDIA_TYPE_PLAYLIST,
                net.asksakis.massdroidv2.auto.R.drawable.ic_tab_smart_mix,
                listItem = true
            )
        )
        addAll(buildGenreRadioList())
    }

    // The "Discover" landing tab: the same feed the phone and the TV show, from the shared
    // :core DiscoverFeedStore, flattened into grouped rows (each DiscoverSection becomes a
    // labeled group via its title). The store builds it once per process for every screen; a
    // feed older than DISCOVER_FEED_TTL_MS is rebuilt before the car gets it.
    private suspend fun buildDiscoverItems(): List<MediaItem> {
        val sections = discoverFeedStore.awaitFeed(maxAgeMs = DISCOVER_FEED_TTL_MS)
        return sections.flatMap { section ->
            when (section) {
                is DiscoverSection.ArtistSection ->
                    section.artists.map { it.toBrowsableMediaItem(section.title) }
                is DiscoverSection.AlbumSection ->
                    section.albums.map { it.toBrowsableMediaItem(section.title) }
                is DiscoverSection.TrackSection ->
                    section.tracks.map { it.toPlayableMediaItem(section.title) }
                is DiscoverSection.PlaylistSection ->
                    section.playlists.map { it.toBrowsableMediaItem(section.title) }
                // Genre radios have their own "Mixes" tab in the car, so they are
                // not duplicated in Discover - which makes the album recommendations
                // ("Albums You Might Like") the lead section.
                is DiscoverSection.GenreRadioSection -> emptyList()
                is DiscoverSection.BrowseSection ->
                    section.items.mapNotNull { it.toDiscoverMediaItem(section.title) }
            }
        }
    }

    // One item of a home row with mixed or spoken content. A genre is left out, because the
    // Mixes tab lists every genre radio. A podcast plays, because the car has no podcast page.
    private fun BrowseItem.toDiscoverMediaItem(groupTitle: String): MediaItem? =
        when (MediaType.fromApi(mediaType)) {
            MediaType.ARTIST -> toArtist().toBrowsableMediaItem(groupTitle)
            MediaType.ALBUM -> toAlbum().toBrowsableMediaItem(groupTitle)
            MediaType.PLAYLIST -> toPlaylist().toBrowsableMediaItem(groupTitle)
            MediaType.GENRE -> null
            else -> toBrowseMediaItem(AutoBrowseExtras.groupTitleExtras(groupTitle), subtitle = typeLabel)
        }

    // The server's Browse tree: a root tab in Android Auto, the last Library row in the car.
    private fun browseRootFolder(): MediaItem = browseFolder(
        CarMediaId.Folder.SERVER_BROWSE,
        "Browse",
        MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
        net.asksakis.massdroidv2.auto.R.drawable.ic_tab_browse,
        listItem = true
    )

    // The "Library" tab's children: the collection categories as a list (Albums and
    // Artists keep their grid for their own children via gridChildren).
    private fun buildLibraryCategories(): List<MediaItem> = listOfNotNull(
        browseFolder(
            CarMediaId.Folder.PLAYLISTS,
            "Playlists",
            MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
            net.asksakis.massdroidv2.auto.R.drawable.ic_tab_playlists,
            listItem = true
        ),
        browseFolder(
            CarMediaId.Folder.ALBUMS,
            "Albums",
            MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS,
            net.asksakis.massdroidv2.auto.R.drawable.ic_tab_albums,
            gridChildren = true
        ),
        browseFolder(
            CarMediaId.Folder.ARTISTS,
            "Artists",
            MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS,
            net.asksakis.massdroidv2.auto.R.drawable.ic_tab_artists,
            gridChildren = true
        ),
        browseFolder(
            CarMediaId.Folder.TRACKS,
            "Tracks",
            MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
            net.asksakis.massdroidv2.auto.R.drawable.ic_tab_tracks,
            listItem = true
        ),
        browseFolder(
            CarMediaId.Folder.GENRES,
            "Genres",
            MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
            net.asksakis.massdroidv2.auto.R.drawable.ic_tab_genres,
            listItem = true
        ),
        browseFolder(
            CarMediaId.Folder.AUDIOBOOKS,
            "Audiobooks",
            MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
            net.asksakis.massdroidv2.auto.R.drawable.ic_tab_audiobooks,
            listItem = true
        ),
        browseRootFolder().takeIf { net.asksakis.massdroidv2.BuildConfig.IS_AUTOMOTIVE },
    )

    // A failure is thrown on, not turned into an empty folder: onGetChildren answers it with an
    // error the host retries, while an empty success is cached and the folder stays blank.
    private suspend fun loadServerBrowse(path: String?): List<MediaItem> =
        musicRepository.browse(path)
            .filter { it.name != ".." }
            .map { it.toBrowseMediaItem() }

    // Browse is a plain list (provider folders + tracks), top to bottom.
    private fun BrowseItem.toBrowseMediaItem(
        extras: Bundle = AutoBrowseExtras.listItemExtras(),
        subtitle: String? = null
    ): MediaItem {
        val resolvedMediaType = when {
            isFolder -> MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
            mediaType.equals("track", ignoreCase = true) -> MediaMetadata.MEDIA_TYPE_MUSIC
            mediaType.equals("album", ignoreCase = true) -> MediaMetadata.MEDIA_TYPE_ALBUM
            mediaType.equals("artist", ignoreCase = true) -> MediaMetadata.MEDIA_TYPE_ARTIST
            mediaType.equals("playlist", ignoreCase = true) -> MediaMetadata.MEDIA_TYPE_PLAYLIST
            mediaType.equals("radio", ignoreCase = true) -> MediaMetadata.MEDIA_TYPE_RADIO_STATION
            mediaType.equals("audiobook", ignoreCase = true) -> MediaMetadata.MEDIA_TYPE_AUDIO_BOOK
            mediaType.equals("podcast", ignoreCase = true) -> MediaMetadata.MEDIA_TYPE_PODCAST
            mediaType.equals("podcast_episode", ignoreCase = true) -> MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE
            else -> MediaMetadata.MEDIA_TYPE_MIXED
        }
        return carItem(
            id = if (isFolder) CarMediaId.ServerFolder(path ?: uri) else CarMediaId.Direct(uri),
            title = name,
            mediaType = resolvedMediaType,
            artworkUri = coverOf(imageUrl, name),
            browsable = isFolder,
            playable = !isFolder,
            extras = extras,
            uri = uri,
        ) { setSubtitle(subtitle) }
    }

    private suspend fun buildGenreList(): List<MediaItem> {
        return genreRepository.libraryGenres().map { genre ->
            browseFolder(
                CarMediaId.Genre(genre),
                genre.replaceFirstChar { it.uppercase() },
                MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS,
                listItem = true
            )
        }
    }

    private suspend fun loadGenreArtists(genre: String): List<MediaItem> {
        return genreRepository.libraryArtistsForGenre(genre).map { artist ->
            browseFolder(
                CarMediaId.Item(CarMediaId.Kind.ARTIST, artist.provider, artist.itemId),
                artist.name,
                MediaMetadata.MEDIA_TYPE_ARTIST,
                listItem = true
            )
        }
    }

    private suspend fun buildGenreRadioList(): List<MediaItem> {
        // Every genre of the Discover feed, not only the ten top genres its tiles show. A
        // library genre whose artists are outside the feed's artist pool and history has no
        // radio, so the Genres browse tab lists genres this list leaves out.
        discoverFeedStore.awaitFeed(maxAgeMs = DISCOVER_FEED_TTL_MS)
        return discoverFeedStore.radioGenres().sortedBy { it.name.lowercase() }.map { genre ->
            playableItem(
                CarMediaId.GenreRadio(genre.name),
                genre.name.replaceFirstChar { it.uppercase() },
                MediaMetadata.MEDIA_TYPE_PLAYLIST,
                listItem = true
            )
        }
    }

    private fun playableItem(
        id: CarMediaId,
        title: String,
        mediaType: Int,
        iconResId: Int? = null,
        listItem: Boolean = false
    ): MediaItem = carItem(
        id = id,
        title = title,
        mediaType = mediaType,
        artworkUri = iconResId?.let { iconArtworkUri(it) },
        playable = true,
        extras = if (listItem) AutoBrowseExtras.listItemExtras() else null,
    )

    private fun browseFolder(
        id: CarMediaId,
        title: String,
        mediaType: Int,
        iconResId: Int? = null,
        listItem: Boolean = false,
        gridChildren: Boolean = false
    ): MediaItem = carItem(
        id = id,
        title = title,
        mediaType = mediaType,
        artworkUri = iconResId?.let { iconArtworkUri(it) },
        browsable = true,
        extras = when {
            // gridChildren wins over listItem: the visual categories (Albums, Artists,
            // Browse) render their children as a cover/circle grid; everything else lists.
            gridChildren -> AutoBrowseExtras.gridItemExtras()
            listItem -> AutoBrowseExtras.listItemExtras()
            else -> null
        },
    )

    /** Every row of the tree is built here. [uri] is what plays when the host sends the request metadata back. */
    private fun carItem(
        id: CarMediaId,
        title: String,
        mediaType: Int,
        artworkUri: android.net.Uri?,
        browsable: Boolean = false,
        playable: Boolean = false,
        extras: Bundle? = null,
        uri: String? = null,
        details: MediaMetadata.Builder.() -> Unit = {}
    ): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setIsBrowsable(browsable)
            .setIsPlayable(playable)
            .setMediaType(mediaType)
            .setArtworkUri(artworkUri)
            .setExtras(extras)
            .apply(details)
            .build()
        val request = uri?.let { MediaItem.RequestMetadata.Builder().setMediaUri(android.net.Uri.parse(it)).build() }
        return MediaItem.Builder()
            .setMediaId(id.text)
            .setMediaMetadata(metadata)
            .apply { if (request != null) setRequestMetadata(request) }
            .build()
    }

    private fun coverOf(imageUrl: String?, name: String): android.net.Uri =
        imageUrl?.let { carArtworkUri(context, it) } ?: AutoBrowseExtras.placeholderArtworkUri(context, name)

    private fun groupExtras(groupTitle: String?): Bundle? = groupTitle?.let { AutoBrowseExtras.groupTitleExtras(it) }

    // Category icons: content:// PNG render on the car (the AAOS media center can't
    // decode a cross-package vector android.resource://), raw android.resource on phone/TV.
    private fun iconArtworkUri(iconResId: Int): android.net.Uri = carIconUri(context, iconResId)

    private suspend fun loadArtists(page: Int, pageSize: Int): List<MediaItem> {
        return musicRepository.getArtists(limit = pageSize, offset = page * pageSize, orderBy = "name")
            .map { it.toBrowsableMediaItem() }
    }

    private suspend fun loadAlbums(page: Int, pageSize: Int, orderBy: String = "name"): List<MediaItem> {
        return musicRepository.getAlbums(limit = pageSize, offset = page * pageSize, orderBy = orderBy)
            .map { it.toBrowsableMediaItem() }
    }

    private suspend fun loadPlaylists(page: Int, pageSize: Int): List<MediaItem> {
        return musicRepository.getPlaylists(limit = pageSize, offset = page * pageSize)
            .map { it.toBrowsableMediaItem() }
    }

    private suspend fun loadTracks(page: Int, pageSize: Int): List<MediaItem> {
        return musicRepository.getTracks(limit = pageSize, offset = page * pageSize, orderBy = "last_played")
            .map { it.toPlayableMediaItem() }
    }

    private suspend fun loadAudiobooks(page: Int, pageSize: Int): List<MediaItem> {
        // Each audiobook is one playable item; tapping it starts the book via
        // its real URI, so play goes through playMedia (NEW_STREAM) and never
        // hits the single-item next/previous wedge.
        return musicRepository.getAudiobooks(limit = pageSize, offset = page * pageSize, orderBy = "name")
            .map { it.toAudiobookMediaItem() }
    }

    // The host often sends back only the id, so an audiobook's id is its full address: the parts
    // of a "track" id would address a different item.
    private fun Track.toAudiobookMediaItem(): MediaItem = carItem(
        id = CarMediaId.Direct(uri),
        title = name,
        mediaType = MediaMetadata.MEDIA_TYPE_AUDIO_BOOK,
        artworkUri = coverOf(imageUrl, name),
        playable = true,
        extras = AutoBrowseExtras.listItemExtras(),
        uri = uri,
    ) { setArtist(artistNames.ifEmpty { null }) }

    private suspend fun loadSubItems(parent: CarMediaId.Item, page: Int, pageSize: Int): List<MediaItem> {
        val (kind, provider, itemId) = parent
        val items = when (kind) {
            // The phone's artist page: library albums, then the provider discography beyond
            // them, and the artist's tracks when there is no album (#86).
            CarMediaId.Kind.ARTIST -> when (val artistPage = CarArtistPage.load(musicRepository, itemId, provider)) {
                is CarArtistPage.Albums -> artistPage.albums.map { it.toBrowsableMediaItem() }
                is CarArtistPage.Tracks -> artistPage.tracks.map { it.toPlayableMediaItem() }
            }
            // A tapped track of an album or a regular playlist starts the container there, and the
            // rest follows. A dynamic playlist lists a sample of its feed: the tapped track starts
            // and the feed carries on after it. Either way the row's id names both.
            CarMediaId.Kind.ALBUM -> musicRepository.getAlbumTracks(itemId, provider)
                .map { it.toPlayableMediaItem(id = CarMediaId.ContainerTrack(parent.uri, it.uri)) }
            CarMediaId.Kind.PLAYLIST -> musicRepository.getPlaylistTracks(itemId, provider)
                .map { it.toPlayableMediaItem(id = CarMediaId.ContainerTrack(parent.uri, it.uri)) }
            CarMediaId.Kind.DYNAMIC_PLAYLIST -> musicRepository.getPlaylistTracks(itemId, provider)
                .map { it.toPlayableMediaItem(id = CarMediaId.FeedTrack(parent.uri, it.uri)) }
            CarMediaId.Kind.TRACK -> emptyList()
        }
        // The server returns the whole list, so the page the host asked for is cut here. Without
        // it a host that pages got the full list again on every page.
        return items.drop(page * pageSize).take(pageSize)
    }

    private fun Artist.toBrowsableMediaItem(groupTitle: String? = null): MediaItem = carItem(
        id = CarMediaId.Item(CarMediaId.Kind.ARTIST, provider, itemId),
        title = name,
        mediaType = MediaMetadata.MEDIA_TYPE_ARTIST,
        artworkUri = coverOf(imageUrl, name),
        browsable = true,
        extras = groupExtras(groupTitle),
    )

    private fun Album.toBrowsableMediaItem(groupTitle: String? = null): MediaItem = carItem(
        id = CarMediaId.Item(CarMediaId.Kind.ALBUM, provider, itemId),
        title = name,
        mediaType = MediaMetadata.MEDIA_TYPE_ALBUM,
        artworkUri = coverOf(imageUrl, name),
        browsable = true,
        playable = true,
        extras = groupExtras(groupTitle),
        uri = uri,
    ) { setArtist(artistNames.ifEmpty { null }) }

    private fun Track.toPlayableMediaItem(
        groupTitle: String? = null,
        id: CarMediaId = CarMediaId.Item(CarMediaId.Kind.TRACK, provider, itemId)
    ): MediaItem = carItem(
        id = id,
        title = name,
        mediaType = MediaMetadata.MEDIA_TYPE_MUSIC,
        artworkUri = coverOf(imageUrl, name),
        playable = true,
        extras = groupExtras(groupTitle),
        uri = uri,
    ) {
        setArtist(artistNames.ifEmpty { null })
        setAlbumTitle(albumName.ifEmpty { null })
    }

    private fun Playlist.toBrowsableMediaItem(groupTitle: String? = null): MediaItem = carItem(
        id = CarMediaId.Item(
            if (isDynamic) CarMediaId.Kind.DYNAMIC_PLAYLIST else CarMediaId.Kind.PLAYLIST, provider, itemId
        ),
        title = name,
        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
        artworkUri = coverOf(imageUrl, name),
        browsable = true,
        playable = true,
        extras = groupExtras(groupTitle),
        uri = uri,
    )

    private fun MediaKeyRoutePolicy.Route.logLabel(): String = when (this) {
        MediaKeyRoutePolicy.Route.SENDSPIN -> "to Sendspin"
        MediaKeyRoutePolicy.Route.SESSION_PLAYER -> "to the selected player"
        MediaKeyRoutePolicy.Route.DROPPED -> "dropped, Sendspin is not the target"
    }

    private companion object {
        private const val TAG = "AndroidAutoBrowse"
        /** The wait for the item behind a playing-screen link, so a slow server cannot hold the car. */
        private const val GET_ITEM_TIMEOUT_MS = 10_000L
        private const val PAGE_SIZE_DEFAULT = 50
        /** The most items one browse page asks MA for; the library screens page by 500 too. */
        private const val PAGE_SIZE_MAX = 500
        private const val DISCOVER_FEED_TTL_MS = 10 * 60 * 1000L

        /**
         * What an unknown caller may do: play, pause, skip and seek, and read what is
         * playing now. No timeline (the queue), no media item changes and no library.
         */
        private val TRANSPORT_COMMANDS: Player.Commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_METADATA,
            )
            .build()
    }
}
