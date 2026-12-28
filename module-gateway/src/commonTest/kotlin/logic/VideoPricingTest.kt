package logic

import kotlin.test.*
import kotlinx.serialization.json.*
import model.ModelPrice

class VideoPricingTest {
    private val spec = KlingSpec("kling-v2-5-turbo",5,"std","off",12500,11000)
    private val request = """{"version":"kling-v2-5-turbo","seconds":5,"mode":"std","sound":"off"}"""
    private fun rate(vararg specs: KlingSpec) = MediaRate("demo","REQUEST",kling=specs.toList())

    @Test fun klingTimingDoesNotRepriceRequest() {
        val meter = MediaMeter("REQUEST", 1, "", 1, kling = spec)
        for (duration in listOf(null, 4.9, 5.0, 5.04, 5.1)) assertTrue(meter.matchesDuration(duration))
        for (duration in listOf(0.0, 4.89, 5.11, 10.0, Double.NaN, Double.POSITIVE_INFINITY))
            assertFalse(meter.matchesDuration(duration))
        val evidence = Json.parseToJsonElement(meter.evidence(1, Usage(), 5.04)).jsonObject
        assertEquals(5.04, evidence.getValue("reportedSeconds").jsonPrimitive.double)
        assertEquals(1, evidence.getValue("quantity").jsonPrimitive.int)
    }

    @Test fun videoTokensRequireConsistentFinalUsage() {
        fun parse(text: String) = seedanceUsage(Json.parseToJsonElement(text).jsonObject)
        assertEquals(Usage(completionTokens=17),parse("""{"total_tokens":17}"""))
        assertEquals(Usage(completionTokens=17),parse("""{"completion_tokens":17,"total_tokens":17}"""))
        for (raw in listOf("{}", """{"completion_tokens":0}""", """{"total_tokens":1.5}""",
            """{"total_tokens":2147483648}""", """{"completion_tokens":"17"}""",
            """{"completion_tokens":16,"total_tokens":17}""", """{"input_tokens":2,"total_tokens":17}"""))
            assertNull(parse(raw))
    }

    @Test fun videoTokenPriceTracksOutputAndCost() {
        val m = MediaMeter.parse(VIDEO_PATH,"""{"seconds":4}""",MediaRate("seed","TOKEN"),true)
        val p = SnapshotPricing(ModelPrice(model="seed",outputPrice="5"),"1",ModelPrice(model="seed",outputPrice="3.64"),"1")
        val usage = Usage(completionTokens=12345)
        assertEquals(SettlementAmounts(61725,44936, PricingTiers.tierIndex(p.sale,0)),m.amounts(p,usage,1))
        assertTrue(m.videoTokens)
        assertFails { m.amounts(p,null,1) }
        assertEquals(12345,Json.parseToJsonElement(m.evidence(1,usage)).jsonObject["quantity"]!!.jsonPrimitive.int)
    }

    @Test fun klingDimensionsAndSnapshot() {
        val m = MediaMeter.parse(VIDEO_PATH,request,rate(spec),false)
        val p = ModelPrice(model="k",perRequestPrice=101)
        val a = m.amounts(SnapshotPricing(p,"1",p,"0.5"),null,1)
        assertEquals(127L,a.charged)
        assertEquals(55L,a.cost)
        assertEquals(m, Json.decodeFromJsonElement<MediaMeter>(Json.parseToJsonElement(m.snapshot("{}")).jsonObject.getValue("media")))
        for (body in listOf(request.replace("std","pro"),request.replace("turbo","other"),
            request.replace(":5",":10"),request.replace("off","on")))
            assertFails { MediaMeter.parse(VIDEO_PATH,body,rate(spec),false) }
        assertFails { rate(spec,spec.copy(costBps=9000)).validate() }
        assertFails { rate(spec.copy(saleBps=0)).validate() }
        assertFails { scaleBps(Long.MAX_VALUE,2) }
    }

    @Test fun voiceRequiresSoundAndSeparateRate() {
        val voice = request.dropLast(1)+""","voice_list":[{"voice_id":"a"}]}"""
        val r = rate(spec.copy(audio="voice"),spec.copy(audio="on"))
        assertFails { MediaMeter.parse(VIDEO_PATH,voice,r,false) }
        assertEquals("voice",MediaMeter.parse(VIDEO_PATH,voice.replace("off","on"),r,false).kling?.audio)
        assertFails { MediaMeter.parse(VIDEO_PATH,request,MediaRate("k","REQUEST"),false) }
    }
}
