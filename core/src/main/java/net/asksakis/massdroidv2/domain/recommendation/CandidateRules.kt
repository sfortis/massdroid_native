package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import androidx.annotation.VisibleForTesting
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.SeedTrack

private const val TAG = "SeedTrackMix"
private const val TOP_TRACK_PICK_WINDOW = 10

/**
 * Added to a candidate's score when BOTH routes returned it independently.
 *
 * Two routes agreeing is the strongest evidence this engine produces, and it used to
 * be thrown away: the merge kept the higher score and forgot that the artist route
 * and the track route had arrived at the same track by different paths. Measured on
 * a real build, only 10 of 190 candidates were found twice, so this promotes a small
 * and genuinely well-supported set rather than reshuffling the pool.
 *
 * Deliberately smaller than the on-family/off-family gap (OFF_FAMILY_SCALE), so
 * agreement can lift a candidate within its tier but cannot push an off-family track
 * past the on-family ones.
 */
private const val ROUTE_AGREEMENT_BONUS = 0.12

// A track that credits more artists than this is a compilation or charity
// recording ("Pavarotti and Friends" credits 10), not one artist's song, and is
// kept out of both routes. Duets and features credit 2 or 3 and still pass.
internal const val MAX_CREDITED_ARTISTS = 4

// The separator MusicRepositoryImpl joins Track.artistNames with.
private const val ARTIST_NAMES_SEPARATOR = ", "

/**
 * The two discovery routes into one pool, keeping the better score when both found
 * the same track and PROMOTING the ones both of them found.
 *
 * Agreement between two independently derived routes is the strongest evidence this
 * engine has, and the merge used to discard it: it kept the higher score and forgot
 * that the artist route and the track route had reached the same track by different
 * paths. Such a candidate now carries [ROUTE_AGREEMENT_BONUS] on top of its better
 * score.
 *
 * Overlap is small (10 of 190 on a measured build), so this promotes a narrow,
 * well-supported set rather than reordering the pool. The artist route's entries
 * come first because [MixEngine] re-sorts by score anyway and that route is the
 * better-structured of the two.
 */
@VisibleForTesting
internal fun mergeRoutes(
    fromArtists: List<CandidateTrack>,
    fromTracks: List<CandidateTrack>
): List<CandidateTrack> {
    if (fromTracks.isEmpty()) return fromArtists
    if (fromArtists.isEmpty()) return fromTracks
    val best = LinkedHashMap<String, CandidateTrack>(fromArtists.size + fromTracks.size)
    val seenInArtists = fromArtists.mapTo(mutableSetOf()) { it.track.uri }
    val agreed = mutableSetOf<String>()
    for (c in fromArtists + fromTracks) {
        val uri = c.track.uri
        val existing = best[uri]
        if (existing == null) {
            best[uri] = c
        } else {
            // Reached from both directions. `existing` can only come from the artist
            // route here, since each route is deduplicated on its own.
            if (uri in seenInArtists) agreed += uri
            // The better score wins, but either copy may open the mix: an inherited
            // copy from the track route scores at full scale and is unverified, and
            // it must not take the opener flag from the artist route's on-family copy.
            if (c.score > existing.score) best[uri] = c.copy(verified = existing.verified || c.verified)
        }
    }
    if (agreed.isEmpty()) return best.values.toList()
    Log.d(TAG, "routes agreed on ${agreed.size} of ${best.size} candidates")
    return best.values.map { c ->
        if (c.track.uri in agreed) c.copy(score = c.score + ROUTE_AGREEMENT_BONUS) else c
    }
}

/**
 * True when the track of [uri], or the same recording by [leadArtist] and [title]
 * under another uri, is in the mix exclusions: [excludedUris] by canonical uri,
 * [excludedKeys] by [trackIdentityKey].
 */
internal fun isExcludedFromMixes(
    uri: String,
    leadArtist: String,
    title: String,
    excludedUris: Set<String>,
    excludedKeys: Set<String>
): Boolean =
    (MediaIdentity.canonicalTrackKey(uri = uri) ?: uri) in excludedUris ||
        (excludedKeys.isNotEmpty() &&
            trackIdentityKey(leadArtist, title).takeIf { it.isNotBlank() } in excludedKeys)

/**
 * How many artists [track] credits: its artist refs, or the joined names when a
 * cached track carries no refs.
 */
internal fun creditedArtistCount(track: Track): Int =
    track.artistUris.size.takeIf { it > 0 }
        ?: track.artistNames.split(ARTIST_NAMES_SEPARATOR).count { it.isNotBlank() }

/** True when [track] credits more than [MAX_CREDITED_ARTISTS] artists. */
internal fun isCompilationCredit(track: Track): Boolean = creditedArtistCount(track) > MAX_CREDITED_ARTISTS

