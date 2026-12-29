package com.inspection.demo.protocol

import com.google.gson.JsonObject
import java.security.MessageDigest
import java.util.UUID

data class ProtocolEnvelope(
    val type: String,
    val version: Int = 1,
    val messageId: String = UUID.randomUUID().toString(),
    val commandId: String? = null,
    val taskId: String? = null,
    val sentAt: String,
    val deviceId: String? = null,
    val payload: JsonObject = JsonObject(),
) {
    // Build 5 stored complete rechecks as v1. Keep reading those snapshots.
    // Only a dispatch carrying both evidence obligations can use v2.
    internal fun supportedVersion(): Boolean = version == 1 ||
        (version == RECHECK_VERSION && type == "task.dispatch" &&
            payload.has("recheckOf") && payload.has("requiredPhotoStepIds"))

    companion object {
        const val RECHECK_VERSION = 2
    }
}

/**
 * Small, persistence-friendly replay ledger for protocol messages.
 *
 * A retry may reuse a command id while the SDK assigns a new message id, or
 * it may deliver the exact same message again. Recording both identities lets
 * a receiver suppress duplicate notifications after an Activity/SDK restart
 * without making the transport layer depend on Android storage.
 */
class ProtocolReplayLedger(
    initialKeys: Collection<String> = emptyList(),
    private val maxKeys: Int = 512,
) {
    init {
        require(maxKeys > 0) { "maxKeys must be positive" }
    }

    private val keys = LinkedHashSet<String>().apply {
        initialKeys.filter(String::isNotBlank).takeLast(maxKeys).forEach(::add)
    }

    /** Returns true only for the first delivery of this envelope identity. */
    @Synchronized
    fun remember(envelope: ProtocolEnvelope): Boolean {
        val candidates = keysFor(envelope)
        if (candidates.isEmpty() || candidates.any { it in keys }) return false
        candidates.forEach(keys::add)
        while (keys.size > maxKeys) keys.iterator().let { iterator -> iterator.next(); iterator.remove() }
        return true
    }

    @Synchronized
    fun isRemembered(envelope: ProtocolEnvelope): Boolean = keysFor(envelope).any { it in keys }

    @Synchronized
    fun snapshot(): Set<String> = keys.toSet()

    private fun keysFor(envelope: ProtocolEnvelope): List<String> = buildList {
        envelope.commandId?.trim()?.takeIf { it.isNotEmpty() }?.let {
            // v1 command ids and revisions identify a *step*. An edited,
            // previously rejected submission has its own durable identity.
            val submission = if (envelope.type in setOf("step.ack", "step.complete")) {
                envelope.payload.get("requestId")?.asString?.let { id -> "|request|$id" }.orEmpty()
            } else ""
            add("command|${envelope.taskId.orEmpty()}|${envelope.type}|$it$submission")
        }
        envelope.messageId.trim().takeIf { it.isNotEmpty() }?.let {
            add("message|$it")
        }
    }
}

data class InspectionTemplate(
    val id: String,
    val name: String,
    val version: Int,
    val category: String? = null,
    val description: String? = null,
    val source: InspectionSource? = null,
    val assetIds: List<String> = emptyList(),
    val timeSlots: List<String> = emptyList(),
)

data class InspectionSource(
    val file: String,
    val page: Int,
    val section: String,
)

data class InspectionAsset(
    val id: String,
    val code: String,
    val name: String,
    val location: String,
)

data class InspectionAssignee(
    val id: String,
    val name: String,
)

data class InspectionStep(
    val id: String,
    val type: String,
    val title: String,
    val instruction: String,
    val requirements: StepRequirements,
    val fields: List<ReadingField> = emptyList(),
)

data class ReadingField(
    val id: String,
    val label: String,
    val kind: String,
    val unit: String? = null,
    val options: List<String> = emptyList(),
    val expected: String? = null,
    val min: Double? = null,
    val max: Double? = null,
    val minExclusive: Boolean = false,
    val maxExclusive: Boolean = false,
)

data class StepRequirements(
    val minPhotos: Int = 0,
    val resultRequired: Boolean = false,
    val abnormalNoteRequired: Boolean = false,
    val confirmationRequired: Boolean = true,
)

