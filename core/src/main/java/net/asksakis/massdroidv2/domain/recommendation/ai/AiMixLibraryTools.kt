package net.asksakis.massdroidv2.domain.recommendation.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import net.asksakis.massdroidv2.data.ai.AiTool
import net.asksakis.massdroidv2.data.ai.AiToolCall
import net.asksakis.massdroidv2.data.ai.AiToolbox
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.SortOption
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.albumFirstArtistName
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import net.asksakis.massdroidv2.domain.recommendation.trackIdentityKey
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.random.Random

/** Opens an [AiMixLibrary] for one mix. */
class AiMixLibraryTools @Inject constructor(
    private val musicRepository: MusicRepository,
    private val playHistoryRepository: PlayHistoryRepository,
    private val catalog: AiArtistCatalog,
    private val json: Json,
) {
    /** [rules] holds no track of the mix and is used by no one else: only its permanent rules are asked. */
    internal fun open(rules: AiMixSelection, zone: ZoneId = ZoneId.systemDefault()) =
        AiMixLibrary(musicRepository, playHistoryRepository, catalog, json, rules, zone)
}

/**
 * What the model of a described mix may look up in the listener's own music: the play history of
 * this phone, the library and the playlists of the server, and the tracks an artist has there. It
 * only reads.
 *
 * Every listed track gets an id ("t12"). The model puts it into the mix by that id
 * ([track]), so the exact track plays and no search is needed. Tracks no mix may hold (blocked
 * artist, disliked, skipped) are not listed. The model gets names (of
 * playlists and genres too), album years, likes, play counts and play times, and no uri or address.
 */
