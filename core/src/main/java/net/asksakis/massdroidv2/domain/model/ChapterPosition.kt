package net.asksakis.massdroidv2.domain.model

/** A position reported exactly on a boundary counts as the chapter that starts there. */
private const val CHAPTER_BOUNDARY_EPSILON_S = 0.001

/**
 * The index of the chapter that holds [positionSeconds], or -1 when there are no chapters. A
 * position before the first chapter counts as the first one.
 */
fun List<Chapter>.indexAt(positionSeconds: Double): Int =
    if (isEmpty()) -1 else indexOfLast { positionSeconds + CHAPTER_BOUNDARY_EPSILON_S >= it.start }.coerceAtLeast(0)
