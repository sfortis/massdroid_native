package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.serialization.json.Json
import net.asksakis.massdroidv2.data.websocket.ServerMediaItem
import net.asksakis.massdroidv2.data.websocket.ServerQueue
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import org.junit.Test

/** Every track of the app comes from one mapping, so the queue knows as much as the library. */
class ServerTrackMappingTest {

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    private val item = """
        {"item_id":"7","provider":"library","name":"See You Again","uri":"library://track/7",
         "media_type":"track","duration":180,
         "artists":[
           {"item_id":"1","provider":"library","name":"Tyler, The Creator","uri":"library://artist/1","media_type":"artist"},
           {"item_id":"Pop/Guest #1","provider":"filesystem_smb","name":"Guest","uri":"filesystem_smb://artist/Pop/Guest #1","media_type":"artist"}
         ]}
    """.trimIndent()

    @Test
    fun `the first artist keeps a name with a comma`() {
        val track = json.decodeFromString<ServerMediaItem>(item).toDomainTrack(imageUrl = "cover")

        assertThat(track.artistNames).isEqualTo("Tyler, The Creator, Guest")
        assertThat(trackFirstArtistName(track)).isEqualTo("Tyler, The Creator")
        assertThat(track.artistUris)
            .containsExactly("library://artist/1", "filesystem_smb://artist/Pop/Guest #1").inOrder()
        assertThat(track.imageUrl).isEqualTo("cover")
    }

    @Test
    fun `the playing track of the queue keeps it too`() {
        val queue = json.decodeFromString<ServerQueue>(
            """{"queue_id":"q","current_item":{"queue_item_id":"i","name":"x","media_item":$item}}"""
        )

        val track = queue.toDomain(mockk(relaxed = true)).currentItem?.track

        assertThat(track?.let(::trackFirstArtistName)).isEqualTo("Tyler, The Creator")
    }

    @Test
    fun `a track stored without the name falls back to the text before the comma`() {
        val track = json.decodeFromString<ServerMediaItem>(item).toDomainTrack(null).copy(primaryArtistName = "", artistNames = "Main, Guest")

        assertThat(trackFirstArtistName(track)).isEqualTo("Main")
    }
}
