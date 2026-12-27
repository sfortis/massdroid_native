package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.model.RecommendationFolder
import net.asksakis.massdroidv2.domain.model.RecommendationItems
import org.junit.Test

/** What `music/recommendations/items` answers against what a home row keeps (#99). */
class HomeRowItemsTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private fun item(type: String, id: String, extra: String = "") =
        """{"item_id":"$id","provider":"library","name":"$type $id","media_type":"$type","uri":"library://$type/$id"$extra}"""

    private suspend fun itemsOf(vararg items: String): RecommendationItems {
        val client = mockk<MaWebSocketClient>(relaxed = true) {
            coEvery { sendCommand(any(), any(), any(), any(), any()) } returns
                json.parseToJsonElement(items.joinToString(",", "[", "]"))
        }
        val repository = MusicRepositoryImpl(
            wsClient = client,
            imageResolver = mockk(relaxed = true),
            json = json,
            playerRepository = mockk(relaxed = true)
        )
        return repository.getRecommendationItems(
            RecommendationFolder("in_progress", "In progress", "recommendations", RecommendationItems())
        )
    }

    @Test
    fun `every type the app can show is kept in the server's order, once`() = runTest {
        val items = itemsOf(
            item("podcast_episode", "1"),
            item("audiobook", "2", ""","is_playable":true"""),
            item("radio", "3"),
            item("podcast_episode", "1"),
            item("track", "4")
        )
        assertThat(items.all.map { it.uri }).containsExactly(
            "library://podcast_episode/1", "library://audiobook/2", "library://radio/3", "library://track/4"
        ).inOrder()
        assertThat(items.tracks).hasSize(1)
    }

    @Test
    fun `folders, unplayable items and unknown types are left out`() = runTest {
        val items = itemsOf(
            item("folder", "1"),
            item("radio", "2", ""","is_playable":false"""),
            item("sound_effect", "3")
        )
        assertThat(items.isEmpty).isTrue()
    }

    @Test
    fun `a dynamic playlist stays dynamic`() = runTest {
        val items = itemsOf(item("playlist", "1", ""","is_dynamic":true"""), item("radio", "2"))
        assertThat(items.all.first().isDynamic).isTrue()
    }
}