data class TaskDispatchPayload(
    val template: InspectionTemplate,
    val asset: InspectionAsset,
    val assignee: InspectionAssignee,
    val steps: List<InspectionStep>,
    val schedule: InspectionSchedule? = null,
    /** Missing in v1 snapshots. Only a verified site catalog may explicitly opt out of demo mode. */
    val demo: Boolean? = null,
    val recheckOf: String? = null,
    val requiredPhotoStepIds: List<String>? = null,
) {
    fun minPhotosFor(step: InspectionStep): Int =
        if (step.id in requiredPhotoStepIds.orEmpty()) maxOf(1, step.requirements.minPhotos)
        else step.requirements.minPhotos
}

data class InspectionSchedule(
    val date: String,
    val timeSlot: String,
    val shift: String? = null,
    val engineer: String? = null,
)

data class StepCompletePayload(
    val expectedStepId: String,
    val revision: Int,
    val result: String? = null,
    val readings: Map<String, String> = emptyMap(),
    val note: String? = null,
    val photoIds: List<String> = emptyList(),
    val assetCode: String? = null,
    val confirmed: Boolean = false,
    val faultTime: String? = null,
    val completedAt: String? = null,
    val requestId: String? = null,
)

/** A resumable, non-committing copy of the current step values. */
data class StepDraftPayload(
    val expectedStepId: String,
    val revision: Int = 1,
    val result: String? = null,
    val readings: Map<String, String> = emptyMap(),
    val note: String? = null,
    val photoIds: List<String> = emptyList(),
    val assetCode: String? = null,
    val confirmed: Boolean = false,
    val faultTime: String? = null,
)

data class TaskAckPayload(
    val accepted: Boolean,
    val reason: String? = null,
    val retryable: Boolean = false,
    /** A task.return may reserve the connection for a specific replacement. */
    val replacementTaskId: String? = null,
)

data class StepAckPayload(
    val expectedStepId: String,
    val revision: Int,
    val accepted: Boolean,
    val reason: String? = null,
    val requestId: String? = null,
)

data class PhotoAckPayload(
    val photoId: String,
    val accepted: Boolean,
    val reason: String? = null,
    val retryable: Boolean = false,
    val requestOriginal: Boolean = false,
) {
    init {
        require(!requestOriginal || (!accepted && retryable)) { "原图请求必须为可重试的拒绝回执" }
    }
}

data class TaskCompletePayload(
    val accepted: Boolean,
    val reason: String? = null,
)

data class DeviceHeartbeatPayload(
    val appVersion: String,
    val connection: String,
    val batteryPercent: Int,
)

/** Stable command identities for acknowledgements with different outcomes. */
object ProtocolCommandIds {
    fun dispatch(taskId: String): String = "cmd-dispatch-$taskId"

    fun taskAck(taskId: String, accepted: Boolean): String =
        "ack-$taskId-${if (accepted) "accepted" else "rejected"}"

    fun taskReturn(taskId: String): String = "cmd-return-$taskId"

    fun taskStart(taskId: String): String = "start-$taskId"

    fun taskPause(taskId: String): String = "pause-$taskId"

    fun taskResume(taskId: String): String = "resume-$taskId"

    fun stepComplete(taskId: String, stepId: String, revision: Int): String =
        "complete-$taskId-$stepId-$revision"

    fun photoUpload(photoId: String): String = "photo-$photoId"

    fun taskComplete(taskId: String): String = "complete-task-$taskId"

    fun stepAck(taskId: String, stepId: String, revision: Int, accepted: Boolean): String =
        "ack-step-$taskId-$stepId-$revision-${if (accepted) "accepted" else "rejected"}"

    fun photoAck(photoId: String, accepted: Boolean): String =
        "ack-photo-$photoId-${if (accepted) "accepted" else "rejected"}"
}

/** Text-channel metadata sent immediately before the JPEG/PNG/WebP stream. */
data class PhotoUploadPayload(
    val photoId: String,
    val stepId: String,
    val fileName: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val sha256: String? = null,
    val sizeBytes: Long = 0L,
)

/**
 * Correlates a file callback with its text-channel metadata without trusting
 * an SDK-generated temporary path. The photo id is the primary key; the
 * original file name is a second exact guard against cross-task misbinding.
 */
object PhotoTransferMatcher {
    fun matches(payload: PhotoUploadPayload, receivedFileName: String): Boolean {
        val received = receivedFileName.substringAfterLast('/').substringAfterLast('\\').trim()
        if (received.isBlank()) return false
        val expectedName = payload.fileName.substringAfterLast('/').substringAfterLast('\\').trim()
        if (expectedName.isNotBlank() && received.equals(expectedName, ignoreCase = true)) return true

        val expectedId = payload.photoId.trim()
        if (expectedId.isBlank()) return false
        val receivedStem = received.substringBeforeLast('.', received)
        return receivedStem.equals(expectedId, ignoreCase = true)
    }
}

