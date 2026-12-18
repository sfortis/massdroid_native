package net.asksakis.massdroidv2.data.websocket

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class CommandMessage(
    val command: String,
    @SerialName("message_id") val messageId: String,
    val args: JsonObject? = null
)

@Serializable
data class ServerInfo(
    @SerialName("server_id") val serverId: String,
    @SerialName("server_version") val serverVersion: String,
    @SerialName("schema_version") val schemaVersion: Int,
    @SerialName("base_url") val baseUrl: String
)

@Serializable
data class ServerEvent(
    val event: String,
    @SerialName("object_id") val objectId: String? = null,
    val data: JsonElement? = null
)

/**
 * Which kind of item a media event is about, lowercased, or null when it does not say.
 *
 * The server puts it at the top of the payload for some events and inside a nested
 * `media_item` for others, so both are tried. A caller that cannot tell which kind changed
 * has to assume the worst and refresh everything, which is why this is worth reading.
 */
fun ServerEvent.mediaType(): String? {
    val root = data as? JsonObject ?: return null
    (root["media_type"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?.let { return it.lowercase() }
    val nested = (root["media_item"] as? JsonObject)?.get("media_type") as? JsonPrimitive
    return nested?.contentOrNull?.takeIf { it.isNotBlank() }?.lowercase()
}

@Serializable
data class ServerPlayer(
    @SerialName("player_id") val playerId: String,
    val provider: String = "",
    val type: String = "player",
    val available: Boolean = true,
    val enabled: Boolean = true,
    @SerialName("display_name") val displayName: String = "",
    val name: String = "",
    @SerialName("playback_state") val state: String = "idle",
    val powered: Boolean = true,
    @SerialName("volume_level") val volumeLevel: Int = 0,
    @SerialName("group_volume") val groupVolume: Int? = null,
    @SerialName("volume_muted") val volumeMuted: Boolean = false,
    @SerialName("active_source") val activeSource: String? = null,
    @SerialName("active_group") val activeGroup: String? = null,
    @SerialName("synced_to") val syncedTo: String? = null,
    /** The members of a group or of a sync leader. MA 2.11.0 sends only this key. */
    @SerialName("group_members") val groupMembers: List<String>? = null,
    /** The older name of [groupMembers]. MA 2.10 sends both, and 2.11.0 removed this one. */
    @SerialName("group_childs") val legacyGroupChilds: List<String>? = null,
    @SerialName("static_group_members") val staticGroupMembers: List<String> = emptyList(),
    @SerialName("supported_features") val supportedFeatures: List<String> = emptyList(),
    @SerialName("can_group_with") val canGroupWith: List<String> = emptyList(),
    @SerialName("current_media") val currentMedia: CurrentMedia? = null,
    val icon: String? = null,
    @SerialName("output_protocols") val outputProtocols: List<ServerOutputProtocol> = emptyList(),
    @SerialName("active_output_protocol") val activeOutputProtocol: String? = null,
) {
    /**
     * The player ids grouped under this player. `group_members` is read first, also when it is
     * empty, and `group_childs` only when the server did not send `group_members` at all.
     */
    val groupChilds: List<String> get() = groupMembers ?: legacyGroupChilds ?: emptyList()
}

@Serializable
data class ServerOutputProtocol(
    // Defaulted so one malformed entry cannot fail the decode of the whole player.
    @SerialName("output_protocol_id") val id: String = "",
    @SerialName("protocol_domain") val domain: String = "",
    @SerialName("derived_from") val derivedFrom: String? = null,
)

@Serializable
data class CurrentMedia(
    @SerialName("queue_id") val queueId: String? = null,
    val uri: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    @SerialName("image_url") val imageUrl: String? = null,
    val image: MediaItemImage? = null,
    val duration: Double? = null,
    @SerialName("elapsed_time") val elapsedTime: Double? = null
)

@Serializable
data class ServerQueue(
    @SerialName("queue_id") val queueId: String,
    val available: Boolean = true,
    /**
     * Whether this queue is what the player is playing. The server sets it from the
     * player's `active_source`, and it refuses next and previous on a queue that is not
     * active, because another source has taken the player over.
     */
    val active: Boolean = true,
    @SerialName("shuffle_enabled") val shuffleEnabled: Boolean = false,
    @SerialName("repeat_mode") val repeatMode: String = "off",
    @SerialName("elapsed_time") val elapsedTime: Double = 0.0,
    // Server-side UTC timestamp (seconds since epoch, fractional) of the
    // moment the `elapsed_time` field above was captured. This is what the
    // official MA frontend reads when interpolating positions on screen, so
    // skipping it leaves us computing `now - System.currentTimeMillis()`
    // (which is always ~0) and effectively pretending every elapsed reading
    // is "right now" — that's how stale events look like spikes in our UI.
    @SerialName("elapsed_time_last_updated") val elapsedTimeLastUpdated: Double? = null,
    @SerialName("current_item") val currentItem: ServerQueueItem? = null,
    @SerialName("current_index") val currentIndex: Int = 0,
    /**
     * Highest index the player already holds, counting the track handed to it for the
     * transition. MA refuses to delete or reorder anything at or below it, because the
     * player plays what it was given whatever the queue says.
     */
    @SerialName("index_in_buffer") val indexInBuffer: Int? = null,
    /**
     * What was handed to the player to fill this queue, as media items. A queue started
     * from a playlist or an album carries that container here; one filled from a list of
     * track uris, which is how Smart Mix and Genre Radio load, carries nothing.
     */
    val sources: List<ServerMediaItem> = emptyList(),
    // Total number of items in the queue (server-side count of the whole queue,
    // not just the page we have fetched). Used for the "N tracks" header.
    @SerialName("items") val items: Int = 0,
    /**
     * Whether Autoplay is on for this queue.
     *
     * Read from the pre-2.10 key, which MA 2.10 still mirrors onto every serialized queue
     * next to its own `autoplay_enabled`. Reading the old key therefore works on every
     * server version; reading the new one would work only from 2.10.
     */
    @SerialName("dont_stop_the_music_enabled") val autoplayEnabled: Boolean = false,
    /**
     * Whether crossfade is on for this queue.
     *
     * New in MA 2.10, which turned crossfade on and off into a queue property alongside
     * shuffle and repeat. An older server does not send it and the default below then
     * simply means the app shows no queue-level crossfade control.
     */
    @SerialName("crossfade_enabled") val crossfadeEnabled: Boolean? = null,
    /**
     * Whether one of this queue's sources feeds it on demand.
     *
     * The server sets it when something the queue was filled from is a playlist or radio
     * marked dynamic, a smart playlist being the usual case, and MA 2.10 then refuses to
     * change shuffle or repeat because that source is already deciding the order. An older
     * server does not send the key and the default below then leaves both controls working
     * as before.
     */
    @SerialName("is_dynamic") val isDynamic: Boolean = false
)

@Serializable
data class ServerQueueItem(
    @SerialName("queue_item_id") val queueItemId: String,
    val name: String = "",
    val duration: Double = 0.0,
    val streamdetails: StreamDetails? = null,
    @SerialName("media_item") val mediaItem: ServerMediaItem? = null,
    val image: MediaItemImage? = null,
    /**
     * Free-form marks other parts of the server put on the item, such as the Party plugin's
     * guest flags. Kept as any JSON, so a value of an unexpected shape cannot fail the whole queue.
     */
    @SerialName("extra_attributes") val extraAttributes: JsonElement? = null
)

@Serializable
data class StreamDetails(
    @SerialName("audio_format") val audioFormat: AudioFormat? = null
)

@Serializable
data class AudioFormat(
    @SerialName("content_type") val contentType: String? = null,
    @SerialName("sample_rate") val sampleRate: Int? = null,
    @SerialName("bit_depth") val bitDepth: Int? = null,
    @SerialName("bit_rate") val bitRate: Int? = null,
    val channels: Int? = null
)

/**
 * A name the server sends either as a bare string or as the whole media item it belongs to.
 *
 * An audiobook's `authors` and `narrators` arrive as strings until those people exist as
 * artists in the library, and as full objects once they do, which is what happens as soon as
 * a provider that carries authors, such as Audiobookshelf, is synced. Declared as strings
 * alone, every audiobook then failed to decode and the library tab and the search results
 * went empty with the server answering correctly the whole time (issue #77).
 */
internal object MediaItemNameSerializer : KSerializer<String> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("MediaItemName", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): String {
        val input = decoder as? JsonDecoder ?: return decoder.decodeString()
        return when (val element = input.decodeJsonElement()) {
            is JsonPrimitive -> element.content
            is JsonObject -> element["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            else -> ""
        }
    }

    override fun serialize(encoder: Encoder, value: String) = encoder.encodeString(value)
}

@Serializable
data class ServerMediaItem(
    @SerialName("item_id") val itemId: String,
    val provider: String = "",
    val name: String = "",
    @SerialName("media_type") val mediaType: String = "",
    val uri: String = "",
    val image: MediaItemImage? = null,
    val favorite: Boolean = false,
    val duration: Double? = null,
    val artists: List<ServerMediaItem>? = null,
    val album: ServerMediaItem? = null,
    val metadata: MediaItemMetadata? = null,
    val authors: List<@Serializable(with = MediaItemNameSerializer::class) String>? = null,
    val narrators: List<@Serializable(with = MediaItemNameSerializer::class) String>? = null,
    @SerialName("fully_played") val fullyPlayed: Boolean? = null,
    @SerialName("resume_position_ms") val resumePositionMs: Long? = null,
    val publisher: String? = null,
    @SerialName("total_episodes") val totalEpisodes: Int? = null,
    val sort_name: String? = null,
    val version: String? = null,
    val position: Int? = null,
    val year: Int? = null,
    @SerialName("is_editable") val isEditable: Boolean? = null,
    /**
     * Playlists only: who the playlist belongs to. The account name for a listener's own
     * playlists, or the generator's name ("Music Assistant", "Smart Playlist") for the
     * ones the server produces.
     */
    val owner: String? = null,
    /**
     * Playlists only: whether the server re-evaluates the contents each time the
     * playlist is played, as the Smart Playlist and Endless Mix providers do.
     */
    @SerialName("is_dynamic") val isDynamic: Boolean? = null,
    @SerialName("album_type") val albumType: String? = null,
    /**
     * Playlists only: which media types the server will accept into this playlist. A provider
     * may offer playlists that hold only audiobooks or only podcast episodes, and offering a
     * track to one of those fails at the tap.
     */
    @SerialName("supported_mediatypes") val supportedMediaTypes: List<String>? = null,
    /** Tracks only: the number within the disc, which is not the position within the album. */
    @SerialName("track_number") val trackNumber: Int? = null,
    /** Tracks only: which disc the track belongs to, 1 unless the release has several. */
    @SerialName("disc_number") val discNumber: Int? = null,
    @SerialName("is_playable") val isPlayable: Boolean? = null,
    val path: String? = null,
    @SerialName("translation_key") val translationKey: String? = null,
    @SerialName("date_added") val dateAdded: String? = null,
    @SerialName("provider_mappings") val providerMappings: List<ProviderMapping> = emptyList(),
    /**
     * `[["musicbrainz_artistid", "<uuid>"], ...]`. Present on LIBRARY items
     * (88% of library artists here carry an MBID); provider items report none.
     */
    @SerialName("external_ids") val externalIds: List<List<String>> = emptyList()
)

@Serializable
data class MediaItemMetadata(
    val images: List<MediaItemImage>? = null,
    val description: String? = null,
    val genres: List<String>? = null,
    val label: String? = null,
    val links: List<MediaItemLink>? = null,
    val lyrics: String? = null,
    @SerialName("lrc_lyrics") val lrcLyrics: String? = null,
    val chapters: List<ServerChapter>? = null
)

@Serializable
data class ServerChapter(
    val position: Int = 0,
    val name: String = "",
    val start: Double = 0.0,
    val end: Double? = null
)

@Serializable
data class MediaItemLink(
    val type: String = "",
    val url: String = ""
)

@Serializable
data class MediaItemImage(
    val type: String = "",
    val path: String = "",
    @SerialName("provider") val imageProvider: String = "builtin",
    @SerialName("remotely_accessible") val remotelyAccessible: Boolean = false,
    // MA 2.9+ (API schema 31, server PR #3960): an opaque server-side imageproxy id, populated
    // only for non-publicly-accessible images. The canonical, SSRF-safe way to fetch the art.
    @SerialName("proxy_id") val proxyId: String? = null
)

// Image URL resolution lives in ImageUrlResolver (data/image). The MediaItemImage / ServerMediaItem
// models stay pure data; callers resolve through the injected resolver.

@Serializable
data class ProviderMapping(
    @SerialName("provider_domain") val providerDomain: String,
    @SerialName("provider_instance") val providerInstance: String = "",
    // The artist's id WITHIN this provider (e.g. the Deezer artist id), needed to query that
    // provider's discography. A library artist's own item_id is the library id, not the
    // provider's, so artist_albums must be asked of the mapping's item_id + provider.
    @SerialName("item_id") val itemId: String = "",
    val available: Boolean = true
)

@Serializable
data class ProviderInstance(
    @SerialName("instance_id") val instanceId: String,
    val domain: String,
    val name: String,
    val type: String = "",
    @SerialName("supported_features") val supportedFeatures: List<String> = emptyList()
)

@Serializable
data class ProviderManifest(
    val domain: String,
    val name: String,
    val icon: String? = null,
    @SerialName("icon_svg") val iconSvg: String? = null,
    @SerialName("icon_svg_dark") val iconSvgDark: String? = null
)

object EventType {
    const val PLAYER_UPDATED = "player_updated"
    const val PLAYER_ADDED = "player_added"
    const val PLAYER_REMOVED = "player_removed"
    const val QUEUE_UPDATED = "queue_updated"
    const val QUEUE_TIME_UPDATED = "queue_time_updated"
    const val QUEUE_ITEMS_UPDATED = "queue_items_updated"
    const val MEDIA_ITEM_ADDED = "media_item_added"
    const val MEDIA_ITEM_UPDATED = "media_item_updated"
    const val MEDIA_ITEM_DELETED = "media_item_deleted"
    /** A provider was added, removed or changed state. */
    const val PROVIDERS_UPDATED = "providers_updated"
    /** A provider's own event; `data.event` says what, e.g. "recommendations_updated". */
    const val PROVIDER_EVENT = "provider_event"
}
