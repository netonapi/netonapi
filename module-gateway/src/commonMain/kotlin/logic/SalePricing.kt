package logic

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import model.ModelPrice
import neton.core.http.ValidationException

/**
 * 售价轨解析（双轨计价，spec 决策 B2）。
 *
 * 两条轨道必须分清，否则毛利无从核算：
 *  - **成本轨** = 模型官方价 × 渠道折扣（`gateway_model_prices` 存的就是官方价）；
 *  - **售价轨** = `saleOverride` 逐字段覆盖，缺省字段 = 官方价 × 加价率。加价率优先取本模型的
 *    `saleOverride.markup`，没有就用全站加价率（后台配置 `gateway.pricing.markup`，见 [PricingPolicy]）。
 *
 * reserve 与 finalize 全按售价轨收钱、按成本轨记账。充值赠送/返利只动钱包台账，
 * 绝不进请求计价——每一笔毛利都必须能从快照解释出来。
 */
object SalePricing {

    const val ENV_MARKUP = "NETONAPI_SALE_MARKUP"
    const val ENV_MIN_MARGIN = "NETONAPI_MIN_MARGIN"

    /** 环境变量里的全局加价倍率（decimal 串，(0,100]）；未配置 = "1"。运行时以 [PricingPolicy] 为准，这里只是它的默认值来源。 */
    fun markup(): String = ratioEnv(ENV_MARKUP) ?: "1"

    /** 毛利下限倍率（decimal 串，(0,100]）；未配置 = "1"，即售价不得低于官方成本。 */
    fun minMargin(): String = ratioEnv(ENV_MIN_MARGIN) ?: "1"

    private fun ratioEnv(name: String): String? =
        neton.core.config.getEnv(name)?.takeIf { it.isNotBlank() }
            ?.let { PricingCalc.requireRatio(it, name) }

    /**
     * 官方价 → 售价。任一价格字段非法（含 `saleOverride` 结构/数值非法）直接抛
     * [ValidationException]：入口 fail-fast，绝不让坏价进 reserve/结算。
     */
    fun resolve(official: ModelPrice, markup: String = markup()): ModelPrice {
        PricingCalc.requirePrice(official.inputPrice, "inputPrice")
        PricingCalc.requirePrice(official.outputPrice, "outputPrice")
        PricingCalc.requirePrice(official.cacheReadPrice, "cacheReadPrice")
        PricingCalc.requirePrice(official.cacheWritePrice, "cacheWritePrice")
        val o = parseOverride(official.saleOverride)
        // 本模型单独的加价率优先于全站加价率：运营最常做的是「这个模型多加/少加一点」，不是逐项填价
        val effective = modelMarkup(o) ?: markup
        fun field(key: String, officialValue: String): String =
            o?.get(key)?.jsonPrimitive?.contentOrNull
                ?.let { PricingCalc.requirePrice(it, "saleOverride.$key") }
                ?: PricingCalc.scalePrice(officialValue, effective)
        // perRequest：override 显式给 null = 关闭按次计价；未给该键 = 官方按次价 × 加价率
        val perRequest = if (o != null && o.containsKey("perRequest")) {
            val p = o["perRequest"]?.jsonPrimitive
                ?: rejectField("saleOverride.perRequest", GatewayErrorCodes.SALE_PER_REQUEST_INVALID)
            if (p is JsonNull) null
            else p.longOrNull?.takeIf { it >= 0 }
                ?: rejectField("saleOverride.perRequest", GatewayErrorCodes.SALE_PER_REQUEST_INVALID)
        } else official.perRequestPrice?.let { scaleMicro(it, effective) }
        val input = field("input", official.inputPrice)
        val output = field("output", official.outputPrice)
        val cacheRead = field("cacheRead", official.cacheReadPrice)
        val cacheWrite = field("cacheWrite", official.cacheWritePrice)
        // 分档：每档 × 加价率；固定售价只覆盖基础档（第一档），长上下文档始终按加价率，免得在长上下文上亏本
        val tiers = PricingTiers.parse(official.tiers)?.mapIndexed { i, t ->
            fun pick(base: String, tierValue: String) = if (i == 0) base else PricingCalc.scalePrice(tierValue, effective)
            t.copy(
                input = pick(input, t.input), output = pick(output, t.output),
                cacheRead = pick(cacheRead, t.cacheRead), cacheWrite = pick(cacheWrite, t.cacheWrite),
            )
        }?.let { PricingTiers.render(it) }
        return ModelPrice(
            model = official.model,
            inputPrice = input,
            outputPrice = output,
            cacheReadPrice = cacheRead,
            cacheWritePrice = cacheWrite,
            perRequestPrice = perRequest,
            defaultMaxOutputTokens = official.defaultMaxOutputTokens,
            tiers = tiers,
        )
    }

