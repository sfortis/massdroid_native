package net.asksakis.massdroidv2.tv.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import javax.inject.Inject

/** An album with its tracks, as the album page shows them. */
data class TvAlbumPage(val album: Album, val tracks: List<Track>)

/** One album: its tracks, and playing it whole or from one of them on the selected player. */
@HiltViewModel
class TvAlbumViewModel @Inject constructor(
    private val musicRepository: MusicRepository,
    private val playbackStarter: TvPlaybackStarter,
    playerRepository: PlayerRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val itemId: String = checkNotNull(savedStateHandle["itemId"])
    private val provider: String = checkNotNull(savedStateHandle["provider"])

    private val _page = MutableStateFlow<TvAlbumPage?>(null)
    val page: StateFlow<TvAlbumPage?> = _page.asStateFlow()

    private val _load = MutableStateFlow(TvLoad.LOADING)
    val load: StateFlow<TvLoad> = _load.asStateFlow()

    /** The track the selected player is on, to mark its row. */
    val currentTrackUri: StateFlow<String?> = playerRepository.queueState
        .map { it?.currentItem?.track?.uri }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private var loadJob: Job? = null

    init {
        loadAlbum()
    }

    /** Load the album again, after a failure. */
    fun retry() = loadAlbum()

    private fun loadAlbum() {
        loadJob?.cancel()
        _load.value = TvLoad.LOADING
        loadJob = viewModelScope.launch {
            _load.value = try {
                _page.value = fetch()
                if (_page.value == null) TvLoad.FAILED else TvLoad.READY
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                TvLoad.FAILED
            }
        }
    }

    private suspend fun fetch(): TvAlbumPage? = coroutineScope {
        val tracks = async { musicRepository.getAlbumTracks(itemId, provider) }
        val album = musicRepository.getAlbum(itemId, provider)
        val loadedTracks = tracks.await()
        album?.let { TvAlbumPage(it, loadedTracks) }
    }

    fun playAlbum() {
        val album = _page.value?.album ?: return
        viewModelScope.launch { playbackStarter.play(album.uri) }
    }

    fun playTrack(track: Track) {
        val album = _page.value?.album ?: return
        viewModelScope.launch { playbackStarter.playAlbumTrack(track.uri, album.uri) }
    }
}