object PhotoIntegrity {
    const val maxBytes: Long = 10L * 1024L * 1024L
    private val allowedMimeTypes = setOf("image/jpeg", "image/png", "image/webp")

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    fun validate(payload: PhotoUploadPayload, bytes: ByteArray): List<String> {
        val errors = mutableListOf<String>()
        if (payload.mimeType !in allowedMimeTypes) errors += "不支持的图片格式：${payload.mimeType}"
        if (bytes.isEmpty()) errors += "照片文件为空"
        if (bytes.size > maxBytes) errors += "照片超过 10 MB"
        if (payload.sizeBytes > 0 && payload.sizeBytes != bytes.size.toLong()) {
            errors += "照片大小校验失败"
        }
        if (!payload.sha256.isNullOrBlank() && !payload.sha256.equals(sha256(bytes), ignoreCase = true)) {
            errors += "照片 SHA-256 校验失败"
        }
        if (payload.width <= 0 || payload.height <= 0) errors += "照片尺寸无效"
        return errors
    }
}

object StepValidator {
    private val basic = listOf("normal", "abnormal")
    private val electrical = basic + listOf("shutdown", "standby")
    private val hvac = electrical + "not_applicable"
    private val inactiveResults = setOf("shutdown", "standby", "not_applicable")
    private val decimal = Regex("""[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[Ee][+-]?[0-9]+)?""")
    val timePattern = Regex("""(?:[01][0-9]|2[0-3]):[0-5][0-9]""")

    fun allowedResults(template: InspectionTemplate): List<String> = when (template.category) {
        "暖通" -> hvac
        "电气" -> electrical
        else -> basic
    }

    fun validate(
        step: InspectionStep,
        result: String?,
        readings: Map<String, String>,
        note: String?,
        photoIds: List<String>,
        faultTime: String? = null,
        template: InspectionTemplate? = null,
    ): List<String> {
        val errors = mutableListOf<String>()
        if (step.requirements.resultRequired && result.isNullOrBlank()) {
            errors += "请选择检查结果"
        } else if (result != null && result !in (template?.let(::allowedResults) ?: basic)) {
            errors += "该模板不支持此检查状态"
        }
        if (result == "abnormal" && note.isNullOrBlank()) errors += "异常结果需要填写说明"
        if (result in inactiveResults && note.isNullOrBlank()) errors += "停机/待机/不涉及需要填写状态原因"
        if (photoIds.size < step.requirements.minPhotos) errors += "至少需要 ${step.requirements.minPhotos} 张照片"
        if (!faultTime.isNullOrEmpty() && (result != "abnormal" || !timePattern.matches(faultTime))) {
            errors += "仅异常项可填故障发现时间，格式应为 HH:mm"
        }
        errors += validateReadingKeys(step, readings)
        // Shutdown, standby and N/A keep any previous raw readings without requiring them.
        if (result in inactiveResults) return errors
        step.fields.forEach { field ->
            val raw = readings[field.id].orEmpty()
            val input = raw.trim()
            val value = if (field.kind == "number" && decimal.matches(input)) input.toDoubleOrNull() else null
            val invalid = when {
                input.isEmpty() -> "请填写：${field.label}"
                field.kind == "select" && raw !in field.options -> "${field.label}不在选项范围内"
                field.kind == "number" && (value == null || !value.isFinite()) -> "${field.label}必须为有效数字"
                else -> null
            }
            // A valid measurement outside the specified range is reportable.
            // A malformed measurement is never reportable, even with an explanation.
            if (invalid != null) errors += invalid
            else if (result != "abnormal") {
                val below = value != null && field.min != null && (if (field.minExclusive) value <= field.min else value < field.min)
                val above = value != null && field.max != null && (if (field.maxExclusive) value >= field.max else value > field.max)
                if (below || above || field.expected != null && raw != field.expected) {
                    errors += "${field.label}不符合标准，请登记异常并说明"
                }
            }
        }
        return errors
    }

    /** Validate the shape of partial readings without requiring completion. */
    fun validateReadingKeys(step: InspectionStep, readings: Map<String, String>): List<String> {
        val allowedFieldIds = step.fields.map { it.id }.toSet()
        val unknownFieldIds = readings.keys.filter { it !in allowedFieldIds }
        return if (unknownFieldIds.isEmpty()) {
            emptyList()
        } else {
            listOf("存在未定义检查字段：${unknownFieldIds.joinToString()}")
        }
    }
}