    /**
     * 发布闸门（毛利底线）：售价任一维度低于「官方成本 × 毛利下限倍率」→ 拒绝发布。
     *
     * 渠道折扣、协议价、分组倍率在选择每条实际路由时再次检查。
     */
    fun requireMargin(price: ModelPrice, markup: String = markup(), floor: String = minMargin()) {
        val resolved = resolve(price, markup)
        val points = PricingTiers.parse(price.tiers)?.map { it.maxPromptTokens ?: Long.MAX_VALUE } ?: listOf(0L)
        for (point in points) {
            val sale = PricingCalc.effectivePrice(PricingTiers.select(resolved, point), "1")
            val limit = PricingCalc.effectivePrice(PricingTiers.select(price, point), floor)
            fun check(actual: Long?, minimum: Long?, field: String) {
                if (actual == null || minimum == null || actual < minimum)
                    rejectField("saleOverride.$field", GatewayErrorCodes.SALE_PRICE_BELOW_COST_FLOOR)
            }
            if (sale.perRequestPrice != null || limit.perRequestPrice != null) {
                check(sale.perRequestPrice, limit.perRequestPrice, "perRequest")
                continue
            }
            check(PricingCalc.parseMicro(sale.inputPrice), PricingCalc.parseMicro(limit.inputPrice), "input")
            check(PricingCalc.parseMicro(sale.outputPrice), PricingCalc.parseMicro(limit.outputPrice), "output")
            check(PricingCalc.parseMicro(sale.cacheReadPrice), PricingCalc.parseMicro(limit.cacheReadPrice), "cacheRead")
            check(PricingCalc.parseMicro(sale.cacheWritePrice), PricingCalc.parseMicro(limit.cacheWritePrice), "cacheWrite")
        }
    }

    /** `saleOverride.markup`：本模型的加价率；没设返回 null（跟随全站）。非法直接拒绝。 */
    private fun modelMarkup(o: JsonObject?): String? =
        o?.get("markup")?.jsonPrimitive?.contentOrNull?.let { PricingCalc.requireRatio(it, "saleOverride.markup") }

    /** 这一行用的是哪种售价方式，给管理台展示。 */
    enum class Mode { FOLLOW, MODEL_MARKUP, CUSTOM }

    fun mode(price: ModelPrice): Mode {
        val o = parseOverride(price.saleOverride) ?: return Mode.FOLLOW
        val fixed = listOf("input", "output", "cacheRead", "cacheWrite", "perRequest").any { o.containsKey(it) }
        return when {
            fixed -> Mode.CUSTOM
            o.containsKey("markup") -> Mode.MODEL_MARKUP
            else -> Mode.FOLLOW
        }
    }

    fun scaleMicro(micro: Long, ratio: String): Long {
        val r = PricingCalc.parseRatio(ratio).toLong()
        if (micro == 0L || r == 0L) return 0
        val prod = micro * r
        require(prod / micro == r) { "pricing scale overflow: $micro * $r" }
        return prod / 10_000
    }

    private fun parseOverride(json: String?): JsonObject? {
        val s = json?.trim().orEmpty()
        if (s.isEmpty()) return null
        return runCatching { Json.parseToJsonElement(s).jsonObject }
            .getOrElse { rejectField("saleOverride", GatewayErrorCodes.SALE_OVERRIDE_INVALID) }
    }
}
