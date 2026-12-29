package logic

import model.GatewayToken
import model.Settlement
import model.UsageLog
import neton.database.dsl.*
import neton.logging.Logger
import neton.security.random.SecureRandom
import table.SettlementTable
import table.UsageLogTable

/**
 * durable settlement 状态机（V004）。设计见 `docs/V004-durable-settlement-design.md`。
 *
 * 核心不变量：
 *  - 资金占位先行——RESERVED 提交后才允许调上游；
 *  - 幂等键**稳定**（`settlement:$settlementId`，非每次新建的 logId），重放不重复扣费；
 *  - 终态（FINALIZED / RELEASED）后预留贡献必须归零；MANUAL_REVIEW 有意保留预留等人工。
 *  - 固定锁序 token → account → settlement（worker 两阶段取件，不反转）。
 */
@neton.core.annotations.Logic(logger = "logic.gateway-settlement")
class SettlementLogic(private val log: Logger, private val quotaLogic: QuotaLogic) {

    // ===== 结果类型 =====

    sealed interface ReserveResult {
        data class Ok(val settlement: Settlement) : ReserveResult
        /** 命中同一客户端幂等键的既有记录 */
        data class Duplicate(val existing: Settlement) : ReserveResult
        data object InsufficientBalance : ReserveResult
        data object InsufficientBudget : ReserveResult
        data object TokenUnavailable : ReserveResult
    }

    sealed interface TransitionResult {
        data object Applied : TransitionResult
        /** 已在目标态或其下游态：幂等成功，非错误 */
        data object AlreadyDone : TransitionResult
        /** 处于不相容状态 */
        data class Conflict(val current: String) : TransitionResult
        data object NotFound : TransitionResult
    }

    // ===== T1: reserve =====

    /**
     * 建立资金占位。settlement INSERT 与账户/令牌预留在**同一事务**，任一条件不满足即整体回滚
     * （无残留预留、无孤儿 settlement）。
     */
    suspend fun reserve(
        userId: Long,
        tokenId: Long,
        requestModel: String,
        endpoint: String,
        reserveAmount: Long,
        pricingSnapshot: String,
        groupCode: String?,
        groupSource: String?,
        estimated: Boolean,
        clientIdemKey: String? = null,
        requestFingerprint: String? = null,
    ): ReserveResult {
        require(reserveAmount >= 0) { "reserveAmount must be >= 0" }
        // 幂等键命中既有记录：不重复执行上游（§3.3）
        if (clientIdemKey != null) {
            findByIdemKey(userId, tokenId, endpoint, clientIdemKey)?.let { return ReserveResult.Duplicate(it) }
        }
        val sid = SecureRandom.hex(16)  // 128-bit CSPRNG
        val db = neton.database.dbContext()

        return try { db.transaction {
            // 锁序 token → account → settlement
            // ① token 预留：预算足够（无预算=不限）。checked arithmetic 防溢出绕过条件。
            val tok = table.GatewayTokenTable.get(tokenId) ?: return@transaction ReserveResult.TokenUnavailable
            checkedAdd(checkedAdd(tok.quotaUsed, tok.quotaReserved), reserveAmount)
            val tokAffected = db.execute(
                "UPDATE gateway_tokens SET quota_reserved = quota_reserved + :r " +
                    "WHERE id = :tid AND deleted = 0 " +
                    "AND (quota_budget IS NULL OR quota_used + quota_reserved + :r <= quota_budget)",
                mapOf("r" to reserveAmount, "tid" to tokenId),
            )
            if (tokAffected == 0L) {
                // 归因：区分预算不足与令牌不可用，不笼统报冲突
                val cur = table.GatewayTokenTable.get(tokenId)
                return@transaction if (cur == null || cur.deleted != 0) ReserveResult.TokenUnavailable
                else ReserveResult.InsufficientBudget
            }

            // ② 账户预留：可用余额（balance - reserved_balance）足够
            if (!quotaLogic.reserveInTx(userId, reserveAmount)) {
                // 余额不足：补偿撤销刚才的 token 预留（本事务持该行锁，减回精确等值），净效果为零后正常提交。
                // 不用抛异常触发回滚——驱动可能吞掉/包装异常类型，导致归因丢失并回落成 500。
                db.execute(
                    "UPDATE gateway_tokens SET quota_reserved = GREATEST(quota_reserved - :r, 0) WHERE id = :tid",
                    mapOf("r" to reserveAmount, "tid" to tokenId),
                )
                return@transaction ReserveResult.InsufficientBalance
            }

            // ③ settlement
            val s = SettlementTable.insert(
                Settlement(
                    settlementId = sid,
                    clientIdemKey = clientIdemKey,
                    requestFingerprint = requestFingerprint,
                    userId = userId,
                    tokenId = tokenId,
                    requestModel = requestModel,
                    endpoint = endpoint,
                    status = Settlement.RESERVED,
                    reservedAmount = reserveAmount,
                    pricingSnapshot = pricingSnapshot,
                    groupCode = groupCode,
                    groupSource = groupSource,
                    estimated = if (estimated) 1 else 0,
                )
            )
            ReserveResult.Ok(s)
        } } catch (e: Throwable) {
            // 唯一键冲突 = 并发同 idem key：重读既有记录当作重复请求处理，不回落成 500
            if (clientIdemKey != null) {
                findByIdemKey(userId, tokenId, endpoint, clientIdemKey)?.let { return ReserveResult.Duplicate(it) }
            }
            throw e
        }
    }