/** Characters offered by the manual editor, including GB2312 level-one Hanzi. */
object ManualAssetCode {
    const val maximumLength = 256
    const val symbols = "-_./:+# ，。℃%"
    fun supports(code: String): Boolean = code.length in 1..maximumLength && code.all { c ->
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in symbols || isLevelOne(c)
    }

    private fun isLevelOne(c: Char): Boolean {
        val gb = charset("GB2312")
        val raw = c.toString().toByteArray(gb)
        if (raw.size != 2 || String(raw, gb) != c.toString()) return false
        val row = (raw[0].toInt() and 255) - 160
        val column = (raw[1].toInt() and 255) - 160
        return row in 16..55 && column in 1..94 && (row < 55 || column <= 89)
    }
}

object TaskGuard {
    internal val identifier = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val cabinetTemplates = setOf("template-cabinet-inspection", "demo-cabinet")

    private fun validIds(ids: List<String>): Boolean = ids.all(identifier::matches) && ids.distinct().size == ids.size

    private val datePattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

    fun validDate(value: String): Boolean = datePattern.matches(value) && runCatching {
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { isLenient = false }.parse(value)
    }.isSuccess

    /** Identity checks shared by file import and direct Glass3 delivery. */
    fun validateDispatchEnvelope(envelope: ProtocolEnvelope): List<String> {
        val errors = mutableListOf<String>()
        if (envelope.type != "task.dispatch") errors += "消息类型必须是 task.dispatch"
        if (!envelope.supportedVersion()) errors += "不支持的 task.dispatch 协议版本：${envelope.version}"
        if (envelope.commandId.isNullOrBlank()) errors += "task.dispatch 缺少 commandId"
        if (!identifier.matches(envelope.taskId.orEmpty())) errors += "task.dispatch 缺少或不支持此 taskId"
        if (!envelope.commandId.isNullOrBlank() && !envelope.taskId.isNullOrBlank() &&
            envelope.commandId != ProtocolCommandIds.dispatch(envelope.taskId.trim())) {
            errors += "task.dispatch commandId 与 taskId 不匹配"
        }
        return errors
    }

