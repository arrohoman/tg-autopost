package autopost.telegram

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** TDLib options the app reads from `updateOption`. */
object TdOptions {
    const val CAPTION_LENGTH_MAX: String = "message_caption_length_max"

    /** The caption limit from an `updateOption`, or null for any other update or a value that is not a sensible number. */
    fun captionLimit(update: JsonObject): Int? {
        if (update["@type"]?.jsonPrimitive?.contentOrNull != "updateOption") return null
        if (update["name"]?.jsonPrimitive?.contentOrNull != CAPTION_LENGTH_MAX) return null
        val value = runCatching { update["value"]?.jsonObject }.getOrNull() ?: return null
        if (value["@type"]?.jsonPrimitive?.contentOrNull != "optionValueInteger") return null
        // TDLib sends int64 values as strings in JSON.
        return value["value"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()?.takeIf { it in 1..MAX_SENSIBLE }?.toInt()
    }

    private const val MAX_SENSIBLE = 100_000L
}
