package logic

import kotlinx.serialization.json.*
import logic.protocol.OpenAiAdapter
import logic.protocol.ProtocolAdapter
import model.Channel
import neton.ai.*
import neton.ai.adapter.*
import neton.ai.adapter.openaicompatible.OperationWire
import neton.ai.protocol.ir.WireFormat
import neton.ai.protocol.profile.ProviderProfiles
import neton.ai.provider.GeneratedFile
import neton.ai.provider.ImageOptions
import kotlin.io.encoding.Base64

internal const val COMPACT = "/v1/responses/compact"
internal const val MODERATION = "/v1/moderations"
internal val operations = setOf(COMPACT, MODERATION)
internal val vendors = Vendor.entries.associateBy { it.profile }

internal object OllamaAdapter : ProtocolAdapter by OpenAiAdapter {
    override fun byteStreamDecoder() = OllamaFrames()
    override fun upstreamBody(body: String, upstreamModel: String, stream: Boolean) =
        ollamaRequest(Json.parseToJsonElement(body).jsonObject).toString()
}

internal fun Channel.imageProtocol() = when (type) {
    "gemini", "vertex_gemini" -> ImageProtocol.Google
    "qwen" -> ImageProtocol.DashScope
    "glm" -> ImageProtocol.Glm
    "siliconflow" -> ImageProtocol.SiliconFlow
    "doubao" -> ImageProtocol.Doubao
    "minimax" -> ImageProtocol.MiniMax
    "xai" -> ImageProtocol.Xai
    else -> null
}

internal fun validOperation(path: String, body: JsonObject): Boolean = runCatching {
    require("stream" !in body || body["stream"] == JsonPrimitive(false))
    val input = body["input"]
    if (path == COMPACT) {
        fun optional(key: String) = body[key]?.jsonPrimitive?.also { require(it.isString) }?.content
        CompactRequest(AiModelId("relay","model"),input,optional("previous_response_id"),optional("instructions"),
            JsonObject(body - setOf("model","input","previous_response_id","instructions","stream")))
    } else {
        require(body.keys.all { it in setOf("model","input","stream") })
        fun text(v: JsonElement?) = v is JsonPrimitive && v.isString && v.content.isNotBlank()
        require(text(input) || input is JsonArray && input.isNotEmpty() && (input.all(::text) || input.all {
            val part = it.jsonObject
            when (part["type"]?.jsonPrimitive?.content) {
                "text" -> text(part["text"])
                "image_url" -> text(part["image_url"]?.jsonObject?.get("url"))
                else -> false
            }
        }))
    }
    true
}.getOrDefault(false)

internal fun decodeOperation(path: String, request: String, response: String) {
    val result = Json.parseToJsonElement(response).jsonObject
    if (path == COMPACT) OperationWire.compact(result)
    else {
        val input = Json.parseToJsonElement(request).jsonObject.getValue("input")
        val count = if (input is JsonArray) input.size.takeIf { input.all { p -> p is JsonPrimitive } } else 1
        OperationWire.moderation(result,count)
    }
}

/** Apply the selected channel profile after model mapping and protocol conversion. */
internal fun Channel.adaptChat(body: String): String {
    val vendor = vendors[type] ?: return body
    val obj = Json.parseToJsonElement(body).jsonObject
    val profile = requireNotNull(ProviderProfiles.byName(vendor.profile))
    val result = profile.adapt(WireFormat.OPENAI_CHAT, obj)
    if (result["enable_thinking"] == JsonPrimitive(false)) return JsonObject(result - "thinking_budget").toString()
    return result.toString()
}

internal fun nativeImageOptions(body: String, images: List<GeneratedFile>, mask: GeneratedFile? = null): ImageOptions {
    val obj = Json.parseToJsonElement(body).jsonObject
    fun field(name: String) = obj[name]?.jsonPrimitive?.content
    val common = setOf("model","prompt","size","n","stream","seed","aspect_ratio","quality","output_format","provider_options","parameters")
    val options = mutableMapOf<String,JsonElement>()
    fun merge(fields: Map<String,JsonElement>) {
        for ((k,v) in fields) {
            require(k !in common && k !in setOf("image","images","mask") && k !in options)
            options[k] = v
        }
    }
    merge(obj - common)
    for (key in listOf("provider_options","parameters")) obj[key]?.let {
        merge(if (it is JsonPrimitive) Json.parseToJsonElement(it.content).jsonObject else it.jsonObject)
    }
    return ImageOptions(
        prompt = requireNotNull(field("prompt")).also { require(it.isNotBlank()) },
        n = field("n")?.toInt() ?: 1, size = field("size"), aspectRatio = field("aspect_ratio"),
        seed = field("seed")?.toLong(), quality = field("quality"), outputFormat = field("output_format"),
        images = images, mask = mask, providerOptions = mapOf("relay" to JsonObject(options))
    )
}

internal fun NativeImageModel.normalized(raw: String): String {
    return decode(Json.parseToJsonElement(raw).jsonObject).normalized()
}

internal fun neton.ai.provider.ImageResult.normalized(): String {
    val r = this
    return buildJsonObject {
        putJsonArray("data") {
            for (item in r.outputs) addJsonObject {
                when (item) {
                    is MediaOutput.Url -> put("url",item.url)
                    is MediaOutput.File -> put("b64_json",Base64.encode(item.file.bytes))
                }
            }
        }
        val u = r.usage
        if (u.inputTokens != null && u.outputTokens != null) putJsonObject("usage") {
            put("input_tokens",u.inputTokens)
            put("output_tokens",u.outputTokens)
            u.inputTokenDetails.cacheReadTokens?.let { putJsonObject("input_tokens_details") { put("cached_tokens",it) } }
        }
    }.toString()
}

