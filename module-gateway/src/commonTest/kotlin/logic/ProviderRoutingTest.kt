package logic

import kotlinx.serialization.json.*
import model.Channel
import model.ModelPrice
import kotlin.test.*

class ProviderRoutingTest {
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject
    private val ch = Channel(name="test",type="openai_compatible",baseUrl="https://test",
        models="a,b",modelMapping="""{"a":"upstream"}""",capabilities="chat,cache")

    @Test fun modelCapabilitiesOverrideAndClear() {
        val changed = ch.copy(capabilities=RelayRouter.configure(ch,"upstream","compact,moderation"))
        assertEquals(setOf("compact","moderation"),RelayRouter.capabilities(changed,"a"))
        assertEquals(setOf("chat","cache"),RelayRouter.capabilities(changed,"b"))
        assertEquals(ch.capabilities,RelayRouter.configure(changed,"upstream",""))
        assertFails { RelayRouter.configure(ch,"upstream","compact@b") }
        assertEquals("compact",RelayRouter.capabilityFor(COMPACT))
        assertEquals("moderation",RelayRouter.capabilityFor(MODERATION))
    }

    @Test fun operationInputs() {
        assertTrue(validOperation(COMPACT,obj("""{"previous_response_id":"r"}""")))
        assertTrue(validOperation(COMPACT,obj("""{"input":[{"type":"message"}]}""")))
        assertFalse(validOperation(COMPACT,obj("""{"input":"abc","stream":true}""")))
        assertFalse(validOperation(COMPACT,obj("""{"input":"abc","max_tokens":1}""")))
        assertTrue(validOperation(MODERATION,obj("""{"input":["a","b"]}""")))
        assertFalse(validOperation(MODERATION,obj("""{"input":[]}""")))
        assertFalse(validOperation(MODERATION,obj("""{"input":["a",{}]}""")))
        assertFalse(ch.copy(type="ollama").supportsRoute(COMPACT))
    }

    @Test fun badResultsAreNeverSuccess() {
        assertFails { decodeOperation(COMPACT,"{}","""{"id":"r","output":[]}""") }
        assertFails { decodeOperation(MODERATION,"""{"input":"a"}""","""{"results":[]}""") }
    }

    @Test fun nativeProfilesAndPaths() {
        for ((type,v) in vendors) {
            val channel = ch.copy(type=type)
            val adapter = assertNotNull(RelayEngine.adapterForChannel(type))
            val path = RelayEngine.upstreamPathFor(adapter,channel,RelayEngine.CHAT_COMPLETIONS_PATH,"m",true)
            assertEquals(if (type=="ollama") "/api/chat" else v.chatBase+"/chat/completions",path)
        }
        assertEquals(8,listOf("qwen","minimax","xai","glm","doubao","siliconflow","gemini","vertex_gemini")
            .count { ch.copy(type=it).imageProtocol()!=null })
    }

    @Test fun portableThinking() {
        val controls = ChatControls(obj("""{"thinking":"high","budget":2048}"""))
        val qwen = ch.copy(type="qwen",capabilities="chat,thinking")
        assertTrue(controls.supports(qwen,"b"))
        assertFalse(controls.supports(ch,"b"))
        val q = obj(qwen.adaptChat(controls.apply("{}",qwen.type,1)))
        assertEquals(JsonPrimitive(true),q["enable_thinking"])
        assertEquals(JsonPrimitive(2048),q["thinking_budget"])
        assertContains(controls.apply("{}","gemini",1),"thinkingBudget")
        assertContains(controls.apply("{}","anthropic",1),"budget_tokens")
        assertFails { ChatControls(obj("""{"thinking":"none","budget":2}""")) }
    }

    @Test fun cacheIsolation() {
        val controls = ChatControls(obj("""{"cache":"openai","key":"prefix","ttl":"24h"}"""))
        assertTrue(controls.supports(ch,"a"))
        assertNotEquals(controls.apply("{}",ch.type,1),controls.apply("{}",ch.type,2))
        assertFalse(controls.supports(ch.copy(type="gemini"),"a"))
        assertFails { ChatControls(obj("""{"cache":"anthropic","ttl":"2h"}""")) }
        val google = ChatControls(obj("""{"cache":"gemini","key":"cachedContents/allow"}"""))
        assertFalse(google.supports(ch.copy(type="gemini"),"a"))
        assertTrue(google.supports(ch.copy(type="gemini",paramOverride="""{"cachedContent":"cachedContents/allow"}"""),"a"))
    }

    @Test fun cacheAndReasoningChargedOnce() {
        val p = ModelPrice(model="m",inputPrice="2",outputPrice="4",cacheReadPrice="1")
        val usage = UsageExtractor.fromJson("""{"usage":{"input_tokens":100,"input_tokens_details":{"cached_tokens":40},"output_tokens":20,"output_tokens_details":{"reasoning_tokens":12}}}""")
        val a = SnapshotPricing(p,"1",p,"0.5").amounts(usage)!!
        assertEquals(240L,a.charged)
        assertEquals(120L,a.cost)
    }
}
