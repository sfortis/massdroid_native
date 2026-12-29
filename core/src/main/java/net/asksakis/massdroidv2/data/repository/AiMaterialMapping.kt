package net.asksakis.massdroidv2.data.repository

import net.asksakis.massdroidv2.data.database.AI_MATERIAL_CREDIT_SEPARATOR
import net.asksakis.massdroidv2.data.database.AiMaterialRow
import net.asksakis.massdroidv2.data.database.AiPlayedTrackRow
import net.asksakis.massdroidv2.data.database.PlayOrigin
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.ai.ARTIST_NAMES_SEPARATOR
import net.asksakis.massdroidv2.domain.recommendation.ai.MaterialCandidate
import net.asksakis.massdroidv2.domain.recommendation.ai.MaterialPools
import net.asksakis.massdroidv2.domain.recommendation.ai.MaterialSource
import net.asksakis.massdroidv2.domain.recommendation.effectiveTrackScore
import net.asksakis.massdroidv2.domain.recommendation.isFullListen
import net.asksakis.massdroidv2.domain.recommendation.isTrackScoreForgotten
import net.asksakis.massdroidv2.domain.repository.PlayedTrack
import java.util.concurrent.TimeUnit

/** How far back the liked and played sources look, and how old a long-term favourite has to be. */
internal val AI_MATERIAL_WINDOW_MS: Long = TimeUnit.DAYS.toMillis(90)

/**
 * The long-term favourites are drawn from this many of the highest scores, as they stand today.
 * The floor below them is the forgotten threshold ([isTrackScoreForgotten]). The seed floor of
 * the classic engine (0.30) does not fit here: a score untouched for 90 days has faded to about
 * a third, so almost no long-term favourite would pass it.
 */
internal const val AI_MATERIAL_LONG_TERM_POOL = 200

/** The shortest listen that counts as having played a track, the same as for a recorded play. */
internal const val AI_MATERIAL_MIN_LISTEN_MS = 30_000L

/** Which half of the played source a play belongs to. */
internal enum class AiPlayedPool { ORGANIC, UNKNOWN }

/**
 * Whether plays of [origin], the longest of them [listenedMs] of a track [durationSec] long,
 * put the track into the played source, and into which half.
 *
 * - `organic`: the listener picked it, so a listen of 30 s is enough.
 * - `unknown`: only a full listen. Music started from another client is recorded this way, and
 *   so is what autoplay continued with, so more evidence is asked for.
 * - Every other origin, the mix origins included, never counts: a track served by a mix enters
 *   the material only through a like. The stored text is compared as it is, so an origin this
 *   build does not know is left out and not read as `unknown`.
 */
internal fun aiPlayedPoolOf(origin: String?, listenedMs: Long?, durationSec: Double?): AiPlayedPool? = when (origin) {
    PlayOrigin.ORGANIC.stored -> AiPlayedPool.ORGANIC.takeIf { (listenedMs ?: 0L) >= AI_MATERIAL_MIN_LISTEN_MS }
    PlayOrigin.UNKNOWN.stored -> AiPlayedPool.UNKNOWN.takeIf {
        (listenedMs ?: 0L) >= AI_MATERIAL_MIN_LISTEN_MS && isFullListen(listenedMs, durationSec)
    }
    else -> null
}

/**
 * Sorts the rows of the three material queries into the pools of the draw. Scores count as they
 * stand at [nowMs]. A played or long-term track whose score has faded below the forgotten
 * threshold is not evidence of taste any more and is left out; the queries have already left
 * out a score of zero or less. The long-term pool is the [AI_MATERIAL_LONG_TERM_POOL] highest.
 */
internal fun aiMaterialPools(
    liked: List<AiMaterialRow>,
    played: List<AiMaterialRow>,
    longTerm: List<AiMaterialRow>,
    nowMs: Long,
): MaterialPools {
    val organic = mutableListOf<MaterialCandidate>()
    val unknown = mutableListOf<MaterialCandidate>()
    for (row in played) {
        if (row.faded(nowMs)) continue
        when (aiPlayedPoolOf(row.origin, row.listenedMs, row.duration)) {
            AiPlayedPool.ORGANIC -> organic += row.toCandidate(MaterialSource.PLAYED)
            AiPlayedPool.UNKNOWN -> unknown += row.toCandidate(MaterialSource.PLAYED)
            null -> Unit
        }
    }
    return MaterialPools(
        liked = liked.map { it.toCandidate(MaterialSource.LIKED) },
        playedOrganic = organic,
        playedUnknown = unknown,
        longTerm = longTerm.filterNot { it.faded(nowMs) }
            .sortedByDescending { effectiveTrackScore(it.score, it.scoreUpdatedAt, nowMs) }
            .take(AI_MATERIAL_LONG_TERM_POOL)
            .map { it.toCandidate(MaterialSource.LONG_TERM) },
    )
}

private fun AiMaterialRow.faded(nowMs: Long): Boolean =
    score <= 0.0 || isTrackScoreForgotten(score, scoreUpdatedAt, nowMs)

private fun AiMaterialRow.toCandidate(source: MaterialSource) =
    MaterialCandidate(
        trackUri = trackUri,
        title = trackName,
        artist = artistName,
        artistUri = artistUri,
        source = source,
        creditedNames = creditedNames.credits(),
        creditedUris = creditedUris.credits(),
    )

internal fun AiPlayedTrackRow.toPlayedTrack(): PlayedTrack {
    val names = creditedNames.credits().ifEmpty { listOf(artistName) }
    return PlayedTrack(
        track = Track(
            itemId = "",
            provider = "",
            name = trackName,
            uri = trackUri,
            artistNames = names.joinToString(ARTIST_NAMES_SEPARATOR),
            primaryArtistName = artistName,
            artistUri = artistUri,
            artistUris = creditedUris.credits(),
            albumName = albumName.orEmpty(),
            year = albumYear,
        ),
        plays = plays,
        lastPlayedAt = lastPlayedAt,
    )
}

private fun String?.credits(): List<String> =
    this?.split(AI_MATERIAL_CREDIT_SEPARATOR)?.filter { it.isNotBlank() }.orEmpty()
