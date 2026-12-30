package net.asksakis.massdroidv2.ui.screens.home

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Give [interactions] to the button, and ask [dropsClick] first in its click handler. */
internal class FabLongPress {
    val interactions = MutableInteractionSource()
    private var held = false

    /** Whether this click only ends a long press that already did its work. */
    fun dropsClick(): Boolean = held.also { held = false }

    internal fun mark(isHeld: Boolean) {
        held = isHeld
    }
}

/**
 * A long press for Material's floating button, which takes a click only, so it is read from the
 * button's interactions.
 *
 * A press held for the platform's long press time calls [onLongPress] and is marked, and the click
 * that follows when the finger lifts is dropped.
 * A press that ends or is cancelled earlier (the finger left the button, a scroll took over) stops
 * the wait. The mark is cleared by the click it drops, by a cancel (what was opened took over the
 * press, so no click follows), or by the next press, not by the release, because the click of a
 * press may arrive after its release. An accessibility click comes with no press, so it finds the
 * mark cleared.
 */
@Composable
internal fun rememberFabLongPress(onLongPress: () -> Unit): FabLongPress {
    val longPress = remember { FabLongPress() }
    val longPressMs = LocalViewConfiguration.current.longPressTimeoutMillis
    val haptics = LocalHapticFeedback.current
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    LaunchedEffect(longPress) {
        var waiting: Job? = null
        longPress.interactions.interactions.collect { interaction ->
            when (interaction) {
                is PressInteraction.Press -> {
                    longPress.mark(false)
                    waiting?.cancel()
                    waiting = launch {
                        delay(longPressMs)
                        longPress.mark(true)
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        currentOnLongPress()
                    }
                }
                is PressInteraction.Release -> waiting?.cancel()
                is PressInteraction.Cancel -> {
                    waiting?.cancel()
                    longPress.mark(false)
                }
            }
        }
    }
    return longPress
}
