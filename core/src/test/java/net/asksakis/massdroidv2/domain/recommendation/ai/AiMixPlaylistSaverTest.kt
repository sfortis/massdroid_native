package net.asksakis.massdroidv2.domain.recommendation.ai

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.asksakis.massdroidv2.data.websocket.MaApiException
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Playlist
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

class AiMixPlaylistSaverTest {

    private val music = mockk<MusicRepository>()
    private val saver = AiMixPlaylistSaver(music)
    private val today = LocalDate.of(2026, 12, 18)
    private val uris = listOf("u/1", "u/2", "u/3")

    /** A refusal: the server answered and did not take the call. */
    private val refused = MaApiException("bad item", 400)

    private fun playlist(name: String) = Playlist(itemId = "7", provider = "library", name = name, uri = "library://playlist/7")

    private fun existing(vararg names: String) {
        coEvery { music.getPlaylists(any(), any(), any(), any(), any(), any()) } returns names.map(::playlist)
    }

    @Before
    fun setUp() {
        existing()
        coEvery { music.createPlaylist(any()) } answers { playlist(firstArg()) }
        coEvery { music.addTracksToPlaylist(any(), any()) } returns Unit
        coEvery { music.removeFromLibrary(any(), any(), any()) } returns Unit
        every { music.serverId() } returns "s1"
    }

    private fun save(name: String = "Night Drive", tracks: List<String> = uris) = runBlocking { saver.save(name, tracks, today) }

    @Test
    fun `the mix is saved under its name with one call, in queue order`() {
        assertEquals(AiMixSaveResult.Saved("Night Drive", 3, 3), save())

        coVerifyOrder {
            music.createPlaylist("Night Drive")
            music.addTracksToPlaylist(playlist("Night Drive"), uris)
        }
        coVerify(exactly = 1) { music.addTracksToPlaylist(any(), any()) }
    }

    @Test
    fun `a name that exists gets the date, and a counter when the dated name exists too`() {
        existing("night drive", "Night Drive Sessions")
        assertEquals(AiMixSaveResult.Saved("Night Drive 2026-12-18", 3, 3), save())

        existing("Night Drive", "NIGHT DRIVE 2026-12-18")
        assertEquals(AiMixSaveResult.Saved("Night Drive 2026-12-18 (2)", 3, 3), save())

        existing("Night Drive Sessions")
        assertEquals("a longer name is another name", AiMixSaveResult.Saved("Night Drive", 3, 3), save())
    }

    @Test
    fun `a list the server refuses is added track by track, and a refused track is skipped`() {
        coEvery { music.addTracksToPlaylist(any(), uris) } throws refused
        coEvery { music.addTracksToPlaylist(any(), listOf("u/2")) } throws refused

        assertEquals(AiMixSaveResult.Saved("Night Drive", 2, 3), save())

        coVerifyOrder {
            music.addTracksToPlaylist(any(), uris)
            music.addTracksToPlaylist(any(), listOf("u/1"))
            music.addTracksToPlaylist(any(), listOf("u/2"))
            music.addTracksToPlaylist(any(), listOf("u/3"))
        }
    }

    @Test
    fun `a call with no answer is not sent again`() {
        coEvery { music.addTracksToPlaylist(any(), any()) } throws MaApiException("timed out", MaApiException.TIMEOUT_CODE)

        assertEquals(AiMixSaveResult.Saved("Night Drive", 3, 3, confirmed = false), save())
        coVerify(exactly = 1) { music.addTracksToPlaylist(any(), any()) }
    }

    @Test
    fun `when no track is taken the empty playlist is removed`() {
        coEvery { music.addTracksToPlaylist(any(), any()) } throws refused

        assertEquals(AiMixSaveResult.NothingSaved("Night Drive", emptyPlaylistLeft = false), save())
        coVerify(exactly = 1) { music.removeFromLibrary(MediaType.PLAYLIST, "library://playlist/7", "7") }
    }

    @Test
    fun `an empty playlist that cannot be removed is reported`() {
        coEvery { music.addTracksToPlaylist(any(), any()) } throws refused
        coEvery { music.removeFromLibrary(any(), any(), any()) } throws refused

        assertEquals(AiMixSaveResult.NothingSaved("Night Drive", emptyPlaylistLeft = true), save())
    }

