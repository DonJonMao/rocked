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
import java.io.File
import java.net.InetAddress
import javax.net.ssl.HttpsURLConnection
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

    @Test fun clearingASessionDuringUploadPreventsTheNextRequest() = runBlocking {
        uploadServer({ route ->
            if (route == "POST reports") SyncSession.update("")
            200 to ""
        }) { url, requests ->
            assertTrue(store.saveServerDispatch("session", task, url).accepted)
            complete("session")
            val worker = TestListenableWorkerBuilder.from(app, InspectionSyncWorker::class.java).build()
            worker.upload(url, "synthetic", db)
            assertEquals(listOf("POST reports"), requests.toList())
            assertEquals(InspectionSyncEntry.STATE_FAILED, PhoneSyncStore(app, db, url).load().single().state)
        }
    }

    @Test fun uploadConflictRequiresAValidReturnReceiptFromOriginalServer() = runBlocking {
        uploadServer({ route ->
            when (route) {
                "POST reports" -> 409 to ""
                "GET tasks/race/status" -> 200 to """{"id":"race","status":"returned","returned_by":"admin","returned_at":"2026-12-23T10:15:30.123456+00:00","return_reason":"改派"}"""
                "GET tasks/conflict/status" -> 200 to """{"id":"conflict","status":"received"}"""
                else -> 503 to ""
            }
        }) { url, requests ->
            for (id in listOf("race", "conflict")) {
                assertTrue(store.saveServerDispatch(id, task, url).accepted)
                complete(id)
            }
            val worker = TestListenableWorkerBuilder.from(app, InspectionSyncWorker::class.java).build()
            assertEquals(ListenableWorker.Result.success(), worker.upload(url, "synthetic", db))
            assertEquals(2, requests.count { it == "POST reports" })
            val states = PhoneSyncStore(app, db, url).load().associate { it.taskId to it.state }
            assertEquals(InspectionSyncEntry.STATE_RETURNED, states["race"])
            assertEquals(InspectionSyncEntry.STATE_REJECTED, states["conflict"])
            assertEquals("改派", store.returnedReason("race"))
            assertEquals("conflict", store.load()?.taskId)
        }
    }

    private suspend fun uploadServer(
        reply: (String) -> Pair<Int, String>,
        test: suspend (String, List<String>) -> Unit,
    ) {
        val fixture = InspectionHttpsLoopbackTest()
        val previous = HttpsURLConnection.getDefaultSSLSocketFactory()
        val directory = java.nio.file.Files.createTempDirectory("inspection-session-").toFile()
        val ssl = try { fixture.context(directory) } finally { directory.deleteRecursively() }
        val server = ssl.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val listener = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use {
                    val route = fixture.readRequest(it).first
                    requests.add(route)
                    val (status, body) = reply(route)
                    it.getOutputStream().write(
                        "HTTP/1.1 $status Test\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body".toByteArray()
                    )
                }
            }
        }
        try {
            HttpsURLConnection.setDefaultSSLSocketFactory(ssl.socketFactory)
            val url = "https://127.0.0.1:${server.localPort}/api/inspection/reports"
            SyncSession.update("synthetic")
            test(url, requests)
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(previous)
            server.close()
            listener.join(2000)
        }
    }

    private val endpoint = "https://archive.example.invalid/api/inspection/reports"
    private val other = "https://archive.example.invalid/other/reports"

    private fun withMinimum(count: Int) = task.copy(steps = task.steps.map {
        if (it.id == "second") it.copy(requirements = it.requirements.copy(minPhotos = count)) else it
    })

    private suspend fun submitPhotos(id: String): StepCompletePayload {
        assertTrue(store.markStepComplete(id, StepCompletePayload("first", 1, assetCode = "A-1", confirmed = true)).accepted)
        val image = File("../../protocol/photo-0001.png")
        val ids = (1..31).map { "photo-$it" }
        ids.forEach { key ->
            val file = File(app.cacheDir, "$key.png")
            image.copyTo(file)
            val meta = EvidenceArchive.describe(file, key, "second")
            assertTrue(store.receivePhoto(id, meta, file).accepted)
        }
        return StepCompletePayload("second", 2, result = "normal", confirmed = true, photoIds = ids)
    }

    private fun receipt(id: String, reason: String = "误领") =
        ServerReturn(id, reason, "admin", "2026-12-23T10:15:30Z")

    @Test fun pendingReturnBlocksLateChangesAndOnlyIssuerCanConfirm() = runBlocking {
        val id = "misassigned"
        assertTrue(store.saveServerDispatch(id, task, endpoint).accepted)
        assertFalse(store.requestReturn(id, "误领", other).accepted)
        assertFalse(store.requestReturn(id, "   ", endpoint).accepted)
        assertTrue(store.requestReturn(id, "误领", endpoint).accepted)
        val restarted = PhoneTaskStore(app, db)
        assertEquals("误领", restarted.returnCandidate()?.pendingReason)
        assertFalse(restarted.saveServerDispatch(id, task, endpoint).accepted)
        assertFalse(restarted.markDelivery(id, "accepted").accepted)
        assertFalse(restarted.markStepComplete(id, StepCompletePayload("first", 1, confirmed = true, assetCode = "A-1")).accepted)
        assertFalse(restarted.saveDispatch("next", task).accepted)
        assertFalse(restarted.confirmServerReturn(receipt(id), other).accepted)
        assertFalse(restarted.confirmServerReturn(receipt("other"), endpoint).accepted)
        assertTrue(restarted.requestReturn(id, "误领", endpoint).accepted)
        assertTrue(restarted.confirmServerReturn(receipt(id), endpoint).accepted)
        assertEquals("误领", restarted.returnedReason(id))
        assertEquals("returned", restarted.loadHistory().single().status)
        assertTrue(restarted.saveDispatch("next", task).accepted)
        assertFalse(restarted.confirmServerReturn(receipt(id), endpoint).accepted)
        assertFalse(restarted.saveServerDispatch(id, task, endpoint).accepted)
        assertEquals("next", restarted.load()?.taskId)
        assertTrue(PhoneSyncStore(app, db).load().isEmpty())
    }

    @Test fun serverAttributionWinsOverPendingRequestButPreservesBoth() = runBlocking {
        val id = "assignment"
        assertTrue(store.saveServerDispatch(id, task, endpoint).accepted)
        assertTrue(store.requestReturn(id, "手机误领", endpoint).accepted)
        val returned = receipt(id, "调度改派")
        assertTrue(store.confirmServerReturn(returned, endpoint).accepted)
        val reopened = PhoneTaskStore(app, db)
        assertEquals("调度改派", reopened.returnedReason(id))
        assertEquals("手机误领", reopened.reportView(id)?.requestedReason)
        assertEquals(returned, reopened.reportView(id)?.serverReturn)
    }

    @Test fun remoteReturnAndQueueTransitionAreAtomicWithoutReleasingANewerTask() = runBlocking {
        val id = "done"
        assertTrue(store.saveServerDispatch(id, task, endpoint).accepted)
        complete(id)
        val sync = PhoneSyncStore(app, db, endpoint)
        val frozen = sync.load().single()
        assertTrue(sync.markSending(id, 12))
        assertTrue(store.saveDispatch("next", task).accepted)
        val returned = receipt(id, "调度改派")
        assertFalse(store.confirmServerReturn(returned, other, 12).accepted)
        assertFalse(store.confirmServerReturn(returned, endpoint, 11).accepted)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER full BEFORE INSERT ON inspection_task_history BEGIN SELECT RAISE(ABORT,'full'); END")
        }
        assertFalse(store.confirmServerReturn(returned, endpoint, 12).accepted)
        assertEquals(InspectionSyncEntry.STATE_SENDING, sync.load().single().state)
        assertNull(store.returnedReason(id))
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER full")
        }
        assertTrue(store.confirmServerReturn(returned, endpoint, 12).accepted)
        val reopened = PhoneTaskStore(app, db)
        assertEquals("next", reopened.load()?.taskId)
        assertNull(reopened.load(id))
        assertFalse(reopened.reportView(id)!!.canExport)
        assertEquals(returned, reopened.reportView(id)!!.serverReturn)
        assertFalse(reopened.markStepComplete(id, StepCompletePayload("third", 3, confirmed = true)).terminal)
        assertFalse(sync.markSucceeded(id, 12))
        assertTrue(sync.retryUnfinished(includeRejected = true))
        val entry = sync.load().single()
        assertEquals(frozen.reportJson, entry.reportJson)
        assertEquals(InspectionSyncEntry.STATE_RETURNED, entry.state)
        assertTrue(sync.due().isEmpty())
    }

    @Test fun adminReturnReleasesIncompleteButNeverAlreadyUploadedTask() = runBlocking {
        assertTrue(store.saveServerDispatch("server", task, endpoint).accepted)
        assertTrue(store.confirmServerReturn(receipt("server", "设备停用"), endpoint).accepted)
        assertEquals("设备停用", store.returnedReason("server"))
        assertTrue(store.saveServerDispatch("done", task, endpoint).accepted)
        complete("done")
        assertFalse(store.requestReturn("done", "误领", endpoint).accepted)
        val sync = PhoneSyncStore(app, db, endpoint)
        assertTrue(sync.markSending("done", 1))
        assertTrue(sync.markSucceeded("done", 1))
        assertFalse(store.confirmServerReturn(receipt("done"), endpoint).accepted)
        assertEquals("completed", store.report("done")?.status)
        assertEquals("done", PhoneSyncStore(app, db).load().single().taskId)
    }

    @Test fun offlineReturnPreservesProgressAndNeverUploads() = runBlocking {
        assertTrue(store.saveDispatch("local", task).accepted)
        val confirmed = StepCompletePayload("first", 1, confirmed = true, assetCode = "A-1")
        assertTrue(store.markStepComplete("local", confirmed).accepted)
        assertFalse(store.confirmServerReturn(receipt("local"), endpoint).accepted)
        assertTrue(store.requestReturn("local", "设备错误").accepted)
        assertEquals("设备错误", store.returnedReason("local"))
        assertEquals(1, store.report("local")?.completedStepCount)
        assertFalse(store.markStepComplete("local", confirmed).accepted)
        assertFalse(store.saveDispatch("local", task).accepted)
        assertTrue(store.saveDispatch("next", task).accepted)
        assertTrue(PhoneSyncStore(app, db).load().isEmpty())
    }

    @Test fun serverLimitCountsOnlySelectedEvidenceAndLeavesRejectedStepEditable() = runBlocking {
        val id = "limit"
        assertTrue(store.saveServerDispatch(id, withMinimum(30), endpoint).accepted)
        val submitted = submitPhotos(id)
        val prior = store.load()
        val refused = store.markStepComplete(id, submitted)
        assertFalse("v1 would reject this immutable report at upload", refused.accepted)
        assertTrue(refused.reason.orEmpty().contains("30"))
        store = PhoneTaskStore(app, db)
        assertEquals(prior, store.load())
        assertTrue(PhoneSyncStore(app, db).load().isEmpty())
        // Keep the replacement and explicitly omit the old image. Neither is discarded by Room.
        val corrected = submitted.copy(photoIds = submitted.photoIds.drop(1))
        assertTrue(store.markStepComplete(id, corrected).accepted)
        assertTrue(store.markStepComplete(id, StepCompletePayload("third", 3, confirmed = true)).terminal)
        assertTrue(store.markStepComplete(id, corrected).accepted)
        assertEquals(31, store.load()!!.photoIds.size)
        assertEquals(corrected.photoIds, store.report(id)!!.steps[1].photos.map { it.photoId })
        assertEquals(id, PhoneSyncStore(app, db, endpoint).due().single().taskId)
    }

    @Test fun serverRejectsImpossibleMinimumBeforeReservingTheActiveSlot() = runBlocking {
        val refused = store.saveServerDispatch("invalid", withMinimum(31), endpoint)
        assertFalse("Cannot satisfy both minPhotos and the v1 upload limit", refused.accepted)
        assertTrue(refused.reason.orEmpty().contains("30"))
        assertNull(store.load())
        assertTrue(store.loadHistory().isEmpty())
        assertTrue(store.saveServerDispatch("valid", withMinimum(30), endpoint).accepted)
    }

    @Test fun offlineFileStillCommitsAndReplaysThirtyOneRequiredPhotos() = runBlocking {
        val id = "file"
        val raw = ProtocolCodec.encode(ProtocolEnvelope("task.dispatch", taskId = id, sentAt = "2026-12-18T10:00:00Z",
            commandId = ProtocolCommandIds.dispatch(id), payload = ProtocolCodec.json(withMinimum(31))))
        val item = TaskDispatchFileParser.parse(raw).getOrThrow()
        assertTrue(store.saveDispatch(item.taskId, item.payload).accepted)
        val submitted = submitPhotos(id)
        assertFalse(store.markStepComplete(id, submitted.copy(photoIds = submitted.photoIds.take(30))).accepted)
        assertTrue(store.markStepComplete(id, submitted).accepted)
        assertTrue(store.markStepComplete(id, StepCompletePayload("third", 3, confirmed = true)).terminal)
        store = PhoneTaskStore(app, db)
        assertTrue(store.markStepComplete(id, submitted).accepted)
        assertEquals(31, store.report(id)!!.steps[1].photos.size)
        assertTrue(PhoneSyncStore(app, db, endpoint).load().isEmpty())
    }

    @Test fun olderServerSnapshotRemainsReadableAndExistingSubmissionCanBeReplayed() = runBlocking {
        val id = "legacy-limit"
        assertTrue(store.saveServerDispatch(id, task, endpoint).accepted)
        val submitted = submitPhotos(id)
        // Reconstruct an active assignment from an older client that accepted an impossible minimum.
        suspend fun restore(snapshot: TaskDispatchPayload) {
            val active = db.taskSnapshotDao().loadActive()!!
            val history = db.taskHistoryDao().find(id)!!
            val state = com.google.gson.JsonParser.parseString(active.stateJson).asJsonObject
            state.getAsJsonObject("envelope").add("payload", ProtocolCodec.json(snapshot))
            val raw = state.toString()
            db.taskSnapshotDao().saveActive(active.copy(stateJson = raw))
            db.taskHistoryDao().upsert(history.copy(stateJson = raw))
            store = PhoneTaskStore(app, db)
        }
        restore(withMinimum(31))
        assertTrue(store.saveServerDispatch(id, withMinimum(31), endpoint).existing)
        assertFalse(store.markStepComplete(id, submitted.copy(photoIds = submitted.photoIds.take(30))).accepted)
        assertTrue(store.markStepComplete(id, submitted).accepted)
        assertEquals(submitted, store.load()!!.completions["second"])
        // An older, already committed 31-photo step must also replay under a regular minimum.
        restore(task)
        assertTrue(store.markStepComplete(id, submitted).accepted)
        assertFalse(store.markStepComplete(id, submitted.copy(photoIds = submitted.photoIds.take(30))).accepted)
    }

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
