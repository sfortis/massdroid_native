package net.asksakis.massdroidv2.tv.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.window.Dialog

/**
 * Handles the remote's transport and volume keys for the chosen player, and returns true when it
 * took the key. The activity provides it, see [TvMainActivity].
 */
internal val LocalPlayerKeyHandler = staticCompositionLocalOf<(KeyEvent) -> Boolean> { { false } }

/**
 * A dialog whose transport and volume keys still reach the chosen player. A dialog has a window
 * of its own, so its keys never pass through the activity, and the system would hand a play key to
 * this TV's own media session, which starts the TV instead of the speaker the user chose.
 */
@Composable
internal fun TvDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
    val handlePlayerKey = LocalPlayerKeyHandler.current
    Dialog(onDismissRequest = onDismissRequest) {
        Box(Modifier.onPreviewKeyEvent { handlePlayerKey(it.nativeKeyEvent) }) { content() }
    }
}
