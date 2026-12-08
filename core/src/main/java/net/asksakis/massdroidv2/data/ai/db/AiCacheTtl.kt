package net.asksakis.massdroidv2.data.ai.db

import java.util.concurrent.TimeUnit

/**
 * How long a track resolution counts. A found track is kept 30 days. A "not found" is kept only
 * 3 days, because the track may be added to a provider's catalogue or to the library soon after.
 */
object AiCacheTtl {
    val FOUND_TTL_MS: Long = TimeUnit.DAYS.toMillis(30)
    val NOT_FOUND_TTL_MS: Long = TimeUnit.DAYS.toMillis(3)

    /**
     * Whether [row] still counts at [nowMs]. A row stamped in the future, which a clock change
     * can leave behind, does not count: its real age is unknown.
     */
    fun isFresh(row: AiTrackResolutionEntity, nowMs: Long): Boolean {
        val ttl = if (row.uri != null) FOUND_TTL_MS else NOT_FOUND_TTL_MS
        return nowMs - row.createdAt in 0..ttl
    }

    /** Found rows created before this are expired, for [AiCacheDao.deleteExpiredResolutions]. */
    fun foundCutoff(nowMs: Long): Long = nowMs - FOUND_TTL_MS

    /** Not-found rows created before this are expired. */
    fun notFoundCutoff(nowMs: Long): Long = nowMs - NOT_FOUND_TTL_MS
}
