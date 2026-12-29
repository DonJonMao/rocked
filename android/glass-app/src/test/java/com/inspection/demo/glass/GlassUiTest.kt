package com.inspection.demo.glass

import android.Manifest
import android.content.pm.PackageManager
import android.os.Looper
import android.view.KeyEvent
import com.inspection.demo.protocol.*
import com.rokid.security.glass3.open.sdk.GlassSdk
import com.rokid.security.system.server.bluetooth.IBTService
import com.rokid.security.system.server.message.IMessageServer
import java.lang.reflect.Proxy
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h640dp-mdpi")
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class GlassUiTest {
    private lateinit var controller: ActivityController<MainActivity>
    private val app get() = RuntimeEnvironment.getApplication()
    private val activity get() = controller.get()
    private val ui get() = activity.screen
    private val saved get() = checkNotNull(activity.job)
    private val store get() = GlassTaskStore(app)
    private val loop get() = shadowOf(Looper.getMainLooper())
    private val catalog get() = Building4Catalog(app.assets.open("building4-catalog.json").bufferedReader())

    @Before fun prepare() {
        File(app.filesDir, "inspections").deleteRecursively()
    }

    private fun open() {
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        settle()
    }

    @After fun close() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
    }

    private fun settle() {
        repeat(10) {
            MainActivity.disk.submit {}.get(10, TimeUnit.SECONDS)
            loop.idle()
            if (!ui.busy) return
        }
        fail("saving never finished")
    }

    private fun press(key: Int) {
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        settle()
    }

    private fun find(prefix: String) {
        repeat(40) {
            if (ui.selected.startsWith(prefix)) return
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
        }
        fail("Cannot reach $prefix. Selected=${ui.selected} ${ui.message}")
    }

    private fun tap(prefix: String) {
        find(prefix)
        press(KeyEvent.KEYCODE_ENTER)
    }

    private fun type(value: String) {
        value.forEach {
            if (it in 'A'..'Z') tap("ABC")
            tap(it.toString())
        }
        tap("确认输入")
    }

    private fun result(value: String) {
        tap("检查结果")
        tap(value)
    }

    private fun start(id: String) {
        val task = catalog.loadTask(id, taskId = "test",
            schedule = InspectionSchedule("2026-12-18", "03:00", "夜班"))
        store.save(null, Job("test", task, true))
        open()
        tap("现场资产码")
        type(task.asset.code)
        tap("[未勾选]")
        tap("完成本项")
        assertEquals(1, saved.index)
    }

    private fun note() {
        tap("说明")
        tap("常用短语")
        tap("超出标准")
        tap("ABC")
        tap("A")
        tap("确认输入")
    }

    private var shots = 0

    private fun picture() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val before = shots
        activity.camera = Camera { output, done ->
            shots++
            File("../../protocol/photo-0001.png").copyTo(output)
            done(true)
            done(true)
        }
        tap("拍照")
        repeat(200) {
            Thread.sleep(10)
            settle()
            if (saved.capture == null) {
                assertEquals(before + 1, shots)
                assertEquals(1, saved.currentPhotos.size)
                return
            }
        }
        fail("Photo not saved: ${ui.message}")
    }

    private fun quickTask(id: String = "quick"): Job {
        val message = ProtocolCodec.decode(File("../../protocol/task-dispatch.example.json").readText())
        val task = ProtocolCodec.payload(message, TaskDispatchPayload::class.java) as TaskDispatchPayload
        return Job(id, task, local = true, draft = Draft(assetCode = task.asset.code, confirmed = true))
    }

    private val recheckSchedule = InspectionSchedule("2026-12-25", "10:15", "白班")

    private fun Job.retry(id: String) = recheck(catalog.listAssignees().last(), recheckSchedule, id)

    private fun confirmRecheck() {
        tap("确认转入复检")
        // No task is committed until the operator has supplied this visit's details.
        assertNull(activity.job)
        assertTrue(store.load().none { it.active })
        tap("日期")
        tap("清空输入")
        type(recheckSchedule.date)
        tap("时段")
        type(recheckSchedule.timeSlot)
        tap("班次")
        tap("白班")
        tap("执行人")
        tap(catalog.listAssignees().last().name)
        tap("创建并开始复检")
        assertEquals(recheckSchedule, saved.task.schedule)
        assertEquals(catalog.listAssignees().last(), saved.task.assignee)
    }

    private fun prepareLocal(id: String = "quick", withPhoto: Boolean = false): Job {
        val job = quickTask(id)
        val opened = job.submit(job.candidate()).copy(draft = Draft("normal", mapOf("condensingPressure" to "900")))
        if (!withPhoto) return opened
        val key = "photo-" + uuid()
        val dest = File(app.filesDir, "photos/$key.jpg")
        File("../../protocol/photo-0001.png").copyTo(dest)
        val meta = EvidenceArchive.describe(dest, key, checkNotNull(opened.current).id)
        return opened.copy(photos = mapOf(key to meta))
    }

    @Test fun emptyDateCannotBypassChecksByChoosingAssigneeLast() {
        open()
        tap("本机巡检")
        tap("冷水机组巡检")
        press(KeyEvent.KEYCODE_ENTER)
        tap("日期")
        tap("清空输入")
        tap("确认输入")
        tap("时段")
        tap("03:00")
        tap("班次")
        tap("夜班")
        tap("执行人")
        press(KeyEvent.KEYCODE_ENTER)
        assertTrue(ui.message.contains("合法日期"))
        assertTrue(ui.selected.startsWith("日期"))
        assertTrue(store.load().isEmpty())
        tap("日期")
        type("2026-12-18")
        tap("核对建单")
        tap("创建并开始巡检")
        assertEquals("2026-12-18", saved.task.schedule?.date)
    }

    @Test fun deniedCaptureWhileEditingWaitsForLastKeyToPersist() {
        store.save(null, prepareLocal().copy(draft = Draft()))
        open()
        shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
        tap("拍照")
        tap("冷凝压力")
        find("1")
        val gate = java.util.concurrent.CountDownLatch(1)
        MainActivity.disk.execute { gate.await(5, TimeUnit.SECONDS) }
        fun enter() {
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
        try {
            enter()
            assertTrue(ui.busy)
            activity.onRequestPermissionsResult(101, arrayOf(Manifest.permission.CAMERA),
                intArrayOf(PackageManager.PERMISSION_DENIED))
            assertEquals("1", ui.selected)
            enter()
        } finally { gate.countDown() }
        settle()
        assertEquals("11", store.load().single().draft.readings["condensingPressure"])
        assertTrue(ui.message.contains("未获授权"))
        tap("放弃本次拍摄")
        assertNull(saved.capture)
    }

    @Test fun phoneFinalCannotEnterOutboxWithCorruptedEarlierPhoto() {
        val item = prepareLocal(withPhoto = true)
        val final = item.submit(item.candidate()).copy(local = false, draft = Draft(confirmed = true))
        val prior = store.save(null, final)
        val meta = prior.photos.values.single()
        val file = store.photo(meta)
        val original = file.readBytes()
        file.writeText("damage")
        val failure = assertThrows(EvidenceFailure::class.java) { store.save(prior, prior.submit(prior.candidate())) }
        assertEquals(meta, failure.meta)
        assertEquals(prior, store.load().single())
        file.writeBytes(original)
        assertNotNull(store.save(prior, prior.submit(prior.candidate())).pending)
    }

    @Test fun wrongDeviceCanBeCancelledAndReopened() {
        store.save(null, quickTask().copy(draft = Draft()))
        open()
        press(KeyEvent.KEYCODE_BACK)
        tap("取消本机任务")
        tap("返回")
        assertEquals("quick", store.load().single().id)
        tap("取消本机任务")
        tap("确认取消")
        assertNull(activity.job)
        tap("本机巡检")
        tap("冷水机组巡检")
        press(KeyEvent.KEYCODE_ENTER)
        tap("时段")
        tap("03:00")
        tap("班次")
        tap("夜班")
        tap("执行人")
        press(KeyEvent.KEYCODE_ENTER)
        tap("返回修改")
        assertEquals(1, store.load().size)
        tap("核对建单")
        tap("创建并开始巡检")
        assertNotEquals("quick", saved.id)
        assertEquals(Draft(), saved.draft)
        assertEquals(2, store.load().size)
    }

    @Test fun pausedJobCanBrowseCompletedReportAndRecoverSameDraft() {
        fun Job.next() = submit(candidate())
        val final = prepareLocal("old").next().copy(draft = Draft(confirmed = true)).next()
        store.save(null, final)
        val active = store.save(null, prepareLocal())
        open()
        tap("暂停巡检")
        tap("返回工作台")
        tap("历史报告")
        press(KeyEvent.KEYCODE_ENTER)
        find("导出本单")
        press(KeyEvent.KEYCODE_BACK)
        press(KeyEvent.KEYCODE_BACK)
        tap("恢复当前任务")
        tap("继续巡检")
        assertEquals(active.draft, saved.draft)
        assertEquals(active.id, saved.id)
        assertEquals(final.report, store.load().single { it.id == "old" }.report)
    }

    private fun damagedReview(restart: Boolean) {
        val entered = prepareLocal(withPhoto = true)
        val review = store.save(null, entered.submit(entered.candidate()))
        val meta = entered.photos.values.single()
        open()
        if (restart) {
            val file = store.photo(meta)
            val bytes = file.readBytes()
            bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte()
            file.writeBytes(bytes)
            controller.recreate()
            settle()
        } else assertTrue(store.photo(meta).delete())
        tap("[未勾选]")
        tap("最终提交")
        assertNull(saved.finished)
        assertNull(store.load().single().report)
        assertTrue(ui.message, ui.message.contains("第 2 项") && ui.message.contains("照片 1"))
        tap("保留原单并复检")
        confirmRecheck()
        assertNotEquals(review.id, saved.id)
        assertEquals(0, saved.index)
        assertTrue(saved.photos.isEmpty() && saved.records.isEmpty())
        assertEquals(Draft(), saved.draft)
        val prior = store.load().single { it.id == review.id }
        assertEquals(review.id, saved.recheckOf)
        assertEquals("review", prior.stopped?.status)
        assertEquals(setOf(meta.photoId), prior.stopped?.damaged)
        assertEquals(review.photos, prior.photos)
        assertEquals(review.records, prior.records)
        assertNull(prior.report)
        assertFalse(prior.editable)
        controller.recreate()
        settle()
        assertEquals(0, saved.index)
        assertNotEquals(review.id, saved.id)
    }

    @Test fun missingPreviousPhotoAtFinalReviewWithoutRestart() = damagedReview(false)
    @Test fun sameNameTamperingBeforeFinalReviewOnRestart() = damagedReview(true)

    @Test fun cancelledAndAbortedAttemptsCanBeRetriedFromTheOriginalAfterRestart() {
        val draft = prepareLocal(withPhoto = true)
        val original = store.save(null, draft.submit(draft.candidate()))
        val missing = original.photos.keys.single()
        assertTrue(store.photo(original.photos.getValue(missing)).delete())
        val source = store.save(original, original.stop("前项缺图", setOf(missing)))
        open()
        repeat(3) { attempt ->
            tap("历史报告")
            tap("待复查")
            tap("开始复检")
            confirmRecheck()
            assertEquals(source.id, saved.recheckOf)
            assertEquals(listOf("chiller-pressure"), saved.task.requiredPhotoStepIds)
            assertEquals(1, store.load().count { it.active })
            assertThrows(IllegalArgumentException::class.java) { store.save(null, source.retry("duplicate")) }
            if (attempt == 2) return@repeat
            if (attempt == 1) {
                tap("现场资产码")
                type("1")
            }
            press(KeyEvent.KEYCODE_BACK)
            if (attempt == 0) {
                tap("取消本机任务")
                tap("确认取消")
            } else {
                tap("中止并保留记录")
                tap("计划或人员有误")
                tap("确认中止")
            }
            controller.recreate()
            settle()
        }
        val jobs = store.load()
        assertEquals(source, jobs.single { it.id == source.id })
        assertEquals(setOf("cancelled", "aborted", null), jobs.filter { it.recheckOf == source.id }.map { it.stopped?.status }.toSet())
    }

    @Test fun completedJobCanBeRecheckedOnlyAfterLossAndKeepsItsOriginalReport() {
        val draft = prepareLocal(withPhoto = true)
        val final = draft.submit(draft.candidate()).copy(draft = Draft(confirmed = true))
        val original = store.save(null, final.submit(final.candidate()))
        val photo = original.photos.values.single()
        val expected = original.recheck(catalog.listAssignees().last(), recheckSchedule, "B", setOf(photo.stepId))
        assertThrows(IllegalArgumentException::class.java) { store.save(null, expected) }
        open()
        tap("历史报告")
        tap("已完成")
        tap("检查缺图并复检")
        tap("确认转入复检")
        assertEquals(listOf(original), store.load())
        assertTrue(store.photo(photo).delete())
        tap("检查缺图并复检")
        confirmRecheck()
        assertEquals(expected.task, saved.task)
        assertEquals(original, store.load().single { it.id == original.id })
    }

    @Test fun legacyRecheckWithoutTargetsIsRetainedAndCannotSilentlyCompleteWithoutProof() {
        val draft = prepareLocal(withPhoto = true)
        val old = store.save(null, draft.submit(draft.candidate()))
        val photo = old.photos.values.single()
        assertTrue(store.photo(photo).delete())
        val source = store.save(old, old.stop("已交照片损坏", setOf(photo.photoId)))
        val legacy = prepareLocal("legacy").copy(recheckOf = source.id)
        val data = com.google.gson.Gson().toJson(legacy)
        val path = File(app.filesDir, "inspections/${PhotoIntegrity.sha256(legacy.id.toByteArray())}.json")
        path.writeText(PhotoIntegrity.sha256(data.toByteArray()) + "\n" + data)
        open()
        assertEquals(legacy, saved)
        assertFalse(saved.editable)
        tap("中止并保留记录")
        tap("证据需重新采集")
        tap("确认中止")
        tap("历史报告")
        tap("待复查")
        tap("开始复检")
        confirmRecheck()
        assertEquals(listOf("chiller-pressure"), saved.task.requiredPhotoStepIds)
        assertEquals(legacy.draft, store.load().single { it.id == legacy.id }.draft)
        // Older releases could also close a reinspection without replacing the lost photo.
        val review = legacy.copy(recheckOf = null).submit(legacy.candidate()).copy(draft = Draft(confirmed = true))
        val done = review.submit(review.candidate())
        val legacyReport = done.copy(recheckOf = source.id, report = done.report?.copy(recheckOf = source.id))
        legacyReport.checkShape()
        assertEquals(setOf(photo.stepId), store.recheckSteps(source, listOf(source, legacyReport)))
        // Even an intact legacy photo cannot prove what the old checklist required.
        val photographed = prepareLocal("old-with-photo", withPhoto = true)
        val checked = photographed.submit(photographed.candidate()).copy(draft = Draft(confirmed = true))
        val completed = checked.submit(checked.candidate())
        val oldDone = completed.copy(recheckOf = source.id, report = completed.report?.copy(recheckOf = source.id))
        oldDone.checkShape()
        assertTrue(store.missingSubmitted(oldDone).isEmpty())
        assertEquals(setOf(photo.stepId), store.recheckSteps(source, listOf(source, oldDone)))
    }

    @Test fun interruptedKeyCannotConfirmAbortAfterLosingForeground() {
        val active = store.save(null, prepareLocal())
        open()
        press(KeyEvent.KEYCODE_BACK)
        tap("中止并保留记录")
        tap("现场条件不允许")
        find("确认中止")
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        controller.pause().stop().restart().start().resume()
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        settle()
        assertEquals(active, store.load().single())
        assertEquals(active, saved)
        tap("确认中止")
        assertNull(activity.job)
        assertEquals("aborted", store.load().single().stopped?.status)
    }

    @Test fun interruptedButtonBroadcastCannotConfirmAbortAfterSleep() {
        val active = store.save(null, prepareLocal())
        open()
        press(KeyEvent.KEYCODE_BACK)
        tap("中止并保留记录")
        tap("现场条件不允许")
        find("确认中止")
        loop.idleFor(java.time.Duration.ofMillis(500))
        controller.windowFocusChanged(true)
        fun send(action: String) {
            activity.sendBroadcast(android.content.Intent(action))
            settle()
        }
        val down = "com.android.action.ACTION_SPRITE_BUTTON_DOWN"
        val up = "com.android.action.ACTION_SPRITE_BUTTON_UP"
        val click = "com.rokid.glass3.action.button.CLICK"
        send(down)
        controller.pause().stop().restart().start().resume().windowFocusChanged(true)
        send(up)
        send(click)
        assertEquals(active, store.load().single())
        assertEquals(active, saved)
        send(down)
        send(up)
        send(click)
        assertNull(activity.job)
        assertEquals("aborted", store.load().single().stopped?.status)
    }

    @Test fun corruptNeighbourStillAllowsNewPhotoOnIntactActiveJob() {
        store.save(null, prepareLocal())
        val broken = File(app.filesDir, "inspections/broken.json").apply { writeText("unreadable") }
        open()
        picture()
        tap("完成本项")
        assertEquals(2, saved.index)
        assertTrue(store.damaged(saved).isEmpty())
        assertEquals("unreadable", broken.readText())
    }

    @Test fun oldPhotoIdCannotBeClaimedByAnActiveRecheck() {
        val source = prepareLocal(withPhoto = true)
        val old = store.save(null, source.submit(source.candidate()))
        val meta = source.photos.values.single()
        val original = store.photo(meta).readBytes()
        store.photo(meta).delete()
        val review = store.save(old, old.stop("前项损坏", setOf(meta.photoId)))
        val child = store.save(null, review.retry("child"))
        val first = child.copy(draft = Draft(assetCode = child.task.asset.code, confirmed = true))
        val current = store.save(child, first.submit(first.candidate()))
        // Even a repeated request identifier must not adopt the original evidence.
        val token = meta.photoId.removePrefix("photo-")
        val collision = runCatching {
            val capturing = store.save(current, current.copy(capture = token))
            store.photo(meta).writeBytes(original)
            store.save(capturing, capturing.copy(capture = null, photos = source.photos))
        }
        assertTrue("A recheck claimed evidence from the original", collision.isFailure)
        val jobs = store.load()
        assertEquals(2, jobs.size)
        assertEquals(review, jobs.single { !it.active })
        assertTrue(jobs.single { it.active }.photos.isEmpty())
    }

    @Test fun latePhotoCannotReplaceAnotherOutstandingCaptureInTheStore() {
        val item = prepareLocal(withPhoto = true)
        val pending = store.save(null, item.copy(photos = emptyMap(), capture = uuid()))
        assertThrows(IllegalArgumentException::class.java) {
            store.save(pending, pending.copy(capture = null, photos = item.photos))
        }
        assertEquals(pending, store.load().single())
    }

    @Test fun changedPhotoCannotBeLinkedAfterCallbackVerification() {
        val item = prepareLocal(withPhoto = true)
        val meta = item.photos.values.single()
        val pending = store.save(null, item.copy(photos = emptyMap(), capture = meta.photoId.removePrefix("photo-")))
        val file = store.photo(meta)
        val original = file.readBytes()
        file.writeBytes(original.reversedArray())
        assertThrows(IllegalArgumentException::class.java) {
            store.save(pending, pending.copy(capture = null, photos = item.photos))
        }
        assertEquals(pending, store.load().single())
        file.writeBytes(original)
        assertEquals(item.photos, store.save(pending, pending.copy(capture = null, photos = item.photos)).photos)
    }

    @Test fun abortKeepsSnapshotRejectsLateCaptureAndSurvivesWriteFailure() {
        val original = store.save(null, prepareLocal(withPhoto = true))
        open()
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val shot = java.util.concurrent.CountDownLatch(1)
        lateinit var late: (Boolean) -> Unit
        activity.camera = Camera { path, done ->
            File("../../protocol/photo-0001.png").copyTo(path)
            late = done
            shot.countDown()
        }
        tap("拍照")
        assertTrue(shot.await(5, TimeUnit.SECONDS))
        press(KeyEvent.KEYCODE_BACK)
        tap("中止并保留记录")
        tap("选错设备")
        val root = File(app.filesDir, "inspections")
        val intact = File(app.filesDir, "held")
        assertTrue(root.renameTo(intact))
        root.writeText("storage unavailable")
        tap("确认中止")
        assertTrue(ui.message.contains("失败"))
        assertEquals(original.id, saved.id)
        assertTrue(root.delete() && intact.renameTo(root))
        tap("确认中止")
        assertNull(activity.job)
        late(true)
        settle()
        controller.recreate()
        settle()
        assertNull(activity.job)
        val retained = store.load().single()
        assertEquals(original.photos, retained.photos)
        assertEquals(original.records, retained.records)
        assertEquals(original.draft, retained.draft)
        assertTrue(store.damaged(retained).isEmpty())
        assertFalse(retained.editable)
        assertNull(retained.finished)
        assertNull(retained.report)
        tap("历史报告")
        find("中止")
    }

    @Test fun editingWhileDiskIsSlowNeverLosesAKeyOrExecutesASubmit() {
        store.save(null, quickTask().copy(draft = Draft()))
        open()
        tap("现场资产码")
        find("1")
        // Measure menu direction before blocking disk. A swipe from 1 to 2 was
        // RIGHT in 0.2.0. The new code menu also supports the reverse ordering.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        val toTwo = if (ui.selected == "2") KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        val gate = java.util.concurrent.CountDownLatch(1)
        MainActivity.disk.execute { gate.await(5, TimeUnit.SECONDS) }
        fun key(code: Int) {
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        try {
            key(KeyEvent.KEYCODE_ENTER)
            assertTrue(ui.busy)
            key(toTwo)
            assertEquals("2", ui.selected)
            key(KeyEvent.KEYCODE_ENTER)
            key(KeyEvent.KEYCODE_ENTER)
            key(KeyEvent.KEYCODE_BACK)
        } finally { gate.countDown() }
        settle()
        assertEquals("122", saved.draft.assetCode)
        assertEquals(0, saved.index)
        assertTrue(saved.records.isEmpty())
        controller.pause().stop().restart().start().resume()
        controller.recreate()
        settle()
        assertEquals("122", saved.draft.assetCode)
    }

    @Test fun stoppingIsUnavailableForPhoneDraftAckAndTerminalOrClosedLocalJob() {
        val phone = quickTask().copy(local = false)
        val pending = phone.submit(phone.candidate())
        val last = prepareLocal().let { it.submit(it.candidate()) }.copy(local = false, draft = Draft(confirmed = true))
        val terminal = last.submit(last.candidate()).let {
            it.acknowledge(StepAckPayload(it.current!!.id, it.index + 1, true, requestId = it.pending!!.requestId))
        }
        assertTrue(terminal.waitingTerminal)
        for (job in listOf(phone, pending, terminal, quickTask().stop("选错设备"))) {
            assertFalse(job.canStop)
            assertThrows(IllegalArgumentException::class.java) { job.stop("拒绝旁路") }
        }
        store.save(null, pending)
        open()
        repeat(8) {
            assertFalse(ui.selected.contains("取消") || ui.selected.contains("中止"))
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
        }
        assertEquals(pending.pending, store.load().single().pending)
    }

    @Test fun v020SnapshotsAreStillReadableIncludingInterruptedActiveJobAndImmutableReport() {
        val item = prepareLocal("archived", true)
        val last = item.submit(item.candidate()).copy(draft = Draft(confirmed = true))
        val finished = last.submit(last.candidate())
        val paused = prepareLocal().copy(paused = true, serial = 8)
        val root = File(app.filesDir, "inspections").apply { mkdirs() }
        fun old(job: Job): File {
            val json = com.google.gson.Gson().toJson(job)
            assertFalse(json.contains("\"recheckOf\"") || json.contains("\"stopped\""))
            return File(root, PhotoIntegrity.sha256(job.id.toByteArray()) + ".json").apply {
                writeText(PhotoIntegrity.sha256(json.toByteArray()) + "\n" + json)
            }
        }
        val file = old(finished)
        val original = file.readBytes()
        old(paused)
        open()
        assertEquals(paused, saved)
        tap("继续巡检")
        assertEquals(9L, saved.serial)
        tap("暂停巡检")
        tap("中止并保留记录")
        tap("计划或人员有误")
        tap("确认中止")
        assertNull(activity.job)
        val closed = store.load().single { it.id == paused.id }
        assertEquals("aborted", closed.stopped?.status)
        assertEquals("计划或人员有误", closed.stopped?.reason)
        assertTrue(java.time.OffsetDateTime.parse(closed.stopped!!.at).year > 2020)
        assertFalse(closed.active)
        assertThrows(IllegalArgumentException::class.java) { store.save(closed, closed.copy(stopped = null)) }
        assertThrows(IllegalArgumentException::class.java) { store.save(paused, paused) }
        assertThrows(IllegalArgumentException::class.java) { store.save(null, quickTask(paused.id)) }
        assertArrayEquals(original, file.readBytes())
        assertEquals(finished, store.load().single { it.id == finished.id })
        EvidenceArchive.write(finished.report!!, java.io.ByteArrayOutputStream(), store::photo)
    }

    @Test fun failedRecheckCreationCanResumeFromHistoryWithNewEvidenceAndExactlyOneLink() {
        val before = prepareLocal(withPhoto = true)
        val interrupted = store.save(null, before.submit(before.candidate()))
        val original = interrupted.photos.values.single()
        assertTrue(store.photo(original).delete())
        val archived = store.save(interrupted, interrupted.stop("照片缺失", setOf(original.photoId)))
        assertFalse(archived.active)
        assertEquals("review", archived.stopped?.status)
        assertThrows(IllegalArgumentException::class.java) {
            store.save(null, archived.retry("invalid").copy(draft = Draft(confirmed = true)))
        }
        open()
        tap("历史报告")
        tap("待复查")
        tap("开始复检")
        confirmRecheck()
        assertEquals(archived.id, saved.recheckOf)
        assertEquals(1, store.load().count { it.active })
        tap("完成本项")
        assertEquals(0, saved.index)
        tap("现场资产码")
        type(saved.task.asset.code)
        tap("[未勾选]")
        tap("完成本项")
        tap("冷凝压力")
        type("901")
        result("正常")
        tap("完成本项")
        assertEquals(1, saved.index)
        assertTrue(ui.message.contains("照片"))
        picture()
        tap("完成本项")
        tap("[未勾选]")
        tap("最终提交")
        val report = checkNotNull(saved.report)
        assertEquals(archived.id, report.recheckOf)
        assertEquals(listOf("chiller-pressure"), report.requiredPhotoStepIds)
        assertEquals(catalog.listAssignees().last(), report.assignee)
        assertEquals(recheckSchedule, report.schedule)
        assertEquals("901", report.steps[1].completion!!.readings.values.single())
        assertNotEquals(original.photoId, report.steps[1].photos.single().photoId)
        assertEquals(archived, store.load().single { it.id == archived.id })
        assertThrows(IllegalArgumentException::class.java) { store.save(null, archived.retry("duplicate")) }
        assertEquals(1, store.load().count { it.finished != null })
    }

    @Test fun damagedCurrentPhotoCanBeReplacedButNeverSubmittedOrCountedAsHistory() {
        val active = store.save(null, prepareLocal(withPhoto = true))
        val old = active.photos.values.single()
        store.photo(old).appendText("tamper")
        open()
        tap("完成本项")
        assertEquals(1, saved.index)
        assertTrue(ui.message.contains("照片 1"))
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        activity.camera = Camera { path, callback ->
            File("../../protocol/photo-0001.png").copyTo(path)
            callback(true)
        }
        tap("照片 1")
        tap("重拍替换")
        tap("确认放弃")
        for (i in 1..200) {
            Thread.sleep(10)
            settle()
            if (saved.capture == null) break
        }
        assertNull(saved.capture)
        val replacement = saved.currentPhotos.single()
        assertNotEquals(old.photoId, replacement.photoId)
        tap("完成本项")
        assertEquals(listOf(replacement.photoId), saved.records[replacement.stepId]?.photoIds)
        assertTrue(store.damaged(saved).isEmpty())
    }

    @Test fun doubleTapAcrossConfirmationAndSleepDuringSlowWriteCannotSubmitOrDropInput() {
        store.save(null, quickTask().copy(draft = Draft()))
        open()
        press(KeyEvent.KEYCODE_BACK)
        tap("取消本机任务")
        press(KeyEvent.KEYCODE_ENTER)
        assertTrue(saved.active)
        tap("返回当前项")
        tap("现场资产码")
        find("7")
        val gate = java.util.concurrent.CountDownLatch(1)
        MainActivity.disk.execute { gate.await(8, TimeUnit.SECONDS) }
        try {
            repeat(3) {
                activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
            controller.pause().stop()
        } finally { gate.countDown() }
        controller.restart().start().resume()
        settle()
        controller.recreate()
        settle()
        assertEquals("777", saved.draft.assetCode)
        assertFalse(saved.draft.confirmed)
        assertEquals(0, saved.index)
    }

    @Test fun reviewingAnEarlierDamagedPhotoCanStartRecheckWithoutAttemptingSubmission() {
        val entered = prepareLocal(withPhoto = true)
        val review = store.save(null, entered.submit(entered.candidate()))
        open()
        store.photo(entered.photos.values.single()).appendText("tampered")
        tap("逐项复核")
        tap("下一项")
        tap("查看照片")
        assertTrue(ui.message, ui.message.contains("第 2 项") && ui.message.contains("照片 1"))
        tap("保留原单并复检")
        confirmRecheck()
        assertEquals(review.id, saved.recheckOf)
        assertEquals(0, saved.index)
        assertFalse(saved.draft.confirmed)
        assertNull(store.load().single { it.id == review.id }.report)
    }

    @Test fun decimalEditorPreservesExponentPlusAndSpacesAndClearsHiddenTime() {
        store.save(null, prepareLocal().copy(draft = Draft()))
        open()
        tap("冷凝压力")
        type("1e2")
        assertEquals("1e2", store.load().single().draft.readings["condensingPressure"])
        tap("冷凝压力")
        tap("清空输入")
        tap("空格")
        "+12.50".forEach { tap(it.toString()) }
        tap("空格")
        tap("确认输入")
        result("异常")
        tap("故障时间")
        type("03:12")
        assertEquals("03:12", saved.draft.faultTime)
        result("正常")
        assertNull(store.load().single().draft.faultTime)
        tap("完成本项")
        val item = store.load().single().records.getValue("chiller-pressure")
        assertEquals(" +12.50 ", item.readings["condensingPressure"])
        assertNull(item.faultTime)
    }

    @Test fun offlineChillerUsingOnlyTempleKeysAndRestart() {
        open()
        assertEquals("本机巡检", ui.selected)
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("设备检查", ui.selected)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        tap("本机巡检")
        tap("冷水机组巡检")
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        tap("时段")
        tap("03:00")
        tap("班次")
        tap("夜班")
        tap("执行人")
        press(KeyEvent.KEYCODE_ENTER)
        tap("创建并开始巡检")
        assertEquals("03:00", saved.task.schedule?.timeSlot)
        assertEquals(java.time.LocalDate.now().toString(), saved.task.schedule?.date)
        tap("现场资产码")
        type("1")
        tap("完成本项")
        assertTrue(ui.message.contains("资产码"))
        tap("现场资产码")
        tap("退格")
        type(saved.task.asset.code)
        tap("完成本项")
        assertEquals(0, saved.index)
        tap("[未勾选]")
        assertTrue(saved.draft.confirmed)
        tap("完成本项")
        repeat(2) { result("正常"); tap("完成本项") }
        tap("冷凝压力")
        type("958")
        result("正常")
        tap("完成本项")
        assertEquals(3, saved.index)
        result("异常")
        tap("完成本项")
        assertEquals(3, saved.index)
        note()
        tap("故障时间")
        type("03:12")
        picture()
        tap("照片 1")
        tap("查看照片")
        press(KeyEvent.KEYCODE_BACK)
        press(KeyEvent.KEYCODE_BACK)
        tap("暂停巡检")
        repeat(2) {
            controller.recreate()
            settle()
            assertTrue(saved.paused)
            assertEquals("03:12", saved.draft.faultTime)
            assertEquals("958", saved.draft.readings["value-1"])
        }
        tap("继续巡检")
        tap("完成本项")
        assertEquals(4, saved.index)
        repeat(6) {
            val step = checkNotNull(saved.current)
            step.fields.forEach { field ->
                tap(field.label)
                type(when {
                    field.min != null && field.max != null -> ((field.min!! + field.max!!) / 2).toString()
                    field.min != null -> (field.min!! + 1).toString()
                    field.max != null -> (field.max!! - 1).toString()
                    else -> "-1.25"
                })
            }
            result("正常")
            tap("完成本项")
            assertEquals(ui.message, 5 + it, saved.index)
        }
        tap("逐项复核")
        repeat(3) { tap("下一项") }
        tap("查看完整记录")
        press(KeyEvent.KEYCODE_BACK)
        tap("查看照片")
        press(KeyEvent.KEYCODE_BACK)
        press(KeyEvent.KEYCODE_BACK)
        tap("最终提交")
        assertNull(saved.finished)
        tap("[未勾选]")
        tap("最终提交")
        val final = checkNotNull(saved.report)
        assertEquals("completed", final.status)
        assertEquals(1, final.abnormalStepCount)
        assertEquals("超出标准A", final.steps[3].completion?.note)
        assertEquals("03:12", final.steps[3].completion?.faultTime)
        assertEquals("958", final.steps[3].completion?.readings?.get("value-1"))
        assertTrue(final.steps.all { it.completion?.confirmed == true })
        val archive = File("build/verification/synthetic.zip").apply { parentFile!!.mkdirs() }
        EvidenceArchive.write(final, archive.outputStream(), store::photo)
        assertEquals(final, store.load().single().report)
        controller.recreate()
        settle()
        tap("历史报告")
        press(KeyEvent.KEYCODE_ENTER)
        tap("导出本单")
        tap("取消")
        assertEquals(final, store.load().single().report)
        press(KeyEvent.KEYCODE_BACK)
        press(KeyEvent.KEYCODE_BACK)
        tap("本机巡检")
        tap("冷水机组巡检")
        press(KeyEvent.KEYCODE_ENTER)
        tap("时段")
        tap("03:00")
        tap("班次")
        tap("夜班")
        tap("执行人")
        press(KeyEvent.KEYCODE_ENTER)
        tap("创建并开始巡检")
        assertNotEquals(final.taskId, saved.id)
        assertEquals(Draft(), saved.draft)
        assertTrue(saved.photos.isEmpty())
        assertEquals(final, store.load().single { it.id == final.taskId }.report)
    }

    private fun finishRemaining() {
        while (saved.current?.type == "photo_check") {
            val before = saved.index
            result("待机")
            tap("说明")
            tap("常用短语")
            tap("备用设备")
            tap("确认输入")
            tap("完成本项")
            assertEquals(ui.message, before + 1, saved.index)
        }
        tap("[未勾选]")
        tap("最终提交")
        val report = checkNotNull(store.load().single().report)
        assertEquals("completed", report.status)
        assertTrue(report.standbyStepCount > 0)
        assertEquals(report.standbyStepCount + report.abnormalStepCount + report.notApplicableStepCount, report.flaggedStepCount)
    }

    @Test fun dieselManualAndNoElectricalNotApplicable() {
        start("diesel")
        tap("控制方式")
        tap("手动")
        tap("检查结果")
        val labels = mutableSetOf<String>()
        repeat(6) { labels += ui.selected; press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        assertEquals(setOf("正常","异常","关机","待机"), labels)
        tap("正常")
        tap("完成本项")
        assertEquals(1, saved.index)
        result("异常")
        note()
        tap("完成本项")
        assertEquals("手动", saved.records["diesel-01"]?.readings?.get("value-1"))
        finishRemaining()
    }

    @Test fun ahuFreeTextPersistsDuringEditingAndBack() {
        start("ahu")
        result("正常")
        tap("完成本项")
        tap("运行模式")
        tap("常用短语")
        tap("送风")
        tap("ABC")
        tap("X")
        controller.recreate()
        settle()
        assertEquals("送风X", saved.draft.readings["value-1"])
        tap("运行模式")
        press(KeyEvent.KEYCODE_BACK)
        assertFalse(activity.isFinishing)
        result("不涉及")
        note()
        tap("完成本项")
        assertEquals("送风X", saved.records["ahu-02"]?.readings?.get("value-1"))
        finishRemaining()
    }

    @Test fun pumpDoubleFieldPermissionDenialAndOptionalPhotoCancellation() {
        start("pump")
        repeat(3) { result("正常"); tap("完成本项") }
        tap("冷冻泵功率")
        type("+2.5")
        result("正常")
        tap("完成本项")
        assertEquals(4, saved.index)
        tap("冷却泵功率")
        type("3")
        shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
        tap("拍照")
        activity.onRequestPermissionsResult(101, arrayOf(Manifest.permission.CAMERA), intArrayOf(PackageManager.PERMISSION_DENIED))
        tap("完成本项")
        assertEquals(4, saved.index)
        tap("放弃本次")
        tap("完成本项")
        assertEquals(listOf("+2.5", "3"), saved.records["pump-04"]?.readings?.values?.toList())
        finishRemaining()
    }

    @Test fun cabinetMustCaptureAndDamagedEvidenceCannotBeExported() {
        val template = com.google.gson.JsonParser.parseString(File("../../seed/inspection-template.json").readText()).asJsonObject
        val seed = com.google.gson.JsonParser.parseString(File("../../seed/assets.json").readText()).asJsonObject
        val dispatch = ProtocolEnvelope("task.dispatch", sentAt = now(), payload = com.google.gson.JsonObject().apply {
            add("template", template)
            add("steps", template["steps"])
            add("assignee", seed.getAsJsonArray("assignees")[0])
            add("asset", seed.getAsJsonArray("assets")[0])
        })
        val task = ProtocolCodec.payload(dispatch, TaskDispatchPayload::class.java) as TaskDispatchPayload
        store.save(null, Job("cabinet", task, true))
        open()
        tap("现场资产码")
        type("ASSET-A03")
        tap("[未勾选]")
        tap("完成本项")
        repeat(3) {
            result("正常")
            tap("完成本项")
            assertEquals(it + 1, saved.index)
            assertTrue(ui.message.contains("照片"))
            picture()
            tap("完成本项")
        }
        tap("[未勾选]")
        tap("最终提交")
        val report = checkNotNull(saved.report)
        assertEquals(3, report.steps.flatMap { it.photos }.size)
        val meta = report.steps[1].photos.single()
        store.photo(meta).delete()
        assertThrows(IllegalStateException::class.java) {
            EvidenceArchive.write(report, java.io.ByteArrayOutputStream(), store::photo)
        }
        assertEquals(setOf(meta.photoId), store.damaged(saved))
    }

    @Test fun corruptNeighbourDoesNotHideHealthyWorkOrAllowReplacingUnidentifiedData() {
        start("diesel")
        val before = saved
        val broken = File(app.filesDir, "inspections/broken.json").apply { writeText("bad") }
        controller.recreate()
        settle()
        assertEquals(before, activity.job)
        assertTrue(ui.message.contains("损坏"))
        tap("控制方式")
        tap("自动")
        result("正常")
        tap("完成本项")
        assertEquals(2, saved.index)
        assertEquals("bad", broken.readText())
        val valid = File(app.filesDir, "inspections").listFiles()!!.single { it != broken }
        valid.writeText("unreadable")
        controller.recreate()
        settle()
        assertNull(activity.job)
        assertEquals("重新读取", ui.selected)
        assertThrows(IllegalArgumentException::class.java) { store.save(null, before.copy(id = "other")) }
        assertEquals("unreadable", valid.readText())
    }

    @Test fun phoneFormHasReconnectBeforeAnyStepAckAndCanTypeChineseAssetCode() {
        val original = ProtocolCodec.decode(File("../../protocol/task-dispatch.example.json").readText())
        val task = ProtocolCodec.payload(original, TaskDispatchPayload::class.java) as TaskDispatchPayload
        val custom = task.copy(asset = task.asset.copy(code = "机-01"))
        store.save(null, Job("zh", custom, local = false, started = true))
        open()
        find("重连手机")
        tap("现场资产码")
        tap("中文")
        tap("J")
        for (i in 1..40) {
            if ("机" in ui.selected) break
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
        }
        assertTrue(ui.selected.contains("机"))
        press(KeyEvent.KEYCODE_ENTER)
        tap("机")
        type("-01")
        assertEquals("机-01", saved.draft.assetCode)
        tap("[未勾选]")
        tap("完成本项")
        assertEquals("机-01", saved.pending?.assetCode)
    }

    @Test fun saveFailureCannotPauseOrAdvance() {
        start("diesel")
        val base = File(app.filesDir, "inspections")
        val old = File(app.filesDir, "protected-copy")
        assertTrue(base.renameTo(old))
        base.writeText("simulate unavailable storage")
        tap("暂停巡检")
        assertTrue(ui.message.contains("失败"))
        assertFalse(saved.paused)
        assertTrue(base.delete())
        assertTrue(old.renameTo(base))
        tap("暂停巡检")
        assertTrue(store.load().single().paused)
    }

    @Test
    @Config(shadows = [ConnectedService::class], instrumentedPackages = ["com.rokid.security.glass3.open.sdk"])
    fun missingPhoneOriginalIsReplayedAndLaterLocalLossDoesNotLockTheWorkstation() {
        val outbound = store.save(null, pendingPhoneReport())
        val meta = outbound.photos.values.single()
        val frozen = checkNotNull(outbound.pending)
        open()
        val channel = activity.connection()
        val messages = ConnectedService.sent
        messages.clear()
        val request = PhotoAckPayload(meta.photoId, false, retryable = true, requestOriginal = true)
        channel.onPhotoAck("other", request)
        channel.onPhotoAck(saved.id, request.copy(photoId = "other"))
        channel.onPhotoAck(saved.id, request.copy(requestOriginal = false))
        settle()
        assertTrue(messages.isEmpty())
        repeat(2) { channel.onPhotoAck(saved.id, request) }
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (messages.isEmpty() && System.nanoTime() < until) {
            Thread.sleep(5)
            settle()
        }
        val upload = messages.single().first
        assertEquals("photo.upload", upload.type)
        assertEquals(saved.id, upload.taskId)
        assertEquals(meta, ProtocolCodec.payload(upload, PhotoUploadPayload::class.java))
        val accepted = PhotoAckPayload(meta.photoId, true)
        channel.onPhotoAck("other", accepted)
        channel.onPhotoAck(saved.id, accepted.copy(photoId = "other"))
        settle()
        assertEquals(1, messages.size)
        repeat(2) { channel.onPhotoAck(saved.id, accepted) }
        settle()
        assertEquals(listOf("photo.upload", "step.complete"), messages.map { it.first.type })
        assertEquals(frozen, ProtocolCodec.payload(messages.last().first, StepCompletePayload::class.java))
        assertEquals(outbound, saved)
        channel.onStepAck(saved.id, StepAckPayload(frozen.expectedStepId, frozen.revision, true, requestId = frozen.requestId))
        settle()
        assertTrue(saved.waitingTerminal)
        assertTrue(store.photo(meta).delete())
        channel.onTaskComplete(saved.id, TaskCompletePayload(true))
        settle()
        assertFalse(saved.active)
        assertEquals(setOf(meta.photoId), saved.missingOnReceipt)
        assertTrue(ui.message.contains("缺失"))
        val options = mutableSetOf<String>()
        repeat(8) { options += ui.selected; press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        assertTrue("查看缺图清单" in options)
        assertFalse(options.any { it.contains("导出") })
        tap("返回主页")
        assertNull(activity.job)
        controller.recreate()
        settle()
        assertNull(activity.job)
        find("本机巡检")
    }

    @Test
    @Config(shadows = [ConnectedService::class], instrumentedPackages = ["com.rokid.security.glass3.open.sdk"])
    fun terminalLossResendsOnlyOriginalStepOnSameSessionUntilConfirmed() {
        ConnectedService.sent.clear()
        val envelope = ProtocolCodec.decode(File("../../protocol/task-dispatch.example.json").readText())
        val task = ProtocolCodec.payload(envelope, TaskDispatchPayload::class.java) as TaskDispatchPayload
        var state = Job("online", task, local = false, started = true)
        for (draft in listOf(Draft(assetCode = task.asset.code, confirmed = true),
            Draft("normal", mapOf("condensingPressure" to "900")), Draft(confirmed = true))) {
            val ready = state.copy(draft = draft)
            val message = ready.candidate()
            state = ready.submit(message).acknowledge(StepAckPayload(message.expectedStepId,
                message.revision, true, requestId = message.requestId))
        }
        assertTrue(state.waitingTerminal)
        store.save(null, state)
        open()
        val channel = activity.connection()
        val expected = state.recovery
        repeat(2) {
            loop.idleFor(java.time.Duration.ofSeconds(8))
            settle()
            assertNull(saved.report)
            assertSame(channel, activity.connection())
            assertTrue(ConnectedService.sent.size >= it + 1)
        }
        ConnectedService.sent.forEach { (message, target) ->
            assertEquals("SecurityPhone", target)
            assertEquals("step.complete", message.type)
            assertEquals("online", message.taskId)
            assertEquals(expected, ProtocolCodec.payload(message, StepCompletePayload::class.java))
        }
        channel.onTaskComplete("other", TaskCompletePayload(true))
        settle()
        assertTrue(saved.waitingTerminal)
        channel.onTaskComplete(saved.id, TaskCompletePayload(true))
        settle()
        val count = ConnectedService.sent.size
        val final = checkNotNull(saved.report)
        channel.onTaskComplete(saved.id, TaskCompletePayload(true))
        loop.idleFor(java.time.Duration.ofMinutes(1))
        settle()
        assertEquals(count, ConnectedService.sent.size)
        assertEquals(final, store.load().single().report)
    }

    @Test fun pendingPhoneSubmissionLocksUiOnTimeoutAndRecreation() {
        val task = catalog.loadTask(taskId = "waiting", schedule = InspectionSchedule("2026-12-18", "03:00", "夜班"))
        val entry = Job("waiting", task, local = false, started = true, draft = Draft(assetCode = task.asset.code, confirmed = true))
        val outbound = entry.submit(entry.candidate())
        store.save(null, outbound)
        open()
        loop.idleFor(java.time.Duration.ofSeconds(9))
        assertTrue(ui.message.contains("待确认"))
        val choices = mutableSetOf<String>()
        repeat(6) { choices += ui.selected; press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        assertFalse(choices.any { it.contains("完成本项") || it.contains("拍照") })
        tap("重试原记录")
        controller.recreate()
        settle()
        assertEquals(outbound.pending, saved.pending)
        val channel = activity.connection()
        val old = checkNotNull(saved.pending)
        fun ack(item: StepCompletePayload, ok: Boolean) {
            channel.onStepAck(saved.id, StepAckPayload(item.expectedStepId, item.revision, ok,
                "请再次检查", item.requestId))
            settle()
        }
        repeat(2) {
            ack(checkNotNull(saved.pending), false)
            assertTrue(ui.message.contains("再次检查"))
            tap("完成本项")
            assertNotNull(saved.pending)
        }
        ack(old, true)
        assertEquals(0, saved.index)
        val current = checkNotNull(saved.pending)
        ack(current, true)
        assertEquals(1, saved.index)
        assertEquals(current, store.load().single().records[current.expectedStepId])
    }

    private fun pendingPhoneReport(): Job {
        val draft = prepareLocal(withPhoto = true)
        val final = draft.submit(draft.candidate()).copy(local = false, draft = Draft(confirmed = true))
        return final.submit(final.candidate())
    }

    @Test fun pairedReturnRetainsTheOriginalAndAdmitsOnlyTheNamedReinspection() {
        val pending = pendingPhoneReport()
        val sent = checkNotNull(pending.pending)
        val prior = store.save(null, pending.acknowledge(StepAckPayload(sent.expectedStepId, sent.revision, true,
            requestId = sent.requestId)))
        assertTrue(prior.waitingTerminal)
        val meta = prior.photos.values.single()
        assertTrue(store.photo(meta).delete())
        open()
        val channel = activity.connection()
        val replacement = prior.task.copy(recheckOf = prior.id, requiredPhotoStepIds = listOf(meta.stepId))
        val expected = ProtocolCodec.dispatch("again", replacement, now())
        // The new dispatch may arrive first. It cannot unilaterally stop the old task.
        channel.onDispatch(expected)
        settle()
        assertEquals(prior, saved)
        val decision = TaskAckPayload(true, "证据缺失，已创建关联复检", replacementTaskId = "again")
        channel.onTaskReturn(prior.id, decision)
        channel.onDispatch(ProtocolCodec.dispatch("other", replacement, now()))
        channel.onDispatch(ProtocolCodec.dispatch("again", replacement.copy(recheckOf = "foreign"), now()))
        channel.onDispatch(ProtocolCodec.dispatch("again", prior.task, now()))
        settle()
        assertNull(activity.job)
        val retained = store.load().single()
        assertEquals("returned", retained.stopped?.status)
        assertEquals(decision.reason, retained.stopped?.reason)
        assertEquals(prior.records, retained.records)
        assertEquals(prior.photos, retained.photos)
        assertNull(retained.report)
        assertSame(channel, activity.connection())
        channel.onTaskReturn(prior.id, decision)
        channel.onDispatch(expected)
        channel.onTaskComplete(prior.id, TaskCompletePayload(true))
        settle()
        assertEquals("again", saved.id)
        assertEquals(replacement, saved.task)
        assertFalse(saved.started)
        controller.recreate()
        settle()
        assertEquals(replacement, saved.task)
        assertEquals(retained, store.load().single { it.id == prior.id })
    }

    @Test fun leavingReplacementReceptionAllowsOrdinaryDispatchAgain() {
        val prior = store.save(null, pendingPhoneReport())
        open()
        val channel = activity.connection()
        channel.onTaskReturn(prior.id, TaskAckPayload(true, "待补证", replacementTaskId = "again"))
        settle()
        tap("返回")
        tap("接收手机任务")
        activity.accept(ProtocolCodec.dispatch("next", prior.task, now()))
        settle()
        assertEquals("next", saved.id)
        assertFalse(saved.started)
    }

    @Test fun phoneReturnArchivesPendingDraftAndIgnoresLateAcknowledgement() {
        val initial = quickTask().copy(local = false)
        val outbound = store.save(null, initial.submit(initial.candidate()))
        open()
        val channel = activity.connection()
        channel.onTaskReturn(outbound.id, TaskAckPayload(true, "巡检对象选错"))
        settle()
        assertNull(activity.job)
        val returned = store.load().single()
        assertEquals("returned", returned.stopped?.status)
        assertEquals(outbound.pending, returned.pending)
        val sent = checkNotNull(outbound.pending)
        channel.onStepAck(outbound.id, StepAckPayload(sent.expectedStepId, sent.revision, true, requestId = sent.requestId))
        loop.idleFor(java.time.Duration.ofSeconds(12))
        settle()
        controller.recreate()
        settle()
        assertNull(activity.job)
        assertEquals(returned, store.load().single())
        tap("历史报告")
        tap("已退回")
        find("查看退单信息")
        tap("查看未提交草稿")
    }

    @Test fun unsolicitedDispatchNeverReplacesLocalTaskAndHeartbeatsKeepValidation() {
        start("diesel")
        tap("完成本项")
        val message = ui.message
        val before = saved
        val incoming = ProtocolCodec.decode(File("../../protocol/task-dispatch.example.json").readText())
        activity.accept(incoming)
        loop.idleFor(java.time.Duration.ofSeconds(60))
        assertEquals(before, store.load().single())
        assertEquals(message, ui.message)
        assertFalse(message.isEmpty())
    }

    @Test fun interruptedCameraHasExplicitRetryAndCannotSubmitWithPendingOptionalEvidence() {
        start("diesel")
        tap("控制方式")
        tap("自动")
        result("正常")
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        activity.camera = Camera { _, _ -> }
        tap("拍照")
        val token = saved.capture
        assertNotNull(token)
        tap("完成本项")
        assertEquals(1, saved.index)
        controller.pause().stop().restart().start().resume()
        settle()
        assertEquals(token, saved.capture)
        tap("重拍未完成照片")
        assertNotEquals(token, saved.capture)
        tap("放弃本次")
        tap("完成本项")
        assertEquals(2, saved.index)
    }
}

/** Test-only Binder stand-ins. Record the encoded control messages without generating any ACKs. */
@Implements(value = GlassSdk::class, isInAndroidSdk = false)
class ConnectedService {
    companion object {
        val sent = mutableListOf<Pair<ProtocolEnvelope, String>>()

        @JvmStatic @Implementation
        fun getClassicBluetoothService(): IBTService =
            Proxy.newProxyInstance(IBTService::class.java.classLoader, arrayOf(IBTService::class.java)) { _, method, _ ->
                method.name == "isConnect"
            } as IBTService

        @JvmStatic @Implementation
        fun getGlassMessageService(): IMessageServer =
            Proxy.newProxyInstance(IMessageServer::class.java.classLoader, arrayOf(IMessageServer::class.java)) { _, method, args ->
                if (method.name == "sendTextMessageByClassicBTWithClient") {
                    sent += ProtocolCodec.decode(args[0] as String) to (args[1] as String)
                }
                null
            } as IMessageServer
    }
}
