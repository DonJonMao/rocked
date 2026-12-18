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
