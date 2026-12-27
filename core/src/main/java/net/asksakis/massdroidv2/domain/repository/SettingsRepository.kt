package net.asksakis.massdroidv2.domain.repository

import kotlinx.coroutines.flow.Flow
import net.asksakis.massdroidv2.domain.model.LibraryDisplayMode
import net.asksakis.massdroidv2.domain.model.LibraryTabKey
import net.asksakis.massdroidv2.domain.model.ServerAccount
import net.asksakis.massdroidv2.domain.model.SortOption
import net.asksakis.massdroidv2.domain.player.ExternalSkipMode

interface SettingsRepository : TrustedServerStore {
    val serverUrl: Flow<String>
    val authToken: Flow<String>
    val selectedPlayerId: Flow<String?>
    val clientCertAlias: Flow<String?>
    val username: Flow<String>
    val password: Flow<String>
    val sendspinEnabled: Flow<Boolean>
    val smartListeningEnabled: Flow<Boolean>

    /**
     * The set of music providers the blocked-artist uris were last expanded
     * against.
     *
     * A block is stored under every uri the server knows for that artist, which
     * is a snapshot: add a provider later and the artist gains a uri nobody
     * blocked, so they start playing again from the new one. Remembering WHICH
     * providers the expansion saw turns "run once ever" into "run again when
     * the answer could have changed".
     */
    val blockedArtistAliasProviders: Flow<String>
    suspend fun setBlockedArtistAliasProviders(fingerprint: String)

    /**
     * Version of the MusicBrainz identity re-check that has already run. Bumped in
     * code when a new identification method makes previously cached answers worth
     * re-asking; 0 means none has run.
     */
    val musicBrainzIdentityRevision: Flow<Int>
    suspend fun setMusicBrainzIdentityRevision(revision: Int)
    /** The last cache key the namesake genre repair finished, so a stopped run resumes after it. */
    val musicBrainzRepairCursor: Flow<String>
    suspend fun setMusicBrainzRepairCursor(cacheKey: String)
    /** Runs in a row that ended without an answer at [musicBrainzRepairFailedRow]. */
    val musicBrainzRepairFailures: Flow<Int>
    suspend fun setMusicBrainzRepairFailures(count: Int)

    /** The cache key of the row [musicBrainzRepairFailures] counts. */
    val musicBrainzRepairFailedRow: Flow<String>
    suspend fun setMusicBrainzRepairFailedRow(cacheKey: String)

    /**
     * The highest version code whose new features have already been shown. Zero on a fresh
     * install, which is also why a first run shows nothing: somebody who has never used
     * the app is not catching up on what changed.
     */
    val lastSeenWhatsNewVersion: Flow<Int>
    suspend fun setLastSeenWhatsNewVersion(versionCode: Int)
    /** Search results layout: true = grid (the default), false = list. Persisted. */
    val searchGridMode: Flow<Boolean>
    suspend fun setSearchGridMode(grid: Boolean)

    /**
     * The searches that returned something, most recent first and capped at ten.
     *
     * The list is the search screen's history: the query text is all it needs,
     * because re-running the search is cheaper than storing results that the
     * server may have changed in the meantime.
     */
    val recentSearches: Flow<List<String>>

    /**
     * Remember [query] as the newest entry, dropping [replacing] if it is given.
     *
     * Searching runs while the listener is still typing, so one search for
     * "pink floyd" can also store "pink" on the way to it. The caller passes
     * that earlier entry as [replacing] when it came from the same typing run,
     * which leaves "pink floyd" alone in the history. Only the caller can tell
     * the two apart: "adele" searched yesterday and "adele 30" searched today
     * are two searches worth keeping, and they look identical to this layer.
     */
    suspend fun addRecentSearch(query: String, replacing: String? = null)
    suspend fun removeRecentSearch(query: String)
    suspend fun clearRecentSearches()

