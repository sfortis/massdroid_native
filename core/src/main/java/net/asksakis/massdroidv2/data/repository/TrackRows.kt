package net.asksakis.massdroidv2.data.repository

import net.asksakis.massdroidv2.data.database.AlbumEntity
import net.asksakis.massdroidv2.data.database.ArtistEntity
import net.asksakis.massdroidv2.data.database.PlayHistoryDao
import net.asksakis.massdroidv2.data.database.TrackArtistEntity
import net.asksakis.massdroidv2.data.database.TrackEntity
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.MediaIdentity
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName

/** The name stored for an artist the server credits without one. */

/** The database keys of a track, its album and its credited artists (key to name, first one first). */
internal data class TrackRowKeys(
    val track: String,
    val album: String?,
    val artists: List<Pair<String, String>>,
)

/**
 * The keys [track] is stored under, or null when it has none. [artists] are its credited artists
 * as uri and name; without a usable one, the first artist of the track itself is taken. An artist
 * without a name keeps an empty one: any made-up name would be looked up on MusicBrainz.
 */
internal fun trackRowKeys(track: Track, artists: List<Pair<String, String>>): TrackRowKeys? {
    val trackKey = MediaIdentity.canonicalTrackKey(track.itemId, track.uri) ?: return null
    val credited = artists
        .mapNotNull { (uri, name) -> MediaIdentity.canonicalArtistKey(uri = uri)?.let { it to name } }
        .distinctBy { it.first }
        .ifEmpty {
            val firstKey = MediaIdentity.canonicalArtistKey(track.artistItemId, track.artistUri)
            listOfNotNull(firstKey?.let { it to trackFirstArtistName(track) })
        }
    return TrackRowKeys(
        track = trackKey,
        album = MediaIdentity.canonicalAlbumKey(track.albumItemId, track.albumUri),
        artists = credited.map { (key, name) -> key to name.trim() }
    )
}

/**
 * Stores [track] with its album, its artists and the links between track and artist. Rows that
 * exist stay as they are. A play and a like both come through here, because a track first seen
 * through a like once had no link to its artist, and nothing could name the artist afterwards.
 *
 * Call it inside the transaction that adds the row this track is needed for.
 */
internal suspend fun PlayHistoryDao.insertTrackRows(track: Track, keys: TrackRowKeys) {
    if (!keys.album.isNullOrBlank()) {
        insertAlbum(
            AlbumEntity(
                uri = keys.album,
                name = track.albumName,
                imageUrl = track.imageUrl,
                year = validYear(track.year)
            )
        )
    }
    insertTrack(
        TrackEntity(
            uri = keys.track,
            name = track.name,
            albumUri = keys.album,
            duration = track.duration,
            imageUrl = track.imageUrl
        )
    )
    for ((artistKey, name) in keys.artists) {
        insertArtist(ArtistEntity(uri = artistKey, name = name))
        insertTrackArtist(TrackArtistEntity(trackUri = keys.track, artistUri = artistKey))
    }
}
