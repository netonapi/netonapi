package job

import neton.core.component.NetonContext
import neton.jobs.Job
import neton.jobs.JobContext
import neton.jobs.JobExecutor
import neton.logging.Logger

/** 渠道定时测速：每 5 分钟探测全部启用渠道，结果写在渠道行上（V010）。单节点跑就够，多节点同时探是浪费。 */
@Job(id = "gateway-channel-probe", cron = "*/5 * * * *", lockTtlMs = 240_000)
class ChannelProbeJob(private val log: Logger, private val ctx: NetonContext) : JobExecutor {
    override suspend fun run(context: JobContext) {
        val probe = ctx.getOrNull(logic.ChannelProbeLogic::class) ?: return
        val n = probe.probeAllEnabled()
        log.info("gateway.channel.probe channels=$n")
    }
}

/**
 * 价源检查：每天 03:10 按后台配置的价源（gateway.pricing.source_*）比对官方价，只记录差异、不改价，
 * 有差异时概览与 /metrics（netonapi_price_pending_changes）提示，运营在「校准官方价」里确认后写入。
 */
@Job(id = "gateway-price-sync", cron = "10 3 * * *", lockTtlMs = 300_000)
class PriceSyncJob(private val log: Logger, private val ctx: NetonContext) : JobExecutor {
    override suspend fun run(context: JobContext) {
        val calibration = ctx.getOrNull(logic.PriceCalibrationLogic::class) ?: return
        calibration.check()
    }
}

/** 渠道成本同步：每 6 小时拉一次成本来源为「上游价目接口」的渠道（异常变动挂起待确认，见 ChannelCostSyncLogic）。 */
@Job(id = "gateway-channel-cost-sync", cron = "0 */6 * * *", lockTtlMs = 600_000)
class ChannelCostSyncJob(private val log: Logger, private val ctx: NetonContext) : JobExecutor {
    override suspend fun run(context: JobContext) {
        val sync = ctx.getOrNull(logic.ChannelCostSyncLogic::class) ?: return
        val r = sync.syncAll()
        log.info("gateway.channel.cost.sync channels=${r.size} updated=${r.sumOf { it.updated }} pending=${r.sumOf { it.pending }} failed=${r.count { it.error != null }}")
    }
}

/**
 * 能力验证：每 6 小时对 Gemini 渠道的每个模型做一次「带官方占位签名的两轮工具调用」探测，
 * 结果写入 V016 验证记录。占位兼容只在有效的通过记录下生效（neton-docs spec/ai.md §4.5.2）。
 */
@Job(id = "gateway-capability-verify", cron = "17 */6 * * *", lockTtlMs = 600_000)
class CapabilityVerifyJob(private val log: Logger, private val ctx: NetonContext) : JobExecutor {
    override suspend fun run(context: JobContext) {
        val verify = ctx.getOrNull(logic.ChannelVerificationLogic::class) ?: return
        val n = verify.verifyAllGeminiSignatureBypass()
        log.info("gateway.capability.verify gemini_signature_bypass targets=$n")
    }
}

/** 每分钟捞取到期结算。多实例依靠行锁、租约与状态条件防止重复入账。 */
@Job(id = "gateway-settlement-recovery", cron = "* * * * *", lockTtlMs = 55_000)
class SettlementRecoveryJob(private val log: Logger, private val ctx: NetonContext) : JobExecutor {
    override suspend fun run(context: JobContext) {
        val worker = checkNotNull(ctx.getOrNull(logic.SettlementWorker::class))
        val result = worker.tick()
        neton.database.dbContext().execute(
            "INSERT INTO gateway_settlement_recovery(id,last_scan_at) VALUES (1,:now) " +
                "ON CONFLICT(id) DO UPDATE SET last_scan_at = GREATEST(gateway_settlement_recovery.last_scan_at, excluded.last_scan_at)",
            mapOf("now" to kotlin.time.Clock.System.now().toEpochMilliseconds()),
        )
        if (result.claimed > 0) log.info("gateway.settlement.recovery $result")
    }
}
