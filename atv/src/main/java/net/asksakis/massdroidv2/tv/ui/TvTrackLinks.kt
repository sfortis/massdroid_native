package net.asksakis.massdroidv2.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import net.asksakis.massdroidv2.domain.model.Track

private val LINK_PADDING = 8.dp

/**
 * The artist and the album of the playing track, under its title. Each opens its page when the
 * queue names the item, as on the phone; otherwise, as for a radio stream, it is plain text.
 */
@Composable
internal fun TvTrackLinks(
    artist: String,
    album: String,
    track: Track?,
    onOpenPage: (TvPage, String, String) -> Unit
) {
    // Each link pads its text for the focus highlight, so the row moves back by the same amount
    // to keep the artist in line with the title.
    Row(
        modifier = Modifier.offset(x = -LINK_PADDING),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        val linkWeight = Modifier.weight(1f, fill = false)
        TrackLink(artist, track?.artistItemId, track?.artistProvider, linkWeight) { itemId, provider ->
            onOpenPage(TvPage.ARTIST, itemId, provider)
        }
        TrackLink(album, track?.albumItemId, track?.albumProvider, linkWeight) { itemId, provider ->
            onOpenPage(TvPage.ALBUM, itemId, provider)
        }
    }
}

@Composable
private fun TrackLink(
    text: String,
    itemId: String?,
    provider: String?,
    modifier: Modifier = Modifier,
    onOpen: (itemId: String, provider: String) -> Unit
) {
    if (text.isBlank()) return
    val label = @Composable {
        Text(
            text,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = LINK_PADDING, vertical = 4.dp)
        )
    }
    if (itemId.isNullOrBlank() || provider.isNullOrBlank()) {
        Surface(
            modifier = modifier,
            colors = SurfaceDefaults.colors(
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            )
        ) { label() }
    } else {
        val open = { onOpen(itemId, provider) }
        Surface(
            onClick = open,
            modifier = modifier.pointerClick(onClick = open),
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.primary
            )
        ) { label() }
    }
}
