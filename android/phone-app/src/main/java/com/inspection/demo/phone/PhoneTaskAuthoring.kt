package com.inspection.demo.phone

import android.content.Context
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import com.inspection.demo.protocol.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Only prepares a preview. Storage and dispatch happen after explicit confirmation. */
internal class PhoneTaskAuthoring(
    private val context: Context,
    private val catalog: Building4Catalog,
    private val preview: (ImportedTaskDispatch) -> Unit,
) {
    private fun spinner(labels: List<String>) = Spinner(context).apply { choices(labels) }

    private fun Spinner.choices(labels: List<String>) {
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels)
    }

    /** Creation and reinspection both require a fresh operator and schedule. */
    private inner class AssignmentFields(private val recheck: Boolean = false) {
        private val operators = catalog.listAssignees()
        private val assignee = spinner(listOf("请选择执行人") + operators.map { it.name })
        private val date = EditText(context).apply {
            hint = "实际日期 yyyy-MM-dd"
            setText(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()))
        }
        private val slot = spinner(emptyList())
        private val shift = spinner(listOf("请选择班次", "白班", "夜班"))
        private val engineer = EditText(context).apply { hint = "值班工程师（选填，不代表签名）" }

        fun addTo(content: LinearLayout) {
            listOf(date, slot, shift, assignee, engineer).forEach { content.addView(it) }
            if (!recheck) {
                shift.setSelection(1)
                assignee.setSelection(1)
            }
        }

        fun configure(times: List<String>, supportsEngineer: Boolean) {
            val slots = times.ifEmpty { listOf(SimpleDateFormat("HH:mm", Locale.US).format(Date())) }
            slot.choices(listOf("请选择巡检时段") + slots)
            if (!recheck) slot.setSelection(1)
            engineer.text.clear()
            engineer.visibility = if (supportsEngineer) View.VISIBLE else View.GONE
        }

        fun submit(accept: (InspectionAssignee, InspectionSchedule) -> Unit) {
            val day = date.text.toString().trim()
            if (!TaskGuard.validDate(day)) {
                date.error = "巡检日期无效，请按 yyyy-MM-dd 填写"
                date.requestFocus()
                return
            }
            date.error = null
            val operator = operators.getOrNull(assignee.selectedItemPosition - 1)
            if (operator == null || slot.selectedItemPosition < 1 || shift.selectedItemPosition < 1) {
                Toast.makeText(context, "请确认执行人、巡检时段和班次", Toast.LENGTH_SHORT).show()
                return
            }
            accept(operator, InspectionSchedule(day, slot.selectedItem.toString(),
                shift.selectedItem.toString(), engineer.text.toString().trim().takeIf { it.isNotEmpty() && engineer.visibility == View.VISIBLE }))
        }
    }

    fun addTo(content: LinearLayout) {
        val templates = catalog.listTemplates()
        val template = spinner(templates.map { it.name })
        val asset = spinner(emptyList())
        val fields = AssignmentFields()
        template.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val tid = templates[position].id
                asset.choices(catalog.listAssets(tid).map { "${it.name} · ${it.code} · ${it.location}" })
                fields.configure(catalog.listTimeSlots(tid), catalog.supportsEngineer(tid))
            }
        }
        content.addView(TextView(context).apply { text = if (catalog.isDemo) "四号楼 · 演示台账" else "四号楼 · 现场台账" })
        content.addView(template)
        content.addView(asset)
        fields.addTo(content)
        val button = Button(context).apply { text = "预览四号楼任务" }
        content.addView(button)
        button.setOnClickListener {
            val tid = templates.getOrNull(template.selectedItemPosition)?.id ?: return@setOnClickListener
            val target = catalog.listAssets(tid).getOrNull(asset.selectedItemPosition) ?: return@setOnClickListener
            fields.submit { operator, schedule ->
                val taskId = "task-building4-${UUID.randomUUID()}"
                val task = catalog.loadTask(tid, target.id, taskId, operator, schedule)
                preview(ImportedTaskDispatch(taskId, task))
            }
        }
    }

    fun recheck(record: PhoneTaskStore.ReportView) {
        val template = record.report.template
        val fields = AssignmentFields(recheck = true)
        fields.configure(template.timeSlots, template.source?.page == 1)
        val form = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 16, 28, 16)
            fields.addTo(this)
        }
        val dialog = AlertDialog.Builder(context).setTitle("确认复检人员与排班")
            .setMessage("保留原记录，新单仅存手机，不会替代原单归档。")
            .setView(ScrollView(context).apply { addView(form) })
            .setNegativeButton("取消", null).setPositiveButton("预览复检", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            fields.submit { operator, schedule ->
                dialog.dismiss()
                val task = record.recheck(operator, schedule)
                preview(ImportedTaskDispatch("recheck-${UUID.randomUUID()}", task))
            }
        }
    }
}
