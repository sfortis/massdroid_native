package net.asksakis.massdroidv2.domain.recommendation.ai

import net.asksakis.massdroidv2.domain.recommendation.normalizeArtistKey
import kotlin.random.Random

/** Where a material track comes from in the listener's history. */
enum class MaterialSource {
    /** Liked in the last 90 days and not unliked since. */
    LIKED,

    /**
     * Played in the last 90 days and not served by a mix: either a play the listener certainly
     * chose (origin organic), or a full listen of unknown origin, which is how music started
     * from another client is recorded.
     */
    PLAYED,

    /** A high score with no signal for more than 90 days. */
    LONG_TERM,
}

/** A track that may be drawn into the material, as read from the play history. */
data class MaterialCandidate(
    val trackUri: String,
    val title: String,
    /** The primary artist only: the model answers with one artist per track, and so does the MA search. */
    val artist: String,
    val artistUri: String,
    val source: MaterialSource,
    /**
     * Every artist the track credits, the primary one included. [artist] is a best guess at the
     * primary artist (see `AiMaterialRow`), so a rule about the whole credit, such as a blocked
     * artist, reads these. Empty when the source gives only the one artist.
     */
    val creditedNames: List<String> = emptyList(),
    val creditedUris: List<String> = emptyList(),
)

/**
 * One track of the material. Only the two names ever leave the device.
 * [reusable] marks the tracks the model may put into the mix itself: the ones the listener
 * explicitly loves, not everything that was merely played.
 */
data class MaterialTrack(
    val artist: String,
    val title: String,
    val source: MaterialSource,
    /** Where the track is on the server, so a reused track needs no search. Never part of the prompt. */
    val uri: String? = null,
    val artistUri: String? = null,
    /** Every artist the track credits, for the rules about a whole credit. Never part of the prompt. */
    val creditedNames: List<String> = emptyList(),
    val creditedUris: List<String> = emptyList(),
) {
    val reusable: Boolean get() = source != MaterialSource.PLAYED
}

/**
 * An earlier AI mix, so the next one moves somewhere else. [tracks] are its tracks as
 * "Artist - Title", which a described mix lists instead of the theme.
 */
data class RecentAiMix(
    val theme: String?,
    val artists: List<String>,
    val tracks: List<String> = emptyList(),
    /** True for a mix the listener described. Such a mix is not listed for a plain mix to avoid; its tracks are listed for a described one. */
    val described: Boolean = false,
)

/** Everything the prompt is built from. */
data class AiMixMaterial(
    val tracks: List<MaterialTrack>,
    val dislikedArtists: List<String>,
    val recentMixes: List<RecentAiMix>,
)

/**
 * How many tracks each source contributes when it has enough. The played tracks are split:
 * [playedOrganic] from plays the listener certainly chose, and [playedUnknown] from full listens
 * of unknown origin. The unknown pool is about eight times larger on a real history and also
 * holds what autoplay continued with, so one joined draw would leave the certain plays about
 * one slot in ten.
 */
data class MaterialSlots(
    val liked: Int = 8,
    val playedOrganic: Int = 4,
    val playedUnknown: Int = 4,
    val longTerm: Int = 4,
) {
    val total: Int get() = liked + playedOrganic + playedUnknown + longTerm
}

/** The candidates of each source, before the draw. */
data class MaterialPools(
    val liked: List<MaterialCandidate> = emptyList(),
    val playedOrganic: List<MaterialCandidate> = emptyList(),
    val playedUnknown: List<MaterialCandidate> = emptyList(),
    val longTerm: List<MaterialCandidate> = emptyList(),
)

/** At most this many material tracks share one artist, so one favourite act cannot define the taste sample. */
internal const val MATERIAL_MAX_PER_ARTIST = 2

/** Below this the sample says too little about the listener, and the classic engine builds the mix. */
const val MATERIAL_MIN_TRACKS = 8

/**
 * Draws the material at random. Each source fills its own slots first. Slots that one half of
 * the played tracks cannot fill go to the other half, and whatever is still free after that goes
 * to the sources in the order liked, played organic, played unknown, long-term.
 *
 * No track is drawn twice, and no artist more than [MATERIAL_MAX_PER_ARTIST] times, both
 * compared by normalized name. A track that is in both played pools counts as organic. The
 * result is shuffled, so the position of a track says nothing about its source.
 */
internal fun drawMaterial(
    pools: MaterialPools,
    random: Random,
    slots: MaterialSlots = MaterialSlots(),
): List<MaterialTrack> {
    val draw = MaterialDraw(slots.total)
    val liked = pools.liked.shuffled(random).toMutableList()
    val organic = pools.playedOrganic.shuffled(random).toMutableList()
    val organicKeys = pools.playedOrganic.mapTo(HashSet()) { trackKey(it) }
    val unknown = pools.playedUnknown.filterNot { trackKey(it) in organicKeys }.shuffled(random).toMutableList()
    val longTerm = pools.longTerm.shuffled(random).toMutableList()

    draw.take(liked, slots.liked)
    var played = draw.take(organic, slots.playedOrganic) + draw.take(unknown, slots.playedUnknown)
    draw.take(longTerm, slots.longTerm)

    val playedSlots = slots.playedOrganic + slots.playedUnknown
    played += draw.take(organic, playedSlots - played)
    draw.take(unknown, playedSlots - played)

    for (pool in listOf(liked, organic, unknown, longTerm)) draw.take(pool, slots.total)

    return draw.drawn.shuffled(random).map {
        MaterialTrack(
            artist = it.artist.trim(),
            title = it.title.trim(),
            source = it.source,
            uri = it.trackUri,
            artistUri = it.artistUri.takeIf(String::isNotBlank),
            creditedNames = it.creditedNames,
            creditedUris = it.creditedUris,
        )
    }
}

private fun artistKey(candidate: MaterialCandidate): String = normalizeArtistKey(candidate.artist)

private fun trackKey(candidate: MaterialCandidate): String = artistKey(candidate) + "|" + normalizeArtistKey(candidate.title)

/** The tracks drawn so far, with the rules every further draw has to keep. */
private class MaterialDraw(private val total: Int) {
    val drawn = mutableListOf<MaterialCandidate>()
    private val tracks = HashSet<String>()
    private val perArtist = HashMap<String, Int>()

    /** Moves up to [wanted] acceptable candidates out of [pool] and returns how many it took. */
    fun take(pool: MutableList<MaterialCandidate>, wanted: Int): Int {
        var taken = 0
        val iterator = pool.iterator()
        while (taken < wanted && drawn.size < total && iterator.hasNext()) {
            val candidate = iterator.next()
            iterator.remove()
            if (accept(candidate)) taken++
        }
        return taken
    }

    private fun accept(candidate: MaterialCandidate): Boolean {
        val artist = artistKey(candidate)
        val track = trackKey(candidate)
        val usable = artist.isNotEmpty() && candidate.title.isNotBlank() &&
            track !in tracks && (perArtist[artist] ?: 0) < MATERIAL_MAX_PER_ARTIST
        if (usable) {
            tracks += track
            perArtist[artist] = (perArtist[artist] ?: 0) + 1
            drawn += candidate
        }
        return usable
    }
}