    /** Smart Mix variety 0f..1f: higher = wider per-artist track pool + jitter so repeated mixes diverge. */
    val smartMixVariety: Flow<Float>
    /** Smart Mix discovery 0f..1f: higher = more exploration / adjacent artists and genres, less comfort. */
    val smartMixDiscovery: Flow<Float>
    /** Smart Mix length 0f..1f: mapped to a track-count target for generated mixes. */
    val smartMixLength: Flow<Float>
    /** Smart Mix strictness 0f..1f: higher = seed only from your more-loved tracks (by score). */
    val smartMixStrictness: Flow<Float>
    val includeBetaUpdates: Flow<Boolean>
    /**
     * Whether the app keeps its own log on the device (the file "Share logs" sends). Null until
     * the user chooses; the app then applies its build's default, on in debug builds only.
     */
    val persistentLogEnabled: Flow<Boolean?>

    /** Whether Now Playing shows a few words about the album or the artist under the cover. On by default. */
    val showAboutText: Flow<Boolean>
    val sendspinClientId: Flow<String?>
    /**
     * The player id this phone used before it switched to its Sendspin Noise identity, null when
     * it never had one. Kept for good: each MA server moves that player's settings on its own
     * connection, and NFC tags and the saved selection still name it.
     */
    val sendspinLegacyClientId: Flow<String?>
    /** MA server ids on which the legacy player's settings have been moved, or that never had it. */
    val sendspinMigratedServers: Flow<Set<String>>
    /**
     * Unpairs this phone is holding to, one entry per Sendspin server (Noise `server_id`) and MA
     * session, as `server_id@session` (see `SendspinNoiseConnector.unpairedSessionKey`). Within that
     * session the phone does not pair with the server again by itself; "Pair again", switching
     * Sendspin on, or a new MA login ends the hold.
     */
    val sendspinUnpairedServers: Flow<Set<String>>
    val libraryDisplayModes: Flow<Map<LibraryTabKey, LibraryDisplayMode>>
    val librarySortOptions: Flow<Map<Int, SortOption>>
    val librarySortDescending: Flow<Map<Int, Boolean>>
    val libraryFavoritesOnly: Flow<Map<Int, Boolean>>
    val libraryProviderFilters: Flow<Map<Int, Set<String>>>
    /** The Artists tab lists only artists credited on an album in the library. */
    val libraryAlbumArtistsOnly: Flow<Boolean>
    /** The album types the Albums tab keeps, as the server spells them; empty keeps all. */
    val libraryAlbumTypes: Flow<Set<String>>
    // Single global sort for the tracks inside any playlist (PlaylistDetail), applied to every
    // playlist and persisted across navigation/restart (not per-playlist, not per-tab).
    val playlistSortKey: Flow<String>
    val playlistSortDescending: Flow<Boolean>
    val themeMode: Flow<String>
    val sendspinAudioFormat: Flow<String>

    /** What external next and previous do on audiobooks and podcast episodes (#94). */
    val externalSkipMode: Flow<ExternalSkipMode>
    suspend fun setExternalSkipMode(mode: ExternalSkipMode)
    val sendspinClockOffsetUs: Flow<Long>
    /**
     * Whether Sendspin player volume should be bridged to the phone's
     * STREAM_MUSIC. ON (default): hardware volume keys, in-app slider, AA host
     * volume, and the MA-side player volume all converge on a single gain
     * stage. OFF: STREAM_MUSIC stays independent — useful in cars where the
     * head unit attenuates further and the user wants phone STREAM_MUSIC at
     * 100% for full-fidelity BT transport while still controlling the
     * Sendspin player volume server-side.
     */
    val sendspinSyncSystemVolume: Flow<Boolean>
    /**
     * Phone-as-speaker output dynamic-range compressor level: 0 = off, 1 = soft,
     * 2 = medium, 3 = hard. Amplitude-only effect in the native output (sync-safe).
     * Higher levels reduce dynamic range (louder, denser) for noisy or late-night
     * listening; 0 keeps the original dynamics. Default 0.
     */
    val sendspinCompressorLevel: Flow<Int>
    /**
     * High-end output quantization for phone-as-speaker: noise-shaped TPDF dither
     * at the float->int16 step (sync-safe, amplitude only). Default off.
     */
    val sendspinDither: Flow<Boolean>
    /**
     * BT output devices the app has routed to at least once (route keys like
     * `bt:MINI45864`). Populates the "car audio" picker so the user can flag a
     * device without us enumerating bonded devices (no BLUETOOTH_CONNECT).
     */
    val knownBtDevices: Flow<Set<String>>

