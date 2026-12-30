package net.asksakis.massdroidv2.domain.recommendation

import androidx.annotation.VisibleForTesting

/**
 * Static genre -> family mapping, covering what Music Assistant, MusicBrainz and
 * ID3 tags actually report. Deterministic family comparison replaces token
 * heuristics wherever both sides carry mapped tags: "techno" and "indie rock"
 * disagree by FAMILY, not by fragile substring luck. Unmapped tags fall back to
 * the loose token overlap at the call site.
 *
 * Families are a coarse safety net (is this the same musical world?), not a
 * taxonomy: border genres are placed with the scene they surface with
 * (shoegaze/dream pop with rock, psytrance with electronic).
 */
@Suppress("StringLiteralDuplication")
private val GENRE_FAMILY: Map<String, String> = buildMap {
    fun family(name: String, vararg genres: String) = genres.forEach { put(it, name) }
    family(
        "rock",
        "alternative", "alternative rock", "art rock", "blues rock", "britpop",
        "classic rock", "dream pop", "folk rock", "garage rock", "glam rock",
        "grunge", "hard rock", "indie", "indie pop", "indie rock", "krautrock",
        "new wave", "noise rock", "pop rock", "post punk", "post rock",
        "progressive", "progressive rock", "psychedelic", "psychedelic rock",
        "rock", "rockabilly", "shoegaze", "soft rock", "southern rock",
        "space rock", "stoner rock"
    )
    family(
        "punk",
        "emo", "hardcore", "hardcore punk", "melodic hardcore", "pop punk",
        "post hardcore", "punk", "punk rock", "screamo"
    )
    family(
        "metal",
        "alternative metal", "atmospheric black metal", "black metal",
        "brutal death metal", "death metal", "deathcore", "depressive black metal", "doom metal",
        "folk metal", "gothic metal", "grindcore", "heavy metal",
        "industrial metal", "mathcore", "melodic death metal", "melodic metal",
        "metal", "metalcore", "nu metal", "post metal", "power metal",
        "progressive metal", "sludge", "speed metal", "symphonic metal",
        "technical death metal", "thrash metal", "viking metal"
    )
    family(
        "electronic",
        "breakbeat", "breakcore", "club", "dance", "deep house",
        "drum and bass", "dubstep", "electro", "electronic", "electronica",
        "electropop", "glitch", "house", "idm", "minimal", "progressive trance",
        "psytrance", "synth pop", "synthpop", "tech house", "techno", "trance",
        // The synthwave scene. "wave" is NOT in GLUED_SUFFIX_FAMILY on purpose
        // (it spans new wave / darkwave / synthwave, which sit in three different
        // families), so every member is listed here by hand. Measured on a real
        // library: synthwave was the most-dropped lead tag of all, 14 artists.
        "chillwave", "dreamwave", "electroclash", "new retro wave", "retrowave",
        "synthwave"
    )
    // Synth pop / electropop sit with ELECTRONIC, not pop: they surface with
    // the electronic scene, and keeping them under "pop" let
    // darkwave/synthpop acts (NNHMN, Das Beat, Alphaville) into a vintage
    // jazz-pop mix through their weakest tag.
    family("pop", "ballad", "disco", "pop")
    family("hip hop", "hip hop", "rap", "underground hip hop")
    family("jazz", "acid jazz", "fusion", "jazz", "jazz fusion", "nu jazz", "smooth jazz", "swing")
    family("classical", "baroque", "classical", "contemporary classical", "neoclassical")
    family(
        "folk",
        "acoustic", "americana", "celtic", "folk", "indie folk", "neofolk",
        "singer songwriter"
    )
    family("country", "alt country", "country")
    family("blues", "blues")
    family("soul", "funk", "rhythm and blues", "rnb", "soul")
    family("reggae", "dub", "reggae", "ska")
    family("world", "latin", "mpb", "world")
    family(
        "chill",
        "ambient", "chillout", "dark ambient", "downtempo", "easy listening",
        "lounge", "new age", "trip hop"
    )
    family("experimental", "avant garde", "drone", "experimental", "noise")
    family(
        "goth",
        "dark electro", "darkwave", "ebm", "ethereal", "goth", "gothic rock",
        "industrial", "industrial rock",
        // Cold/minimal synth is the darkwave side of the synth revival, not the
        // synthwave side: it surfaces with Ash Code / NNHMN / Hante., not with
        // The Midnight. Co-occurrence on the real library agrees independently
        // (minimal synth -> goth 44%).
        "coldwave", "minimal synth", "minimal wave"
    )
    // Genres no suffix rule can reach. "blackgaze"/"doomgaze" are metal despite
    // the shoegaze root ("gaze" is not a suffix rule: it would also catch
    // shoegaze, which is rock). "psychill" is psychedelic ambient, not trance.
    family("metal", "blackgaze", "doomgaze")
    family("chill", "psychill")
    family("world", "bossa nova")
    // "noise pop" would fall to pop on the last word, but it is the Jesus and
    // Mary Chain lineage: indie/rock with noise, not pop.
    family("rock", "noise pop")
}

