package controller.gateway

import kotlinx.serialization.json.*
import logic.*
import logic.protocol.OpenAiAdapter
import neton.core.annotations.*
import neton.core.http.HttpContext
import neton.core.http.HttpStatus
import neton.core.interfaces.Identity
import neton.logging.Logger

@Controller("/")
class NativeVideoController(
    log: Logger,
    channelLogic: ChannelLogic,
    tokenLogic: TokenLogic,
    quotaLogic: QuotaLogic,
    settlementLogic: SettlementLogic,
    rateLimiter: RateLimiter,
) {
    private val relay = RelayController(log, channelLogic, tokenLogic, quotaLogic, settlementLogic, rateLimiter)

    @Post("/kling/v1/videos/text2video")
    suspend fun text(ctx: HttpContext, identity: Identity) = handle(ctx, identity, NativeVideo.KLING)

    @Post("/kling/v1/videos/image2video")
    suspend fun image(ctx: HttpContext, identity: Identity) = handle(ctx, identity, NativeVideo.IMAGE)

    @Get("/kling/v1/videos/text2video/{id}")
    suspend fun textStatus(@PathVariable id: String, ctx: HttpContext, identity: Identity) =
        relay.videoAction(id, ctx, identity, nativeProtocol = NativeVideo.KLING)

    @Get("/kling/v1/videos/image2video/{id}")
    suspend fun imageStatus(@PathVariable id: String, ctx: HttpContext, identity: Identity) =
        relay.videoAction(id, ctx, identity, nativeProtocol = NativeVideo.IMAGE)

    @Post("/jimeng")
    suspend fun jimeng(ctx: HttpContext, identity: Identity) = handle(ctx, identity, NativeVideo.JIMENG)

    private suspend fun handle(ctx: HttpContext, identity: Identity, protocol: String) {
        var queryId: String? = null
        val body = ctx.request.text()
        val request = try {
            val obj = Json.parseToJsonElement(body).jsonObject
            if (protocol == NativeVideo.JIMENG) {
                require(ctx.request.queryParam("Version") == "2022-08-31")
                when (ctx.request.queryParam("Action")) {
                    "CVSync2AsyncGetResult" -> queryId = requireNotNull(obj.text("task_id"))
                    "CVSync2AsyncSubmitTask" -> Unit
                    else -> throw IllegalArgumentException()
                }
            }
            if (queryId == null) NativeVideo.normalize(protocol, obj) else null
        } catch (_: IllegalArgumentException) {
            ctx.response.status = HttpStatus.BAD_REQUEST
            ctx.response.json(OpenAiAdapter.errorBody("invalid_request_error", "invalid video request"))
            return
        }
        if (queryId != null) relay.videoAction(queryId, ctx, identity, nativeProtocol = protocol)
        else relay.relay(ctx, identity, OpenAiAdapter, VIDEO_PATH, request, RelayEngine.RelayExtras(nativeVideo = protocol))
    }
}
