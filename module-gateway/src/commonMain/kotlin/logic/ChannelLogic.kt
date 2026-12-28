package logic

import controller.admin.channel.dto.ChannelModelVO
import controller.admin.channel.dto.ConfigureChannelModelRequest
import controller.admin.channel.dto.ModelRouteItem
import model.Channel
import neton.core.http.HttpException
import neton.core.http.NetonErrorCode
import neton.database.dbContext
import model.ChannelKey
import neton.database.dsl.*
import neton.logging.Logger
import table.ChannelKeyTable
import table.ChannelTable

@neton.core.annotations.Logic(logger = "logic.gateway-channel")
class ChannelLogic(private val log: Logger) {

    // 渠道的启用 / 分组 / 服务清单决定各分组能用哪些模型：写入后清查价缓存（PriceBook）
    suspend fun create(channel: Channel): Long = ChannelTable.insert(channel).id.also { PriceBook.invalidate() }

    suspend fun get(id: Long): Channel? = ChannelTable.get(id)

    suspend fun updateSettings(id: Long, transform: (Channel) -> Channel) {
        dbContext().transaction {
            val channel = transform(lock(id))
            for (model in ModelRoutes.csv(channel.models)) {
                if (ChannelModelDiscounts.find(id, ModelRoutes.upstreamModel(channel, model)) == null) {
                    ChannelModelDiscounts.required()
                }
            }
            ChannelTable.update(channel)
        }
        RelayEngine.channelClients?.evict(id)
        PriceBook.invalidate()
    }

    suspend fun updateSupportedModels(id: Long, models: List<String>) {
        ChannelTable.query { where { Channel::id eq id } }.update {
            set(Channel::supportedModels, models.joinToString(","))
        }
    }

    suspend fun recordProbe(id: Long, result: ChannelProbeResult) {
        ChannelTable.query { where { Channel::id eq id } }.update {
            set(Channel::lastProbeAt, nowMillis())
            set(Channel::lastProbeMs, result.latencyMs)
            set(Channel::lastProbeOk, if (result.ok) 1 else 0)
            set(Channel::lastProbeError, result.error?.take(512))
        }
    }

    suspend fun modelConfig(channel: Channel): List<ChannelModelVO> {
        val enabled = ModelRoutes.csv(channel.models).map { ModelRoutes.upstreamModel(channel, it) }.toSet()
        val discounts = ChannelModelDiscounts.forChannel(channel.id)
        val models = ModelRoutes.csv(channel.supportedModels) + ModelRoutes.mappingOf(channel.modelMapping).values +
            enabled + discounts.keys
        return models.distinct().sorted().map { ChannelModelVO(it, discounts[it], it in enabled, RelayRouter.scoped(channel,it).joinToString(",")) }
    }

    suspend fun configureModel(request: ConfigureChannelModelRequest) {
        val upstream = request.model.trim()
        if (upstream.isEmpty() || ',' in upstream) rejectField("model", GatewayErrorCodes.MODEL_REQUIRED)
        val discount = request.costDiscount?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { PricingCalc.requireRatio(it, "costDiscount") }
        if (request.enabled && discount == null) ChannelModelDiscounts.required()
        dbContext().transaction {
            val channel = lock(request.channelId)
            val models = ModelRoutes.csv(channel.models)
            val mapping = ModelRoutes.mappingOf(channel.modelMapping)
            val aliases = mapping.keys.filter { ModelRoutes.upstreamModel(channel, it) == upstream }
            val requests = aliases.ifEmpty { listOf(upstream) }
            val next = if (request.enabled) {
                (models + requests).distinct()
            } else {
                models.filterNot { ModelRoutes.upstreamModel(channel, it) == upstream }
            }
            if (discount == null) ChannelModelDiscounts.clear(channel.id, upstream)
            else ChannelModelDiscounts.save(channel.id, upstream, discount)
            val caps = request.capabilities?.let { RelayRouter.configure(channel, upstream, it) } ?: channel.capabilities
            if (models != next || caps != channel.capabilities)
                ChannelTable.update(channel.copy(models = next.joinToString(","), capabilities = caps))
        }
        PriceBook.invalidate()
    }

    suspend fun saveModelRoutes(model: String, routes: List<ModelRouteItem>) {
        dbContext().transaction {
            val channels = list().sortedBy { it.id }.map { lock(it.id) }
            val selected = routes.associateBy { it.channelId }
            for (channel in channels) {
                val route = selected[channel.id] ?: continue
                val upstream = route.upstreamModel?.trim()?.takeIf { it.isNotEmpty() } ?: model
                val discount = route.costDiscount?.trim()?.takeIf { it.isNotEmpty() }
                if (discount != null) {
                    ChannelModelDiscounts.save(channel.id, upstream, PricingCalc.requireRatio(discount, "costDiscount"))
                } else if (ChannelModelDiscounts.find(channel.id, upstream) == null) {
                    ChannelModelDiscounts.required()
                }
            }
            ModelRoutes.apply(channels, model, selected.mapValues { it.value.upstreamModel }).forEach { ChannelTable.update(it) }
        }
        PriceBook.invalidate()
    }

    private suspend fun lock(id: Long): Channel {
        dbContext().execute("SELECT id FROM gateway_channels WHERE id = :id FOR UPDATE", mapOf("id" to id))
        return get(id) ?: throw HttpException(NetonErrorCode.RESOURCE_NOT_FOUND, GatewayErrorCodes.CHANNEL_NOT_FOUND)
    }

    suspend fun delete(id: Long) {
        ChannelTable.destroy(id)
        RelayEngine.channelClients?.evict(id)
        PriceBook.invalidate()
        log.info("gateway channel deleted id=$id")
    }

