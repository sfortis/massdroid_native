package net.asksakis.massdroidv2.playback

import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import net.asksakis.massdroidv2.data.sendspin.SendspinManager
import net.asksakis.massdroidv2.data.sendspin.SendspinNoiseConnector
import net.asksakis.massdroidv2.data.sendspin.SendspinState
import net.asksakis.massdroidv2.data.sendspin.SendspinVolumeCoordinator
import net.asksakis.massdroidv2.data.sendspin.SyncState
import net.asksakis.massdroidv2.data.websocket.ConnectionState
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.model.PlaybackState
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.domain.repository.PlaybackIntent
import net.asksakis.massdroidv2.domain.repository.PlaybackIntentCause
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the app does to its own output and to the Music Assistant player when something
 * interrupts the music: a call, an assistant, a spoken prompt, or a lost speaker.
 *
 * Each test sends the platform's events to the whole controller and compares the ordered
 * list of effects. The tests know nothing about the classes behind the controller, so they
 * hold the behaviour still while that code moves.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackInterruptionScenariosTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    // region Calls and other apps that ask us to stop

    @Test
    fun `a call pauses a solo player and its end resumes it`() = scenario {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertThat(effects()).containsExactly("output pause", "server pause AUDIO_FOCUS").inOrder()

        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).containsExactly("output resume", "server play").inOrder()
    }

    @Test
    fun `a focus gain during a call waits for the end of the call`() = scenario {
        mode(AudioManager.MODE_IN_CALL)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        effects()

        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).isEmpty()

        mode(AudioManager.MODE_NORMAL)
        assertThat(effects()).containsExactly("output resume", "server play").inOrder()
    }

    @Test
    fun `a car's own pause during a call keeps the resume`() = scenario {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        effects()

        controller.handlePause(PlaybackIntentCause.EXTERNAL_CONTROL)
        assertThat(effects()).isEmpty()

        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).containsExactly("output resume", "server play").inOrder()
    }

    @Test
    fun `the listener's pause during a call cancels the resume`() = scenario {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        controller.handlePause(PlaybackIntentCause.LISTENER)
        effects()

        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).isEmpty()
    }

    @Test
    fun `choosing another player during a call cancels the resume`() = scenario {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        selectedPlayer.value = Player(playerId = "kitchen", displayName = "Kitchen")
        effects()

        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).isEmpty()
    }

    @Test
    fun `an interruption while paused does nothing and starts nothing`() = scenario(playing = false) {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).isEmpty()
    }

    @Test
    fun `an app that takes the focus for good stops the music for good`() = scenario {
        focus(AudioManager.AUDIOFOCUS_LOSS)
        assertThat(effects()).containsExactly("server pause LISTENER", "output pause").inOrder()

        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).isEmpty()
    }

    @Test
    fun `stop during a call forgets the resume`() = scenario {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        controller.stop()
        effects()

        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).isEmpty()
    }

    // endregion

    // region A grouped phone freezes alone

    @Test
    fun `a call freezes a grouped phone and leaves the group playing`() = scenario(grouped = true) {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        mode(AudioManager.MODE_IN_CALL)
        advance(1_000)
        assertThat(effects()).containsExactly("freeze")

        mode(AudioManager.MODE_NORMAL)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).containsExactly("unfreeze")
    }

    @Test
    fun `an interruption that is no call pauses the group after the check`() = scenario(grouped = true) {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertThat(effects()).containsExactly("freeze")

        advance(600)
        assertThat(effects())
            .containsExactly("output pause", "unfreeze", "server pause AUDIO_FOCUS").inOrder()

        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).containsExactly("output resume", "server play").inOrder()
    }

    @Test
    fun `a gain inside the call check only lifts the freeze`() = scenario(grouped = true) {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        advance(200)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        advance(1_000)
        assertThat(effects()).containsExactly("freeze", "unfreeze").inOrder()
    }

    // endregion

    // region Sounds that only ask us to be quieter

    @Test
    fun `a spoken prompt lowers the music until the focus returns`() = scenario {
        playbackConfigs(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertThat(effects()).containsExactly("duck")

        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).containsExactly("full volume")
    }

    @Test
    fun `the volume returns when the prompt falls silent and keeps the focus`() = scenario {
        playbackConfigs(AudioAttributes.USAGE_ALARM)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        effects()

        playbackConfigs()
        advance(1_000)
        assertThat(effects()).isEmpty()
        advance(1_000)
        assertThat(effects()).containsExactly("full volume")

        playbackConfigs(AudioAttributes.USAGE_ALARM)
        assertThat(effects()).containsExactly("duck")
    }

    @Test
    fun `a short silence inside a prompt keeps the music low`() = scenario {
        playbackConfigs(AudioAttributes.USAGE_ASSISTANT)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        effects()

        playbackConfigs()
        advance(500)
        playbackConfigs(AudioAttributes.USAGE_ASSISTANT)
        advance(5_000)
        assertThat(effects()).isEmpty()
    }

    @Test
    fun `an app that ducks us and stays silent gives the volume back after ten seconds`() = scenario {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        advance(9_000)
        assertThat(effects()).containsExactly("duck")
        advance(2_000)
        assertThat(effects()).containsExactly("full volume")
    }

    @Test
    fun `a call on top of a prompt ends the duck and pauses`() = scenario {
        playbackConfigs(AudioAttributes.USAGE_ASSISTANT)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        effects()

        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertThat(effects())
            .containsExactly("full volume", "output pause", "server pause AUDIO_FOCUS").inOrder()
    }

    // endregion

    // region A play that has to wait for the focus

    @Test
    fun `a play during a call starts when the focus arrives`() = scenario(playing = false) {
        focus(AudioManager.AUDIOFOCUS_LOSS)
        effects()
        focusAnswer = AudioManager.AUDIOFOCUS_REQUEST_DELAYED

        controller.handlePlay()
        assertThat(effects()).containsExactly("focus request")

        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).containsExactly("output resume", "server play").inOrder()
    }

    @Test
    fun `a pause withdraws the play that waits for the focus`() = scenario(playing = false) {
        focus(AudioManager.AUDIOFOCUS_LOSS)
        focusAnswer = AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        controller.handlePlay()
        effects()

        controller.handlePause()
        assertThat(effects()).contains("focus abandon")
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).doesNotContain("server play")
    }

    @Test
    fun `a refused play sends nothing`() = scenario(playing = false) {
        focus(AudioManager.AUDIOFOCUS_LOSS)
        effects()
        focusAnswer = AudioManager.AUDIOFOCUS_REQUEST_FAILED

        controller.handlePlay()
        assertThat(effects()).containsExactly("focus request")
    }

    // endregion

    // region A lost speaker or headset

    @Test
    fun `a lost headset is silenced at once and paused after five seconds`() = scenario(sink = BT) {
        loseSink()
        assertThat(effects()).containsExactly("mute true", "freeze").inOrder()

        advance(5_100)
        assertThat(effects()).containsExactly(
            "output pause", "unfreeze", "mute false", "server pause LISTENER",
        ).inOrder()
    }

    @Test
    fun `a sink that returns within five seconds plays on`() = scenario(sink = BT) {
        loseSink()
        effects()
        advance(2_000)
        connectSink(BT)
        advance(6_000)
        assertThat(effects()).containsExactly("unfreeze", "mute false").inOrder()
    }

    @Test
    fun `a sink lost during a call does not resume on the phone speaker`() = scenario(sink = BT) {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        loseSink()
        advance(5_100)
        effects()

        focus(AudioManager.AUDIOFOCUS_GAIN)
        advance(3_000)
        assertThat(effects()).isEmpty()
    }

    @Test
    fun `a sink back before the end of the call resumes on it`() = scenario(sink = BT) {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        loseSink()
        advance(5_100)
        connectSink(BT)
        effects()

        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).containsExactly("output resume", "server play").inOrder()
    }

    @Test
    fun `a gain just before the route returns waits for it`() = scenario(sink = BT) {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        loseSink()
        advance(5_100)
        devices = arrayOf(device(BT))
        effects()

        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).isEmpty()

        connectSink(BT)
        assertThat(effects()).containsExactly("output resume", "server play").inOrder()
    }

    @Test
    fun `a call that ends during a sink flap keeps the output silent until the sink is back`() =
        scenario(sink = BT, grouped = true) {
            mode(AudioManager.MODE_IN_CALL)
            focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            loseSink()
            effects()

            mode(AudioManager.MODE_NORMAL)
            focus(AudioManager.AUDIOFOCUS_GAIN)
            assertThat(effects()).isEmpty()

            connectSink(BT)
            assertThat(effects()).containsExactly("unfreeze", "mute false").inOrder()
        }

    // endregion

    // region The Android Automotive build

    @Test
    fun `only the car build leaves ducking to the platform`() {
        scenario { assertThat(focusRequest().willPauseWhenDucked()).isTrue() }
        scenario(automotive = true) { assertThat(focusRequest().willPauseWhenDucked()).isFalse() }
    }

    @Test
    fun `a car call that changes only the mode pauses and resumes`() = scenario(automotive = true) {
        mode(AudioManager.MODE_RINGTONE)
        mode(AudioManager.MODE_IN_CALL)
        assertThat(effects()).containsExactly("output pause", "server pause AUDIO_FOCUS").inOrder()

        controller.handlePause(PlaybackIntentCause.EXTERNAL_CONTROL)
        assertThat(effects()).isEmpty()

        mode(AudioManager.MODE_NORMAL)
        assertThat(effects()).containsExactly("output resume", "server play").inOrder()
    }

    @Test
    fun `a car call that takes the focus after the mode resumes once`() = scenario(automotive = true) {
        mode(AudioManager.MODE_IN_CALL)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(effects()).containsExactly("output pause", "server pause AUDIO_FOCUS").inOrder()

        mode(AudioManager.MODE_NORMAL)
        assertThat(effects()).containsExactly("output resume", "server play").inOrder()
    }

    @Test
    fun `a mode-only call freezes a grouped car`() = scenario(automotive = true, grouped = true) {
        mode(AudioManager.MODE_IN_CALL)
        assertThat(effects()).containsExactly("freeze")
        mode(AudioManager.MODE_NORMAL)
        assertThat(effects()).containsExactly("unfreeze")
    }

    @Test
    fun `the phone ignores a mode change without a focus loss`() = scenario {
        mode(AudioManager.MODE_IN_CALL)
        mode(AudioManager.MODE_NORMAL)
        assertThat(effects()).isEmpty()
    }

    // endregion

    @Test
    fun `stop during a prompt gives the volume back`() = scenario {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertThat(effects()).containsExactly("duck")

        controller.stop()

        assertThat(effects()).contains("full volume")
        // The watch is gone as well, so nothing touches the volume later.
        advance(60_000)
        assertThat(effects()).isEmpty()
    }

    @Test
    fun `the lost headset does not start the music while a call is up`() = scenario(sink = BT) {
        loseSink()
        advance(6_000)
        mode(AudioManager.MODE_IN_CALL)
        connectSink(BT)
        effects()

        controller.autoPlayOnBtConnect()
        advance(30_000)
        assertThat(effects()).isEmpty()

        // The same connect without the call resumes, so the call is what held it.
        mode(AudioManager.MODE_NORMAL)
        controller.autoPlayOnBtConnect()
        advance(30_000)
        assertThat(effects()).contains("server play")
    }

    @Test
    fun `a car that starts again during a call does not wait for the old one`() = scenario(automotive = true) {
        mode(AudioManager.MODE_IN_CALL)
        controller.stop()
        advance(10)
        effects()

        controller.start()
        advance(10)
        mode(AudioManager.MODE_NORMAL)
        advance(1_000)

        assertThat(effects()).doesNotContain("server play")
    }

    private fun scenario(
        playing: Boolean = true,
        grouped: Boolean = false,
        automotive: Boolean = false,
        sink: Int? = null,
        body: Fixture.() -> Unit,
    ) = runTest(dispatcher) {
        val fixture = Fixture(this, grouped, automotive, sink)
        try {
            fixture.begin(playing)
            fixture.body()
        } finally {
            fixture.controller.destroy()
        }
    }

    private inner class Fixture(
        private val test: TestScope,
        grouped: Boolean,
        automotive: Boolean,
        sink: Int?,
    ) {
        private val log = mutableListOf<String>()
        private val modeListeners = mutableListOf<AudioManager.OnModeChangedListener>()
        private val playbackCallbacks = mutableListOf<AudioManager.AudioPlaybackCallback>()
        private val requests = mutableListOf<AudioFocusRequest>()
        private var configs: List<AudioPlaybackConfiguration> = emptyList()
        private var audioMode = AudioManager.MODE_NORMAL
        private var routedType = sink ?: SPEAKER
        private var muted = false
        private var ducked = false
        private var paused = false
        private var routeCallback: () -> Unit = {}
        private val intents = MutableSharedFlow<PlaybackIntent>(extraBufferCapacity = 16)
        private val generation = MutableStateFlow(0L)
        private val streamActive = MutableStateFlow(false)

        var focusAnswer = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        var devices: Array<AudioDeviceInfo> = sink?.let { arrayOf(device(it)) } ?: emptyArray()
        private val self = Player(
            playerId = ME,
            displayName = "Phone",
            state = PlaybackState.IDLE,
            groupChilds = if (grouped) listOf(ME, "kitchen") else emptyList(),
        )
        private val players = MutableStateFlow(listOf(self))
        val selectedPlayer = MutableStateFlow<Player?>(self)

        private val audioManager = mockk<AudioManager>(relaxed = true) {
            every { mode } answers { audioMode }
            every { getDevices(any()) } answers { this@Fixture.devices }
            every { requestAudioFocus(any<AudioFocusRequest>()) } answers {
                requests += firstArg<AudioFocusRequest>()
                log += "focus request"
                focusAnswer
            }
            every { abandonAudioFocusRequest(any()) } answers {
                log += "focus abandon"
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
            every { addOnModeChangedListener(any(), any()) } answers { modeListeners += secondArg<AudioManager.OnModeChangedListener>() }
            every { removeOnModeChangedListener(any()) } answers { modeListeners -= firstArg<AudioManager.OnModeChangedListener>() }
            every { registerAudioPlaybackCallback(any(), any()) } answers { playbackCallbacks += firstArg<AudioManager.AudioPlaybackCallback>() }
            every { unregisterAudioPlaybackCallback(any()) } answers { playbackCallbacks -= firstArg<AudioManager.AudioPlaybackCallback>() }
            every { activePlaybackConfigurations } answers { configs }
        }

        private val context = object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.AUDIO_SERVICE) audioManager else super.getSystemService(name)
        }

        // The controller repeats calls that change nothing, such as a restore at full volume.
        // Only a change of the output's state is an effect.
        private val manager = mockk<SendspinManager>(relaxed = true) {
            every { connectionState } returns MutableStateFlow(SendspinState.STREAMING)
            every { syncState } returns MutableStateFlow(SyncState.SYNCHRONIZED)
            every { serverMetadata } returns MutableStateFlow(null)
            every { audioResourcesActive } returns MutableStateFlow(false)
            every { streamActive } returns this@Fixture.streamActive
            every { streamGeneration } returns generation
            every { isSyncEngineActive } returns grouped
            every { getRoutedDeviceType() } answers { routedType }
            every { getRoutedDeviceProductName() } returns "Headset"
            every { getRoutedDeviceId() } answers { this@Fixture.devices.firstOrNull()?.id }
            every { isMuted } answers { muted }
            every { setOnRoutingChangedCallback(any()) } answers { routeCallback = firstArg() }
            every { setMuted(any()) } answers { if (muted != firstArg<Boolean>()) { muted = firstArg(); log += "mute $muted" } }
            every { pauseAudio() } answers { if (!paused) { paused = true; log += "output pause" } }
            every { resumeAudio() } answers { if (paused) { paused = false; log += "output resume" } }
            every { freezeOutput() } answers { log += "freeze" }
            every { unfreezeOutput() } answers { log += "unfreeze" }
            every { duck() } answers { if (!ducked) { ducked = true; log += "duck" } }
            every { restoreVolume() } answers { if (ducked) { ducked = false; log += "full volume" } }
        }

        // The repository reports each command as an intent, as the real one does.
        private val repository = mockk<PlayerRepository>(relaxed = true) {
            every { players } returns this@Fixture.players
            every { selectedPlayer } returns this@Fixture.selectedPlayer
            every { playbackIntent } returns intents
            every { elapsedTime } returns MutableStateFlow(0.0)
            every { discontinuityCommands } returns MutableSharedFlow()
            coEvery { play(ME) } coAnswers {
                log += "server play"
                intents.emit(PlaybackIntent(ME, willPlay = true))
            }
            coEvery { pause(ME, any()) } coAnswers {
                val cause = secondArg<PlaybackIntentCause>()
                log += "server pause $cause"
                intents.emit(PlaybackIntent(ME, willPlay = false, cause = cause))
            }
        }

        private val settings = mockk<SettingsRepository>(relaxed = true) {
            every { sendspinClockOffsetUs } returns flowOf(0L)
            every { acousticRouteCalibrations } returns flowOf(emptyMap())
            every { outputFineTuneMs } returns flowOf(emptyMap())
            every { sendspinCompressorLevel } returns flowOf(0)
            every { sendspinDither } returns flowOf(false)
            every { serverUrl } returns flowOf("http://ma.test")
        }

        private val wsClient = mockk<MaWebSocketClient>(relaxed = true) {
            every { connectionState } returns MutableStateFlow(mockk<ConnectionState.Connected>(relaxed = true))
        }

        private val connector = mockk<SendspinNoiseConnector>(relaxed = true) {
            coEvery { planStart() } returns SendspinNoiseConnector.StartPlan(ME, null, "server")
        }

        val controller = SendspinAudioController(
            context = context,
            sendspinManager = manager,
            settingsRepository = settings,
            playerRepository = repository,
            wsClient = wsClient,
            volumeCoordinator = mockk<SendspinVolumeCoordinator>(relaxed = true),
            noiseConnector = connector,
            isAutomotive = automotive,
            onMetadataChanged = {},
            onStateChanged = { _, _, _ -> },
            ioDispatcher = dispatcher,
        )

        /** Start the controller, and with [playing] let the server play on this phone. */
        fun begin(playing: Boolean) {
            controller.start()
            // Android reports the devices that are already connected as soon as we register.
            routeCallback()
            advance(10)
            controller.handlePlay()
            if (playing) {
                streamActive.value = true
                generation.value++
                players.value = players.value.map { it.copy(state = PlaybackState.PLAYING) }
            } else {
                controller.handlePause()
            }
            advance(10)
            check(controller.sendspinPlayerId == ME) { "the controller did not start" }
            effects()
        }

        /** The effects since the last call, oldest first. */
        fun effects(): List<String> = log.toList().also { log.clear() }

        fun advance(ms: Long) = test.advanceTimeBy(ms)

        fun focusRequest(): AudioFocusRequest = requests.last()

        fun focus(change: Int) {
            // The getter is hidden from the SDK; Robolectric runs the real class.
            val listener = AudioFocusRequest::class.java.getMethod("getOnAudioFocusChangeListener")
                .invoke(focusRequest()) as AudioManager.OnAudioFocusChangeListener
            listener.onAudioFocusChange(change)
        }

        fun mode(mode: Int) {
            audioMode = mode
            modeListeners.toList().forEach { it.onModeChanged(mode) }
        }

        fun playbackConfigs(vararg usages: Int) {
            configs = usages.map { usage ->
                mockk { every { audioAttributes } returns AudioAttributes.Builder().setUsage(usage).build() }
            }
            playbackCallbacks.toList().forEach { it.onPlaybackConfigChanged(configs.toMutableList()) }
        }

        fun loseSink() {
            devices = emptyArray()
            routedType = SPEAKER
            routeCallback()
        }

        fun connectSink(type: Int) {
            devices = arrayOf(device(type))
            routedType = type
            routeCallback()
        }
    }

    private companion object {
        const val ME = "me"
        const val SPEAKER = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        const val BT = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP

        fun device(type: Int): AudioDeviceInfo = mockk(relaxed = true) {
            every { this@mockk.type } returns type
            every { id } returns 7
            every { address } returns "00:11:22:33:44:55"
            every { productName } returns "Headset"
        }
    }
}
