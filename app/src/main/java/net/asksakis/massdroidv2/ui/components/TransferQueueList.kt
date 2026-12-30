package net.asksakis.massdroidv2.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.ui.screens.home.PlayerIcon

/**
 * The players a queue can move to, one row each. [targets] come from `transferTargets`;
 * [localPlayerId] is this device's own player, which carries a badge.
 */
@Composable
fun TransferQueueList(
    targets: List<Player>,
    localPlayerId: String?,
    onTransfer: (targetId: String) -> Unit,
) {
    targets.forEach { target ->
        val isPlaying = target.state == PlaybackState.PLAYING
        val iconTint = if (isPlaying) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
        ListItem(
            colors = SheetDefaults.listItemColors(),
            headlineContent = {
                PlayerNameWithBadge(
                    name = target.displayName,
                    isLocalPlayer = localPlayerId != null && target.playerId == localPlayerId
                )
            },
            leadingContent = {
                SoundWaveIcon(isPlaying = isPlaying, waveColor = iconTint) {
                    PlayerIcon(player = target, modifier = Modifier.size(32.dp), tint = iconTint)
                }
            },
            modifier = Modifier.clickable { onTransfer(target.playerId) }
        )
    }
}

/** [TransferQueueList] in a sheet of its own, for the screens that open it directly. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransferQueueSheet(
    targets: List<Player>,
    localPlayerId: String?,
    onTransfer: (targetId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        sheetMaxWidth = SheetDefaults.maxWidth(),
        onDismissRequest = onDismiss,
        sheetState = SheetDefaults.sheetState(),
        containerColor = SheetDefaults.containerColor()
    ) {
        Column(modifier = Modifier.padding(bottom = 24.dp)) {
            SheetDefaults.HeaderTitle(
                text = "Transfer queue to",
                modifier = Modifier.padding(
                    horizontal = SheetDefaults.HeaderHorizontalPadding,
                    vertical = SheetDefaults.HeaderVerticalPadding
                )
            )
            HorizontalDivider(modifier = Modifier.padding(top = 6.dp, bottom = 4.dp))
            TransferQueueList(targets, localPlayerId, onTransfer)
        }
    }
}
