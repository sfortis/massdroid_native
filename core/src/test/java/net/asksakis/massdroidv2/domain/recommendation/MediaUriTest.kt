package net.asksakis.massdroidv2.domain.recommendation

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The app reads an item uri the way Music Assistant's `parse_uri` does. */
class MediaUriTest {

    @Test
    fun `library and streaming uris`() {
        assertThat(MediaUri.parse("library://artist/59")).isEqualTo(MediaUri("library", "artist", "59"))
        assertThat(MediaUri.parse(" spotify--ab12://track/7xYz ")).isEqualTo(MediaUri("spotify--ab12", "track", "7xYz"))
    }

    @Test
    fun `a filesystem id is the whole path`() {
        assertThat(MediaUri.parse("filesystem_smb--x://track/Pop/Abba/Gold/01 Waterloo.flac")?.itemId)
            .isEqualTo("Pop/Abba/Gold/01 Waterloo.flac")
        assertThat(MediaUri.parse("filesystem_local://album/Pop/Abba/Gold")?.itemId).isEqualTo("Pop/Abba/Gold")
        assertThat(MediaUri.parse("filesystem_nfs://artist/Pop/Abba")?.itemId).isEqualTo("Pop/Abba")
    }

    @Test
    fun `a hash and a question mark belong to the id`() {
        assertThat(MediaUri.parse("filesystem_local://track/Who #1/What?.flac")?.itemId).isEqualTo("Who #1/What?.flac")
        assertThat(MediaUri.parse("builtin://radio/http://host/stream?id=7"))
            .isEqualTo(MediaUri("builtin", "radio", "http://host/stream?id=7"))
    }

    @Test
    fun `an incomplete uri has no parts`() {
        for (uri in listOf(null, "", "59", "library://", "library://artist", "library://artist/", "://artist/1")) {
            assertThat(MediaUri.parse(uri)).isNull()
        }
    }
}
