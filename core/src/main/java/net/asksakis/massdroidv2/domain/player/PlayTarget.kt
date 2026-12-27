package net.asksakis.massdroidv2.domain.player

import net.asksakis.massdroidv2.domain.model.Player

/** Where a play from a browsing screen goes, or why it cannot start. */
sealed interface PlayTarget {
    data class Ready(val playerId: String) : PlayTarget

    /** The player the user chose is offline. Another speaker must not start in its place. */
    data class SelectedOffline(val playerName: String) : PlayTarget

    /** Nothing is selected and no player is available. */
    data object NoneAvailable : PlayTarget
}

/**
 * The player the user chose: the selected one, or while nothing is selected the [awaitedPlayerId]
 * the repository selects again when it is back. Null when there is neither, or when the awaited
 * player is no longer listed.
 */
fun chosenPlayer(selected: Player?, players: List<Player>, awaitedPlayerId: String?): Player? {
    // The list is updated by every event, the selection only by those of its own player.
    val id = selected?.playerId ?: awaitedPlayerId
    return players.firstOrNull { it.playerId == id } ?: selected
}

/**
 * The [chosen] player. While there is none, this device's own player when it is available,
 * because another speaker can be in another room, and then the first available one. Music
 * Assistant keeps listing players that are offline, so the first of the list can be one of them.
 */
fun playTarget(chosen: Player?, players: List<Player>, ownPlayerId: String?): PlayTarget {
    if (chosen != null) {
        return if (chosen.available) PlayTarget.Ready(chosen.playerId) else PlayTarget.SelectedOffline(chosen.displayName)
    }
    val available = players.filter { it.available }
    val target = available.firstOrNull { it.playerId == ownPlayerId } ?: available.firstOrNull()
    return target?.let { PlayTarget.Ready(it.playerId) } ?: PlayTarget.NoneAvailable
}

/**
 * The players a switcher lists, by name: the available ones, and the selected one even when it
 * is offline, so the list still shows what is selected.
 */
fun switchablePlayers(players: List<Player>, selectedPlayerId: String?): List<Player> =
    players.filter { it.available || it.playerId == selectedPlayerId }.sortedBy { it.displayName.lowercase() }