/**
 * [GENRE_FAMILY] keyed by [genreKey], the rule Music Assistant uses to tell genre
 * names apart. The spaced lookup misses glued and accented spellings, and the
 * glued-suffix rule then guessed from the last letters: "postpunk" fell to punk
 * while "post punk" is rock. One genre must land in one family however it is
 * spelled, so an exact key match is tried before any guessing.
 */
private val GENRE_FAMILY_BY_KEY: Map<String, String> = GENRE_FAMILY.mapKeys { (name, _) -> genreKey(name) }

// Glued-suffix fallback for single-word genres outside the curated map
// ("synthpop", "dubstep", "blackgaze"-style coinages). Order matters: more
// specific suffixes first ("punk" before "rock" never collides here because
// endsWith checks the full ordered list). Ambiguous suffixes ("wave" spans new
// wave/darkwave/synthwave, "core" spans punk and metal) are deliberately absent.
private val GLUED_SUFFIX_FAMILY: List<Pair<String, String>> = listOf(
    "punk" to "punk",
    "rock" to "rock",
    "metal" to "metal",
    "step" to "electronic",
    "tronica" to "electronic",
    "techno" to "electronic",
    "house" to "electronic",
    "trance" to "electronic",
    "hop" to "hip hop",
    "pop" to "pop",
    "jazz" to "jazz",
    "folk" to "folk",
    "billy" to "rock"
)

/**
 * Family of one normalized genre, or null. Resolution chain, from exact to
 * structural (so it generalizes to ANY user's provider/ID3 genres, not just
 * the curated ones): exact curated entry -> the same entry under another
 * spelling ([GENRE_FAMILY_BY_KEY]) -> last significant word looked up in the
 * map ("deep tech house" -> "house" -> electronic, "greek rock" -> rock) ->
 * glued suffix ("dreampunk" -> punk).
 */
private fun familyOf(normalized: String): String? {
    GENRE_FAMILY[normalized]?.let { return it }
    GENRE_FAMILY_BY_KEY[genreKey(normalized)]?.let { return it }
    val lastWord = normalized.substringAfterLast(' ')
    if (lastWord != normalized) GENRE_FAMILY[lastWord]?.let { return it }
    return GLUED_SUFFIX_FAMILY.firstOrNull { (suffix, _) ->
        normalized.length > suffix.length && normalized.endsWith(suffix)
    }?.second
}

/** [familyOf] for a raw genre name: lowercased, with hyphens read as spaces. */
private fun familyOfGenre(genre: String): String? = familyOf(normalizeGenre(genre).replace('-', ' '))

/** The family of [genre] for grouping; a genre outside every family forms a group of its own. */
internal fun familyOrGenreKey(genre: String): String = familyOfGenre(genre) ?: genreKey(genre)

/** Families of the mapped tags in [genres]; unmapped tags contribute nothing. */
@VisibleForTesting
internal fun genreFamilies(genres: Iterable<String>): Set<String> =
    genres.mapNotNull { familyOfGenre(it) }.toSet()

/**
 * Families that sit next to each other closely enough that a mix anchored on
 * one should still accept the other: shared repertoire, shared players, shared
 * audience. Deliberately tiny and symmetric. It exists to stop false drops the
 * dominant-family rule would otherwise cause (a retro-soul act like Lake Street
 * Dive or Paloma Faith being thrown out of a vintage jazz/swing mix), NOT to
 * re-open the leaks the rule closes: chill and electronic are NOT adjacent,
 * which is what kept trance and IDM out of a lounge mix.
 */
private val ADJACENT_FAMILIES: Map<String, Set<String>> = mapOf(
    "jazz" to setOf("soul", "blues"),
    "soul" to setOf("jazz", "blues"),
    "blues" to setOf("jazz", "soul"),
    "folk" to setOf("country"),
    "country" to setOf("folk")
)

