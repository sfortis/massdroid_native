package net.asksakis.massdroidv2.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class Track(
    val itemId: String,
    val provider: String,
    val name: String,
    val uri: String,
    val duration: Double? = null,
    val artistNames: String = "",
    val albumName: String = "",
    val imageUrl: String? = null,
    val favorite: Boolean = false,
    val position: Int? = null,
    /**
     * The number the track carries on its disc, which is what a listener reads on the sleeve.
     *
     * Not the same as [position], which counts through the whole album: on a release of two
     * discs the first track of the second one is position 13 and track number 1. Null when the
     * server does not know it, and then [position] is the only thing left to show.
     */
    val trackNumber: Int? = null,
    /** Which disc the track is on, 1 unless the release has several. */
    val discNumber: Int? = null,
    val artistItemId: String? = null,
    val artistProvider: String? = null,
    val albumItemId: String? = null,
    val albumProvider: String? = null,
    val artistUri: String? = null,
    val artistUris: List<String> = emptyList(),
    val albumUri: String? = null,
    val genres: List<String> = emptyList(),
    val year: Int? = null,
    val providerDomains: List<String> = emptyList(),
    val lyrics: String? = null,
    val lrcLyrics: String? = null,
    val dateAdded: String? = null,
    val mediaType: MediaType = MediaType.TRACK,
    val chapters: List<Chapter> = emptyList(),
    val authors: List<String> = emptyList(),
    val narrators: List<String> = emptyList(),
    /**
     * What Music Assistant sorts this track by, already resolved: the server's own
     * `sort_name` where it has one and the plain name otherwise. The server drops a leading
     * article and strips diacritics when it builds one, so this is "mole, the" for "The
     * Mole". Sorting a listing by these values rather than by [name] is what keeps the
     * queue in the same order as the screen. See [sortedForListing].
     */
    val sortName: String = "",
    /**
     * The sort name of the FIRST artist alone, which is the one the server sorts by. Sorting
     * by [artistNames] instead put a track under a different artist than the server did
     * whenever a track credits more than one.
     */
    val primaryArtistSortName: String = "",
    /**
     * The displayed name of the FIRST artist alone, which Music Assistant 2.10.7 and later
     * sort by. [artistNames] joins every artist and cannot stand in for it.
     */
    val primaryArtistName: String = "",
    /** The album's sort name, resolved the same way as [sortName]. */
    val albumSortName: String = "",
    /**
     * Whether any provider can actually serve this track.
     *
     * Music Assistant still lists an unplayable track, but leaves it out of a queue it builds
     * from a container. Anything that picks a track ON the server's behalf, such as the start
     * item of a playlist, has to agree with it or the server finds nothing.
     */
    val available: Boolean = true,
    /**
     * The provider's note on which recording this is, kept apart from [name] by some providers
     * ("Mixed", "2011 Remaster", "Live"). Null when there is none.
     */
    val version: String? = null,
)

/**
 * A single audiobook (or podcast) chapter marker. The whole audiobook is one playable
 * item; chapters are seek targets within it (seek to [start] seconds). Mirrors MA's
 * `MediaItemChapter` (`metadata.chapters`).
 */
@Serializable
data class Chapter(
    val position: Int,
    val name: String,
    val start: Double,
    val end: Double? = null
)

private val CHAPTER_SLUG_REGEX = Regex("""^[\w-]+_(?:ch|chapter)_?\d+$""", RegexOption.IGNORE_CASE)

/**
 * A human chapter title, falling back to "Chapter N" when the provider name is a
 * slug (e.g. `wonderland_ch_01`) or blank, mirroring the MA web UI presentation.
 * Shared by the in-app queue and the Android Auto chapter timeline.
 */
fun Chapter.displayName(index: Int): String {
    val raw = name.trim()
    val isSlug = raw.isEmpty() ||
        CHAPTER_SLUG_REGEX.matches(raw) ||
        (!raw.contains(' ') && raw.contains('_'))
    return if (isSlug) "Chapter ${index + 1}" else raw
}

@Serializable
data class Album(
    val itemId: String,
    val provider: String,
    val name: String,
    val uri: String,
    val artistNames: String = "",
    val imageUrl: String? = null,
    val favorite: Boolean = false,
    val version: String? = null,
    val year: Int? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val label: String? = null,
    val artists: List<Artist> = emptyList(),
    val albumType: String? = null,
    val providerDomains: List<String> = emptyList(),
    /**
     * Every other uri Music Assistant knows this album by, one per provider mapping, as for
     * [Artist.providerUris]. A library album added from Deezer is `library://album/159` here
     * and `deezer--GWnPbDSt://album/12972646` in that artist's Deezer discography.
     */
    val providerUris: List<String> = emptyList()
)

