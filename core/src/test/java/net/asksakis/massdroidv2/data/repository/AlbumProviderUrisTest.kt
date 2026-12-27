package net.asksakis.massdroidv2.data.repository

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import net.asksakis.massdroidv2.data.image.ImageUrlResolver
import net.asksakis.massdroidv2.data.websocket.MaCommands
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import org.junit.Test

/**
 * A library album carries the uri of each provider mapping, so the artist pages can tell that
 * the same album in a provider's discography is already shown (#97).
 */
class AlbumProviderUrisTest {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    // The shape of one item of artist_albums(library) on Music Assistant 2.11, cut to what is read.
    private val libraryAlbum = """
        [{
          "item_id": "159", "provider": "library", "name": "Orion", "media_type": "album",
          "uri": "library://album/159",
          "provider_mappings": [
            {"item_id": "12972646", "provider_domain": "deezer", "provider_instance": "deezer--GWnPbDSt", "available": true},
            {"item_id": "", "provider_domain": "filesystem_local", "provider_instance": "filesystem_local--x", "available": true}
          ]
        }]
    """.trimIndent()

    private fun repository(): MusicRepositoryImpl {
        val ws = mockk<MaWebSocketClient>()
        every { ws.serverSchemaVersion() } returns 65
        every { ws.events } returns MutableSharedFlow()
        coEvery { ws.sendCommand(MaCommands.Music.ARTIST_ALBUMS, any(), any(), any(), any()) } returns
            json.parseToJsonElement(libraryAlbum)
        return MusicRepositoryImpl(
            wsClient = ws,
            imageResolver = mockk<ImageUrlResolver>(relaxed = true),
            json = json,
            playerRepository = dagger.Lazy { mockk<PlayerRepository>(relaxed = true) }
        )
    }

    @Test
    fun `a library album lists the provider uri of each mapping that has an item id`() = runTest {
        val album = repository().getArtistAlbums("768", "library").single()

        assertThat(album.uri).isEqualTo("library://album/159")
        assertThat(album.providerUris).containsExactly("deezer--GWnPbDSt://album/12972646")
    }
}
