package net.asksakis.massdroidv2.domain.recommendation.ai

import net.asksakis.massdroidv2.data.ai.db.AiCacheDao
import net.asksakis.massdroidv2.domain.recommendation.BlockedArtists
import net.asksakis.massdroidv2.domain.recommendation.normalizeArtistKey
import net.asksakis.massdroidv2.domain.recommendation.trackIdentityKey
import net.asksakis.massdroidv2.domain.repository.MixExcludedTracks
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import javax.inject.Inject
import kotlin.random.Random

/** The prompt lists at most this many unwanted artists. */
internal const val MATERIAL_MAX_DISLIKED = 10

/** The prompt names the last few AI mixes, so the next one goes somewhere else. */
internal const val MATERIAL_RECENT_MIXES = 5

/**
 * Collects what the AI Smart Mix prompt is built from. It reads only the local databases and
 * makes no network call. The result may hold fewer than [MATERIAL_MIN_TRACKS] tracks; the caller
 * decides what to do then.
 */
class AiMixMaterialBuilder @Inject constructor(
    private val playHistoryRepository: PlayHistoryRepository,
    private val smartListeningRepository: SmartListeningRepository,
    private val aiCacheDao: AiCacheDao,
) {
    /**
     * [serverId] is the Music Assistant server the mix is built for. The recent mixes are read
     * for that server only; with no known server none are read, because a mix log row must
     * never be attributed to the wrong server. [extraLiked] are tracks the listener marked as
     * favorites on the server, for a history too thin to fill the material; they pass the same
     * exclusions as the local ones.
     */
    suspend fun build(
        serverId: String?,
        nowMs: Long,
        random: Random,
        extraLiked: List<MaterialCandidate> = emptyList(),
    ): AiMixMaterial {
        val blockedList = smartListeningRepository.getBlockedArtists()
        val blocked = BlockedArtists(
            uris = smartListeningRepository.getBlockedArtistUris(),
            names = blockedList.mapNotNull { it.artistName },
        )
        val excluded = smartListeningRepository.getMixExcludedTracks()
        fun List<MaterialCandidate>.allowed() = filter { !it.isExcluded(excluded) && !it.isBlocked(blocked) }

        val pools = playHistoryRepository.getAiMaterialPools(nowMs)
        val tracks = drawMaterial(
            MaterialPools(
                liked = (pools.liked + extraLiked).allowed(),
                playedOrganic = pools.playedOrganic.allowed(),
                playedUnknown = pools.playedUnknown.allowed(),
                longTerm = pools.longTerm.allowed(),
            ),
            random,
        )

        val blockedNames = blockedList.sortedByDescending { it.blockedAt }.mapNotNull { it.artistName }
        // One rejected track does not make its artist unwanted while the sample itself shows
        // tracks of that artist the listener likes. Blocked artists are never in the sample.
        val sampleArtists = tracks.mapTo(HashSet()) { normalizeArtistKey(it.artist) }
        val notForMe = playHistoryRepository.getRecentlyDislikedArtistNames(MATERIAL_MAX_DISLIKED)
            .filter { normalizeArtistKey(it) !in sampleArtists }
        // Described mixes are read on top of the plain ones, so a few of them in a row do not
        // empty the list of directions a plain mix avoids. They count only among the newest.
        val rows = serverId?.takeIf { it.isNotBlank() }
            ?.let { aiCacheDao.recentMixes(it, MATERIAL_RECENT_MIXES * 2) }
            .orEmpty()
        var plain = 0
        val recent = rows.filterIndexed { index, row -> if (row.described) index < MATERIAL_RECENT_MIXES else plain++ < MATERIAL_RECENT_MIXES }
            .map { RecentAiMix(theme = it.theme, artists = it.artists, tracks = it.tracks, described = it.described) }

        return AiMixMaterial(
            tracks = tracks,
            dislikedArtists = dislikedNames(blockedNames, notForMe),
            recentMixes = recent,
        )
    }
}

/**
 * Whether the track, or the same recording under another uri, is kept out of mixes. The same
 * song is stored under several uris, so a "Not for me" given to one of them has to hold for all.
 */
private fun MaterialCandidate.isExcluded(excluded: MixExcludedTracks): Boolean =
    trackUri in excluded.uris ||
        (excluded.keys.isNotEmpty() && trackIdentityKey(artist, title).takeIf { it.isNotBlank() } in excluded.keys)

/** Whether any artist the track credits is blocked, not only the one it is listed under. */
private fun MaterialCandidate.isBlocked(blocked: BlockedArtists): Boolean =
    blocked.blocksArtist(artistUri, artist) ||
        creditedNames.any { blocked.blocksArtist(null, it) } ||
        creditedUris.any { blocked.blocksArtist(it, "") }

/**
 * The unwanted artists for the prompt: blocked artists first, then the artists of the most
 * recent "Not for me" tracks, each name once, at most [MATERIAL_MAX_DISLIKED].
 */
internal fun dislikedNames(blocked: List<String>, notForMe: List<String>): List<String> {
    val seen = HashSet<String>()
    return (blocked + notForMe)
        .map { it.trim() }
        .filter { name -> normalizeArtistKey(name).let { it.isNotEmpty() && seen.add(it) } }
        .take(MATERIAL_MAX_DISLIKED)
}
