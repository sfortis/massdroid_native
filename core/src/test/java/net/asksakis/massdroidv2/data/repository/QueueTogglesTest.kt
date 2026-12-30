package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import org.junit.Test

/** The queue fields behind the settings toggles, as each server version sends them. */
class QueueTogglesTest {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private fun toggles(payload: String) = json.decodeFromString<QueueToggles>(payload)

    @Test
    fun `MA 2_11 sends the new keys next to the old ones`() {
        val queue = toggles(
            """
            {
              "queue_id": "q", "items": 69, "current_index": 46,
              "autoplay_enabled": true, "dont_stop_the_music_enabled": true,
              "crossfade_enabled": false, "crossfade_available": true, "is_dynamic": true,
              "sources": [
                {"item_id": "3", "provider": "library", "media_type": "album", "name": "Moderat", "uri": "library://album/3"},
                {"item_id": "9", "provider": "library", "media_type": "playlist", "name": "Fresh finds", "uri": "library://playlist/9"}
              ],
              "current_item": {"queue_item_id": "a", "name": "Bad Kingdom"}
            }
            """.trimIndent()
        )

        assertThat(queue.autoplayEnabled).isTrue()
        assertThat(queue.crossfadeEnabled).isFalse()
        assertThat(queue.dynamicSource()).isEqualTo(DynamicQueueSource("Fresh finds"))
    }

    @Test
    fun `two feeds leave the source without a name`() {
        val queue = toggles(
            """
            {"queue_id": "q", "crossfade_enabled": true, "is_dynamic": true, "sources": [
              {"media_type": "radio", "name": "One"}, {"media_type": "playlist", "name": "Two"}
            ]}
            """.trimIndent()
        )

        assertThat(queue.crossfadeEnabled).isTrue()
        assertThat(queue.dynamicSource()).isEqualTo(DynamicQueueSource(null))
    }

    @Test
    fun `a server before MA 2_10 leaves crossfade unknown`() {
        val queue = toggles("""{"queue_id": "q", "dont_stop_the_music_enabled": true, "radio_source": []}""")

        assertThat(queue.autoplayEnabled).isTrue()
        assertThat(queue.crossfadeEnabled).isNull()
        assertThat(queue.dynamicSource()).isNull()
    }
}
