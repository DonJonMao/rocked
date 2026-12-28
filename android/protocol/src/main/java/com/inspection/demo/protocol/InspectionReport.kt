package com.inspection.demo.protocol

import com.google.gson.Gson

/**
 * Stable, device-independent report snapshot produced after a task is received
 * and executed. Photo bytes stay in the app-private photo directory; the report
 * carries the validated metadata and the step references.
 */
data class InspectionReport(
    val schemaVersion: Int = 1,
    val taskId: String,
    val generatedAt: String,
    val status: String,
    val completedStepCount: Int,
    val totalStepCount: Int,
    val flaggedStepCount: Int,
    val template: InspectionTemplate,
    val asset: InspectionAsset,
    val assignee: InspectionAssignee,
    val schedule: InspectionSchedule? = null,
    val steps: List<InspectionReportStep>,
    val mode: String = "phone",
    val demo: Boolean = true,
    val abnormalStepCount: Int = steps.count { it.completion?.result == "abnormal" },
    val shutdownStepCount: Int = steps.count { it.completion?.result == "shutdown" },
    val standbyStepCount: Int = steps.count { it.completion?.result == "standby" },
    val notApplicableStepCount: Int = steps.count { it.completion?.result == "not_applicable" },
    val recheckOf: String? = null,
    val requiredPhotoStepIds: List<String>? = null,
)

data class InspectionReportStep(
    val step: InspectionStep,
    val completion: StepCompletePayload? = null,
    val photos: List<PhotoUploadPayload> = emptyList(),
)

object InspectionReportBuilder {
    private val flaggedResults = setOf("abnormal", "shutdown", "standby", "not_applicable")

    fun build(
        taskId: String,
        task: TaskDispatchPayload,
        completions: Map<String, StepCompletePayload>,
        photoMetadata: Map<String, PhotoUploadPayload>,
        generatedAt: String,
        mode: String = "phone",
    ): InspectionReport {
        require(mode in setOf("local", "phone")) { "任务来源无效" }
        val reportSteps = task.steps.map { step ->
            val completion = completions[step.id]
            if (completion != null && step.id in task.requiredPhotoStepIds.orEmpty()) {
                require(completion.photoIds.size >= task.minPhotosFor(step)) { "复检缺少指定步骤的照片" }
            }
            InspectionReportStep(
                step = step,
                completion = completion,
                photos = completion?.photoIds.orEmpty().map { id ->
                    val photo = photoMetadata[id]
                    require(photo != null && photo.photoId == id && photo.stepId == step.id) { "报告缺失照片或步骤不匹配" }
                    photo
                },
            )
        }
        val completedCount = reportSteps.count { it.completion != null }
        val flaggedCount = reportSteps.count { it.completion?.result in flaggedResults }
        return InspectionReport(
            taskId = taskId,
            generatedAt = generatedAt,
            status = if (completedCount == task.steps.size) "completed" else "in_progress",
            completedStepCount = completedCount,
            totalStepCount = task.steps.size,
            flaggedStepCount = flaggedCount,
            template = task.template,
            asset = task.asset,
            assignee = task.assignee,
            schedule = task.schedule,
            steps = reportSteps,
            mode = mode,
            demo = task.demo != false,
            recheckOf = task.recheckOf,
            requiredPhotoStepIds = task.requiredPhotoStepIds,
        )
    }
}

object InspectionReportCodec {
    private val gson = Gson()

    fun encode(report: InspectionReport): String = gson.toJson(report)

    /** v1 server uses extra="forbid". Local archives retain all extended fields. */
    fun encodeForUpload(report: InspectionReport): String {
        val wire = ProtocolCodec.json(report)
        listOf("mode", "demo", "recheckOf", "requiredPhotoStepIds", "abnormalStepCount", "shutdownStepCount", "standbyStepCount", "notApplicableStepCount")
            .forEach(wire::remove)
        wire.getAsJsonObject("schedule")?.remove("engineer")
        wire.getAsJsonArray("steps").forEach { it.asJsonObject.getAsJsonObject("completion")?.remove("requestId") }
        return gson.toJson(wire)
    }
}