    suspend fun findByIdemKey(userId: Long, tokenId: Long, endpoint: String, idemKey: String): Settlement? =
        SettlementTable.query {
            where {
                and(
                    Settlement::userId eq userId,
                    Settlement::tokenId eq tokenId,
                    Settlement::endpoint eq endpoint,
                    Settlement::clientIdemKey eq idemKey,
                )
            }
        }.list().firstOrNull()

    suspend fun bySid(settlementId: String): Settlement? =
        SettlementTable.oneWhere { Settlement::settlementId eq settlementId }

    // ===== T2 / T3 / T5: 状态推进（纯 CAS，不动钱） =====

    /**
     * T2：首次向上游发请求前。[pricingSnapshot] 非 null 时把「渠道成本快照」一并固化。
     * 重试换渠道时状态不回退（CAS 返回 AlreadyDone），但渠道与快照必须刷新为本次真正打的上游——
     * finalize 的成本要按它算，否则记的是没打过的那家的价。
     */
    // 在发起上游请求前持久化流式标志。无用量断连可直接进入复核，不经过 T3。
    suspend fun markUpstreamStarted(
        settlementId: String, channelId: Long, pricingSnapshot: String, upstreamModel: String, stream: Boolean,
    ): TransitionResult {
        val changed = neton.database.dbContext().execute(
            "UPDATE gateway_settlements SET status = 'UPSTREAM_STARTED', channel_id = :cid, " +
                "pricing_snapshot = :snap, upstream_model = :um, stream = :st, lease_owner = NULL, lease_until = 0, attempts = 0 " +
                "WHERE settlement_id = :sid AND status IN ('RESERVED','UPSTREAM_STARTED')",
            mapOf("cid" to channelId, "snap" to pricingSnapshot, "um" to upstreamModel, "st" to (if (stream) 1 else 0), "sid" to settlementId),
        )
        return if (changed == 1L) TransitionResult.Applied else TransitionResult.Conflict("reservation")
    }

