package logic

import kotlinx.serialization.json.*
import neton.ai.adapter.video.VideoProtocol

internal val videoProtocols = VideoProtocol.entries.filter { it != VideoProtocol.OpenAI }.map { it.code }.toSet()

internal fun videoProtocol(csv: String, image: Boolean): String {
    val protocols = csv.split(',').map { it.trim() }.filter { it in videoProtocols }
    require(protocols.size <= 1)
    return (VideoProtocol.entries.firstOrNull { it.code == protocols.firstOrNull() } ?: VideoProtocol.OpenAI).route(image)
}

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
