package controller.admin.settlement

import kotlinx.serialization.Serializable
import logic.SettlementReview
import logic.MediaRate
import logic.MediaTasks
import logic.MediaRow
import logic.mediaRates
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import logic.SettlementLogic
import logic.SettlementWorker
import model.Settlement
import neton.core.annotations.*
import neton.database.dsl.*
import table.SettlementTable

@Serializable
data class TickRequest(
    val batch: Int? = null,
)

@Serializable
data class TickResponse(
    val claimed: Int, val finalized: Int, val released: Int,
    val manualReview: Int, val retried: Int,
)

/**
 * 结算运维端点。
 *
 * [tick] 供运维手动催办与集成测试触发；**生产的周期调度由 application/infra 侧装配**
 * （worker 本身不耦合调度模块）。
 */
@Controller("/gateway/settlement")
class SettlementController(
    private val worker: SettlementWorker,
    private val settlementLogic: SettlementLogic,
) {

    @Get("/metering")
    @Permission("gateway:settlement:query")
    suspend fun metering(@Query before: Long = 0L, @Query filter: String = "pending", @Query orderId: Long = 0L): logic.MeterReport =
        logic.meterReport(before, filter, orderId)

    @Post("/metering/decision")
    @Permission("gateway:settlement:resolve")
    suspend fun decision(@Body request: logic.MeterDecision, identity: neton.core.interfaces.Identity): Boolean =
        logic.decideMeter(request, identity.id.toLong())

    @Get("/media")
    @Permission("gateway:settlement:query")
    suspend fun media(): List<MediaRow> = MediaTasks(settlementLogic).recent()

    @Get("/media-rates")
    @Permission("gateway:settlement:query")
    suspend fun rates(): List<MediaRate> = mediaRates()

    @Post("/media-rate")
    @Permission("gateway:price:update")
    suspend fun rate(@Body rate: MediaRate, identity: neton.core.interfaces.Identity): MediaRate {
        try { rate.validate() } catch (_: IllegalArgumentException) {
            logic.rejectField("mediaRate", logic.GatewayErrorCodes.PRICE_INVALID)
        }
        neton.database.dbContext().execute("""INSERT INTO gateway_media_rates(model,unit,sizes,kling_specs,updated_by,updated_at)
            VALUES(:model,:unit,:sizes,:specs,:actor,:now) ON CONFLICT(model) DO UPDATE SET unit=excluded.unit,
            sizes=excluded.sizes,kling_specs=excluded.kling_specs,updated_by=excluded.updated_by,updated_at=excluded.updated_at""",
            mapOf("model" to rate.model, "unit" to rate.unit, "sizes" to Json.encodeToString(rate.sizes), "specs" to Json.encodeToString(rate.kling),
                "actor" to identity.id.toLong(), "now" to kotlin.time.Clock.System.now().toEpochMilliseconds()))
        return rate
    }

    @Post("/tick")
    @Permission("gateway:settlement:tick")
    suspend fun tick(@Body request: TickRequest?): TickResponse {
        val r = worker.tick(SettlementWorker.Config(batch = request?.batch?.coerceIn(1, 100) ?: 20))
        return TickResponse(r.claimed, r.finalized, r.released, r.manualReview, r.retried)
    }

    @Post("/resolve")
    @Permission("gateway:settlement:resolve")
    suspend fun resolve(@Body request: SettlementReview, identity: neton.core.interfaces.Identity): Settlement =
        settlementLogic.resolve(request, identity.id.toLong())

    /** 待人工处理的结算（预留仍被持有，需要人工判断上游是否已计费）。 */
    @Get("/manual-review")
    @Permission("gateway:settlement:query")
    suspend fun manualReview(): List<Settlement> =
        SettlementTable.query { where { Settlement::status eq Settlement.MANUAL_REVIEW } }.list()

    @Get("/get/{settlementId}")
    @Permission("gateway:settlement:query")
    suspend fun get(@PathVariable settlementId: String): Settlement? =
        settlementLogic.bySid(settlementId)
}