    /**
     * T3：上游结束，落 usage payload 并转入 durable 重试态。
     * 这一步落库失败且随后进程崩溃 = C3′（真实 usage 丢失），调用方须用有界 NonCancellable 重试压低概率。
     */
    suspend fun markFinalizePending(
        settlementId: String,
        usageJson: String?,
        charged: Long,
        cost: Long,
        outcome: String,
        terminalSeen: Boolean,
        channelId: Long? = null,
        upstreamModel: String = "",
        ttfbMs: Long? = null,
        latencyMs: Long? = null,
        usage: Usage = Usage(),
    ): TransitionResult = cas(
        settlementId, from = Settlement.UPSTREAM_STARTED, to = Settlement.FINALIZE_PENDING,
        extraSet = "usage_json = :u, charged = :c, cost = :co, outcome = :o, terminal_seen = :ts, " +
            "upstream_model = :um, ttfb_ms = :ttfb, latency_ms = :lat, " +
            "prompt_tokens = :pt, completion_tokens = :ct, cache_read_tokens = :crt, cache_write_tokens = :cwt" +
            (if (channelId != null) ", channel_id = :cid" else ""),
        extraParams = buildMap {
            put("u", usageJson); put("c", charged); put("co", cost)
            put("o", outcome); put("ts", if (terminalSeen) 1 else 0)
            put("um", upstreamModel); put("ttfb", ttfbMs); put("lat", latencyMs)
            put("pt", usage.promptTokens); put("ct", usage.completionTokens)
            put("crt", usage.cacheReadTokens); put("cwt", usage.cacheWriteTokens)
            if (channelId != null) put("cid", channelId)
        },
        downstream = setOf(Settlement.FINALIZE_PENDING, Settlement.FINALIZED),
    )

    /**
     * T5：请求释放预留。
     *
     * [from] 允许 RESERVED（未调上游）或 UPSTREAM_STARTED——后者**仅限调用方亲眼观察到**上游在首字节前
     * 失败（连接错/超时/4xx/5xx），此时确知未产生 token 费用，退款安全。
     * **崩溃场景不得走这里**（不知道上游是否已计费），必须由 worker TTL → T9 转人工（见 C2）。
     */
    suspend fun requestRelease(settlementId: String, from: String = Settlement.RESERVED, owner: String? = null): TransitionResult {
        if (from != Settlement.RESERVED && from != Settlement.UPSTREAM_STARTED) return TransitionResult.Conflict(from)
        return cas(
            settlementId, from = from, to = Settlement.RELEASE_PENDING, owner = owner,
            downstream = setOf(Settlement.RELEASE_PENDING, Settlement.RELEASED),
        )
    }

    /** T9：UPSTREAM_STARTED 超时 → 人工（不自动退款：可能已产生真实费用）。 */
    suspend fun markManualReview(settlementId: String, from: String, action: String, error: String?, owner: String? = null): TransitionResult =
        cas(
            settlementId, from = from, to = Settlement.MANUAL_REVIEW, owner = owner,
            extraSet = "retry_action = :ra, last_error = :err",
            extraParams = mapOf("ra" to action, "err" to error?.take(500)),
            downstream = setOf(Settlement.MANUAL_REVIEW),
        )

    /** T7 / T11：留在本状态，退避（领取时已计次）。 */
    suspend fun scheduleRetry(settlementId: String, status: String, nextRetryAt: Long, error: String?, owner: String) {
        neton.database.dbContext().execute(
            "UPDATE gateway_settlements SET next_retry_at = :n, last_error = :e, " +
                "lease_owner = NULL, lease_until = 0 WHERE settlement_id = :sid AND status = :st AND lease_owner = :owner",
            mapOf("owner" to owner, "n" to nextRetryAt, "e" to error?.take(500), "sid" to settlementId, "st" to status),
        )
    }

    /**
     * 通用 CAS 推进。affected=0 时重读区分：已在目标态或下游态 → AlreadyDone（幂等成功）；
     * 不相容态 → Conflict；查无此行 → NotFound。
     */
    private suspend fun cas(
        settlementId: String,
        from: String,
        to: String,
        extraSet: String? = null,
        extraParams: Map<String, Any?> = emptyMap(),
        downstream: Set<String> = emptySet(),
        owner: String? = null,
    ): TransitionResult {
        val sql = buildString {
            append("UPDATE gateway_settlements SET status = :to, lease_owner = NULL, lease_until = 0")
            if (extraSet != null) { append(", "); append(extraSet) }
            append(" WHERE settlement_id = :sid AND status = :from")
            if (owner != null) append(" AND lease_owner = :owner")
        }
        val params = buildMap<String, Any?> {
            if (owner != null) put("owner", owner)
            putAll(extraParams); put("to", to); put("sid", settlementId); put("from", from)
        }
        val n = neton.database.dbContext().execute(sql, params)
        if (n > 0) return TransitionResult.Applied
        val cur = bySid(settlementId) ?: return TransitionResult.NotFound
        return if (cur.status in downstream) TransitionResult.AlreadyDone
        else TransitionResult.Conflict(cur.status)
    }

