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
