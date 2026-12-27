package net.asksakis.massdroidv2.domain.feedback

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.QueueItem
import net.asksakis.massdroidv2.domain.model.QueueState
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import org.junit.Test

/** The like of the phone and the TV player: one press, one favorite, one learning signal. */
class TrackLikerTest {

    private val smartListening = mockk<SmartListeningRepository>(relaxed = true)
    private val music = mockk<MusicRepository>(relaxed = true)
    private val queue = MutableStateFlow<QueueState?>(null)
    private val player = mockk<PlayerRepository>(relaxed = true) { every { queueState } returns queue }
    private val liker = TrackLiker(smartListening, music, player)

    private val track = track("1")

    private fun track(id: String) = Track(
        itemId = id,
        provider = "library",
        name = "Monster in Paradise",
        uri = "library://track/$id",
        artistNames = "Gunship, Dave Lombardo",
        artistItemId = "10",
        artistUri = "library://artist/10"
    )

    private fun playing(track: Track) {
        queue.value = mockk {
            every { currentItem } returns mockk<QueueItem> { every { this@mockk.track } returns track }
        }
    }

    @Test
    fun `a like is saved on the server and learned for the first artist`() = runBlocking<Unit> {
        liker.setLiked(track, liked = true)

        verify { player.updateCurrentTrackFavorite(true) }
        coVerify { music.setFavorite(track.uri, MediaType.TRACK, "1", true) }
        coVerify { smartListening.recordLike(track, listOf("library://artist/10" to "Gunship")) }
    }

    @Test
    fun `a like that could not be saved is taken off the heart`() = runBlocking<Unit> {
        playing(track)
        coEvery { music.setFavorite(any(), any(), any(), any()) } throws IllegalStateException("refused")

        val failure = runCatching { liker.setLiked(track, liked = true) }.exceptionOrNull()

        assertThat(failure).hasMessageThat().isEqualTo("refused")
        verify { player.updateCurrentTrackFavorite(false) }
        coVerify(exactly = 0) { smartListening.recordLike(any(), any()) }
    }

    @Test
    fun `a failed like does not touch the heart of the next track`() = runBlocking<Unit> {
        playing(track("2"))
        coEvery { music.setFavorite(any(), any(), any(), any()) } throws IllegalStateException("refused")

        runCatching { liker.setLiked(track, liked = true) }

        verify(exactly = 0) { player.updateCurrentTrackFavorite(false) }
    }

    @Test
    fun `leaving the player during the save does not lose the learning signal`() = runBlocking<Unit> {
        val saving = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<Unit>()
        coEvery { music.setFavorite(any(), any(), any(), any()) } coAnswers {
            saving.complete(Unit)
            saved.await()
        }

        val press = launch { liker.setLiked(track, liked = true) }
        saving.await()
        press.cancel()
        saved.complete(Unit)
        press.join()

        coVerify { smartListening.recordLike(track, any()) }
        verify(exactly = 0) { player.updateCurrentTrackFavorite(false) }
    }
}