@Serializable
data class Artist(
    val itemId: String,
    val provider: String,
    val name: String,
    val uri: String,
    val imageUrl: String? = null,
    val favorite: Boolean = false,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val providerDomains: List<String> = emptyList(),
    /**
     * MusicBrainz artist id, when Music Assistant knows one. It is the only way
     * to identify an artist unambiguously: names are not unique and the same
     * name covers unrelated acts in unrelated genres (MusicBrainz has a
     * Scottish singer-songwriter and a Norwegian pop singer both called Annie,
     * a US grunge band and a 60s UK band both called Nirvana).
     */
    val mbid: String? = null,
    /**
     * Every OTHER uri Music Assistant knows this artist by.
     *
     * One artist is one person but several uris: the library row and one per
     * provider that carries them. Which one arrives depends on where you are
     * looking - the library screen hands out `library://artist/202` while the
     * same artist reaches the queue as `deezer--GWnPbDSt://artist/6807853` -
     * so anything that has to recognise "this artist" later, rather than just
     * display them now, needs all of them.
     */
    val providerUris: List<String> = emptyList()
)

@Serializable
data class Playlist(
    val itemId: String,
    val provider: String,
    val name: String,
    val uri: String,
    val imageUrl: String? = null,
    val favorite: Boolean = false,
    val isEditable: Boolean = true,
    /**
     * Whether the server rebuilds this playlist every time it is played, which is
     * what the Smart Playlist and Endless Mix providers do.
     *
     * It decides how the playlist may be played: handing the server a list of
     * tracks is a snapshot and skips the rebuild, so a dynamic playlist has to be
     * played by its own URI. See `PlaylistDetailViewModel.playAll`.
     */
    val isDynamic: Boolean = false,
    /**
     * The media types the server will accept into this playlist, empty when it does not say.
     *
     * Read rather than assumed, because a playlist that takes only audiobooks or only podcast
     * episodes is editable and not dynamic, so it passes every other test we could apply.
     */
    val supportedMediaTypes: List<String> = emptyList(),
    /**
     * Who the playlist belongs to: the listener's own account name, or the name of
     * whatever generated it. Shown in the library only when it is NOT the listener, where
     * it answers where a playlist they did not make came from.
     */
    val owner: String = "",
    val providerDomains: List<String> = emptyList()
)

/**
 * Whether a listener may add tracks to this playlist or take them out by hand.
 *
 * Two separate things make a playlist refuse a hand-written track. A playlist the server
 * itself owns, such as "Recently added tracks", reports `isEditable = false`. A smart
 * playlist reports `isEditable = true`, because what is editable there is the rule that
 * fills it, not its contents; those are the ones that carry `isDynamic`. Offering either
 * in the add-to-playlist dialog produces a server error on tap, so both are excluded.
 */
val Playlist.acceptsManualTracks: Boolean
    get() = isEditable && !isDynamic &&
        // The server names what it takes; only when it says nothing do the two flags decide.
        (supportedMediaTypes.isEmpty() || TRACK_MEDIA_TYPE in supportedMediaTypes)

private const val TRACK_MEDIA_TYPE = "track"

@Serializable
data class Radio(
    val itemId: String,
    val provider: String,
    val name: String,
    val uri: String,
    val imageUrl: String? = null,
    val favorite: Boolean = false,
    val inLibrary: Boolean = true,
    val providerDomains: List<String> = emptyList()
)

@Serializable
data class BrowseItem(
    val itemId: String,
    val provider: String,
    val name: String,
    val uri: String,
    val path: String? = null,
    val imageUrl: String? = null,
    val isFolder: Boolean = false,
    val mediaType: String = "",
    val isPlayable: Boolean = false,
    val favorite: Boolean = false,
    /** Playlists only, see [Playlist.isDynamic]. */
    val isDynamic: Boolean = false
)

@Serializable
enum class MediaType(val apiValue: String) {
    TRACK("track"),
    ALBUM("album"),
    ARTIST("artist"),
    PLAYLIST("playlist"),
    RADIO("radio"),
    AUDIOBOOK("audiobook"),
    PODCAST("podcast"),
    PODCAST_EPISODE("podcast_episode"),

    /** A server genre (MA 2.10+). Playing one makes the server pick tracks from its albums and artists. */
    GENRE("genre");

    companion object {
        fun fromApi(value: String): MediaType? = entries.find { it.apiValue == value }
    }
}

/** One of the server's own genres (MA 2.10+): its numeric id and its name. */
data class ServerGenre(val id: Int, val name: String)

/**
 * A server genre as a search result (MA 2.10+), with what the result shows: its image and its
 * written description. Genres exist only in the library, so the uri is always `library://genre/N`.
 */
data class Genre(
    val itemId: String,
    val name: String,
    val uri: String,
    val imageUrl: String? = null,
    val description: String? = null
)
