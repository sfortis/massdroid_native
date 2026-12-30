package net.asksakis.massdroidv2.ui.screens.nowplaying.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import net.asksakis.massdroidv2.ui.shared.formatPlaybackTime
import net.asksakis.massdroidv2.ui.shared.isLongFormDuration

/**
 * Slider with a synchronized text label pair (current / total). While the
 * user is dragging we show their target; on release we forward [onSeek]
 * and hold the target value until the live `elapsed` catches up to it
 * (avoids the slider snapping back during the seek round-trip).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SeekBar(
    /** Read here, so the position ticker recomposes only the bar and not the screen. */
    elapsedProvider: () -> Double,
    duration: Double,
    onSeek: (Double) -> Unit,
    enabled: Boolean = true,
    size: NowPlayingSize = NowPlayingSize.Regular
) {
    val elapsed = elapsedProvider()
    // A radio station has no length: there is nothing to seek in and no total to show.
    val hasLength = duration > 0.0
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    var seeking by remember { mutableStateOf(false) }
    var seekValue by remember { mutableFloatStateOf(0f) }
    var seekTarget by remember { mutableFloatStateOf(-1f) }

    // Release hold once server position catches up to the seek target
    if (seekTarget >= 0f && !seeking) {
        if (kotlin.math.abs(elapsed.toFloat() - seekTarget) < 2f) {
            seekTarget = -1f
        }
    }

    val displayValue = when {
        seeking -> seekValue
        seekTarget >= 0f -> seekTarget
        else -> elapsed.toFloat()
    }
    val thumbWidth = 5.dp
    val thumbHeight = when (size) {
        NowPlayingSize.Compact -> 14.dp
        NowPlayingSize.Regular -> 16.dp
        NowPlayingSize.Large -> 20.dp
    }
    val trackHeight = when (size) {
        NowPlayingSize.Compact -> 6.dp
        NowPlayingSize.Regular -> 8.dp
        NowPlayingSize.Large -> 10.dp
    }
    val sliderHeight = when (size) {
        NowPlayingSize.Compact -> 30.dp
        NowPlayingSize.Regular -> 34.dp
        NowPlayingSize.Large -> 40.dp
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Slider(
            value = if (hasLength) displayValue else 0f,
            onValueChange = {
                seeking = true
                seekValue = it
            },
            onValueChangeFinished = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onSeek(seekValue.toDouble())
                seekTarget = seekValue
                seeking = false
            },
            valueRange = 0f..duration.toFloat().coerceAtLeast(1f),
            enabled = enabled && hasLength,
            modifier = Modifier.height(sliderHeight),
            interactionSource = interactionSource,
            thumb = {
                SliderDefaults.Thumb(
                    interactionSource = interactionSource,
                    thumbSize = DpSize(thumbWidth, thumbHeight)
                )
            },
            track = { sliderState ->
                SliderDefaults.Track(
                    sliderState = sliderState,
                    modifier = Modifier.height(trackHeight),
                    thumbTrackGapSize = 0.dp
                )
            }
        )

        SeekTimes(position = displayValue.toDouble(), duration = duration, size = size)
    }
}

/** The position on the left and, when there is one, the total on the right. */
@Composable
private fun SeekTimes(position: Double, duration: Double, size: NowPlayingSize) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        val timeStyle = when (size) {
            NowPlayingSize.Compact -> MaterialTheme.typography.labelSmall
            NowPlayingSize.Regular -> MaterialTheme.typography.bodySmall
            NowPlayingSize.Large -> MaterialTheme.typography.bodyMedium
        }
        val longForm = isLongFormDuration(duration)
        Text(formatPlaybackTime(position, padToHours = longForm), style = timeStyle)
        if (duration > 0.0) Text(formatPlaybackTime(duration, padToHours = longForm), style = timeStyle)
    }
}
