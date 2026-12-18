package com.inspection.demo.phone

import android.content.Context
import androidx.room.Room
import com.google.gson.Gson
import com.inspection.demo.protocol.InspectionAsset
import com.inspection.demo.protocol.InspectionAssignee
import com.inspection.demo.protocol.InspectionStep
import com.inspection.demo.protocol.InspectionSyncEntry
import com.inspection.demo.protocol.InspectionTemplate
import com.inspection.demo.protocol.StepCompletePayload
import com.inspection.demo.protocol.StepRequirements
import com.inspection.demo.protocol.TaskDispatchPayload
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercises real Room/SQLite commits and failures without a device or SDK. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class PhoneTaskPersistenceTest {
    private lateinit var context: Context
    private lateinit var database: InspectionDatabase
    private lateinit var taskStore: PhoneTaskStore
    private lateinit var syncStore: PhoneSyncStore
    private val databaseName = "completion-test.db"
    private val taskId = "task-atomic-report"
    private val finalCompletion = StepCompletePayload("submit", 3, confirmed = true)
    private val task = TaskDispatchPayload(
        template = InspectionTemplate("template", "事务巡检", 1),
        asset = InspectionAsset("asset", "ASSET-1", "测试设备", "测试区域"),
        assignee = InspectionAssignee("worker", "测试人员"),
        steps = listOf(
            InspectionStep("asset", "asset_check", "确认设备", "确认设备", StepRequirements()),
            InspectionStep("check", "photo_check", "检查外观", "检查外观", StepRequirements(resultRequired = true)),
            InspectionStep("submit", "review_submit", "提交记录", "核对记录", StepRequirements()),
        ),
    )

    @Before
    fun setUp() = runBlocking {
        installSqliteForLinuxArm()
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(databaseName)
        context.getSharedPreferences("phone_inspection_task", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("phone_inspection_sync", Context.MODE_PRIVATE).edit().clear().commit()
        openStores()
        assertTrue(taskStore.saveDispatch(taskId, task).accepted)
        assertTrue(taskStore.markStepComplete(taskId, StepCompletePayload("asset", 1, assetCode = "ASSET-1", confirmed = true)).accepted)
        assertTrue(taskStore.markStepComplete(taskId, StepCompletePayload("check", 2, result = "normal")).accepted)
        assertTrue(syncStore.load().isEmpty())
    }

    private fun openStores() {
        database = Room.databaseBuilder(context, InspectionDatabase::class.java, databaseName).build()
        taskStore = PhoneTaskStore(context, database)
        syncStore = PhoneSyncStore(context, database)
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase(databaseName)
    }

    @Test
    fun completingTaskPersistsReportBeforeAckAndSurvivesReopen() = runBlocking {
        // No Activity, send callback or explicit enqueue runs in this test.
        assertTrue(taskStore.markStepComplete(taskId, finalCompletion).accepted)
        database.close()
        openStores()
        assertEquals(setOf("asset", "check", "submit"), taskStore.load()!!.completedStepIds)
        assertEquals("completed", taskStore.loadHistory().single().status)
        val entry = syncStore.load().single()
        assertEquals(taskId, entry.taskId)
        assertEquals(InspectionSyncEntry.STATE_PENDING, entry.state)
        assertTrue(entry.reportJson.contains("\"status\":\"completed\""))
        assertTrue(entry.reportJson.contains("\"completedStepCount\":3"))
    }

    @Test
    fun reportInsertFailureRollsBackFinalSnapshotAndHistory() = runBlocking {
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_report BEFORE INSERT ON inspection_sync_queue BEGIN SELECT RAISE(ABORT, 'disk write rejected'); END",
        )
        assertFalse(taskStore.markStepComplete(taskId, finalCompletion).accepted)
        assertEquals(setOf("asset", "check"), taskStore.load()!!.completedStepIds)
        assertEquals("in_progress", taskStore.loadHistory().single().status)
        assertTrue(syncStore.load().isEmpty())
        database.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_report")
        assertTrue(taskStore.markStepComplete(taskId, finalCompletion).accepted)
        assertEquals(1, syncStore.load().size)
    }

    @Test
    fun repeatedFinalCompletionPreservesSuccessfulUploadAndOriginalHistory() = runBlocking {
        assertTrue(taskStore.markStepComplete(taskId, finalCompletion).accepted)
        assertTrue(syncStore.markSending(taskId, 1_000L))
        assertTrue(syncStore.markSucceeded(taskId))
        val savedEntry = syncStore.load().single()
        val savedHistory = taskStore.loadHistory().single()
        assertTrue(taskStore.markStepComplete(taskId, finalCompletion).accepted)
        assertEquals(savedEntry, syncStore.load().single())
        assertEquals(InspectionSyncEntry.STATE_SUCCEEDED, savedEntry.state)
        assertEquals(savedHistory, taskStore.loadHistory().single())
    }

    @Test
    fun retryRepairsLegacyCompletedTaskWithMissingReport() = runBlocking {
        assertTrue(taskStore.markStepComplete(taskId, finalCompletion).accepted)
        val history = taskStore.loadHistory().single()
        database.openHelper.writableDatabase.execSQL("DELETE FROM inspection_sync_queue")
        database.close()
        openStores()
        assertTrue(taskStore.markStepComplete(taskId, finalCompletion).accepted)
        assertEquals(1, syncStore.load().size)
        assertEquals(history, taskStore.loadHistory().single())
    }

    @Test
    fun legacyQueueMergesWithAtomicReportsAndKeepsSuccessfulState() = runBlocking {
        assertTrue(taskStore.markStepComplete(taskId, finalCompletion).accepted)
        assertTrue(syncStore.markSending(taskId))
        assertTrue(syncStore.markSucceeded(taskId))
        val succeeded = syncStore.load().single()
        val oldReport = succeeded.copy(
            reportId = "legacy-task",
            taskId = "legacy-task",
            state = InspectionSyncEntry.STATE_PENDING,
        )
        val legacyPreferences = context.getSharedPreferences("phone_inspection_sync", Context.MODE_PRIVATE)
        legacyPreferences.edit().putString("entries", Gson().toJson(listOf(
            oldReport,
            succeeded.copy(state = InspectionSyncEntry.STATE_PENDING),
        ))).commit()
        val merged = syncStore.load().associateBy { it.reportId }
        assertEquals(setOf(taskId, "legacy-task"), merged.keys)
        assertEquals(succeeded, merged[taskId])
        assertEquals(oldReport, merged["legacy-task"])
        assertFalse(legacyPreferences.contains("entries"))
        database.close()
        openStores()
        assertEquals(merged, syncStore.load().associateBy { it.reportId })
    }

    @Test
    fun archivedFinalAckReplayUsesOriginalTaskWithoutChangingNewAssignment() = runBlocking {
        assertTrue(taskStore.markStepComplete(taskId, finalCompletion).accepted)
        assertTrue(syncStore.markSending(taskId))
        assertTrue(syncStore.markSucceeded(taskId))
        val report = syncStore.load().single()
        val history = taskStore.loadHistory().single()
        assertTrue(taskStore.saveDispatch("next-task", task).accepted)
        val newAssignment = taskStore.load()!!
        database.close()
        openStores()

        assertTrue(taskStore.markStepComplete(taskId, finalCompletion).accepted)
        // Inspect the incoming task rather than the new active slot when
        // sending task.complete after replaying the previous task's final ACK.
        val completedTask = taskStore.load(taskId)!!
        assertTrue(completedTask.payload.steps.all { it.id in completedTask.completedStepIds })
        assertEquals(newAssignment, taskStore.load())
        assertEquals(history, taskStore.loadHistory().single { it.taskId == taskId })
        assertEquals(report, syncStore.load().single())
        assertFalse(taskStore.markStepComplete(taskId, finalCompletion.copy(confirmed = false)).accepted)
        assertEquals(newAssignment, taskStore.load())
    }
}
