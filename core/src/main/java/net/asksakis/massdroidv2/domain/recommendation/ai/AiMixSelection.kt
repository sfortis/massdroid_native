package net.asksakis.massdroidv2.domain.recommendation.ai

import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.recommendation.SeedTrackMixGenerator
import net.asksakis.massdroidv2.domain.recommendation.isExcludedFromMixes
import net.asksakis.massdroidv2.domain.recommendation.normalizeArtistKey
import net.asksakis.massdroidv2.domain.recommendation.trackFirstArtistName
import net.asksakis.massdroidv2.domain.recommendation.trackIdentityKey

/** What a pick of the model is, before any search. */
internal sealed interface PickKind {
    /** A track of the material the model may reuse. It needs no search. */
    data class Own(val track: MaterialTrack) : PickKind

    /** A track of the material that was only shown as taste, or a track the local rules reject by name. */
    data object Rejected : PickKind

    /** Any other track: it has to be found on the server. */
    data object Unknown : PickKind
}

/** The rule that kept a found track out of the mix, for the log. */
internal enum class MixRefusal(val label: String) {
    NO_ARTIST("no artist"),
    TASTE_ONLY("shown as taste only"),
    OWN_LIMIT("over the limit of own tracks"),
    REPEATED("already in this mix"),
    SAME_ARTIST("too many tracks of an artist"),
    RECENT_MIX("in a recent mix"),
    BLOCKED_ARTIST("blocked artist"),
    EXCLUDED("disliked or skipped"),
}

/**
 * The most tracks of one artist in a described mix. The prompt asks for one, except of an artist
 * the request names and in a set of the listener's own tracks. Which case a request is, only the
 * model can tell (a name can be misspelled), so the local rule is the larger number.
 */
internal const val DESCRIBED_MAX_PER_ARTIST = 5

/**
 * The local rules for the tracks of one AI mix, applied in the order the model gave. The model's
 * order is kept and a rejected track leaves no gap. The rules are the classic engine's
 * ([SeedTrackMixGenerator.Recency]) plus the two the prompt states: one track per artist, and at
 * most [ownCount] of the listener's own tracks.
 *
 * Two rules of the classic engine are not applied here, by decision for this version: the
 * artist cooldown across mixes, and keeping the artists of the prompt's sample tracks out of the
 * discovery part. The track cooldown and every exclusion are applied.
 *
 * In a [described] mix the listener's request decides what fits, so the two rules about the
 * sample are off: a sample track is taken when the model returns it, whatever its source, and
 * [ownCount] is not applied. An artist may have up to [DESCRIBED_MAX_PER_ARTIST] tracks. Every
 * other rule is the same.
 */
