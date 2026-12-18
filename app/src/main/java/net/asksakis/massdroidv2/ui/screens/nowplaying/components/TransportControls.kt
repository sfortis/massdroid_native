package net.asksakis.massdroidv2.ui.screens.nowplaying.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Replay30
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.material3.Text
import androidx.compose.material3.LocalContentColor
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Box
import net.asksakis.massdroidv2.domain.model.QueueState
import net.asksakis.massdroidv2.domain.model.RepeatMode
import net.asksakis.massdroidv2.domain.model.skipAvailability
import net.asksakis.massdroidv2.ui.components.MdIconButton
import net.asksakis.massdroidv2.ui.screens.nowplaying.NowPlayingViewModel

/**
 * Shuffle / Previous / Play-Pause / Next / Repeat row. Pure UI projection
 * of the queue/transport state — calls into the ViewModel for the actual
 * commands. Compact mode shrinks the row for the landscape layout.
 */
@Composable
internal fun TransportControls(
    isPlaying: Boolean,
    queueState: QueueState?,
    viewModel: NowPlayingViewModel,
    enabled: Boolean = true,
    size: NowPlayingSize = NowPlayingSize.Regular,
    onHaptic: () -> Unit = {}
) {
    val isAudiobook by viewModel.isAudiobook.collectAsStateWithLifecycle()
    val hasQuickSkip by viewModel.hasQuickSkip.collectAsStateWithLifecycle()
    val quickSkipSeconds by viewModel.quickSkipSeconds.collectAsStateWithLifecycle()
    // A forward step needs the duration: past the end, MA would advance the queue.
    val durationKnown = (queueState?.currentItem?.duration ?: 0.0) > 0.0
    // The server refuses shuffle and repeat while a source feeds the queue on demand,
    // which a smart playlist or a radio does. The buttons stay tappable so that pressing
    // one names that source, rather than doing nothing at all, but they are drawn as
    // unavailable.
    val locked = queueState?.isDynamic == true
    // A chapter jump is not a queue move, so an audiobook keeps both buttons.
    val skip = queueState.skipAvailability()
    val previousEnabled = enabled && (isAudiobook || skip.previous)
    val nextEnabled = enabled && (isAudiobook || skip.next)
    val buttonSize = when (size) {
        NowPlayingSize.Compact -> 40.dp
        NowPlayingSize.Regular -> 48.dp
        NowPlayingSize.Large -> 60.dp
    }
    val playSize = when (size) {
        NowPlayingSize.Compact -> 52.dp
        NowPlayingSize.Regular -> 64.dp
        NowPlayingSize.Large -> 80.dp
    }
    val iconSize = when (size) {
        NowPlayingSize.Compact -> 26.dp
        NowPlayingSize.Regular -> 32.dp
        NowPlayingSize.Large -> 40.dp
    }
    val playIconSize = when (size) {
        NowPlayingSize.Compact -> 30.dp
        NowPlayingSize.Regular -> 36.dp
        NowPlayingSize.Large -> 45.dp
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        // On an audiobook or a podcast episode the outer slots become a quick skip back and
        // forward, because listeners nudge back a little to re-orient. An audiobook is a single
        // queue item, so shuffle and repeat mean nothing there, and its previous and next move
        // by chapter. A podcast episode keeps the queue previous and next. The step follows the
        // external skip setting (#94).
        if (hasQuickSkip) {
            MdIconButton(onClick = {
                onHaptic()
                viewModel.seekRelative(-quickSkipSeconds)
            }, modifier = Modifier.size(buttonSize), enabled = enabled) {
                QuickSkipIcon(
                    seconds = quickSkipSeconds,
                    forward = false,
                    contentDescription = "Back $quickSkipSeconds seconds",
                    size = iconSize
                )
            }
        } else {
            MdIconButton(onClick = {
                onHaptic()
                viewModel.toggleShuffle()
            }, enabled = enabled) {
                Icon(
                    Icons.Default.Shuffle,
                    contentDescription = "Shuffle",
                    tint = toggleTint(queueState?.shuffleEnabled == true, locked)
                )
            }
        }

        MdIconButton(onClick = {
            onHaptic()
            if (isAudiobook) viewModel.previousChapter() else viewModel.previous()
        }, modifier = Modifier.size(buttonSize), enabled = previousEnabled) {
            Icon(
                Icons.Default.SkipPrevious,
                contentDescription = if (isAudiobook) "Previous chapter" else "Previous",
                modifier = Modifier.size(iconSize)
            )
        }

        FilledIconButton(onClick = {
            onHaptic()
            viewModel.playPause()
        }, modifier = Modifier.size(playSize), enabled = enabled) {
            Icon(
                if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                contentDescription = if (isPlaying) "Pause" else "Play",
                modifier = Modifier.size(playIconSize)
            )
        }

        MdIconButton(onClick = {
            onHaptic()
            if (isAudiobook) viewModel.nextChapter() else viewModel.next()
        }, modifier = Modifier.size(buttonSize), enabled = nextEnabled) {
            Icon(
                Icons.Default.SkipNext,
                contentDescription = if (isAudiobook) "Next chapter" else "Next",
                modifier = Modifier.size(iconSize)
            )
        }

        if (hasQuickSkip) {
            MdIconButton(onClick = {
                onHaptic()
                viewModel.seekRelative(quickSkipSeconds)
            }, modifier = Modifier.size(buttonSize), enabled = enabled && durationKnown) {
                QuickSkipIcon(
                    seconds = quickSkipSeconds,
                    forward = true,
                    contentDescription = "Forward $quickSkipSeconds seconds",
                    size = iconSize
                )
            }
        } else {
            MdIconButton(onClick = {
                onHaptic()
                viewModel.cycleRepeat()
            }, enabled = enabled) {
                Icon(
                    when (queueState?.repeatMode) {
                        RepeatMode.ONE -> Icons.Default.RepeatOne
                        else -> Icons.Default.Repeat
                    },
                    contentDescription = "Repeat",
                    tint = toggleTint(queueState?.repeatMode != RepeatMode.OFF, locked)
                )
            }
        }
    }
}

