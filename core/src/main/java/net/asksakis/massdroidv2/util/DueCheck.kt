package net.asksakis.massdroidv2.util

/**
 * Whether work that runs at most once per [intervalMs] is due at [now]. [last] is when it last
 * finished, null when it never has. A time in the future counts as due: the clock was set back.
 */
fun isDue(last: Long?, now: Long, intervalMs: Long): Boolean = last == null || now - last !in 0 until intervalMs
