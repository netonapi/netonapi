package logic

import kotlinx.serialization.json.*
import model.ModelPrice

internal fun usageJson(u: Usage): String =
    """{"prompt":${u.promptTokens},"completion":${u.completionTokens},""" +
        """"cacheRead":${u.cacheReadTokens},"cacheWrite":${u.cacheWriteTokens},"promptIncludesCache":${u.promptIncludesCache}}"""

/** [snapshotPrice] 解析出的双轨快照四要素；缺一即视为快照损坏。 */
internal data class SnapshotPricing(
    val sale: ModelPrice, val ratio: String, val official: ModelPrice, val costDiscount: String,
)

/**
 * 解析结算行存的定价快照（pricingSnapshot 的镜像，v2 双轨格式）。严格校验：JSON 非法、
 * 任一轨字段缺失、数值越界一律返回 null——绝不用默认值静默补齐，损坏快照宁可转人工也不按猜的价扣钱。
 */
internal fun snapshotPrice(json: String): SnapshotPricing? = runCatching {
    val o = Json.parseToJsonElement(json).jsonObject
    fun track(key: String): ModelPrice? {
        val t = o[key]?.jsonObject ?: return null
        fun field(k: String): String? = t[k]?.jsonPrimitive?.contentOrNull
            ?.takeIf { runCatching { PricingCalc.requirePrice(it) }.isSuccess }
        val input = field("input") ?: return null
        val output = field("output") ?: return null
        val cacheRead = field("cacheRead") ?: return null
        val cacheWrite = field("cacheWrite") ?: return null
        // perRequest：JSON null（非按次计价）或非负整数才合法；缺失/非法一律视为快照损坏
        val prPrim = t["perRequest"]?.jsonPrimitive ?: return null
        val perRequest = if (prPrim is JsonNull) null
            else prPrim.longOrNull?.takeIf { it >= 0 } ?: return null
        // tiers：旧快照没有这个键（单档）；有就必须是合法分档，否则视为快照损坏
        val tiers = t["tiers"]?.takeIf { it !is JsonNull }?.toString()
            ?.let { raw -> runCatching { PricingTiers.normalize(raw) }.getOrNull() ?: return null }
        return ModelPrice(
            model = "",
            inputPrice = input, outputPrice = output,
            cacheReadPrice = cacheRead, cacheWritePrice = cacheWrite,
            perRequestPrice = perRequest,
            tiers = tiers,
        )
    }
    fun ratioField(key: String): String? = o[key]?.jsonPrimitive?.contentOrNull
        ?.takeIf { runCatching { PricingCalc.requireRatio(it) }.isSuccess }
    val sale = track("sale") ?: return@runCatching null
    val cost = track("cost") ?: return@runCatching null
    val ratio = ratioField("ratio") ?: return@runCatching null
    val costDiscount = ratioField("costDiscount") ?: return@runCatching null
    SnapshotPricing(sale, ratio, cost, costDiscount)
}.getOrNull()

internal data class SettlementAmounts(val charged: Long, val cost: Long, val tier: Int)

/** 缺失或不可信的计量不能作为零消费。按次计费只依赖成功次数。 */
internal fun SnapshotPricing.amounts(usage: Usage?): SettlementAmounts? {
    if ((sale.perRequestPrice == null) != (official.perRequestPrice == null)) return null
    val u = usage ?: Usage()
    if (sale.perRequestPrice == null) {
        val counts = listOf(u.promptTokens, u.completionTokens, u.cacheReadTokens, u.cacheWriteTokens)
        if (counts.any { it < 0 } || counts.all { it == 0 }) return null
        if (u.promptIncludesCache && u.cacheReadTokens > u.promptTokens) return null
    }
    val input = PricingTiers.totalInput(u)
    return runCatching {
        SettlementAmounts(
            PricingCalc.charge(u, PricingTiers.select(sale, input), ratio),
            PricingCalc.cost(u, PricingTiers.select(official, input), costDiscount),
            PricingTiers.tierIndex(sale, input),
        )
    }.getOrNull()
}