internal class AiMixSelection(
    material: List<MaterialTrack>,
    private val ownCount: Int,
    private val recency: SeedTrackMixGenerator.Recency,
    private val described: Boolean = false,
) {
    private val materialByKey: Map<String, MaterialTrack> =
        material.associateBy { trackIdentityKey(it.artist, it.title) }.filterKeys { it.isNotBlank() }

    /** The material by uri, for a sample track the model spelled in a way the names do not match. */
    private val materialByUri: Map<String, MaterialTrack> =
        material.mapNotNull { track -> track.uri?.let { it to track } }.toMap()
    private val tracks = HashSet<String>()
    private val uris = HashSet<String>()
    private val artists = HashMap<String, Int>()
    private val maxPerArtist = if (described) DESCRIBED_MAX_PER_ARTIST else 1

    /** The same artists under [artistNameKey], which reads "&" as "and", for [hasArtist]. */
    private val artistNames = HashSet<String>()
    private var ownUsed = 0
    private val refusals = LinkedHashMap<MixRefusal, Int>()

    /** How many tracks each rule kept out, for the log: "2 in a recent mix, 1 blocked artist". */
    fun refusalSummary(): String = refusals.entries.joinToString { (rule, count) -> "$count ${rule.label}" }

    /** Sorts a pick by its names alone. It keeps no state, so it may run for several picks at once. */
    fun kindOf(artist: String, title: String): PickKind {
        val own = materialByKey[trackIdentityKey(artist, title)]
        return when {
            own != null && described -> if (own.uri != null) PickKind.Own(own) else PickKind.Unknown
            own != null -> if (own.reusable && own.uri != null) PickKind.Own(own) else PickKind.Rejected
            recency.blockedArtists.blocksArtist(null, artist) -> PickKind.Rejected
            isExcludedRecording(artist, title) -> PickKind.Rejected
            else -> PickKind.Unknown
        }
    }

    /**
     * Whether [track] joins the mix. Call it once per track, in the model's order. A [listed]
     * track is one the model looked up and chose by its id. It may have been in a recent mix,
     * because the listener can ask for the same tracks of their own again.
     */
    fun accept(track: Track, own: Boolean, listed: Boolean = false): Boolean {
        val sample = sampleOf(track)
        val isOwn = !described && (own || sample != null)
        refusalOf(track, sample, isOwn, listed)?.let { rule ->
            refusals[rule] = (refusals[rule] ?: 0) + 1
            return false
        }
        val artist = trackFirstArtistName(track)
        val artistKey = normalizeArtistKey(artist)
        val trackKey = trackIdentityKey(artist, track.name)
        uris += track.uri
        if (trackKey.isNotBlank()) tracks += trackKey
        artists[artistKey] = (artists[artistKey] ?: 0) + 1
        artistNames += artistNameKey(artist)
        if (isOwn) ownUsed++
        return true
    }

    /**
     * Whether a track found outside the answer, which is not one of the listener's own, would
     * join the mix now. It records nothing, so the repair round can list only tracks the mix
     * takes. It may run for several tracks at once while no track is accepted.
     */
    fun allows(track: Track): Boolean {
        val sample = sampleOf(track)
        return refusalOf(track, sample, own = !described && sample != null) == null
    }

    /** Whether no mix may hold [track], whatever it holds so far: a blocked artist, or a track the listener rejected. */
    fun neverTakes(track: Track): Boolean = permanentRefusalOf(track, trackFirstArtistName(track)) != null

    /** Whether [name] (or [uri]) is a blocked artist. */
    fun blocksArtist(uri: String?, name: String): Boolean = recency.blockedArtists.blocksArtist(uri, name)

    /** Whether the mix already holds a track of the artist [name], compared the way the repair round compares artists. */
    fun hasArtist(name: String): Boolean = artistNameKey(name) in artistNames

    /**
     * The sample track [track] is, by uri or else by its names. A provider can hold a played
     * track under another uri than the history ("deezer://" against "library://").
     */
    private fun sampleOf(track: Track): MaterialTrack? =
        materialByUri[track.uri] ?: materialByKey[trackIdentityKey(trackFirstArtistName(track), track.name)]

    /** The first rule that keeps [track] out of the mix, or null when it may join. */
    private fun refusalOf(track: Track, sample: MaterialTrack?, own: Boolean, listed: Boolean = false): MixRefusal? {
        val artist = trackFirstArtistName(track)
        val artistKey = normalizeArtistKey(artist)
        val trackKey = trackIdentityKey(artist, track.name)
        return when {
            !described && sample != null && !sample.reusable -> MixRefusal.TASTE_ONLY
            artistKey.isEmpty() -> MixRefusal.NO_ARTIST
            own && ownUsed >= ownCount -> MixRefusal.OWN_LIMIT
            track.uri in uris || (trackKey.isNotBlank() && trackKey in tracks) -> MixRefusal.REPEATED
            (artists[artistKey] ?: 0) >= maxPerArtist -> MixRefusal.SAME_ARTIST
            !listed && track.uri in recency.recentMixTrackUris -> MixRefusal.RECENT_MIX
            else -> permanentRefusalOf(track, artist)
        }
    }

    private fun permanentRefusalOf(track: Track, artist: String): MixRefusal? = when {
        recency.blockedArtists.blocksAnyArtistOf(track) -> MixRefusal.BLOCKED_ARTIST
        isExcludedFromMixes(track.uri, artist, track.name, recency.excludedTrackUris, recency.excludedTrackKeys) ||
            isExcludedRecording(artist, track.name) -> MixRefusal.EXCLUDED
        else -> null
    }

    /**
     * Whether the recording is excluded under its title as written or under its plain title, so
     * "Song (Remastered)" does not bring back a "Song" the listener rejected.
     */
    private fun isExcludedRecording(artist: String, title: String): Boolean {
        val excluded = recency.excludedTrackKeys
        if (excluded.isEmpty()) return false
        return listOf(trackIdentityKey(artist, title), trackIdentityKey(artist, plainTitleKey(title)))
            .any { it.isNotBlank() && it in excluded }
    }
}
