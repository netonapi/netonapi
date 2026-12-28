package logic

import kotlin.test.*
import model.Channel
import model.GatewayGroup
import model.ModelPrice

class SettlementPricingTest {
    private val group = GatewayGroup(code = "default", name = "Default", ratio = "1")
    private val channel = Channel(name = "test", type = "openai_compatible", baseUrl = "")
    private val sale = ModelPrice(model = "m", inputPrice = "2", outputPrice = "3", cacheReadPrice = "0.2")
    private val cost = ModelPrice(model = "m", inputPrice = "1", outputPrice = "2")
    private fun preview(s: ModelPrice, c: ModelPrice, ratio: String = "1", discount: String = "1") =
        PricingCheckLogic.tiered(s, c, group.copy(ratio = ratio), channel, discount, "1")

    @Test fun cacheFallbackMatchesInvoice() {
        val p = preview(sale, cost)
        assertEquals("LOSS", p.status)
        assertEquals("cacheRead", p.dimension)
        assertEquals(-40_000, p.marginBp)
        val invoice = SnapshotPricing(sale, "1", cost, "1").amounts(Usage(1_000_000, cacheReadTokens = 1_000_000))!!
        assertEquals(200_000L, invoice.charged)
        assertEquals(1_000_000L, invoice.cost)
        assertEquals(p.revenue, invoice.charged)
        assertEquals(p.cost, invoice.cost)
        assertFails { SalePricing.requireMargin(cost.copy(saleOverride = """{"cacheRead":"0.2"}"""), "1", "1") }
    }

    @Test fun marginIncludesEveryTierAndBillingUnit() {
        val tiers = PricingTiers.render(listOf(PriceTier(100, "1", "1"), PriceTier(null, "1", "2", cacheWrite = "8")))
        val tiered = cost.copy(tiers = tiers)
        val s = sale.copy(cacheReadPrice = "0")
        assertEquals("cacheWrite", preview(s, tiered).dimension)
        assertEquals("LOSS", preview(s, cost, ratio = "0.5").status)
        assertEquals("OK", preview(s, cost, ratio = "0.5", discount = "0.5").status)
        assertFails { preview(s.copy(perRequestPrice = 10), cost) }
        assertEquals("LOSS", preview(s.copy(perRequestPrice = 10), cost.copy(perRequestPrice = 11)).status)
    }

    @Test fun reserveCoversCrossingTiersAndExpensiveCache() {
        val tiers = PricingTiers.render(listOf(PriceTier(100, "1", "12"), PriceTier(null, "6", "1", cacheWrite = "9")))
        val top = PricingTiers.mostExpensive(cost.copy(tiers = tiers, defaultMaxOutputTokens = 1))
        assertEquals("6", top.inputPrice)
        assertEquals("12", top.outputPrice)
        assertEquals("9", top.cacheWritePrice)
        assertEquals(30L, (ReserveCalc.compute("{}", top, "1") as ReserveCalc.Result.Ok).amount)
    }

    @Test fun chargeAndCostUseIdenticalRounding() {
        val u = Usage(1, 1, 1, 1, false)
        for (price in listOf("0.000001", "0.3", "1.05", "4.999999")) {
            for (ratio in listOf("0.1", "0.55", "1", "1.01", "3")) {
                val model = sale.copy(inputPrice = price)
                assertEquals(PricingCalc.charge(u, model, ratio), PricingCalc.cost(u, model, ratio))
            }
        }
        assertEquals(1L, PricingCalc.cost(Usage(1), cost, "0.5"))
        assertEquals(9_223_372_036_855L, PricingCalc.tokenCost(1, Long.MAX_VALUE))
    }

    @Test fun incompleteMeteringAndBadSnapshotsFailClosed() {
        val snap = SnapshotPricing(sale, "1", cost, "1")
        for (u in listOf(null, Usage(), Usage(-1, 5), Usage(1, 2, 3))) assertNull(snap.amounts(u))
        assertNull(snapshotPrice("{}"))
        assertNull(snapshotPrice("""{"sale":{},"cost":{},"ratio":"1","costDiscount":"bad"}"""))
        val fixed = sale.copy(perRequestPrice = 500)
        assertEquals(SettlementAmounts(500, 300, 0), SnapshotPricing(fixed, "1", fixed, "0.6").amounts(null))
    }

    @Test fun invalidCountsAndGeminiCachedThinkingTokens() {
        val bad = UsageExtractor.fromJson("""{"usage":{"prompt_tokens":"bad","completion_tokens":10}}""")
        assertNull(SnapshotPricing(sale, "1", cost, "1").amounts(bad))
        val gemini = logic.protocol.GeminiAdapter.extractUsage(
            """{"usageMetadata":{"promptTokenCount":10,"cachedContentTokenCount":4,"candidatesTokenCount":2,"thoughtsTokenCount":3}}""")
        assertEquals(Usage(10, 5, 4), gemini)
    }
}
