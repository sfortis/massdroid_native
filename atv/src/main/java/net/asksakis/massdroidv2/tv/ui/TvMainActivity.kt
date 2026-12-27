package net.asksakis.massdroidv2.tv.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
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
import net.asksakis.massdroidv2.domain.player.TransportKey
import net.asksakis.massdroidv2.domain.player.VolumeKeyAction
import net.asksakis.massdroidv2.domain.player.VolumeKeyController
import net.asksakis.massdroidv2.domain.player.VolumeKeyTarget
import net.asksakis.massdroidv2.domain.player.volumeKeyAction
import net.asksakis.massdroidv2.domain.player.volumeKeyTarget
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import net.asksakis.massdroidv2.tv.TvPlaybackService
import net.asksakis.massdroidv2.tv.ui.theme.MassDroidTvTheme

@AndroidEntryPoint
class TvMainActivity : ComponentActivity() {

    /** Long-press BACK anywhere jumps to the mini player bar (10-foot shortcut). */
    private val miniPlayerShortcut = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The remote's microphone or search key anywhere opens Search and listens. */
    private val voiceSearchShortcut = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * The same, asked for by the intent that opened the app ([EXTRA_VOICE_SEARCH]). Kept until the
     * screens are there to act on it, because it arrives before they are composed.
     */
    private val voiceSearchOnLaunch = MutableStateFlow(false)

    @Inject lateinit var playerRepository: PlayerRepository
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var volumeKeyController: VolumeKeyController
    @Inject lateinit var transport: TvTransport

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
        // A recreated activity gets its launch intent again, which was acted on the first time.
        if (savedInstanceState == null) requestVoiceSearch(intent)
        setContent {
            MassDroidTvTheme {
                CompositionLocalProvider(LocalPlayerKeyHandler provides ::handlePlayerKey) {
                    TvRoot(
                        miniPlayerShortcut = miniPlayerShortcut,
                        voiceSearchShortcut = voiceSearchShortcut,
                        voiceSearchOnLaunch = voiceSearchOnLaunch
                    )
                }
                DevBuildBadge()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        requestVoiceSearch(intent)
    }

    override fun onStop() {
        // A request that is still waiting for a connection must not start listening later.
        voiceSearchOnLaunch.value = false
        super.onStop()
    }

    /**
     * A launcher that holds the remote's assistant key (Android never gives that key to an app)
     * can send the listener here with [EXTRA_VOICE_SEARCH]. Any app can send it, and all it does is
     * open Search listening. The recent apps list sends the old intent again, which is ignored.
     */
    private fun requestVoiceSearch(intent: Intent?) {
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (intent.getBooleanExtra(EXTRA_VOICE_SEARCH, false)) voiceSearchOnLaunch.value = true
    }

    // ComponentActivity.dispatchKeyEvent carries a library-group restriction, so lint reads an
    // override calling super as reaching into AndroidX. Overriding it and delegating is exactly
    // what the method is for.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        handlePlayerKey(event) || super.dispatchKeyEvent(event)

    /** The keys that act on the chosen player, from the activity's own window and from a [TvDialog]. */
    private fun handlePlayerKey(event: KeyEvent): Boolean = handleMediaKey(event) || handleVolumeKey(event)

    /**
     * The remote's volume keys control the selected player when it is a Music Assistant player
     * elsewhere, the way the phone's rocker does (the same [VolumeKeyController], with its pacing,
     * optimistic level and OSD), so the player needs no volume buttons of its own. When this TV
     * is the output, or nothing is selected, the keys go to the system as before: the TV's own
     * volume, or the receiver's over HDMI-CEC.
     */
    private fun handleVolumeKey(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        val target = volumeKeyTarget(playerRepository.selectedPlayer.value, sendspinClientId)
        if (target !is VolumeKeyTarget.RemotePlayer) return false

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
     * The remote's transport keys drive the player the user chose, wherever it is, as the mini
     * player's buttons do ([TvTransport]). Without this a play key reached only the media session
     * of the TV's own stream, so with a speaker selected it did nothing. Consumed on the way down
     * and up, so the system's media session routing does not act on the same press; a held key is
     * one press. With no player chosen, and while the app is not in front, the key goes to the
     * system as before.
     */
    private fun handleMediaKey(event: KeyEvent): Boolean {
        val key = when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> TransportKey.PLAY_PAUSE
            KeyEvent.KEYCODE_MEDIA_PLAY -> TransportKey.PLAY
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> TransportKey.PAUSE
            KeyEvent.KEYCODE_MEDIA_NEXT -> TransportKey.NEXT
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> TransportKey.PREVIOUS
            else -> return false
        }
        if (!transport.hasTarget()) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            lifecycleScope.launch { transport.press(key) }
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
        // Search listening, so a query never needs the on-screen keyboard. With no server
        // connected there is no Search, and the key is left to the system.
        val voiceKey = keyCode == KeyEvent.KEYCODE_SEARCH || keyCode == KeyEvent.KEYCODE_VOICE_ASSIST
        if (voiceKey && voiceSearchShortcut.subscriptionCount.value > 0) {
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

/** Boolean extra on the launch intent: open Search and listen, for a launcher that holds the assistant key. */
const val EXTRA_VOICE_SEARCH = "net.asksakis.massdroidv2.tv.VOICE_SEARCH"

/**
 * Dev-build marker, as on the phone: a small translucent bug icon in the top-right corner, shown
 * only on debug builds so a dev APK can be told apart from a release install that has the same
 * name and version. It sits in the margin right of the Home Settings button and is not
 * focusable, so the D-pad never lands on it. No-op on release.
 */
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
