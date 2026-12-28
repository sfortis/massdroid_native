package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.data.database.PlayOrigin
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.PlayerRepository.QueueFilterMode
import net.asksakis.massdroidv2.domain.recommendation.trackIdentityKey
import org.junit.Test

/**
 * After a reconnect a queue keeps its mix mode only while it still plays the list the app sent.
 *
 * The match has to accept another copy of a sent track, because the server may play a different
 * version of a requested uri, and has to refuse anything else, because another client may have
 * replaced the queue while the app was away.
 */
class GeneratedQueueContentTest {

    private val content = GeneratedQueueContent.of(
        listOf(
            Track(itemId = "1", provider = "deezer", name = "The Curse", uri = "deezer://track/1", artistNames = "Diary of Dreams"),
            Track(itemId = "2", provider = "deezer", name = "Sleep", uri = "deezer://track/2", artistNames = "Second Still, Guest"),
        )
    )

    @Test
    fun `a track the app sent is recognised by its uri`() {
        assertThat(content.holds("deezer://track/2", "")).isTrue()
    }

    @Test
    fun `another copy of a sent track is recognised by its recording`() {
        assertThat(content.holds("library://track/77", trackIdentityKey("Diary of Dreams", "The Curse"))).isTrue()
    }

    @Test
    fun `a track the app did not send means the queue was replaced`() {
        assertThat(content.holds("library://track/9", trackIdentityKey("Someone Else", "Own Album Track"))).isFalse()
    }

    @Test
    fun `a track with no identity is judged on its uri alone`() {
        assertThat(content.holds("library://track/9", "")).isFalse()
    }

    @Test
    fun `a list that grew holds its first tracks and the added ones`() {
        val added = Track(itemId = "3", provider = "deezer", name = "Later", uri = "deezer://track/3", artistNames = "Third Act")
        val grown = content.plus(listOf(added))
        assertThat(grown.holds("deezer://track/3", "")).isTrue()
        assertThat(grown.holds("library://track/80", trackIdentityKey("Third Act", "Later"))).isTrue()
        assertThat(grown.holds("deezer://track/1", "")).isTrue()
        assertThat(content.holds("deezer://track/3", "")).isFalse()
    }

    @Test
    fun `each queue mode is recorded as its own origin, and an unseen mode as unknown`() {
        assertThat(playOriginOf(QueueFilterMode.NORMAL)).isEqualTo(PlayOrigin.ORGANIC)
        assertThat(playOriginOf(QueueFilterMode.SMART_GENERATED)).isEqualTo(PlayOrigin.SMART_MIX)
        assertThat(playOriginOf(QueueFilterMode.RADIO_SMART)).isEqualTo(PlayOrigin.GENRE_RADIO)
        assertThat(playOriginOf(QueueFilterMode.AI_GENERATED)).isEqualTo(PlayOrigin.AI_MIX)
        assertThat(playOriginOf(null)).isEqualTo(PlayOrigin.UNKNOWN)
        assertThat(QueueFilterMode.entries).hasSize(4)
    }

    @Test
    fun `an unconfirmed list becomes playing only when one of its tracks is the current item`() {
        val unconfirmed = GeneratedQueuePlayback.UNCONFIRMED
        assertThat(nextGeneratedPlayback(unconfirmed, hasItems = true, currentItemHeld = true)).isEqualTo(GeneratedQueuePlayback.PLAYING)
        assertThat(nextGeneratedPlayback(unconfirmed, hasItems = true, currentItemHeld = false)).isEqualTo(unconfirmed)
        assertThat(nextGeneratedPlayback(unconfirmed, hasItems = true, currentItemHeld = null)).isEqualTo(unconfirmed)
        assertThat(nextGeneratedPlayback(unconfirmed, hasItems = false, currentItemHeld = null)).isEqualTo(unconfirmed)
    }

    @Test
    fun `a playing list is lost by an empty queue or a foreign current item, not by a missing one`() {
        val playing = GeneratedQueuePlayback.PLAYING
        assertThat(nextGeneratedPlayback(playing, hasItems = true, currentItemHeld = true)).isEqualTo(playing)
        assertThat(nextGeneratedPlayback(playing, hasItems = true, currentItemHeld = null)).isEqualTo(playing)
        assertThat(nextGeneratedPlayback(playing, hasItems = true, currentItemHeld = false)).isEqualTo(GeneratedQueuePlayback.LOST)
        assertThat(nextGeneratedPlayback(playing, hasItems = false, currentItemHeld = null)).isEqualTo(GeneratedQueuePlayback.LOST)
    }

    @Test
    fun `a lost list stays lost`() {
        val lost = GeneratedQueuePlayback.LOST
        assertThat(nextGeneratedPlayback(lost, hasItems = true, currentItemHeld = true)).isEqualTo(lost)
    }

    @Test
    fun `the recording key of a sent track uses its first credited artist, comma and all`() {
        val sent = GeneratedQueueContent.of(
            listOf(
                Track(
                    itemId = "9", provider = "library", name = "September", uri = "library://track/9",
                    artistNames = "Earth, Wind & Fire, Guest", primaryArtistName = "Earth, Wind & Fire",
                ),
            ),
        )
        assertThat(sent.holds("tidal://track/1", trackIdentityKey("Earth, Wind & Fire", "September"))).isTrue()
        assertThat(sent.holds("tidal://track/1", trackIdentityKey("Earth", "September"))).isFalse()
    }
}
