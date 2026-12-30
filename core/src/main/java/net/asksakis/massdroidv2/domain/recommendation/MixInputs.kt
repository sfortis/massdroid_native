package net.asksakis.massdroidv2.domain.recommendation

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import net.asksakis.massdroidv2.data.genre.GenreRepository
import net.asksakis.massdroidv2.domain.model.Artist
import net.asksakis.massdroidv2.domain.recommendation.MixPlaybackOrchestrator.LibraryContext
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import net.asksakis.massdroidv2.util.MILLIS_PER_DAY
import net.asksakis.massdroidv2.util.tryOrElse

private const val TAG = "MixOrchestrator"

private const val ARTIST_DECADE_LOOKBACK_DAYS = 720
private const val SMART_MIX_TARGET_MIN = 20
private const val SMART_MIX_TARGET_SPAN = 40

/**
 * Track target for a Length slider value, the ONE definition of it.
 *
 * The settings screen shows the listener "~N tracks" as they drag, so it has to
 * compute exactly what the build will aim for. It used to carry its own copy of
 * `20 + length * 40`, which is a promise the UI cannot keep once these constants
 * move: nothing would fail, the label would simply start lying.
 *
 * NaN is checked before clamping because `coerceIn` does NOT sanitize it: both
 * of its comparisons are false for NaN, so it passes straight through and
 * `NaN.toInt()` is 0 - a corrupt stored value would silently ask for a zero-track
 * mix, which the builder answers with nothing at all. Same guard, same reason as
 * `confirmedPoolBudget`.
 */
fun smartMixTrackTargetFor(length: Double): Int {
    val safe = if (length.isNaN()) 0.0 else length.coerceIn(0.0, 1.0)
    return (SMART_MIX_TARGET_MIN + safe * SMART_MIX_TARGET_SPAN).toInt()
}

// Anchor-family floor (see anchorFamilies). The window is long and the share is
// counted on raw plays because recency weighting was measured to invert the
// answer: the most recent plays are what the last mixes served, so BLL put the
// contaminated families ON TOP of the genuine small ones. The organic door uses a
// short window so a new, actively chosen taste can anchor within days.
private const val ANCHOR_SHARE_WINDOW_DAYS = 365L
private const val ANCHOR_MIN_SHARE = 0.01
private const val ANCHOR_ORGANIC_WINDOW_DAYS = 90L
private const val ANCHOR_ORGANIC_DOOR_PLAYS = 5

// Recomputed at most this often: the shares move by days, not by builds.
private const val ANCHOR_FAMILIES_TTL_MS = 6 * 60 * 60 * 1000L
private const val BLL_ARTIST_SCORE_LIMIT = 500

// Self-loaded library context (car path) is reused within this window so a Smart
// Mix immediately followed by a Genre Radio does not re-run the full library load.
private const val CONTEXT_SELF_LOAD_TTL_MS = 30_000L

/**
 * What a Smart Mix or a Genre Radio is built from: the listener's settings, the library maps, the
 * artist scores and the exclusions. Read at the start of a build, under the orchestrator's build
 * mutex, and the same instance serves every part of the build.
 */
