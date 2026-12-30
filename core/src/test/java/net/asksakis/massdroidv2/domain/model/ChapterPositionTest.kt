package net.asksakis.massdroidv2.domain.model

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The queue, the player, the car timeline and the next and previous keys all ask this one question. */
class ChapterPositionTest {

    private val chapters = listOf(
        Chapter(position = 1, name = "One", start = 2.0),
        Chapter(position = 2, name = "Two", start = 60.0),
        Chapter(position = 3, name = "Three", start = 120.5),
    )

    @Test
    fun `a position inside a chapter names that chapter`() {
        assertThat(chapters.indexAt(59.0)).isEqualTo(0)
        assertThat(chapters.indexAt(90.0)).isEqualTo(1)
        assertThat(chapters.indexAt(9_999.0)).isEqualTo(2)
    }

    @Test
    fun `a boundary belongs to the chapter that starts there`() {
        assertThat(chapters.indexAt(60.0)).isEqualTo(1)
        // A seek to 120.5 can be reported a fraction of a millisecond short.
        assertThat(chapters.indexAt(120.4995)).isEqualTo(2)
        assertThat(chapters.indexAt(120.4)).isEqualTo(1)
    }

    @Test
    fun `a position before the first chapter counts as the first`() {
        assertThat(chapters.indexAt(0.0)).isEqualTo(0)
    }

    @Test
    fun `an item without chapters has none`() {
        assertThat(emptyList<Chapter>().indexAt(10.0)).isEqualTo(-1)
    }
}
