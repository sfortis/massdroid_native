package net.asksakis.massdroidv2.domain.info

/**
 * [text] with its HTML entities as plain characters.
 *
 * Some music providers escape their descriptions, and some escape them more than once: Deezer
 * sends "&amp;amp;" for one ampersand. The ampersand is therefore decoded until none is left escaped.
 */
fun decodeTextEntities(text: String): String {
    if ('&' !in text) return text
    var decoded = text
    while (AMPERSAND in decoded) decoded = decoded.replace(AMPERSAND, "&")
    return ENTITIES.entries.fold(decoded) { result, (entity, character) -> result.replace(entity, character) }
}

private const val AMPERSAND = "&amp;"

private val ENTITIES = mapOf(
    "&quot;" to "\"",
    "&#39;" to "'",
    "&#039;" to "'",
    "&apos;" to "'",
    "&nbsp;" to " ",
    "&lt;" to "<",
    "&gt;" to ">"
)