    suspend fun list(): List<Channel> = ChannelTable.findAll()

    suspend fun listEnabled(): List<Channel> =
        ChannelTable.query { where { Channel::status eq 1 } }.list()

    /** 停用 / 挂起（status ≠ 1）的渠道不再有流量：客户端随即退役，不等空闲回收。 */
    suspend fun updateStatus(id: Long, status: Int) {
        ChannelTable.query { where { Channel::id eq id } }.update {
            set(Channel::status, status)
        }
        if (status != 1) RelayEngine.channelClients?.evict(id)
        PriceBook.invalidate()
    }

    // ===== Key 管理 =====

    suspend fun listKeys(channelId: Long): List<ChannelKey> =
        ChannelKeyTable.query { where { ChannelKey::channelId eq channelId } }.list()

    /** 入库前加密（配置了主密钥时）；明文不落库。 */
    suspend fun addKey(channelId: Long, apiKey: String): Long =
        ChannelKeyTable.insert(ChannelKey(channelId = channelId, apiKey = GatewayCrypto.seal(apiKey))).id

    suspend fun deleteKey(id: Long) { ChannelKeyTable.destroy(id) }

    /** 选 Key 并解密——调用方拿到的是可直接用于上游认证的明文，DB 内仍是密文。 */
    suspend fun pickKey(channelId: Long, videoSigning: Boolean = false): ChannelKey? =
        pickAvailable(listKeys(channelId))?.let { it.copy(apiKey = GatewayCrypto.open(it.apiKey)) }
            ?.takeIf { videoSigning || '|' !in it.apiKey }

    // ===== 容错：失败计数 / 自动禁用 / 渠道挂起（FailurePolicy 应用侧） =====

    /**
     * 记一次 Key 失败：列级 CAS 自增 fail_count（并发不丢计数），达阈值自动禁用（status=2）；
     * 渠道全部 Key 失效则挂起。重读最新行避免整对象覆盖（Codex 评审 #3）。
     */
    suspend fun recordKeyFailure(keyId: Long, error: String?) {
        repeat(5) {
            val cur = ChannelKeyTable.get(keyId) ?: return
            if (cur.status != 1) return  // 已被禁用，不再累计
            val newCount = FailurePolicy.nextFailCount(cur.failCount, success = false)
            val disable = FailurePolicy.shouldDisableKey(newCount)
            val updated = ChannelKeyTable.query {
                where { and(ChannelKey::id eq keyId, ChannelKey::failCount eq cur.failCount, ChannelKey::status eq 1) }
            }.update {
                set(ChannelKey::failCount, newCount)
                set(ChannelKey::status, if (disable) 2 else 1)
                set(ChannelKey::lastUsedAt, nowMillis())  // 失败也更新 → LRU 轮转到其他 Key，不死磕坏 Key
                set(ChannelKey::lastError, error?.take(500))
            }
            if (updated > 0) {
                if (disable) {
                    log.warn("gateway key auto-disabled channel=${cur.channelId} key=$keyId failCount=$newCount")
                    maybeSuspendChannel(cur.channelId)
                }
                return
            }
        }
    }

    /** 记一次成功：仅当 status=1 时清零 fail_count（不复活已禁用 Key），列级更新。 */
    suspend fun recordKeySuccess(keyId: Long) {
        ChannelKeyTable.query {
            where { and(ChannelKey::id eq keyId, ChannelKey::status eq 1) }
        }.update {
            set(ChannelKey::failCount, 0)
            set(ChannelKey::lastUsedAt, nowMillis())
            set(ChannelKey::lastError, null)
        }
    }

    private suspend fun maybeSuspendChannel(channelId: Long) {
        if (FailurePolicy.shouldSuspendChannel(listKeys(channelId))) {
            updateStatus(channelId, 2)
            log.warn("gateway channel auto-suspended channel=$channelId (no usable key)")
        }
    }

    /**
     * 管理端手动恢复：渠道启用 + 仅复位**自动禁用**（status=2）的 Key；
     * 手动禁用（status=0）保持不动（保留人工语义，Codex 评审 #3）。
     */
    suspend fun reviveChannel(channelId: Long) {
        listKeys(channelId).filter { it.status == 2 }.forEach {
            ChannelKeyTable.update(it.copy(status = 1, failCount = 0, lastError = null))
        }
        updateStatus(channelId, 1)
    }

    /**
     * 渠道 429 冷却：把 cooldown_until 抬到 now+backoff（取较大值，不缩短已有冷却）。
     * 冷却期内该渠道不参与候选（RelayRouter 过滤），避免立即重试被限流的上游。
     */
    suspend fun recordChannelCooldown(channelId: Long, backoffMs: Long = COOLDOWN_MS) {
        val until = nowMillis() + backoffMs
        neton.database.dbContext().execute(
            "UPDATE gateway_channels SET cooldown_until = GREATEST(cooldown_until, :until) WHERE id = :id",
            mapOf("until" to until, "id" to channelId),
        )
        log.warn("gateway channel 429 cooldown channel=$channelId until=$until")
    }

    private fun nowMillis(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

    companion object {
        /** 429 冷却退避时长（ms）。 */
        const val COOLDOWN_MS: Long = 30_000L

        /** 选择策略纯函数：只取 status=1，按 lastUsedAt 轮转（最久未用优先）。 */
        fun pickAvailable(keys: List<ChannelKey>): ChannelKey? =
            keys.filter { it.status == 1 }.minByOrNull { it.lastUsedAt ?: 0L }
    }
}
