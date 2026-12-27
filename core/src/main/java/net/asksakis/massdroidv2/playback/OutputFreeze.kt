package net.asksakis.massdroidv2.playback

import net.asksakis.massdroidv2.data.sendspin.SendspinManager

/**
 * Freezes the output with its buffer kept, for more than one owner at a time.
 *
 * A call and a lost speaker can both freeze the output. Each owns a reason, and the engine
 * stays frozen until the last reason clears, so a call that ends in the middle of a
 * Bluetooth flap does not let the music out on the phone speaker.
 */
internal class OutputFreeze(private val sendspinManager: SendspinManager) {
    private val reasons = mutableSetOf<Reason>()

    enum class Reason { INTERRUPTION, ROUTE_LOSS }

    @Synchronized
    fun freeze(reason: Reason) {
        val wasEmpty = reasons.isEmpty()
        if (reasons.add(reason) && wasEmpty) sendspinManager.freezeOutput()
    }

    /** @return true if [reason] was actually holding a freeze. */
    @Synchronized
    fun release(reason: Reason): Boolean {
        if (!reasons.remove(reason)) return false
        if (reasons.isEmpty()) sendspinManager.unfreezeOutput()
        return true
    }

    @Synchronized
    fun clear() {
        if (reasons.isEmpty()) return
        reasons.clear()
        sendspinManager.unfreezeOutput()
    }
}