    /**
     * Cluster genres of the last few seed-track Smart Mixes, newest LAST, so the
     * generator can rotate genre families instead of rebuilding the same cluster.
     *
     * Persisted rather than kept in memory only: Android kills a backgrounded app
     * routinely, and an in-process deque meant the anti-repeat window reset to
     * empty on every process death. Verified on device: the first mix of each new
     * PID filtered 183 of 183 candidate seeds, i.e. it had no history to avoid.
     */
    /**
     * Recent-mix cool-down windows, persisted for the same reason the cluster
     * rotation is: Android kills a backgrounded app routinely, and these live in
     * memory, so a process death used to reset almost all of the cross-mix
     * repetition protection. Newest window last.
     *
     * Stored with the same line/comma encoding as [recentSeedClusterGenres] rather
     * than as JSON, since the shape is identical and it keeps one format in this
     * file.
     */
    val recentMixTrackUris: Flow<List<Set<String>>>
    suspend fun setRecentMixTrackUris(windows: List<Set<String>>)
    val recentMixArtistKeys: Flow<List<Set<String>>>
    suspend fun setRecentMixArtistKeys(windows: List<Set<String>>)
    val recentMixGenres: Flow<List<String>>
    suspend fun setRecentMixGenres(genres: List<String>)

    val recentSeedClusterGenres: Flow<List<Set<String>>>
    suspend fun setRecentSeedClusterGenres(clusters: List<Set<String>>)
    /**
     * BT devices (route keys) flagged as car audio: on connect their output is
     * pinned to STREAM_MUSIC 100% (the head unit's own dial does the attenuation)
     * and the STREAM_MUSIC<->MA volume bridge is disabled so a car-pinned level is
     * never reset. Other BT devices keep the normal bridge.
     */
    val carAudioBtDevices: Flow<Set<String>>

    /**
     * Playlists the listener pinned to the top of the library, by URI.
     *
     * Local only: Music Assistant has no notion of a pinned playlist, so this lives
     * here and nowhere else.
     *
     * A pin for a playlist that has since been deleted is left in place rather than
     * chased: it draws nothing, and pruning by absence would wipe pins whenever a
     * provider is down or a page limit cut the listing short. Owner's call, and the
     * stored set is a handful of URIs either way.
     */
    val pinnedPlaylistUris: Flow<Set<String>>

    suspend fun setPlaylistPinned(uri: String, pinned: Boolean)

    /**
     * Last known Sendspin player volume (0..100), persisted across process
     * death. The MA server resets a re-registering Sendspin player to 100%, so
     * on startup we seed it back from this value rather than the phone's live
     * STREAM_MUSIC, which at launch can reflect a different output route's
     * stored level (the app's audio route is torn down on exit). Default 100.
     */
    val sendspinLastVolume: Flow<Int>
    /**
     * Cached one-way mic-path latency in microseconds, measured once on the
     * phone built-in speaker (chirp roundTrip minus Oboe outputHAL). Stays
     * stable per device + Android version, so subsequent BT calibrations
     * skip the phone-speaker reference pass and reuse this value to isolate
     * the BT output latency from the chirp roundTrip. 0 means uncalibrated;
     * callers fall back to a single-pass BT calibration (with Oboe input
     * latency as an approximation) in that case.
     */
    val acousticRouteCalibrations: Flow<Map<String, AcousticRouteCalibration>>

    /**
     * The listener's fine-tune per output, by the same route keys as
     * [acousticRouteCalibrations] plus "wired" and "usb". Range
     * -[OUTPUT_FINE_TUNE_MAX_MS]..+[OUTPUT_FINE_TUNE_MAX_MS] ms, positive plays
     * later (the sign of the engine's sync delay). Outputs at 0 have no entry.
     */
    val outputFineTuneMs: Flow<Map<String, Int>>

