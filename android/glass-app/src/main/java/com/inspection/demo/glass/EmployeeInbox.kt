package com.inspection.demo.glass

import android.content.Context
import com.inspection.demo.protocol.Building4Catalog
import com.inspection.demo.protocol.EmployeeService
import com.inspection.demo.protocol.EmployeeSession
import com.inspection.demo.protocol.ServiceProblem
import java.io.IOException

/** Each shift sees one private service/terminal/worker directory. A completed record
 * without a terminal server receipt is itself the durable outbox. No draft or
 * unassigned local inspection can be picked up by this uploader. */
internal class EmployeeInbox(
    context: Context,
    private val session: EmployeeSession,
    private val api: EmployeeService,
    private val catalog: Building4Catalog,
) {
    val store = GlassTaskStore(context, session.scope)
    private val receipts = context.getSharedPreferences("receipt-" + session.scope, Context.MODE_PRIVATE)

    fun state(id: String): String = receipts.getString(id, null) ?: "new"
    fun note(id: String): String = receipts.getString("note:$id", null).orEmpty()
    fun label(id: String) = when (state(id)) {
        "new" -> "待确认领取"
        "received" -> "已领取"
        "pending" -> "待审批退单"
        "returned" -> "已退回 · 未归档"
        "complete" -> "服务器已归档"
        else -> "待核对"
    }

    private fun remember(id: String, status: String, note: String? = null) {
        if (status == state(id) && this.note(id) == note.orEmpty()) return
        check(receipts.edit().putString(id, status).putString("note:$id", note).commit())
    }

    fun requestReturn(job: Job, reason: String) {
        check(job.employeeScope == session.scope && job.active)
        val result = api.requestReturn(session, job.id, reason)
        check(result.returnPending)
        remember(job.id, "pending", reason)
    }

    private fun update(saved: Job) {
        val id = saved.id
        check(saved.employeeScope == session.scope && saved.task.assignee.id == session.employeeId)
        if (state(id) == "complete" || saved.stopped != null) return
        if (state(id) == "returned") {
            if (saved.active) store.returnRemote(id, note(id))
            return
        }
        val result = api.status(session, id)
        if (result.status == "returned") {
            val reason = result.reason?.take(200)?.takeIf { it.isNotBlank() } ?: "管理员已退回"
            remember(id, "returned", reason)
            if (saved.active) store.returnRemote(id, reason)
            return
        }
        if (result.returnPending) {
            remember(id, "pending", note(id))
            return
        }
        if (result.status == "queued") api.acknowledge(session, id)
        if (result.status == "completed" && saved.active) error("请与管理员核对该任务")
        remember(id, "received", result.reason)
        if (saved.index > result.completed && result.status != "completed") {
            api.progress(session, id, saved.index, saved.task.steps[saved.index - 1].id)
        }
        val report = saved.report ?: return
        check(store.missingSubmitted(saved).isEmpty()) { "照片缺失，请核对原件" }
        // Replay after an interrupted finalize to verify the exact report and all bytes.
        api.archive(session, report, store::photo)
        remember(id, "complete")
    }

    /** Run on one serial network worker. Local edits use the store's separate lock.
     * Polling never writes a previously read draft back into storage. */
    fun sync(fetch: Boolean) {
        val jobs = store.load()
        var deferred: Exception? = null
        for (job in jobs) {
            if (job.stopped != null || state(job.id) == "complete" || (!job.active && state(job.id) == "returned")) continue
            try {
                update(job)
            } catch (failure: Exception) {
                // Never retry through a lost identity. A damaged historical record
                // must not prevent reconciliation of the current assignment.
                if (failure is ServiceProblem && failure.status in setOf(401, 403) || failure is IOException && failure !is ServiceProblem) throw failure
                if (job.active) throw failure
                deferred = failure
            }
        }
        if (fetch && jobs.none { it.active }) {
            api.next(session)?.let { (id, payload) ->
                if (jobs.none { it.id == id }) {
                    require(payload.assignee.id == session.employeeId)
                    require(catalog.validateImportedTask(payload).isEmpty())
                    val field = payload.copy(demo = false)
                    val snapshot = if (payload.demo == null && catalog.matchesSiteTask(field)) field else payload
                    val next = Job(id, snapshot, local = true, started = false, employeeScope = session.scope)
                    // A lost ACK must leave the exact job on disk, locked until reconfirmed.
                    val persisted = store.save(null, next)
                    update(persisted)
                }
            }
        }
        deferred?.let { throw it }
    }
}
