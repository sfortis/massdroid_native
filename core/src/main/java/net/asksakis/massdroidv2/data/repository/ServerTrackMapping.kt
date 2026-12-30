package net.asksakis.massdroidv2.data.repository

import net.asksakis.massdroidv2.data.websocket.ServerMediaItem
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.MediaIdentity

/** Music Assistant sends 0 for a year it does not know. */
internal fun validYear(year: Int?): Int? = year?.takeIf { it > 0 }

/** The providers that can serve this item now, by domain. */
internal fun ServerMediaItem.extractProviderDomains(): List<String> =
    providerMappings.filter { it.available }.map { it.providerDomain }.distinct()

/**
 * The one mapping of a server item to a [Track], for the library, the queue and the play history.
 *
 * Separate mappings used to exist for each, and the queue's one left out the first artist's own
 * name, so its tracks fell back to cutting the joined names at the first comma. [imageUrl] is the
 * caller's, because the places resolve a missing cover differently.
 */
internal fun ServerMediaItem.toDomainTrack(imageUrl: String?): Track {
    val firstArtist = artists?.firstOrNull()
    return Track(
        itemId = itemId,
        provider = provider,
        name = name,
        uri = uri,
        duration = duration,
        artistNames = artists?.joinToString(", ") { it.name } ?: "",
        albumName = album?.name ?: "",
        imageUrl = imageUrl,
        favorite = favorite,
        position = position,
        trackNumber = trackNumber,
        discNumber = discNumber,
        artistItemId = firstArtist?.itemId,
        artistProvider = firstArtist?.provider,
        albumItemId = album?.itemId,
        albumProvider = album?.provider,
        artistUri = MediaIdentity.canonicalArtistKey(
            itemId = firstArtist?.itemId,
            uri = firstArtist?.uri
        ),
        artistUris = artists
            ?.mapNotNull { artist ->
                MediaIdentity.canonicalArtistKey(itemId = artist.itemId, uri = artist.uri)
            }
            ?.distinct()
            ?: emptyList(),
        albumUri = MediaIdentity.canonicalAlbumKey(
            itemId = album?.itemId,
            uri = album?.uri
        ),
        genres = metadata?.genres ?: emptyList(),
        year = validYear(album?.year ?: year),
        providerDomains = extractProviderDomains(),
        lyrics = metadata?.lyrics,
        lrcLyrics = metadata?.lrcLyrics,
        dateAdded = dateAdded,
        mediaType = MediaType.fromApi(mediaType) ?: MediaType.TRACK,
        chapters = toChapters(),
        authors = authors ?: emptyList(),
        narrators = narrators ?: emptyList(),
        version = version?.trim()?.takeIf { it.isNotEmpty() },
        // False when no provider can serve it. The server leaves these out of a queue it builds
        // itself, so anything choosing a track for the server has to leave them out too.
        available = providerMappings.isEmpty() || providerMappings.any { it.available },
        // Resolved here, not at the call site, so nothing downstream has to remember
        // that the server falls back to the plain name when it has no sort name.
        sortName = sort_name.orEmpty().ifBlank { name },
        primaryArtistSortName = firstArtist
            ?.let { it.sort_name.orEmpty().ifBlank { it.name } }
            .orEmpty(),
        primaryArtistName = firstArtist?.name.orEmpty(),
        albumSortName = album?.let { it.sort_name.orEmpty().ifBlank { it.name } }.orEmpty()
    )
}
