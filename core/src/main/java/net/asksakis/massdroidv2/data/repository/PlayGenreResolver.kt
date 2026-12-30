package net.asksakis.massdroidv2.data.repository

import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import net.asksakis.massdroidv2.data.musicbrainz.MusicBrainzGenreResolver
import net.asksakis.massdroidv2.data.websocket.ItemRefLazyArgs
import net.asksakis.massdroidv2.data.websocket.MaCommands
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.data.websocket.sendCommand
import net.asksakis.massdroidv2.data.websocket.ServerMediaItem
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.MediaUri
import net.asksakis.massdroidv2.domain.recommendation.genreKey
import net.asksakis.massdroidv2.domain.recommendation.normalizeGenre

private const val TAG = "PlayerRepo"
private const val HISTORY_GENRE_LOOKUP_TIMEOUT_MS = 1_200L
private const val HISTORY_ARTIST_LOOKUP_LIMIT = 3

/**
 * The genres of a track that plays, for the play history: MusicBrainz first, then what Music
 * Assistant and its providers say. The answers for an artist are kept while the app is connected.
 */
internal class PlayGenreResolver(
    private val wsClient: MaWebSocketClient,
    private val json: Json,
    private val musicBrainzGenreResolver: MusicBrainzGenreResolver,
) {
    private data class MaItemRef(
        val itemId: String,
        val provider: String
    )

    private val cache = ConcurrentHashMap<String, List<String>>()

    /** The genres already known for an artist, or null when [ofArtist] has not asked yet. */
    fun cached(artistUri: String): List<String>? = cache[artistUri]

    fun clear() = cache.clear()

    /** The genres of a track's PRIMARY artist (see [withGenres]), kept for the next track of that artist. */
    suspend fun ofArtist(artist: ServerMediaItem, trackName: String): List<String> {
        // MusicBrainz first, then the MA server (see [withGenres]).
        val tags = musicBrainzGenres(artist.name, trackName)
        val genres = if (tags.isNotEmpty()) {
            Log.d(TAG, "MusicBrainz genres for ${artist.name}: $tags")
            tags
        } else {
            serverGenres(artist)
        }
        cache[artist.uri] = genres
        return genres
    }

    private suspend fun serverGenres(artist: ServerMediaItem): List<String> =
        try {
            val result = wsClient.sendCommand(
                MaCommands.Music.ARTISTS_GET,
                ItemRefLazyArgs(
                    itemId = artist.itemId,
                    provider = artist.provider,
                    lazy = true
                )
            )
            val genres = normalizeGenres(
                result?.let {
                    json.decodeFromJsonElement<ServerMediaItem>(it)
                }?.metadata?.genres
            )
            Log.d(TAG, "MA genres for ${artist.name}: $genres")
            genres
        } catch (e: Exception) {
            Log.w(TAG, "MA genre fetch failed for ${artist.name}: ${e.message}")
            emptyList()
        }

    /**
     * MusicBrainz genres for an artist name, resolving live when they are not
     * cached yet. Safe to call live ONLY from the background scope: the resolver
     * is rate-limited to one request per second. [trackName] is a recording of
     * this artist, which tells it apart from a namesake: "Aes Dana" alone found a
     * black metal band, while the ambient project's own recording finds it.
     */
    private suspend fun musicBrainzGenres(name: String, trackName: String?): List<String> =
        try {
            musicBrainzGenreResolver.resolve(name, trackHint = trackName)
        } catch (e: Exception) {
            Log.w(TAG, "MusicBrainz lookup failed for '$name': ${e.message}")
            emptyList()
        }

    /** [track] with the genres its play is recorded with. */
    suspend fun withGenres(
        track: Track,
        artists: List<Pair<String, String>>
    ): Track {
        // MusicBrainz first: a curated taxonomy tied to an artist ENTITY, where
        // Last.fm gave free-text crowd tags matched on a name. This runs on a
        // background scope (see the caller), so MusicBrainz's 1 req/s ceiling
        // costs nothing - a track lasts minutes, this needs a second.
        //
        // The PRIMARY artist's genres only, here and in every fallback below. The play
        // is recorded with these genres on the track and on its primary artist, so a
        // guest's genres became the primary artist's own: Gunship collected Dave
        // Lombardo's death metal from one song. Credited artists get their own genres
        // from the enricher.
        val primary = artists.firstOrNull()
        primary?.let { (_, name) ->
            val tags = musicBrainzGenres(name, track.name)
            if (tags.isNotEmpty()) {
                Log.d(TAG, "History genres from MusicBrainz '$name': $tags")
                return track.copy(genres = tags)
            }
        }

        // Fall back to MA provider genres + artist cache
        val mergedGenres = LinkedHashSet<String>()
        mergedGenres.addAll(normalizeGenres(track.genres))
        primary?.let { (artistUri, _) ->
            cache[artistUri]?.let { mergedGenres.addAll(normalizeGenres(it)) }
        }
        if (mergedGenres.isNotEmpty()) {
            return track.copy(genres = mergedGenres.toList())
        }

        // Fall back to MA metadata chain
        val trackMeta = fetchMediaItem(
            command = MaCommands.Music.TRACKS_GET,
            ref = trackRef(track)
        )
        mergedGenres.addAll(normalizeGenres(trackMeta?.metadata?.genres))
        if (mergedGenres.isNotEmpty()) {
            Log.d(TAG, "History genres from track metadata for ${track.uri}: $mergedGenres")
            return track.copy(genres = mergedGenres.toList())
        }

        val albumMeta = fetchMediaItem(
            command = MaCommands.Music.ALBUMS_GET,
            ref = albumRef(track, trackMeta)
        )
        mergedGenres.addAll(normalizeGenres(albumMeta?.metadata?.genres))
        if (mergedGenres.isNotEmpty()) {
            Log.d(TAG, "History genres from album metadata for ${track.uri}: $mergedGenres")
            return track.copy(genres = mergedGenres.toList())
        }

        val artistRefs = primaryArtistRefs(track, trackMeta, primary)
        artistRefs.forEach { ref ->
            val artistMeta = fetchMediaItem(
                command = MaCommands.Music.ARTISTS_GET,
                ref = ref
            )
            val artistGenres = normalizeGenres(artistMeta?.metadata?.genres)
            if (artistGenres.isNotEmpty()) {
                mergedGenres.addAll(artistGenres)
            }
        }
        if (mergedGenres.isNotEmpty()) {
            Log.d(TAG, "History genres from MA artist metadata for ${track.uri}: $mergedGenres")
        } else {
            Log.d(TAG, "No genres found (MA + MusicBrainz) for ${track.uri}")
        }
        return track.copy(genres = mergedGenres.toList())
    }

    private suspend fun fetchMediaItem(command: String, ref: MaItemRef?): ServerMediaItem? {
        if (ref == null) return null
        return try {
            val result = wsClient.sendCommand(
                command = command,
                args = ItemRefLazyArgs(
                    itemId = ref.itemId,
                    provider = ref.provider,
                    lazy = true
                ),
                timeoutMs = HISTORY_GENRE_LOOKUP_TIMEOUT_MS
            )
            result?.let { json.decodeFromJsonElement<ServerMediaItem>(it) }
        } catch (e: Exception) {
            Log.d(TAG, "History genre lookup failed for $command ${ref.provider}/${ref.itemId}: ${e.message}")
            null
        }
    }

    private fun trackRef(track: Track): MaItemRef? {
        if (!track.itemId.isBlank() && !track.provider.isBlank()) {
            return MaItemRef(itemId = track.itemId, provider = track.provider)
        }
        return parseMaItemRef(track.uri)
    }

    private fun albumRef(track: Track, trackMeta: ServerMediaItem?): MaItemRef? {
        val fromTrackMeta = trackMeta?.album?.let { album ->
            if (album.itemId.isNotBlank() && album.provider.isNotBlank()) {
                MaItemRef(itemId = album.itemId, provider = album.provider)
            } else null
        }
        if (fromTrackMeta != null) return fromTrackMeta

        if (!track.albumItemId.isNullOrBlank() && !track.albumProvider.isNullOrBlank()) {
            return MaItemRef(itemId = track.albumItemId, provider = track.albumProvider)
        }
        return parseMaItemRef(track.albumUri)
    }

    /** The primary artist's refs as each source names it (several providers can know it). */
    private fun primaryArtistRefs(
        track: Track,
        trackMeta: ServerMediaItem?,
        primary: Pair<String, String>?
    ): List<MaItemRef> {
        val refs = linkedSetOf<MaItemRef>()

        trackMeta?.artists?.firstOrNull()
            ?.let { artist ->
                if (artist.itemId.isNotBlank() && artist.provider.isNotBlank()) {
                    MaItemRef(itemId = artist.itemId, provider = artist.provider)
                } else parseMaItemRef(artist.uri)
            }
            ?.let { refs.add(it) }

        primary?.let { (uri, _) -> parseMaItemRef(uri) }?.let { refs.add(it) }

        if (!track.artistItemId.isNullOrBlank() && !track.artistProvider.isNullOrBlank()) {
            refs.add(MaItemRef(itemId = track.artistItemId, provider = track.artistProvider))
        } else {
            parseMaItemRef(track.artistUri)?.let { refs.add(it) }
        }

        return refs.take(HISTORY_ARTIST_LOOKUP_LIMIT)
    }

    private fun parseMaItemRef(uri: String?): MaItemRef? =
        MediaUri.parse(uri)?.let { MaItemRef(itemId = it.itemId, provider = it.provider) }
}

/**
 * Normalized names, one per genre. Duplicates are judged by [genreKey], the
 * rule Music Assistant uses, so a provider reporting both "synth-pop" and
 * "synthpop" yields one genre; the first spelling is kept.
 */
internal fun normalizeGenres(genres: List<String>?): List<String> {
    if (genres.isNullOrEmpty()) return emptyList()
    val seen = linkedSetOf<String>()
    val result = mutableListOf<String>()
    genres.forEach { raw ->
        val value = normalizeGenre(raw)
        if (value.isEmpty()) return@forEach
        if (seen.add(genreKey(value))) {
            result.add(value)
        }
    }
    return result
}
