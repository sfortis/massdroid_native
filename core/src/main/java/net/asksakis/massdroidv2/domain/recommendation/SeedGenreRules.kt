package net.asksakis.massdroidv2.domain.recommendation

import androidx.annotation.VisibleForTesting
import net.asksakis.massdroidv2.domain.repository.SeedTrack

/**
 * What to call the finished mix, from the genres of ALL its seeds.
 *
 * Naming it after the primary seed alone is wrong: the primary is one artist of
 * eight, and the mix is built from the whole cluster. A primary tagged
 * "new wave" can anchor a cluster that is otherwise indie, and calling that a
 * "New wave mix" when indie plays is worse than saying nothing specific.
 *
 * So: the most common dominant genre among the seeds wins, but only if at least
 * two seeds agree on it. Otherwise the seeds genuinely disagree on the detail and
 * we fall back to the family they share ("rock"), which is vaguer but true.
 * Null when even that is unknown, and the caller then says nothing.
 */
@VisibleForTesting
internal fun mixLabel(seedGenres: List<List<String>>, family: String?): String? {
    // The PRIMARY seed is what the cluster was built around, so it names the
    // mix. A majority vote across all seeds sounds fairer but is not: umbrella
    // tags like "alternative" and "indie" appear as the lead genre of a great
    // many artists, so they win the vote in almost any rock-ish cluster. A
    // progressive-rock mix around Gazpacho (progressive rock / art rock /
    // crossover prog) came out named "alternative", as did a post-rock one
    // around Pg.lost, which tells the listener nothing about either.
    val primary = seedGenres.firstOrNull()?.let { dominantGenre(it) }
    if (primary != null && genreKey(primary) !in UMBRELLA_LABEL_KEYS) return primary

    // The primary itself is an umbrella (or has no mapped genre): fall back to
    // what the rest of the cluster agrees on, then to the family. A seed's genres
    // come from MusicBrainz or from the database, which spell one genre in
    // different ways, so the votes are counted per genreKey: "post-punk" and
    // "post punk" are one vote of two, not two votes of one.
    val labels = seedGenres.drop(1).mapNotNull { dominantGenre(it) }
        .filterNot { genreKey(it) in UMBRELLA_LABEL_KEYS }
    val votes = labels.groupingBy { genreKey(it) }.eachCount()
    // maxByOrNull on a map is order-dependent on ties; sort the tie away so the
    // same cluster always produces the same name.
    val winner = votes.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .firstOrNull()
    return when {
        winner != null && winner.value >= MIX_LABEL_MIN_AGREEMENT ->
            canonicalGenreSpellings(labels.groupingBy { it }.eachCount())[winner.key] ?: winner.key
        else -> primary ?: family
    }
}

private const val MIX_LABEL_MIN_AGREEMENT = 2

/**
 * Genres too broad to name a mix after. They are real genres and stay perfectly
 * usable for gating; they just say nothing when shown to a listener, and they
 * are common enough as a lead tag to win any vote they take part in.
 */
private val UMBRELLA_LABEL_KEYS = setOf(
    "alternative", "alternative rock", "indie", "rock", "pop", "electronic",
    "electronica", "dance", "experimental", "instrumental", "world"
).mapTo(mutableSetOf()) { genreKey(it) }

/**
 * Comparable genre keys, by [genreKey], because the spellings genuinely all occur:
 * this library holds 65 artists tagged `post rock` and 33 tagged `post-rock`, and
 * comparing them raw would treat the same scene as two. [genreKey] is Music
 * Assistant's own rule, so it also joins `postrock` and accented variants.
 */
internal fun genreKeys(genres: Iterable<String>): Set<String> =
    genres.mapTo(mutableSetOf()) { genreKey(it) }

/**
 * Splits the cluster into the seeds that share an exact genre with the primary and
 * the rest, which only share its family.
 *
 * A family is far too coarse to build a mix on. `rock` alone spans 33 genres, from
 * classic rock and rockabilly to shoegaze and post rock, so cluster membership by
 * family means a post-rock anchor and seven indie seeds form one "cluster" and the
 * indie similars then outnumber everything. Measured on a real build anchored on
 * God Is an Astronaut: 7 of 8 seeds were indie and only 2 of the resulting 33
 * tracks were post-rock.
 *
 * Family stays the OUTER boundary (that is what [seedJoinsCluster] decides) and
 * this only reorders inside it, so a scene with too few seeds of its own still
 * fills a mix from the wider family rather than failing. Stable on both sides:
 * the score-weighted and productive-first ordering the caller applies is preserved
 * within each group.
 */
@VisibleForTesting
internal fun partitionByExactGenre(
    seeds: List<SeedTrack>,
    primaryGenres: List<String>,
    genresOf: (SeedTrack) -> List<String>
): Pair<List<SeedTrack>, List<SeedTrack>> {
    val primaryKeys = genreKeys(primaryGenres)
    if (primaryKeys.isEmpty()) return emptyList<SeedTrack>() to seeds
    return seeds.partition { seed -> genreKeys(genresOf(seed)).any { it in primaryKeys } }
}

/**
 * The genre adjacency map with every genre, key and neighbour alike, reduced to
 * its [genreKey], so seed genres from MusicBrainz and stored genres compare.
 */
internal fun adjacencyByKey(adjacency: Map<String, Set<String>>): Map<String, Set<String>> {
    val out = HashMap<String, MutableSet<String>>()
    for ((genre, neighbours) in adjacency) {
        out.getOrPut(genreKey(genre)) { mutableSetOf() }.addAll(neighbours.map(::genreKey))
    }
    return out
}

@VisibleForTesting
internal fun genreTokens(genres: Iterable<String>): Set<String> =
    genres.flatMap { normalizeGenre(it).split(' ', '-') }
        .filter { it.length > 2 && it != "and" && it != "the" }
        .toSet()

/**
 * Loose token overlap for gating candidates against the seed cluster's genre
 * envelope: any shared or containing token passes ("tech house" vs "house",
 * "electro" vs "electronic"). Deliberately permissive: this is a safety net
 * against a whole foreign family (techno in an indie mix), not a strict filter.
 */
@VisibleForTesting
internal fun genresOverlapLoose(candidateGenres: Iterable<String>, envelopeTokens: Set<String>): Boolean {
    if (envelopeTokens.isEmpty()) return true
    return genreTokens(candidateGenres).any { c ->
        envelopeTokens.any { e -> c == e || c.contains(e) || e.contains(c) }
    }
}

/**
 * Candidate genre gate decision: the candidate's DOMINANT family (see
 * [dominantFamily]) must belong to the cluster envelope. The loose token
 * overlap only covers candidates whose tags are all unmapped.
 *
 * [candidateGenres] must be weight-ordered, which is what the genre resolvers
 * return (MusicBrainz reports genres by count and the resolver preserves it). The previous
 * any-family rule admitted an artist on their weakest tag, and on real mixes
 * that was the dominant source of bleed: `trance, electronic, ambient` passed
 * a lounge envelope, `darkwave, electronic, synthpop` passed a jazz/pop one.
 */
@VisibleForTesting
internal fun genreGatePasses(
    candidateGenres: List<String>,
    envelopeFamilies: Set<String>,
    envelopeTokens: Set<String>
): Boolean {
    val dominant = dominantFamily(candidateGenres)
    if (dominant != null && envelopeFamilies.isNotEmpty()) return dominant in envelopeFamilies
    return genresOverlapLoose(candidateGenres, envelopeTokens)
}
