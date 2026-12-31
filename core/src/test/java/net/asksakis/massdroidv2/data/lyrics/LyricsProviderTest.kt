package net.asksakis.massdroidv2.data.lyrics

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import net.asksakis.massdroidv2.data.lyrics.LyricsProvider.LyricsContent
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.data.websocket.MaCommands
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Track
import org.junit.Test

class LyricsProviderTest {

    private var server = "home"
    private val ws = mockk<MaWebSocketClient> {
        every { serverInfo } answers { mockk { every { serverId } returns server } }
        coEvery { sendCommand(MaCommands.Music.TRACKS_GET, any(), any(), any()) } returns buildJsonObject { }
    }
    private val provider = LyricsProvider(ws)

    private fun track(id: String, type: MediaType = MediaType.TRACK, lyrics: String? = null) = Track(
        itemId = id, provider = "library", name = id, uri = "library://track/$id", mediaType = type, lyrics = lyrics
    )

    private fun serverHas(text: String?) {
        coEvery { ws.sendCommand(MaCommands.Metadata.GET_TRACK_LYRICS, any(), any(), any()) } returns
            buildJsonArray { add(text); add(JsonNull) }
    }

    private fun requests(count: Int) =
        coVerify(exactly = count) { ws.sendCommand(MaCommands.Metadata.GET_TRACK_LYRICS, any(), any(), any()) }

    private fun TestScope.follow(tracks: MutableStateFlow<Track?>, retries: MutableStateFlow<Int> = MutableStateFlow(0)) =
        mutableListOf<LyricsState>().also { seen ->
            backgroundScope.launch { provider.follow(tracks, retries).collect { seen += it } }
        }

    private fun TestScope.settle(ms: Long = 10_000) {
        testScheduler.advanceTimeBy(ms)
        testScheduler.runCurrent()
    }

    @Test
    fun `a new track is asked for once and remembered`() = runTest {
        serverHas("la la la")
        val tracks = MutableStateFlow<Track?>(track("a"))
        val seen = follow(tracks)
        settle()
        val ready = LyricsState.Ready(LyricsContent.Plain("la la la"))
        assertThat(seen).containsExactly(LyricsState.Pending, LyricsState.Loading, ready).inOrder()

        tracks.value = null
        settle()
        tracks.value = track("a")
        settle()

        assertThat(seen.last()).isEqualTo(ready)
        requests(1)
    }

    @Test
    fun `skipping through tracks asks for nothing but the last one`() = runTest {
        serverHas(null)
        val tracks = MutableStateFlow<Track?>(track("a"))
        val seen = follow(tracks)
        listOf("b", "c", "d").forEach {
            settle(ms = 100)
            tracks.value = track(it)
        }
        settle()

        requests(1)
        assertThat(seen.last()).isEqualTo(LyricsState.Unavailable)
    }

    @Test
    fun `lyrics that came with the track and an audiobook need no request`() = runTest {
        val tracks = MutableStateFlow<Track?>(track("a", lyrics = "own words"))
        val seen = follow(tracks)
        settle()
        assertThat(seen).containsExactly(LyricsState.Ready(LyricsContent.Plain("own words")))

        for (type in listOf(MediaType.AUDIOBOOK, MediaType.RADIO, MediaType.PODCAST_EPISODE)) {
            tracks.value = track(type.apiValue, type = type)
            settle()
            assertThat(seen.last()).isEqualTo(LyricsState.Unavailable)
        }
        requests(0)
        coVerify(exactly = 0) { ws.sendCommand(MaCommands.Music.TRACKS_GET, any(), any(), any()) }
    }

    @Test
    fun `a failure is not remembered and a retry asks again`() = runTest {
        coEvery { ws.sendCommand(MaCommands.Metadata.GET_TRACK_LYRICS, any(), any(), any()) } throws
            MaApiException("no answer", MaApiException.TIMEOUT_CODE)
        val retries = MutableStateFlow(0)
        val seen = follow(MutableStateFlow(track("a")), retries)
        settle()
        assertThat(seen.last()).isEqualTo(LyricsState.Failed)

        serverHas("la la la")
        retries.value = 1
        settle()

        assertThat(seen.last()).isInstanceOf(LyricsState.Ready::class.java)
    }

    /** Every server numbers its library from 1, so a uri alone names two songs. */
    @Test
    fun `an answer of one server is not used on another`() = runTest {
        serverHas("la la la")
        val tracks = MutableStateFlow<Track?>(track("a"))
        follow(tracks)
        settle()

        server = "cabin"
        tracks.value = null
        settle()
        tracks.value = track("a")
        settle()

        requests(2)
    }
}
