package net.asksakis.massdroidv2.presentation.playersettings

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import net.asksakis.massdroidv2.data.repository.QueueTogglesCache
import net.asksakis.massdroidv2.domain.model.AutoplayConfig
import net.asksakis.massdroidv2.domain.model.CrossfadeMode
import net.asksakis.massdroidv2.domain.model.FormatOption
import net.asksakis.massdroidv2.domain.model.Player
import net.asksakis.massdroidv2.domain.model.PlayerConfig
import net.asksakis.massdroidv2.domain.model.QueueChoice
import net.asksakis.massdroidv2.domain.model.QueueSettings
import net.asksakis.massdroidv2.domain.model.SendspinAudioFormat
import net.asksakis.massdroidv2.domain.player.QueueToggleActions
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import org.junit.Test
import java.io.IOException

/** What the settings dialog shows and sends, for players of several kinds and server versions. */
class PlayerSettingsEditorTest {

    private val players = mockk<PlayerRepository>(relaxed = true)
    private val music = mockk<MusicRepository>(relaxed = true)
    private val settings = mockk<SettingsRepository>(relaxed = true) {
        every { sendspinClientId } returns flowOf("phone")
    }
    private val autoplay = MutableStateFlow(emptyMap<String, Boolean>())
    private val crossfade = MutableStateFlow(emptyMap<String, Boolean>())
    private val toggles = mockk<QueueTogglesCache>(relaxed = true) {
        every { autoplayStates } returns autoplay
        every { crossfadeStates } returns crossfade
        every { dynamicSources } returns MutableStateFlow(emptyMap())
    }
    private val messages = mutableListOf<String>()

    private val channels = listOf("stereo", "left", "right").map { FormatOption(it, it) }

    /** A Cast speaker that also plays Sendspin, on MA 2.10 or later. */
    private val castConfig = PlayerConfig(
        name = "Kitchen",
        outputChannels = "stereo",
        outputChannelsOptions = channels,
        outputChannelsKey = "spb_a||protocol||output_channels",
        sendspinStaticDelayMs = 120,
        sendspinStaticDelayKey = "spb_a||protocol||sendspin_static_delay",
    )

    private suspend fun TestScope.open(
        config: PlayerConfig?,
        queue: QueueSettings? = null,
        id: String = "p1",
        provider: String = "chromecast",
    ): PlayerSettingsEditor {
        coEvery { players.getPlayerConfig(id) } returns config
        coEvery { music.getQueueSettings(id) } returns queue
        return PlayerSettingsEditor.Factory(players, music, settings, toggles, QueueToggleActions(music, toggles))
            .create(Player(playerId = id, displayName = "Kitchen", provider = provider), this) { messages += it }
            .also { it.load() }
    }

    private fun choice(key: String, value: String) = QueueChoice(key, value)

    @Test
    fun `saving without a change sends nothing`() = runTest {
        open(castConfig).save()
        runCurrent()

        coVerify(exactly = 0) { players.savePlayerConfig(any(), any()) }
        coVerify(exactly = 0) { players.renamePlayer(any(), any()) }
    }

    @Test
    fun `only the changed setting is saved, under the key of its protocol`() = runTest {
        val editor = open(castConfig)
        editor.setOutputChannels("left")
        editor.setName("  Kitchen left ")

        editor.save()
        runCurrent()

        coVerify(exactly = 1) {
            players.savePlayerConfig("p1", mapOf("spb_a||protocol||output_channels" to "left"))
            players.renamePlayer("p1", "Kitchen left")
        }
    }

    @Test
    fun `settings that could not be read are neither shown nor written`() = runTest {
        val editor = open(config = null)
        val shown = editor.state.value

        editor.save()
        runCurrent()

        assertThat(shown).isEqualTo(PlayerSettingsState(name = "Kitchen", loading = false))
        coVerify(exactly = 0) { players.savePlayerConfig(any(), any()) }
    }

    @Test
    fun `a server before 2_10 keeps crossfade and normalization on the player`() = runTest {
        val editor = open(PlayerConfig(crossfadeMode = CrossfadeMode.STANDARD, volumeNormalization = true))
        editor.setCrossfadeMode(CrossfadeMode.SMART)
        editor.setVolumeNormalization(false)

        editor.save()
        runCurrent()

        coVerify {
            players.savePlayerConfig("p1", mapOf("smart_fades_mode" to "smart_crossfade", "volume_normalization" to false))
        }
    }

    @Test
    fun `the codec of another protocol is offered, and not on a Sendspin player`() = runTest {
        val config = PlayerConfig(outputCodecOptions = listOf(FormatOption("FLAC", "flac"), FormatOption("MP3", "mp3")))

        assertThat(open(config, provider = "sonos_s1").state.value.outputCodec?.value).isEqualTo("flac")
        assertThat(open(config, provider = "sendspin").state.value.outputCodec).isNull()
    }

