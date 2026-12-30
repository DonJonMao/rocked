package com.inspection.demo.glass

import android.content.Context
import com.inspection.demo.protocol.PhotoIntegrity
import com.inspection.demo.protocol.TaskDispatchPayload
import com.inspection.demo.protocol.TaskGuard

/** The authenticated phone is the server terminal in SDK mode. This opaque
 * identifier separates local records only. It is never a server credential. */
internal object EmployeeCompanion {
    fun accepts(id: String?) = id?.matches(Regex("relay-[a-f0-9]{32}")) == true

    fun scope(source: String, id: String, task: TaskDispatchPayload): String {
        require(accepts(source) && TaskGuard.identifier.matches(id) && TaskGuard.identifier.matches(task.assignee.id))
        return PhotoIntegrity.sha256("companion-v1\n$source\n${task.assignee.id}\n$id".toByteArray())
    }

    /** Only the exact redispatched snapshot can unlock a saved task after restart. */
    fun receive(context: Context, source: String, id: String, task: TaskDispatchPayload): Pair<GlassTaskStore, Job> {
        val scope = scope(source, id, task)
        val store = GlassTaskStore(context, scope)
        require(task.demo != true && task.recheckOf == null && task.steps.all { task.minPhotosFor(it) <= 30 })
        val jobs = store.load()
        val saved = if (jobs.isEmpty()) store.save(null, Job(id, task, local = false, employeeScope = scope))
            else jobs.single().also { require(it.id == id && !it.local && it.task == task && it.stopped == null) }
        return store to saved
    }
}
