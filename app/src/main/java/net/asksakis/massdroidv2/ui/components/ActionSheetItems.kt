package net.asksakis.massdroidv2.ui.components

import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.model.BrowseItem
import net.asksakis.massdroidv2.domain.model.Genre
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Playlist
import net.asksakis.massdroidv2.domain.model.Podcast
import net.asksakis.massdroidv2.domain.model.Radio
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName

/*
 * What the long-press sheet shows for each kind of item. Every screen builds its sheet here, so
 * the same item offers the same actions wherever it is opened.
 */

/** Only an item of the library has a `library://` address; the others come from a provider. */
private val String.isLibraryUri: Boolean get() = startsWith("library://")

fun Artist.toActionSheetItem() = ActionSheetItem(
    title = name,
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.ARTIST,
    itemId = itemId,
    inLibrary = uri.isLibraryUri,
    primaryArtistUri = uri,
    primaryArtistName = name
)

/** [pageArtist] is the artist of the page that lists the album, for a listing that names none. */
fun Album.toActionSheetItem(pageArtist: Artist? = null): ActionSheetItem {
    val primaryArtist = artists.firstOrNull() ?: pageArtist
    return ActionSheetItem(
        title = name,
        subtitle = artistNames,
        uri = uri,
        imageUrl = imageUrl,
        favorite = favorite,
        mediaType = MediaType.ALBUM,
        itemId = itemId,
        inLibrary = uri.isLibraryUri,
        primaryArtistUri = primaryArtist?.uri,
        primaryArtistName = primaryArtist?.name
    )
}

/**
 * [pageArtist] is the artist of the album or artist page that lists the track, for a listing
 * that names none. [position] is the track's place in the playlist it was opened from.
 */
fun Track.toActionSheetItem(pageArtist: Artist? = null, position: Int? = null) = ActionSheetItem(
    title = name,
    subtitle = artistNames,
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.TRACK,
    itemId = itemId,
    position = position,
    inLibrary = uri.isLibraryUri,
    primaryArtistUri = artistUri ?: pageArtist?.uri,
    primaryArtistName = trackFirstArtistName(this).ifBlank { pageArtist?.name.orEmpty() }
)

fun Track.toAudiobookSheetItem() = ActionSheetItem(
    title = name,
    subtitle = authors.joinToString(", "),
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.AUDIOBOOK,
    itemId = itemId,
    inLibrary = uri.isLibraryUri
)

fun Playlist.toActionSheetItem() = ActionSheetItem(
    title = name,
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.PLAYLIST,
    itemId = itemId
)

fun Radio.toActionSheetItem() = ActionSheetItem(
    title = name,
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.RADIO,
    itemId = itemId,
    inLibrary = inLibrary
)

fun Podcast.toActionSheetItem() = ActionSheetItem(
    title = name,
    subtitle = publisher.orEmpty(),
    uri = uri,
    imageUrl = imageUrl,
    favorite = favorite,
    mediaType = MediaType.PODCAST,
    itemId = itemId,
    inLibrary = uri.isLibraryUri
)

fun Genre.toActionSheetItem() = ActionSheetItem(
    title = name,
    subtitle = subtitle,
    uri = uri,
    imageUrl = imageUrl,
    favorite = false,
    mediaType = MediaType.GENRE,
    itemId = itemId
)

/**
 * The server's description of a genre, which it writes in lower case ("umbrella category of
 * music genres of metal branch, ..."), with its first letter raised to read as a subtitle.
 */
val Genre.subtitle: String
    get() = description.orEmpty().replaceFirstChar { it.uppercase() }

/** Null for a folder and for a type the app does not know. */
fun BrowseItem.toActionSheetItem(): ActionSheetItem? = MediaType.fromApi(mediaType)?.let { type ->
    ActionSheetItem(
        title = name,
        uri = uri,
        imageUrl = imageUrl,
        favorite = false,
        mediaType = type,
        itemId = itemId
    )
}
