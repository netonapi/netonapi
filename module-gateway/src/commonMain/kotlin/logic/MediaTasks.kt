@file:OptIn(neton.ai.ExperimentalNetonAiApi::class)
package logic

import neton.ai.adapter.video.VideoWire
import neton.ai.adapter.NativeImageModel
import neton.ai.adapter.ImageProtocol
import neton.ai.adapter.WanImages
import neton.ai.adapter.openaicompatible.OpenAiVideoWire
import neton.ai.adapter.video.RemoteVideo

import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import model.Channel
import model.Settlement
import neton.ai.*
import neton.http.client.*
import neton.ai.adapter.openaicompatible.OpenAiCompatibleProvider
import neton.core.http.HttpContext
import neton.database.dbContext
import neton.database.dsl.*
import neton.security.digest.Sha256
import table.ChannelKeyTable
import table.ChannelTable

@Serializable
data class MediaRow(
    val id: String, val model: String, val userId: Long, val tokenId: Long, val channelId: Long?,
    val state: String, val settlement: String, val reserved: Long, val charged: Long, val cost: Long,
    val evidence: String?, val createdAt: Long, val endpoint: String,
    val progress: Int?, val protocol: String?, val parentId: String?,
)

private fun nowMs() = kotlin.time.Clock.System.now().toEpochMilliseconds()

internal class RemixSource(val sid: String, val channel: Long, val key: Long, val remote: String, val model: String,
                          val meter: MediaMeter, val origin: String)

internal class MediaTasks(private val ledger: SettlementLogic) {
    suspend fun recent(): List<MediaRow> = dbContext().fetchAll("""
        SELECT s.*, j.state,j.progress,j.protocol,j.parent_sid FROM gateway_settlements s LEFT JOIN gateway_video_jobs j ON s.settlement_id=j.sid
        WHERE endpoint IN ('/v1/videos','/v1/images/generations','/v1/images/edits')
        ORDER BY created_at DESC, id DESC LIMIT 100
    """.trimIndent(), emptyMap()).map {
        val status = it.stringOrNull("status")!!
        MediaRow(it.stringOrNull("settlement_id")!!, it.stringOrNull("request_model")!!,
            it.longOrNull("user_id")!!, it.longOrNull("token_id")!!, it.longOrNull("channel_id"),
            it.stringOrNull("state") ?: status,
            status, it.longOrNull("reserved_amount")!!, it.longOrNull("charged")!!, it.longOrNull("cost")!!,
            it.stringOrNull("usage_json"), it.longOrNull("created_at")!!, it.stringOrNull("endpoint")!!,
            it.longOrNull("progress")?.toInt(), it.stringOrNull("protocol"), it.stringOrNull("parent_sid"))
    }

    private class Task(val s: Settlement, val remote: String, val key: Long, val origin: String,
                       val state: String, val progress: Int?, val protocol: String) {
        val sid get() = s.settlementId
        fun publicJson() = buildJsonObject {
            put("id", sid)
            put("object", if (protocol == "image_wan") "image.task" else "video")
            put("model", s.requestModel)
            val visible = when {
                s.status == Settlement.FINALIZED -> "completed"
                state == "cancelled" -> "cancelled"
                s.status == Settlement.RELEASED || state == "failed" -> "failed"
                s.status == Settlement.MANUAL_REVIEW -> "failed"
                state == "completed" -> "in_progress"
                else -> state
            }
            put("status", visible)
            progress?.let { put("progress", it) }
            if (visible == "failed") putJsonObject("error") {
                put("code", "generation_failed")
                put("message", "Media generation failed or expired")
            }
            if (visible == "completed") s.usageJson?.let {
                val evidence = Json.parseToJsonElement(it).jsonObject
                if (evidence["unit"]?.jsonPrimitive?.content == "SECOND") put("seconds", evidence.getValue("quantity"))
            }
        }.toString()
    }

