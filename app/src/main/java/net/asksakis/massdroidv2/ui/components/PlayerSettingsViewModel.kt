package net.asksakis.massdroidv2.ui.components

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.data.proximity.ProximityConfigStore
import net.asksakis.massdroidv2.data.proximity.RoomConfig
import net.asksakis.massdroidv2.data.proximity.withRoomPlayer
import net.asksakis.massdroidv2.data.sendspin.AcousticCalibrationCoordinator
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.presentation.playersettings.PlayerSettingsEditor
import javax.inject.Inject

/**
 * The player settings dialog of a screen. The screen holds it and shows its [messages], because a
 * save can fail after the dialog has closed.
 */
@HiltViewModel
class PlayerSettingsViewModel @Inject constructor(
    private val editors: PlayerSettingsEditor.Factory,
    private val proximityConfigStore: ProximityConfigStore,
    /** Calibration of this phone's outputs, shared by every screen that shows it. */
    val acoustic: AcousticCalibrationCoordinator,
) : ViewModel() {

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /** The Follow Me rooms. Empty until the first room has been set up. */
    val rooms: StateFlow<List<RoomConfig>> = proximityConfigStore.config
        .map { it.rooms }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), proximityConfigStore.config.value.rooms)

    /** The editor of [player]'s settings, not loaded yet. */
    fun editorFor(player: Player): PlayerSettingsEditor =
        editors.create(player, viewModelScope) { _messages.tryEmit(it) }

    /**
     * Point a Follow Me room at this player. It is written at once, the way the room setup screen
     * writes it, because it is app state and not player config. The room keeps its calibration
     * and the rooms this player already served stay as they are (see withRoomPlayer).
     */
    fun assignRoom(roomId: String, player: Player) {
        viewModelScope.launch {
            proximityConfigStore.update { it.withRoomPlayer(roomId, player.playerId, player.displayName) }
        }
    }
}