internal class AiMixLibrary(
    private val musicRepository: MusicRepository,
    private val playHistoryRepository: PlayHistoryRepository,
    private val catalog: AiArtistCatalog,
    private val json: Json,
    private val rules: AiMixSelection,
    private val zone: ZoneId,
    private val random: Random = Random.Default,
) : AiToolbox {
    private val lock = Any()
    private val byId = HashMap<String, Track>()
    private val idByUri = HashMap<String, String>()

    /** Whether the model looked something up. */
    @Volatile var used = false
        private set

    /** The listed track with this id, or null. */
    fun track(id: String): Track? = synchronized(lock) { byId[id.trim().lowercase()] }

    override val tools: List<AiTool> = listOf(
        AiTool(
            HISTORY,
            "Tracks the listener played in a period, each once, with the number of plays and the last play. Times are the listener's local time.",
            schema("from") {
                text("from", "Start, as 2026-01-31 or 2026-01-31T18:00.")
                text("to", "End, in the same form; a date alone includes that day. Leave out for now.")
                choice("order", PLAYED_ORDERS)
                genre()
                limit(MAX_TRACKS)
            },
        ),
        AiTool(
            TRACKS,
            "Tracks of the listener's library. For recently liked tracks set liked and use recently_added.",
            schema("order") {
                flag("liked", "True for liked tracks only.")
                choice("order", LIBRARY_ORDERS.keys)
                text("search", "Only tracks whose title or artist matches this text.")
                genre()
                years()
                limit(MAX_TRACKS)
            },
        ),
        AiTool(
            ALBUMS,
            "Albums of the listener's library, each with its first tracks.",
            schema("order") {
                flag("liked", "True for liked albums only.")
                choice("order", LIBRARY_ORDERS.keys)
                text("search", "Only albums whose title or artist matches this text.")
                genre()
                years()
                limit(MAX_ALBUMS)
            },
        ),
        AiTool(
            PLAYLIST,
            "Tracks of one of the listener's playlists, a random draw when it is longer than the limit. When no playlist has this name, the names there are.",
            schema("playlist") {
                text("playlist", "The playlist's name.")
                genre()
                limit(MAX_TRACKS)
            },
        ),
        AiTool(
            ARTIST,
            "The best-known tracks of one artist on the listener's music service, whether in the library or not.",
            schema("artist") { text("artist", "The artist's name.") },
        ),
    )

    @Suppress("TooGenericExceptionCaught")
    override suspend fun run(call: AiToolCall): String {
        used = true
        val startedNs = System.nanoTime()
        val answer = try {
            withTimeoutOrNull(if (call.name == PLAYLIST) PLAYLIST_TIMEOUT_MS else CALL_TIMEOUT_MS) { serve(call.name, toolArguments(json, call.arguments)) } ?: "No answer in time."
        } catch (e: CancellationException) {
            throw e
        } catch (e: BadArgument) {
            "Error: ${e.message}"
        } catch (e: Exception) {
            Log.w(TAG, "${call.name} failed: ${e.javaClass.simpleName}")
            "The lookup failed."
        }
        // Debug builds only. The arguments repeat what the request says, which is logged as well; the tracks are not logged.
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
        Log.d(TAG, "tool ${promptName(call.name)} ${promptName(call.arguments)}: ${answer.lines().count { TRACK_LINE.containsMatchIn(it) }} tracks in $ms ms")
        return answer
    }

    private suspend fun serve(name: String, args: JsonObject): String = when (name) {
        HISTORY -> history(args)
        TRACKS -> libraryTracks(args)
        ALBUMS -> libraryAlbums(args)
        PLAYLIST -> playlistTracks(args)
        ARTIST -> artistTracks(args)
        else -> throw BadArgument("there is no tool with this name")
    }

    private suspend fun history(args: JsonObject): String {
        val from = instant(args.textArgument("from") ?: throw BadArgument("from is missing"), end = false)
        val to = args.textArgument("to")?.let { instant(it, end = true) } ?: Long.MAX_VALUE
        if (to <= from) throw BadArgument("to is before from")
        val limit = args.limitArgument(DEFAULT_TRACKS, MAX_TRACKS)
        val genre = genreFilter(args)
        // The same recording can be stored under several uris, so more rows are read than listed.
        val rows = if (genre == null) limit * 2 else SCAN_PAGE
        val played = playHistoryRepository.getPlayedTracks(from, to, mostPlayed = args.textArgument("order") == MOST_PLAYED, limit = rows)
            .let { all -> genre?.keep(all) { trackFirstArtistName(it.track) } ?: all }
            .filterNot { rules.neverTakes(it.track) }
            .distinctBy { recordingKey(it.track) }
            .take(limit)
        return listing("played tracks", played, genre) { row ->
            val times = if (row.plays == 1) "1 play" else "${row.plays} plays"
            "${line(row.track)} | $times, last ${PLAY_TIME.format(Instant.ofEpochMilli(row.lastPlayedAt).atZone(zone))}"
        }
    }

    private suspend fun libraryTracks(args: JsonObject): String {
        val genre = genreFilter(args)
        val tracks = inOrder(args.limitArgument(DEFAULT_TRACKS, MAX_TRACKS), genre, ::trackFirstArtistName, args.yearsArgument(), { it.year }) { limit, offset ->
            musicRepository.getTracks(
                search = args.textArgument("search"),
                limit = limit,
                offset = offset,
                orderBy = libraryOrder(args),
                favoriteOnly = args.flagArgument("liked"),
            )
        }
        return listing("library tracks", tracks.usable(), genre) { line(it) }
    }

    private suspend fun libraryAlbums(args: JsonObject): String {
        val genre = genreFilter(args)
        val albums = inOrder(args.limitArgument(DEFAULT_ALBUMS, MAX_ALBUMS), genre, ::albumFirstArtistName, args.yearsArgument(), { it.year }) { limit, offset ->
            musicRepository.getAlbums(
                search = args.textArgument("search"),
                limit = limit,
                offset = offset,
                orderBy = libraryOrder(args),
                favoriteOnly = args.flagArgument("liked"),
            )
        }
        val gate = Semaphore(PARALLEL_ALBUMS)
        val listed = coroutineScope {
            albums.map { album -> async { album to gate.withPermit { albumTracks(album) } } }.awaitAll()
        }.filter { (_, tracks) -> tracks.isNotEmpty() }
        return listing("library albums", listed, genre) { (album, tracks) ->
            val year = album.year?.let { " ($it)" }.orEmpty()
            val liked = if (album.favorite) " | liked" else ""
            "Album: ${promptName(album.artistNames)} - ${promptName(album.name)}$year$liked\n" +
                tracks.joinToString("\n") { line(it, withAlbum = false) }
        }
    }

    /**
     * The first [limit] items [page] gives, or the first [limit] of the [genre] and the [years].
     * The server cannot filter by them, so the library is then read in its order until there are
     * enough. An item with no known year is left out when years are asked for.
     */
    private suspend fun <T> inOrder(
        limit: Int,
        genre: AiMixGenreFilter?,
        artistOf: (T) -> String,
        years: IntRange?,
        yearOf: (T) -> Int?,
        page: suspend (limit: Int, offset: Int) -> List<T>,
    ): List<T> {
        if (genre == null && years == null) return page(limit, 0)
        // A set: the random order is drawn again for every page, so an item can come twice.
        val kept = LinkedHashSet<T>()
        for (index in 0 until SCAN_PAGES) {
            val rows = page(SCAN_PAGE, index * SCAN_PAGE)
            val fromYears = if (years == null) rows else rows.filter { row -> yearOf(row)?.let { it in years } == true }
            kept += genre?.keep(fromYears, artistOf) ?: fromYears
            if (rows.size < SCAN_PAGE || kept.size >= limit) break
        }
        return kept.take(limit)
    }

    /** The first tracks of [album], or none when its call fails: one album must not end the lookup. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun albumTracks(album: Album): List<Track> =
        try {
            musicRepository.getAlbumTracks(album.itemId, album.provider).usable().take(TRACKS_PER_ALBUM)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "album tracks failed: ${e.javaClass.simpleName}")
            emptyList()
        }

    private suspend fun playlistTracks(args: JsonObject): String {
        val name = args.textArgument("playlist") ?: throw BadArgument("playlist is missing")
        val limit = args.limitArgument(DEFAULT_TRACKS, MAX_TRACKS)
        val playlists = musicRepository.getPlaylists(limit = MAX_PLAYLISTS)
        val key = playlistKey(name)
        val similar = playlists.filter { key.isNotEmpty() && key in playlistKey(it.name) }
        val playlist = similar.firstOrNull { playlistKey(it.name) == key } ?: similar.singleOrNull()
            ?: return listing("playlists, and none with exactly this name", similar.ifEmpty { playlists }.take(MAX_PLAYLIST_NAMES)) { promptName(it.name) }
        val genre = genreFilter(args)
        val all = musicRepository.getPlaylistTracks(playlist.itemId, playlist.provider).usable().distinctBy { it.uri }
        val fitting = genre?.keep(all, ::trackFirstArtistName) ?: all
        val drawn = if (fitting.size > limit) fitting.shuffled(random).take(limit) else fitting
        val what = if (drawn.size < fitting.size) "of ${fitting.size} tracks, drawn at random from" else "tracks of"
        return listing("$what the playlist ${promptName(playlist.name)}", drawn, genre) { line(it) }
    }

    private suspend fun artistTracks(args: JsonObject): String {
        val artist = args.textArgument("artist") ?: throw BadArgument("artist is missing")
        val found = catalog.list(listOf(RepairWant(artist, missedTitle = null)), ARTIST_TRACKS, rules, CALL_TIMEOUT_MS)
        return listing("tracks of this artist", found.flatMap { it.tracks }) { line(it) }
    }

    private fun List<Track>.usable(): List<Track> = filter { it.available && it.uri.isNotEmpty() && !rules.neverTakes(it) }

    private fun genreFilter(args: JsonObject): AiMixGenreFilter? = args.textArgument("genre")?.let { AiMixGenreFilter(it, playHistoryRepository) }

    private fun <T> listing(what: String, rows: List<T>, genre: AiMixGenreFilter? = null, format: (T) -> String): String =
        if (rows.isEmpty()) "No $what found.${genre?.namesInUse().orEmpty()}" else rows.joinToString("\n", prefix = "${rows.size} $what:\n", transform = format)

    private fun line(track: Track, withAlbum: Boolean = true): String = buildString {
        append(idOf(track)).append(" | ").append(promptName(trackFirstArtistName(track))).append(" - ").append(promptName(track.name))
        val album = promptName(track.albumName).takeIf { withAlbum && it.isNotEmpty() }
        val about = listOfNotNull(album, track.year?.let { "($it)" }).joinToString(" ")
        if (about.isNotEmpty()) append(" | ").append(about)
        if (track.favorite) append(" | liked")
    }

    private fun idOf(track: Track): String = synchronized(lock) {
        idByUri.getOrPut(track.uri) { "t${byId.size + 1}".also { byId[it] = track } }
    }

    private fun libraryOrder(args: JsonObject): String =
        (LIBRARY_ORDERS[args.textArgument("order")] ?: SortOption.RECENTLY_ADDED).orderBy(descending = true)

    /** A local date or date and time. As an [end], a date alone means the end of that day. */
    private fun instant(text: String, end: Boolean): Long {
        val local = try {
            if ('T' in text) LocalDateTime.parse(text) else LocalDate.parse(text).plusDays(if (end) 1 else 0).atStartOfDay()
        } catch (_: DateTimeParseException) {
            throw BadArgument("write a date as 2026-01-31 or 2026-01-31T18:00")
        }
        return local.atZone(zone).toInstant().toEpochMilli()
    }

    internal companion object {
        private const val TAG = "AiMixTools"
        const val HISTORY = "listening_history"
        const val TRACKS = "library_tracks"
        const val ALBUMS = "library_albums"
        const val PLAYLIST = "playlist_tracks"
        const val ARTIST = "artist_tracks"

        private const val MOST_PLAYED = "most_played"
        private val PLAYED_ORDERS = listOf("recent", MOST_PLAYED)
        private val LIBRARY_ORDERS = linkedMapOf(
            "recently_added" to SortOption.RECENTLY_ADDED,
            "recently_played" to SortOption.LAST_PLAYED,
            MOST_PLAYED to SortOption.MOST_PLAYED,
            "random" to SortOption.RANDOM,
        )

        /** The most a lookup lists. About 25 tokens a track, and the whole list is sent with every later round. */
        private const val MAX_TRACKS = 80
        private const val DEFAULT_TRACKS = 40
        private const val MAX_ALBUMS = 15
        private const val DEFAULT_ALBUMS = 8
        private const val TRACKS_PER_ALBUM = 8
        private const val ARTIST_TRACKS = 30
        private const val PARALLEL_ALBUMS = 4

        /** With a genre or years the library is read in pages of this size, and at most this many of them. */
        private const val SCAN_PAGE = 500
        private const val SCAN_PAGES = 4

        private const val MAX_PLAYLISTS = 500

        /** Names listed when the playlist was not found. */
        private const val MAX_PLAYLIST_NAMES = 150

        /** One lookup. Measured on 2026-12-29: 60 library tracks in 80 to 100 ms, an album's tracks in 33 ms. */
        private const val CALL_TIMEOUT_MS = 8_000L

        /** The server reads a playlist from the music provider. Measured: 0.9 s for 490 tracks, 2.8 s for a dynamic one of 500. */
        private const val PLAYLIST_TIMEOUT_MS = 15_000L
        private val PLAY_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        private val TRACK_LINE = Regex("""^t\d+ \|""")
    }
}

private fun recordingKey(track: Track): String =
    trackIdentityKey(trackFirstArtistName(track), track.name).ifBlank { track.uri }

/** Letters and digits only, so case, accents, spaces and punctuation of a playlist's name do not matter. */
private fun playlistKey(name: String): String = comparable(name).lowercase().filter { it.isLetterOrDigit() }
