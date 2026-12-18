package com.inspection.demo.glass

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.inspection.demo.protocol.*
import com.rokid.security.glass3.open.sdk.GlassSdk
import java.time.LocalDate
import java.util.concurrent.Executors

class MainActivity : Activity() {
    companion object {
        private const val CLICK = "com.rokid.glass3.action.button.CLICK"
        private const val DOUBLE = "com.rokid.glass3.action.button.DOUBLE_CLICK"
        private const val BUTTON_DOWN = "com.android.action.ACTION_SPRITE_BUTTON_DOWN"
        private const val BUTTON_UP = "com.android.action.ACTION_SPRITE_BUTTON_UP"
        private const val BUTTON_LONG = "com.android.action.ACTION_SPRITE_BUTTON_LONG_PRESS"
        private const val PHONE_PERMISSION = 42
        // Activity recreation and old callbacks cannot race a new reader on another executor.
        internal val disk = Executors.newSingleThreadExecutor()
    }

    internal lateinit var screen: TempleScreen
    internal var job: Job? = null
        private set
    internal var camera: Camera? = null
    private lateinit var catalog: Building4Catalog
    private lateinit var store: GlassTaskStore
    private val main = Handler(Looper.getMainLooper())
    private val history = mutableListOf<Job>()
    private var damaged = emptySet<String>()
    private var receiving = false
    private var visible = false
    private var closed = false
    private val events = ArrayDeque<() -> Unit>()
    private val keys = TempleKeys({ if (screen.busy) null else screen.generation }) { screen.handle(it) }
    private var permission: Pair<Int, Capture>? = null
    private var permissionCode = 100
    private var cameraRequest: Capture? = null
    private var lens: GlassPhotoCapture? = null
    private var link: RokidGlassTransport? = null
    private val relay = PhotoRelay { screen.status(it) }
    private var retryCount = 0
    private var restoring = true
    private var unreadable = 0
    private val timeout = Runnable { job?.let { retryPending(it, true) } }
    private val receiver = object : BroadcastReceiver() {
        private var longPress = false
        private var longReleasedAt = -1_000L
        override fun onReceive(context: Context, intent: Intent) {
            if (!visible || !hasWindowFocus()) return
            when (intent.action) {
                BUTTON_DOWN -> {
                    longPress = false
                    longReleasedAt = -1_000L
                    return
                }
                BUTTON_LONG -> { longPress = true; return }
                BUTTON_UP -> {
                    if (longPress) longReleasedAt = android.os.SystemClock.uptimeMillis()
                    longPress = false
                    return
                }
                CLICK -> {
                    if (longPress || android.os.SystemClock.uptimeMillis() - longReleasedAt < 280L) return
                    keys.activate(0, "button")
                }
                DOUBLE -> keys.activate(2, "button")
                else -> return
            }
            if (isOrderedBroadcast) abortBroadcast()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        (::screen.isInitialized && keys.key(event)) || super.dispatchKeyEvent(event)

    @Deprecated("Also handle system back invoked without a KeyEvent")
    override fun onBackPressed() { if (!screen.busy) screen.back() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissionCode = savedInstanceState?.getInt("nextPermission", 100) ?: 100
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            .hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        screen = TempleScreen(this)
        setContentView(screen)
        store = GlassTaskStore(this)
        restore()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("nextPermission", permissionCode)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        ContextCompat.registerReceiver(this, receiver, IntentFilter(CLICK).apply {
            addAction(DOUBLE)
            addAction(BUTTON_DOWN)
            addAction(BUTTON_UP)
            addAction(BUTTON_LONG)
            priority = 100
        }, ContextCompat.RECEIVER_EXPORTED)
    }

    override fun onResume() {
        super.onResume()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onPause() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onPause()
    }

    override fun onStop() {
        visible = false
        unregisterReceiver(receiver)
        if (cameraRequest != null) {
            stopCamera()
            event { if (job?.capture != null) render() }
        }
        // Draft mutations are submitted on every edit. Never sample a hidden view.
        super.onStop()
    }

    override fun onDestroy() {
        closed = true
        main.removeCallbacksAndMessages(null)
        lens?.close()
        relay.close()
        link?.release()
        super.onDestroy()
    }

    private fun event(block: () -> Unit) {
        if (closed) return
        if (screen.busy) {
            if (events.size < 128) events.addLast(block)
            return
        }
        block()
    }

    private fun <T> io(label: String, work: () -> T, failure: (Throwable) -> Unit = {
        screen.error("保存失败，进度未变。检查空间或证据后重试")
    }, ok: (T) -> Unit) {
        check(!screen.busy)
        screen.busy = true
        screen.status(label)
        disk.execute {
            val result = runCatching(work)
            main.post {
                if (closed) return@post
                screen.busy = false
                screen.status("")
                result.fold(ok, failure)
                while (!closed && !screen.busy && events.isNotEmpty()) events.removeFirst().invoke()
            }
        }
    }

    private fun restore() {
        restoring = true
        var failures = 0
        screen.show("巡检工作台", "正在恢复本机记录", emptyList()) { finish() }
        io("读取中", {
            val c = Building4Catalog(assets.open("building4-catalog.json").bufferedReader())
            val jobs = store.load { failures++ }
            Triple(c, jobs, jobs.firstOrNull { it.finished == null }?.let(store::damaged).orEmpty())
        }, {
            screen.show("记录或目录无法读取", "原文件已保留。请检查存储，联系管理员恢复备份，勿清除数据。",
                listOf(Action("重新读取", ::restore), Action("退出", ::finish))) { finish() }
        }) { (c, jobs, invalid) ->
            unreadable = failures
            restoring = false
            catalog = c
            damaged = invalid
            history.clear()
            history.addAll(jobs.filter { it.finished != null })
            job = jobs.firstOrNull { it.finished == null }
            val saved = job
            if (saved == null) home() else {
                render()
                if (unreadable > 0) screen.error("另有 ${unreadable} 份记录损坏，已保留，暂停新建")
                if (invalid.isNotEmpty()) screen.error("照片缺失或损坏，当前项请重拍，历史请核对原件")
                if (!saved.local) {
                    receiving = true
                    connect()
                    retryPending(saved)
                }
            }
        }
    }

    private fun persist(next: Job, failure: ((Throwable) -> Unit)? = null, ok: () -> Unit = { render() }) {
        val before = job
        io("正在保存…", { store.save(before, next) }, {
            if (failure != null) failure(it)
            else if (it is IllegalArgumentException && it.message?.startsWith("第 ") == true) screen.error(it.message.orEmpty())
            else screen.error("保存失败，请核对空间和照片后重试")
        }) { saved ->
            job = saved
            if (before == null) retryCount = 0
            screen.status("本机已保存")
            if (saved.finished != null) {
                history.add(0, saved)
                main.removeCallbacks(timeout)
            }
            ok()
        }
    }

    private fun home() {
        if (job?.finished == null && job != null) { render(); return }
        job = null
        receiving = false
        damaged = emptySet()
        link?.release()
        link = null
        screen.progress("四号楼  /  ${if (catalog.isDemo) "演示台账" else "现场台账"}")
        if (unreadable > 0) {
            screen.show("有 ${unreadable} 份记录损坏", "已保留原文件。可查看完好报告。请联系管理员修复后再建单，勿清除数据。",
                buildList {
                    add(Action("重新读取", ::restore))
                    if (history.isNotEmpty()) add(Action("查看完好报告", ::reports))
                    add(Action("退出", ::finish))
                }) { finish() }
            return
        }
        screen.show("巡检工作台", "左右滑动选择，单击确认。\n本机巡检可离线保存。", listOf(
            Action("本机巡检", ::templates),
            Action("接收手机任务") {
                receiving = true
                screen.show("接收手机任务", "请在 Android 手机选择本机并派单。收到任务后需手动开始。",
                    listOf(Action("重新连接", ::connect), Action("返回", ::home)), onBack = ::home)
                connect()
            },
            Action("历史报告", ::reports),
            Action("设备检查", ::device),
        )) { finish() }
    }

    private fun device() {
        val sdk = runCatching { GlassSdk.isReady() }.getOrDefault(false)
        val cameraGranted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val facts = listOf("${Build.MODEL}  ·  API ${Build.VERSION.SDK_INT}", Build.DISPLAY,
            Build.SUPPORTED_ABIS.joinToString(), "应用 ${BuildConfig.VERSION_NAME} · SDK 2.2.2-E",
            "企业服务${if (sdk) "已绑定" else "未绑定"}", "相机权限${if (cameraGranted) "已授予" else "未授予"}",
            "建议企业 OTA 1.25.e005-20261016-150203 及以上", "系统类型、服务授权和成像需现场核验")
        readPages(screen, "设备检查", facts.joinToString("\n"), ::home)
    }

    private fun choose(title: String, detail: String, choices: List<String>, back: () -> Unit, pick: (Int) -> Unit) {
        screen.show(title, detail, choices.mapIndexed { index, text -> Action(text) { pick(index) } }, onBack = back)
    }

    private fun templates() {
        val templates = catalog.listTemplates()
        choose("本机巡检", "选择模板 · 共 ${templates.size} 套", templates.map { it.name }, ::home) { i ->
            val template = templates[i]
            val assets = catalog.listAssets(template.id)
            choose("选择设备", template.name, assets.map { it.name + "  " + it.code }, ::templates) { a ->
                configure(template, assets[a])
            }
        }
    }

    private fun configure(template: Building4Catalog.TemplateOption, asset: Building4Catalog.AssetOption) {
        val id = "glass-" + uuid()
        var date = LocalDate.now().toString()
        var time: String? = null
        var shift: String? = null
        var user: InspectionAssignee? = null
        var engineer: String? = null
        val people = catalog.listAssignees()
        val slots = catalog.listTimeSlots(template.id)
        val shifts = listOf("白班", "夜班")
        fun show(focus: Int = 0) {
            val actions = mutableListOf(
                Action("日期  $date") {
                    TempleEditor(screen, "实际日历日期", "date", date, { value, again -> date = value; again() }) { show() }.open()
                },
                Action("时段  ${time ?: "请选择"}") {
                    choose("计划时段", "03:00 按实际日历日记录", slots, { show(1) }) { time = slots[it]; show(2) }
                },
                Action("班次  ${shift ?: "请选择"}") {
                    choose("选择班次", date, shifts, { show(2) }) { shift = shifts[it]; show(3) }
                },
                Action("执行人  ${user?.name ?: "请选择"}") {
                    choose("选择执行人", asset.name, people.map { it.name }, { show(3) }) { user = people[it]; show(4) }
                },
            )
            if (catalog.supportsEngineer(template.id)) actions += Action("值班工程师  ${engineer ?: "选填"}") {
                choose("值班工程师", "仅记录姓名，不表示签字或审批", listOf("不填写") + people.map { it.name },
                    { show(4) }) { engineer = people.getOrNull(it - 1)?.name; show(5) }
            }
            actions += Action("创建并开始巡检") {
                when {
                    runCatching { LocalDate.parse(date).year in 1..9999 }.getOrDefault(false).not() -> screen.error("请输入合法日期 yyyy-MM-dd", "日期")
                    time == null -> screen.error("请选择时段", "时段")
                    shift == null -> screen.error("请选择班次", "班次")
                    user == null -> screen.error("请选择执行人", "执行人")
                    else -> {
                        val task = catalog.loadTask(template.id, asset.id, id, checkNotNull(user),
                            InspectionSchedule(date, checkNotNull(time), shift, engineer))
                        persist(Job(id, task, true))
                    }
                }
            }
            screen.show("本机 · ${template.name}", "${asset.name}  ${asset.code}\n${asset.location}\n$date  ${time.orEmpty()} ${shift.orEmpty()}",
                actions, focus, onBack = ::templates)
        }
        show()
    }

    internal fun connection() = link ?: RokidGlassTransport(applicationContext).apply {
        onStatus = { msg -> main.post { if (!closed && !screen.busy) screen.status(msg) } }
        onDispatch = { envelope -> event { accept(envelope) } }
        onStepAck = { id, ack -> event { stepAck(id, ack) } }
        onPhotoAck = { id, ack -> event { photoAck(id, ack) } }
        onTaskComplete = { id, terminal -> event {
            val current = job
            if (current != null && id == current.id && !current.local) {
                if (!terminal.accepted) screen.error(terminal.reason ?: "手机未确认终态")
                else current.receiveTerminal().takeUnless { it === current }?.let { persist(it) }
            }
        } }
        onReady = { event {
            job?.takeIf { !it.local && it.finished == null }?.let { saved ->
                when {
                    !saved.started -> sendTaskAck(saved.id)
                    saved.paused -> sendTaskPause(saved.id)
                    else -> sendTaskResume(saved.id)
                }
                retryPending(saved)
                retryPhotos(saved)
            }
        } }
    }.also { link = it }

    private fun connect() {
        val permissions = buildList {
            if (Build.VERSION.SDK_INT >= 31) addAll(listOf(Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE))
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
            else addAll(listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (permissions.isEmpty()) connection().initialize() else requestPermissions(permissions.toTypedArray(), PHONE_PERMISSION)
    }

    internal fun accept(envelope: ProtocolEnvelope) {
        if (restoring) return
        val id = envelope.taskId ?: return
        val task = runCatching {
            require(TaskGuard.validateDispatchEnvelope(envelope).isEmpty())
            ProtocolCodec.payload(envelope, TaskDispatchPayload::class.java) as TaskDispatchPayload
        }.getOrNull()
        val existing = (history + listOfNotNull(job)).find { it.id == id }
        val reason = when {
            task == null -> "无效派单"
            existing != null -> if (!existing.local && existing.task == task) null else "同一任务编号内容冲突"
            !receiving || job != null -> "已有任务或未进入接收页"
            else -> catalog.validateImportedTask(task).firstOrNull()
        }
        if (reason != null || existing != null) {
            link?.sendTaskAck(id, reason == null, reason, retryable = existing == null && job != null)
            return
        }
        persist(Job(id, checkNotNull(task), false), {
            screen.error("未能保存手机任务，请重试")
            link?.sendTaskAck(id, false, "眼镜存储暂不可用", retryable = true)
        }) {
            render()
            link?.sendTaskAck(id)
        }
    }

    private fun stepAck(id: String, ack: StepAckPayload) {
        val saved = job?.takeIf { it.id == id && !it.local } ?: return
        val next = saved.acknowledge(ack)
        if (next === saved) {
            if (saved.pending != null && ack.requestId == null) screen.error("回执无请求编号，请配套升级手机端")
            return
        }
        persist(next) {
            retryCount = 0
            main.removeCallbacks(timeout)
            render()
            if (!ack.accepted) screen.error(ack.reason ?: "手机已拒绝，请修正")
            if (next.waitingTerminal) retryPending(checkNotNull(job))
        }
    }

    private fun retryPending(saved: Job, timedOut: Boolean = false) {
        if (saved.local || saved.finished != null || saved.id != job?.id) return
        val immutable = saved.recovery
        if (immutable == null && !saved.waitingTerminal) return
        main.removeCallbacks(timeout)
        if (timedOut) {
            if (!saved.waitingTerminal || retryCount >= 4) {
                screen.error("待确认，可重试原记录")
                return
            }
            retryCount++
        }
        if (immutable == null) link?.sendTaskResume(saved.id) else link?.sendStepComplete(saved.id, immutable)
        main.postDelayed(timeout, 8_000L)
    }

    private val results = mapOf("normal" to "正常", "abnormal" to "异常", "standby" to "待机",
        "shutdown" to "关机", "not_applicable" to "不涉及")

    private fun details(saved: Job) = with(saved.task) {
        listOfNotNull(template.name, asset.name, asset.code, asset.location, assignee.name,
            schedule?.let { "${it.date}  ${it.timeSlot}  ${it.shift.orEmpty()}" },
            schedule?.engineer?.let { "值班工程师 $it（非签字）" },
            template.source?.let { "${it.file} 第${it.page}页 ${it.section}" },
            "${saved.mode} · ${saved.demo}", saved.id).joinToString("\n")
    }

    private fun render(focus: Int = 0) {
        val saved = job ?: return home()
        val task = saved.task
        val asset = task.asset
        screen.progress("${saved.demo} · ${saved.mode}   ${saved.index}/${task.steps.size}   ${asset.name}")
        when {
            saved.finished != null -> report(saved, ::home)
            saved.pending != null || saved.waitingTerminal -> {
                val original = saved.recovery
                val message = if (original == null) "旧版末项详情缺失，请从原手机恢复原单并重发终态"
                    else if (saved.waitingTerminal) "末项已确认，正在核对手机归档"
                    else "原记录已锁定，等待手机确认。\n${summary(saved, original).take(32)}"
                val actions = buildList {
                    if (original != null) {
                        add(Action("查看原记录") {
                            readPages(screen, "待确认", summary(saved, original)) { render() }
                        })
                        add(Action("重试原记录") { retryCount = 0; retryPending(saved); screen.status("仍待手机确认") })
                    }
                    if (original == null) add(Action("重查终态") { retryCount = 0; retryPending(saved) })
                    add(Action("重连手机", ::connect))
                    add(Action("保存退出", ::finish))
                }
                screen.show("待手机确认", message, actions) { finish() }
            }
            !saved.started || saved.paused -> {
                val step = checkNotNull(saved.current)
                screen.show(if (saved.paused) "已暂停" else "收到手机任务",
                    "${asset.name}  ${task.assignee.name}\n${step.title}\n待发照片 ${saved.sending.size} 张${if (saved.capture != null) " · 待处理拍摄" else ""}",
                    listOf(Action(if (saved.started) "继续巡检" else "开始巡检") {
                        persist(saved.copy(started = true, paused = false)) {
                            if (!saved.local) {
                                if (saved.paused) link?.sendTaskResume(saved.id) else link?.sendTaskStart(saved.id)
                            }
                            render()
                        }
                    }, Action("任务详情") { readPages(screen, "任务", details(saved)) { render() } },
                        Action("保存退出", ::finish))) { finish() }
            }
            else -> form(saved, focus)
        }
    }

    private fun pause(exit: Boolean = false) {
        val saved = job?.takeIf { it.editable } ?: return
        stopCamera()
        persist(saved.copy(paused = true)) {
            if (!saved.local) link?.sendTaskPause(saved.id)
            if (exit) finish() else render()
        }
    }

    private fun leave() {
        screen.show("退出巡检", "当前步骤不会提交。未完成的拍摄会保留待处理标记。", listOf(
            Action("返回当前项") { render() }, Action("保存并退出") { pause(true) }, Action("暂停巡检") { pause() }
        )) { render() }
    }

    private fun readingLabel(field: ReadingField): String = buildString {
        append(field.label)
        if (!field.unit.isNullOrBlank()) append(" ${field.unit}")
        field.min?.let { append(if (field.minExclusive) " >" else " ≥"); append(it) }
        field.max?.let { append(if (field.maxExclusive) " <" else " ≤"); append(it) }
        field.expected?.let { append(" 标准 $it") }
    }

    private fun draft(saved: Job, value: Draft, ok: () -> Unit) {
        if (!saved.editable || saved !== job) return
        persist(saved.copy(draft = value)) {
            ok()
            if (!saved.local) link?.sendStepDraft(saved.id, StepDraftPayload(checkNotNull(saved.current).id,
                saved.index + 1, value.result, value.readings, value.note, saved.currentPhotos.filter {
                    it.photoId !in saved.sending && it.photoId !in saved.rejected
                }.map { it.photoId }, value.assetCode, value.confirmed, value.faultTime))
        }
    }

    private fun form(saved: Job, focus: Int) {
        val step = checkNotNull(saved.current)
        val d = saved.draft
        val actions = mutableListOf<Action>()
        val asset = saved.task.asset
        val review = step.type == "review_submit"
        val intro = when (step.type) {
            "asset_check" -> "${asset.name} · ${asset.code}\n${asset.location}\n核对设备，输入现场资产码"
            "review_submit" -> "核对设备、逐项记录、状态原因和照片，再勾选确认。"
            else -> step.instruction
        }
        fun edit(label: String, kind: String, value: String?, update: (Draft, String) -> Draft) {
            val index = actions.size
            actions += Action("$label  ${value?.takeLast(15)?.ifBlank { null } ?: "未填"}") {
                TempleEditor(screen, label, kind, value.orEmpty(), { text, again ->
                    val bound = job
                    if (bound != null && bound.id == saved.id && bound.index == saved.index)
                        draft(bound, update(bound.draft, text), again)
                }) { render(index) }.open()
            }
        }
        if (step.type == "asset_check") edit("现场资产码", "code", d.assetCode) { old, text ->
            old.copy(assetCode = text, confirmed = false)
        }
        if (review) {
            actions += Action("逐项复核 · ${saved.index} 条") { records(saved) { render() } }
            actions += Action("报告预览") { report(saved) { render() } }
        }
        if (step.type != "photo_check") {
            val index = actions.size
            actions += Action((if (d.confirmed) "[已勾选] " else "[未勾选] ") +
                if (review) "已逐项核对全部记录" else "设备名称和位置相符") {
                draft(saved, d.copy(confirmed = !d.confirmed)) { render(index) }
            }
        }
        for (field in step.fields) {
            val current = d.readings[field.id]
            val index = actions.size
            if (field.kind == "select") {
                actions += Action("${field.label}  ${current ?: "请选择"}") {
                    choose(field.label, readingLabel(field), field.options, { render(index) }) {
                        draft(saved, d.copy(readings = d.readings + (field.id to field.options[it]))) { render(index) }
                    }
                }
            } else edit(readingLabel(field), field.kind, current) { old, text ->
                old.copy(readings = old.readings + (field.id to text))
            }
        }
        if (step.type == "photo_check" || step.requirements.resultRequired) {
            val index = actions.size
            val options = StepValidator.allowedResults(saved.task.template)
            actions += Action("检查结果  ${results[d.result] ?: "请选择"}") {
                choose("检查结果", step.title, options.map { results.getValue(it) }, { render(index) }) {
                    val result = options[it]
                    draft(saved, d.copy(result = result,
                        faultTime = d.faultTime.takeIf { result == "abnormal" },
                        note = d.note.takeIf { result == d.result })) { render(index) }
                }
            }
            if (d.result != null && d.result != "normal") {
                edit("说明 / 原因", "text", d.note) { old, text -> old.copy(note = text) }
            }
            if (d.result == "abnormal") edit("故障时间 HH:mm", "time", d.faultTime) { old, text ->
                old.copy(faultTime = text)
            }
        }
        if (step.type == "photo_check" || step.requirements.minPhotos > 0) {
            if (saved.capture == null) {
                actions += Action("拍照  已有 ${saved.currentPhotos.size} · 至少 ${step.requirements.minPhotos} 张") { capture(saved) }
            } else {
                if (cameraRequest == null) actions += Action("重拍未完成照片") { capture(saved) }
                actions += Action("放弃本次拍摄") {
                    stopCamera()
                    persist(saved.copy(capture = null))
                }
            }
            saved.currentPhotos.forEachIndexed { i, meta ->
                val state = when (meta.photoId) {
                    in damaged -> "损坏"
                    in saved.sending -> "待确认"
                    in saved.rejected -> "被拒"
                    else -> if (saved.local) "本机已存" else "手机已确认"
                }
                actions += Action("照片 ${i + 1}  $state") { managePhoto(saved, meta) }
            }
        }
        actions += Action(if (review) "最终提交" else "完成本项") {
            val payload = saved.candidate()
            val error = saved.errors(payload).firstOrNull()
            if (error != null) {
                val target = when {
                    "资产码" in error -> "现场资产码"
                    "照片" in error || "拍摄" in error -> when {
                        saved.capture != null -> "放弃"
                        saved.sending.isNotEmpty() || saved.rejected.isNotEmpty() -> "照片 "
                        else -> "拍照"
                    }
                    "时间" in error -> "故障时间"
                    "确认" in error -> "[未勾选]"
                    d.result == "normal" && ("标准" in error || "超" in error || "下限" in error) -> "检查结果"
                    "说明" in error || "原因" in error -> "说明"
                    else -> step.fields.firstOrNull { it.label in error }?.label ?: "检查结果"
                }
                screen.error(error, target)
            } else {
                persist(saved.submit(payload)) {
                    render()
                    if (!saved.local) { retryCount = 0; retryPending(checkNotNull(job)) }
                }
            }
        }
        actions += Action("完整说明与标准") {
            readPages(screen, "步骤详情", (listOf(step.title, intro) + step.fields.map(::readingLabel)).joinToString("\n")) { render() }
        }
        actions += Action("任务与设备") { readPages(screen, "任务", details(saved)) { render() } }
        if (!saved.local) actions += Action("重连手机", ::connect)
        actions += Action("暂停巡检") { pause() }
        screen.show("${saved.index + 1}  ${step.title}", intro.take(50), actions, focus, onBack = ::leave)
        if (saved.capture != null) screen.error(if (cameraRequest == null) "拍摄未完成，重拍或明确放弃" else "拍摄中，可放弃")
    }

    private fun summary(saved: Job, payload: StepCompletePayload): String {
        val step = saved.task.steps[payload.revision - 1]
        return buildList {
            add(step.title)
            payload.assetCode?.let { add("核验 $it") }
            add(step.instruction)
            step.fields.forEach {
                add("${readingLabel(it)}  实测 ${payload.readings[it.id]?.ifBlank { null } ?: "未填"}${it.unit.orEmpty()}")
            }
            payload.result?.let { add("结果  ${results[it]}") }
            payload.note?.let { add("说明  $it") }
            payload.faultTime?.let { add("故障时间  $it") }
            add(if (payload.confirmed) "已确认" else "未确认")
            payload.completedAt?.let { add(it) }
            add("照片 ${payload.photoIds.size} 张")
        }.joinToString("\n")
    }

    private fun records(saved: Job, index: Int = 0, back: () -> Unit) {
        val step = saved.task.steps[index]
        val entry = saved.records[step.id]
        val detail = entry?.let { summary(saved, it) } ?: "旧版缺少本项详情，请查原手机历史报告"
        val actions = buildList {
            add(Action("查看完整记录") { readPages(screen, "记录详情", detail) { records(saved, index, back) } })
            entry?.photoIds?.forEachIndexed { i, id ->
                add(Action("查看照片 ${i + 1}") { showPhoto(saved.photos.getValue(id)) { records(saved, index, back) } })
            }
            if (index + 1 < saved.index) add(Action("下一项") { records(saved, index + 1, back) })
            if (index > 0) add(Action("上一项") { records(saved, index - 1, back) })
            add(Action("返回", back))
        }
        screen.show("只读  ${index + 1}/${saved.index}", if (entry == null) detail else
            "${step.title}\n${results[entry.result] ?: "核对记录"}  ${entry.note.orEmpty().take(12)}\n照片 ${entry.photoIds.size} 张", actions, onBack = back)
    }

    private fun reports() {
        if (history.isEmpty()) { screen.error("暂无已完成任务"); return }
        choose("历史报告", "按完成时间排列 · 共 ${history.size} 份", history.map {
            "${it.task.asset.name}  ${it.task.schedule?.date.orEmpty()} ${it.task.schedule?.timeSlot.orEmpty()}  ${it.id.takeLast(6)}"
        }, ::home) { report(history[it], ::reports) }
    }

    private fun report(saved: Job, back: () -> Unit) {
        val final = saved.finished != null
        val report = saved.report ?: saved.preview()
        val title = when {
            !final -> "进行中 · 预览"
            saved.local -> "本机已保存 · 最终报告"
            else -> "手机已确认 · 最终报告"
        }
        val stats = "异常 ${report.abnormalStepCount}  关机 ${report.shutdownStepCount}  待机 ${report.standbyStepCount}\n" +
            "不涉及 ${report.notApplicableStepCount}  关注 ${report.flaggedStepCount}"
        screen.progress("${saved.demo} · ${saved.mode}  ${saved.task.asset.name}")
        val actions = buildList {
            add(Action("查看任务与人员") {
                readPages(screen, "报告信息", details(saved) + "\n" + saved.finished.orEmpty()) { report(saved, back) }
            })
            add(Action("逐项查看") { records(saved) { report(saved, back) } })
            if (saved.report != null) add(Action("导出本单与照片") {
                screen.show("确认导出", "仅本单，写入共享下载目录。\n现场请用受控设备，取回后清理临时副本。", listOf(
                    Action("取消") { report(saved, back) },
                    Action("确认导出") {
                        io("导出中…", { exportReport(this@MainActivity, saved.report, store) },
                            { screen.error(it.message?.takeIf { m -> m.startsWith("第 ") } ?: "导出失败，请检查可用空间和下载权限") }) { name ->
                            screen.show("导出成功", "Download/Glass3\n$name", listOf(Action("返回") { report(saved, back) })) {
                                report(saved, back)
                            }
                        }
                    }
                )) { report(saved, back) }
            })
            add(Action(if (back == ::home) "返回主页" else "返回", back))
        }
        screen.show(title, "${saved.task.asset.name}\n$stats", actions, onBack = back)
        if (saved.legacyCount > 0) screen.error("旧版详情缺失，统计不全，请查原手机记录")
    }

    private fun capture(saved: Job) {
        if (cameraRequest != null || !saved.editable) return
        val request = Capture(saved.id, checkNotNull(saved.current).id, uuid())
        persist(saved.copy(capture = request.token)) {
            if (!visible) { render(); return@persist }
            cameraRequest = request
            render()
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                permission = ++permissionCode to request
                requestPermissions(arrayOf(Manifest.permission.CAMERA), permissionCode)
            } else beginCapture(request)
        }
    }

    private fun beginCapture(request: Capture) {
        fun start() {
            if (cameraRequest != request || !request.matches(job) || !visible) return
            val device = lens ?: GlassPhotoCapture(filesDir, camera ?: RokidCamera).also { lens = it }
            device.take(request) { photo ->
                event {
                    if (request != cameraRequest || !request.matches(job)) {
                        if (photo != null) disk.execute { store.photo(photo).delete() }
                        return@event
                    }
                    cameraRequest = null
                    if (photo == null) {
                        render()
                        screen.error("拍照超时或文件无效，请重拍或放弃")
                    } else {
                        val saved = checkNotNull(job)
                        persist(saved.copy(capture = null, photos = saved.photos + (photo.photoId to photo),
                            sending = if (saved.local) saved.sending else saved.sending + photo.photoId), {
                            disk.execute { store.photo(photo).delete() }
                            render()
                            screen.error("照片关联失败，请检查存储后重拍")
                        }) {
                            render()
                            retryPhotos(checkNotNull(job))
                        }
                    }
                }
            }
        }
        if (camera != null) start() else {
            var ready = false
            connection().cameraService {
                ready = true
                start()
            }
            main.postDelayed({
                if (!ready && cameraRequest == request) {
                    stopCamera()
                    render()
                    screen.error("相机服务不可用，请检查企业系统或放弃")
                }
            }, 10_000)
        }
    }

    private fun stopCamera() {
        permission = null
        cameraRequest = null
        lens?.cancel()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        if (requestCode == PHONE_PERMISSION) {
            if (receiving && granted) connection().initialize() else screen.error("手机通信未获权限，可在系统设置授权后重试")
            return
        }
        val request = permission?.takeIf { it.first == requestCode }?.second ?: return
        permission = null
        if (!request.matches(job) || request != cameraRequest) return
        if (granted && visible) beginCapture(request) else {
            stopCamera()
            render()
            screen.error("相机未获授权，请重拍或放弃。必拍项仍需照片")
        }
    }

    private fun retryPhotos(saved: Job, manualId: String? = null) {
        if (saved.local) return
        saved.sending.forEach { id ->
            val meta = saved.photos.getValue(id)
            relay.send(store.photo(meta), meta, { link?.sendMetadata(saved.id, meta) }, id == manualId)
        }
    }

    private fun photoAck(id: String, ack: PhotoAckPayload) {
        val saved = job?.takeIf { it.id == id && !it.local && ack.photoId in it.sending } ?: return
        val next = saved.photoAck(ack)
        if (next === saved) {
            screen.error("手机暂未保存照片，原图已保留，可重发")
            return
        }
        persist(next) {
            relay.stop(ack.photoId)
            render()
            if (!ack.accepted) screen.error("手机拒绝照片，请重拍或放弃")
        }
    }

    private fun showPhoto(meta: PhotoUploadPayload, back: () -> Unit) {
        io("核对照片…", { EvidenceArchive.preview(store.photo(meta), meta) }, {
            screen.error("照片缺失或损坏，无法预览")
        }) { bitmap ->
            screen.show("照片  ${meta.width} × ${meta.height}", "", listOf(Action("返回", back)), picture = bitmap, onBack = back)
        }
    }

    private fun managePhoto(saved: Job, meta: PhotoUploadPayload) {
        val id = meta.photoId
        val choices = buildList {
            add(Action("查看照片") { showPhoto(meta) { managePhoto(saved, meta) } })
            if (id in saved.sending) add(Action("重发原图") { retryPhotos(saved, id); render() })
            if (saved.capture == null) add(Action("重拍替换") { discard(saved, id, true) })
            add(Action("放弃此照片") { discard(saved, id, false) })
            add(Action("返回") { render() })
        }
        screen.show("未提交的照片", "仅影响当前项。提交后不可修改。", choices) { render() }
    }

    private fun discard(saved: Job, id: String, retake: Boolean) {
        if (saved !== job || !saved.editable) return
        val meta = saved.photos.getValue(id)
        screen.show("移除本项照片", "确认放弃所选原图？", listOf(
            Action("取消") { managePhoto(saved, meta) },
            Action("确认放弃") {
                persist(saved.copy(photos = saved.photos - id, sending = saved.sending - id, rejected = saved.rejected - id)) {
                    relay.stop(id)
                    disk.execute { store.photo(meta).delete() }
                    if (retake) capture(checkNotNull(job)) else render()
                }
            }
        )) { render() }
    }
}
