package logic

import model.ModelPrice

/** 上游回报的用量。 */
data class Usage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    /**
     * promptTokens 是否已包含缓存读（OpenAI / Gemini 口径为 true）。Anthropic 的 input_tokens 只是新输入，
     * 缓存读、缓存写另计（false）：此时不能再从 prompt 里扣缓存读，总输入 = prompt + 缓存读 + 缓存写。
     */
    val promptIncludesCache: Boolean = true,
)

/**
 * μUSD 计费纯函数（spec 决策 B/B2）。
 * 价格 = decimal 字符串（USD/1M tokens）→ parseMicro → μUSD/1M tokens（Long）。
 * 倍率/折扣 = decimal 字符串 → parseRatio → 万分位整数。全程 Long，token 费向上取整。
 */
object PricingCalc {

    /** 十进制格式校验：可选负号 + 数字 + 至多一个小数点；整数位 ≤ maxIntDigits。 */
    fun isValidDecimal(decimal: String, maxIntDigits: Int = 7): Boolean {
        val s = decimal.trim()
        val body = s.removePrefix("-")
        if (body.isEmpty()) return false
        val parts = body.split('.')
        if (parts.size > 2) return false
        val intPart = parts[0]
        val fracPart = parts.getOrElse(1) { "" }
        if (intPart.isEmpty() && fracPart.isEmpty()) return false
        if (!intPart.all { it.isDigit() } || !fracPart.all { it.isDigit() }) return false
        return intPart.trimStart('0').length <= maxIntDigits
    }

    /** 规范化表示："01.5000"→"1.5"、"1.0"→"1"、".5"→"0.5"——存储/比较统一形态。 */
    fun normalize(decimal: String): String {
        require(isValidDecimal(decimal)) { "invalid decimal: '$decimal'" }
        val s = decimal.trim()
        val neg = s.startsWith("-")
        val body = s.removePrefix("-")
        val parts = body.split('.')
        val intPart = parts[0].trimStart('0').ifEmpty { "0" }
        val fracPart = parts.getOrElse(1) { "" }.trimEnd('0')
        val n = if (fracPart.isEmpty()) intPart else "$intPart.$fracPart"
        return if (neg && n != "0") "-$n" else n
    }

    /** 价格字段校验（非负，≤7 位整数），返回规范化串；供 admin 写接口使用。 */
    fun requirePrice(decimal: String, field: String = "price"): String {
        if (!isValidDecimal(decimal) || decimal.trim().startsWith("-"))
            rejectField(field, GatewayErrorCodes.PRICE_INVALID)
        return normalize(decimal)
    }

    /** 倍率/折扣校验（(0,100]），返回规范化串。 */
    fun requireRatio(decimal: String, field: String = "ratio"): String {
        if (!isValidDecimal(decimal, maxIntDigits = 3))
            rejectField(field, GatewayErrorCodes.RATIO_INVALID)
        val v = parseScaled(decimal, 4)
        if (v !in 1..1_000_000)
            rejectField(field, GatewayErrorCodes.RATIO_OUT_OF_RANGE)
        return normalize(decimal)
    }

    /** "3.5" → 3_500_000（μUSD/1M tokens，即小数 ×1e6，截断到 6 位小数）。 */
    fun parseMicro(decimal: String): Long = parseScaled(decimal, 6)

    /** μUSD/1M（6 位小数）→ 规范化价格串：2875000 → "2.875"。 */
    fun microToDecimal(micro: Long): String {
        require(micro >= 0) { "negative micro price: $micro" }
        val frac = (micro % 1_000_000).toString().padStart(6, '0').trimEnd('0')
        return if (frac.isEmpty()) (micro / 1_000_000).toString() else "${micro / 1_000_000}.$frac"
    }

    /** 价格串 × 万分位倍率（全局加价/毛利下限换算）→ μUSD 精度截断后规范化回价格串。 */
    fun scalePrice(decimal: String, ratio: String): String {
        val micro = parseMicro(requirePrice(decimal))
        val r = parseRatio(requireRatio(ratio)).toLong()
        val prod = mulExact(micro, r)
        return microToDecimal(prod / 10_000)
    }

    /** "0.8" → 8000（万分位）。 */
    fun parseRatio(decimal: String): Int = parseScaled(decimal, 4).toInt()