    // ===== T4: finalize（唯一动钱的路径） =====

    /**
     * 结算：释放预留 + 按实际扣款 + 台账 + usage_log + quotaUsed + 状态 → FINALIZED，**同一事务**。
     * 幂等键 `settlement:$settlementId` 是**稳定**的：重放插台账 0 行即已结算，整体 no-op。
     *
     * @param leaseOwner worker 调用时传入，校验租约仍属于自己；在线路径传 null。
     */
    suspend fun finalize(settlementId: String, leaseOwner: String? = null): TransitionResult {
        val db = neton.database.dbContext()
        return db.transaction {
            // 锁序 token → account → settlement
            finalizeInTx(settlementId, leaseOwner)
        }
    }

    private suspend fun finalizeInTx(settlementId: String, leaseOwner: String?): TransitionResult {
        val db = neton.database.dbContext()
        val s = lockSettlement(settlementId) ?: return TransitionResult.NotFound
        if (s.status == Settlement.FINALIZED) return TransitionResult.AlreadyDone
        if (s.status != Settlement.FINALIZE_PENDING) return TransitionResult.Conflict(s.status)
        if (leaseOwner != null && s.leaseOwner != leaseOwner) return TransitionResult.Conflict("lease")

        check(s.charged >= 0 && s.cost >= 0 && s.reservedAmount >= 0)
        val charged = s.charged
        val r = s.reservedAmount

        // ① 释放预留（两处），无论是否有扣款
        releaseReservation(s)

        // ② usage_log（完整维度，与扣款同事务；worker 重放时维度取自 settlement 行）
        insertUsage(s, charged)

        // ③ 扣款 + 台账（稳定幂等键；若待扣状态已有同名流水则回滚，等待复核）
        if (charged > 0) {
            val ref = "settlement:$settlementId"
            val before = quotaLogic.account(s.userId).balance
            val after = quotaLogic.debitInTx(s.userId, -charged, "consume", ref)
            check(after == checkedAdd(before, -charged)) { "settlement ledger ref already used: $ref" }
            db.execute(
                "UPDATE gateway_tokens SET quota_used = quota_used + :c WHERE id = :tid",
                mapOf("c" to charged, "tid" to s.tokenId),
            ).let { if (it == 0L) log.warn("finalize: token deleted mid-request sid=$settlementId charged=$charged") }
        }

        // ④ 超预留告警（outcome 而非状态；按实际入账，不静默截断）
        val outcome = if (charged > r) {
            log.error("settlement OVERAGE sid=$settlementId charged=$charged reserved=$r userId=${s.userId}")
            Settlement.OUTCOME_OVERAGE
        } else s.outcome

        val n = db.execute(
            "UPDATE gateway_settlements SET status = :fin, lease_owner = NULL, lease_until = 0, outcome = :o WHERE settlement_id = :sid AND status = :pending",
            mapOf("fin" to Settlement.FINALIZED, "o" to outcome, "sid" to settlementId, "pending" to Settlement.FINALIZE_PENDING),
        )
        check(n == 1L) { "settlement transition lost" }
        return run {
            // 每次中转一条结构化结算摘要——运营看收入/成本曲线、渠道故障率、单用户消耗的唯一来源
            // （DEPLOY.md「可观测性」）。worker 重放的结算同样经过这里，与账本一一对应。
            // 打在最后一条 UPDATE 之后、事务提交之前：提交失败会抛出并由调用方按 error 记录。
            log.info("settlement.finalized", mapOf(
                "sid" to settlementId, "userId" to s.userId, "tokenId" to s.tokenId, "channelId" to s.channelId,
                "model" to s.requestModel, "upstreamModel" to s.upstreamModel, "group" to s.groupCode,
                "promptTokens" to s.promptTokens, "completionTokens" to s.completionTokens,
                "cacheReadTokens" to s.cacheReadTokens, "cacheWriteTokens" to s.cacheWriteTokens,
                "charged" to charged, "cost" to s.cost, "reserved" to r,
                "ttfbMs" to s.ttfbMs, "latencyMs" to s.latencyMs, "stream" to s.stream,
                "outcome" to outcome, "estimated" to s.estimated,
            ))
            TransitionResult.Applied
        }
    }

