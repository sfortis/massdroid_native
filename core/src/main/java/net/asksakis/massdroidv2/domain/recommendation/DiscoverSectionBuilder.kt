package net.asksakis.massdroidv2.domain.recommendation

import androidx.annotation.VisibleForTesting
import net.asksakis.massdroidv2.domain.model.Album
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.model.BrowseItem
import net.asksakis.massdroidv2.domain.model.GenreItem
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Playlist
import net.asksakis.massdroidv2.domain.model.RecommendationFolder
import net.asksakis.massdroidv2.domain.model.RecommendationItems
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.GenreScore
import kotlinx.serialization.Serializable
import javax.inject.Inject
import javax.inject.Singleton

// @Serializable so the rendered Discover screen can be persisted by DiscoverCache
// (closed-polymorphism sealed hierarchy; kotlinx tags each subclass automatically).
@Serializable
sealed class DiscoverSection {
    abstract val title: String

    @Serializable
    data class ArtistSection(override val title: String, val artists: List<Artist>) : DiscoverSection()
    @Serializable
    data class AlbumSection(override val title: String, val albums: List<Album>) : DiscoverSection()
    @Serializable
    data class PlaylistSection(override val title: String, val playlists: List<Playlist>) : DiscoverSection()
    @Serializable
    data class TrackSection(override val title: String, val tracks: List<Track>) : DiscoverSection()
    @Serializable
    data class GenreRadioSection(override val title: String, val genres: List<GenreItem>) : DiscoverSection()

    /** A home row with radio stations, audiobooks, podcasts or genres, or with several types. */
    @Serializable
    data class BrowseSection(override val title: String, val items: List<BrowseItem>) : DiscoverSection()
}

private const val MIN_SECTION_ITEMS = 3
private val IGNORED_FOLDERS = setOf("in_progress", "favorite_radio", "favorite_playlists")

/**
 * Rows the app draws as its own live sections, so a home row with the same content is skipped
 * and the home rows settings offer no switch for it.
 */
val APP_DRAWN_ROWS = setOf("recent_favorite_tracks", "recent_favorite_albums", "smart_playlists")

/** The types with a section of their own; a home row with any other type is a [DiscoverSection.BrowseSection]. */
private val OWN_SECTION_TYPES = setOf(MediaType.ARTIST, MediaType.ALBUM, MediaType.TRACK, MediaType.PLAYLIST)

/**
 * Providers of Music Assistant's own folders (recently favorited, random albums and artists).
 * MA 2.10 serves them from its "recommendations" provider; the app's local favorite albums folder,
 * and the servers this was first written against, use "library". Matching only "library" dropped
 * every server folder on 2.10, so Recent Favorite Tracks and the Explore rows never appeared.
 */
private val BUILT_IN_FOLDER_PROVIDERS = setOf("library", "recommendations")

@Singleton
class DiscoverSectionBuilder @Inject constructor() {

    fun buildSections(
        serverFolders: List<RecommendationFolder>,
        suggestedArtists: List<Artist>,
        suggestedAlbums: List<Album>,
        genreItems: List<GenreItem>,
        bllGenreScores: List<GenreScore>,
        smartPlaylists: List<Playlist> = emptyList(),
        homeRows: List<RecommendationFolder> = emptyList()
    ): List<DiscoverSection> {
        val sections = mutableListOf<DiscoverSection>()

        val filtered = serverFolders.filter { it.itemId !in IGNORED_FOLDERS }
        val libraryFolders = filtered.filter { it.provider in BUILT_IN_FOLDER_PROVIDERS }
            .associateBy { it.itemId }

        // 1. Genre Radio (BLL-weighted, top 10)
        val sortedGenres = if (bllGenreScores.isNotEmpty()) {
            // Tiles may carry a provider spelling and scores the stored one.
            val scoreMap = bllGenreScores.associate { genreKey(it.genre) to it.score }
            genreItems.sortedByDescending { scoreMap[genreKey(it.name)] ?: 0.0 }
        } else {
            genreItems
        }.take(10)
        if (sortedGenres.size >= MIN_SECTION_ITEMS) {
            sections.add(DiscoverSection.GenreRadioSection("Genre Radio", sortedGenres))
        }

        // 2. Smart Playlists. Shown from one upwards, unlike the sections below it: a
        // playlist the listener built themselves is worth a row on its own, while a
        // suggestion list of one says nothing.
        if (smartPlaylists.isNotEmpty()) {
            sections.add(DiscoverSection.PlaylistSection("Smart Playlists", smartPlaylists))
        }

        // 3. Albums You Might Like (BLL+MMR)
        if (suggestedAlbums.size >= MIN_SECTION_ITEMS) {
            sections.add(DiscoverSection.AlbumSection("Albums You Might Like", suggestedAlbums))
        }

        // 4. Artists You Might Like (BLL+MMR)
        if (suggestedArtists.size >= MIN_SECTION_ITEMS) {
            sections.add(DiscoverSection.ArtistSection("Artists You Might Like", suggestedArtists))
        }

        // 5. Recent Favorite Albums (from server)
        libraryFolders["recent_favorite_albums"]?.let { folder ->
            folderToSection(folder, titleOverride = "Recent Favorite Albums")?.let { sections.add(it) }
        }

        // 6. Recent Favorite Tracks
        libraryFolders["recent_favorite_tracks"]?.let { folder ->
            if (folder.items.tracks.size >= MIN_SECTION_ITEMS) {
                sections.add(DiscoverSection.TrackSection("Recent Favorite Tracks", folder.items.tracks))
            }
        }

        // 7. The MA user's own home rows, in their order. The rows that are already live
        // sections above are not drawn twice.
        val homeRowIds = homeRows.map { it.itemId }.toSet()
        val usedTitles = sections.map { it.title }.toMutableSet()
        homeRows.filterNot { it.itemId in APP_DRAWN_ROWS }.forEach { folder ->
            val title = uniqueTitle(folder, usedTitles)
            homeRowSection(title, folder.items)?.let {
                sections.add(it)
                usedTitles += title
            }
        }

        // 8. Random fallbacks (if few sections so far), unless the user shows those rows already
        if (sections.size < MIN_SECTION_ITEMS) {
            libraryFolders["random_albums"]?.takeIf { it.itemId !in homeRowIds }?.let { folder ->
                if (folder.items.albums.size >= MIN_SECTION_ITEMS) {
                    sections.add(DiscoverSection.AlbumSection("Explore Albums", folder.items.albums))
                }
            }
            libraryFolders["random_artists"]?.takeIf { it.itemId !in homeRowIds }?.let { folder ->
                if (folder.items.artists.size >= MIN_SECTION_ITEMS) {
                    sections.add(DiscoverSection.ArtistSection("Explore Artists", folder.items.artists))
                }
            }
        }

        return sections
    }