    fun validateDispatch(task: TaskDispatchPayload): List<String> {
        val errors = mutableListOf<String>()
        if (!identifier.matches(task.template.id) || task.template.name.isBlank() || task.template.version < 1) {
            errors += "任务模板信息不完整"
        }
        if (!identifier.matches(task.asset.id) || task.asset.code.isBlank() || task.asset.code.trim() != task.asset.code || task.asset.name.isBlank() || task.asset.location.isBlank()) {
            errors += "巡检设备信息不完整"
        } else if (!ManualAssetCode.supports(task.asset.code)) {
            errors += "资产码过长或含镜腿无法输入的字符，请核对台账"
        }
        if (!identifier.matches(task.assignee.id) || task.assignee.name.isBlank()) {
            errors += "执行人信息不完整"
        }
        val template = task.template
        template.source?.let {
            if (it.file.isBlank() || it.section.isBlank() || it.page < 1) errors += "源表信息不完整"
            if (template.category !in setOf("电气", "暖通")) errors += "不支持的源表类别"
            if (template.assetIds.isEmpty() || template.timeSlots.isEmpty()) errors += "源表缺少设备或巡检时段"
            if (task.schedule == null) errors += "请指定巡检日期、时段及班次"
        }
        if (template.id in cabinetTemplates && template.category != null) errors += "机柜模板类别无效"
        if (!validIds(template.assetIds)) errors += "模板设备编号无效或重复"
        if (template.timeSlots.any { !StepValidator.timePattern.matches(it) } ||
            template.timeSlots.distinct().size != template.timeSlots.size) errors += "模板时段无效或重复"
        if (task.template.assetIds.isNotEmpty() && task.asset.id !in task.template.assetIds) {
            errors += "巡检设备不属于所选模板"
        }
        task.schedule?.let { schedule ->
            if (!validDate(schedule.date)) errors += "巡检日期无效"
            if (!StepValidator.timePattern.matches(schedule.timeSlot)) errors += "巡检时段格式应为 HH:mm"
            if (task.template.timeSlots.isNotEmpty() && schedule.timeSlot !in task.template.timeSlots) {
                errors += "巡检时段不属于所选模板"
            }
            if (schedule.shift !in setOf("白班", "夜班")) errors += "班次须为白班或夜班"
            if (!schedule.engineer.isNullOrBlank() && template.source?.page != 1) errors += "本表没有值班工程师栏"
        }
        if (task.steps.isEmpty()) {
            errors += "任务没有检查步骤"
        }
        val stepIds = task.steps.map { it.id }
        if (task.recheckOf != null || task.requiredPhotoStepIds != null) {
            val targets = task.requiredPhotoStepIds.orEmpty()
            if (!identifier.matches(task.recheckOf.orEmpty()) || targets.isEmpty() ||
                !validIds(targets) || !stepIds.containsAll(targets)) errors += "复检原任务或补拍步骤无效"
        }
        if (!validIds(stepIds)) {
            errors += "检查步骤编号为空或重复"
        }
        if (task.steps.size < 3) errors += "检查步骤至少需要设备确认、检查项和提交记录"
        if (task.steps.firstOrNull()?.type != "asset_check") errors += "首个步骤必须确认巡检设备"
        if (task.steps.lastOrNull()?.type != "review_submit") errors += "末个步骤必须提交巡检记录"
        if (task.steps.size >= 3 && task.steps.drop(1).dropLast(1).any { it.type != "photo_check" }) {
            errors += "设备确认和提交记录之间只能是检查项"
        }
        task.steps.forEach { step ->
            if (step.type.isBlank() || step.title.isBlank() || step.instruction.isBlank()) errors += "检查步骤信息不完整：${step.id}"
            if (step.type != "photo_check" && step.fields.isNotEmpty()) {
                errors += "设备核验和提交记录不能要求填写读数"
            }
            if (step.type == "photo_check" && template.id in cabinetTemplates && step.requirements.minPhotos < 1) {
                errors += "旧机柜检查项至少需要一张照片"
            }
            if (step.requirements.minPhotos < 0) errors += "照片数量要求无效：${step.id}"
            val fieldIds = step.fields.map { it.id }
            if (!validIds(fieldIds)) {
                errors += "检查字段编号为空或重复：${step.id}"
            }
            step.fields.forEach { field ->
                if (field.kind !in setOf("number", "select", "text")) {
                    errors += "检查字段类型无效：${field.id}"
                }
                if (field.label.isBlank()) errors += "检查字段名称不能为空：${field.id}"
                if (field.kind == "select") {
                    if (field.options.isEmpty() || field.options.any(String::isBlank) || field.options.distinct().size != field.options.size ||
                        field.expected != null && field.expected !in field.options) errors += "选择字段选项或期望值无效：${field.id}"
                } else if (field.options.isNotEmpty() || field.expected != null) {
                    errors += "非选择字段不能指定选项或期望值：${field.id}"
                }
                if (field.kind != "number" && (field.min != null || field.max != null) ||
                    field.minExclusive && field.min == null || field.maxExclusive && field.max == null ||
                    field.min?.isFinite() == false || field.max?.isFinite() == false ||
                    field.min != null && field.max != null && (field.min > field.max ||
                        field.min == field.max && (field.minExclusive || field.maxExclusive))) {
                    errors += "检查字段范围无效：${field.id}"
                }
            }
        }
        return errors
    }

    /**
     * A device may keep only one active task snapshot. A different dispatch
     * cannot replace it until every step in the existing snapshot is
     * committed. The same task id is an idempotent replay and is therefore
     * accepted.
     */
    fun activeDispatchRejection(
        existingTaskId: String?,
        existingStepIds: List<String>?,
        completedStepIds: Set<String>,
        incomingTaskId: String,
    ): String? {
        if (existingTaskId.isNullOrBlank() || existingTaskId == incomingTaskId) return null
        if (existingStepIds == null || existingStepIds.any { it !in completedStepIds }) {
            return "已有未完成任务，请先完成或恢复当前任务"
        }
        return null
    }

    fun validatePhotoMetadata(
        task: TaskDispatchPayload,
        metadata: PhotoUploadPayload,
        completedStepIds: Set<String>,
        existingPhotos: Map<String, PhotoUploadPayload>,
    ): List<String> {
        if (metadata.photoId.isBlank()) {
            return listOf("照片编号无效")
        }
        if (task.steps.none { it.id == metadata.stepId }) {
            return listOf("照片步骤不存在")
        }
        val existing = existingPhotos[metadata.photoId]
        if (existing != null && existing != metadata) {
            return listOf("照片编号对应的元数据不一致")
        }
        if (existing == null && task.steps.firstOrNull { it.id !in completedStepIds }?.id != metadata.stepId) {
            return listOf("只有当前步骤可以新增照片")
        }
        return emptyList()
    }

