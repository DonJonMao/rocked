package com.inspection.demo.protocol

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.Reader

/** Shared by both Android entry points and host tests. The reader is consumed exactly once. */
class Building4Catalog(reader: Reader) {
    data class TemplateOption(val id: String, val name: String)
    data class AssetOption(val id: String, val name: String, val code: String, val location: String)

    private val root = reader.use { JsonParser.parseReader(it).asJsonObject }
    private val templates = root.getAsJsonArray("templates").associate { it.asJsonObject.id to it.asJsonObject }
    private val assets = root.getAsJsonArray("assets").associate { it.asJsonObject.id to it.asJsonObject }
    private val JsonObject.id get() = get("id").asString
    private val JsonObject.name get() = get("name").asString
    val isDemo = root.get("demo")?.asBoolean != false

    fun listTemplates(): List<TemplateOption> = templates.values.map { TemplateOption(it.id, it.name) }

    fun listAssets(templateId: String): List<AssetOption> = templates.getValue(templateId)
        .getAsJsonArray("assetIds").map {
            val asset = assets.getValue(it.asString)
            AssetOption(asset.id, asset.name, asset.get("code").asString, asset.get("location").asString)
        }

    fun listTimeSlots(templateId: String): List<String> =
        templates.getValue(templateId).getAsJsonArray("timeSlots").map { it.asString }

    fun supportsEngineer(templateId: String): Boolean =
        templates.getValue(templateId).getAsJsonObject("source").get("page").asInt == 1

    fun listAssignees(): List<InspectionAssignee> =
        root.getAsJsonArray("assignees")?.map { InspectionAssignee(it.asJsonObject.id, it.asJsonObject.name) }
            ?: listOf(InspectionAssignee("demo-1", "演示巡检员 1"), InspectionAssignee("demo-2", "演示巡检员 2"))

    fun loadTask(
        templateId: String = "chiller",
        assetId: String? = null,
        taskId: String,
        assignee: InspectionAssignee = listAssignees().first(),
        schedule: InspectionSchedule? = null,
    ): TaskDispatchPayload {
        require(taskId.isNotBlank()) { "缺少任务编号" }
        val template = templates.getValue(templateId)
        val options = listAssets(templateId)
        val asset = assetId ?: options.first().id
        require(options.any { it.id == asset }) { "设备不属于所选模板" }
        require(isDemo || assignee in listAssignees()) { "执行人不在现场台账中" }
        return ProtocolCodec.decodeTaskDispatch(JsonObject().apply {
            add("template", template)
            add("asset", assets.getValue(asset))
            add("assignee", ProtocolCodec.json(assignee))
            add("steps", template.getAsJsonArray("steps"))
            schedule?.let { add("schedule", ProtocolCodec.json(it)) }
            addProperty("demo", isDemo)
        })
    }

    /**
     * A transfer cannot change category, asset binding, schedule or measurement definitions
     * by editing both ends of a self-declared reference. Validate only at first import.
     * Existing jobs keep their stored snapshot after a catalog upgrade.
     */
    fun validateImportedTask(task: TaskDispatchPayload): List<String> {
        val errors = TaskGuard.validateDispatch(task)
        if (errors.isNotEmpty()) return errors
        if (task.demo == false && !matchesSiteTask(task)) return listOf("任务与现场台账不符")
        val template = task.template
        if (template.id !in templates) {
            // v1 generic cabinets and the independent pressure example do not claim a source sheet.
            return if (template.source != null) listOf("本机目录不支持该源表模板") else emptyList()
        }
        if (listAssets(template.id).none { it.id == task.asset.id }) return listOf("设备不属于源表模板")
        val reference = loadTask(template.id, task.asset.id, "reference", schedule = task.schedule)
        val expected = reference.template
        if (template.source != expected.source || template.category != expected.category ||
            template.assetIds != expected.assetIds || template.timeSlots != expected.timeSlots) {
            return listOf("源表、类别、设备范围或时段与目录不符")
        }
        if (task.asset.name != reference.asset.name || isDemo && task.asset != reference.asset) {
            return listOf("设备编号、名称或位置与演示目录不符")
        }
        // The Web editor permits title, instruction, order, requirements, and new unstructured
        // checks in a *new* version. It cannot redefine a source field or its threshold.
        val revised = template.version > expected.version
        if (template.version < expected.version ||
            !revised && task.steps.map { it.id } != reference.steps.map { it.id }) return listOf("模板版本或步骤顺序不符")
        val byId = reference.steps.associateBy { it.id }
        fun normalized(fields: List<ReadingField>) = fields.map { it.copy(unit = it.unit.orEmpty()) }
        for (step in task.steps) {
            val original = byId[step.id]
            if (original == null) {
                if (!revised || step.type != "photo_check" || step.fields.isNotEmpty()) return listOf("新增步骤定义无效")
            } else if (original.type != step.type || normalized(original.fields) != normalized(step.fields) ||
                !revised && original.requirements != step.requirements) {
                return listOf("步骤类型、字段、标准或要求与模板不符")
            }
        }
        return emptyList()
    }

    /** Imported demo=false cannot promote an arbitrary file to an authorised site assignment. */
    fun matchesSiteTask(task: TaskDispatchPayload): Boolean {
        if (isDemo || task.demo != false || task.assignee !in listAssignees()) return false
        return runCatching {
            loadTask(task.template.id, task.asset.id, "compare", task.assignee, task.schedule) ==
                task.copy(recheckOf = null, requiredPhotoStepIds = null)
        }.getOrDefault(false)
    }
}
