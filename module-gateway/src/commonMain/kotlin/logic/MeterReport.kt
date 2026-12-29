package logic

import kotlinx.serialization.Serializable
import neton.database.dbContext
import neton.database.dsl.*

@Serializable
data class MeterDecision(val sid: String, val decision: String, val reason: String, val amount: Long? = null)

@Serializable
data class MeterRow(
    val id: Long, val sid: String, val user: Long, val key: Long, val channel: Long?, val model: String,
    val state: String, val charged: Long, val cost: Long?, val original: Long, val costStatus: String,
    val usageLog: Long?, val protocol: String?, val upstreamRef: String?, val source: String?,
    val received: String?, val terminal: String?, val upstreamBytes: Long?, val downstreamBytes: Long?,
    val origin: String?, val stage: String?, val decisions: String?, val created: Long,
)

@Serializable
data class MeterAlert(val dimension: String, val subject: Long, val hits: Long)

@Serializable
data class MeterReport(
    val margin: Long, val unknown: Long, val exposedRevenue: Long, val estimated: Long,
    val estimatedCost: Long, val lost: Long, val pending: Long,
    val alerts: List<MeterAlert>, val rows: List<MeterRow>,
)

internal suspend fun meterReport(before: Long, filter: String, orderId: Long): MeterReport {
    val db = dbContext()
    val stats = db.fetchAll("""SELECT
        coalesce(sum(charged-cost) FILTER (WHERE cost_status IN ('METERED','RECONCILED','NOT_INCURRED')),0)::bigint margin,
        count(*) FILTER (WHERE cost_status='UNKNOWN') unknown_count,
        coalesce(sum(charged) FILTER (WHERE cost_status='UNKNOWN'),0)::bigint exposed,
        count(*) FILTER (WHERE cost_status='ESTIMATED') estimates,
        coalesce(sum(cost) FILTER (WHERE cost_status='ESTIMATED'),0)::bigint estimated_cost,
        coalesce(sum(cost) FILTER (WHERE outcome='undelivered' AND cost_status IN ('METERED','RECONCILED')),0)::bigint lost,
        count(*) FILTER (WHERE decision IS NULL AND (cost_status='UNKNOWN' OR cost>charged)) pending
        FROM gateway_meter_report WHERE status IN ('FINALIZED','RELEASED')""",emptyMap()).single()
    val alerts = db.fetchAll("""SELECT x.kind,x.subject,count(*) hits FROM gateway_meter_report r
        CROSS JOIN LATERAL (VALUES ('USER',user_id),('KEY',token_id),('CHANNEL',channel_id)) x(kind,subject)
        WHERE created_at >= :cutoff AND status IN ('FINALIZED','RELEASED','MANUAL_REVIEW')
          AND (cost_status='UNKNOWN' OR failure_stage='METERING') AND x.subject IS NOT NULL
        GROUP BY x.kind,x.subject HAVING count(*)>=3 ORDER BY hits DESC,x.kind,x.subject LIMIT 50""",
        mapOf("cutoff" to kotlin.time.Clock.System.now().toEpochMilliseconds()-86400000L)).map {
        MeterAlert(it.stringOrNull("kind")!!,it.longOrNull("subject")!!,it.longOrNull("hits")!!)
    }
    val predicate = when (filter) {
        "pending" -> "status IN ('FINALIZED','RELEASED') AND decision IS NULL AND (cost_status='UNKNOWN' OR cost>charged)"
        "history" -> "decision IS NOT NULL"
        "all" -> "true"
        "unknown" -> "cost_status='UNKNOWN' AND status IN ('FINALIZED','RELEASED','MANUAL_REVIEW')"
        else -> rejectField("filter",GatewayErrorCodes.SETTLEMENT_REVIEW_INVALID)
    }
    val rows = db.fetchAll("""SELECT r.*,usage_received::text got,terminal_received::text ended,
       (SELECT string_agg(concat_ws(' ',decision,amount,actor_id,created_at,reason),chr(10) ORDER BY id)
          FROM gateway_meter_decisions WHERE sid=r.sid) history
       FROM gateway_meter_report r WHERE ($predicate) AND id<:cursorId AND (CAST(:oid AS bigint)=0 OR id=:oid)
       ORDER BY id DESC LIMIT 50""", mapOf("cursorId" to if (before>0) before else Long.MAX_VALUE,"oid" to orderId)).map {
        val state=it.stringOrNull("cost_status")!!
        MeterRow(it.longOrNull("id")!!,it.stringOrNull("sid")!!,it.longOrNull("user_id")!!,
            it.longOrNull("token_id")!!,it.longOrNull("channel_id"),it.stringOrNull("request_model")!!,
            it.stringOrNull("status")!!,it.longOrNull("charged")!!,
            if (state=="UNKNOWN") null else it.longOrNull("cost"),it.longOrNull("original_cost")!!,state,
            it.longOrNull("log_id"),it.stringOrNull("protocol"),it.stringOrNull("upstream_ref"),it.stringOrNull("usage_source"),
            it.stringOrNull("got"),it.stringOrNull("ended"),it.longOrNull("upstream_bytes"),it.longOrNull("downstream_bytes"),
            it.stringOrNull("disconnect_origin"),it.stringOrNull("failure_stage"),it.stringOrNull("history"),it.longOrNull("created_at")!!)
    }
    return MeterReport(stats.longOrNull("margin")!!,stats.longOrNull("unknown_count")!!,stats.longOrNull("exposed")!!,
        stats.longOrNull("estimates")!!,stats.longOrNull("estimated_cost")!!,stats.longOrNull("lost")!!,
        stats.longOrNull("pending")!!,alerts,rows)
}

// Procurement-only decisions are append-only and never call Finance or resume a settled order.
internal suspend fun decideMeter(d: MeterDecision, actor: Long): Boolean {
    fun invalid(): Nothing = rejectField("decision",GatewayErrorCodes.SETTLEMENT_REVIEW_INVALID)
    if (d.reason.trim().length !in 1..500 || d.sid.length !in 1..32 || actor<=0) invalid()
    val db=dbContext()
    return db.transaction {
        if (db.fetchAll("SELECT id FROM gateway_settlements WHERE settlement_id=:sid AND status IN ('FINALIZED','RELEASED') FOR UPDATE",
                mapOf("sid" to d.sid)).isEmpty()) invalid()
        val row=db.fetchAll("SELECT * FROM gateway_meter_report WHERE sid=:sid",mapOf("sid" to d.sid)).single()
        val state=row.stringOrNull("cost_status")
        val ack=row.stringOrNull("decision")==null && d.amount==null
        val amountOk=d.amount!=null && d.amount in 0..9007199254740991L
        val allowed=when(d.decision) {
            "ACK_UNKNOWN" -> ack && state=="UNKNOWN"
            "ACK_LOSS" -> ack && row.longOrNull("cost")!! > row.longOrNull("charged")!!
            "ESTIMATED" -> amountOk && state=="UNKNOWN"
            "RECONCILED" -> amountOk && state in setOf("METERED","UNKNOWN","ESTIMATED")
            else -> false
        }
        if (!allowed) invalid()
        db.execute("""INSERT INTO gateway_meter_decisions(sid,actor_id,decision,reason,amount)
          VALUES (:sid,:actor,:action,:reason,:amount)""",mapOf("sid" to d.sid,"actor" to actor,"action" to d.decision,
          "reason" to d.reason.trim(),"amount" to d.amount))==1L
    }
}