    @Test
    fun `this phone has no server delays and remembers the format it asks for`() = runTest {
        val editor = open(
            castConfig.copy(
                sendspinFormat = "automatic",
                sendspinFormatOptions = listOf(FormatOption("Auto", "automatic"), FormatOption("Opus", "opus:48000:16:2")),
                sendspinFormatKey = "preferred_sendspin_format",
            ),
            id = "phone",
            provider = "sendspin",
        )
        assertThat(editor.state.value.isLocalPlayer).isTrue()
        assertThat(editor.state.value.staticDelayMs).isNull()

        editor.setSendspinFormat("opus:48000:16:2")
        editor.save()
        runCurrent()

        coVerify {
            settings.setSendspinAudioFormat(SendspinAudioFormat.OPUS.name)
            players.savePlayerConfig("phone", mapOf("preferred_sendspin_format" to "opus:48000:16:2"))
        }
    }

    @Test
    fun `a delay that is still moving is sent once, under the key of its protocol`() = runTest {
        val editor = open(castConfig)

        listOf(122, 124, 126).forEach { editor.setStaticDelay(it); advanceTimeBy(100) }
        assertThat(editor.state.value.staticDelayMs).isEqualTo(126)
        advanceTimeBy(300)

        coVerify(exactly = 1) { players.savePlayerConfig(any(), any()) }
        coVerify { players.savePlayerConfig("p1", mapOf("spb_a||protocol||sendspin_static_delay" to 126)) }
    }

    @Test
    fun `a refused delay goes back to the last one the server took`() = runTest {
        val editor = open(castConfig)
        editor.setStaticDelay(130)
        advanceTimeBy(300)
        coEvery { players.savePlayerConfig(any(), any()) } throws IOException("refused")

        editor.setStaticDelay(140)
        advanceTimeBy(300)

        assertThat(editor.state.value.staticDelayMs).isEqualTo(130)
        assertThat(messages).hasSize(1)
    }

    @Test
    fun `a refused queue setting goes back alone`() = runTest {
        val before = QueueSettings(
            crossfadeMode = choice(QueueChoice.KEY_CROSSFADE_MODE, "global"),
            smartShuffle = choice(QueueChoice.KEY_SMART_SHUFFLE, "global"),
        )
        coEvery { music.setQueueConfigValue(any(), QueueChoice.KEY_CROSSFADE_MODE, any()) } returns false
        coEvery { music.setQueueConfigValue(any(), QueueChoice.KEY_SMART_SHUFFLE, any()) } returns true
        val editor = open(castConfig, before)

        editor.setQueueChoice(before.crossfadeMode!!, "smart_crossfade")
        editor.setQueueChoice(before.smartShuffle!!, "enabled")
        runCurrent()

        val queue = editor.state.value.queue!!
        assertThat(queue.crossfadeMode?.value).isEqualTo("global")
        assertThat(queue.smartShuffle?.value).isEqualTo("enabled")
    }

    @Test
    fun `two refused changes of one setting end at what the server holds`() = runTest {
        val before = QueueSettings(volumeNormalization = choice(QueueChoice.KEY_VOLUME_NORMALIZATION, "global"))
        val first = CompletableDeferred<Boolean>()
        coEvery { music.setQueueConfigValue(any(), any(), "enabled") } coAnswers { first.await() }
        coEvery { music.setQueueConfigValue(any(), any(), "disabled") } returns false
        val editor = open(castConfig, before)

        editor.setQueueChoice(before.volumeNormalization!!, "enabled")
        editor.setQueueChoice(editor.state.value.queue!!.volumeNormalization!!, "disabled")
        runCurrent()
        first.complete(false)
        runCurrent()

        assertThat(editor.state.value.queue?.volumeNormalization?.value).isEqualTo("global")
    }

    @Test
    fun `a refused Autoplay source goes back`() = runTest {
        val source = AutoplayConfig(mode = "global")
        coEvery { music.setAutoplayConfig(any(), any(), any()) } returns false
        val editor = open(castConfig, QueueSettings(autoplay = source))

        editor.setAutoplaySource(source, "similar", null)
        assertThat(editor.state.value.queue?.autoplay?.mode).isEqualTo("similar")
        runCurrent()

        assertThat(editor.state.value.queue?.autoplay).isEqualTo(source)
    }

    @Test
    fun `a save that fails is reported`() = runTest {
        val editor = open(castConfig)
        coEvery { players.savePlayerConfig(any(), any()) } throws IOException("gone")
        editor.setOutputChannels("right")

        editor.save()
        runCurrent()

        assertThat(messages.single()).startsWith("Couldn't save the settings")
    }

    @Test
    fun `the switches are those of this player's queue`() = runTest {
        autoplay.value = mapOf("p1" to true, "other" to false)
        crossfade.value = mapOf("other" to true)

        val switches = open(castConfig).queueSwitches.first()

        assertThat(switches).isEqualTo(QueueSwitches(autoplayOn = true, crossfadeOn = null))
    }
}
