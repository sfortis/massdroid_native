package net.asksakis.massdroidv2.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Whether the opened player hides the page this is read on. A page stays composed under the
 * player, so its animations went on where nobody could see them ([LaunchedWhileVisible]
 * stops them). MassDroidApp provides it to the pages only: the player itself is never covered.
 */
val LocalPageCovered = staticCompositionLocalOf<State<Boolean>> { mutableStateOf(false) }

/** Keeps [target] equal to [covered], and false once the caller leaves the screen. */
@Composable
fun ReportPageCovered(target: MutableState<Boolean>, covered: () -> Boolean) {
    LaunchedEffect(target) { snapshotFlow(covered).collect { target.value = it } }
    DisposableEffect(target) { onDispose { target.value = false } }
}
