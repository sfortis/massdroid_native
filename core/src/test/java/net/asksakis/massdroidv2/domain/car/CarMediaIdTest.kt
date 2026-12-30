package net.asksakis.massdroidv2.domain.car

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.domain.car.CarMediaId.Kind
import org.junit.Test

/** The host sends back only the id of a row, so every id has to read back as what it was. */
class CarMediaIdTest {

    private val filePath = "Music/AC|DC/Back in Black #1?.flac"

    @Test
    fun `every kind of id reads back`() {
        val ids = CarMediaId.Folder.entries + listOf(
            CarMediaId.SmartMix,
            CarMediaId.ServerFolder("filesystem_smb--x://folder/A & B|C/Ελληνικά 100%"),
            CarMediaId.Item(Kind.ARTIST, "deezer--abc", "1201"),
            CarMediaId.Item(Kind.ALBUM, "library", "77"),
            CarMediaId.Item(Kind.PLAYLIST, "builtin", "all_favorite_tracks"),
            CarMediaId.Item(Kind.DYNAMIC_PLAYLIST, "library", "3"),
            CarMediaId.Item(Kind.TRACK, "filesystem_local", filePath),
            CarMediaId.ContainerTrack("library://album/77", "spotify://track/abc"),
            CarMediaId.ContainerTrack("filesystem_local://album/$filePath", "filesystem_local://track/$filePath"),
            CarMediaId.FeedTrack("deezer://playlist/flow", "deezer://track/5"),
            CarMediaId.Direct("library://audiobook/12"),
            CarMediaId.Direct("builtin://radio/https://radio.example/live?a=1|2|3"),
        )

        for (id in ids) assertThat(CarMediaId.parse(id.text)).isEqualTo(id)
    }

    @Test
    fun `a genre keeps the name its provider gave it`() {
        for (name in listOf("R&B/Soul", "Hip Hop | Rap", "Drum & Bass: 100%", "Ρεμπέτικο", "browse|x", "a://b")) {
            assertThat(CarMediaId.parse(CarMediaId.Genre(name).text)).isEqualTo(CarMediaId.Genre(name))
            assertThat(CarMediaId.parse(CarMediaId.GenreRadio(name).text)).isEqualTo(CarMediaId.GenreRadio(name))
        }
    }

    @Test
    fun `a dynamic playlist is a playlist for the server`() {
        assertThat(CarMediaId.Item(Kind.DYNAMIC_PLAYLIST, "library", "3").uri).isEqualTo("library://playlist/3")
        assertThat(CarMediaId.Item(Kind.TRACK, "library", "5").uri).isEqualTo("library://track/5")
    }

    @Test
    fun `anything else is not an id`() {
        for (text in listOf("", "nothing", "artist|deezer", "album||77", "artist|deezer| ", "ctrack|library://album/77", "browse|%zz")) {
            assertThat(CarMediaId.parse(text)).isNull()
        }
    }
}