    @Test
    fun `a playlist that cannot be created writes nothing`() {
        coEvery { music.createPlaylist(any()) } throws refused

        assertEquals(AiMixSaveResult.NotCreated, save())
        coVerify(exactly = 0) { music.addTracksToPlaylist(any(), any()) }
    }

    @Test
    fun `a blank name or an empty mix saves nothing`() {
        assertEquals(AiMixSaveResult.NotCreated, save(name = "  "))
        assertEquals(AiMixSaveResult.NotCreated, save(tracks = emptyList()))
        coVerify(exactly = 0) { music.createPlaylist(any()) }
    }

    @Test
    fun `a playlist list that cannot be read keeps the name`() {
        coEvery { music.getPlaylists(any(), any(), any(), any(), any(), any()) } throws refused

        assertEquals(AiMixSaveResult.Saved("Night Drive", 3, 3), save())
    }

    @Test
    fun `a caller that is cancelled while the tracks are added does not stop the save`() = runBlocking {
        val adding = kotlinx.coroutines.CompletableDeferred<Unit>()
        val added = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { music.addTracksToPlaylist(any(), any()) } coAnswers {
            adding.complete(Unit)
            kotlinx.coroutines.delay(200)
            added.complete(Unit)
        }
        val caller = launch(kotlinx.coroutines.Dispatchers.Default) { saver.save("Night Drive", uris, today) }

        adding.await()
        caller.cancel()
        kotlinx.coroutines.withTimeout(5_000) { added.await() }

        coVerify(exactly = 1) { music.addTracksToPlaylist(playlist("Night Drive"), uris) }
        coVerify(exactly = 0) { music.removeFromLibrary(any(), any(), any()) }
    }

    @Test
    fun `in the one by one pass a call with no answer ends the pass`() {
        coEvery { music.addTracksToPlaylist(any(), uris) } throws refused
        coEvery { music.addTracksToPlaylist(any(), listOf("u/1")) } throws MaApiException("timed out", MaApiException.TIMEOUT_CODE)

        assertEquals(AiMixSaveResult.Saved("Night Drive", 1, 3, confirmed = false), save())
        coVerify(exactly = 0) { music.addTracksToPlaylist(any(), listOf("u/2")) }
    }

    @Test
    fun `a creation with no answer is reported as one that may exist`() {
        coEvery { music.createPlaylist(any()) } throws MaApiException("timed out", MaApiException.TIMEOUT_CODE)
        assertEquals(AiMixSaveResult.NoAnswer, save())

        coEvery { music.createPlaylist(any()) } throws refused
        assertEquals(AiMixSaveResult.NotCreated, save())
    }

    @Test
    fun `a second save while one runs is refused`() = runBlocking {
        val adding = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { music.addTracksToPlaylist(any(), any()) } coAnswers {
            adding.complete(Unit)
            release.await()
        }
        val first = async(kotlinx.coroutines.Dispatchers.Default) { saver.save("Night Drive", uris, today) }
        kotlinx.coroutines.withTimeout(5_000) { adding.await() }

        assertEquals(AiMixSaveResult.Busy, saver.save("Night Drive", uris, today))
        release.complete(Unit)
        assertEquals(AiMixSaveResult.Saved("Night Drive", 3, 3), first.await())
        assertEquals(AiMixSaveResult.Saved("Night Drive", 3, 3), saver.save("Night Drive", uris, today))
    }

    @Test
    fun `a switch to another server stops the one by one pass`() {
        var server = "s1"
        every { music.serverId() } answers { server }
        coEvery { music.addTracksToPlaylist(any(), uris) } throws refused
        coEvery { music.addTracksToPlaylist(any(), listOf("u/1")) } answers { server = "s2" }

        assertEquals(AiMixSaveResult.Saved("Night Drive", 1, 3, confirmed = false), save())
        coVerify(exactly = 0) { music.addTracksToPlaylist(any(), listOf("u/2")) }
    }

    @Test
    fun `a switch to another server before the tracks are added sends no add`() {
        var server = "s1"
        every { music.serverId() } answers { server }
        coEvery { music.createPlaylist(any()) } answers { server = "s2"; playlist(firstArg()) }

        assertEquals(AiMixSaveResult.NothingSaved("Night Drive", emptyPlaylistLeft = true), save())
        coVerify(exactly = 0) { music.addTracksToPlaylist(any(), any()) }
        coVerify(exactly = 0) { music.removeFromLibrary(any(), any(), any()) }
    }
}
