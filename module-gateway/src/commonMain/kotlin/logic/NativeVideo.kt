package logic

import neton.ai.adapter.video.VideoInputs

import kotlinx.serialization.json.*

/** Public native routes use platform IDs, public model names and the same billing input as /v1/videos. */
internal object NativeVideo {
    const val JIMENG = "video_jimeng"
    const val KLING = "video_kling"
    const val IMAGE = "video_kling_image"

    fun normalize(protocol: String, obj: JsonObject): String = buildJsonObject {
        val jimeng = protocol == JIMENG
        val common = setOf("prompt", "aspect_ratio", "size")
        val fields = if (jimeng) setOf("req_key", "image_urls", "binary_data_base64", "frames", "seed")
            else setOf("model", "model_name", "image", "image_tail", "duration", "negative_prompt",
                "mode", "version", "sound", "voice_list", "cfg_scale", "static_mask", "dynamic_masks", "camera_control", "external_task_id")
        require(obj.keys.all { it in common || it in fields })
        for (field in common) obj[field]?.let { put(field, it) }
        if (jimeng) {
            put("model", requireNotNull(obj.text("req_key")))
            val frames = obj["frames"]?.let { requireNotNull(it.jsonPrimitive.intOrNull) } ?: 121
            require(frames == 121 || frames == 241)
            put("seconds", (frames - 1) / 24)
            require("image_urls" !in obj || "binary_data_base64" !in obj)
            obj["image_urls"]?.let { put("images", it) }
            obj["binary_data_base64"]?.let { values ->
                putJsonArray("images") {
                    for (value in values.jsonArray) {
                        require(value.jsonPrimitive.isString && value.jsonPrimitive.content.isNotBlank())
                        add("data:image/png;base64," + value.jsonPrimitive.content)
                    }
                }
            }
            obj["seed"]?.let { put("seed", requireNotNull(it.jsonPrimitive.longOrNull)) }
        } else {
            require("model_name" !in obj || "model" !in obj || obj["model_name"] == obj["model"])
            put("model", requireNotNull(obj.text("model_name") ?: obj.text("model")))
            put("seconds", obj["duration"]?.let { requireNotNull(it.jsonPrimitive.intOrNull) } ?: 5)
            require((protocol == IMAGE) == ("image" in obj))
            VideoInputs(obj)
            for (field in fields - setOf("model","model_name","duration")) obj[field]?.let { put(field, it) }
        }
    }.toString()

    fun response(protocol: String, json: String, url: String? = null): String {
        val task = Json.parseToJsonElement(json).jsonObject
        val jm = protocol == JIMENG
        val status = when (task.text("status")) {
            "completed" -> if (jm) "done" else "succeed"
            "failed", "cancelled" -> "failed"
            "queued" -> if (jm) "in_queue" else "submitted"
            else -> if (jm) "generating" else "processing"
        }
        return buildJsonObject {
            put("code", if (jm) 10000 else 0)
            put("message", "Success")
            putJsonObject("data") {
                put("task_id", task.getValue("id"))
                put(if (jm) "status" else "task_status", status)
                if (url != null) {
                    if (jm) put("video_url", url)
                    else putJsonObject("task_result") {
                        putJsonArray("videos") { addJsonObject {
                            put("url", url)
                            task.text("seconds")?.let { put("duration", it) }
                        } }
                    }
                }
            }
        }.toString()
    }
}
