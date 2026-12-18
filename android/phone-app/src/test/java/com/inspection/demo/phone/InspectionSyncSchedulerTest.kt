package com.inspection.demo.phone

import android.content.Context
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Tests the real unique-work graph; uploads and Android devices are not used. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class InspectionSyncSchedulerTest {
    private lateinit var context: Context
    private lateinit var workManager: WorkManager
    private val started = LinkedBlockingQueue<ControlledWorker>()

    @Before
    fun setUp() {
        installSqliteForLinuxArm()
        context = RuntimeEnvironment.getApplication()
        val configuration = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .setTaskExecutor(SynchronousExecutor())
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ): ListenableWorker? = if (workerClassName == InspectionSyncWorker::class.java.name) {
                    ControlledWorker(appContext, workerParameters) { started.add(it) }
                } else null
            })
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, configuration)
        workManager = WorkManager.getInstance(context)
    }

    @After
    fun tearDown() {
        workManager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    @Test
    fun reportEnqueuedWhileCurrentWorkerFinishesGetsASerialSuccessor() {
        InspectionSyncScheduler.enqueueConfigured(context)
        val firstId = infos().single().id
        val first = start(firstId)
        assertEquals(WorkInfo.State.RUNNING, state(firstId))

        // The worker has made its last queue read but has not returned success.
        // KEEP would discard this new wake-up, stranding the newly saved report.
        InspectionSyncScheduler.enqueueConfigured(context)
        val successor = infos().single { it.id != firstId }
        assertEquals(WorkInfo.State.BLOCKED, successor.state)
        assertEquals(0, started.size)

        first.finish(ListenableWorker.Result.success())
        val next = start(successor.id)
        assertEquals(WorkInfo.State.SUCCEEDED, state(firstId))
        assertEquals(WorkInfo.State.RUNNING, state(successor.id))
        next.finish(ListenableWorker.Result.success())
        assertEquals(WorkInfo.State.SUCCEEDED, state(successor.id))
    }

    @Test
    fun cancelledSyncChainDoesNotCancelTheNextReportWakeup() {
        InspectionSyncScheduler.enqueueConfigured(context)
        val cancelledId = infos().single().id
        start(cancelledId)
        workManager.cancelUniqueWork(WORK_NAME).result.get(5, TimeUnit.SECONDS)
        assertEquals(WorkInfo.State.CANCELLED, state(cancelledId))

        InspectionSyncScheduler.enqueueConfigured(context)
        val replacement = infos().single { !it.state.isFinished }
        assertNotEquals(cancelledId, replacement.id)
        val worker = start(replacement.id)
        worker.finish(ListenableWorker.Result.success())
        assertEquals(WorkInfo.State.SUCCEEDED, state(replacement.id))
    }

    @Test
    fun periodicSweepDoesNotAppendWhileAnUploadIsAlreadyRunning() {
        InspectionSyncScheduler.enqueueConfigured(context)
        val id = infos().single().id
        val first = start(id)
        InspectionSyncScheduler.enqueueConfigured(context, recovery = true)
        assertEquals(listOf(id), infos().map { it.id })
        assertEquals(WorkInfo.State.RUNNING, state(id))
        assertEquals(1, workManager.getWorkInfosForUniqueWork("$WORK_NAME-recovery").get(5, TimeUnit.SECONDS).size)
        first.finish(ListenableWorker.Result.success())
        assertEquals(WorkInfo.State.SUCCEEDED, state(id))
    }

    private fun infos(): List<WorkInfo> =
        workManager.getWorkInfosForUniqueWork(WORK_NAME).get(5, TimeUnit.SECONDS)

    private fun state(id: UUID): WorkInfo.State =
        workManager.getWorkInfoById(id).get(5, TimeUnit.SECONDS)!!.state

    private fun start(id: UUID): ControlledWorker {
        WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(id)
        val worker = started.poll(5, TimeUnit.SECONDS)
        assertNotNull("Expected scheduled report worker to run", worker)
        return worker!!
    }

    private class ControlledWorker(
        context: Context,
        parameters: WorkerParameters,
        private val onStart: (ControlledWorker) -> Unit,
    ) : ListenableWorker(context, parameters) {
        private val result = SettableFuture.create<Result>()

        override fun startWork(): ListenableFuture<Result> {
            onStart(this)
            return result
        }

        fun finish(value: Result) { result.set(value) }
    }

    private companion object {
        const val WORK_NAME = "inspection-report-sync"
    }
}
