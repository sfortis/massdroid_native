package net.asksakis.massdroidv2.domain.recommendation

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Pins the two genre gaps left after the schema 21 spelling merge: the library search
 * compared raw names with SQL `LIKE`, so "synth pop" missed the stored "synthpop", and the
 * Discover family rules matched " pop" as a word, so "synthpop" fell out of the pop family
 * that "synth pop" belonged to.
 */
class GenreSearchAndFamilyTest {

    private val stored = listOf("synthpop", "post rock", "rock", "hip hop", "trip-hop", "electronic")

    @Test
    fun `a search finds a stored genre whatever its spacing or hyphens`() {
        assertThat(genreNamesMatching("synth pop", stored)).containsExactly("synthpop")
        assertThat(genreNamesMatching("Synth-Pop", stored)).containsExactly("synthpop")
        assertThat(genreNamesMatching("hiphop", stored)).containsExactly("hip hop")
    }

    @Test
    fun `a search is still a substring match`() {
        assertThat(genreNamesMatching("rock", stored)).containsExactly("post rock", "rock")
        assertThat(genreNamesMatching("hop", stored)).containsExactly("hip hop", "trip-hop")
    }

    @Test
    fun `a query with no letters or digits finds nothing instead of everything`() {
        assertThat(genreNamesMatching(" - ", stored)).isEmpty()
    }

    @Test
    fun `items are matched by their name and keep their order`() {
        val serverGenres = listOf(41 to "Punk", 33 to "Metal", 47 to "Rock", 30 to "Heavy Metal")
        assertThat(genresMatching("METAL", serverGenres) { it.second }.map { it.first })
            .containsExactly(33, 30).inOrder()
    }

    @Test
    fun `glued, spaced and hyphenated spellings land in the same family`() {
        assertThat(listOf("synthpop", "synth pop", "synth-pop").map(::familyOrGenreKey).distinct())
            .containsExactly("electronic")
        assertThat(listOf("postrock", "post rock", "post-rock").map(::familyOrGenreKey).distinct())
            .containsExactly("rock")
        assertThat(listOf("postpunk", "post punk", "post-punk").map(::familyOrGenreKey).distinct())
            .containsExactly("rock")
        assertThat(familyOrGenreKey("nu metal")).isEqualTo("metal")
    }

    @Test
    fun `Discover groups genres by the families of the mixes`() {
        for (genre in listOf("hip hop", "drum and bass", "singer-songwriter", "indie", "deep house")) {
            assertThat(familyOrGenreKey(genre)).isEqualTo(dominantFamily(listOf(genre)))
        }
    }

    @Test
    fun `a genre outside every family is a group of its own under any spelling`() {
        assertThat(dominantFamily(listOf("spoken word"))).isNull()
        assertThat(familyOrGenreKey("Spoken Word")).isEqualTo(familyOrGenreKey("spoken-word"))
        assertThat(familyOrGenreKey("Spoken Word")).isNotEqualTo(familyOrGenreKey("audiobook"))
        assertThat(familyOrGenreKey(" ")).isEmpty()
    }
}