    private suspend fun task(sid: String): Task? {
        val s = ledger.bySid(sid) ?: return null
        val row = dbContext().fetchAll("SELECT * FROM gateway_video_jobs WHERE sid=:sid", mapOf("sid" to sid)).firstOrNull() ?: return null
        return Task(s, row.stringOrNull("remote_id")!!, row.longOrNull("channel_key_id")!!,
            row.stringOrNull("origin_hash")!!, row.stringOrNull("state")!!, row.longOrNull("progress")?.toInt(), row.stringOrNull("protocol")!!)
    }

    suspend fun source(id: String, user: Long, token: Long): RemixSource? {
        val t = task(id) ?: return null
        if (t.s.userId != user || t.s.tokenId != token || t.s.status != Settlement.FINALIZED ||
            t.state != "completed" || t.protocol != "openai") return null
        val meter = Json.decodeFromJsonElement<MediaMeter>(Json.parseToJsonElement(t.s.pricingSnapshot).jsonObject.getValue("media"))
        return RemixSource(id, t.s.channelId!!, t.key, t.remote, t.s.requestModel, meter, t.origin)
    }

    suspend fun submitImage(sid: String, channel: Channel, key: Long, raw: String) {
        val id = WanImages.taskId(Json.parseToJsonElement(raw).jsonObject)
        val now = nowMs()
        val rows = dbContext().execute("""INSERT INTO gateway_video_jobs(sid,remote_id,protocol,channel_key_id,origin_hash,state,next_poll,updated_at)
            VALUES(:sid,:rid,'image_wan',:kid,:origin,'queued',:now,:now) ON CONFLICT DO NOTHING""",
            mapOf("sid" to sid,"rid" to id,"kid" to key,"origin" to Sha256.hex(channel.apiBase()),"now" to now))
        require(rows == 1L)
    }

    suspend fun image(sid: String, user: Long, token: Long, allowed: String, poll: Boolean = true): JsonObject? {
        if (!sid.matches(Regex("[a-f0-9]{32}"))) return null
        val initial = task(sid) ?: return null
        if (initial.protocol != "image_wan" || initial.s.userId != user || initial.s.tokenId != token ||
            (allowed.isNotBlank() && initial.s.requestModel !in ModelRoutes.csv(allowed))) return null
        if (poll) {
            try { refresh(initial,false) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* retain lease and retry via worker */ }
        }
        val t = task(sid) ?: return null
        val public = Json.parseToJsonElement(t.publicJson()).jsonObject
        if (t.s.status != Settlement.FINALIZED) return public
        val row = dbContext().fetchAll("""SELECT image_result FROM gateway_video_jobs
            WHERE sid=:sid AND result_expires_at>:now""",mapOf("sid" to sid,"now" to nowMs())).firstOrNull()
        val result = row?.stringOrNull("image_result")
            ?: return JsonObject(public + ("status" to JsonPrimitive("expired")))
        return JsonObject(public + Json.parseToJsonElement(GatewayCrypto.open(result)).jsonObject)
    }

    private suspend fun refreshImage(t: Task) {
        val job = withTimeoutOrNull(8000) {
            upstream(t) { channel, http, key ->
                NativeImageModel("relay",t.s.upstreamModel,http,channel.apiBase(),ImageProtocol.DashScope) {
                    mapOf("Authorization" to "Bearer $key")
                }.poll(t.remote)
            }
        } ?: return
        val result = job.result?.normalized()
        val now = nowMs()
        val db = dbContext()
        db.transaction {
            val rows = db.execute("""UPDATE gateway_video_jobs SET state=:state,updated_at=:now,
                image_result=:result,result_expires_at=:expiry
                WHERE sid=:sid AND state IN ('queued','in_progress') AND
                  EXISTS (SELECT 1 FROM gateway_settlements WHERE settlement_id=:sid AND status='UPSTREAM_STARTED')""",
                mapOf("state" to job.state,"now" to now,"result" to result?.let(GatewayCrypto::seal),
                    "expiry" to if (result == null) null else now + 86_400_000L,"sid" to t.sid))
            if (rows != 1L) return@transaction
            when (job.state) {
                "completed" -> {
                    val meter = Json.decodeFromJsonElement<MediaMeter>(Json.parseToJsonElement(t.s.pricingSnapshot).jsonObject.getValue("media"))
                    complete(t.s,meter,imageCount(checkNotNull(result)),UsageExtractor.fromJson(result), proof = MeterEvidence(t.protocol))
                }
                "failed","cancelled" -> ledger.requestRelease(t.sid,Settlement.UPSTREAM_STARTED)
            }
        }
        settle(t.sid)
    }

