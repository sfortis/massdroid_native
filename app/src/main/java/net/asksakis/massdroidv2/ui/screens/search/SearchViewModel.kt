package net.asksakis.massdroidv2.ui.screens.search

import net.asksakis.massdroidv2.domain.player.MediaPlaybackActions
import net.asksakis.massdroidv2.ui.launchPlayback
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.data.websocket.SessionEventBus
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SearchScope
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.search.SearchSession
import net.asksakis.massdroidv2.domain.search.SearchSessionController
import javax.inject.Inject

private const val TAG = "SearchVM"

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val musicRepository: MusicRepository,
    private val playback: MediaPlaybackActions,
    private val playerRepository: PlayerRepository,
    private val sessionEventBus: SessionEventBus,
    private val settingsRepository: SettingsRepository
) : ViewModel() {

    /**
     * The search itself. It lives in the domain layer so its rules can be tested; this
     * class keeps what belongs to the screen around it, such as the layout choice and
     * the actions on a result.
     */
    private val searchSession = SearchSessionController(musicRepository, settingsRepository, viewModelScope)

    /** What the screen draws: the query, the results, and whether a search is running. */
    val session: StateFlow<SearchSession> = searchSession.session

    private val _error = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val error: SharedFlow<String> = _error.asSharedFlow()

    // Grid is the default and the choice is persisted: re-picking the layout on
    // every visit was the papercut, not the layout itself.
    private val _gridMode = MutableStateFlow(true)
    val gridMode: StateFlow<Boolean> = _gridMode.asStateFlow()

    // Declared after everything the collectors below touch: viewModelScope is
    // Main.immediate, so each launch runs inside the constructor and a property
    // declared under this block would still be null when it is read.
    init {
        viewModelScope.launch {
            sessionEventBus.resets.collect { searchSession.reset() }
        }
        // One failure channel reaches the screen, whether the search or an action on a
        // result is what failed.
        viewModelScope.launch {
            searchSession.errors.collect { _error.tryEmit(it) }
        }
        viewModelScope.launch { _gridMode.value = settingsRepository.searchGridMode.first() }
    }

    fun toggleGridMode() {
        val grid = !_gridMode.value
        _gridMode.value = grid
        viewModelScope.launch { settingsRepository.setSearchGridMode(grid) }
    }

    /**
     * The searches worth offering again, newest first. Only queries the server
     * actually matched get in, so a half-typed word never becomes an entry.
     */
    val recentSearches: StateFlow<List<String>> = settingsRepository.recentSearches
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun updateQuery(newQuery: String) = searchSession.updateQuery(newQuery)

    fun submitQuery() = searchSession.submitQuery()

    fun searchAgain(query: String) = searchSession.searchAgain(query)

    fun deepenSearch(mediaType: MediaType) = searchSession.deepen(mediaType)

    /** The Library chip: search the library alone, or everywhere again. Not remembered across visits. */
    fun setSearchScope(scope: SearchScope) = searchSession.setScope(scope)

    fun removeRecentSearch(query: String) {
        viewModelScope.launch { settingsRepository.removeRecentSearch(query) }
    }

    fun clearRecentSearches() {
        viewModelScope.launch { settingsRepository.clearRecentSearches() }
    }

    fun playRadio(radio: net.asksakis.massdroidv2.domain.model.Radio) =
        launchPlayback(playerRepository.requireSelectedPlayerId(), _error, "Couldn't start that radio") { playback.play(it, radio.uri) }

    fun playTrack(track: Track) =
        launchPlayback(playerRepository.requireSelectedPlayerId(), _error, "Couldn't play that track") { playback.play(it, track.uri) }

    // --- Long-press action sheet support (favorite, library, play, queue, radio) ---

    val players = playerRepository.players

    fun playUri(uri: String) =
        launchPlayback(playerRepository.requireSelectedPlayerId(), _error, "Couldn't play that") { playback.play(it, uri) }

    fun playOnPlayer(uri: String, playerId: String) =
        launchPlayback(playerId, _error, "Couldn't play that") { playback.play(it, uri) }

    fun enqueue(uri: String) =
        launchPlayback(playerRepository.requireSelectedPlayerId(), _error, "Couldn't add that to the queue") { playback.enqueue(it, uri) }

    fun enqueueNext(uri: String) =
        launchPlayback(playerRepository.requireSelectedPlayerId(), _error, "Couldn't play that next") { playback.enqueueNext(it, uri) }

    fun startRadio(uri: String) =
        launchPlayback(playerRepository.requireSelectedPlayerId(), _error, "Couldn't start the radio") { playback.startRadio(it, uri) }

    fun toggleFavorite(uri: String, mediaType: MediaType, itemId: String, currentFavorite: Boolean) {
        viewModelScope.launch {
            try {
                musicRepository.setFavorite(uri, mediaType, itemId, !currentFavorite)
            } catch (e: Exception) {
                Log.w(TAG, "toggleFavorite failed: ${e.message}")
            }
        }
    }

    fun toggleLibrary(uri: String, mediaType: MediaType, itemId: String, currentlyInLibrary: Boolean) {
        viewModelScope.launch {
            try {
                if (currentlyInLibrary) {
                    musicRepository.removeFromLibrary(mediaType, uri, itemId)
                } else {
                    musicRepository.addToLibrary(uri)
                }
            } catch (e: Exception) {
                Log.w(TAG, "toggleLibrary failed: ${e.message}")
            }
        }
    }
}
