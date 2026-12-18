package com.inspection.demo.phone

import android.content.Context
import androidx.room.Room
import com.inspection.demo.protocol.InspectionAsset
import com.inspection.demo.protocol.InspectionAssignee
import com.inspection.demo.protocol.InspectionStep
import com.inspection.demo.protocol.InspectionTemplate
import com.inspection.demo.protocol.ProtocolCodec
import com.inspection.demo.protocol.ProtocolCommandIds
import com.inspection.demo.protocol.ProtocolEnvelope
import com.inspection.demo.protocol.StepCompletePayload
import com.inspection.demo.protocol.StepRequirements
import com.inspection.demo.protocol.TaskAckPayload
import com.inspection.demo.protocol.TaskDispatchPayload
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real disk-backed Room recovery when the phone has already assigned its next task. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class ArchivedTaskRecoveryTest {
    private lateinit var context: Context
    private lateinit var database: InspectionDatabase
    private lateinit var taskStore: PhoneTaskStore
    private lateinit var syncStore: PhoneSyncStore
    private val databaseName = "archived-task-recovery.db"
    private val completion = StepCompletePayload("submit", 3, confirmed = true)
    private val task = TaskDispatchPayload(
        InspectionTemplate("template", "巡检", 1),
        InspectionAsset("asset", "ASSET-1", "设备", "区域"),
        InspectionAssignee("worker", "人员"),
        listOf(
            InspectionStep("asset", "asset_check", "确认设备", "核对设备", StepRequirements()),
            InspectionStep("check", "photo_check", "检查外观", "记录外观", StepRequirements(resultRequired = true)),
            InspectionStep("submit", "review_submit", "提交记录", "核对记录", StepRequirements()),
        ),
    )

    private fun openStores() {
        database = Room.databaseBuilder(context, InspectionDatabase::class.java, databaseName).build()
        taskStore = PhoneTaskStore(context, database)
        syncStore = PhoneSyncStore(context, database)
    }

    @Before
    fun setUp() = runBlocking {
        installSqliteForLinuxArm()
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(databaseName)
        context.getSharedPreferences("phone_inspection_task", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("phone_inspection_sync", Context.MODE_PRIVATE).edit().clear().commit()
        openStores()
        assertTrue(taskStore.saveDispatch("old-task", task).accepted)
        assertTrue(taskStore.markStepComplete("old-task", StepCompletePayload("asset", 1, assetCode = "ASSET-1", confirmed = true)).accepted)
        assertTrue(taskStore.markStepComplete("old-task", StepCompletePayload("check", 2, result = "normal")).accepted)
        assertTrue(taskStore.markStepComplete("old-task", completion).accepted)
        // The previous final step ACK was lost; the phone already assigned a
        // new task, which the glasses cannot accept until that ACK is recovered.
        assertTrue(taskStore.saveDispatch("new-task", task).accepted)
        database.close()
        openStores()
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase(databaseName)
    }

    @Test
    fun lostFinalAckCanBeReplayedFromHistoryWithoutChangingNewTaskOrReport() = runBlocking {
        val activeBefore = taskStore.load()
        val historyBefore = taskStore.loadHistory()
        assertTrue(syncStore.markSending("old-task", 100L))
        assertTrue(syncStore.markSucceeded("old-task"))
        val reportBefore = syncStore.load()

        assertTrue(taskStore.markStepComplete("old-task", completion).accepted)
        val old = taskStore.load("old-task")!!
        assertEquals(setOf("asset", "check", "submit"), old.completedStepIds)
        assertEquals(completion, old.completions["submit"])
        assertEquals(activeBefore, taskStore.load())
        assertEquals(historyBefore, taskStore.loadHistory())
        assertEquals(reportBefore, syncStore.load())
    }

    @Test
    fun archivedTaskHandshakeReturnsItsTerminalStateWithoutCompletingNewTask() = runBlocking {
        val ack = ProtocolEnvelope(
            type = "task.ack",
            taskId = "old-task",
            commandId = ProtocolCommandIds.taskAck("old-task", true),
            sentAt = "2026-11-12T10:00:00+08:00",
            payload = ProtocolCodec.json(TaskAckPayload(true)),
        )
        val replies = mutableListOf<String>()
        val loaded = taskStore.load("old-task")
        assertTrue(TaskCompletionRecovery.onTaskAcknowledged(
            ack,
            loadSnapshot = { taskId ->
                loaded?.takeIf { it.taskId == taskId }?.let {
                    TaskCompletionRecovery.Snapshot(it.taskId, it.payload.steps.map { step -> step.id }, it.completedStepIds)
                }
            },
            sendTaskComplete = replies::add,
        ))
        assertEquals(listOf("old-task"), replies)
        assertEquals("old-task", TaskCompletionRecovery.terminalFor(ack, taskStore))
        assertNull(TaskCompletionRecovery.terminalFor(ack.copy(commandId = "bad"), taskStore))
        assertEquals("new-task", taskStore.load()!!.taskId)
        assertTrue(taskStore.load()!!.completedStepIds.isEmpty())
    }

    @Test
    fun unknownOrModifiedHistoricalCompletionIsRejectedWithoutMutatingEitherTask() = runBlocking {
        val activeBefore = taskStore.load()
        val oldBefore = taskStore.load("old-task")
        assertNull(taskStore.load("missing-task"))
        assertFalse(taskStore.markStepComplete("missing-task", completion).accepted)
        assertFalse(taskStore.markStepComplete("old-task", completion.copy(note = "changed after completion")).accepted)
        assertFalse(taskStore.markStepComplete("old-task", completion.copy(revision = 2)).accepted)
        assertFalse(taskStore.markStepComplete("old-task", completion.copy(expectedStepId = "missing-step")).accepted)
        assertEquals(oldBefore, taskStore.load("old-task"))
        assertEquals(activeBefore, taskStore.load())
    }
}
