package net.asksakis.massdroidv2.tv.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import net.asksakis.massdroidv2.domain.player.VolumeKeyAction
import net.asksakis.massdroidv2.domain.player.VolumeKeyController
import net.asksakis.massdroidv2.domain.player.VolumeKeyTarget
import net.asksakis.massdroidv2.domain.player.volumeKeyAction
import net.asksakis.massdroidv2.domain.player.volumeKeyTarget
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import net.asksakis.massdroidv2.tv.TvPlaybackService
import net.asksakis.massdroidv2.tv.ui.theme.MassDroidTvTheme

@AndroidEntryPoint
class TvMainActivity : ComponentActivity() {

    /** Long-press BACK anywhere jumps to the mini player bar (10-foot shortcut). */
    private val miniPlayerShortcut = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * The remote's microphone or search key anywhere opens Search and listens. Replayed once,
     * because it is also raised from the launch intent, before the screens are composed to
     * collect it; the collector clears the replay once it has acted.
     */
    private val voiceSearchShortcut = MutableSharedFlow<Unit>(replay = 1)

    @Inject lateinit var playerRepository: PlayerRepository
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var volumeKeyController: VolumeKeyController

    /**
     * The remote's volume keys for a player elsewhere. Android TV does not deliver them to
     * [dispatchKeyEvent] (the window manager turns them into audio events first), so a media
     * session with remote volume takes them while the app is in front and a speaker is selected.
     */
    private var remoteVolumeSession: TvRemoteVolumeSession? = null

