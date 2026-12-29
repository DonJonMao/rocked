package com.inspection.demo.glass

import android.content.Context
import android.os.Looper
import android.view.KeyEvent
import com.inspection.demo.protocol.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class GlassRecoveryTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val db get() = GlassTaskStore(app)
    private val root get() = File(app.filesDir, "inspections")
    private val loop get() = shadowOf(Looper.getMainLooper())
    private val dispatch = ProtocolCodec.decode(File("../../protocol/task-dispatch.example.json").readText())
    private val task = ProtocolCodec.payload(dispatch, TaskDispatchPayload::class.java) as TaskDispatchPayload
    private val ready get() = Job("first", task, false, started = true, draft = Draft(assetCode = task.asset.code, confirmed = true))
    private fun reading(n: String) = Draft(result = "normal", readings = mapOf("condensingPressure" to n))
    private fun Job.send() = submit(candidate())
    private fun StepCompletePayload.ack(ok: Boolean) = StepAckPayload(expectedStepId, revision, ok, requestId = requestId)
    private fun Job.yes() = acknowledge(checkNotNull(pending).ack(true))
    private fun png() = File("../../protocol/photo-0001.png")
    private fun photo(): PhotoUploadPayload {
        val id = "photo-" + uuid()
        val output = File(app.filesDir, "photos/$id.jpg")
        png().copyTo(output)
        return EvidenceArchive.describe(output, id, "chiller-pressure")
    }

    @Before fun clear() {
        root.deleteRecursively()
        app.getSharedPreferences("inspection_task", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun repeatRejectionsAndLateSuccessNeverUnlockNewPayload() {
        val first = db.save(null, ready.send().yes().copy(draft = reading("890")).send())
        val original = checkNotNull(first.pending)
        val restored = db.load().single()
        assertFalse(restored.editable)
        assertEquals(original, restored.recovery)
        val rejected = db.save(restored, restored.acknowledge(original.ack(false)))
        val second = db.save(rejected, rejected.copy(draft = reading("910")).send())
        val corrected = checkNotNull(second.pending)
        assertNotEquals(original.requestId, corrected.requestId)
        assertEquals(original.revision, corrected.revision)
        assertSame(second, second.acknowledge(original.ack(true)))
        assertSame(second, second.acknowledge(corrected.ack(true).copy(requestId = null)))
        val again = db.save(second, second.acknowledge(corrected.ack(false)))
        assertTrue(again.editable)
        val third = db.save(again, again.send())
        assertEquals("910", db.load().single().pending!!.readings.values.single())
        val ok = db.save(third, third.yes())
        assertEquals(2, ok.index)
        assertSame(ok, ok.acknowledge(corrected.ack(true)))
    }

    private fun last() = ready.send().yes().copy(draft = reading("890")).send().yes()
        .copy(draft = Draft(confirmed = true)).send()

    @Test fun returnBeforeDeliveryBlocksLateDispatchWithoutInventingAJob() {
        assertNull(db.returnRemote(ready.id, "误领"))
        assertTrue(db.wasReturned(ready.id))
        assertTrue(db.load().isEmpty())
        assertThrows(IllegalArgumentException::class.java) { db.save(null, ready) }
        val local = db.save(null, ready.copy(id = "local", local = true))
        assertNull(db.returnRemote(local.id, "原手机退回"))
        assertFalse(db.wasReturned(local.id))
        assertEquals(listOf(local), db.load())
    }

    @Test fun returnedPendingAndWaitingTerminalRecordsStayReadOnlyAcrossRestart() {
        val records = listOf(last(), last().yes(), last().receiveTerminal())
        records.forEachIndexed { index, job ->
            val active = db.save(null, job.copy(id = "to-return-$index"))
            val returned = checkNotNull(db.returnRemote(active.id, "设备故障"))
            assertFalse(returned.active)
            assertFalse(returned.waitingTerminal)
            assertNull(returned.recovery)
            assertTrue(db.wasReturned(active.id))
            assertEquals(active.records, returned.records)
            assertEquals(active.pending, returned.pending)
            assertEquals(returned, db.returnRemote(active.id, "迟到的重试"))
            assertSame(returned, returned.receiveTerminal())
            active.pending?.let { assertSame(returned, returned.acknowledge(it.ack(true))) }
            assertThrows(IllegalArgumentException::class.java) { db.save(active, active.receiveTerminal()) }
            assertEquals(returned, db.load().single { it.id == active.id })
        }
        val finished = db.save(null, last().yes().receiveTerminal())
        assertNull(db.returnRemote(finished.id, "迟到退单"))
        assertFalse(db.wasReturned(finished.id))
        assertEquals(finished, db.load().single { it.id == finished.id })
    }

    @Test fun externalRecheckRetainsParentAndRequiresItsOwnStepPhoto() {
        val external = ready.task.copy(recheckOf = "web-first", requiredPhotoStepIds = listOf("chiller-pressure"))
        val first = db.save(null, Job("import", external, false, started = true, draft = ready.draft))
        val next = db.save(first, first.send().yes()).copy(draft = reading("890"))
        assertTrue(next.errors(next.candidate()).any { "照片" in it })
        assertThrows(IllegalStateException::class.java) { next.send() }
        val meta = photo()
        val captured = next.copy(photos = mapOf(meta.photoId to meta))
        val report = captured.send().yes().copy(draft = Draft(confirmed = true)).send().yes().receiveTerminal().report
        assertEquals("web-first", report?.recheckOf)
        assertEquals(external.requiredPhotoStepIds, report?.requiredPhotoStepIds)
    }

    private fun complete(before: Job, picture: Boolean): Job {
        val current = checkNotNull(before.current)
        val draft = when (current.type) {
            "asset_check" -> Draft(assetCode = before.task.asset.code, confirmed = true)
            "review_submit" -> Draft(confirmed = true)
            else -> Draft(result = "standby", note = "备用机未启动")
        }
        var entered = db.save(before, before.copy(draft = draft))
        if (picture) {
            val capture = uuid()
            val key = "photo-$capture"
            val taking = db.save(entered, entered.copy(capture = capture))
            val file = png().copyTo(File(app.filesDir, "photos/$key.jpg"))
            val meta = EvidenceArchive.describe(file, key, current.id)
            entered = db.save(taking, taking.copy(capture = null, photos = taking.photos + (key to meta)))
        }
        return db.save(entered, entered.send())
    }

    @Test fun laterLossRequiresOnlyTheStepsWithoutVerifiedReinspectionPhotos() {
        val catalog = Building4Catalog(app.assets.open("building4-catalog.json").bufferedReader())
        val schedule = InspectionSchedule("2026-12-18", "03:00", "夜班")
        val operator = catalog.listAssignees().last()
        val task = catalog.loadTask("chiller", taskId = "A", schedule = schedule)
        fun finish(start: Job, targets: Set<String>): Job {
            var current = db.save(null, start)
            while (current.active) current = complete(current, current.current?.id in targets)
            return current
        }
        fun remove(job: Job, step: String) {
            val meta = job.photos.values.single { it.stepId == step }
            assertTrue(db.photo(meta).delete())
        }
        val first = "chiller-03"
        val second = "chiller-04"
        val a = finish(Job("A", task, true), setOf(first, second))
        remove(a, first)
        assertEquals(setOf(first), db.recheckSteps(a))
        val b = finish(a.recheck(operator, schedule, "B", db.recheckSteps(a)), setOf(first))
        assertTrue(db.recheckSteps(a).isEmpty())
        remove(a, second)
        assertEquals(setOf(second), db.recheckSteps(a))
        val proposal = a.recheck(operator, schedule, "C", db.recheckSteps(a))
        val backup = db.photo(b.photos.values.single()).readBytes()
        remove(b, first)
        assertEquals(setOf(first, second), db.recheckSteps(a))
        assertThrows(IllegalArgumentException::class.java) { db.save(null, proposal) }
        db.photo(b.photos.values.single()).writeBytes(backup)
        assertEquals(listOf(second), finish(proposal, setOf(second)).task.requiredPhotoStepIds)
        remove(b, first)
        assertEquals(setOf(first), db.recheckSteps(a))
        finish(b.recheck(operator, schedule, "D", db.recheckSteps(b)), setOf(first))
        assertTrue(db.recheckSteps(a).isEmpty())
        assertEquals(a, db.load().single { it.id == a.id })
    }

    @Test fun phoneDecisionClosesTaskInEitherOrderEvenIfLocalPhotoIsLostAfterSubmission() {
        for (terminalFirst in listOf(true, false)) {
            val meta = photo()
            val draft = ready.copy(id = "phone-$terminalFirst").send().yes()
                .copy(draft = reading("890"), photos = mapOf(meta.photoId to meta))
            val request = PhotoAckPayload(meta.photoId, false, retryable = true, requestOriginal = true)
            assertNull(draft.originalForRetry(draft.id, request))
            val final = draft.send().yes().copy(draft = Draft(confirmed = true))
            val pending = db.save(null, final.send())
            assertEquals(meta, pending.originalForRetry(pending.id, request))
            assertNull(pending.originalForRetry("other", request))
            assertNull(pending.originalForRetry(pending.id, request.copy(photoId = "other")))
            assertNull(pending.originalForRetry(pending.id, request.copy(requestOriginal = false)))
            assertNull(pending.copy(local = true).originalForRetry(pending.id, request))
            val changed = final.send()
            assertThrows(IllegalArgumentException::class.java) { db.save(pending, changed.copy(serial = pending.serial)) }
            assertThrows(IllegalArgumentException::class.java) { db.save(pending, changed.yes().copy(serial = pending.serial)) }
            val half = db.save(pending, if (terminalFirst) pending.receiveTerminal() else pending.yes())
            assertEquals(meta, half.originalForRetry(half.id, request))
            assertTrue(db.photo(meta).delete())
            val done = db.save(half, if (terminalFirst) half.yes() else half.receiveTerminal())
            assertEquals("completed", done.report?.status)
            assertFalse(done.active)
            assertEquals(setOf(meta.photoId), done.missingOnReceipt)
            assertEquals(done, db.load().single { it.id == done.id })
            assertNull(done.originalForRetry(done.id, request))
            assertThrows(IllegalStateException::class.java) {
                EvidenceArchive.write(done.report!!, java.io.ByteArrayOutputStream(), db::photo)
            }
        }
    }

    @Test fun secondReinspectionInheritsEveryOutstandingStepAndKeepsActualCrew() {
        val catalog = Building4Catalog(app.assets.open("building4-catalog.json").bufferedReader())
        val old = InspectionSchedule("2026-12-18", "03:00", "夜班", "原值班员")
        val fresh = InspectionSchedule("2026-12-19", "09:30", "白班")
        val operator = catalog.listAssignees().last()
        val first = catalog.loadTask("chiller", taskId = "A", schedule = old)
        fun lose(job: Job, step: String): Job {
            val meta = job.photos.values.single { it.stepId == step }
            assertTrue(db.photo(meta).delete())
            return db.save(job, job.stop("损坏", setOf(meta.photoId)))
        }
        val a = complete(complete(db.save(null, Job("A", first, true)), false), true)
        val source = lose(a, "chiller-01")
        val b = complete(db.save(null, source.recheck(operator, fresh, "B")), false)
        assertEquals(old, source.task.schedule)
        assertEquals(fresh, b.task.schedule)
        assertEquals(operator, b.task.assignee)
        assertNull(b.task.schedule?.engineer)
        val second = lose(complete(complete(b, true), true), "chiller-02")
        assertThrows(IllegalArgumentException::class.java) { db.save(null, source.recheck(operator, fresh, "parallel")) }
        val c = second.recheck(operator, fresh, "C")
        assertEquals(listOf("chiller-01", "chiller-02"), c.task.requiredPhotoStepIds)
        assertThrows(IllegalArgumentException::class.java) {
            db.save(null, c.copy(task = c.task.copy(requiredPhotoStepIds = listOf("chiller-01"))))
        }
        val afterFirst = complete(complete(db.save(null, c), false), true)
        val noPicture = afterFirst.copy(draft = Draft(result = "standby", note = "备用机"))
        assertThrows(IllegalStateException::class.java) { noPicture.send() }
        assertEquals("chiller-03", complete(afterFirst, true).current?.id)
        assertEquals(listOf(old, fresh, fresh), db.load().sortedBy { it.id }.map { it.task.schedule })
    }

    @Test fun terminalBeforeAckSurvivesProcessDeath() {
        db.save(null, last().receiveTerminal())
        val restored = db.load().single()
        assertTrue(restored.terminal)
        assertNull(restored.report)
        val final = db.save(restored, restored.yes())
        assertEquals("completed", final.report?.status)
        assertSame(final, final.receiveTerminal())
        assertThrows(IllegalArgumentException::class.java) { db.save(null, ready) }
    }

    @Test fun missingTerminalReplaysOnlyTheFrozenLastPayloadAndBlocksReplacement() {
        val pending = last()
        db.save(null, pending.yes())
        val restored = db.load().single()
        assertTrue(restored.waitingTerminal)
        assertEquals(pending.pending, restored.recovery)
        assertThrows(IllegalArgumentException::class.java) { db.save(null, ready.copy(id = "second")) }
        val archived = db.save(restored, restored.receiveTerminal())
        db.save(null, ready.copy(id = "second"))
        assertEquals(archived, db.load().single { it.id == "first" })
    }

    @Test fun migrateOnlyValidLegacySnapshotKeepOldDetailsExplicitlyMissing() {
        val old = app.getSharedPreferences("inspection_task", Context.MODE_PRIVATE)
        old.edit().putString("envelope", ProtocolCodec.encode(dispatch)).putInt("step_index", 99).commit()
        assertThrows(IllegalArgumentException::class.java) { db.load() }
        assertTrue(old.contains("envelope"))
        old.edit().putInt("step_index", 1).putBoolean("paused", true).commit()
        val migrated = db.load().single()
        assertFalse(migrated.local)
        assertTrue(migrated.paused)
        assertEquals(1, migrated.legacyCount)
        assertTrue(migrated.records.isEmpty())
        assertTrue(old.all.isEmpty())
        assertEquals(migrated, db.load().single())
    }

    @Test fun staleWriteAndBrokenSnapshotsCannotOverwriteOriginal() {
        val original = db.save(null, ready)
        val next = db.save(original, original.copy(paused = true))
        assertThrows(IllegalArgumentException::class.java) { db.save(original, original) }
        assertEquals(next, db.load().single())
        val file = root.listFiles()!!.single()
        file.writeText("broken")
        assertThrows(IllegalArgumentException::class.java) { db.load() }
        assertThrows(IllegalArgumentException::class.java) { db.save(null, ready.copy(id = "second")) }
        assertEquals("broken", file.readText())
    }

    @Test fun photoTemporaryAndPermanentRejectionsAreDurableAndAtomic() {
        val evidence = photo()
        val id = evidence.photoId
        val first = db.save(null, ready.send().yes().copy(photos = mapOf(id to evidence), sending = setOf(id)))
        assertSame(first, first.photoAck(PhotoAckPayload(id, false, retryable = true)))
        assertEquals(setOf(id), db.load().single().sending)
        assertEquals(setOf(id), first.photoAck(PhotoAckPayload(id, false)).rejected)
        val ok = db.save(first, first.photoAck(PhotoAckPayload(id, true)))
        assertEquals(listOf(id), ok.currentPhotos.map { it.photoId })
        assertTrue(db.load().single().sending.isEmpty())
        assertSame(ok, ok.photoAck(PhotoAckPayload(id, false)))
        db.photo(evidence).appendText("corrupt")
        assertEquals(setOf(id), db.damaged(ok))
        assertThrows(IllegalArgumentException::class.java) { db.save(ok, ok.copy(draft = reading("850")).send()) }
        assertEquals(ok, db.load().single())
    }

    @Test fun fileTimeoutFalseAndAsyncFailureDoNotCountAsPhotoAck() {
        val meta = photo()
        val calls = CopyOnWriteArrayList<Route>()
        val outcomes = CopyOnWriteArrayList<(Boolean) -> Unit>()
        val relay = PhotoRelay({ route, _, _, _, outcome ->
            calls += route
            outcomes += outcome
        }) {}
        fun waitFor(size: Int) {
            repeat(100) {
                loop.idle()
                if (outcomes.size == size) return
                Thread.sleep(10)
            }
            fail(calls.toString())
        }
        relay.send(db.photo(meta), meta, {})
        relay.send(db.photo(meta), meta, {})
        waitFor(1)
        loop.idleFor(Duration.ofSeconds(16))
        waitFor(2)
        outcomes.first()(true)
        outcomes[1](false)
        waitFor(3)
        outcomes[2](false)
        loop.idle()
        assertEquals(Route.values().toList(), calls.toList())
        relay.stop(meta.photoId)
        loop.idleFor(Duration.ofMinutes(2))
        assertEquals(3, calls.size)
        relay.close()
    }

    @Test fun timedOutCameraNeverAttachesLateDuplicateOrRestartsSilently() {
        val started = CountDownLatch(1)
        var complete: ((Boolean) -> Unit)? = null
        var shots = 0
        val camera = GlassPhotoCapture(app.filesDir) { path, result ->
            shots++
            png().copyTo(path)
            complete = result
            started.countDown()
        }
        val request = Capture("task", "step", uuid())
        val outcomes = mutableListOf<PhotoUploadPayload?>()
        camera.take(request) { outcomes += it }
        camera.take(request) { outcomes += it }
        assertTrue(started.await(3, TimeUnit.SECONDS))
        loop.idleFor(Duration.ofSeconds(31))
        complete!!(true)
        complete!!(true)
        loop.idle()
        assertEquals(listOf<PhotoUploadPayload?>(null), outcomes)
        assertEquals(1, shots)
        camera.close()
    }

    @Test fun oversizedAndTruncatedInputsRejectedBeforeArchive() {
        val file = db.photo(photo())
        file.writeBytes(png().readBytes().dropLast(4).toByteArray())
        assertThrows(IllegalArgumentException::class.java) { EvidenceArchive.describe(file, "id", "step") }
        java.io.RandomAccessFile(file, "rw").use { it.setLength(PhotoIntegrity.maxBytes + 1) }
        assertThrows(IllegalArgumentException::class.java) { EvidenceArchive.describe(file, "id", "step") }
    }

    @Test fun buttonClicksNeedAnUninterruptedPressWhenRawEdgesAreAvailable() {
        val actions = mutableListOf<Int>()
        var binding = 1L
        val keys = TempleKeys({ binding }) { actions += it }
        assertTrue(keys.buttonClick(false)) // CLICK-only firmware
        keys.buttonDown()
        keys.buttonLong()
        keys.buttonUp()
        assertFalse(keys.buttonClick(false))
        keys.buttonDown()
        binding++
        keys.buttonUp()
        assertFalse(keys.buttonClick(false))
        keys.buttonDown()
        keys.cancelPress()
        keys.buttonUp()
        assertFalse(keys.buttonClick(true))
        keys.buttonDown()
        keys.buttonUp()
        assertTrue(keys.buttonClick(true))
        assertFalse(keys.buttonClick(true))
        assertEquals(listOf(0, 2), actions)
    }

    @Test fun dualChannelAndCrossPageKeyUpAreSuppressedWithoutDelayingSwipe() {
        val actions = mutableListOf<Int>()
        var binding = 1L
        val keys = TempleKeys({ binding }) { actions += it }
        fun send(action: Int, count: Int = 0) {
            keys.key(KeyEvent(10, 30, action, KeyEvent.KEYCODE_ENTER, count))
        }
        send(KeyEvent.ACTION_DOWN)
        binding++
        send(KeyEvent.ACTION_UP)
        send(KeyEvent.ACTION_DOWN)
        send(KeyEvent.ACTION_DOWN, 1)
        send(KeyEvent.ACTION_UP)
        assertTrue(actions.isEmpty())
        send(KeyEvent.ACTION_DOWN)
        send(KeyEvent.ACTION_UP)
        keys.activate(0, "button")
        keys.key(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(listOf(0, -1), actions)
    }
}
