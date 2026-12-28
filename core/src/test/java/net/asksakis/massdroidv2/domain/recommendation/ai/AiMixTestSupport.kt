package net.asksakis.massdroidv2.domain.recommendation.ai

import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.BlockedArtists
import net.asksakis.massdroidv2.domain.recommendation.SeedTrackMixGenerator

internal fun mixTrack(artist: String, title: String, uri: String = "library://track/$artist/$title") =
    Track(itemId = "1", provider = "library", name = title, uri = uri, artistNames = artist, primaryArtistName = artist)

internal fun recency(
    excludedKeys: Set<String> = emptySet(),
    recentUris: Set<String> = emptySet(),
    blockedNames: List<String> = emptyList(),
) = SeedTrackMixGenerator.Recency(
    excludedTrackUris = emptySet(),
    excludedTrackKeys = excludedKeys,
    recentArtistWindows = emptyList(),
    recentMixTrackUris = recentUris,
    blockedArtists = BlockedArtists(emptySet(), blockedNames),
)

internal fun materialTrack(name: String, source: MaterialSource = MaterialSource.LIKED) =
    MaterialTrack("Own $name", "Song $name", source, "library://track/own-$name", "library://artist/own-$name")
