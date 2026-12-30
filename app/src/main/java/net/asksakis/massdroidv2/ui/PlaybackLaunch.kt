package net.asksakis.massdroidv2.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.domain.player.PlaybackOutcome
import net.asksakis.massdroidv2.presentation.userMessage

/**
 * Runs one playback [action] on [queueId] and sends what the user has to know to [errors].
 * [what] is the start of that message, for example "Couldn't start playback". Nothing runs
 * without a queue; the repository has then already told the user that no player is selected.
 */
internal fun ViewModel.launchPlayback(
    queueId: String?,
    errors: MutableSharedFlow<String>,
    what: String,
    action: suspend (queueId: String) -> PlaybackOutcome,
) {
    if (queueId == null) return
    viewModelScope.launch { action(queueId).userMessage(what)?.let(errors::tryEmit) }
}
