package net.asksakis.massdroidv2.data.repository

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/*
 * How a value is read out of a Music Assistant config entry. Player, queue, provider and core
 * configs all send their entries in the same form.
 */

/**
 * What applies for this entry: the stored `value`, or the `default_value` while nothing is
 * stored. Some answers send the bare value instead of the entry.
 */
internal fun JsonElement?.configValue(): String? = when (this) {
    is JsonPrimitive -> contentOrNull
    else -> configField("value") ?: configField("default_value")
}

/** The text of one field of a config entry, null when the entry has no such field. */
internal fun JsonElement?.configField(name: String): String? =
    ((this as? JsonObject)?.get(name) as? JsonPrimitive)?.contentOrNull
