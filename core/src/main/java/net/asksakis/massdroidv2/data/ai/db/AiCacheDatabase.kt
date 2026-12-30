package net.asksakis.massdroidv2.data.ai.db

import androidx.room.ColumnInfo
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * What the MA search answered for one track the model named. [uri] is null when MA has no such
 * track, which is cached too, for a shorter time (see [AiCacheTtl]). The keys are the normalized
 * artist and title; MA ids are local to one server, hence [serverId]. A found row also keeps the
 * names and uris of every artist the server credits, so a cached answer is the same track as a
 * fresh one: a block of any credited artist applies to it, and the mix log holds the server's
 * spelling. [artistName] is the primary artist and [artistNames] the whole credit, joined as the
 * server model joins it.
 */
@Entity(tableName = "track_resolution", primaryKeys = ["server_id", "artist_key", "title_key"])
data class AiTrackResolutionEntity(
    @ColumnInfo(name = "server_id") val serverId: String,
    @ColumnInfo(name = "artist_key") val artistKey: String,
    @ColumnInfo(name = "title_key") val titleKey: String,
    @ColumnInfo(name = "uri") val uri: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "artist_uri") val artistUri: String? = null,
    @ColumnInfo(name = "artist_name") val artistName: String? = null,
    @ColumnInfo(name = "title") val title: String? = null,
    @ColumnInfo(name = "artist_names") val artistNames: String? = null,
    @ColumnInfo(name = "artist_uris") val artistUris: List<String> = emptyList(),
    /** The other spelling of the title that was searched as well, flattened like [titleKey], or null. */
    @ColumnInfo(name = "alt_title_key") val altTitleKey: String? = null,
    /** The versionCode of the app that wrote the row. A not-found row of another version is not used. */
    @ColumnInfo(name = "app_version") val appVersion: Long = 0,
    /** The length of the track in seconds, for a mix that is asked to play for a given time. */
    @ColumnInfo(name = "duration") val duration: Double? = null,
)

/** One AI mix: what was asked of which model and what came back. Feeds the recent-theme list and diagnostics. */
@Entity(tableName = "mix_log", indices = [Index("server_id", "created_at")])
data class AiMixLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "server_id") val serverId: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "model") val model: String,
    @ColumnInfo(name = "theme") val theme: String?,
    @ColumnInfo(name = "artists") val artists: List<String>,
    @ColumnInfo(name = "uris") val uris: List<String>,
    @ColumnInfo(name = "call_ms") val callMs: Long,
    /** The title the model gave the mix, which the listener saw. */
    @ColumnInfo(name = "name") val name: String? = null,
    /** The tracks as "Artist - Title", in queue order, for the prompt of a described mix. */
    @ColumnInfo(name = "tracks") val tracks: List<String> = emptyList(),
    /** True for a mix the listener described. */
    @ColumnInfo(name = "described") val described: Boolean = false,
)

/** Stores a list of strings as JSON text. Text that cannot be read comes back as an empty list. */
class AiCacheConverters {
    @TypeConverter
    fun fromList(value: List<String>): String = Json.encodeToString(STRINGS, value)

    @TypeConverter
    fun toList(value: String): List<String> = try {
        Json.decodeFromString(STRINGS, value)
    } catch (_: SerializationException) {
        emptyList()
    }

    private companion object {
        val STRINGS = ListSerializer(String.serializer())
    }
}

/**
 * The AI Smart Mix caches, in a file of their own. Everything in it can be rebuilt, so a schema
 * change drops and recreates it and no migration is ever written, and the file lives outside
 * backup. The main database is not involved.
 */
@Database(
    entities = [AiTrackResolutionEntity::class, AiMixLogEntity::class],
    version = 7,
    exportSchema = false,
)
@TypeConverters(AiCacheConverters::class)
abstract class AiCacheDatabase : RoomDatabase() {
    abstract fun aiCacheDao(): AiCacheDao

    companion object {
        const val FILE_NAME = "ai_cache.db"
    }
}
