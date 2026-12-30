package net.asksakis.massdroidv2.domain.player

import com.google.common.truth.Truth.assertThat
import net.asksakis.massdroidv2.domain.model.Player
import org.junit.Test

class GroupMembershipTest {

    private fun player(id: String, vararg members: String) =
        Player(playerId = id, displayName = id, groupChilds = members.toList())

    private fun membership(vararg players: Player) = GroupMembership.of("phone", players.toList())

    @Test
    fun `a player that lists only itself is solo`() {
        val solo = membership(player("phone", "phone"), player("hall", "hall", "kitchen"))

        assertThat(solo.inGroup).isFalse()
        assertThat(solo.self?.playerId).isEqualTo("phone")
    }

    @Test
    fun `a leader lists others, a member is listed by its leader`() {
        val leading = membership(player("phone", "phone", "hall"), player("hall"))
        val member = membership(player("phone"), player("hall", "hall", "phone"))

        assertThat(leading.leads).isTrue()
        assertThat(leading.leaderId).isNull()
        assertThat(member.leads).isFalse()
        assertThat(member.leaderId).isEqualTo("hall")
        assertThat(member.inGroup).isTrue()
    }

    @Test
    fun `a member is grouped even before the list holds its own player`() {
        val unknown = membership(player("hall", "hall", "phone"))

        assertThat(unknown.self).isNull()
        assertThat(unknown.inGroup).isTrue()
    }
}
