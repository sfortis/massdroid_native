package net.asksakis.massdroidv2.domain.recommendation.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.model.MediaType
import net.asksakis.massdroidv2.domain.model.Track
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.SearchScope
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

/**
 * An artist the repair round asks about. [missedTitle] is the title the model asked for and that
 * was not found. It is null for an artist-only line, and for a track that was found but
 * [refused] by the mix rules.
 */
internal data class RepairWant(val artist: String, val missedTitle: String?, val refused: Boolean = false) {
    val artistOnly: Boolean get() = missedTitle == null && !refused
}

/**
 * One artist as the repair prompt lists it. [label] is what the model answers with: "3", or
 * "3b" for a second artist of the same name, whose tracks are listed apart.
 */
internal data class RepairArtist(
    val label: String,
    val name: String,
    val missedTitle: String?,
    val tracks: List<Track>,
)

/**
 * The tracks a music provider really has for the artists of a repair round, so the model can
 * choose one by number instead of guessing a title.
 *
 * An artist is found by an artist search. The first [MAX_ARTISTS_PER_NAME] results with the
 * asked name that have tracks are listed, each under its own label. When none of them has
 * tracks, the results that are the same name spelled slightly differently ([isArtistSpelling])
 * are asked the same way. A provider can hold two entries for one artist, and the one with the
 * exact name can be empty: on Deezer "Costas Charitodiplomenos" has no tracks and "Kostas
 * Charitodiplomenos" has them.
 *
 * Only tracks the mix would take are listed: no other recordings (live, remix, edit), no title
 * already in the set, nothing the local rules refuse. A blocked artist is not listed at all, and
 * neither is a spelling variant of one. The whole catalogue has one deadline, so one slow
 * artist costs only itself.
 */
