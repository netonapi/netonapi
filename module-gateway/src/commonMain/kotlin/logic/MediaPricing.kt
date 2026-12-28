package logic

import neton.ai.adapter.video.VideoInputs

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import neton.database.dbContext

internal const val VIDEO_PATH = "/v1/videos"
internal const val EDIT_PATH = "/v1/images/edits"
internal val mediaPaths = setOf(VIDEO_PATH, EDIT_PATH, "/v1/images/generations")

@Serializable
data class MediaRate(val model: String, val unit: String, val sizes: Map<String, Int> = emptyMap(),
                     val kling: List<KlingSpec> = emptyList()) {
    fun validate() {
        require(model.isNotBlank() && model.length <= 128 && model == model.trim())
        require(unit in setOf("IMAGE", "SECOND", "REQUEST", "TOKEN"))
        if (kling.isNotEmpty()) {
            require(unit == "REQUEST" && sizes.isEmpty() && kling.size <= 128)
            kling.forEach { it.validate() }
            require(kling.distinctBy { it.copy(saleBps = 1, costBps = 1) }.size == kling.size)
        }
        require(sizes.size <= 64 && sizes.all { (k, v) ->
            k.matches(Regex("[1-9][0-9]{0,4}x[1-9][0-9]{0,4}")) && v in 1..1000
        })
    }
}

internal suspend fun mediaRates(model: String? = null): List<MediaRate> =
    dbContext().fetchAll("SELECT model,unit,sizes,kling_specs FROM gateway_media_rates " +
        (if (model == null) "ORDER BY model" else "WHERE model=:m"),
        if (model == null) emptyMap() else mapOf("m" to model)).map {
        MediaRate(it.stringOrNull("model")!!, it.stringOrNull("unit")!!,
            Json.decodeFromString<Map<String, Int>>(it.stringOrNull("sizes")!!),
            Json.decodeFromString<List<KlingSpec>>(it.stringOrNull("kling_specs")!!)).also { r -> r.validate() }
    }

@Serializable
internal data class MediaMeter(val unit: String, val limit: Int, val size: String, val factor: Int,
                               val kling: KlingSpec? = null, val videoTokens: Boolean = false) {
    fun scale(amount: Long, quantity: Int, cost: Boolean = false): Long {
        require(quantity in 1..limit && factor in 1..1000)
        val multiplier = (if (unit == "IMAGE" || unit == "SECOND") quantity else 1) * factor.toLong()
        require(amount >= 0 && amount <= Long.MAX_VALUE / multiplier)
        val scaled = amount * multiplier
        return kling?.let { scaleBps(scaled, if (cost) it.costBps else it.saleBps) } ?: scaled
    }

    fun amounts(snapshot: SnapshotPricing, usage: Usage?, count: Int): SettlementAmounts {
        require((unit == "TOKEN") == (snapshot.sale.perRequestPrice == null))
        val base = requireNotNull(snapshot.amounts(usage))
        return base.copy(charged = scale(base.charged, count), cost = scale(base.cost, count, cost = true))
    }

    fun snapshot(json: String) = JsonObject(Json.parseToJsonElement(json).jsonObject +
        ("media" to Json.encodeToJsonElement(this))).toString()

    // Output timestamps may include encoder padding. Never change the purchased SKU.
    fun matchesDuration(seconds: Double?) = kling == null || seconds == null ||
        (seconds.isFinite() && seconds in (kling.seconds - 0.1)..(kling.seconds + 0.1))

    fun evidence(count: Int, usage: Usage, seconds: Double? = null) = JsonObject(Json.parseToJsonElement(usageJson(usage)).jsonObject +
        mapOf("quantity" to JsonPrimitive(if (videoTokens) usage.completionTokens else count), "unit" to JsonPrimitive(unit), "size" to JsonPrimitive(size),
            "factor" to JsonPrimitive(factor)) +
        (seconds?.takeIf { it.isFinite() }?.let { mapOf("reportedSeconds" to JsonPrimitive(it)) } ?: emptyMap()) +
        (kling?.let { mapOf("kling" to Json.encodeToJsonElement(it)) } ?: emptyMap())).toString()

    companion object {
        fun parse(path: String, body: String, rate: MediaRate?, tokenPrice: Boolean): MediaMeter {
            val obj = Json.parseToJsonElement(body).jsonObject
            val video = path == VIDEO_PATH
            require(obj["stream"] == null || obj["stream"] == JsonPrimitive(false))
            val n = obj["n"]?.jsonPrimitive?.content?.toInt() ?: 1
            require(n in 1..100 && (!video || n == 1))
            val size = obj["size"]?.jsonPrimitive?.content ?: ""
            require(size.length <= 32)
            if (video) {
                VideoInputs(obj)
                require(size.isEmpty() || size.matches(Regex("[1-9][0-9]{0,4}x[1-9][0-9]{0,4}")))
                require("seconds" !in obj || obj.getValue("seconds").jsonPrimitive.intOrNull in 1..3600)
                require("duration" !in obj && "frames" !in obj)
            }
            rate?.validate()
            val unit = rate?.unit ?: if (tokenPrice) "TOKEN" else "REQUEST"
            require((unit == "TOKEN") == tokenPrice && (!video || rate != null))
            require(if (video) unit != "IMAGE" else unit != "SECOND")
            val spec = if (!rate?.kling.isNullOrEmpty()) {
                require(video && "mode" in obj && "seconds" in obj)
                require(obj["sound"] == JsonPrimitive("on") || obj["sound"] == JsonPrimitive("off"))
                requireNotNull(rate!!.kling.singleOrNull { it.matches(obj) })
            } else {
                if (video) require(listOf("version","sound","voice_list").none { it in obj })
                null
            }
            val factor = if (rate == null || rate.sizes.isEmpty()) 1 else requireNotNull(rate.sizes[size])
            val limit = if (unit == "SECOND") requireNotNull(obj["seconds"]?.jsonPrimitive?.intOrNull) else n
            require(limit in 1..3600)
            return MediaMeter(unit, limit, size, factor, spec, video && tokenPrice)
        }
    }
}

internal fun imageCount(body: String): Int {
    val data = Json.parseToJsonElement(body).jsonObject.getValue("data").jsonArray
    require(data.isNotEmpty() && data.all { item ->
        listOf("url", "b64_json").any { key ->
            val value = item.jsonObject[key] as? JsonPrimitive
            value != null && value.isString && value.content.isNotBlank()
        }
    })
    return data.size
}