    /** This TV's own Sendspin player, so its volume keys are left to the system. */
    @Volatile private var sendspinClientId: String? = null
    private var lastCountedVolumeDownTime = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Bring up the foreground Sendspin player service so the Shield registers
        // with MA as a synced speaker (the activity is foreground here, so the FGS
        // start is allowed).
        TvPlaybackService.start(this)
        lifecycleScope.launch { settingsRepository.sendspinClientId.collect { sendspinClientId = it } }
        remoteVolumeSession = TvRemoteVolumeSession(
            this, playerRepository, settingsRepository, volumeKeyController, lifecycleScope
        )
        if (intent?.getBooleanExtra(EXTRA_VOICE_SEARCH, false) == true) voiceSearchShortcut.tryEmit(Unit)
        setContent {
            MassDroidTvTheme {
                TvRoot(miniPlayerShortcut = miniPlayerShortcut, voiceSearchShortcut = voiceSearchShortcut)
                DevBuildBadge()
            }
        }
    }

    /**
     * A launcher that holds the remote's assistant key (Android never gives that key to an
     * app) can send the listener here with [EXTRA_VOICE_SEARCH], and Search opens listening.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_VOICE_SEARCH, false)) voiceSearchShortcut.tryEmit(Unit)
    }

    override fun onStart() {
        super.onStart()
        remoteVolumeSession?.start()
    }

    override fun onStop() {
        remoteVolumeSession?.stop()
        super.onStop()
    }

    override fun onDestroy() {
        remoteVolumeSession?.release()
        remoteVolumeSession = null
        super.onDestroy()
    }

    /**
     * The remote's volume keys control the selected player when it is a Music Assistant player
     * elsewhere, the way the phone's rocker does (the same [VolumeKeyController], with its pacing,
     * optimistic level and OSD), so the player needs no volume buttons of its own. When this TV
     * is the output, or nothing is selected, the keys go to the system as before: the TV's own
     * volume, or the receiver's over HDMI-CEC.
     */
    // ComponentActivity.dispatchKeyEvent carries a library-group restriction, so lint reads an
    // override calling super as reaching into AndroidX. Overriding it and delegating is exactly
    // what the method is for.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (handleMediaKey(keyCode, event)) return true
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.dispatchKeyEvent(event)
        }
        val target = volumeKeyTarget(playerRepository.selectedPlayer.value, sendspinClientId)
        if (target !is VolumeKeyTarget.RemotePlayer) return super.dispatchKeyEvent(event)

        val isDown = event.action == KeyEvent.ACTION_DOWN
        if (!isDown && event.action != KeyEvent.ACTION_UP) return true
        val action = volumeKeyAction(isDown, event.downTime, lastCountedVolumeDownTime)
        if (isDown) lastCountedVolumeDownTime = event.downTime
        when (action) {
            // A held key repeats far faster than a player can follow; the controller paces
            // the repeats, and must be told which events are repeats.
            VolumeKeyAction.STEP -> volumeKeyController.step(
                up = keyCode == KeyEvent.KEYCODE_VOLUME_UP,
                repeat = event.repeatCount > 0
            )
            VolumeKeyAction.FLUSH -> volumeKeyController.flush()
        }
        return true
    }

    /**
     * The remote's transport keys (play, pause, play/pause, next/forward, previous/rewind, stop) drive the
     * selected player, wherever it is, the way the mini player's buttons do. Without this a
     * TV remote's play key reached only the media session of the TV's own stream, so with a
     * speaker selected the key did nothing. Consumed on the way down and up, so nothing else
     * (the system's own media session routing) acts on the same press; a held key is one press.
     */
    private fun handleMediaKey(keyCode: Int, event: KeyEvent): Boolean {
        val action: suspend (String) -> Unit = when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> playerRepository::playPause
            KeyEvent.KEYCODE_MEDIA_PLAY -> playerRepository::play
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> { id -> playerRepository.pause(id) }
            // TV remotes mostly have no track keys: their |<< and >>| (or << and >>) arrive as
            // skip, rewind and fast forward. A music queue has nothing to scrub, so all of them
            // step a track.
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> playerRepository::next
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
            KeyEvent.KEYCODE_MEDIA_REWIND -> playerRepository::previous
            else -> return false
        }
        val playerId = playerRepository.selectedPlayer.value?.playerId ?: return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            lifecycleScope.launch { runCatching { action(playerId) } }
        }
        return true
    }

    // BACK is tracked manually so a long press can be told apart from a tap: the tap
    // fires the normal back dispatch on key-UP (unless the long press consumed it).
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            event.startTracking()
            return true
        }
        // The microphone key of TV remotes (Sony, among others) reaches the app as SEARCH or
        // VOICE_ASSIST before the system's own voice search takes it. Handled here, it opens
        // Search listening, so a query never needs the on-screen keyboard.
        if (keyCode == KeyEvent.KEYCODE_SEARCH || keyCode == KeyEvent.KEYCODE_VOICE_ASSIST) {
            if (event.repeatCount == 0) voiceSearchShortcut.tryEmit(Unit)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            miniPlayerShortcut.tryEmit(Unit)
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.flags and KeyEvent.FLAG_CANCELED_LONG_PRESS == 0) {
                onBackPressedDispatcher.onBackPressed()
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
    }
}

/**
 * Dev-build marker, as on the phone: a small translucent bug icon in the top-right corner, shown
 * only on debug builds so a dev APK can be told apart from a release install that has the same
 * name and version. It sits in the margin right of the Home Settings button and is not
 * focusable, so the D-pad never lands on it. No-op on release.
 */
/** Boolean extra on the launch intent: open Search and listen, for a launcher that holds the assistant key. */
const val EXTRA_VOICE_SEARCH = "net.asksakis.massdroidv2.tv.VOICE_SEARCH"

@Composable
private fun DevBuildBadge() {
    if (!net.asksakis.massdroidv2.tv.BuildConfig.DEBUG) return
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
        Icon(
            imageVector = Icons.Filled.BugReport,
            contentDescription = "Dev build",
            tint = MaterialTheme.colorScheme.error.copy(alpha = 0.55f),
            modifier = Modifier
                .padding(end = 20.dp, top = 12.dp)
                .size(20.dp)
        )
    }
}