    // ===== T6: release =====

    /** 释放预留（未产生费用的路径）。预留归零，balance 不变。 */
    suspend fun release(settlementId: String, leaseOwner: String? = null): TransitionResult {
        val db = neton.database.dbContext()
        return db.transaction {
            releaseInTx(settlementId, leaseOwner)
        }
    }

    internal suspend fun releaseUndelivered(sid: String, evidence: String, cost: Long, reason: String): TransitionResult {
        require(cost >= 0)
        return cas(sid, Settlement.UPSTREAM_STARTED, Settlement.RELEASE_PENDING,
            extraSet = "charged = 0, cost = :co, usage_json = :ev, outcome = 'undelivered', last_error = :reason, retry_action = 'RELEASE'",
            extraParams = mapOf("co" to cost, "ev" to evidence, "reason" to reason),
            downstream = setOf(Settlement.RELEASE_PENDING, Settlement.RELEASED))
    }

    private suspend fun insertUsage(s: Settlement, charged: Long) {
        val logId = UsageLogTable.insert(
            UsageLog(
                userId = s.userId, tokenId = s.tokenId, channelId = s.channelId ?: 0,
                requestModel = s.requestModel,
                upstreamModel = s.upstreamModel.ifEmpty { s.requestModel },
                promptTokens = s.promptTokens, completionTokens = s.completionTokens,
                cacheReadTokens = s.cacheReadTokens, cacheWriteTokens = s.cacheWriteTokens,
                charged = charged, cost = s.cost,
                // 归因取自结算行、不重新解析一次：worker 重放时组配置可能已经改了，
                // 而这笔钱是按 reserve 当时的组算的，日志必须说清**当时**的归属。
                groupCode = s.groupCode, groupSource = s.groupSource,
                ttfbMs = s.ttfbMs, latencyMs = s.latencyMs, stream = s.stream,
                status = s.outcome ?: Settlement.OUTCOME_OK,
            )
        ).id
        check(neton.database.dbContext().execute("""INSERT INTO gateway_meter_evidence(sid,log_id)
            VALUES (:sid,:lid) ON CONFLICT (sid) DO UPDATE SET log_id=excluded.log_id
            WHERE gateway_meter_evidence.log_id IS NULL""",
            mapOf("sid" to s.settlementId,"lid" to logId)) == 1L)
    }

    private suspend fun releaseInTx(settlementId: String, leaseOwner: String?): TransitionResult {
        val db = neton.database.dbContext()
        val s = lockSettlement(settlementId) ?: return TransitionResult.NotFound
        if (s.status == Settlement.RELEASED) return TransitionResult.AlreadyDone
        if (s.status != Settlement.RELEASE_PENDING) return TransitionResult.Conflict(s.status)
        if (leaseOwner != null && s.leaseOwner != leaseOwner) return TransitionResult.Conflict("lease")

        releaseReservation(s)
        if (s.outcome == "undelivered") insertUsage(s, 0L)
        val n = db.execute(
            "UPDATE gateway_settlements SET status = :rel, lease_owner = NULL, lease_until = 0 WHERE settlement_id = :sid AND status = :pending",
            mapOf("rel" to Settlement.RELEASED, "sid" to settlementId, "pending" to Settlement.RELEASE_PENDING),
        )
        check(n == 1L) { "settlement transition lost" }
        return run {
            // 预留被释放（首字节前失败 / 取消 / TTL）：不计费，但要能看到"占了多少、为何没成"
            log.info("settlement.released", mapOf(
                "sid" to settlementId, "userId" to s.userId, "tokenId" to s.tokenId,
                "model" to s.requestModel, "reserved" to s.reservedAmount, "outcome" to s.outcome,
            ))
            TransitionResult.Applied
        }
    }

