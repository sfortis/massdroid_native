package net.asksakis.massdroidv2.util

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class DueCheckTest {

    @Test
    fun `work is due the first time and once the interval has passed`() {
        assertThat(isDue(last = null, now = 5_000, intervalMs = 1_000)).isTrue()
        assertThat(isDue(last = 4_001, now = 5_000, intervalMs = 1_000)).isFalse()
        assertThat(isDue(last = 4_000, now = 5_000, intervalMs = 1_000)).isTrue()
    }

    @Test
    fun `a clock that was set back does not hold the work off`() {
        assertThat(isDue(last = 9_000, now = 5_000, intervalMs = 1_000)).isTrue()
    }
}
