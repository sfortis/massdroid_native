package net.asksakis.massdroidv2.domain.info

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TextEntitiesTest {

    @Test
    fun `an ampersand escaped several times becomes one ampersand`() {
        assertThat(decodeTextEntities("Bigo &amp;amp; Twigetti")).isEqualTo("Bigo & Twigetti")
        assertThat(decodeTextEntities("Bigo &amp;amp;amp; Twigetti")).isEqualTo("Bigo & Twigetti")
    }

    @Test
    fun `quotes and spaces are decoded, also under an escaped ampersand`() {
        assertThat(decodeTextEntities("&quot;Haze&quot;&nbsp;isn&#39;t &amp;quot;new&amp;quot;"))
            .isEqualTo("\"Haze\" isn't \"new\"")
    }

    @Test
    fun `plain text keeps its ampersands`() {
        assertThat(decodeTextEntities("Nick Cave & The Bad Seeds, R&B; soul")).isEqualTo("Nick Cave & The Bad Seeds, R&B; soul")
    }
}