    /** True once the listener asked not to be offered a calibration again, on any output. */
    val calibrationOffersDeclined: Flow<Boolean>

    suspend fun setServerUrl(url: String)
    suspend fun setAuthToken(token: String)
    suspend fun setSelectedPlayerId(playerId: String?)
    suspend fun setClientCertAlias(alias: String?)
    suspend fun setUsername(username: String)
    suspend fun setPassword(password: String)

    /**
     * The account saved for the Music Assistant server [serverId] (its `server_id`), so a
     * sign-in to a server used before can continue with its own token. Blank when none is
     * saved. The keys above stay the account of the current server, which the TV and the car
     * read; these are kept beside them, one entry per server.
     */
    fun serverAccount(serverId: String): Flow<ServerAccount>

    /**
     * Saves a sign-in that succeeded: the current account (token, username, password, trusted
     * server), the server's own token and username, the address with the time it was used, and
     * the server address last, so the saved address never names a server whose token is not
     * saved yet. The address now leads to this server; another server that was saved at it
     * keeps its token.
     */
    suspend fun saveSignIn(serverId: String, url: String, token: String, username: String, password: String)

    /** Saves the token of a connection that signed in by itself, such as a reconnect. */
    suspend fun saveConnectionToken(serverId: String, url: String, token: String)

    /** Forgets [token] wherever it is saved, the current account and [serverId]'s entry, in one edit. */
    suspend fun forgetRejectedToken(serverId: String?, token: String)

    /** Forgets the token saved for [serverId]; its username stays for the sign-in form. */
    suspend fun forgetServerToken(serverId: String)

    /**
     * Copies the account saved before tokens were kept per server into the entry of the server
     * it belongs to, once per install. Later calls do nothing.
     */
    suspend fun migrateToServerAccounts()

    /**
     * Every address this phone signed in through, most recently used first, for the server list
     * of the sign-in. One server can have several, such as its home and its remote address.
     */
    val usedServerUrls: Flow<List<String>>

    /**
     * Forgets the address [url]. The server behind it, [serverId] when the address answered
     * with one, else the server it was saved for, loses its token and username too when it has
     * no other address and is not the current server. The current address ([savedUrl]) is never
     * forgotten, and nothing is when [savedUrl] could not be read.
     */
    suspend fun forgetServerAt(url: String, serverId: String?, savedUrl: String)
    suspend fun setSendspinEnabled(enabled: Boolean)
    suspend fun setSmartListeningEnabled(enabled: Boolean)
    suspend fun setSmartMixVariety(value: Float)
    suspend fun setSmartMixDiscovery(value: Float)
    suspend fun setSmartMixLength(value: Float)
    suspend fun setSmartMixStrictness(value: Float)
    /** Restore all Smart Mix tuning knobs (variety, discovery, length) to defaults. */
    suspend fun resetSmartMixTuning()
    suspend fun setIncludeBetaUpdates(enabled: Boolean)
    suspend fun setPersistentLogEnabled(enabled: Boolean)
    suspend fun setShowAboutText(enabled: Boolean)
    suspend fun setSendspinClientId(clientId: String)
    suspend fun setSendspinLegacyClientId(playerId: String)
    suspend fun addSendspinMigratedServer(serverId: String)
    suspend fun addSendspinUnpairedServer(serverId: String)
    suspend fun removeSendspinUnpairedServer(serverId: String)
    suspend fun clearSendspinUnpairedServers()

    /**
     * Records that the library sync ran against [serverId] and returns every MA server it has
     * run against, this one included. The local artist table holds the library ids of all of
     * them, and the database has no column that says which server a row came from. The first
     * call starts from every server this device already has an account on.
     */
    suspend fun addLibrarySyncServer(serverId: String): Set<String>

    /** The MA server the cached MA answers in the database belong to, or null before the first. */
    val maCacheServer: Flow<String?>

