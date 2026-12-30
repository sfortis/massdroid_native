package net.asksakis.massdroidv2.domain.recommendation

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.domain.model.Track
import org.junit.Test

/**
 * A disliked recording stays out of the genre engine under every uri it has.
 *
 * The seed-track engine already matched rejections by recording identity, but the genre engine
 * (the Smart Mix fallback and the Genre Radio genre path) took only uris, so a second copy of a
 * "Not for me" track, under another provider or library id, came back.
 */
class GenreEngineExclusionTest {

    private val artist = "library://artist/1"

    private fun track(
        id: String,
        name: String,
        uri: String = "deezer://track/$id",
        artists: String = "Zed, Alma",
        firstArtist: String = "",
        artistUris: List<String> = emptyList(),
    ) = Track(
        itemId = id,
        provider = "deezer",
        name = name,
        uri = uri,
        artistNames = artists,
        primaryArtistName = firstArtist,
        artistUri = artistUris.firstOrNull() ?: artist,
        artistUris = artistUris,
    )

    private fun build(
        excludedUris: Set<String> = emptySet(),
        excludedKeys: Set<String> = emptySet(),
        blocked: BlockedArtists = BlockedArtists.NONE,
        tracks: List<Track> = listOf(
            track("1", "Disliked"),
            track("2", "Disliked", uri = "library://track/2"),
            track("3", "Kept"),
        ),
    ): List<Track> = MixEngine().buildTracks(
        mode = MixMode.SmartMix(
            artistScores = emptyList(),
            genreScores = emptyList(),
            genreArtists = emptyMap(),
            recentArtistScoreMap = emptyMap(),
            daypartAffinityByArtist = emptyMap(),
        ),
        artistOrder = listOf(artist),
        tracksByArtist = mapOf(
            artist to tracks
        ),
        excludedArtistUris = emptySet(),
        excludedTrackUris = excludedUris,
        excludedTrackKeys = excludedKeys,
        blockedArtists = blocked,
        favoriteArtistUris = emptySet(),
        favoriteAlbumUris = emptySet(),
        artistBaseScore = { 1.0 },
        target = 3,
        randomSeed = 1L,
    )

    @Test
    fun `the copy of a disliked track under another uri is left out`() {
        val mix = build(
            excludedUris = setOf("deezer://track/1"),
            excludedKeys = setOf(trackIdentityKey("Zed", "Disliked")),
        )

        assertThat(mix.map { it.name }).containsExactly("Kept")
    }

    @Test
    fun `without the identity only the excluded uri is left out`() {
        // The control: the uri set alone is what let the other copy in.
        val mix = build(excludedUris = setOf("deezer://track/1"), excludedKeys = emptySet())

        assertThat(mix.map { it.uri }).doesNotContain("deezer://track/1")
    }

    @Test
    fun `a disliked track by an artist with a comma in the name is left out`() {
        val mix = build(
            excludedKeys = setOf(trackIdentityKey("Tyler, The Creator", "Disliked")),
            tracks = listOf(
                track("1", "Disliked", artists = "Tyler, The Creator", firstArtist = "Tyler, The Creator"),
                track("3", "Kept", artists = "Tyler, The Creator", firstArtist = "Tyler, The Creator"),
            )
        )

        assertThat(mix.map { it.name }).containsExactly("Kept")
    }

    @Test
    fun `a blocked artist is left out under another provider's uri`() {
        val mix = build(
            blocked = BlockedArtists(uris = setOf("library://artist/9"), names = setOf("Étienne Daho")),
            tracks = listOf(
                track("1", "Blocked", artists = "Etienne Daho", artistUris = listOf("spotify--x://artist/abc")),
                track("2", "Guest", artists = "Zed, Etienne Daho", artistUris = listOf(artist, "spotify--x://artist/abc")),
                track("3", "Kept"),
            )
        )

        assertThat(mix.map { it.name }).containsExactly("Kept")
    }
}
