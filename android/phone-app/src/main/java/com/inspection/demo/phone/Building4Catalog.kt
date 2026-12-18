package com.inspection.demo.phone

import android.content.Context
import com.inspection.demo.protocol.Building4Catalog as SharedCatalog
import com.inspection.demo.protocol.InspectionAssignee
import com.inspection.demo.protocol.InspectionSchedule
import com.inspection.demo.protocol.TaskDispatchPayload

/** Android resource adapter. Parsing and business logic are shared with the standalone Glass app. */
class Building4Catalog(context: Context) {
    private val catalog = SharedCatalog(context.assets.open("building4-catalog.json").bufferedReader())
    data class TemplateOption(val id: String, val name: String)
    data class AssetOption(val id: String, val name: String, val code: String, val location: String)

    val isDemo get() = catalog.isDemo
    fun listTemplates() = catalog.listTemplates().map { TemplateOption(it.id, it.name) }
    fun listAssets(templateId: String) = catalog.listAssets(templateId).map { AssetOption(it.id, it.name, it.code, it.location) }
    fun listTimeSlots(templateId: String) = catalog.listTimeSlots(templateId)
    fun supportsEngineer(templateId: String) = catalog.supportsEngineer(templateId)
    fun listAssignees() = catalog.listAssignees()
    fun validateImportedTask(task: TaskDispatchPayload) = catalog.validateImportedTask(task)
    fun matchesSiteTask(task: TaskDispatchPayload) = catalog.matchesSiteTask(task)

    fun loadTask(
        templateId: String = "chiller",
        assetId: String? = null,
        taskId: String,
        assignee: InspectionAssignee = listAssignees().first(),
        schedule: InspectionSchedule? = null,
    ) = catalog.loadTask(templateId, assetId, taskId, assignee, schedule)
}