    /**
     * The row's own name, or, when another section already has that name, the name with the
     * provider after it, so two providers' "Recently played" rows stay apart (the home screen
     * keys its sections by title).
     */
    private fun uniqueTitle(folder: RecommendationFolder, used: Set<String>): String {
        if (folder.name !in used) return folder.name
        val source = folder.provider.substringBefore("--").replaceFirstChar { it.uppercase() }
        val withSource = "${folder.name} · $source"
        if (withSource !in used) return withSource
        // Two instances of one provider, or one provider with two rows of one name.
        return generateSequence(2) { it + 1 }.map { "$withSource $it" }.first { it !in used }
    }

    /**
     * The section of a row the MA user switched on. One item is enough, because the user asked
     * for the row. A row of artists, albums, tracks or playlists alone keeps its own section, and
     * every other row keeps all its items in the server's order.
     */
    private fun homeRowSection(title: String, items: RecommendationItems): DiscoverSection? {
        val ofOneType = listOfNotNull(
            items.artists.takeIf { it.isNotEmpty() }?.let { DiscoverSection.ArtistSection(title, it) },
            items.albums.takeIf { it.isNotEmpty() }?.let { DiscoverSection.AlbumSection(title, it) },
            items.tracks.takeIf { it.isNotEmpty() }?.let { DiscoverSection.TrackSection(title, it) },
            items.playlists.takeIf { it.isNotEmpty() }?.let { DiscoverSection.PlaylistSection(title, it) }
        )
        val hasOtherTypes = items.all.any { MediaType.fromApi(it.mediaType) !in OWN_SECTION_TYPES }
        return when {
            ofOneType.size == 1 && !hasOtherTypes -> ofOneType.single()
            items.all.isNotEmpty() -> DiscoverSection.BrowseSection(title, items.all)
            else -> null
        }
    }

    @VisibleForTesting
    internal fun folderToSection(
        folder: RecommendationFolder,
        titleOverride: String? = null
    ): DiscoverSection? {
        val title = titleOverride ?: folder.name
        val items = folder.items

        // Pick the dominant media type
        return when {
            items.playlists.size >= MIN_SECTION_ITEMS ->
                DiscoverSection.PlaylistSection(title, items.playlists)
            items.albums.size >= MIN_SECTION_ITEMS ->
                DiscoverSection.AlbumSection(title, items.albums)
            items.artists.size >= MIN_SECTION_ITEMS ->
                DiscoverSection.ArtistSection(title, items.artists)
            items.tracks.size >= MIN_SECTION_ITEMS ->
                DiscoverSection.TrackSection(title, items.tracks)
            // A mixed folder whose total reaches MIN_SECTION_ITEMS but whose
            // largest single type does NOT cannot form a valid section: the UI
            // only has single-type sections, so emitting one here would show a
            // sub-minimum card (e.g. 2 albums + 2 artists -> a 2-album section).
            // Skip it instead (this was the <MIN_SECTION_ITEMS invariant bug).
            else -> null
        }
    }
}
