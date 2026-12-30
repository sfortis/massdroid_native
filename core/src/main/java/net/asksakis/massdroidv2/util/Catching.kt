package net.asksakis.massdroidv2.util

import kotlinx.coroutines.CancellationException

/**
 * [block]'s value, or [onFailure]'s when it throws. A cancellation passes through, which a plain
 * catch of [Exception] in a coroutine would swallow: the coroutine would then carry on with work
 * that nobody waits for any more.
 */
inline fun <T> tryOrElse(onFailure: (Exception) -> T, block: () -> T): T =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onFailure(e)
    }