    suspend fun submitted(sid: String, channel: Channel, key: Long, body: String, protocol: String, parent: String?): String {
        val json = Json.parseToJsonElement(body).jsonObject
        val remote = VideoWire(protocol, "video").id(json)
        require(remote.length <= 256)
        if (protocol !in setOf("video_gemini", "video_vertex")) VideoHandle(AiModelId("upstream", "video"), remote)
        val now = nowMs()
        val inserted = dbContext().execute("""INSERT INTO gateway_video_jobs(sid,remote_id,protocol,parent_sid,channel_key_id,origin_hash,state,next_poll,updated_at)
            VALUES(:sid,:rid,:proto,:parent,:kid,:origin,'queued',:now,:now) ON CONFLICT DO NOTHING""",
            mapOf("sid" to sid, "rid" to remote, "proto" to protocol, "parent" to parent, "kid" to key, "origin" to Sha256.hex(channel.apiBase()), "now" to now))
        require(inserted == 1L)
        val t = checkNotNull(task(sid))
        if (protocol == "openai" && json.text("status") != null) {
            val job = try {
                OpenAiVideoWire.decode(AiModelId("upstream", t.s.upstreamModel), json)
            } catch (_: AiException) { null }
            if (job != null && job.status.terminal) update(t, job.status, job.progress, job.usage.videoSeconds)
        }
        return checkNotNull(task(sid)).publicJson()
    }

    private suspend fun <T> upstream(t: Task, block: suspend (Channel, HttpClient, String) -> T): T {
        val channel = checkNotNull(ChannelTable.get(checkNotNull(t.s.channelId)))
        val key = checkNotNull(ChannelKeyTable.get(t.key))
        check(key.channelId == channel.id && key.status == 1 && channel.status == 1 &&
            channel.type == (if (t.protocol == "image_wan") "qwen" else "openai_compatible") && Sha256.hex(channel.apiBase()) == t.origin)
        return RelayEngine.withChannelClient(channel) { http ->
            val plain = GatewayCrypto.open(key.apiKey)
            require('|' !in plain || t.protocol in setOf(NativeVideo.KLING, NativeVideo.IMAGE, NativeVideo.JIMENG))
            block(channel, http, if (t.protocol == "video_vertex") logic.protocol.vertex.VertexAuth.bearer(plain) else plain)
        }
    }

    private fun sdk(t: Task, channel: Channel, http: HttpClient, key: String): AiVideoModel =
        OpenAiCompatibleProvider("upstream", http, channel.apiBase() + "/v1", key,
            videoCancellation = "video_cancel" in channel.capabilities.split(',')).videoModel(t.s.upstreamModel)

    private suspend fun native(t: Task, channel: Channel, http: HttpClient, key: String) =
        VideoWire(t.protocol, t.s.upstreamModel).poll(http, channel.apiBase(), key, t.remote)

