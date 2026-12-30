package net.asksakis.massdroidv2.util

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class CatchingTest {

    @Test
    fun `a failure gives the other value`() {
        assertThat(tryOrElse({ it.message }) { throw IOException("gone") }).isEqualTo("gone")
        assertThat(tryOrElse({ "other" }) { "value" }).isEqualTo("value")
    }

    @Test
    fun `a cancellation passes through`() {
        assertThrows(CancellationException::class.java) {
            tryOrElse({ "other" }) { throw CancellationException("stop") }
        }
    }
}