/**
 * The icon of a quick-skip button. Material has numbered icons for 10 and 30 seconds. For any
 * other step the plain replay arrow carries the number, mirrored for forward the way Forward10
 * mirrors Replay10.
 */
@Composable
private fun QuickSkipIcon(seconds: Int, forward: Boolean, contentDescription: String, size: Dp) {
    val numbered = when (seconds) {
        10 -> if (forward) Icons.Default.Forward10 else Icons.Default.Replay10
        30 -> if (forward) Icons.Default.Forward30 else Icons.Default.Replay30
        else -> null
    }
    if (numbered != null) {
        Icon(numbered, contentDescription = contentDescription, modifier = Modifier.size(size))
        return
    }
    Box(
        modifier = Modifier
            .size(size)
            .clearAndSetSemantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            Icons.Default.Replay,
            contentDescription = null,
            modifier = Modifier
                .size(size)
                .graphicsLayer { if (forward) scaleX = -1f }
        )
        // The arrow's circle sits a little below the middle of the 24dp grid.
        Text(
            text = seconds.toString(),
            modifier = Modifier.offset(y = size * QUICK_SKIP_NUMBER_OFFSET),
            fontSize = with(LocalDensity.current) { (size * QUICK_SKIP_NUMBER_SCALE).toSp() },
            fontWeight = FontWeight.Bold,
            color = LocalContentColor.current
        )
    }
}

/** Where the number sits and how large it is, as a share of the icon size. */
private const val QUICK_SKIP_NUMBER_OFFSET = 0.06f
private const val QUICK_SKIP_NUMBER_SCALE = 0.26f

/**
 * The colour of a transport toggle, on or off.
 *
 * The palette is deliberately colourless, so on and off used to be two greys a step apart:
 * #CCCCCC against #AAAAAA in the dark theme and #333333 against #444444 in the light one.
 * Seventeen levels of brightness is not a difference anyone reads, least of all over a
 * blurred album cover. Rather than give the app a colour it does not have, the one that is
 * off is faded well back, so what carries the state is how present the icon is rather than
 * which grey it happens to be.
 */
@Composable
private fun toggleTint(on: Boolean, locked: Boolean = false): Color = when {
    // Unavailable reads as fainter than switched off, which is what the platform's own
    // disabled alpha is for. The state the toggle happens to hold does not matter here,
    // because it cannot be changed.
    locked -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = TOGGLE_LOCKED_ALPHA)
    on -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = TOGGLE_OFF_ALPHA)
}

/**
 * How present an unset toggle is. Above the 0.38 the platform gives a disabled control,
 * because these are switched off rather than unavailable and they still take a tap.
 */
private const val TOGGLE_OFF_ALPHA = 0.45f

/** The platform's disabled alpha, for a toggle the server will not let anybody change. */
private const val TOGGLE_LOCKED_ALPHA = 0.38f
