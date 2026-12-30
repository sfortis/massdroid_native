package net.asksakis.massdroidv2.domain.car

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * The media id of a row in the car's browse tree. The host often sends back nothing but this id,
 * so it carries everything that is needed to open or play the row.
 */
sealed interface CarMediaId {

    /** The text the host gets, which [parse] reads back. */
    val text: String

    /** A tab or a category the app builds itself. */
    enum class Folder(override val text: String) : CarMediaId {
        ROOT("root"),
        DISCOVER("discover"),
        LIBRARY("library"),
        MIXES("smart_mixes"),
        PLAYLISTS("playlists"),
        ALBUMS("albums"),
        ARTISTS("artists"),
        TRACKS("tracks"),
        GENRES("genres"),
        AUDIOBOOKS("audiobooks"),
        SERVER_BROWSE("browse"),
    }

    /** A folder of the server's own browse tree. */
    data class ServerFolder(val path: String) : CarMediaId {
        override val text get() = SERVER_FOLDER + URLEncoder.encode(path, "UTF-8")
    }

    /** The library artists of a genre. */
    data class Genre(val name: String) : CarMediaId {
        override val text get() = GENRE + name
    }

    data object SmartMix : CarMediaId {
        override val text get() = "smart_mix"
    }

    data class GenreRadio(val genre: String) : CarMediaId {
        override val text get() = GENRE_RADIO + genre
    }

    /** An item by its parts, the way Music Assistant's commands ask for it. */
    data class Item(val kind: Kind, val provider: String, val itemId: String) : CarMediaId {
        override val text get() = "${kind.prefix}|$provider|$itemId"
        val uri: String get() = "$provider://${kind.uriType}/$itemId"
    }

    /** A dynamic playlist is a playlist for the server; its rows play on with its feed. */
    enum class Kind(val prefix: String, val uriType: String = prefix) {
        ARTIST("artist"),
        ALBUM("album"),
        PLAYLIST("playlist"),
        DYNAMIC_PLAYLIST("dynplaylist", uriType = "playlist"),
        TRACK("track"),
    }

    /** A track inside an album or a playlist: the container starts there and plays on. */
    data class ContainerTrack(val containerUri: String, val trackUri: String) : CarMediaId {
        override val text get() = "$CONTAINER_TRACK$containerUri|$trackUri"
    }

    /** A track of a dynamic playlist: it plays first and the feed follows. */
    data class FeedTrack(val feedUri: String, val trackUri: String) : CarMediaId {
        override val text get() = "$FEED_TRACK$feedUri|$trackUri"
    }

    /** Any other item, by its full address. */
    data class Direct(val uri: String) : CarMediaId {
        override val text get() = uri
    }

    companion object {
        private const val SERVER_FOLDER = "browse|"
        private const val GENRE = "genre|"
        private const val GENRE_RADIO = "genre_radio|"
        private const val CONTAINER_TRACK = "ctrack|"
        private const val FEED_TRACK = "dyntrack|"
        private const val SCHEME_SEPARATOR = "://"

        /** The "|" between two addresses: a file path may hold one of its own, and no scheme follows that one. */
        private val BETWEEN_ADDRESSES = Regex("""\|(?=[^|/]+://)""")

        /** Reads back the [text] of an id, or null when it is not one of ours. */
        fun parse(text: String): CarMediaId? = when {
            text == SmartMix.text -> SmartMix
            text.startsWith(SERVER_FOLDER) -> decoded(text.removePrefix(SERVER_FOLDER))?.let(::ServerFolder)
            text.startsWith(GENRE) -> Genre(text.removePrefix(GENRE))
            text.startsWith(GENRE_RADIO) -> GenreRadio(text.removePrefix(GENRE_RADIO))
            text.startsWith(CONTAINER_TRACK) -> twoAddresses(text.removePrefix(CONTAINER_TRACK), ::ContainerTrack)
            text.startsWith(FEED_TRACK) -> twoAddresses(text.removePrefix(FEED_TRACK), ::FeedTrack)
            else -> Folder.entries.firstOrNull { it.text == text }
                ?: item(text)
                ?: text.takeIf { SCHEME_SEPARATOR in it }?.let(::Direct)
        }

        /** Null for a bad escape: the id comes from the car, which can send any text. */
        private fun decoded(text: String): String? = try {
            URLDecoder.decode(text, "UTF-8")
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun twoAddresses(text: String, build: (String, String) -> CarMediaId): CarMediaId? =
            text.split(BETWEEN_ADDRESSES, limit = 2).takeIf { it.size == 2 }?.let { (first, second) -> build(first, second) }

        /** The item id comes last and keeps any "|" of its own, such as one in a file path. */
        private fun item(text: String): Item? {
            val parts = text.split("|", limit = 3)
            if (parts.size != 3) return null
            val (prefix, provider, itemId) = parts
            val kind = Kind.entries.firstOrNull { it.prefix == prefix } ?: return null
            return Item(kind, provider, itemId).takeIf { provider.isNotBlank() && itemId.isNotBlank() }
        }
    }
}