    private suspend fun releaseReservation(s: Settlement) {
        val db = neton.database.dbContext()
        val r = s.reservedAmount
        check(r >= 0)
        if (r == 0L) return
        val token = mapOf("tid" to s.tokenId)
        val remaining = db.fetchAll("SELECT quota_reserved FROM gateway_tokens WHERE id = :tid", token)
            .firstOrNull()?.longOrNull("quota_reserved")
        if (remaining != null) {
            check(remaining >= r) { "token reservation mismatch" }
            check(db.execute(
                "UPDATE gateway_tokens SET quota_reserved = quota_reserved - :r WHERE id = :tid",
                mapOf("r" to r, "tid" to s.tokenId),
            ) == 1L)
        }
        check(quotaLogic.account(s.userId).reservedBalance >= r) { "account reservation mismatch" }
        quotaLogic.releaseInTx(s.userId, r)
    }

    private suspend fun lockSettlement(settlementId: String): Settlement? {
        val db = neton.database.dbContext()
        val s0 = bySid(settlementId) ?: return null
        db.execute("SELECT id FROM gateway_tokens WHERE id = :id FOR UPDATE", mapOf("id" to s0.tokenId))
        quotaLogic.lockInTx(s0.userId)
        db.execute("SELECT id FROM gateway_settlements WHERE settlement_id = :sid FOR UPDATE", mapOf("sid" to settlementId))
        val s = SettlementTable.oneWhere { Settlement::settlementId eq settlementId }
            ?: return null

        return s
    }

    /** Recheck the deadline and both ledgers under the same locks as a finance decision. */
    internal suspend fun expireUnmetered(sid: String, owner: String, cutoff: Long): TransitionResult {
        val db = neton.database.dbContext()
        return db.transaction {
            val s = lockSettlement(sid) ?: return@transaction TransitionResult.NotFound
            if (s.status == Settlement.RELEASED) return@transaction TransitionResult.AlreadyDone
            if (s.leaseOwner != owner || db.fetchAll(
                    "SELECT id FROM gateway_settlements WHERE settlement_id=:sid AND $EXPIRABLE_REVIEW",
                    mapOf("sid" to sid, "cutoff" to cutoff),
                ).isEmpty()) return@transaction TransitionResult.Conflict(s.status)

            // A partially missing hold must never be funded by a different open request.
            check(db.fetchAll(
                """
                SELECT 1 FROM finance_consumption_accounts a
                LEFT JOIN gateway_tokens t ON t.id = :tid
                WHERE a.user_id = :uid AND a.reserved_balance = (
                    SELECT coalesce(sum(reserved_amount),0) FROM gateway_settlements
                    WHERE user_id = :uid AND status NOT IN ('FINALIZED','RELEASED'))
                  AND (t.id IS NULL OR (t.user_id = :uid AND t.quota_reserved = (
                    SELECT coalesce(sum(reserved_amount),0) FROM gateway_settlements
                    WHERE token_id = :tid AND status NOT IN ('FINALIZED','RELEASED'))))
                  AND NOT EXISTS (SELECT 1 FROM finance_consumption_transactions WHERE ref = :ref)
                """.trimIndent(),
                mapOf("uid" to s.userId, "tid" to s.tokenId, "ref" to "settlement:$sid"),
            ).isNotEmpty()) { "reservation or debit mismatch" }
            check(cas(sid, Settlement.MANUAL_REVIEW, Settlement.RELEASE_PENDING, owner = owner) is TransitionResult.Applied)
            check(releaseInTx(sid, null) is TransitionResult.Applied)
            check(db.execute(
                """INSERT INTO gateway_settlement_reviews (settlement_id, actor_id, action, reason, evidence, charged, cost)
                   VALUES (:sid, 0, 'RELEASE', 'Unverified charge expired after 60 minutes',
                           '{"source":"system","policy":"unmetered_timeout_v1"}', 0, 0)""",
                mapOf("sid" to sid),
            ) == 1L)
            TransitionResult.Applied
        }
    }

