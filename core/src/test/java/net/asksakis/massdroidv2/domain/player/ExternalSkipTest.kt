package net.asksakis.massdroidv2.domain.player

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.domain.model.MediaType
import org.junit.Test

class ExternalSkipTest {

    @Test
    fun `a missing or unknown stored mode reads as chapter or episode`() {
        assertThat(ExternalSkipMode.fromStored(null)).isEqualTo(ExternalSkipMode.CHAPTER_OR_EPISODE)
        assertThat(ExternalSkipMode.fromStored("SEEK_5")).isEqualTo(ExternalSkipMode.CHAPTER_OR_EPISODE)
        assertThat(ExternalSkipMode.fromStored("SEEK_15")).isEqualTo(ExternalSkipMode.SEEK_15)
    }

    @Test
    fun `only audiobooks and podcast episodes seek`() {
        val types = MediaType.entries.filter {
            externalSkipAction(it, ExternalSkipMode.SEEK_10, true, 50.0, 600.0) is ExternalSkipAction.Seek
        }
        assertThat(types).containsExactly(MediaType.AUDIOBOOK, MediaType.PODCAST_EPISODE)
        assertThat(externalSkipAction(null, ExternalSkipMode.SEEK_10, true, 50.0, 600.0))
            .isEqualTo(ExternalSkipAction.QueueSkip)
    }

    @Test
    fun `chapter or episode never seeks`() {
        assertThat(externalSkipAction(MediaType.PODCAST_EPISODE, ExternalSkipMode.CHAPTER_OR_EPISODE, true, 50.0, 600.0))
            .isEqualTo(ExternalSkipAction.QueueSkip)
        assertThat(externalSeekModeApplies(MediaType.PODCAST_EPISODE, ExternalSkipMode.CHAPTER_OR_EPISODE)).isFalse()
        assertThat(externalSeekModeApplies(MediaType.TRACK, ExternalSkipMode.SEEK_30)).isFalse()
        assertThat(externalSeekModeApplies(MediaType.AUDIOBOOK, ExternalSkipMode.SEEK_15)).isTrue()
    }

    @Test
    fun `a seek back near the start is floored at zero`() {
        assertThat(externalSkipAction(MediaType.PODCAST_EPISODE, ExternalSkipMode.SEEK_30, false, 10.0, 600.0))
            .isEqualTo(ExternalSkipAction.Seek(0.0))
    }

    @Test
    fun `steps add to the base in both directions`() {
        assertThat(externalSkipAction(MediaType.AUDIOBOOK, ExternalSkipMode.SEEK_15, true, 100.0, 600.0))
            .isEqualTo(ExternalSkipAction.Seek(115.0))
        assertThat(externalSkipAction(MediaType.AUDIOBOOK, ExternalSkipMode.SEEK_15, false, 100.0, 600.0))
            .isEqualTo(ExternalSkipAction.Seek(85.0))
    }

    @Test
    fun `with an unknown duration a forward press does nothing and a back press still seeks`() {
        assertThat(externalSkipAction(MediaType.PODCAST_EPISODE, ExternalSkipMode.SEEK_30, true, 100.0, 0.0))
            .isEqualTo(ExternalSkipAction.Ignore)
        assertThat(externalSkipAction(MediaType.PODCAST_EPISODE, ExternalSkipMode.SEEK_30, false, 100.0, 0.0))
            .isEqualTo(ExternalSkipAction.Seek(70.0))
    }

    @Test
    fun `the seek clamp stops short of the end and floors at zero`() {
        assertThat(clampSeekPosition(700.0, durationSeconds = 600.0, endMarginSeconds = 1.0)).isEqualTo(599.0)
        assertThat(clampSeekPosition(-5.0, durationSeconds = 600.0, endMarginSeconds = 1.0)).isEqualTo(0.0)
        assertThat(clampSeekPosition(120.0, durationSeconds = 600.0, endMarginSeconds = 1.0)).isEqualTo(120.0)
    }

    @Test
    fun `with an unknown duration only the floor applies`() {
        assertThat(clampSeekPosition(900.0, durationSeconds = 0.0, endMarginSeconds = 1.0)).isEqualTo(900.0)
        assertThat(clampSeekPosition(-5.0, durationSeconds = 0.0, endMarginSeconds = 1.0)).isEqualTo(0.0)
    }

    @Test
    fun `the quick-skip step follows the seek modes and keeps 30 s for chapter or episode`() {
        assertThat(ExternalSkipMode.entries.associateWith { it.quickSkipSeconds }).containsExactly(
            ExternalSkipMode.CHAPTER_OR_EPISODE, 30,
            ExternalSkipMode.SEEK_10, 10,
            ExternalSkipMode.SEEK_15, 15,
            ExternalSkipMode.SEEK_30, 30,
        )
    }
}