    suspend fun read(sid: String, user: Long, token: Long, cancel: Boolean, content: HttpContext?, allowedModels: String, nativeProtocol: String? = null): String? {
        if (!sid.matches(Regex("[a-f0-9]{32}"))) return null
        val t = task(sid)?.takeIf { it.s.userId == user && it.s.tokenId == token } ?: return null
        if (t.protocol == "image_wan") return null
        if (nativeProtocol != null && t.protocol != nativeProtocol) return null
        if (allowedModels.isNotBlank() && t.s.requestModel !in allowedModels.split(',').map { it.trim() }) return null
        if (content != null) {
            if (t.s.status != Settlement.FINALIZED || t.state != "completed") return null
            upstream(t) { channel, http, key ->
                content.response.contentType = "video/mp4"
                content.response.header("Cache-Control", "private, no-store")
                if (t.protocol == "openai") {
                    val video = sdk(t, channel, http, key)
                    content.response.stream {
                        video.content(VideoHandle(video.model, t.remote)).collect { writeChunk(it) }
                    }
                } else {
                    // Re-read expiring URLs. Never forward authorization to an arbitrary output host.
                    val output = native(t, channel, http, key)
                    output.inline?.let { return@upstream content.response.write(it) }
                    val url = requireNotNull(output.url)
                    require(url.startsWith("https://"))
                    val headers = if (t.protocol == "video_gemini" && url.startsWith(channel.apiBase() + "/"))
                        neton.core.http.HttpHeaders.from(mapOf("x-goog-api-key" to key)) else neton.core.http.HttpHeaders.EMPTY
                    val stream = http.stream(HttpClientRequest(HttpClientMethod.Get, url, headers))
                    content.response.stream {
                        var end = false
                        var received = false
                        stream.collect {
                            when (it) {
                                is HttpClientStreamChunk.Start -> check(it.statusCode == 200)
                                is HttpClientStreamChunk.Bytes -> if (it.bytes.isNotEmpty()) { writeChunk(it.bytes); received = true }
                                is HttpClientStreamChunk.Text -> error("invalid video content")
                                is HttpClientStreamChunk.End -> end = true
                            }
                        }
                        check(end && received)
                    }
                }
            }
            return ""
        }
        val result = refresh(t, cancel)
        val current = checkNotNull(task(sid))
        val json = current.publicJson()
        if (nativeProtocol == null) return json
        val url = if (current.s.status == Settlement.FINALIZED && current.state == "completed") {
            val output = result ?: withTimeoutOrNull(8000) {
                upstream(current) { channel, http, key -> native(current, channel, http, key) }
            }
            checkNotNull(output?.url?.takeIf { it.startsWith("https://") })
        } else null
        return NativeVideo.response(nativeProtocol, json, url)
    }

    suspend fun sweep() {
        dbContext().execute("UPDATE gateway_video_jobs SET image_result=NULL WHERE image_result IS NOT NULL AND result_expires_at<=:now",mapOf("now" to nowMs()))
        val due = dbContext().fetchAll("""SELECT j.sid FROM gateway_video_jobs j JOIN gateway_settlements s ON s.settlement_id=j.sid
            WHERE s.status='UPSTREAM_STARTED' AND j.state IN ('queued','in_progress') AND j.next_poll<=:now
            ORDER BY j.next_poll LIMIT 20""", mapOf("now" to nowMs()))
        due.chunked(5).forEach { batch ->
            coroutineScope {
                batch.map { row -> launch {
                    try {
                        task(row.stringOrNull("sid")!!)?.let { refresh(it, false) }
                    } catch (e: CancellationException) { throw e }
                      catch (_: Exception) { /* lease expires; later attempts or the financial deadline recover it */ }
                } }.joinAll()
            }
        }
    }

    private suspend fun refresh(t: Task, cancel: Boolean): RemoteVideo? {
        if (t.s.status != Settlement.UPSTREAM_STARTED || t.state !in setOf("queued","in_progress")) return null
        val now = nowMs()
        if (!cancel && dbContext().execute("""UPDATE gateway_video_jobs SET next_poll=:next
            WHERE sid=:sid AND next_poll<=:now AND state IN ('queued','in_progress')""",
            mapOf("next" to now + (if (t.protocol == "image_wan") 3000L else 10_000L), "sid" to t.sid, "now" to now)) != 1L) return null
        if (t.protocol == "image_wan") {
            refreshImage(t)
            return null
        }
        val job = try {
            withTimeoutOrNull(8000) { upstream(t) { channel, http, key ->
                if (t.protocol == "openai") {
                    val video = sdk(t, channel, http, key)
                    val handle = VideoHandle(video.model, t.remote)
                    val job = if (cancel) video.cancel(handle) else video.poll(handle)
                    RemoteVideo(job.status, job.progress, job.usage.videoSeconds, null)
                } else {
                    require(!cancel)
                    native(t, channel, http, key)
                }
            } }
        } catch (e: CancellationException) { throw e }
          catch (e: Exception) { if (cancel) throw e else null }
        if (job == null) {
            if (cancel) error("cancel unconfirmed")
            return null
        }
        val missing = t.protocol != "openai" && job.status == VideoStatus.Succeeded &&
            job.inline == null && job.url?.startsWith("https://") != true
        update(t, job.status, job.progress, job.seconds, job.usage.tokens.raw, missing)
        return job
    }