@Singleton
class MixInputs @Inject constructor(
    private val musicRepository: MusicRepository,
    private val settingsRepository: SettingsRepository,
    private val playHistoryRepository: PlayHistoryRepository,
    private val smartListeningRepository: SmartListeningRepository,
    private val genreRepository: GenreRepository,
) {
    // ---- Library context (supplied by the phone, or self-loaded for the car) ----
    private val contentLoader = DiscoverContentLoader(musicRepository, genreRepository)
    var artistByUri = emptyMap<String, Artist>()
        private set
    var genreArtists = mapOf<String, List<String>>()
        private set
    var strictGenreArtists = mapOf<String, List<String>>()
        private set
    private var selfLoadedContextAtMs = 0L
    private var selfLoadedExcluded = emptySet<String>()

    // ---- BLL / decade scoring (self-loaded from local DB, cached) ----
    var bllArtistScoreMap = emptyMap<String, Double>()
        private set

    /** The artist names of the rows [bllArtistScoreMap] was built from, by URI, for the artist cooldown. */
    var bllArtistNames = emptyMap<String, String>()
        private set
    var artistDominantDecades = emptyMap<String, Int>()
        private set

    // ---- Smart-filter snapshot (refreshed per build) ----
    var smartArtistScoreMap = emptyMap<String, Double>()
        private set
    var artistExclusions = ArtistExclusions.NONE
        private set
    var excludedTrackUris = emptySet<String>()
        private set

    /**
     * Identity keys of the same suppressed tracks. A uri names one copy of a
     * recording and the catalogue routinely holds several, so a uri-only rejection
     * let the other copy back in: of 22 explicitly disliked tracks on a real
     * library, 5 also existed under a second uri.
     */
    var excludedTrackKeys = emptySet<String>()
        private set
    var anchorFamiliesCache = emptySet<String>()
        private set
    private var anchorFamiliesAtMs = 0L

    // ---- Tuning knobs (read fresh from settings per build) ----
    var smartMixVariety = 0.5
        private set
    var smartMixDiscovery = 0.5
        private set
    private var smartMixLength = 0.5
    var smartMixStrictness = 0.5
        private set

    suspend fun refreshTuning() {
        smartMixVariety = settingsRepository.smartMixVariety.first().toDouble()
        smartMixDiscovery = settingsRepository.smartMixDiscovery.first().toDouble()
        smartMixLength = settingsRepository.smartMixLength.first().toDouble()
        smartMixStrictness = settingsRepository.smartMixStrictness.first().toDouble()
    }

    suspend fun ensureContext(context: LibraryContext?) {
        if (context != null) {
            artistByUri = context.artistByUri
            genreArtists = context.genreArtists
            strictGenreArtists = context.strictGenreArtists
            return
        }
        // Car path: no UI-maintained context. Self-load via the same loader the
        // Discover screen uses, reusing a recent load within a short TTL so a Smart
        // Mix immediately followed by a Genre Radio does not reload the library.
        val fresh = artistByUri.isNotEmpty() &&
            selfLoadedExcluded == artistExclusions.uris &&
            System.currentTimeMillis() - selfLoadedContextAtMs < CONTEXT_SELF_LOAD_TTL_MS
        if (fresh) return
        val bundle = contentLoader.load(artistExclusions)
        artistByUri = bundle.mergedArtists.mapNotNull { artist ->
            artist.canonicalKey()?.let { it to artist }
        }.toMap()
        genreArtists = bundle.genreArtists
        strictGenreArtists = bundle.strictGenreArtists
        selfLoadedContextAtMs = System.currentTimeMillis()
        selfLoadedExcluded = artistExclusions.uris
        Log.d(TAG, "Self-loaded mix context: ${artistByUri.size} artists, ${genreArtists.size} genres")
    }

    suspend fun refreshSmartFiltersForMix() {
        artistExclusions = smartListeningRepository.artistExclusions(settingsRepository)
        if (settingsRepository.smartListeningEnabled.first()) {
            val metrics = smartListeningRepository.getArtistMetrics(days = ARTIST_SIGNAL_LOOKBACK_DAYS)
            val excludedTracks = smartListeningRepository.getMixExcludedTracks()
            excludedTrackUris = excludedTracks.uris
            excludedTrackKeys = excludedTracks.keys
            smartArtistScoreMap = metrics.mapValues { it.value.score }
        } else {
            excludedTrackUris = emptySet()
            excludedTrackKeys = emptySet()
            smartArtistScoreMap = emptyMap()
        }
        refreshAnchorFamilies()
    }

    /**
     * Which families may anchor a mix, cached because the underlying shares move by
     * days. Independent of the Smart Listening toggle: it reads plain play history,
     * not the preference-learning tables. A failure costs the floor, never the mix.
     */
    private suspend fun refreshAnchorFamilies() {
        val now = System.currentTimeMillis()
        if (now - anchorFamiliesAtMs < ANCHOR_FAMILIES_TTL_MS) return
        anchorFamiliesAtMs = now
        anchorFamiliesCache = tryOrElse({ e ->
            Log.w(TAG, "anchor families failed: ${e.message}")
            emptySet()
        }) {
            val families = anchorFamilies(
                rows = playHistoryRepository.getGenrePlayRows(
                    now - ANCHOR_SHARE_WINDOW_DAYS * MILLIS_PER_DAY
                ),
                organicRows = playHistoryRepository.getOrganicGenrePlayRows(
                    now - ANCHOR_ORGANIC_WINDOW_DAYS * MILLIS_PER_DAY
                ),
                minShare = ANCHOR_MIN_SHARE,
                organicDoorPlays = ANCHOR_ORGANIC_DOOR_PLAYS
            )
            Log.d(TAG, "anchor families: ${families.sorted()}")
            families
        }
    }

    suspend fun ensureBllArtistScoresLoaded() {
        if (bllArtistScoreMap.isNotEmpty()) return
        val rows = tryOrElse({ emptyList() }) {
            playHistoryRepository.getScoredArtists(days = 90, limit = BLL_ARTIST_SCORE_LIMIT)
        }
        bllArtistScoreMap = rows.toScoreMap()
        bllArtistNames = rows.associate { it.artistUri to it.artistName }
    }

    suspend fun ensureArtistDecadesLoaded() {
        if (artistDominantDecades.isNotEmpty()) return
        artistDominantDecades = tryOrElse({ emptyMap() }) {
            playHistoryRepository.getArtistDominantDecades(days = ARTIST_DECADE_LOOKBACK_DAYS)
        }
    }

    fun smartMixTrackTarget(): Int = smartMixTrackTargetFor(smartMixLength)

    /** Drops everything of the previous account, except the tuning, which the next build reads again. */
    fun reset() {
        artistByUri = emptyMap()
        genreArtists = emptyMap()
        strictGenreArtists = emptyMap()
        selfLoadedContextAtMs = 0L
        selfLoadedExcluded = emptySet()
        bllArtistScoreMap = emptyMap()
        bllArtistNames = emptyMap()
        artistDominantDecades = emptyMap()
        smartArtistScoreMap = emptyMap()
        artistExclusions = ArtistExclusions.NONE
        excludedTrackUris = emptySet()
        excludedTrackKeys = emptySet()
        anchorFamiliesCache = emptySet()
        anchorFamiliesAtMs = 0L
    }
}