    private fun parseScaled(decimal: String, scale: Int): Long {
        require(isValidDecimal(decimal)) { "invalid decimal: '$decimal'" }
        val s = decimal.trim()
        val neg = s.startsWith("-")
        val body = s.removePrefix("-")
        val dot = body.indexOf('.')
        val intPart = if (dot < 0) body else body.take(dot)
        val fracPart = if (dot < 0) "" else body.drop(dot + 1)
        val frac = (fracPart + "0".repeat(scale)).take(scale)
        val value = (intPart.ifEmpty { "0" }).toLong() * pow10(scale) + (frac.ifEmpty { "0" }).toLong()
        return if (neg) -value else value
    }

    /** 溢出检查乘法：计费路径不得静默回绕。 */
    private fun mulExact(a: Long, b: Long): Long {
        if (a == 0L || b == 0L) return 0
        val r = a * b
        require(r / a == b) { "pricing overflow: $a * $b" }
        return r
    }

    private fun pow10(n: Int): Long {
        var v = 1L
        repeat(n) { v *= 10 }
        return v
    }

    /** tokens × (μUSD/1M tokens) / 1M，向上取整（tokens>0 时至少 1μUSD 由价格决定，不强加下限）。 */
    fun tokenCost(tokens: Int, priceMicroPer1M: Long): Long {
        if (tokens <= 0 || priceMicroPer1M <= 0) return 0
        val product = mulExact(tokens.toLong(), priceMicroPer1M)
        return product / 1_000_000 + if (product % 1_000_000 == 0L) 0 else 1
    }

    private fun rawAmount(usage: Usage, price: ModelPrice): Long {
        price.perRequestPrice?.let { return it }
        val cacheRead = if (usage.promptIncludesCache) usage.cacheReadTokens.coerceAtMost(usage.promptTokens) else usage.cacheReadTokens
        val freshInput = if (usage.promptIncludesCache) usage.promptTokens - cacheRead else usage.promptTokens
        val input = parseMicro(price.inputPrice)
        return tokenCost(freshInput, input) +
            tokenCost(cacheRead, parseMicro(price.cacheReadPrice)) +
            tokenCost(usage.cacheWriteTokens, parseMicro(price.cacheWritePrice)) +
            tokenCost(usage.completionTokens, parseMicro(price.outputPrice))
    }

    /**
     * 缓存价为 0 = 价源没给（不是「缓存免费」）：按输入价计。否则上游真按缓存价收我们的钱，我们却把缓存命中白送给用户。
     * 真不支持缓存的模型缓存 token 本来就是 0，不受影响。
     */
    fun effectivePrice(price: ModelPrice, ratio: String): ModelPrice {
        fun cache(v: String) = if (parseMicro(v) == 0L) price.inputPrice else v
        return scaledPrice(price.copy(
            cacheReadPrice = cache(price.cacheReadPrice),
            cacheWritePrice = cache(price.cacheWritePrice),
        ), ratio)
    }

    /**
     * 实付单价：售价各项 × 倍率（分组倍率 / 官方价折扣），截断到 μUSD/1M 精度。
     * 与价目表展示（[PriceBook.effective]）是同一个数——「看到的单价就是扣费用的单价」。
     */
    fun scaledPrice(price: ModelPrice, ratio: String): ModelPrice {
        val r = parseRatio(requireRatio(ratio)).toLong()
        if (r == 10_000L) return price
        fun mul(v: String) = microToDecimal(mulExact(parseMicro(v), r) / 10_000)
        return price.copy(
            inputPrice = mul(price.inputPrice), outputPrice = mul(price.outputPrice),
            cacheReadPrice = mul(price.cacheReadPrice), cacheWritePrice = mul(price.cacheWritePrice),
            perRequestPrice = price.perRequestPrice?.let { mulExact(it, r) / 10_000 },
        )
    }

    /**
     * 收入：按实付单价（[scaledPrice]）逐项计价、逐项向上取整。
     * 先乘倍率再取整：价目表上的单价 × tokens 就是账单上的数，客户可以逐笔对得上。
     */
    fun charge(usage: Usage, price: ModelPrice, groupRatio: String): Long =
        rawAmount(usage, effectivePrice(price, groupRatio))

    /** 成本：官方价 × 渠道折扣。 */
    fun cost(usage: Usage, price: ModelPrice, costDiscount: String): Long =
        rawAmount(usage, effectivePrice(price, costDiscount))
}