    private suspend fun update(t: Task, status: VideoStatus, progress: Int?, seconds: Double?, rawUsage: JsonObject? = null, missing: Boolean = false) {
        val state = when (status) {
            VideoStatus.Queued -> "queued"
            VideoStatus.Running -> "in_progress"
            VideoStatus.Succeeded -> "completed"
            VideoStatus.Failed -> "failed"
            VideoStatus.Cancelled -> "cancelled"
        }
        val db = dbContext()
        val sid = t.sid
        db.transaction {
            val changed = db.execute("""UPDATE gateway_video_jobs SET state=:st,progress=:pct,updated_at=:now
                WHERE sid=:sid AND state IN ('queued','in_progress')""",
                mapOf("sid" to sid, "st" to state, "pct" to progress, "now" to nowMs()))
            if (changed != 1L || !status.terminal) return@transaction
            if (status == VideoStatus.Succeeded) {
                val meter = Json.decodeFromJsonElement<MediaMeter>(Json.parseToJsonElement(t.s.pricingSnapshot).jsonObject.getValue("media"))
                val count = if (meter.unit != "SECOND") 1 else seconds?.toInt()?.takeIf { it.toDouble() == seconds } ?: 0
                val usage = if (meter.videoTokens) seedanceUsage(rawUsage) else Usage()
                complete(t.s, meter, count, usage, seconds, missing, MeterEvidence(t.protocol))
            } else ledger.requestRelease(sid, Settlement.UPSTREAM_STARTED)
        }
        if (status.terminal) settle(sid)
    }

    suspend fun complete(s: Settlement, meter: MediaMeter, quantity: Int, usage: Usage?, seconds: Double? = null, missing: Boolean = false,
                         proof: MeterEvidence, deliver: (suspend () -> Unit)? = null) {
        proof.terminal = true
        proof.source = "MEDIA"
        proof.received = quantity > 0 && (!meter.videoTokens || usage != null)
        proof.observeBytes = deliver != null
        val amount = runCatching { meter.amounts(checkNotNull(snapshotPrice(s.pricingSnapshot)), usage, quantity) }.getOrNull()
        if (amount == null) {
            proof.stage = "METERING"
            proof.save(s.settlementId)
            ledger.markManualReview(s.settlementId, Settlement.UPSTREAM_STARTED, Settlement.ACTION_RELEASE, "unverified media quantity")
            return
        }
        val u = usage ?: Usage()
        val evidence = meter.evidence(quantity, u, seconds)
        val failure = when {
            missing -> "video output unavailable"
            !meter.matchesDuration(seconds) -> "Kling duration outside requested tier"
            amount.charged > s.reservedAmount -> "media charge exceeds reservation"
            else -> null
        }
        if (failure != null) {
            proof.stage = "MEDIA_VALIDATION"
            proof.save(s.settlementId)
            ledger.releaseUndelivered(s.settlementId, evidence, amount.cost, failure)
            return
        }
        try {
            deliver?.invoke()
        } catch (e: Throwable) {
            proof.stage = "WRITE"
            proof.origin = if (isDownstreamDisconnect(e)) "DOWNSTREAM" else "GATEWAY"
            dbContext().transaction {
                proof.save(s.settlementId)
                ledger.releaseUndelivered(s.settlementId, evidence, amount.cost, "image delivery failed")
            }
            throw e
        }
        proof.save(s.settlementId)
        ledger.markFinalizePending(s.settlementId, evidence, amount.charged, amount.cost,
            "ok", true, s.channelId, s.upstreamModel, latencyMs = nowMs() - (s.createdAt ?: nowMs()), usage = u)
    }

    suspend fun settle(sid: String) {
        when (ledger.bySid(sid)?.status) {
            Settlement.FINALIZE_PENDING -> ledger.finalize(sid)
            Settlement.RELEASE_PENDING -> ledger.release(sid)
        }
    }
}