    fun acceptsStepDraft(
        task: TaskDispatchPayload,
        draft: StepDraftPayload,
        completedStepIds: Set<String>,
    ): Boolean {
        if (draft.revision < 1 || task.steps.getOrNull(draft.revision - 1)?.id != draft.expectedStepId) return false
        if (draft.expectedStepId in completedStepIds) return true
        return task.steps.firstOrNull { it.id !in completedStepIds }?.id == draft.expectedStepId
    }

    fun validateStepDraft(
        task: TaskDispatchPayload,
        draft: StepDraftPayload,
        completedStepIds: Set<String>,
    ): List<String> {
        if (!acceptsStepDraft(task, draft, completedStepIds)) {
            return listOf("草稿步骤顺序、版本或步骤编号不匹配")
        }
        val step = task.steps.firstOrNull { it.id == draft.expectedStepId }
            ?: return listOf("草稿步骤不存在")
        return StepValidator.validateReadingKeys(step, draft.readings)
    }

    fun acceptsStepCompletion(
        task: TaskDispatchPayload,
        completion: StepCompletePayload,
        completedStepIds: Set<String>,
    ): Boolean {
        if (completion.revision < 1 || task.steps.getOrNull(completion.revision - 1)?.id != completion.expectedStepId) return false
        if (completedStepIds != task.steps.take(completedStepIds.size).map { it.id }.toSet()) return false
        if (completion.expectedStepId in completedStepIds) return true
        return task.steps.firstOrNull { it.id !in completedStepIds }?.id == completion.expectedStepId
    }

    fun validateStepCompletion(
        task: TaskDispatchPayload,
        completion: StepCompletePayload,
        completedStepIds: Set<String>,
        availablePhotos: Map<String, PhotoUploadPayload>,
        existingCompletion: StepCompletePayload? = null,
    ): List<String> {
        if (!acceptsStepCompletion(task, completion, completedStepIds)) {
            return listOf("步骤顺序、版本或步骤编号不匹配")
        }
        // A completed step is replayed idempotently. Its original result is
        // already committed; do not let a retry mutate it. A conflicting
        // payload with the same step/revision is rejected so a buggy or
        // duplicated sender cannot get a positive ACK for data that was not
        // actually stored.
        if (completion.expectedStepId in completedStepIds) {
            return if (existingCompletion == completion) {
                emptyList()
            } else {
                listOf("重复步骤提交内容不一致")
            }
        }
        val step = task.steps.first { it.id == completion.expectedStepId }
        if (step.id in task.requiredPhotoStepIds.orEmpty() && completion.photoIds.size < task.minPhotosFor(step)) {
            return listOf("原单本项缺图，复检至少需要 ${task.minPhotosFor(step)} 张照片")
        }
        if (step.type in setOf("asset_check", "review_submit") && !step.requirements.resultRequired &&
            (completion.result != null || !completion.faultTime.isNullOrEmpty())) {
            return listOf("本步未配置检查结果")
        }
        if (step.type == "photo_check" && completion.requestId != null && !completion.confirmed) {
            return listOf("请明确完成本检查项")
        }
        if (step.type == "asset_check") {
            if (completion.assetCode?.trim() != task.asset.code) {
                return listOf("资产码不匹配，请核对目标设备 ${task.asset.name}（${task.asset.code}）")
            }
            if (!completion.confirmed) return listOf("请确认设备名称和位置一致")
        }
        if (step.type == "review_submit" && !completion.confirmed) {
            return listOf("请确认已核对全部巡检记录")
        }
        if (completion.photoIds.size != completion.photoIds.toSet().size) {
            return listOf("同一照片不能重复关联到本步骤")
        }
        val missingPhotos = completion.photoIds.filterNot { it in availablePhotos }
        if (missingPhotos.isNotEmpty()) return listOf("照片尚未落盘：${missingPhotos.joinToString()}")
        val wrongStepPhotos = completion.photoIds.filter { photoId ->
            availablePhotos[photoId]?.let { photo ->
                photo.photoId != photoId || photo.stepId != completion.expectedStepId
            } ?: false
        }
        if (wrongStepPhotos.isNotEmpty()) {
            return listOf("照片与当前步骤不匹配：${wrongStepPhotos.joinToString()}")
        }
        return StepValidator.validate(
            step,
            completion.result,
            completion.readings,
            completion.note,
            completion.photoIds,
            completion.faultTime,
            task.template,
        )
    }
}
