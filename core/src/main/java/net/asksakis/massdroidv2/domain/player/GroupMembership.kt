package net.asksakis.massdroidv2.domain.player

import net.asksakis.massdroidv2.domain.model.Player

/**
 * A player's place among [players]. A group counts only when it has another member: Music
 * Assistant lists a leader among its own members, and `activeGroup` can be null for a grouped
 * player or set for a moment on a solo one.
 *
 * @property self the player itself, null while the list does not hold it.
 * @property leads whether it leads other players, so that the group plays its own queue.
 * @property leaderId the other player that has this one as a member.
 */
data class GroupMembership(val self: Player?, val leads: Boolean, val leaderId: String?) {
    val inGroup: Boolean get() = leads || leaderId != null

    companion object {
        fun of(playerId: String, players: List<Player>): GroupMembership {
            val self = players.firstOrNull { it.playerId == playerId }
            return GroupMembership(
                self = self,
                leads = self != null && leadsVolumeGroup(self),
                leaderId = players.firstOrNull { it.playerId != playerId && playerId in it.groupChilds }?.playerId,
            )
        }
    }
}
