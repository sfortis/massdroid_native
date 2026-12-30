package net.asksakis.massdroidv2.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.ui.shared.formatPlaybackTime

/** An album's cover and tracks: Play starts the whole album, a track starts it from there. */
@Composable
fun TvAlbumScreen(viewModel: TvAlbumViewModel = hiltViewModel()) {
    val page by viewModel.page.collectAsStateWithLifecycle()
    val load by viewModel.load.collectAsStateWithLifecycle()
    val currentTrackUri by viewModel.currentTrackUri.collectAsStateWithLifecycle()

    val loaded = page
    TvGridScreen(title = loaded?.album?.name ?: "Album") {
        when {
            loaded != null -> AlbumContent(
                loaded,
                currentTrackUri,
                onPlayAlbum = viewModel::playAlbum,
                onPlayTrack = viewModel::playTrack
            )
            load == TvLoad.FAILED ->
                TvLoadFailed("Couldn't load the album.", TV_GRID_EDGE, onRetry = viewModel::retry)
            else -> TvContentMessage("Loading\u2026", TV_GRID_EDGE)
        }
    }
}

/**
 * A grid of one column, so the page shares the focus helper of the other grid screens: the
 * header with Play is its first item and takes the cursor on the first entry.
 */
@Composable
private fun AlbumContent(
    page: TvAlbumPage,
    currentTrackUri: String?,
    onPlayAlbum: () -> Unit,
    onPlayTrack: (Track) -> Unit
) {
    val rows = remember(page) { trackRows(page) }
    val gridState = rememberLazyGridState()
    val itemKeys = remember(rows) { listOf(PLAY_KEY) + rows.map { it.key } }
    val gridFocus = rememberGridItemFocus(itemKeys, gridState)

    LazyVerticalGrid(
        columns = GridCells.Fixed(1),
        state = gridState,
        contentPadding = PaddingValues(horizontal = TV_GRID_EDGE, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(key = PLAY_KEY) {
            AlbumHeader(page.album, page.tracks.size, onPlayAlbum, playModifier = gridFocus.modifierFor(PLAY_KEY))
        }
        items(rows, key = { it.key }) { row ->
            TvNumberedRow(
                number = row.number,
                title = row.track.name,
                time = row.track.duration?.takeIf { it > 0 }?.let(::formatPlaybackTime),
                isCurrent = row.track.uri == currentTrackUri,
                modifier = gridFocus.modifierFor(row.key),
                subtitle = row.artist,
                onClick = { onPlayTrack(row.track) }
            )
        }
    }
}

@Composable
private fun AlbumHeader(album: Album, trackCount: Int, onPlay: () -> Unit, playModifier: Modifier) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AsyncImage(
            model = album.imageUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(COVER_SIZE).clip(MaterialTheme.shapes.medium)
        )
        Spacer(Modifier.width(24.dp))
        Column {
            Text(
                album.artistNames,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                listOfNotNull(album.year?.toString(), if (trackCount == 1) "1 track" else "$trackCount tracks")
                    .joinToString(" \u00b7 "),
                style = MaterialTheme.typography.bodyLarge,
                color = LocalContentColor.current.copy(alpha = 0.7f)
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = onPlay, modifier = playModifier.pointerClick(onClick = onPlay)) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Play")
            }
        }
    }
}

/** A track as its row shows it. The key holds the index, because an album can list one uri twice. */
private data class TrackRow(val key: String, val number: String, val artist: String?, val track: Track)

/** A server that does not know a track or disc number may send 0, which is shown as unknown. */
private fun trackRows(page: TvAlbumPage): List<TrackRow> {
    fun Int?.known() = this?.takeIf { it > 0 }
    val severalDiscs = page.tracks.mapNotNull { it.discNumber.known() }.distinct().size > 1
    return page.tracks.mapIndexed { index, track ->
        val number = (track.trackNumber.known() ?: track.position.known() ?: (index + 1)).toString()
        TrackRow(
            key = "$index:${track.uri}",
            number = if (severalDiscs) "${track.discNumber.known() ?: 1}.$number" else number,
            // The album's own artist is in the header; only a different one is worth a line.
            artist = track.artistNames.takeIf { it != page.album.artistNames },
            track = track
        )
    }
}

private const val PLAY_KEY = "play"
private val COVER_SIZE = 160.dp
