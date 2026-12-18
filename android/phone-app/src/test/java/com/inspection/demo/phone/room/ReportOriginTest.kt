package com.inspection.demo.phone

import android.content.Context
import androidx.room.Room
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.inspection.demo.protocol.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class ReportOriginTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: InspectionDatabase
    private lateinit var store: PhoneTaskStore
    private val task = TaskDispatchPayload(
        InspectionTemplate("simple", "机柜", 1),
        InspectionAsset("a", "A-1", "机柜1", "测试"),
        InspectionAssignee("tech", "测试"),
        listOf(
            InspectionStep("first", "asset_check", "设备", "核对", StepRequirements()),
            InspectionStep("second", "photo_check", "检查", "填写", StepRequirements(resultRequired = true)),
            InspectionStep("third", "review_submit", "提交", "核对", StepRequirements()),
        ),
    )

    @Before fun open() {
        installSqliteForLinuxArm()
        db = Room.inMemoryDatabaseBuilder(app, InspectionDatabase::class.java).build()
        store = PhoneTaskStore(app, db)
    }
    @After fun close() {
        SyncSession.update("")
        db.close()
    }

    private suspend fun complete(id: String) {
        assertTrue(store.markStepComplete(id, StepCompletePayload("first", 1, confirmed = true, assetCode = "A-1")).accepted)
        assertTrue(store.markStepComplete(id, StepCompletePayload("second", 2, result = "normal", confirmed = true)).accepted)
        assertTrue(store.markStepComplete(id, StepCompletePayload("third", 3, confirmed = true)).terminal)
    }

    @Test fun enablingSyncAfterLocalCompletionMustNeverOpenASocketOrRetry() = runBlocking {
        for ((id, demo) in listOf("demo" to true, "v1" to null)) {
            assertTrue(store.saveDispatch(id, task.copy(demo = demo)).accepted)
            complete(id)
        }
        val local = PhoneSyncStore(app, db).load()
        assertEquals(2, local.size)
        val connections = AtomicInteger()
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val listener = thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use { connections.incrementAndGet() }
            }
        }
        try {
            SyncSession.update("synthetic")
            val endpoint = "https://127.0.0.1:${server.localPort}/api/inspection/reports"
            val worker = TestListenableWorkerBuilder.from(app, InspectionSyncWorker::class.java).build()
            val result = worker.upload(endpoint, "synthetic", db)
            assertEquals("local report attempted a connection", 0, connections.get())
            assertEquals(ListenableWorker.Result.success(), result)
            assertEquals(local, PhoneSyncStore(app, db).load())
        } finally {
            server.close()
            listener.join(2000)
        }
    }

    private val endpoint = "https://archive.example.invalid/api/inspection/reports"
    private val other = "https://archive.example.invalid/other/reports"

    @Test fun onlyAnOriginalAuthenticatedReceiptAuthorizesTheExactFrozenReport() = runBlocking {
        assertFalse(store.saveServerDispatch("demo", task.copy(demo = true), endpoint).accepted)
        assertFalse(store.saveServerDispatch("spoof", task.copy(demo = false), endpoint).accepted)
        assertFalse(store.saveServerDispatch("bad", task, endpoint + "?query").accepted)
        val body = ProtocolCodec.json(task).apply { addProperty("issuer", ReportOrigin.issuer(endpoint)) }
        val raw = ProtocolCodec.encode(ProtocolEnvelope("task.dispatch", taskId = "offline", sentAt = "2026-12-18T10:00:00Z",
            commandId = ProtocolCommandIds.dispatch("offline"), payload = body))
        val imported = TaskDispatchFileParser.parse(raw).getOrThrow()
        assertTrue(store.saveDispatch(imported.taskId, imported.payload).accepted)
        complete("offline")
        assertFalse(store.saveServerDispatch("offline", task, endpoint).accepted)
        repeat(10) {
            assertTrue(store.saveDispatch("local-$it", task.copy(demo = true)).accepted)
            complete("local-$it")
        }
        assertTrue(store.saveServerDispatch("assigned", task, endpoint).accepted)
        assertTrue(store.saveDispatch("assigned", task).existing)
        assertTrue(store.load()!!.serverIssued)
        assertFalse(store.saveServerDispatch("assigned", task, other).accepted)
        complete("assigned")
        assertTrue(store.saveServerDispatch("assigned", task, endpoint).readOnly)
        assertTrue(store.reportView("assigned")!!.serverIssued)
        assertFalse(store.reportView("offline")!!.serverIssued)
        assertNull(store.reportView("offline")!!.demoFlag)
        assertEquals(true, store.reportView("local-1")!!.demoFlag)
        val queue = PhoneSyncStore(app, db, endpoint)
        val entry = queue.due().single()
        assertEquals("assigned", entry.taskId)
        assertEquals(12, PhoneSyncStore(app, db).load().size)
        assertFalse(PhoneSyncStore(app, db, other).markSending("assigned"))
        assertFalse(queue.markSending("offline"))
        assertFalse(ReportOrigin.matches(entry, other))
        assertFalse(ReportOrigin.matches(entry.copy(reportJson = entry.reportJson + " "), endpoint))
        assertFalse(ReportOrigin.matches(entry.copy(taskId = "offline", reportId = "offline"), endpoint))
        val stripped = InspectionReportCodec.encodeForUpload(store.report("assigned")!!)
        assertFalse(ReportOrigin.matches(entry.copy(reportJson = stripped), endpoint))
        val untrusted = entry.copy(serverBinding = null)
        assertTrue(InspectionServerClient.uploadBundle(endpoint, "synthetic", untrusted, app.cacheDir)
            is ReportUploadResult.PermanentFailure)
        assertTrue(ReportUploadHttpClient.upload(endpoint, "synthetic", untrusted)
            is ReportUploadResult.PermanentFailure)
        assertTrue(queue.markSending("assigned", 1))
        assertTrue(queue.recoverStaleSending(500_000))
        assertTrue(PhoneSyncStore(app, db, other).retryUnfinished())
        assertEquals(InspectionSyncEntry.STATE_FAILED, queue.load().single().state)
        assertTrue(queue.retryUnfinished())
        assertTrue(queue.markSending("assigned"))
        assertTrue(queue.markSucceeded("assigned"))
        assertFalse(ReportSyncPolicy.requiresRetry(queue.load()))
        assertTrue(PhoneSyncStore(app, db, other).load().isEmpty())
    }

    @Test fun v3MigrationPreservesArchiveAndNeverPromotesOldPendingRows() = runBlocking {
        val name = "upgrade-020.db"
        fun openDb() = Room.databaseBuilder(app, InspectionDatabase::class.java, name)
            .addMigrations(InspectionDatabase.MIGRATION_3_4).build()
        val oldDb = openDb()
        store = PhoneTaskStore(app, oldDb)
        assertTrue(store.saveDispatch("legacy", task).accepted)
        complete("legacy")
        val snapshot = store.load()
        val history = store.loadHistory()
        val entries = PhoneSyncStore(app, oldDb).load()
        oldDb.close()
        // Build an isolated copy of the exact 0.2.0 queue schema with its original rows.
        app.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { sql ->
            sql.execSQL("ALTER TABLE inspection_sync_queue RENAME TO staging")
            sql.execSQL("""CREATE TABLE inspection_sync_queue (
                reportId TEXT NOT NULL PRIMARY KEY, taskId TEXT NOT NULL, reportJson TEXT NOT NULL,
                enqueuedAtEpochMs INTEGER NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL,
                nextAttemptAtEpochMs INTEGER NOT NULL, lastError TEXT, sendingAtEpochMs INTEGER NOT NULL
            )""")
            sql.execSQL("""INSERT INTO inspection_sync_queue SELECT reportId, taskId, reportJson,
                enqueuedAtEpochMs, state, attempts, nextAttemptAtEpochMs, lastError, sendingAtEpochMs FROM staging""")
            sql.execSQL("DROP TABLE staging")
            sql.version = 3
        }
        val migrated = openDb()
        try {
            store = PhoneTaskStore(app, migrated)
            assertEquals(snapshot, store.load())
            assertEquals(history, store.loadHistory())
            assertEquals(entries, PhoneSyncStore(app, migrated).load())
            assertTrue(PhoneSyncStore(app, migrated, endpoint).load().isEmpty())
            assertFalse(store.saveServerDispatch("legacy", task, endpoint).accepted)
            assertTrue(store.saveServerDispatch("new", task, endpoint).accepted)
            complete("new")
        } finally { migrated.close() }
        val restarted = openDb()
        try {
            val entry = PhoneSyncStore(app, restarted, endpoint).due().single()
            assertEquals("new", entry.taskId)
            assertEquals("legacy", PhoneTaskStore(app, restarted).report("legacy")!!.taskId)
            assertEquals(entries.single(), PhoneSyncStore(app, restarted).load().first { it.taskId == "legacy" })
        } finally { restarted.close() }
    }

    @Test fun legacyPreferencesCannotImportServerBindings() = runBlocking {
        val forged = ProtocolCodec.json(InspectionSyncEntry("old", "old", "{}", 1L))
        forged.addProperty("serverBinding", ReportOrigin.binding(ReportOrigin.issuer(endpoint)!!, "old", "{}"))
        assertTrue(app.getSharedPreferences("phone_inspection_sync", Context.MODE_PRIVATE)
            .edit().putString("entries", "[$forged]").commit())
        assertTrue(PhoneSyncStore(app, db, endpoint).due().isEmpty())
        assertNull(PhoneSyncStore(app, db).load().single().serverBinding)
    }
}
