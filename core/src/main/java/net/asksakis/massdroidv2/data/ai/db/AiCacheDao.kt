package net.asksakis.massdroidv2.data.ai.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Dao
abstract class AiCacheDao {

    /** The stored answer, whatever its age. The caller decides with [AiCacheTtl.isFresh] whether it still counts. */
    @Query(
        "SELECT * FROM track_resolution " +
            "WHERE server_id = :serverId AND artist_key = :artistKey AND title_key = :titleKey",
    )
    abstract suspend fun resolution(serverId: String, artistKey: String, titleKey: String): AiTrackResolutionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putResolution(row: AiTrackResolutionEntity)

    @Query("DELETE FROM track_resolution WHERE server_id = :serverId AND artist_key = :artistKey AND title_key = :titleKey")
    abstract suspend fun deleteResolution(serverId: String, artistKey: String, titleKey: String)

    /** Removes found rows created before [foundBefore] and not-found rows created before [notFoundBefore]. */
    @Query(
        "DELETE FROM track_resolution " +
            "WHERE (uri IS NOT NULL AND created_at < :foundBefore) OR (uri IS NULL AND created_at < :notFoundBefore)",
    )
    abstract suspend fun deleteExpiredResolutions(foundBefore: Long, notFoundBefore: Long): Int

    @Query("SELECT * FROM mix_log WHERE server_id = :serverId ORDER BY created_at DESC, id DESC LIMIT :limit")
    abstract suspend fun recentMixes(serverId: String, limit: Int): List<AiMixLogEntity>

    /** Adds [row] and keeps only the newest [keep] rows of its server. */
    @Transaction
    open suspend fun logMix(row: AiMixLogEntity, keep: Int = MIX_LOG_ROWS_PER_SERVER) {
        insertMix(row)
        trimMixLog(row.serverId, keep)
    }

    @Insert
    protected abstract suspend fun insertMix(row: AiMixLogEntity)

    @Query(
        "DELETE FROM mix_log WHERE server_id = :serverId AND id NOT IN (" +
            "SELECT id FROM mix_log WHERE server_id = :serverId ORDER BY created_at DESC, id DESC LIMIT :keep)",
    )
    protected abstract suspend fun trimMixLog(serverId: String, keep: Int)

    @Query("DELETE FROM track_resolution")
    protected abstract suspend fun clearResolutions()

    @Query("DELETE FROM mix_log")
    protected abstract suspend fun clearMixLog()

    /** Empties the database, for the "reset recommendations" controls. */
    @Transaction
    open suspend fun clearAll() {
        clearResolutions()
        clearMixLog()
    }

    companion object {
        const val MIX_LOG_ROWS_PER_SERVER = 50
    }
}
