package logic

import kotlin.test.*
import neton.ai.provider.GeneratedFile

class WanRoutingTest {
    @Test fun parametersCannotBypassMetering() {
        val raw = canonicalImageBody("""{"prompt":"cat","parameters":{"n":3,"size":"1280*720","seed":0,"thinking_mode":false}}""")
        val price = MediaRate("wan","IMAGE",mapOf("1280x720" to 2))
        val meter = MediaMeter.parse(RelayEngine.IMAGES_PATH,raw,price,false)
        val options = nativeImageOptions(raw,emptyList())
        assertEquals(3,meter.limit)
        assertEquals(600L,meter.scale(100,meter.limit))
        assertEquals(meter.limit,options.n)
        assertEquals(meter.size,options.size)
        assertEquals(0L,options.seed)
        assertEquals("false",options.providerOptions["relay"]?.get("thinking_mode").toString())
    }

    @Test fun conflictsRejected() {
        assertFails { canonicalImageBody("""{"n":1,"parameters":{"n":2}}""") }
        assertFails { canonicalImageBody("""{"size":"512x512","parameters":{"size":"1024*1024"}}""") }
        assertFails { nativeImageOptions("""{"prompt":"x","provider_options":{"n":4}}""",emptyList()) }
        assertFails { nativeImageOptions("""{"prompt":"x","watermark":false,"parameters":{"watermark":true}}""",emptyList()) }
    }

    @Test fun editPreservesBytesAndFlags() {
        val file = GeneratedFile(byteArrayOf(1,2),"image/png")
        val mask = GeneratedFile(byteArrayOf(3,4),"image/png")
        val o = nativeImageOptions("""{"prompt":"x","provider_options":"{\"strength\":0.5}"}""",listOf(file),mask)
        assertSame(mask,o.mask)
        assertSame(file,o.images.single())
        assertEquals("0.5",o.providerOptions["relay"]?.get("strength").toString())
    }
}