internal fun Channel.supportsRoute(path: String): Boolean = when {
    path in operations -> type == "openai_compatible"
    path == EDIT_PATH -> type in setOf("openai_compatible","azure_openai","qwen","doubao","siliconflow","gemini","vertex_gemini")
    path == RelayEngine.IMAGES_PATH -> type in setOf("openai_compatible","azure_openai") || imageProtocol() != null
    type == "ollama" -> RelayRouter.capabilityFor(path) == "chat" && path != RelayEngine.RESPONSES_PATH
    else -> true
}

/** Explicit portable controls. Native client fields continue to pass through on legacy routes. */
internal class ChatControls(private val options: JsonObject) {
    private fun string(key: String) = options[key]?.jsonPrimitive?.also { require(it.isString) }?.content
    private val effort = string("thinking")
    private val budget = options["budget"]?.jsonPrimitive?.int
    private val cache = string("cache")
    private val ttl = string("ttl")
    private val key = string("key")
    init {
        require(options.keys.all { it in setOf("thinking","budget","cache","ttl","key") })
        require(effort != null || cache != null)
        require(effort == null || effort in setOf("none","low","medium","high"))
        require(budget == null || (budget in 1..1000000 && effort != null && effort != "none"))
        when (cache) {
            null -> require(key == null && ttl == null)
            "openai" -> PromptCache.OpenAI(requireNotNull(key),ttl)
            "anthropic" -> { require(key == null); PromptCache.Anthropic(ttl ?: "5m") }
            "gemini" -> { require(ttl == null); PromptCache.Gemini(requireNotNull(key)) }
            else -> error("cache")
        }
    }
    fun supports(ch: Channel, model: String): Boolean {
        val caps = RelayRouter.capabilities(ch,model)
        if (effort != null && "thinking" !in caps) return false
        if (budget != null && ch.type !in setOf("qwen","siliconflow","openrouter","anthropic","vertex_anthropic","bedrock","gemini","vertex_gemini")) return false
        if (cache == null) return true
        if ("cache" !in caps) return false
        return when (cache) {
            "openai" -> ch.type in setOf("openai_compatible","azure_openai")
            "anthropic" -> ch.type in setOf("anthropic","vertex_anthropic","bedrock")
            else -> ch.type in setOf("gemini","vertex_gemini") &&
                ch.paramOverride?.let { runCatching { Json.parseToJsonElement(it).jsonObject["cachedContent"] == JsonPrimitive(key) }.getOrDefault(false) } == true
        }
    }

    fun apply(body: String, type: String, user: Long): String {
        val obj = Json.parseToJsonElement(body).jsonObject
        return buildJsonObject {
            obj.forEach { (k,v) -> put(k,v) }
            effort?.let { level ->
                val enabled = level != "none"
                val tokens = budget ?: when (level) { "low" -> 1024; "medium" -> 4096; else -> 8192 }
                when (type) {
                    "anthropic","vertex_anthropic","bedrock" -> putJsonObject("thinking") {
                        put("type",if (enabled) "enabled" else "disabled")
                        if (enabled) put("budget_tokens",tokens)
                    }
                    "gemini","vertex_gemini" -> putJsonObject("generationConfig") {
                        obj["generationConfig"]?.jsonObject?.forEach { (k,v) -> put(k,v) }
                        putJsonObject("thinkingConfig") { put("thinkingBudget",if (enabled) tokens else 0) }
                    }
                    "bedrock_converse" -> putJsonObject("additionalModelRequestFields") {
                        obj["additionalModelRequestFields"]?.jsonObject?.forEach { (k,v) -> put(k,v) }
                        putJsonObject("thinking") {
                            put("type",if (enabled) "enabled" else "disabled")
                            if (enabled) put("budget_tokens",tokens)
                        }
                    }
                    else -> {
                        put("reasoning_effort",level)
                        if (budget != null && type in setOf("qwen","siliconflow")) put("thinking_budget",budget)
                    }
                }
            }
            when (cache) {
                "openai" -> {
                    put("prompt_cache_key",neton.security.digest.Sha256.hex("$user:$key"))
                    ttl?.let { put("prompt_cache_retention",it) }
                }
                "gemini" -> put("cachedContent",key)
                "anthropic" -> putJsonObject("cache_control") { put("type","ephemeral"); put("ttl",ttl ?: "5m") }
            }
        }.let {
            if (type == "openrouter" && budget != null)
                JsonObject(it - "reasoning_effort" + ("reasoning" to buildJsonObject { put("max_tokens",budget) }))
            else it
        }.toString()
    }
}

/** Normalize billed dimensions once, before both preauthorization and provider encoding. */
internal fun canonicalImageBody(raw: String): String {
    val obj = Json.parseToJsonElement(raw).jsonObject
    val params = obj["parameters"] ?: return raw
    val nested = if (params is JsonPrimitive) Json.parseToJsonElement(params.content).jsonObject else params.jsonObject
    val fields = obj.toMutableMap()
    val promoted = setOf("n","size","seed")
    for (name in promoted) nested[name]?.let {
        require(name !in obj)
        fields[name] = if (name == "size") JsonPrimitive(it.jsonPrimitive.content.replace('*','x')) else it
    }
    fields["parameters"] = JsonObject(nested - promoted)
    return JsonObject(fields).toString()
}
