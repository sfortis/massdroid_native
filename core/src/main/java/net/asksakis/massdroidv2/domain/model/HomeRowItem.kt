package net.asksakis.massdroidv2.domain.model

/** What a tap on a card of a home row with mixed or spoken content does. */
enum class HomeItemTap {
    PLAY,

    /** Opens the item's own page. */
    OPEN,

    /** Starts the Genre Radio of the genre, as the Genre Radio cards do. */
    GENRE_RADIO
}

/**
 * The tap for this item. A station, an audiobook, an episode and a track play, and the server
 * itself resumes an audiobook or an episode at its saved position. [opens] names the types the
 * screen has a page for; a type without one plays.
 */
fun BrowseItem.homeTap(opens: Set<MediaType>): HomeItemTap = when (val type = MediaType.fromApi(mediaType)) {
    MediaType.GENRE -> HomeItemTap.GENRE_RADIO
    else -> if (type in opens) HomeItemTap.OPEN else HomeItemTap.PLAY
}

/** The item's type in words, shown under its name because one row can hold several types. */
val BrowseItem.typeLabel: String
    get() = when (MediaType.fromApi(mediaType)) {
        MediaType.TRACK -> "Track"
        MediaType.ALBUM -> "Album"
        MediaType.ARTIST -> "Artist"
        MediaType.PLAYLIST -> "Playlist"
        MediaType.RADIO -> "Radio"
        MediaType.AUDIOBOOK -> "Audiobook"
        MediaType.PODCAST -> "Podcast"
        MediaType.PODCAST_EPISODE -> "Podcast episode"
        MediaType.GENRE -> "Genre"
        null -> ""
    }

/** The artist this item names, with the fields a home row sends. */
fun BrowseItem.toArtist() =
    Artist(itemId = itemId, provider = provider, name = name, uri = uri, imageUrl = imageUrl, favorite = favorite)

/** The album this item names, with the fields a home row sends. */
fun BrowseItem.toAlbum() =
    Album(itemId = itemId, provider = provider, name = name, uri = uri, imageUrl = imageUrl, favorite = favorite)

/** The playlist this item names, with the fields a home row sends. */
fun BrowseItem.toPlaylist() = Playlist(
    itemId = itemId,
    provider = provider,
    name = name,
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    isDynamic = isDynamic
)
