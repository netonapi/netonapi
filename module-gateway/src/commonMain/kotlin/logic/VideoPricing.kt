package logic

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** Relative to the public request price and the selected channel's cost, in basis points. */
@Serializable
data class KlingSpec(
    val version: String, val seconds: Int, val mode: String, val audio: String,
    val saleBps: Int, val costBps: Int
) {
    fun validate() {
        require(version.matches(Regex("kling-[a-zA-Z0-9._-]{1,64}")))
        require(seconds in 1..3600 && mode in setOf("std","pro","4k"))
        require(audio in setOf("off","on","voice"))
        require(saleBps in 1..1_000_000 && costBps in 1..1_000_000)
    }

    fun matches(obj: JsonObject): Boolean {
        val sound = obj.text("sound") ?: "off"
        val requested = if ("voice_list" in obj) {
            require(sound == "on" && obj.getValue("voice_list").jsonArray.size in 1..2)
            "voice"
        } else sound
        return obj.text("version") == version && obj.text("seconds")?.toIntOrNull() == seconds &&
            (obj.text("mode") ?: "std") == mode && requested == audio
    }
}

internal fun scaleBps(value: Long, bps: Int): Long {
    require(value >= 0 && bps in 1..1_000_000 && value <= (Long.MAX_VALUE - 9999) / bps)
    return (value * bps + 9999) / 10000
}

/** Seedance reports generated tokens. Never infer billable tokens from the prompt or duration. */
internal fun seedanceUsage(raw: JsonObject?): Usage? {
    raw ?: return null
    fun number(field: String): Int? = (raw[field] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    val fields = listOf("completion_tokens","output_tokens","total_tokens").filter { it in raw }
    val counts = fields.map { number(it) ?: return null }.distinct()
    if (listOf("input_tokens","prompt_tokens").any { it in raw && number(it) != 0 }) return null
    return counts.singleOrNull()?.takeIf { it > 0 }?.let { Usage(completionTokens = it) }
}
