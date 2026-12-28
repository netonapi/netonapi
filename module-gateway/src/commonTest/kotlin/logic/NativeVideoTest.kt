package logic

import neton.ai.adapter.video.VideoWire

import kotlin.test.*
import kotlinx.serialization.json.*
import neton.http.client.HttpClientBody

class NativeVideoTest {
    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun submit(protocol: String, json: String, model: String = "demo") =
        VideoWire(protocol, model).submit("https://example.test", "key", obj(json))
    private fun body(protocol: String, json: String, model: String = "demo") =
        obj((submit(protocol, json, model).body as HttpClientBody.Json).text)

    @Test fun orderedFrames() {
        val input = """{"images":["a","b"]}"""
        assertTrue(submit("video_vidu", input).url.endsWith("/start-end2video"))
        assertEquals("b", body("video_kling_image",input).text("image_tail"))
        assertEquals("b", body("video_hailuo",input).text("last_frame_image"))
        assertEquals("a", body("video_ali",input).getValue("input").jsonObject.text("first_frame_url"))
        val media = body("video_ali",input,"wan2.7-i2v").getValue("input").jsonObject.getValue("media").jsonArray
        assertEquals(listOf("first_frame","last_frame"), media.map { it.jsonObject.text("type") })
        val roles = body("video_doubao",input).getValue("content").jsonArray.drop(1)
        assertEquals(listOf("first_frame","last_frame"), roles.map { it.jsonObject.text("role") })
    }

    @Test fun explicitReferences() {
        val refs = """{"reference_images":["a","b"]}"""
        assertTrue(submit("video_vidu", refs).url.endsWith("/reference2video"))
        assertEquals(2, body("video_ali",refs).getValue("input").jsonObject.getValue("reference_urls").jsonArray.size)
        val roles = body("video_doubao",refs).getValue("content").jsonArray.drop(1)
        assertTrue(roles.all { it.jsonObject.text("role") == "reference_image" })
        assertFails { submit("video_kling_image", refs) }
        assertFails { submit("video_hailuo", refs) }
    }

    @Test fun googleImages() {
        val data = """{"keyframes":["data:image/png;base64,YQ==","data:image/png;base64,Yg=="]}"""
        for (protocol in listOf("video_vertex","video_gemini")) {
            val item = body(protocol,data).getValue("instances").jsonArray.single().jsonObject
            assertEquals("Yg==", item.getValue("lastFrame").jsonObject.text("bytesBase64Encoded"))
            val refs = body(protocol,data.replace("keyframes","reference_images")).getValue("instances").jsonArray.single().jsonObject
            assertEquals(2,refs.getValue("referenceImages").jsonArray.size)
            assertFalse("image" in refs)
        }
    }

    @Test fun jimengFrames() {
        val data = """{"req_key":"demo","binary_data_base64":["YQ==","Yg=="],"frames":241,"seed":12}"""
        val normalized = NativeVideo.normalize(NativeVideo.JIMENG,obj(data))
        assertEquals("10", obj(normalized).text("seconds"))
        val request = body("video_jimeng",normalized)
        assertEquals(obj(data)["binary_data_base64"],request["binary_data_base64"])
        assertEquals("241",request.text("frames"))
        assertEquals("12",request.text("seed"))
        val multi = body("video_jimeng","""{"keyframes":["a","b","c"]}""")
        assertEquals(3,multi.getValue("image_urls").jsonArray.size)
        assertFails { NativeVideo.normalize(NativeVideo.JIMENG,obj(data.replace("241","120"))) }
    }

    @Test fun rejectConflictsAndTruncation() {
        for (input in listOf("""{"images":[]}""","""{"keyframes":["a"]}""","""{"image":"a","images":["b"]}""",
            """{"images":["a",null]}""","""{"images":["a",""]}""","""{"image_tail":"b"}""",
            """{"keyframes":["a","b","c"]}""")) assertFails { submit("video_vidu",input) }
        assertFails { submit("video_jimeng","""{"images":["a","data:image/png;base64,AA=="]}""") }
        assertFails { NativeVideo.normalize(NativeVideo.KLING,obj("""{"model":"m","image":"a"}""")) }
        assertFails { NativeVideo.normalize(NativeVideo.IMAGE,obj("""{"model":"m","image":"a","callback_url":"x"}""")) }
    }
}