/**
 * True when the artist of [artistUri] and [artistName] is the first credited
 * artist of [track]. A provider lists a track among an artist's top tracks when
 * the artist is only a guest on it, so the artist route has to check.
 *
 * The URI decides when it matches. Otherwise the names are compared by
 * [normalizeArtistKey], because a library artist's top tracks can carry the
 * provider URI of the same artist. That key keeps Greek and Cyrillic letters,
 * which [genreKey] drops. A track that names no artist at all is accepted, since
 * nothing shows it belongs to someone else.
 */
internal fun isPrimaryArtistOf(track: Track, artistUri: String, artistName: String): Boolean {
    if (track.artistUri != null && track.artistUri == artistUri) return true
    val firstName = trackFirstArtistName(track).trim()
    if (firstName.isEmpty()) return track.artistUri == null
    return normalizeArtistKey(firstName) == normalizeArtistKey(artistName)
}

/**
 * How a candidate of a given family match is used: [scale] multiplies its score,
 * [verified] lets it open the mix, and [priority] orders who is fetched and taken
 * first (lower first).
 */
internal data class CandidateFit(val scale: Double, val verified: Boolean, val priority: Int)

/**
 * The use of a candidate whose genres matched the mix as [match].
 *
 * An undescribable candidate ([FamilyMatch.UNKNOWN], or no match at all) was
 * found from one of the mix's seeds, so it takes that seed's family: it is scored
 * like an on-family candidate, without [OFF_FAMILY_SCALE]. Its genre is still
 * unknown, so it may sit in the mix but never open it, and it is taken after the
 * on-family candidates and before the off-family ones.
 *
 * Inherited and off-family candidates share one cap in [MixEngine.buildFromCandidates],
 * because both are unverified. Inherited ones score higher, so they fill that cap first.
 */
internal fun candidateFit(match: FamilyMatch?): CandidateFit = when (match) {
    FamilyMatch.ON -> CandidateFit(scale = 1.0, verified = true, priority = 0)
    FamilyMatch.OFF -> CandidateFit(scale = OFF_FAMILY_SCALE, verified = false, priority = 2)
    FamilyMatch.UNKNOWN, null -> CandidateFit(scale = 1.0, verified = false, priority = 1)
}

/**
 * The recordings of a mix's seeds. A seed's `similar_tracks` answer starts with the
 * seed itself, often under another uri (another provider or release), so matching
 * the uri alone let the seed back into its own mix: First Aid Kit's "My Silver
 * Lining" from a First Aid Kit seed, Nachtmystium's "Epitaph for a Dying Star"
 * credited with a guest.
 */
internal class SeedRecordings(seeds: List<SeedTrack>) {
    private val uris = seeds.mapTo(mutableSetOf()) { it.trackUri }
    private val keys = seeds.mapNotNullTo(mutableSetOf()) { seed ->
        trackIdentityKey(seed.artistName, seed.trackName).takeIf { it.isNotBlank() }
    }

    /** True when [track] is one of the seeds, by uri or by lead artist and title. */
    fun contains(track: Track): Boolean =
        track.uri in uris ||
            trackIdentityKey(trackFirstArtistName(track), track.name).let { it.isNotBlank() && it in keys }
}

/** The family part of a candidate's origin label in the debug dump of the queue. */
internal fun familyNote(match: FamilyMatch?): String = when (match) {
    FamilyMatch.ON -> ""
    FamilyMatch.OFF -> ", off-family"
    FamilyMatch.UNKNOWN, null -> ", inherited family"
}

/**
 * [count] of an artist's [accepted] top tracks, drawn at random from the first
 * [TOP_TRACK_PICK_WINDOW] and kept in the provider's order. Taking the first two
 * every time filled mixes with each artist's best-known hits. [random] is seeded
 * from the mix, so one build is reproducible. A shorter list (an old cached
 * answer of 5) is drawn from as it is.
 */
internal fun pickTopTracks(accepted: List<Track>, count: Int, random: kotlin.random.Random): List<Track> {
    val window = accepted.take(TOP_TRACK_PICK_WINDOW)
    if (window.size <= count) return window
    return window.indices.shuffled(random).take(count).sorted().map { window[it] }
}

/** What [ownTopTracks] removed, for the build's debug line. */
internal class CreditFilterCounts {
    var notPrimary = 0
    var compilation = 0
}

/**
 * The tracks of [tracks] that belong to the expanded artist: those where the
 * artist is the primary one and that are not compilation credits. Filtering
 * happens before the per-artist budget, so a rejected track does not use a slot.
 */
internal fun ownTopTracks(
    tracks: List<Track>,
    artistUri: String,
    artistName: String,
    counts: CreditFilterCounts
): List<Track> = tracks.filter { t ->
    when {
        !isPrimaryArtistOf(t, artistUri, artistName) -> {
            counts.notPrimary++
            false
        }
        isCompilationCredit(t) -> {
            counts.compilation++
            false
        }
        else -> true
    }
}
