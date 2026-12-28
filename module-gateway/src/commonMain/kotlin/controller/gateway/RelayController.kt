package controller.gateway

import logic.ChannelLogic
import neton.core.annotations.Get
import neton.core.annotations.PathVariable
import neton.core.http.HttpStatus
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import logic.QuotaLogic
import logic.RateLimiter
import logic.SettlementLogic
import logic.RelayEngine
import logic.TokenLogic
import neton.core.annotations.Controller
import neton.core.annotations.Post
import logic.protocol.OpenAiAdapter
import logic.protocol.AnthropicAdapter
import logic.protocol.ProtocolAdapter
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import neton.core.http.HttpContext
import neton.core.interfaces.Identity
import neton.logging.Logger
import security.GatewayTokenIdentity

/** OpenAI 兼容协议面（gateway 组，TokenGuard 已认证）。裸响应，不走 envelope。 */
@Controller("/v1")
class RelayController(
    private val log: Logger,
    private val channelLogic: ChannelLogic,
    private val tokenLogic: TokenLogic,
    private val quotaLogic: QuotaLogic,
    private val settlementLogic: SettlementLogic,
    private val rateLimiter: RateLimiter,
) {
    private val engine get() = RelayEngine(log, channelLogic, tokenLogic, quotaLogic, settlementLogic, rateLimiter)

    @Post("/chat/completions")
    suspend fun chatCompletions(ctx: HttpContext, identity: Identity) =
        relay(ctx, identity, OpenAiAdapter, "/v1/chat/completions")

    /** OpenAI Responses API：同协议透传到 OpenAI 兼容 / Azure 上游；其它类型渠道不参与路由。 */
    @Post("/responses/compact")
    suspend fun compact(ctx: HttpContext, identity: Identity) =
        relay(ctx, identity, OpenAiAdapter, logic.COMPACT)

    @Post("/moderations")
    suspend fun moderate(ctx: HttpContext, identity: Identity) =
        relay(ctx, identity, OpenAiAdapter, logic.MODERATION)

    @Post("/responses")
    suspend fun responses(ctx: HttpContext, identity: Identity) =
        relay(ctx, identity, OpenAiAdapter, "/v1/responses")

    /** 图片生成：同协议透传到 OpenAI 兼容 / Azure 上游；渠道要声明 images 能力。 */
    @Post("/images/generations")
    suspend fun images(ctx: HttpContext, identity: Identity) =
        relay(ctx, identity, OpenAiAdapter, "/v1/images/generations")

    @Post("/images/edits")
    suspend fun edits(ctx: HttpContext, identity: Identity) = relayMultipart(ctx, identity, logic.EDIT_PATH)

    @Get("/images/tasks/{id}")
    suspend fun imageTask(@PathVariable id: String, ctx: HttpContext, identity: Identity) =
        videoAction(id, ctx, identity, image = true)

    @Post("/videos")
    suspend fun videos(ctx: HttpContext, identity: Identity) {
        if (logic.protocol.MultipartForm.boundary(ctx.request.contentType) != null)
            relayMultipart(ctx, identity, logic.VIDEO_PATH)
        else relay(ctx, identity, OpenAiAdapter, logic.VIDEO_PATH)
    }

    @Post("/videos/{id}/remix")
    suspend fun remix(@PathVariable id: String, ctx: HttpContext, identity: Identity) =
        relay(ctx, identity, OpenAiAdapter, logic.VIDEO_PATH, extras = RelayEngine.RelayExtras(remixId = id))

    @Post("/video/generations")
    suspend fun generations(ctx: HttpContext, identity: Identity) = videos(ctx, identity)

    @Get("/video/generations/{id}")
    suspend fun generation(@PathVariable id: String, ctx: HttpContext, identity: Identity) = videoAction(id, ctx, identity)

    @Get("/videos/{id}")
    suspend fun video(@PathVariable id: String, ctx: HttpContext, identity: Identity) =
        videoAction(id, ctx, identity)

    @Post("/videos/{id}/cancel")
    suspend fun cancelVideo(@PathVariable id: String, ctx: HttpContext, identity: Identity) =
        videoAction(id, ctx, identity, cancel = true)

    @Get("/videos/{id}/content")
    suspend fun content(@PathVariable id: String, ctx: HttpContext, identity: Identity) =
        videoAction(id, ctx, identity, content = true)

    internal suspend fun videoAction(id: String, ctx: HttpContext, identity: Identity,
                                    cancel: Boolean = false, content: Boolean = false, nativeProtocol: String? = null, image: Boolean = false) {
        suspend fun fail(status: HttpStatus, message: String) {
            ctx.response.status = status
            ctx.response.json(OpenAiAdapter.errorBody("video_error", message))
        }
        val token = (identity as? GatewayTokenIdentity)?.let { tokenLogic.get(it.tokenId) }
        if (token == null || token.status != 1 || token.userId.toString() != identity.id ||
            (token.allowedIps.isNotBlank() && !logic.NetGuard.ipAllowed(token.allowedIps, ctx.request.clientAddress)))
            return fail(HttpStatus.FORBIDDEN, "access denied")
        if (rateLimiter.acquire(token.id, token.rpmLimit, token.tpmLimit, token.concurrencyLimit,
                kotlin.time.Clock.System.now().toEpochMilliseconds()) != RateLimiter.Decision.ALLOWED)
            return fail(HttpStatus.TOO_MANY_REQUESTS, "rate limit exceeded")
        try {
            if (image) {
                val result = logic.MediaTasks(settlementLogic).image(id,token.userId,token.id,token.allowedModels)
                    ?: return fail(HttpStatus.NOT_FOUND,"image task unavailable")
                ctx.response.header("Cache-Control","private, no-store")
                ctx.response.json(result.toString())
                return
            }
            val body = logic.MediaTasks(settlementLogic).read(id, token.userId, token.id, cancel, if (content) ctx else null, token.allowedModels, nativeProtocol)
                ?: return fail(HttpStatus.NOT_FOUND, "video unavailable")
            if (!content) ctx.response.json(body)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
          catch (e: Exception) {
            if (content) throw e
            fail(HttpStatus.BAD_GATEWAY, "video operation unavailable")
        } finally {
            rateLimiter.release(token.id, token.concurrencyLimit)
        }
    }

    /** 重排序：同协议透传到 OpenAI 兼容上游；渠道要声明 rerank 能力。 */
    @Post("/rerank")
    suspend fun rerank(ctx: HttpContext, identity: Identity) =
        relay(ctx, identity, OpenAiAdapter, "/v1/rerank")

    /**
     * 文本转语音：JSON 进、音频字节出。上游不给 usage，按 `input` 的字符数计输入 token
     * （OpenAI 的 TTS 就是按字符收费，定价表里把「输入价」填成每百万字符的价即可）。
     */
    @Post("/audio/speech")
    suspend fun speech(ctx: HttpContext, identity: Identity) {
        val body = ctx.request.text()
        val chars = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(body).jsonObject["input"]?.jsonPrimitive?.contentOrNull?.length
        }.getOrNull() ?: 0
        relay(ctx, identity, OpenAiAdapter, "/v1/audio/speech", rawBody = body,
            extras = RelayEngine.RelayExtras(binaryResponse = true, requestUsage = logic.Usage(promptTokens = chars)))
    }

    /** 语音转文字 / 翻译：multipart 原样透传（只改写 model 字段），响应按上游的内容类型回。 */
    @Post("/audio/transcriptions")
    suspend fun transcriptions(ctx: HttpContext, identity: Identity) = relayMultipart(ctx, identity, "/v1/audio/transcriptions")

    @Post("/audio/translations")
    suspend fun translations(ctx: HttpContext, identity: Identity) = relayMultipart(ctx, identity, "/v1/audio/translations")

    private suspend fun relayMultipart(ctx: HttpContext, identity: Identity, path: String) {
        val contentType = ctx.request.contentType
        val boundary = logic.protocol.MultipartForm.boundary(contentType)
        if (boundary == null) {
            ctx.response.status = neton.core.http.HttpStatus.BAD_REQUEST
            ctx.response.json(OpenAiAdapter.errorBody("invalid_request_error", "multipart/form-data with a boundary is required"))
            return
        }
        val bytes = ctx.request.body()
        val model = logic.protocol.MultipartForm.field(bytes, boundary, "model")?.trim() ?: ""
        // 路由与计费只需要 model；真正发给上游的是原始字节
        val form = if (path in logic.mediaPaths) ctx.request.form() else null
        val files = if (form != null) ctx.request.uploadFiles() else null
        val fields = listOf("model", "n", "size", "seconds", "stream", "prompt", "aspect_ratio", "image", "input_reference") +
            if (path == logic.EDIT_PATH) listOf("provider_options","parameters","quality","output_format","seed","negative_prompt","function","strength","watermark","prompt_extend","thinking_mode") else emptyList()
        val arrays = listOf("images", "keyframes", "reference_images")
        val video = path == logic.VIDEO_PATH
        val uploads = if (video) files!!.all().toList() else emptyList()
        val fileField = uploads.firstOrNull()?.fieldName
        val sources = if (video) (arrays + listOf("input_reference","image")).filter { form!!.contains(it) } else emptyList()
        if (form != null && (fields.any { form.getAll(it).size > 1 } ||
                files!!.all().any { it.fieldName in listOf("model", "seconds", "n", "size", "stream") } ||
                sources.size + (if (fileField == null) 0 else 1) > 1 ||
                uploads.size > 9 || (fileField == "input_reference" && uploads.size > 1) ||
                uploads.any { it.fieldName != fileField || it.fieldName !in arrays + "input_reference" ||
                    it.contentType !in setOf("image/png","image/jpeg","image/webp") || it.size == 0L })) {
            ctx.response.status = HttpStatus.BAD_REQUEST
            ctx.response.json(OpenAiAdapter.errorBody("invalid_request_error", "invalid or duplicate media parts"))
            return
        }
        val inline = uploads.map { "data:${it.contentType};base64," + kotlin.io.encoding.Base64.encode(it.bytes()) }
        val synthetic = buildJsonObject {
            put("model", model)
            if (path in logic.mediaPaths) {
                if (fileField == "input_reference") put(fileField, inline.single())
                if (video) for (name in arrays) {
                    val entries = if (fileField == name) inline else form!!.getAll(name).orEmpty()
                    if (entries.isNotEmpty()) put(name, kotlinx.serialization.json.JsonArray(entries.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                }
                for (field in fields.drop(1)) {
                    if (path == logic.EDIT_PATH && field in listOf("image","input_reference")) continue
                    logic.protocol.MultipartForm.field(bytes, boundary, field)?.let { value ->
                        if (path == logic.EDIT_PATH && field in setOf("strength","watermark","prompt_extend","thinking_mode")) {
                            val parsed = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(value) }.getOrNull()
                            put(field,parsed ?: kotlinx.serialization.json.JsonPrimitive(value))
                        } else put(field,value)
                    }
                }
            }
        }.toString()
        relay(ctx, identity, OpenAiAdapter, path, rawBody = synthetic,
            extras = RelayEngine.RelayExtras(bodyBytes = bytes, contentType = contentType))
    }

    @Post("/embeddings")
    suspend fun embeddings(ctx: HttpContext, identity: Identity) =
        relay(ctx, identity, OpenAiAdapter, "/v1/embeddings")

    @Post("/messages")
    suspend fun messages(ctx: HttpContext, identity: Identity) =
        relay(ctx, identity, AnthropicAdapter, "/v1/messages")

    internal suspend fun relay(
        ctx: HttpContext, identity: Identity, inbound: ProtocolAdapter, path: String,
        rawBody: String? = null, extras: RelayEngine.RelayExtras = RelayEngine.RelayExtras(),
    ) {
        val tokenId = (identity as? GatewayTokenIdentity)?.tokenId
        val userId = identity.id.toLongOrNull()
        if (tokenId == null || userId == null) {
            ctx.response.status = neton.core.http.HttpStatus.UNAUTHORIZED
            ctx.response.json("""{"error":{"message":"invalid identity","type":"invalid_token","code":"invalid_token"}}""")
            return
        }
        engine.relay(ctx, userId, tokenId, inbound, path, rawBody, extras)
    }
}
