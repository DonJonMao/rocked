package com.inspection.demo.protocol

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.text.SimpleDateFormat
import java.util.Locale

/** Wire decoding uses JSON token types. Gson's model conversion silently coerces strings to booleans and numbers. */
object ProtocolCodec {
    private val gson = Gson()
    private val envelopeKeys = setOf("type", "version", "messageId", "commandId", "taskId", "sentAt", "deviceId", "payload")
    private val instant = Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?(?:Z|[+-]\d\d:\d\d)""")
    private val digest = Regex("[a-fA-F0-9]{64}")

    fun encode(envelope: ProtocolEnvelope): String = gson.toJson(envelope)
    fun json(value: Any): JsonObject = gson.toJsonTree(value).asJsonObject

    /** Re-issue even legacy rechecks with a version old clients must reject. */
    fun dispatch(taskId: String, task: TaskDispatchPayload, sentAt: String): ProtocolEnvelope {
        val recheck = task.recheckOf != null || task.requiredPhotoStepIds != null
        if (recheck) require(task.recheckOf != taskId && !task.recheckOf.isNullOrBlank() &&
            !task.requiredPhotoStepIds.isNullOrEmpty()) { "复检单缺少有效的原单或补拍步骤" }
        return ProtocolEnvelope(
            type = "task.dispatch", version = if (recheck) ProtocolEnvelope.RECHECK_VERSION else 1,
            taskId = taskId, commandId = ProtocolCommandIds.dispatch(taskId),
            sentAt = sentAt, payload = json(task),
        )
    }

    fun decode(raw: String): ProtocolEnvelope {
        require(raw.length <= 2 * 1024 * 1024 && raw.toByteArray().size <= 2 * 1024 * 1024) { "协议消息超过 2 MB" }
        val root = JsonReader(raw.reader()).use { input ->
            val value = input.element(0)
            require(input.peek() == JsonToken.END_DOCUMENT && value.isJsonObject) { "无效协议对象" }
            value.asJsonObject
        }
        require(envelopeKeys.containsAll(root.keySet())) { "协议含有未知顶层字段" }
        val version = root.positive("version")
        val type = root.required("type")
        val task = root.string("taskId")
        val command = root.string("commandId")
        val device = root.string("deviceId")
        val body = root.obj("payload")
        val sentAt = root.required("sentAt")
        checkInstant(sentAt)
        if (type == "device.heartbeat") {
            require(!device.isNullOrBlank()) { "心跳缺少设备标识" }
        } else {
            require(!task.isNullOrBlank() && task == task.trim() && task.length <= 128) { "taskId 无效" }
            require(!command.isNullOrBlank()) { "缺少 commandId" }
            val expected = when (type) {
                "task.dispatch" -> ProtocolCommandIds.dispatch(task)
                "task.return" -> {
                    require(TaskGuard.identifier.matches(task)) { "退单编号无效" }
                    ProtocolCommandIds.taskReturn(task)
                }
                "task.start" -> ProtocolCommandIds.taskStart(task)
                "task.pause" -> ProtocolCommandIds.taskPause(task)
                "task.resume" -> ProtocolCommandIds.taskResume(task)
                "task.ack" -> ProtocolCommandIds.taskAck(task, body.bool("accepted"))
                "task.complete" -> ProtocolCommandIds.taskComplete(task)
                "step.complete" -> ProtocolCommandIds.stepComplete(task, body.required("expectedStepId"), body.positive("revision"))
                "step.ack" -> ProtocolCommandIds.stepAck(task, body.required("expectedStepId"), body.positive("revision"), body.bool("accepted"))
                "photo.upload" -> ProtocolCommandIds.photoUpload(body.required("photoId"))
                "photo.ack" -> ProtocolCommandIds.photoAck(body.required("photoId"), body.bool("accepted"))
                "step.draft" -> {
                    val prefix = "draft-$task-${body.required("expectedStepId")}-${body.positive("revision")}-"
                    require(command.startsWith(prefix) && command.length > prefix.length) { "草稿 commandId 不匹配" }
                    command
                }
                else -> error("不支持的消息类型")
            }
            require(command == expected) { "commandId 与任务或步骤不匹配" }
        }
        return ProtocolEnvelope(type, version, root.required("messageId"), command, task, sentAt, device, body).also {
            require(it.supportedVersion()) { "不支持的协议版本或缺少复检信息" }
        }
    }

    fun checkInstant(value: String) { instantMillis(value) }

    internal fun instantMillis(value: String): Long {
        require(instant.matches(value)) { "时间须使用带时区的 ISO 日期时间" }
        // API 24 lacks java.time. Strip fractional seconds only for the calendar validity check.
        val basic = value.replace(Regex("""\.\d+"""), "")
        val seconds = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply { isLenient = false }.parse(basic)
        val fraction = value.substringAfter('.', "").takeWhile { it.isDigit() }.take(3).padEnd(3, '0')
        return requireNotNull(seconds).time + fraction.toLong()
    }

    /** Bound nesting before building the tree. Reject duplicate keys, including escaped spellings. */
    private fun JsonReader.element(depth: Int): JsonElement {
        require(depth <= 32) { "JSON 嵌套过深" }
        return when (peek()) {
            JsonToken.BEGIN_OBJECT -> JsonObject().also { obj ->
                beginObject()
                while (hasNext()) {
                    val name = nextName()
                    require(!obj.has(name)) { "JSON 属性名重复" }
                    obj.add(name, element(depth + 1))
                }
                endObject()
            }
            JsonToken.BEGIN_ARRAY -> JsonArray().also { array ->
                beginArray()
                while (hasNext()) array.add(element(depth + 1))
                endArray()
            }
            JsonToken.STRING -> JsonPrimitive(nextString())
            JsonToken.NUMBER -> {
                val number = nextString()
                require(number.length <= 100) { "数字过长" }
                JsonPrimitive(number.toBigDecimal())
            }
            JsonToken.BOOLEAN -> JsonPrimitive(nextBoolean())
            JsonToken.NULL -> { nextNull(); JsonNull.INSTANCE }
            else -> error("无效 JSON")
        }
    }

    private fun JsonElement.asText(key: String): String {
        require(isJsonPrimitive && asJsonPrimitive.isString) { "$key 必须为字符串" }
        return asString
    }

    private fun JsonObject.string(key: String): String? = get(key)?.asText(key)

    private fun JsonObject.required(key: String): String =
        string(key)?.takeIf { it.isNotBlank() } ?: error("缺少 $key")

    private fun JsonObject.bool(key: String, default: Boolean? = null): Boolean {
        val value = get(key) ?: return default ?: error("缺少 $key")
        require(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) { "$key 必须为布尔值" }
        return value.asBoolean
    }

    private fun JsonObject.number(key: String): Double? {
        val value = get(key) ?: return null
        require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber && value.asDouble.isFinite()) { "$key 必须为有限数字" }
        return value.asDouble
    }

    private fun JsonObject.integer(key: String, default: Int? = null): Int {
        val value = get(key) ?: return default ?: error("缺少 $key")
        require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "$key 必须为整数" }
        return value.asString.toIntOrNull() ?: error("$key 必须为整数")
    }

    private fun JsonObject.positive(key: String): Int = integer(key).also { require(it > 0) { "$key 必须为正整数" } }
    private fun JsonObject.obj(key: String): JsonObject = get(key)?.takeIf { it.isJsonObject }?.asJsonObject ?: error("$key 必须为对象")
    private fun JsonObject.array(key: String): JsonArray = get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: error("$key 必须为数组")
    private fun JsonObject.strings(key: String): List<String> = if (!has(key)) emptyList() else array(key).map { it.asText(key) }
    private fun JsonObject.requestId(): String? = string("requestId")?.also {
        require(it.matches(Regex("[A-Za-z0-9._-]{1,128}"))) { "requestId 无效" }
    }

    fun payload(envelope: ProtocolEnvelope, type: Class<out Any>): Any {
        require(envelope.supportedVersion()) { "不支持的协议版本" }
        val body = envelope.payload
        val payload: Any = when (envelope.type) {
            "task.dispatch" -> decodeTaskDispatch(body).also {
                require(it.recheckOf == null || it.recheckOf != envelope.taskId) { "复检不能引用自身" }
            }
            "task.return" -> {
                require(body.bool("accepted") && !body.bool("retryable", false)) { "未确认退单" }
                val replacement = body.string("replacementTaskId")?.also {
                    require(TaskGuard.identifier.matches(it) && it != envelope.taskId) { "关联复检编号无效" }
                }
                TaskAckPayload(true, body.required("reason").also { require(it.length <= 256) },
                    replacementTaskId = replacement)
            }
            "step.draft", "step.complete" -> decodeStep(body, envelope.type == "step.draft")
            "task.ack", "task.start", "task.pause", "task.resume" ->
                TaskAckPayload(body.bool("accepted"), body.string("reason"), body.bool("retryable", false))
            "step.ack" -> StepAckPayload(body.required("expectedStepId"), body.positive("revision"), body.bool("accepted"),
                body.string("reason"), body.requestId())
            "photo.ack" -> PhotoAckPayload(body.required("photoId"), body.bool("accepted"), body.string("reason"),
                body.bool("retryable", false), body.bool("requestOriginal", false))
            "task.complete" -> TaskCompletePayload(body.bool("accepted"), body.string("reason"))
            "photo.upload" -> PhotoUploadPayload(
                body.required("photoId"), body.required("stepId"), body.required("fileName"),
                body.required("mimeType"), body.positive("width"), body.positive("height"),
                body.required("sha256"), body.positive("sizeBytes").toLong(),
            ).also {
                require(it.sizeBytes <= PhotoIntegrity.maxBytes && digest.matches(it.sha256.orEmpty())) { "照片大小或摘要无效" }
                require(it.mimeType in setOf("image/jpeg", "image/png", "image/webp")) { "不支持的图片格式" }
                require(it.fileName.length <= 255 && it.fileName.none { c -> c == '/' || c == '\\' || c.isISOControl() }) { "无效照片文件名" }
            }
            "device.heartbeat" -> DeviceHeartbeatPayload(body.required("appVersion"), body.required("connection"), body.integer("batteryPercent")).also {
                require(it.connection in setOf("disconnected", "bluetooth", "p2p", "ready")) { "连接状态无效" }
                require(it.batteryPercent in 0..100) { "电量超出范围" }
            }
            else -> error("不支持的消息类型")
        }
        require(type.isInstance(payload)) { "消息类型与要求的载荷不符" }
        return payload
    }

    private fun decodeStep(body: JsonObject, draft: Boolean): Any {
        val readings = if (body.has("readings")) body.obj("readings").entrySet().associate {
            it.key to it.value.asText("读数")
        } else emptyMap()
        val photos = body.strings("photoIds")
        require(photos.all { it.isNotBlank() } && photos.distinct().size == photos.size) { "照片编号空白或重复" }
        val id = body.required("expectedStepId")
        val revision = body.positive("revision")
        val result = body.string("result")
        val note = body.string("note")
        val asset = body.string("assetCode")
        val confirmed = body.bool("confirmed", false)
        val faultTime = body.string("faultTime")
        return if (draft) StepDraftPayload(id, revision, result, readings, note, photos, asset, confirmed, faultTime)
        else StepCompletePayload(id, revision, result, readings, note, photos, asset, confirmed, faultTime,
            body.string("completedAt")?.also(::checkInstant), body.requestId())
    }

    internal fun decodeTaskDispatch(body: JsonObject): TaskDispatchPayload {
        val template = with(body.obj("template")) {
            val source = if (!has("source")) null else with(obj("source")) {
                InspectionSource(required("file"), positive("page"), required("section"))
            }
            InspectionTemplate(required("id"), required("name"), positive("version"), string("category"),
                string("description"), source, strings("assetIds"), strings("timeSlots"))
        }
        val asset = with(body.obj("asset")) {
            InspectionAsset(required("id"), required("code"), required("name"), required("location"))
        }
        val assignee = with(body.obj("assignee")) { InspectionAssignee(required("id"), required("name")) }
        val schedule = if (!body.has("schedule")) null else with(body.obj("schedule")) {
            InspectionSchedule(required("date"), required("timeSlot"), string("shift"), get("engineer")?.asText("schedule.engineer"))
        }
        val steps = body.array("steps").map { row ->
            val step = row.asJsonObject
            val req = with(step.obj("requirements")) {
                StepRequirements(integer("minPhotos", 0), bool("resultRequired", false),
                    bool("abnormalNoteRequired", false), bool("confirmationRequired", true))
            }
            val fields = if (!step.has("fields")) emptyList() else step.array("fields").map { field ->
                with(field.asJsonObject) {
                    ReadingField(required("id"), required("label"), required("kind"), string("unit"), strings("options"),
                        string("expected"), number("min"), number("max"), bool("minExclusive", false), bool("maxExclusive", false))
                }
            }
            InspectionStep(step.required("id"), step.required("type"), step.required("title"), step.required("instruction"), req, fields)
        }
        return TaskDispatchPayload(template, asset, assignee, steps, schedule,
            if (body.has("demo")) body.bool("demo") else null,
            if (body.has("recheckOf")) body.required("recheckOf") else null,
            if (body.has("requiredPhotoStepIds")) body.strings("requiredPhotoStepIds") else null)
    }
}
