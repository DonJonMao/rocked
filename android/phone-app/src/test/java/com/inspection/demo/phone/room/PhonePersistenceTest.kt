package com.inspection.demo.phone

import android.content.Context
import androidx.room.Room
import com.inspection.demo.protocol.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class PhonePersistenceTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: InspectionDatabase
    private lateinit var store: PhoneTaskStore
    private lateinit var queue: PhoneSyncStore
    private val task = TaskDispatchPayload(
        InspectionTemplate("simple", "机柜", 1),
        InspectionAsset("a", "A-1", "机柜1", "演示"),
        InspectionAssignee("tech", "演示"),
        listOf(
            InspectionStep("first", "asset_check", "设备", "核对", StepRequirements()),
            InspectionStep("second", "photo_check", "检查", "填写", StepRequirements(0, true, true, false)),
            InspectionStep("third", "review_submit", "提交", "核对", StepRequirements()),
        ),
    )
    private val first = StepCompletePayload("first", 1, confirmed = true, assetCode = "A-1")
    private val last = StepCompletePayload("third", 3, confirmed = true, requestId = java.util.UUID.randomUUID().toString())

    @Before fun open() {
        installSqliteForLinuxArm()
        db = Room.inMemoryDatabaseBuilder(app, InspectionDatabase::class.java).build()
        store = PhoneTaskStore(app, db)
        queue = PhoneSyncStore(app, db)
    }
    @After fun close() = db.close()

    private suspend fun complete(id: String) {
        assertTrue(store.saveDispatch(id, task).accepted)
        assertTrue(store.markStepComplete(id, first).accepted)
        assertTrue(store.markStepComplete(id, StepCompletePayload("second", 2, result = "normal", confirmed = true)).accepted)
        assertTrue(store.markStepComplete(id, last).terminal)
    }

    @Test fun historyCannotBeReopenedAndOnlyExactTerminalRetriesRecover() = runBlocking {
        complete("A")
        complete("B")
        val history = db.taskHistoryDao().loadAll()
        val sync = queue.load()
        assertEquals(2, sync.size)
        val imported = store.saveDispatch("A", task)
        assertTrue(imported.accepted && imported.readOnly)
        assertEquals("B", store.load()?.taskId)
        assertFalse(store.saveDispatch("A", task.copy(asset = task.asset.copy(code = "changed"))).accepted)
        assertFalse(store.markStepComplete("A", last.copy(requestId = null)).accepted)
        assertTrue(store.markStepComplete("A", last).terminal)
        assertEquals(history, db.taskHistoryDao().loadAll())
        assertEquals(sync, queue.load())
        assertEquals(sync.first().reportJson, InspectionReportCodec.encode(store.report("A")!!))
    }

    @Test fun legacyResumeOnlyReplaysRequestedArchivedTerminalWhileBActive() = runBlocking {
        complete("A")
        assertTrue(store.saveDispatch("B", task).accepted)
        val before = queue.load()
        val history = db.taskHistoryDao().loadAll()
        fun resume(id: String, accepted: Boolean = true) = ProtocolEnvelope(
            type = "task.resume", commandId = ProtocolCommandIds.taskResume(id), taskId = id,
            sentAt = "2026-12-18T03:01:00+08:00", payload = ProtocolCodec.json(TaskAckPayload(accepted)),
        )
        assertNull(TaskCompletionRecovery.terminalFor(resume("B"), store))
        assertNull(TaskCompletionRecovery.terminalFor(resume("A", false), store))
        assertNull(TaskCompletionRecovery.terminalFor(resume("A").copy(commandId = "resume-B"), store))
        assertNull(TaskCompletionRecovery.terminalFor(resume("unknown"), store))
        assertEquals("A", TaskCompletionRecovery.terminalFor(resume("A"), store))
        assertEquals(before, queue.load())
        assertEquals(history, db.taskHistoryDao().loadAll())
        assertEquals("B", store.load()!!.taskId)
    }

    @Test fun instancesSerializeDispatchAndCompletionAndNeverResetSuccessfulReport() = runBlocking {
        val stores = listOf(store, PhoneTaskStore(app, db))
        val results = stores.mapIndexed { index, s -> async { s.saveDispatch("task-$index", task) } }.awaitAll()
        assertEquals(1, results.count { it.accepted })
        val id = store.load()!!.taskId
        assertTrue(store.markStepComplete(id, first).accepted)
        val second = StepCompletePayload("second", 2, result = "normal", confirmed = true)
        val attempts = listOf(second, second.copy(note = "conflict"))
        assertEquals(1, stores.mapIndexed { i, s -> async { s.markStepComplete(id, attempts[i]) } }.awaitAll().count { it.accepted })
        stores.map { s -> async { s.markStepComplete(id, last) } }.awaitAll().forEach { assertTrue(it.terminal) }
        assertTrue(queue.markSending(id))
        assertFalse(PhoneSyncStore(app, db).markSending(id))
        assertTrue(queue.markSucceeded(id))
        assertFalse(queue.markFailed(id, "late failure"))
        assertTrue(queue.retryUnfinished())
        assertEquals(InspectionSyncEntry.STATE_SUCCEEDED, queue.load().single().state)
    }

    @Test fun lateDraftAfterRestartCannotReplaceNewerEntryOrBindMissingPhoto() = runBlocking {
        store.saveDispatch("draft", task)
        store.markStepComplete("draft", first)
        val newer = StepDraftPayload("second", 2, result = "abnormal", note = "新")
        val older = newer.copy(note = "旧")
        assertTrue(store.markStepDraft("draft", newer, 100).accepted)
        val reopened = PhoneTaskStore(app, db)
        assertTrue(reopened.markStepDraft("draft", older, 90).accepted)
        assertFalse(reopened.markStepDraft("draft", newer.copy(photoIds = listOf("missing")), 110).accepted)
        assertEquals(newer, reopened.load()!!.drafts["second"])
    }

    @Test fun corruptRoomNeverFallsBackToLegacyOrOverwrites() = runBlocking {
        db.taskSnapshotDao().saveActive(TaskSnapshotEntity(taskId = "A", stateJson = "{}", updatedAt = 0))
        assertTrue(runCatching { store.load() }.isFailure)
        assertFalse(store.saveDispatch("B", task).accepted)
        assertEquals("{}", db.taskSnapshotDao().loadActive()!!.stateJson)
    }

    @Test fun interruptedFinalTransactionPreservesReviewAndCanBeRetried() = runBlocking {
        store.saveDispatch("A", task)
        store.markStepComplete("A", first)
        store.markStepComplete("A", StepCompletePayload("second", 2, result = "normal", confirmed = true))
        withContext(Dispatchers.IO) {
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER full BEFORE INSERT ON inspection_sync_queue BEGIN SELECT RAISE(ABORT,'full'); END")
        }
        assertFalse(store.markStepComplete("A", last).accepted)
        assertEquals(2, PhoneTaskStore(app, db).load()!!.completedStepIds.size)
        assertTrue(queue.load().isEmpty())
        withContext(Dispatchers.IO) { db.openHelper.writableDatabase.execSQL("DROP TRIGGER full") }
        assertTrue(store.markStepComplete("A", last).terminal)
        assertEquals(1, queue.load().size)
    }
    private val fixtures = File("../../protocol")
    private fun example(name: String) = ProtocolCodec.decode(File(fixtures, "$name.example.json").readText())
    private fun photoExample() = ProtocolCodec.payload(example("photo-upload"), PhotoUploadPayload::class.java) as PhotoUploadPayload
    private fun stepExample(name: String) = ProtocolCodec.payload(example(name), StepCompletePayload::class.java) as StepCompletePayload

    @Test fun actualExampleSessionCommitsEvidenceAndReportBeforeTerminalAck() = runBlocking {
        val item = TaskDispatchFileParser.parse(File(fixtures, "task-dispatch.example.json").readText()).getOrThrow()
        val id = item.taskId
        val photo = photoExample()
        val bytes = File(fixtures, photo.fileName).readBytes()
        assertTrue(store.saveDispatch(id, item.payload).accepted)
        assertFalse(store.receivePhoto(id, photo, null).accepted)
        assertTrue(store.markStepComplete(id, stepExample("step-asset")).accepted)
        assertFalse(store.markStepComplete(id, stepExample("step-complete")).accepted)

        val responses = mutableListOf<PhoneTaskStore.CompletionResult>()
        fun inbox() = PhonePhotoInbox(app, PhoneTaskStore(app, db), { _, _, result -> responses += result }, {})
        inbox().stream("inspection-photo:${photo.photoId}", bytes)
        assertTrue(responses.isEmpty())
        inbox().metadata(id, photo)
        assertTrue(responses.single().accepted)
        val sdkFile = File(fixtures, photo.fileName)
        inbox().file(sdkFile)
        inbox().metadata(id, photo)
        assertTrue(responses.last().accepted)
        assertArrayEquals(bytes, sdkFile.readBytes())
        assertArrayEquals(bytes, store.evidence(id, photo).readBytes())
        assertEquals(setOf(photo.photoId), store.load()!!.photoIds)
        assertTrue(store.markStepComplete(id, stepExample("step-complete")).accepted)
        assertTrue(store.markStepComplete(id, stepExample("step-review")).terminal)
        assertEquals(example("task-complete").taskId, id)
        assertTrue(store.markStepComplete(id, stepExample("step-review")).terminal)
        val final = store.report(id)!!
        assertEquals(final.steps[1].photos, listOf(photo))
        assertEquals(1, final.abnormalStepCount)
        assertEquals("958", final.steps[1].completion!!.readings.getValue("condensingPressure"))
        assertEquals(InspectionReportCodec.encode(final), queue.load().single().reportJson)
        val evidence = java.io.ByteArrayOutputStream()
        EvidenceArchive.write(final, evidence) { store.evidence(id, it) }
        java.util.zip.ZipInputStream(evidence.toByteArray().inputStream()).use { zip ->
            assertEquals("report.json", zip.nextEntry.name)
            assertEquals(queue.load().single().reportJson, zip.readBytes().decodeToString())
            assertEquals("photos/2-1.png", zip.nextEntry.name)
            assertArrayEquals(bytes, zip.readBytes())
            assertEquals("manifest.json", zip.nextEntry.name)
        }
    }

    @Test fun ambiguousFileIsQuarantinedTaggedStreamResolvesAndCorruptionIsDetected() = runBlocking {
        val file = File(fixtures, "photo-0001.png")
        val one = photoExample().copy(stepId = "second")
        val two = one.copy(photoId = "photo-alt")
        val acks = mutableListOf<String>()
        val inbox = PhonePhotoInbox(app, store, { _, p, r -> if (r.accepted) acks += p.photoId }, {})
        store.saveDispatch("A", task)
        store.markStepComplete("A", first)
        inbox.metadata("A", one)
        inbox.metadata("A", two)
        inbox.file(file)
        assertTrue(acks.isEmpty())
        inbox.stream("inspection-photo:${one.photoId}", file.readBytes())
        assertEquals(listOf(one.photoId), acks)
        assertFalse(store.receivePhoto("A", one.copy(width = 99), file).accepted)
        assertArrayEquals(file.readBytes(), store.evidence("A", one).readBytes())
        store.evidence("A", one).writeText("damaged")
        assertTrue(runCatching { PhoneTaskStore(app, db).load() }.isFailure)
        assertFalse(store.markStepComplete("A", StepCompletePayload("second", 2, confirmed = true, result = "normal",
            photoIds = listOf(one.photoId))).accepted)
    }

    @Test fun legacyPrefsMigrateOnceOnlyAfterSuccessfulCommit() = runBlocking {
        val prefs = app.getSharedPreferences("phone_inspection_task", Context.MODE_PRIVATE)
        prefs.edit().putString("envelope", File(fixtures, "task-dispatch.example.json").readText()).commit()
        withContext(Dispatchers.IO) {
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER full BEFORE INSERT ON inspection_task_history BEGIN SELECT RAISE(ABORT,'full'); END")
        }
        assertTrue(runCatching { store.load() }.isFailure)
        assertTrue(prefs.contains("envelope"))
        assertNull(db.taskSnapshotDao().loadActive())
        withContext(Dispatchers.IO) { db.openHelper.writableDatabase.execSQL("DROP TRIGGER full") }
        assertEquals("task-building4-0001", store.load()!!.taskId)
        assertFalse(prefs.contains("envelope"))
        assertEquals("task-building4-0001", store.loadHistory().single().taskId)
    }

    @Test fun interruptedPreferenceCleanupDoesNotResurrectReturnedTask() = runBlocking {
        val prefs = app.getSharedPreferences("phone_inspection_task", Context.MODE_PRIVATE)
        val envelope = File(fixtures, "task-dispatch.example.json").readText()
        assertTrue(prefs.edit().putString("envelope", envelope).commit())
        val id = store.load()!!.taskId
        // Model a crash after the Room commit but before preferences cleanup.
        assertTrue(prefs.edit().putString("envelope", envelope).commit())
        assertTrue(store.markStepComplete(id, stepExample("step-asset")).accepted)
        assertTrue(store.requestReturn(id, "误领").accepted)
        val reopened = PhoneTaskStore(app, db)
        assertNull(reopened.load())
        assertFalse(prefs.contains("envelope"))
        assertEquals("returned", reopened.loadHistory().single().status)
        assertEquals(1, reopened.report(id)!!.completedStepCount)
        assertTrue(reopened.saveDispatch("next", task).accepted)
    }

    @Test fun originalRepairSurvivesRestartAndOtherActiveTaskWithoutChangingFrozenReport() = runBlocking {
        val source = File(fixtures, "photo-0001.png")
        val photo = photoExample().copy(stepId = "second")
        val id = "repair"
        val resume = ProtocolEnvelope("task.resume", commandId = ProtocolCommandIds.taskResume(id), taskId = id,
            sentAt = "2026-12-18T03:01:00+08:00", payload = ProtocolCodec.json(TaskAckPayload(true)))
        assertTrue(store.saveDispatch(id, task).accepted)
        assertTrue(store.markStepComplete(id, first).accepted)
        val stage = source.copyTo(File(app.cacheDir, "copy.png"))
        assertTrue(store.receivePhoto(id, photo, stage).accepted)
        assertTrue(store.markStepComplete(id, StepCompletePayload("second", 2, result = "normal", confirmed = true,
            photoIds = listOf(photo.photoId))).accepted)
        val original = store.evidence(id, photo)
        assertTrue(original.delete())
        assertEquals(photo, store.markStepComplete(id, last).requestOriginal)
        assertTrue(queue.load().isEmpty())
        assertTrue(store.receivePhoto(id, photo, source.copyTo(stage)).accepted)
        assertTrue(store.markStepComplete(id, last).terminal)
        val frozen = queue.load()
        assertTrue(store.saveDispatch("next", task).accepted)
        assertTrue(store.markStepComplete("next", first).accepted)
        val accepted = mutableListOf<String>()
        fun inbox() = PhonePhotoInbox(app, PhoneTaskStore(app, db), { task, _, r -> if (r.accepted) accepted += task }, {})
        for (lost in listOf(true, false)) {
            if (lost) assertTrue(original.delete()) else original.writeText("damaged")
            assertFalse(store.reportView(id)!!.canExport)
            assertNull(store.report(id))
            assertEquals(photo, store.markStepComplete(id, last).requestOriginal)
            assertNull(TaskCompletionRecovery.terminalFor(resume, store) { assertTrue(inbox().metadata(id, it)) })
            assertFalse(store.receivePhoto(id, photo.copy(width = 123), source).accepted)
            assertFalse(store.receivePhoto(id, photo, stage.apply { writeText("other") }).accepted)
            if (lost) inbox().file(source) else inbox().stream("inspection-photo:${photo.photoId}", source.readBytes())
            assertEquals(id, accepted.last())
            assertArrayEquals(source.readBytes(), original.readBytes())
            assertTrue(store.reportView(id)!!.canExport)
            assertEquals(id, TaskCompletionRecovery.terminalFor(resume, store))
            assertTrue(store.markStepComplete(id, last).terminal)
            assertEquals(frozen, queue.load())
            assertEquals("next", store.load()!!.taskId)
            assertTrue(store.load()!!.photoIds.isEmpty())
        }
    }

    @Test fun lostOriginalCanLaunchSeparateReinspectionWithFreshAssignmentAndRequiredPhoto() = runBlocking {
        val id = "prior"
        val source = File(fixtures, "photo-0001.png")
        val photo = photoExample().copy(stepId = "second")
        assertTrue(store.saveDispatch(id, task).accepted)
        assertTrue(store.markStepComplete(id, first).accepted)
        assertTrue(store.receivePhoto(id, photo, source.copyTo(File(app.cacheDir, "prior.png"))).accepted)
        assertTrue(store.markStepComplete(id, StepCompletePayload("second", 2, result = "normal", confirmed = true,
            photoIds = listOf(photo.photoId))).accepted)
        assertTrue(store.markStepComplete(id, last).terminal)
        val frozen = queue.load().single()
        assertTrue(store.evidence(id, photo).delete())
        val view = store.reportView(id)!!
        assertTrue(view.canRecheck)
        val assignee = InspectionAssignee("op2", "复检员")
        val schedule = InspectionSchedule("2026-12-27", "18:00", "夜班")
        val retry = view.recheck(assignee, schedule)
        assertEquals(id, retry.recheckOf)
        assertEquals(listOf("second"), retry.requiredPhotoStepIds)
        assertEquals(assignee, retry.assignee)
        assertEquals(schedule, retry.schedule)
        assertTrue(store.saveDispatch("external", retry).accepted)
        assertNull(store.replacementOnGlasses(id))
        assertTrue(store.requestReturn("external", "取消").accepted)
        assertFalse(store.saveLocalRecheck("changed", retry.copy(recheckOf = "unknown")).accepted)
        assertTrue(store.saveLocalRecheck("next", retry).accepted)
        assertEquals("next", PhoneTaskStore(app, db).replacementOnGlasses(id))
        assertNull(store.replacementOnGlasses("other"))
        assertFalse(store.load()!!.serverIssued)
        assertTrue(store.markStepComplete("next", first).accepted)
        assertFalse(store.markStepComplete("next", StepCompletePayload("second", 2, result = "normal", confirmed = true)).accepted)
        assertEquals(frozen, queue.load().single())
        val replacement = photo.copy(photoId = "replacement")
        val staged = source.copyTo(File(app.cacheDir, "replacement.png"))
        assertTrue(store.receivePhoto("next", replacement, staged).accepted)
        assertTrue(store.markStepComplete("next", StepCompletePayload("second", 2, result = "normal", confirmed = true,
            photoIds = listOf(replacement.photoId))).accepted)
        assertTrue(store.markStepComplete("next", last).terminal)
        assertFalse(store.reportView(id)!!.canExport)
        assertFalse(store.reportView(id)!!.canRecheck)
        assertFalse(store.saveLocalRecheck("stale-preview", retry).accepted)
        assertTrue(store.evidence("next", replacement).delete())
        assertTrue(store.reportView(id)!!.canRecheck)
    }

    @Test fun duplicateAfterAckAndAbandonedPartsCannotFillNextTasksInbox() = runBlocking {
        val source = File(fixtures, "photo-0001.png")
        val photo = photoExample().copy(stepId = "second")
        val accepted = mutableListOf<String>()
        fun inbox() = PhonePhotoInbox(app, store, { id, _, r -> if (r.accepted) accepted += id }, {})
        val directory = File(app.filesDir, "incoming-evidence")
        assertTrue(store.saveDispatch("old", task).accepted)
        assertTrue(store.markStepComplete("old", first).accepted)
        inbox().metadata("old", photo)
        inbox().file(source)
        inbox().file(source)
        inbox().stream("inspection-photo:${photo.photoId}", source.readBytes())
        assertEquals(listOf("old"), accepted)
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        inbox().stream("inspection-photo:abandoned", source.readBytes())
        File(directory, java.util.UUID.randomUUID().toString()).writeText("orphan")
        assertEquals(2, directory.listFiles()!!.size)
        assertTrue(store.requestReturn("old", "误领").accepted)
        assertTrue(store.saveDispatch("new", task).accepted)
        assertTrue(store.markStepComplete("new", first).accepted)
        inbox().metadata("new", photo)
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertEquals(listOf("old"), accepted)
        inbox().file(source)
        assertEquals(listOf("old", "new"), accepted)
    }

    @Test fun photoTransactionFailureCanRetryOriginalStreamAndRecoverAck() = runBlocking {
        val bytes = File(fixtures, "photo-0001.png").readBytes()
        val photo = photoExample().copy(stepId = "second")
        store.saveDispatch("A", task)
        store.markStepComplete("A", first)
        withContext(Dispatchers.IO) {
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER full BEFORE INSERT ON inspection_task_snapshot BEGIN SELECT RAISE(ABORT,'full'); END")
        }
        val replies = mutableListOf<PhoneTaskStore.CompletionResult>()
        fun inbox() = PhonePhotoInbox(app, PhoneTaskStore(app, db), { _, _, result -> replies += result }, {})
        inbox().metadata("A", photo)
        inbox().stream("inspection-photo:${photo.photoId}", bytes)
        assertTrue(replies.single().retryable && !replies.single().accepted)
        assertTrue(store.load()!!.photoMetadata.isEmpty())
        withContext(Dispatchers.IO) { db.openHelper.writableDatabase.execSQL("DROP TRIGGER full") }
        inbox().stream("inspection-photo:${photo.photoId}", bytes)
        assertTrue(replies.last().accepted)
        inbox().metadata("A", photo)
        assertTrue(replies.last().accepted)
        assertEquals(1, store.load()!!.photoMetadata.size)
        assertArrayEquals(bytes, store.evidence("A", photo).readBytes())
    }

    @Test fun sameNameAndIdOnDifferentTasksNeverOverwritePrivateEvidence() = runBlocking {
        val original = File(fixtures, "photo-0001.png").readBytes()
        val photo = photoExample().copy(stepId = "second")
        for (id in listOf("A", "B")) {
            store.saveDispatch(id, task)
            store.markStepComplete(id, first)
            val stage = File.createTempFile("staged", ".png", app.cacheDir).apply { writeBytes(original) }
            assertTrue(store.receivePhoto(id, photo, stage).accepted)
            assertTrue(store.markStepComplete(id, StepCompletePayload("second", 2, confirmed = true, result = "normal",
                photoIds = listOf(photo.photoId))).accepted)
            assertTrue(store.markStepComplete(id, last).terminal)
        }
        assertNotEquals(store.evidence("A", photo), store.evidence("B", photo))
        assertTrue(store.receivePhoto("A", photo, null).accepted)
        assertFalse(store.receivePhoto("A", photo.copy(sha256 = "0".repeat(64)), null).accepted)
        assertArrayEquals(original, store.evidence("A", photo).readBytes())
        assertArrayEquals(original, store.evidence("B", photo).readBytes())
        assertEquals("B", store.load()!!.taskId)
    }

    @Test fun staleSendRecoveredButRejectedQueueRemainsStoppedUntilExplicitCorrection() = runBlocking {
        complete("A")
        assertTrue(queue.markSending("A", 0))
        assertTrue(queue.recoverStaleSending(2000))
        assertEquals(InspectionSyncEntry.STATE_FAILED, queue.load().single().state)
        assertTrue(queue.markSending("A", 60_000))
        assertFalse(queue.markSucceeded("A", started = 0))
        assertTrue(queue.markRejected("A", "HTTP 401", started = 60_000))
        assertTrue(queue.retryUnfinished())
        assertEquals(InspectionSyncEntry.STATE_REJECTED, queue.load().single().state)
        assertTrue(queue.due().isEmpty())
        assertTrue(queue.retryUnfinished(includeRejected = true))
        assertEquals("A", queue.due().single().reportId)
    }
}

// Robolectric 4.14's library extractor does not ship Linux ARM64 JNI binaries.
// Invoke its own loader on the supplied ABI-specific directory, retaining all
// SQLite initialization checks and the actual Room transaction implementation.
internal fun installSqliteForLinuxArm() {
    val path = System.getenv("SQLITE4JAVA_DIR") ?: return
    val type = org.robolectric.shadows.util.SQLiteLibraryLoader::class.java
    val instance = type.getDeclaredField("instance").apply { isAccessible = true }
    if (instance.get(null) != null) return
    val loader = type.getDeclaredConstructor().newInstance()
    type.getDeclaredMethod("loadFromDirectory", File::class.java).apply { isAccessible = true }.invoke(loader, File(path))
    check(loader.isLoaded)
    instance.set(null, loader)
}
