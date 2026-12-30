package com.inspection.demo.glass

import android.content.Context
import com.inspection.demo.protocol.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class EmployeeInboxTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val dispatch = ProtocolCodec.decode(File("../../protocol/task-dispatch.example.json").readText())
    private val task = ProtocolCodec.payload(dispatch, TaskDispatchPayload::class.java) as TaskDispatchPayload
    private val catalog = Building4Catalog(File("../../seed/building4-catalog.json").reader())
    private val id = "server-" + uuid()
    private val terminal = "g-" + uuid()
    private fun worker(employee: String = task.assignee.id, device: String = terminal, host: String = "site.example") =
        EmployeeSession("https://$host/api/inspection", device, employee, task.assignee.name, uuid(), now())
    private val one = worker()
    private val api = object : EmployeeService {
        var receipt = EmployeeReceipt("queued", false, null, 0)
        var attempts = 0
        var connections = 0
        var failAck = false
        var disconnected = false
        var lostFinalResponse = false
        var archived: InspectionReport? = null
        override fun next(session: EmployeeSession): Assignment? {
            connections++
            return if (receipt.status in setOf("queued", "received")) Assignment(id, task) else null
        }
        override fun status(session: EmployeeSession, task: String): EmployeeReceipt {
            if (disconnected) throw IOException("offline")
            return receipt
        }
        override fun acknowledge(session: EmployeeSession, task: String) {
            assertEquals(task, GlassTaskStore(app, session.scope).load().single().id)
            receipt = receipt.copy(status = "received")
            if (failAck) throw IOException("lost ACK")
        }
        override fun progress(session: EmployeeSession, task: String, n: Int, lastStepId: String): EmployeeReceipt {
            assertEquals(this@EmployeeInboxTest.task.steps[n - 1].id, lastStepId)
            return receipt.copy(completed = n).also { receipt = it }
        }
        override fun requestReturn(session: EmployeeSession, task: String, reason: String) =
            receipt.copy(returnPending = true).also { receipt = it }
        override fun archive(session: EmployeeSession, report: InspectionReport, file: (PhotoUploadPayload) -> File) {
            attempts++
            archived?.let { assertEquals(it, report) }
            archived = report
            receipt = receipt.copy(status = "completed")
            if (lostFinalResponse) throw IOException("lost receipt")
        }
    }
    private fun open(session: EmployeeSession = one) = EmployeeInbox(app, session, api, catalog)

    @Test fun lostAckSurvivesProcessDeathAndAnotherShiftSeesNothing() {
        val first = open()
        api.failAck = true
        assertThrows(IOException::class.java) { first.sync(true) }
        val saved = first.store.load().single()
        assertFalse(saved.started)
        assertFalse(saved.canStop)
        assertEquals("new", open().state(id))
        val same = open(worker())
        same.sync(true)
        assertEquals("received", same.state(id))
        assertEquals(1, api.connections)
        assertEquals(saved, same.store.load().single())
        listOf(worker(employee = "another"), worker(device = "g-other"), worker(host = "other.example")).forEach {
            val other = open(it)
            assertTrue(other.store.load().isEmpty())
            assertEquals("new", other.state(id))
            assertThrows(IllegalArgumentException::class.java) { other.store.save(null, saved) }
            assertThrows(IllegalStateException::class.java) { other.requestReturn(saved, "退回") }
        }
        assertThrows(IllegalArgumentException::class.java) { open(worker("other")).sync(true) }
    }

    private fun finishOffline(box: EmployeeInbox): Job {
        val db = box.store
        var j = db.load().single()
        for (draft in listOf(Draft(assetCode = task.asset.code, confirmed = true),
                Draft(result = "normal", readings = mapOf("condensingPressure" to "890")), Draft(confirmed = true))) {
            j = db.save(j, j.copy(started = true, draft = draft))
            j = db.save(j, j.submit(j.candidate()))
        }
        return j
    }

    @Test fun offlineReportIsReplayedUnchangedUntilArchiveReceipt() {
        val first = open()
        first.sync(true)
        api.disconnected = true
        val done = finishOffline(first)
        assertFalse(done.canInspectEvidence)
        assertThrows(IOException::class.java) { first.sync(false) }
        assertEquals(0, api.attempts)
        api.disconnected = false
        api.lostFinalResponse = true
        assertThrows(IOException::class.java) { open().sync(true) }
        assertEquals(3, api.receipt.completed)
        assertNotEquals("complete", first.state(id))
        api.lostFinalResponse = false
        repeat(3) { open().sync(true) }
        assertEquals("complete", first.state(id))
        assertEquals(2, api.attempts)
        assertEquals(done.report, api.archived)
        assertEquals(done, open().store.load().single())
    }

    @Test fun onlyServerCanReturnAndStaleEditsCannotResurrect() {
        val box = open()
        box.sync(true)
        val job = box.store.load().single()
        box.requestReturn(job, "误领")
        assertEquals("pending", open().state(id))
        api.receipt = api.receipt.copy(returnPending = false, reason = "请核对")
        open().sync(true)
        assertEquals("received", box.state(id))
        assertEquals("请核对", box.note(id))
        api.receipt = api.receipt.copy(status = "returned", reason = "已改派")
        open().sync(true)
        assertEquals("returned", box.state(id))
        val stopped = box.store.load().single()
        assertFalse(stopped.active)
        assertEquals("已改派", stopped.stopped?.reason)
        assertThrows(IllegalArgumentException::class.java) { box.store.save(job, job.copy(started = true)) }
        assertEquals(0, api.attempts)
    }

    @Test fun companionRestoresOnlyTheExactTaskAndNeverPromotesItToLocal() {
        val source = "relay-" + uuid().replace("-", "")
        assertFalse(EmployeeCompanion.accepts(null))
        assertFalse(EmployeeCompanion.accepts(terminal))
        val (db, received) = EmployeeCompanion.receive(app, source, id, task)
        assertFalse(received.local)
        assertFalse(received.canStop)
        val active = db.save(received, received.copy(started = true, draft = Draft(assetCode = task.asset.code)))
        val (_, same) = EmployeeCompanion.receive(app, source, id, task)
        assertEquals(active, same)
        val different = task.copy(assignee = task.assignee.copy(name = "其他人"))
        assertThrows(IllegalArgumentException::class.java) { EmployeeCompanion.receive(app, source, id, different) }
        val (_, other) = EmployeeCompanion.receive(app, source, id, task.copy(assignee = task.assignee.copy(id = "b")))
        assertFalse(other.started)
        assertNotEquals(active.employeeScope, other.employeeScope)
        assertTrue(GlassTaskStore(app, one.scope).load().isEmpty())
        assertThrows(IllegalArgumentException::class.java) { EmployeeCompanion.receive(app, source, id, task.copy(demo = true)) }
    }

    @Test fun offlineCompletionCannotReplaceAReturnedAssignment() {
        val box = open()
        box.sync(true)
        val done = finishOffline(box)
        api.receipt = api.receipt.copy(status = "returned", reason = "管理员已退回")
        repeat(2) { open().sync(true) }
        assertEquals("returned", box.state(id))
        assertEquals(0, api.attempts)
        assertEquals(done, box.store.load().single())
    }
}