    /** 在同一锁序和事务内完成复核、扣款或释放、审计。重复提交只返回已提交的裁决。 */
    suspend fun resolve(review: SettlementReview, actor: Long): Settlement {
        val db = neton.database.dbContext()
        val sid = review.settlementId
        fun conflict(): Nothing = throw neton.core.http.HttpException(
            neton.core.http.NetonErrorCode.OPERATION_CONFLICT, GatewayErrorCodes.SETTLEMENT_REVIEW_CONFLICT,
        )
        val reason = review.reason.trim()
        if (reason.length !in 1..500 || review.action !in setOf(Settlement.ACTION_FINALIZE, Settlement.ACTION_RELEASE))
            rejectField("review", GatewayErrorCodes.SETTLEMENT_REVIEW_INVALID)
        val evidence = kotlinx.serialization.json.Json.encodeToString(SettlementReview.serializer(), review.copy(reason = reason))
        return db.transaction {
            val s = lockSettlement(sid) ?: conflict()
            val prior = db.fetchAll(
                "SELECT evidence FROM gateway_settlement_reviews WHERE settlement_id = :sid", mapOf("sid" to sid),
            ).firstOrNull()
            if (prior != null) {
                if (prior.stringOrNull("evidence") != evidence) conflict()
                return@transaction s
            }
            if (s.status != Settlement.MANUAL_REVIEW) conflict()
            val charge = review.action == Settlement.ACTION_FINALIZE
            if (charge && s.retryAction != Settlement.ACTION_FINALIZE) conflict()
            if (charge && s.usageJson == null) {
                if (s.endpoint in mediaPaths) conflict()
                val usage = Usage(review.promptTokens, review.completionTokens, review.cacheReadTokens,
                    review.cacheWriteTokens, review.promptIncludesCache)
                val amounts = snapshotPrice(s.pricingSnapshot)?.amounts(usage)
                    ?: rejectField("usage", GatewayErrorCodes.SETTLEMENT_REVIEW_INVALID)
                check(db.execute(
                    "UPDATE gateway_settlements SET usage_json = :u, charged = :rev, cost = :cost, " +
                        "prompt_tokens = :pt, completion_tokens = :ct, cache_read_tokens = :cr, cache_write_tokens = :cw, " +
                        "outcome = 'partial' WHERE settlement_id = :sid",
                    mapOf("sid" to sid, "u" to usageJson(usage), "rev" to amounts.charged, "cost" to amounts.cost,
                        "pt" to usage.promptTokens, "ct" to usage.completionTokens,
                        "cr" to usage.cacheReadTokens, "cw" to usage.cacheWriteTokens),
                ) == 1L)
            }
            val pending = if (charge) Settlement.FINALIZE_PENDING else Settlement.RELEASE_PENDING
            check(cas(sid, Settlement.MANUAL_REVIEW, pending) is TransitionResult.Applied)
            val result = if (charge) finalizeInTx(sid, null) else releaseInTx(sid, null)
            check(result is TransitionResult.Applied)
            val done = checkNotNull(bySid(sid))
            check(db.execute(
                "INSERT INTO gateway_settlement_reviews (settlement_id, actor_id, action, reason, evidence, charged, cost) " +
                    "VALUES (:sid, :actor, :act, :reason, :evidence, :rev, :cost)",
                mapOf("sid" to sid, "actor" to actor, "act" to review.action, "reason" to reason, "evidence" to evidence,
                    "rev" to if (charge) done.charged else 0L, "cost" to if (charge || done.outcome == "undelivered") done.cost else 0L),
            ) == 1L)
            done
        }
    }

    private fun checkedAdd(a: Long, b: Long): Long {
        val r = a + b
        check((a xor r) and (b xor r) >= 0L) { "settlement amount overflow: $a + $b" }
        return r
    }
}


// Shared by the worker claim and the locked transition. Never waive a persisted charge.
internal const val EXPIRABLE_REVIEW = """status = 'MANUAL_REVIEW' AND created_at <= :cutoff
    AND retry_action IN ('FINALIZE','RELEASE') AND usage_json IS NULL AND charged = 0 AND cost = 0
    AND prompt_tokens = 0 AND completion_tokens = 0 AND cache_read_tokens = 0 AND cache_write_tokens = 0"""