    suspend fun setMaCacheServer(serverId: String)
    suspend fun setLibraryDisplayMode(tab: LibraryTabKey, mode: LibraryDisplayMode)
    suspend fun setLibrarySortOption(tab: Int, option: SortOption)
    suspend fun setLibrarySortDescending(tab: Int, descending: Boolean)
    suspend fun setLibraryFavoritesOnly(tab: Int, favoritesOnly: Boolean)
    suspend fun setLibraryAlbumArtistsOnly(enabled: Boolean)
    suspend fun setLibraryAlbumTypes(types: Set<String>)
    suspend fun setLibraryProviderFilters(tab: Int, instanceIds: Set<String>)
    suspend fun setPlaylistSortKey(key: String)
    suspend fun setPlaylistSortDescending(descending: Boolean)
    suspend fun setThemeMode(mode: String)
    suspend fun setSendspinAudioFormat(format: String)
    suspend fun setSendspinClockOffsetUs(offsetUs: Long)
    suspend fun setSendspinSyncSystemVolume(enabled: Boolean)
    suspend fun setSendspinCompressorLevel(level: Int)
    suspend fun setSendspinDither(enabled: Boolean)
    /** Record a BT route key as seen (idempotent), for the car-audio picker. */
    suspend fun recordKnownBtDevice(routeKey: String)
    /** Flag/unflag a BT route key as car audio (full volume on connect). */
    suspend fun setCarAudioBtDevice(routeKey: String, enabled: Boolean)
    suspend fun setSendspinLastVolume(volume: Int)
    suspend fun setAcousticRouteCalibration(routeKey: String, calibration: AcousticRouteCalibration)
    suspend fun removeAcousticRouteCalibration(routeKey: String)

    /** Stops the calibration offers for good; the player settings still start a calibration. */
    suspend fun declineCalibrationOffers()

    /** Stores [routeKey]'s fine-tune, clamped to its range; 0 removes the entry. */
    suspend fun setOutputFineTuneMs(routeKey: String, ms: Int)

    /**
     * Removes the legacy global Sendspin sync delay (-1000..+1000 ms, positive
     * played later) the first time it is called and returns the value it held;
     * returns null on every later call. The phone replaced it with a fine-tune
     * per output, the TV with a manual output delay per output.
     */
    suspend fun resetLegacySyncDelayOnce(): Int?

    companion object {
        /** Bound of [outputFineTuneMs] either side of 0. */
        const val OUTPUT_FINE_TUNE_MAX_MS = 100

        /** Upper bound of a [AcousticRouteCalibration.manual] output delay. */
        const val MANUAL_OUTPUT_DELAY_MAX_MS = 1000
    }
}

/**
 * A route's measured output latency beyond what the output stream's
 * getTimestamp covers, applied by the Sendspin engine as the acoustic
 * correction. It is the Sendspin spec's output delay: the engine plays that
 * much earlier, and outside the built-in speaker it is reported to the server
 * as `static_delay_ms`. [method] tells the sources apart: [METHOD_ABSOLUTE] is
 * the phone's measurement, [METHOD_MANUAL] a value the listener set (the TV,
 * which has no microphone). The round-trip calibrations stored before
 * 2026-10-03 have no method and are dropped.
 */
@kotlinx.serialization.Serializable
data class AcousticRouteCalibration(
    val correctionUs: Long,
    val quality: String,
    val updatedAt: Long,
    val method: String? = null,
) {
    companion object {
        /** Microphone arrival time minus the output's getTimestamp presentation time. */
        const val METHOD_ABSOLUTE = "absolute"

        /** Set by the listener, in whole milliseconds. */
        const val METHOD_MANUAL = "manual"

        /** A listener-set output delay of [delayMs]. */
        fun manual(delayMs: Int): AcousticRouteCalibration = AcousticRouteCalibration(
            correctionUs = delayMs * 1000L,
            quality = "MANUAL",
            updatedAt = System.currentTimeMillis(),
            method = METHOD_MANUAL,
        )
    }
}
