package net.asksakis.massdroidv2.domain.player

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.domain.model.Player
import org.junit.Test

/** The TV must not play on, or offer, a player that Music Assistant lists but cannot reach. */
class PlayTargetTest {

    private fun player(id: String, available: Boolean = true) =
        Player(playerId = id, displayName = id, available = available)

    private fun target(selected: Player?, players: List<Player>, awaited: String? = null, own: String? = null) =
        playTarget(chosenPlayer(selected, players, awaited), players, own)

    @Test
    fun `with nothing chosen the first available player is used, not the first listed`() {
        val players = listOf(player("offline", available = false), player("kitchen"), player("office"))

        assertThat(target(null, players)).isEqualTo(PlayTarget.Ready("kitchen"))
    }

    @Test
    fun `with nothing chosen the own player wins while it is available`() {
        assertThat(target(null, listOf(player("kitchen"), player("tv")), own = "tv"))
            .isEqualTo(PlayTarget.Ready("tv"))
        assertThat(target(null, listOf(player("kitchen"), player("tv", available = false)), own = "tv"))
            .isEqualTo(PlayTarget.Ready("kitchen"))
    }

    @Test
    fun `the selected player wins over the own and an earlier available one`() {
        val players = listOf(player("kitchen"), player("tv"), player("office"))

        assertThat(target(player("office"), players, own = "tv")).isEqualTo(PlayTarget.Ready("office"))
    }

    @Test
    fun `a chosen player deselected because it went offline is reported and no other takes its place`() {
        val players = listOf(player("kitchen"), player("tv"), player("office", available = false))

        assertThat(target(null, players, awaited = "office", own = "tv"))
            .isEqualTo(PlayTarget.SelectedOffline("office"))
    }

    @Test
    fun `an awaited player that is no longer listed does not block a play`() {
        assertThat(target(null, listOf(player("kitchen")), awaited = "gone")).isEqualTo(PlayTarget.Ready("kitchen"))
    }

    @Test
    fun `the selected player wins over an awaited one`() {
        val players = listOf(player("kitchen"), player("office", available = false))

        assertThat(target(player("kitchen"), players, awaited = "office")).isEqualTo(PlayTarget.Ready("kitchen"))
    }

    @Test
    fun `the list decides when the selection still holds an older availability`() {
        assertThat(target(player("office"), listOf(player("office", available = false))))
            .isEqualTo(PlayTarget.SelectedOffline("office"))
    }

    @Test
    fun `a selected player missing from the list is still used`() {
        // The list empties while the connection is down, and the selection survives it.
        assertThat(target(player("office"), emptyList())).isEqualTo(PlayTarget.Ready("office"))
    }

    @Test
    fun `with nothing chosen and every player offline there is no target`() {
        assertThat(target(null, listOf(player("a", available = false)), own = "a")).isEqualTo(PlayTarget.NoneAvailable)
        assertThat(target(null, emptyList())).isEqualTo(PlayTarget.NoneAvailable)
    }

    @Test
    fun `the switcher lists the available players by name`() {
        val players = listOf(player("Office"), player("attic", available = false), player("kitchen"))

        assertThat(switchablePlayers(players, null).map { it.playerId }).containsExactly("kitchen", "Office").inOrder()
    }

    @Test
    fun `the switcher keeps the selected player while it is offline`() {
        val players = listOf(player("Office"), player("attic", available = false), player("cellar", available = false))

        assertThat(switchablePlayers(players, "attic").map { it.playerId })
            .containsExactly("attic", "Office").inOrder()
    }
}
