package logic

import kotlinx.serialization.json.*
import neton.database.dbContext

/** No request text, generated content, raw headers or credential data is persisted. */
internal class MeterEvidence(val protocol: String) {
    var observeBytes = true
    var source = "UPSTREAM"
    var received = false
    var terminal = false
    var upstream: Long = 0
    var downstream: Long = 0
    var origin: String? = null
    var stage: String? = null
    var requestId: String? = null
        set(value) {
            field = value?.takeIf { it.matches(Regex("[A-Za-z0-9._:-]{1,128}")) && !it.startsWith("sk-") }
        }

    suspend fun save(sid: String) {
        dbContext().execute("""INSERT INTO gateway_meter_evidence
          (sid,protocol,upstream_ref,usage_source,usage_received,terminal_received,upstream_bytes,downstream_bytes,disconnect_origin,failure_stage)
          VALUES (:sid,:proto,:ref,:src,:got,:term,:up,:down,:origin,:stage)
          ON CONFLICT(sid) DO UPDATE SET protocol=excluded.protocol,upstream_ref=excluded.upstream_ref,
          usage_source=excluded.usage_source,usage_received=excluded.usage_received,terminal_received=excluded.terminal_received,
          upstream_bytes=excluded.upstream_bytes,downstream_bytes=excluded.downstream_bytes,
          disconnect_origin=excluded.disconnect_origin,failure_stage=excluded.failure_stage""",
          mapOf("sid" to sid,"proto" to protocol,"ref" to requestId,"src" to source,"got" to received,
              "term" to terminal,"up" to upstream.takeIf { observeBytes },"down" to downstream.takeIf { observeBytes },"origin" to origin,"stage" to stage))
    }
}

/** Only for OpenAI chat when the caller opted out of visible usage. */
internal class HideUsage {
    private val events = logic.protocol.SseEventFramer()
    fun feed(text: String) = buildString {
        for (data in events.frame(text)) {
            val obj = runCatching { Json.parseToJsonElement(data) as? JsonObject }.getOrNull()
            if (obj != null && "usage" in obj) {
                if ((obj["choices"] as? JsonArray)?.isEmpty() == true) continue
                append("data: ").append(JsonObject(obj - "usage")).append("\n\n")
            } else append("data: ").append(data).append("\n\n")
        }
    }
}

internal fun isDownstreamDisconnect(e: Throwable): Boolean {
        val n = (e::class.simpleName ?: "") + " " + (e.message ?: "")
        return listOf("IOException", "Closed", "Broken", "pipe", "reset", "ClosedWriteChannel", "ChannelWrite")
            .any { n.contains(it, ignoreCase = true) }
    }
