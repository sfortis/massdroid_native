package net.asksakis.massdroidv2.tv.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.domain.discover.DiscoverFeedStore
import net.asksakis.massdroidv2.domain.discover.MixLauncher
import net.asksakis.massdroidv2.presentation.discover.userMessage
import net.asksakis.massdroidv2.domain.recommendation.DiscoverSection
import javax.inject.Inject

/**
 * The TV's Home: the same Discover feed as the phone, from the shared [DiscoverFeedStore], with
 * Smart Mix and Genre Radio started through the shared [MixLauncher]. The library itself is
 * reached through Browse.
 */
@HiltViewModel
class TvHomeViewModel @Inject constructor(
    private val feedStore: DiscoverFeedStore,
    private val mixLauncher: MixLauncher,
    private val playbackStarter: TvPlaybackStarter,
) : ViewModel() {

    val sections: StateFlow<List<DiscoverSection>> = feedStore.state.map { it.sections }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), feedStore.state.value.sections)
    val isLoading: StateFlow<Boolean> = feedStore.state.map { it.isLoading }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), feedStore.state.value.isLoading)
    val mixBuilding: StateFlow<MixLauncher.Mix?> = mixLauncher.activity

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    init {
        feedStore.activate()
        viewModelScope.launch {
            mixLauncher.outcomes.collect { outcome -> outcome.userMessage()?.let { _message.value = it } }
        }
    }

    fun messageShown() {
        _message.value = null
    }

    /** Plays an album, a playlist or a track on the target player, replacing its queue. */
    fun playMedia(uri: String) {
        viewModelScope.launch { playbackStarter.play(uri) }
    }

    fun startSmartMix() {
        viewModelScope.launch {
            playbackStarter.selectTarget()?.let { mixLauncher.startSmartMix(it) }
        }
    }

    fun startGenreRadio(genre: String) {
        viewModelScope.launch {
            playbackStarter.selectTarget()?.let { mixLauncher.startGenreRadio(it, genre) }
        }
    }
}
