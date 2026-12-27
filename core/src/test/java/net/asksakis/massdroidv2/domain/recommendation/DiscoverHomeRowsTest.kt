package net.asksakis.massdroidv2.domain.recommendation

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.Playlist
import net.asksakis.massdroidv2.domain.model.RecommendationFolder
import net.asksakis.massdroidv2.domain.model.RecommendationItems
import net.asksakis.massdroidv2.domain.model.Track
import org.junit.Test
import net.asksakis.massdroidv2.domain.model.BrowseItem
import net.asksakis.massdroidv2.domain.model.HomeItemTap
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.homeTap

/**
 * The MA user's home rows join the app's own sections. Before this the app fetched items for
 * three rows only, so on MA 2.10 the home screen showed almost nothing of what the official
 * app shows (r/homeassistant, 2026-11-01).
 */
class DiscoverHomeRowsTest {

    private val builder = DiscoverSectionBuilder()

    private fun albums(prefix: String) =
        (1..3).map { Album(itemId = "$prefix$it", provider = "p", name = "$prefix $it", uri = "$prefix$it") }

    private fun tracks(prefix: String) =
        (1..3).map { Track(itemId = "$prefix$it", provider = "p", name = "$prefix $it", uri = "$prefix$it") }

    private fun row(id: String, name: String, provider: String = "recommendations", items: RecommendationItems) =
        RecommendationFolder(itemId = id, name = name, provider = provider, items = items, uri = "library://folder/$id")

    private fun titles(sections: List<DiscoverSection>) = sections.map { it.title }

    private fun item(type: String, id: String) =
        BrowseItem(itemId = id, provider = "library", name = "$type $id", uri = "library://$type/$id", mediaType = type)

    private fun build(homeRows: List<RecommendationFolder>, serverFolders: List<RecommendationFolder> = emptyList()) =
        builder.buildSections(
            serverFolders = serverFolders,
            suggestedArtists = emptyList(),
            suggestedAlbums = emptyList(),
            genreItems = emptyList(),
            bllGenreScores = emptyList(),
            homeRows = homeRows
        )

    @Test
    fun `home rows are drawn in the user's order`() {
        val sections = build(
            listOf(
                row("recently_added_albums", "Recently added albums", items = RecommendationItems(albums = albums("a"))),
                row("recently_played", "Recently played", items = RecommendationItems(tracks = tracks("t")))
            )
        )
        assertThat(titles(sections)).containsExactly("Recently added albums", "Recently played").inOrder()
    }

    @Test
    fun `two rows with one name stay apart by provider`() {
        val sections = build(
            listOf(
                row("recently_played", "Recently played", items = RecommendationItems(tracks = tracks("a"))),
                row("rp", "Recently played", provider = "spotify--x1", items = RecommendationItems(tracks = tracks("b")))
            )
        )
        assertThat(titles(sections)).containsExactly("Recently played", "Recently played · Spotify").inOrder()
    }

    @Test
    fun `three rows with one name from one provider still get distinct titles`() {
        val sections = build(
            listOf(
                row("recently_played", "Recently played", items = RecommendationItems(tracks = tracks("a"))),
                row("rp1", "Recently played", provider = "spotify--x1", items = RecommendationItems(tracks = tracks("b"))),
                row("rp2", "Recently played", provider = "spotify--x2", items = RecommendationItems(tracks = tracks("c")))
            )
        )
        assertThat(titles(sections))
            .containsExactly("Recently played", "Recently played · Spotify", "Recently played · Spotify 2").inOrder()
    }

    @Test
    fun `the live favorites row is not drawn twice, and an empty row is left out`() {
        val sections = build(
            listOf(
                row("recent_favorite_tracks", "Recently favorited tracks", items = RecommendationItems(tracks = tracks("f"))),
                row("in_progress", "In progress", items = RecommendationItems())
            )
        )
        assertThat(titles(sections)).doesNotContain("Recently favorited tracks")
        assertThat(titles(sections)).doesNotContain("In progress")
    }

    @Test
    fun `the server's smart playlists row is not drawn beside the app's own`() {
        val smart = listOf(Playlist(itemId = "p1", provider = "library", name = "Mine", uri = "library://playlist/p1"))
        val sections = builder.buildSections(
            serverFolders = emptyList(),
            suggestedArtists = emptyList(),
            suggestedAlbums = emptyList(),
            genreItems = emptyList(),
            bllGenreScores = emptyList(),
            smartPlaylists = smart,
            homeRows = listOf(
                row("smart_playlists", "Smart Playlists", "smart_playlist", RecommendationItems(playlists = smart))
            )
        )
        assertThat(titles(sections)).containsExactly("Smart Playlists")
    }

    @Test
    fun `the explore fallback stays away when the user shows the random row`() {
        val random = row("random_albums", "Random albums", items = RecommendationItems(albums = albums("r")))
        val withRow = build(homeRows = listOf(random), serverFolders = listOf(random))
        val withoutRow = build(homeRows = emptyList(), serverFolders = listOf(random))
        assertThat(titles(withRow)).containsExactly("Random albums")
        assertThat(titles(withoutRow)).containsExactly("Explore Albums")
    }

    @Test
    fun `a radio row shows from one station`() {
        val stations = listOf(item("radio", "1"))
        val sections = build(listOf(row("favorite_radio", "Favorite radio", items = RecommendationItems(all = stations))))
        assertThat(sections).containsExactly(DiscoverSection.BrowseSection("Favorite radio", stations))
    }

    @Test
    fun `an in progress row with one episode and one audiobook shows both`() {
        val spoken = listOf(item("podcast_episode", "1"), item("audiobook", "2"))
        val sections = build(listOf(row("in_progress", "In progress", items = RecommendationItems(all = spoken))))
        assertThat(sections).containsExactly(DiscoverSection.BrowseSection("In progress", spoken))
    }

    @Test
    fun `a row with several types keeps every item in the server's order`() {
        val mixed = listOf(item("track", "t1"), item("album", "a1"), item("podcast", "p1"), item("track", "t2"))
        val items = RecommendationItems(tracks = tracks("t").take(2), albums = albums("a").take(1), all = mixed)
        val sections = build(listOf(row("recently_played", "Recently played", items = items)))
        assertThat(sections).containsExactly(DiscoverSection.BrowseSection("Recently played", mixed))
    }

    @Test
    fun `one music type with a station beside it becomes a mixed row`() {
        val all = listOf(item("album", "a1"), item("radio", "1"))
        val items = RecommendationItems(albums = albums("a").take(1), all = all)
        val sections = build(listOf(row("provider_row", "For you", items = items)))
        assertThat(sections).containsExactly(DiscoverSection.BrowseSection("For you", all))
    }

    @Test
    fun `a row of one music type keeps its own section, from one item`() {
        val items = RecommendationItems(albums = albums("a").take(1), all = listOf(item("album", "a1")))
        val sections = build(listOf(row("random_albums", "Random albums", items = items)))
        assertThat(sections).containsExactly(DiscoverSection.AlbumSection("Random albums", items.albums))
    }

    @Test
    fun `a type without a page on the screen plays, and a genre starts its radio`() {
        val pages = setOf(MediaType.ALBUM)
        assertThat(item("album", "1").homeTap(pages)).isEqualTo(HomeItemTap.OPEN)
        assertThat(item("podcast", "1").homeTap(pages)).isEqualTo(HomeItemTap.PLAY)
        assertThat(item("radio", "1").homeTap(pages)).isEqualTo(HomeItemTap.PLAY)
        assertThat(item("genre", "1").homeTap(pages)).isEqualTo(HomeItemTap.GENRE_RADIO)
    }
}