class AiArtistCatalog @Inject constructor(
    private val musicRepository: MusicRepository,
) {
    /**
     * The listed artists, in the order of [wants], numbered from 1 without gaps. An artist that
     * was not found, or that has no track the mix would take, is left out. At most [perArtist]
     * tracks per artist, in the provider's order.
     */
    internal suspend fun list(
        wants: List<RepairWant>,
        perArtist: Int,
        selection: AiMixSelection,
        timeoutMs: Long = CATALOGUE_TIMEOUT_MS,
    ): List<RepairArtist> {
        val gate = Semaphore(PARALLEL_ARTISTS)
        val counts = Counts()
        // One deadline for every artist: the artists that are not done by then are left out, and the others are kept.
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val found = coroutineScope {
            wants.map { want ->
                async {
                    gate.withPermit {
                        val leftMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                        val lists = if (leftMs > 0) withTimeoutOrNull(leftMs) { catalogues(want, perArtist, selection, counts) } else null
                        lists ?: emptyList<Pair<Artist, List<Track>>>().also { Log.d(TAG, "artist not listed in time") }
                    }
                }
            }.awaitAll()
        }
        var number = 0
        val listed = wants.zip(found).flatMap { (want, lists) ->
            if (lists.isEmpty()) return@flatMap emptyList()
            number++
            lists.mapIndexed { index, (artist, tracks) ->
                RepairArtist(if (index == 0) "$number" else "$number${'a' + index}", artist.name, want.missedTitle, tracks)
            }
        }
        // Counts only. Each filter in the order it runs, so a short list shows where its titles went.
        Log.d(
            TAG,
            "catalogue: ${listed.size} artists for ${wants.size} asked; titles ${counts.fetched.get()} fetched " +
                "(${counts.searched.get()} from a track search); of those scanned, ${counts.otherRecording.get()} " +
                "other recordings, ${counts.refused.get()} refused by the mix rules, ${counts.duplicate.get()} " +
                "duplicates; ${listed.sumOf { it.tracks.size }} listed",
        )
        return listed
    }

    /**
     * The titles each filter of one catalogue took out, counted as the lanes run, so a lane the
     * deadline cut still counts. A list stops at its length, so the filters count only the
     * titles they scanned. Artists are looked up in parallel.
     */
    private class Counts {
        val fetched = AtomicInteger()
        val searched = AtomicInteger()
        val otherRecording = AtomicInteger()
        val refused = AtomicInteger()
        val duplicate = AtomicInteger()
    }

    private suspend fun catalogues(
        want: RepairWant,
        perArtist: Int,
        selection: AiMixSelection,
        counts: Counts,
    ): List<Pair<Artist, List<Track>>> {
        val key = artistNameKey(want.artist)
        if (key.isEmpty() || selection.blocksArtist(null, want.artist)) return emptyList()
        val results = call("artist search") {
            musicRepository.search(want.artist, listOf(MediaType.ARTIST), SEARCH_LIMIT, SearchScope.ALL).artists
        }.orEmpty()
        val exact = results.filter { artistNameKey(it.name) == key }
        // A blocked entry under the asked name is the blocked artist, so no spelling of it is listed either.
        if (exact.any { selection.blocksArtist(it.uri, it.name) }) return emptyList()
        val variants = results.filter { artistNameKey(it.name) != key && isArtistSpelling(key, artistNameKey(it.name)) }
        val listed = HashSet<String>()
        val byName = listedOf(exact, perArtist, selection, listed, counts)
        // A spelling variant is another act when the exact name has tracks, even tracks the mix
        // refuses. It is asked only when no exact entry has any, because the exact entry can be the empty one.
        if (byName.hadTracks) return byName.found
        return listedOf(variants, perArtist, selection, listed, counts).found
    }

    /** The artists listed, and whether any artist looked up had tracks before the filter. */
    private class Listing(val found: List<Pair<Artist, List<Track>>>, val hadTracks: Boolean)

    private suspend fun listedOf(
        artists: List<Artist>,
        perArtist: Int,
        selection: AiMixSelection,
        listed: MutableSet<String>,
        counts: Counts,
    ): Listing {
        val candidates = artists.distinctBy { it.uri }
            .filterNot { selection.blocksArtist(it.uri, it.name) }
            .take(MAX_ARTISTS_LOOKED_UP)
        val found = mutableListOf<Pair<Artist, List<Track>>>()
        var hadTracks = false
        for (artist in candidates) {
            if (found.size >= MAX_ARTISTS_PER_NAME) break
            // A call that failed leaves it unknown whether the artist has tracks, so it counts as having some:
            // a spelling variant is asked only when the exact name is known to be empty.
            val all = tracksOf(artist, perArtist, counts)
            if (all == null || all.isNotEmpty()) hadTracks = true
            if (all == null) continue
            counts.fetched.addAndGet(all.size)
            val tracks = mutableListOf<Track>()
            for (track in all) {
                if (tracks.size >= perArtist) break
                when {
                    isOtherRecordingTitle(titleWithVersion(track.name, track.version)) -> counts.otherRecording.incrementAndGet()
                    !selection.allows(track) -> counts.refused.incrementAndGet()
                    // A title is listed once, under its plain form, so a remaster does not take a second line.
                    !plainTitleKey(track.name).let { it.isNotEmpty() && listed.add(it) } -> counts.duplicate.incrementAndGet()
                    else -> tracks += track
                }
            }
            if (tracks.isNotEmpty()) found += artist to tracks
        }
        return Listing(found, hadTracks)
    }

    /**
     * The artist's best-known tracks on its provider. A library artist whose provider gives none
     * (local files) is asked for its library tracks instead. More are fetched than listed,
     * because the filter drops some. Null when a call failed or ran out of time.
     *
     * When a provider artist gives fewer than [perArtist], a track search for the artist's name
     * fills the list. Deezer lists only two or three top tracks for many artists with large
     * catalogues (Jimpster, Session Victim, Chaos In The CBD on 2026-12-19), and its track
     * search gives them 37 to 46 titles. A search result counts only when its first artist uri
     * is this artist's. A library artist is not filled: the search results carry provider
     * uris, and a name alone would also take the tracks of a namesake.
     */
    private suspend fun tracksOf(artist: Artist, perArtist: Int, counts: Counts): List<Track>? {
        val limit = (perArtist * 2).coerceAtMost(MAX_FETCHED_TRACKS)
        val library = artist.provider.equals(LIBRARY_PROVIDER, ignoreCase = true)
        var tracks = call("top tracks") { musicRepository.getArtistTopTracks(artist.itemId, artist.provider, limit) } ?: return null
        if (tracks.isEmpty() && library) {
            tracks = call("library tracks") { musicRepository.getArtistTracks(artist.itemId, artist.provider) } ?: return null
        }
        if (tracks.size >= perArtist || library) return tracks
        val searched = call("track search") {
            musicRepository.search(artist.name, listOf(MediaType.TRACK), MAX_FETCHED_TRACKS, SearchScope.ALL).tracks
        }.orEmpty().filter { it.artistUri == artist.uri }
        val known = tracks.mapTo(HashSet()) { it.uri }
        val added = searched.filter { known.add(it.uri) }
        counts.searched.addAndGet(added.size)
        return tracks + added
    }

    /** [block] with its own time limit, or null when it fails or runs out: one artist must not end the round. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> call(what: String, block: suspend () -> T): T? =
        try {
            withTimeoutOrNull(CALL_TIMEOUT_MS) { block() }.also { if (it == null) Log.d(TAG, "$what: no answer") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$what failed: ${e.javaClass.simpleName}")
            null
        }

    private companion object {
        const val TAG = "AiCatalog"
        const val LIBRARY_PROVIDER = "library"

        /** Artists looked up at once. Each takes one search and one or two track calls. */
        const val PARALLEL_ARTISTS = 4

        /** The artist search returns related artists too, so it is asked for more than one. */
        const val SEARCH_LIMIT = 10

        /** At most this many artists of one name are listed. */
        const val MAX_ARTISTS_PER_NAME = 2

        /** At most this many entries of one name are asked for their tracks, so empty ones do not cost a call each. */
        const val MAX_ARTISTS_LOOKED_UP = 3

        /** The most tracks fetched for one artist. Measured: 50 Deezer top tracks in about 140 ms. */
        const val MAX_FETCHED_TRACKS = 50

        /** The limit of one call, the same as the resolver's search limit. */
        const val CALL_TIMEOUT_MS = 8_000L

        /** The limit of the whole catalogue. Measured: 10 artists in 2.5 s on four lanes. */
        const val CATALOGUE_TIMEOUT_MS = 10_000L
    }
}
