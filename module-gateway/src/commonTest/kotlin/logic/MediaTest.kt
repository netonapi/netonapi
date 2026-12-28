@file:OptIn(neton.ai.ExperimentalNetonAiApi::class)
package logic

import neton.ai.adapter.video.VideoWire

import kotlin.test.*
import kotlinx.serialization.json.*
import neton.ai.VideoStatus
import model.ModelPrice

class MediaTest {
    private val price = ModelPrice(model="demo", perRequestPrice=101)
    private val snapshot = SnapshotPricing(price, "1", price, "0.5")
    private val rate = MediaRate("demo", "SECOND", mapOf("1280x720" to 2))
    private val request = """{"seconds":8,"size":"1280x720","prompt":"waves"}"""

    @Test fun snapshotAndActualSeconds() {
        val meter = MediaMeter.parse(VIDEO_PATH, request, rate, false)
        assertEquals(1616L, meter.scale(101, meter.limit))
        val result = meter.amounts(snapshot, null, 4)
        assertEquals(808L, result.charged)
        assertEquals(PricingCalc.cost(Usage(), price, "0.5") * 8, result.cost)
        assertFails { meter.amounts(snapshot, null, 0) }
        assertFails { meter.amounts(snapshot, null, 9) }
        assertFails { meter.scale(Long.MAX_VALUE, 2) }
    }

    @Test fun imageQuantityAndLegacyMode() {
        val meter = MediaMeter.parse(EDIT_PATH, """{"n":3}""", MediaRate("demo","IMAGE"), false)
        assertEquals(202L, meter.amounts(snapshot, null, 2).charged)
        assertEquals(101L, meter.copy(unit="REQUEST").amounts(snapshot, null, 2).charged)
        assertEquals(2, imageCount("""{"data":[{"url":"https://example.test/a"},{"b64_json":"AA=="}]}"""))
        assertFails { imageCount("""{"data":[{}]}""") }
        assertFails { imageCount("""{"data":[]}""") }
    }

    @Test fun invalidRequestsAreUnbillable() {
        for (body in listOf("{}", """{"seconds":0}""", """{"seconds":2,"size":"fake"}""",
            """{"seconds":4,"size":"1280x720","stream":true}""", """{"seconds":3.5,"size":"1280x720"}"""))
            assertFails { MediaMeter.parse(VIDEO_PATH, body, rate, false) }
        assertFails { MediaMeter.parse(VIDEO_PATH, request, null, false) }
        assertFails { MediaMeter.parse(VIDEO_PATH, request, rate, true) }
        assertFails { MediaMeter.parse(EDIT_PATH, request, rate, false) }
        assertFails { MediaMeter.parse(EDIT_PATH, """{"n":0}""", null, false) }
    }

    @Test fun protocolsAndIsolation() {
        val fixtures = mapOf(
            "video_ali" to """{"output":{"task_id":"j","task_status":"SUCCEEDED","video_url":"https://v"}}""",
            "video_doubao" to """{"id":"j","status":"succeeded","content":{"video_url":"https://v"}}""",
            "video_kling" to """{"data":{"task_id":"j","task_status":"succeed","task_result":{"videos":[{"url":"https://v"}]}}}""",
            "video_vidu" to """{"task_id":"j","state":"success","creations":[{"url":"https://v"}]}""",
            "video_gemini" to """{"name":"operations/j","done":true,"response":{"generateVideoResponse":{"generatedSamples":[{"video":{"uri":"https://v"}}]}}}""",
            "video_jimeng" to """{"code":10000,"data":{"task_id":"j","status":"done","video_url":"https://v"}}""",
            "video_vertex" to """{"name":"projects/p/locations/us/publishers/google/models/demo/operations/j","done":true,"response":{"videos":[{"uri":"https://v"}]}}""",
            "video_hailuo" to """{"task_id":"j","status":"Success","file_id":"clip"}"""
        )
        for ((name, body) in fixtures) {
            val wire = VideoWire(name,"demo")
            val input = if (name == "video_jimeng") request.replace(":8,", ":5,") else request
            val submit = wire.submit("https://example.test", "key", Json.parseToJsonElement(input).jsonObject)
            assertTrue(submit.url.startsWith("https://example.test/"))
            val json = Json.parseToJsonElement(body).jsonObject
            val parsed = wire.decode(wire.id(json), json)
            assertEquals(VideoStatus.Succeeded, parsed.status)
            if (name != "video_hailuo") assertEquals("https://v", parsed.url)
            assertFails { wire.decode("wrong", json) }
        }
    }

    @Test fun failedOrUnknownIsNeverSuccess() {
        val wire = VideoWire("video_doubao","demo")
        assertEquals(VideoStatus.Failed, wire.decode("j",Json.parseToJsonElement("""{"id":"j","status":"failed"}""").jsonObject).status)
        assertFails { wire.decode("j",Json.parseToJsonElement("""{"id":"j","status":"unexpected"}""").jsonObject) }
        assertFails { videoProtocol("video_ali,video_vidu", false) }
    }
}