/** [families] plus the families that neighbour them (see [ADJACENT_FAMILIES]). */
@VisibleForTesting
internal fun withAdjacentFamilies(families: Set<String>): Set<String> =
    if (families.isEmpty()) families
    else families + families.flatMap { ADJACENT_FAMILIES[it].orEmpty() }

/**
 * The family of the FIRST mapped tag, i.e. what the artist mostly is.
 * MusicBrainz and Music Assistant both report genres weight-descending and the
 * resolvers preserve that order, so tag #1 is the dominant genre and later tags
 * are side notes.
 * Comparing the WHOLE family set let an artist into a mix through their
 * weakest tag (Robert Miles `trance, electronic, ambient` entered a lounge mix
 * on "ambient"; NNHMN `darkwave, electronic, synthpop` entered a swing mix on
 * "synthpop"), so the gate uses this instead. Null when no tag is mapped.
 */
@VisibleForTesting
internal fun dominantFamily(genres: Iterable<String>): String? =
    genres.firstNotNullOfOrNull { familyOfGenre(it) }

/**
 * How a candidate stands against the families a mix is anchored on.
 *
 * The three cases are different kinds of evidence and a mix treats them
 * differently, which is why this is not a boolean.
 *
 * [OFF] means we know what the candidate plays and it is something else. That is
 * a demotion, not a rejection, because a family is a coarse label (17 of them
 * over ~160 genres) and it disagrees with the server's own notion of a
 * neighbourhood often enough to empty a pool. Measured on a real library: an
 * `industrial` seed had 70 similar artists and NOT ONE shared its family, and a
 * `jazz` seed had 99 similars of which 45 resolved to chill and 25 to
 * electronic against 8 to jazz. Those neighbours are right and the label is
 * what disagrees, so dropping them left the mix to fill from other seeds'
 * unrelated neighbourhoods instead.
 *
 * [UNKNOWN] is a worse bet: of 2742 similars whose genres resolve to nothing
 * the listener had ever played 592 (22%), against 3952 of 6287 describable ones
 * (63%) at the same average similarity rank. It used to be excluded, which left
 * mixes to well-known artists, so it now takes the family of the seed that found
 * it and may not open a mix (see `candidateFit` in SeedTrackMixGenerator).
 */
internal enum class FamilyMatch { ON, OFF, UNKNOWN }

/**
 * Where [genres] sits relative to [coreFamilies]. Everything is [FamilyMatch.ON]
 * when the mix is not anchored on any family, since there is nothing to disagree
 * with.
 */
internal fun classifyFamily(genres: Iterable<String>, coreFamilies: Set<String>): FamilyMatch {
    if (coreFamilies.isEmpty()) return FamilyMatch.ON
    val family = dominantFamily(genres) ?: return FamilyMatch.UNKNOWN
    return if (family in coreFamilies) FamilyMatch.ON else FamilyMatch.OFF
}

/**
 * The first genre that [dominantFamily] would resolve on, i.e. what the artist
 * mostly IS, kept as the genre itself rather than its family. Used to name a mix
 * for the user ("Post punk mix ready"), where "rock" would be uselessly broad.
 *
 * Skips leading unmapped tags on purpose: mood/format tags like "instrumental" or
 * "soundtrack" often sort first but say nothing about the genre. Null when no tag
 * maps at all, and the caller should then say nothing rather than guess.
 */
@VisibleForTesting
internal fun dominantGenre(genres: Iterable<String>): String? =
    genres.firstOrNull { familyOfGenre(it) != null }
        ?.let { normalizeGenre(it) }

/**
 * Reorder an UNORDERED genre list so that the best-represented family comes
 * first, making [dominantFamily] meaningful on it.
 *
 * Resolved genres arrive weight-descending, but the DB's `artist_genres` is a set
 * (alphabetical, deduplicated), and reading "the first tag" there is reading the
 * alphabet: IAMX is stored as `alternative, electronic, house, psychedelic,
 * synthpop, trance`, so it counted as ROCK because "alternative" sorts first,
 * even though four of its six tags are electronic. Ties keep the original
 * order, so the result is deterministic.
 */
@VisibleForTesting
internal fun orderByFamilyFrequency(genres: List<String>): List<String> {
    if (genres.size < 2) return genres
    val counts = genres.groupingBy { familyOfGenre(it) }.eachCount()
    return genres.sortedByDescending { counts[familyOfGenre(it)] ?: 0 }
}
