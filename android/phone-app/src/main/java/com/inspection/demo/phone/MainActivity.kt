package com.inspection.demo.phone

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.text.InputType
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.inspection.demo.protocol.*
import kotlinx.coroutines.*
import java.io.File
import java.util.UUID

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var link: TextView
    private lateinit var heartbeat: TextView
    private lateinit var transport: RokidPhoneTransport
    private lateinit var taskStore: PhoneTaskStore
    private lateinit var syncStore: PhoneSyncStore
    private lateinit var catalog: Building4Catalog
    private lateinit var authoring: PhoneTaskAuthoring
    private lateinit var scan: Button
    private lateinit var p2p: Button
    private lateinit var preview: AlertDialog
    private var previewEpoch = 0
    private var exporting: String? = null
    private val main = Handler(Looper.getMainLooper())
    private val stale = Runnable { heartbeat.setText(R.string.inspection_heartbeat_timeout) }
    private var relay: EmployeeRelay? = null
    private var refreshShift: Job? = null
    private val serverMode get() = BuildConfig.REPORT_SYNC_URL.isNotBlank()
    private var dispatchTimer: Runnable? = null
    private var selectedTask: DispatchRetryController.Task? = null
    private var dispatchTarget: String? = null
    private val retry = DispatchRetryController(
        loadCurrent = { selectedTask?.takeIf { dispatchTarget == transport.selectedTarget && transport.canSend() } },
        send = {
            if (it.localRecheck) releaseReplacedTask(checkNotNull(it.payload.recheckOf), it.taskId)
            transport.sendDispatch(it.payload, it.taskId)
        },
        schedule = { ms, job -> dispatchTimer = Runnable(job).also { main.postDelayed(it, ms) } },
        cancel = { dispatchTimer?.let { main.removeCallbacks(it) }; dispatchTimer = null },
        expired = { status.text = "手机已保存，眼镜未确认。请核对连接后手动重发" },
    )

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val denied = grants.filterValues { !it }
        if (grants.isEmpty() || denied.isNotEmpty()) {
            link.text = if (denied.keys.any { !shouldShowRequestPermissionRationale(it) })
                "权限被拒绝，请在系统设置的应用权限中允许附近设备或定位后重试"
            else "连接需要蓝牙、附近设备或定位权限，请重新授权"
        } else initialize()
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importFile(uri) else status.text = "已取消导入"
    }
    private val saveJson = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { write(it, false) }
    private val saveZip = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { write(it, true) }

    private fun action(block: suspend () -> Unit) = lifecycleScope.launch {
        try {
            if (relay?.current == false) { relay?.resume(); return@launch }
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: ServiceProblem) {
            status.text = relay?.problem(error) ?: "服务器请求未完成"
        } catch (_: java.io.IOException) {
            status.text = "暂未同步，请核对网络、存储和服务器证书"
        } catch (_: Exception) {
            status.text = "操作未完成，请检查存储空间、任务记录与证据完整性。已保留原数据"
        }
    }

    private fun button(title: String, press: () -> Unit) = Button(this).apply {
        text = title
        setOnClickListener { press() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.EMPLOYEE_RELAY) {
            val shift = EmployeeRelay(this, BuildConfig.REPORT_SYNC_URL)
            relay = shift
            if (!shift.open()) return
        }
        val worker = relay?.employee
        val db = InspectionDatabase.scoped(this, worker?.scope)
        if (worker == null) exporting = savedInstanceState?.getString("exporting")
        taskStore = PhoneTaskStore(this, db, worker)
        syncStore = PhoneSyncStore(this, db, scope = worker?.scope)
        status = TextView(this).apply { textSize = 17f; text = "正在检查手机记录…" }
        heartbeat = TextView(this).apply { text = "尚未收到眼镜心跳" }
        link = TextView(this).apply {
            setText(if (getString(R.string.inspection_pairing) == "PAIRING_CONFIGURED") R.string.inspection_sdk_waiting
                    else R.string.inspection_sdk_unconfigured)
        }
        scan = button("扫描并选择眼镜") { transport.scan() }.apply { isEnabled = false }
        p2p = button("建立或重试 P2P") { transport.connectP2p() }.apply { isEnabled = false }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 28, 28, 36)
            if (worker != null) {
                addView(TextView(this@MainActivity).apply {
                    text = getString(R.string.inspection_worker_terminal, worker.name, worker.employeeId, worker.deviceId)
                    textSize = 18f
                })
                addView(button("退出当班登录") { relay?.leave() })
            }
            addView(link)
            addView(heartbeat)
            addView(button("授权并初始化 SDK") { requestPermissionsThenInitialize() })
            addView(scan)
            addView(p2p)
            addView(status)
            addView(button("查看或重发当前任务") { resumeDispatch() })
            addView(button(if (worker != null) "申请退单 / 核对审批" else "退回未完成任务 / 重试退单") { returnPreview() })
            addView(button(if (worker != null) "本人历史记录" else "历史记录与导出") { history() })
            addView(button("报告同步状态") { syncStatus() })
            if (serverMode) {
                if (worker == null) addView(button("输入或清除本次会话凭证") { credentials() })
                addView(button("领取服务器任务") { fetch() })
                addView(button("重试临时失败的同步") { retryUpload(false) })
                addView(button("修正配置后重新发送被拒报告") {
                    AlertDialog.Builder(this@MainActivity).setMessage("已确认永久拒绝原因得到处理？将重新尝试被拒及临时失败的报告。")
                        .setPositiveButton("重新发送") { _, _ -> retryUpload(true) }.setNegativeButton("取消", null).show()
                })
            } else {
                addView(button("导入 Web 任务 JSON") { picker.launch(arrayOf("application/json", "text/plain", "*/*")) })
                addView(button("新建机柜演示任务（必拍）") { previewTask(cabinet(), false) })
            }
        }
        setContentView(ScrollView(this).apply { addView(content) })
        transport = RokidPhoneTransport(applicationContext, taskStore).also { sdk ->
            sdk.onStatus = { message -> link.text = message }
            sdk.onMessage = ::handleMessage
            sdk.onCandidates = { names, choose ->
                AlertDialog.Builder(this).setTitle("确认目标眼镜").setItems(names.toTypedArray()) { _, i -> choose(i) }
                    .setNegativeButton("取消", null).show()
            }
            sdk.onHeartbeat = { _, value ->
                heartbeat.text = getString(R.string.inspection_heartbeat, value.connection, value.batteryPercent, value.appVersion)
                main.removeCallbacks(stale)
                main.postDelayed(stale, HeartbeatPolicy.TIMEOUT_MS)
            }
            sdk.onDisconnected = {
                retry.stop()
                p2p.isEnabled = false
                main.removeCallbacks(stale)
                heartbeat.text = "未连接目标眼镜"
            }
            sdk.onLinkReady = {
                p2p.isEnabled = true
                status.text = "已连接所选眼镜，请核对后派单或重发"
            }
        }
        action {
            catalog = withContext(Dispatchers.IO) { Building4Catalog(applicationContext) }
            authoring = PhoneTaskAuthoring(this@MainActivity, catalog) { item ->
                previewTask(item, server = false, localRecheck = item.payload.recheckOf != null)
            }
            if (!serverMode) authoring.addTo(content)
            syncStore.load() // Migrate the legacy queue before backfilling a v1/v2 task.
            val entry = taskStore.currentSummary()
            status.text = when {
                entry != null -> "手机已保存 ${entry.payload.template.name} · ${entry.completedStepIds.size}/${entry.payload.steps.size} · ${delivery(entry)}"
                taskStore.returnCandidate()?.pendingReason != null -> "原任务退单待确认，请连接原派单服务后重试退单"
                else -> "手机暂无任务"
            }
            InspectionSyncScheduler.enqueue(this@MainActivity)
            if (savedInstanceState == null) incoming(intent)
        }
    }

    private fun cabinet() = ImportedTaskDispatch("task-demo-${UUID.randomUUID()}", TaskDispatchPayload(
        InspectionTemplate("demo-cabinet", "机柜巡检", 1),
        InspectionAsset("cabinet-a03", "ASSET-A03", "机柜 A03", "示例机房 1 / A 区"),
        InspectionAssignee("assignee-demo", "演示巡检员"),
        listOf(
            InspectionStep("asset-confirm", "asset_check", "确认巡检设备", "核对资产码、设备名称和位置", StepRequirements()),
            InspectionStep("cabinet-check", "photo_check", "检查柜门与外观", "检查柜门状态与外观，填写结果",
                StepRequirements(minPhotos = 1, resultRequired = true, abnormalNoteRequired = true, confirmationRequired = false)),
            InspectionStep("review-submit", "review_submit", "提交巡检记录", "核对记录后提交", StepRequirements()),
        ), demo = true,
    ))

    @SuppressLint("InlinedApi")
    private fun requestPermissionsThenInitialize() {
        if (BuildConfig.ROKID_APP_ID.isBlank() || BuildConfig.ROKID_APP_SECRET.isBlank()) return initialize()
        val required = when {
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.NEARBY_WIFI_DEVICES)
            Build.VERSION.SDK_INT >= 31 -> arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (required.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) initialize()
        else permissions.launch(required)
    }

    private fun initialize() {
        transport.initialize { success -> scan.isEnabled = success }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::catalog.isInitialized) incoming(intent)
    }

    @Suppress("DEPRECATION")
    private fun incoming(value: Intent) {
        if (relay != null) return
        if (value.action !in setOf(Intent.ACTION_VIEW, Intent.ACTION_SEND)) return
        setIntent(Intent(Intent.ACTION_MAIN))
        runCatching {
            val clip = value.clipData
            require((clip?.itemCount ?: 0) <= 1)
            val stream = if (Build.VERSION.SDK_INT >= 33) value.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else value.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            val uris = listOfNotNull(value.data, clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri, stream).distinct()
            if (uris.size == 1) {
                require(checkUriPermission(uris.single(), Process.myPid(), Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED)
                importFile(uris.single())
            } else {
                require(uris.isEmpty() && value.action == Intent.ACTION_SEND)
                val raw = checkNotNull(value.getStringExtra(Intent.EXTRA_TEXT))
                importRaw { raw }
            }
        }.onFailure { status.setText(R.string.inspection_import_help) }
    }

    private fun importFile(uri: Uri) = importRaw {
        require(uri.scheme == "content") { "只允许系统文档或分享的内容地址" }
        contentResolver.openInputStream(uri)?.use(TaskDispatchFileParser::read)
            ?: error("文件无法读取")
    }

    private fun importRaw(read: () -> String) {
        val owner = ++previewEpoch
        action {
            val result = withContext(Dispatchers.IO) { TaskDispatchFileParser.parse(read()) }
            if (owner != previewEpoch) return@action
            result.onSuccess { previewTask(it, false) }
                .onFailure { status.text = getString(R.string.inspection_import_error, it.message?.take(180).orEmpty()) }
        }
    }

    private fun previewTask(
        item: ImportedTaskDispatch, server: Boolean, resend: Boolean = false,
        serverIssued: Boolean = false, localRecheck: Boolean = false,
    ) {
        if (relay != null && (!server && !(resend && serverIssued) || localRecheck)) {
            status.text = "仅允许转发本人已领取的服务器任务"
            return
        }
        val session = if (server || relay != null) SyncSession.currentGeneration() else null
        val payload = item.payload
        val errors = if (resend || !::catalog.isInitialized) TaskGuard.validateDispatch(payload)
            else catalog.validateImportedTask(payload)
        if (errors.isNotEmpty()) {
            status.text = errors.joinToString("；")
            return
        }
        if (payload.demo == false && !resend && !::catalog.isInitialized) {
            status.text = "现场任务与本机台账不一致，请核对资产、人员和模板"
            return
        }
        if (::preview.isInitialized) preview.dismiss()
        val owner = ++previewEpoch
        val target = transport.selectedTarget?.takeIf { transport.canSend() }
        val details = buildString {
            appendLine(when (payload.demo) {
                true -> "演示任务"
                false -> "现场台账任务"
                null -> "无现场标记"
            })
            if (payload.recheckOf != null) {
                if (localRecheck) appendLine("发送时将结束眼镜上仍在等待的原任务并保留记录，不会退回服务器原单。")
                appendLine("复检 · 手机和眼镜均需更新 · 原单 ${payload.recheckOf}")
                payload.steps.filter { it.id in payload.requiredPhotoStepIds.orEmpty() }.forEach {
                    appendLine("须补拍 ${it.title}（${it.id}）至少 ${payload.minPhotosFor(it)} 张")
                }
            } else if (!server && !serverIssued && payload.demo == null) {
                appendLine("仅普通巡检，旧版复检文件请从新版 Web 重新导出")
            }
            appendLine(if (server || serverIssued) "仅回传原派单服务" else "仅手机归档，不上传服务器")
            appendLine("${payload.template.name} · ${payload.steps.size} 步")
            appendLine("${payload.asset.name} · ${payload.asset.code} · ${payload.asset.location}")
            appendLine("执行人 ${payload.assignee.name}")
            appendLine(payload.schedule?.let { "${it.date} ${it.timeSlot} ${it.shift.orEmpty()} ${it.engineer.orEmpty()}" } ?: "未指定日期")
            appendLine("任务号 ${item.taskId}")
            append("目标眼镜 ${target ?: "未连接，仅保存在手机，连接后手动发送"}")
        }
        preview = AlertDialog.Builder(this).setTitle(if (resend) "核对重发任务" else "确认任务与目标")
            .setMessage(details).setPositiveButton(if (target == null) "保存待发送" else "确认发送") { _, _ ->
                if (owner == previewEpoch) commit(item, target, session, resend, localRecheck)
            }.setNegativeButton("取消", null).show()
    }

    private fun commit(
        item: ImportedTaskDispatch, target: String?, session: Long?, resend: Boolean, localRecheck: Boolean,
    ) = action {
        val id = item.taskId
        val saved = if (localRecheck && !resend) taskStore.saveLocalRecheck(id, item.payload)
        else if (session == null) taskStore.saveDispatch(id, item.payload) else {
            if (SyncSession.token() == null || session != SyncSession.currentGeneration()) {
                status.text = "会话已变化，请重新领取任务"
                return@action
            }
            taskStore.saveServerDispatch(id, item.payload, BuildConfig.REPORT_SYNC_URL)
        }
        if (!saved.accepted) {
            status.text = getString(R.string.inspection_dispatch_error, saved.reason.orEmpty())
            return@action
        }
        if (saved.readOnly) {
            status.text = "此任务已完成，仅可查看原记录"
            showReport(id)
            return@action
        }
        if (session != null) {
            val token = SyncSession.token().takeIf { session == SyncSession.currentGeneration() }
            if (token == null || InspectionServerClient.acknowledgeTask(BuildConfig.REPORT_SYNC_URL, token, id) !is ReportUploadResult.Success) {
                status.text = "服务器领取确认未送达，已保留手机记录。请重新领取"
                reconcileReturn(id)
                return@action
            }
            if (session != SyncSession.currentGeneration() || token != SyncSession.token()) return@action
        } else if (resend) reconcileReturn(id)
        val current = taskStore.load() ?: return@action
        if (current.taskId != id) return@action
        if (!resend && saved.existing) {
            status.text = "已恢复同一任务，请用重发按钮确认后发送"
        } else if (target != null && target == transport.selectedTarget && transport.canSend()) {
            status.text = "手机已保存，待眼镜确认"
            selectedTask = DispatchRetryController.Task(id, item.payload, localRecheck = current.localRecheck)
            dispatchTarget = target
            retry.start()
        } else status.text = "手机已保存，待发送。连接目标眼镜后请重发"
    }

    private fun returnPreview() = action {
        if (relay != null && taskStore.returnCandidate()?.pendingReason != null) {
            reconcileReturn()
            if (taskStore.returnCandidate()?.pendingReason != null) status.text = "申请已提交，等待管理员审批"
            return@action
        }
        val row = taskStore.returnCandidate()
        if (row == null) {
            status.text = "没有可退回的未完成任务。已完成但上传被拒时，请在管理台核对并关闭未归档任务。"
            return@action
        }
        val input = EditText(this@MainActivity).apply {
            hint = "填写退单原因，限 200 字"
            filters = arrayOf(android.text.InputFilter.LengthFilter(200))
            if (row.pendingReason != null) {
                setText(row.pendingReason)
                isEnabled = false
            }
        }
        val warning = if (relay != null) "提交后暂停执行，由管理员审批。驳回后可继续巡检。"
            else "保留历史和照片，原单将不能继续。请确认现场人员已停止操作。"
        val submit = if (relay != null) "提交申请" else if (row.pendingReason == null) "确认退单" else "重试退单"
        AlertDialog.Builder(this@MainActivity).setTitle(if (relay != null) "申请退单" else "确认退回任务？")
            .setMessage("${row.asset} · 已完成 ${row.progress} 步\n${row.taskId}\n$warning")
            .setView(input).setPositiveButton(submit) { _, _ ->
                action { returnTask(row, input.text.toString().trim()) }
            }.setNegativeButton("取消", null).show()
    }

    private suspend fun returnTask(row: PhoneTaskStore.ReturnCandidate, reason: String) {
        val endpoint = BuildConfig.REPORT_SYNC_URL
        val session = SyncSession.currentGeneration()
        val token = SyncSession.token()
        if (row.issuer != null && (token == null || row.issuer != ReportOrigin.issuer(endpoint))) {
            status.text = "请连接原派单服务并输入本次会话凭证后退单"
            return
        }
        relay?.let { shift ->
            if (reason.isBlank()) { status.text = "请填写退单原因"; return }
            val response = withContext(Dispatchers.IO) {
                shift.api.requestReturn(checkNotNull(shift.employee), row.taskId, reason)
            }
            if (shift.current && response.returnPending) {
                val frozen = taskStore.requestReturn(row.taskId, response.requestedReason ?: reason, endpoint)
                stopDispatch(row.taskId)
                status.text = if (frozen.accepted) "已申请退单，等待管理员审批" else "请重新核对服务器审批状态"
            }
            return
        }
        // Older servers do not implement returns. Do not freeze a usable local task
        // unless its issuer can confirm that this assignment is still returnable.
        if (row.issuer != null && row.pendingReason == null) {
            status.text = "正在核对原任务状态"
            val state = InspectionServerClient.taskStatus(endpoint, checkNotNull(token), row.taskId).getOrNull()
            if (session != SyncSession.currentGeneration() || token != SyncSession.token()) return
            if (state == null || state.status == "completed") {
                status.text = if (state == null) "无法核对原任务，请检查服务版本、网络和凭证。原任务未改变"
                    else "服务器任务已归档，无法退单"
                return
            }
            if (state.returned != null) {
                if (taskStore.confirmServerReturn(state.returned, endpoint).accepted) notifyReturn(row.taskId)
                return
            }
        }
        val result = taskStore.requestReturn(row.taskId, reason, endpoint)
        if (!result.accepted) {
            status.text = result.reason
            return
        }
        stopDispatch(row.taskId)
        if (row.issuer != null) {
            status.text = "正在等待服务器确认退单"
            if (session != SyncSession.currentGeneration() || token != SyncSession.token()) return
            val receipt = InspectionServerClient.taskStatus(endpoint, checkNotNull(token), row.taskId, reason).getOrNull()?.returned
            if (receipt == null || !SyncSession.isCurrent(session, token) ||
                !taskStore.confirmServerReturn(receipt, endpoint).accepted) {
                status.text = "尚未确认退单。原单和照片已保留，恢复连接后请重试退单或重新领取"
                return
            }
        }
        notifyReturn(row.taskId)
    }

    private fun stopDispatch(id: String) {
        if (selectedTask?.taskId == id) {
            retry.stop()
            selectedTask = null
            dispatchTarget = null
        }
    }

    private fun notifyReturn(id: String) {
        stopDispatch(id)
        status.text = getString(R.string.inspection_return_ack, id)
        if (transport.canSend()) transport.sendTaskReturn(id)
    }

    /** Check the issuing service only; never let a receipt for A release active B. */
    private suspend fun reconcileReturn(id: String? = null) {
        val row = taskStore.returnCandidate() ?: return
        if (row.issuer == null || (id != null && row.taskId != id)) return
        val endpoint = BuildConfig.REPORT_SYNC_URL
        if (row.issuer != ReportOrigin.issuer(endpoint)) return
        val generation = SyncSession.currentGeneration()
        val token = SyncSession.token() ?: return
        relay?.let { shift ->
            val who = checkNotNull(shift.employee)
            val receipt = withContext(Dispatchers.IO) { shift.api.status(who, row.taskId) }
            if (!shift.current) return
            if (receipt.returnPending) {
                stopDispatch(row.taskId)
                if (row.pendingReason == null) taskStore.requestReturn(row.taskId, checkNotNull(receipt.requestedReason), endpoint)
                status.text = "已申请退单，等待管理员审批"
                return
            }
            if (receipt.status != "returned") {
                if (row.pendingReason != null && taskStore.resumeRejected(row.taskId, endpoint, receipt).accepted)
                    status.text = getString(R.string.inspection_return_rejected, receipt.reason.orEmpty())
                if (receipt.status == "received" && row.progress > receipt.completed) {
                    val latest = taskStore.currentSummary()?.takeIf { it.taskId == row.taskId } ?: return
                    val step = latest.payload.steps[row.progress - 1]
                    withContext(Dispatchers.IO) { shift.api.progress(who, row.taskId, row.progress, step.id) }
                }
                return
            }
        }
        val state = InspectionServerClient.taskStatus(endpoint, token, row.taskId).getOrNull()
        if (state?.returned != null && SyncSession.isCurrent(generation, token) &&
            taskStore.confirmServerReturn(state.returned, endpoint).accepted) notifyReturn(row.taskId)
    }

    private fun resumeDispatch() = action {
        if (taskStore.returnCandidate()?.pendingReason != null) {
            returnPreview()
            return@action
        }
        val current = taskStore.currentSummary()
        when {
            current == null -> status.text = "手机暂无任务"
            current.completedStepIds.size == current.payload.steps.size -> showReport(current.taskId)
            else -> previewTask(ImportedTaskDispatch(current.taskId, current.payload), false, resend = true,
                serverIssued = current.serverIssued, localRecheck = current.localRecheck)
        }
    }

    private fun delivery(entry: PhoneTaskStore.State) = when {
        entry.completedStepIds.size == entry.payload.steps.size -> "已完成，证据状态请核对历史"
        entry.delivery == "accepted" -> "眼镜已确认"
        entry.delivery == "rejected" -> "眼镜拒绝，请核对后手动重试"
        else -> "待发送或待眼镜确认"
    }

    private fun releaseReplacedTask(id: String, replacementId: String) {
        transport.sendTaskReturn(id, "原单证据缺失，已新建关联复检，保留原记录", replacementId)
    }

    private suspend fun recoverTerminal(envelope: ProtocolEnvelope, id: String): Boolean {
        var requested = false
        val terminal = TaskCompletionRecovery.terminalFor(envelope, taskStore) { photo ->
            requested = true
            transport.requestOriginal(id, photo)
        }
        if (terminal != null) withContext(Dispatchers.Main) { transport.sendTaskComplete(terminal) }
        return requested || terminal != null
    }

    /** Process sequential SDK messages off-main. Only the durable result authorizes an acknowledgement. */
    private suspend fun handleMessage(envelope: ProtocolEnvelope) {
        if (relay?.current == false) return
        val id = checkNotNull(envelope.taskId)
        if (envelope.type in setOf("task.ack", "task.start", "task.resume", "task.pause", "step.draft", "step.complete") &&
            taskStore.returnedReason(id) != null) {
            withContext(Dispatchers.Main) { transport.sendTaskReturn(id) }
            return
        }
        if (envelope.type in setOf("task.ack", "task.resume", "step.complete")) {
            taskStore.replacementOnGlasses(id)?.let { replacementId ->
                withContext(Dispatchers.Main) { releaseReplacedTask(id, replacementId) }
                return
            }
        }
        if (serverMode && envelope.type in setOf("task.ack", "task.resume")) action { reconcileReturn(id) }
        when (envelope.type) {
            "task.ack" -> {
                val ack = ProtocolCodec.payload(envelope, TaskAckPayload::class.java) as TaskAckPayload
                withContext(Dispatchers.Main) {
                    if (!retry.onAcknowledgement(envelope) && !ack.accepted) return@withContext
                    // Older glasses send only task.ack on restart. Recover A from the
                    // archive even if B is active, without cancelling B's retry loop.
                    if (recoverTerminal(envelope, id)) return@withContext
                    val delivery = if (ack.accepted) "accepted" else if (ack.retryable) "pending" else "rejected"
                    val stored = taskStore.markDelivery(id, delivery)
                    if (stored.accepted) status.text = when {
                        ack.accepted -> "眼镜已确认任务"
                        ack.retryable -> "暂未接单，${ack.reason.orEmpty()}，稍后重试"
                        else -> "眼镜拒绝，${ack.reason.orEmpty()}，已停止自动重发"
                    }
                }
            }
            "task.start", "task.pause", "task.resume" -> {
                val ack = ProtocolCodec.payload(envelope, TaskAckPayload::class.java) as TaskAckPayload
                if (!ack.accepted) return
                if (recoverTerminal(envelope, id)) return
                if (taskStore.currentSummary()?.taskId != id) return
                withContext(Dispatchers.Main) {
                    status.text = when (envelope.type) {
                        "task.start" -> "眼镜已开始巡检"
                        "task.pause" -> "眼镜已暂停巡检"
                        else -> "眼镜已继续巡检"
                    }
                }
            }
            "step.complete" -> {
                val payload = ProtocolCodec.payload(envelope, StepCompletePayload::class.java) as StepCompletePayload
                val result = taskStore.markStepComplete(id, payload)
                if (result.requestOriginal != null) {
                    transport.requestOriginal(id, result.requestOriginal)
                    withContext(Dispatchers.Main) { status.text = "等待眼镜重传原图，步骤尚未确认" }
                    return
                }
                withContext(Dispatchers.Main) {
                    if (result.accepted) {
                        retry.confirmedByStep(id)
                        if (relay != null && !result.terminal) action { reconcileReturn(id) }
                    }
                    transport.sendStepAck(id, payload, result.accepted, result.reason)
                    if (result.terminal) {
                        // Exact last-step replay recovers A even while B occupies the active slot.
                        transport.sendTaskComplete(id)
                        InspectionSyncScheduler.enqueue(this@MainActivity)
                    }
                    status.text = when {
                        !result.accepted -> "未确认步骤，${result.reason}"
                        result.terminal -> "任务已在手机归档" + if (serverMode) "，同步状态请查看报告队列" else "，仅本地保存"
                        else -> "手机已保存第 ${payload.revision} 步"
                    }
                }
            }
            "step.draft" -> {
                val draft = ProtocolCodec.payload(envelope, StepDraftPayload::class.java) as StepDraftPayload
                val issuedAt = envelope.commandId?.substringAfterLast('-')?.toLongOrNull() ?: 0L
                val result = taskStore.markStepDraft(id, draft, issuedAt)
                if (!result.accepted) withContext(Dispatchers.Main) { status.text = getString(R.string.inspection_draft_failure, result.reason.orEmpty()) }
            }
        }
    }

    private fun history() = action {
        val rows = taskStore.loadHistory()
        if (rows.isEmpty()) {
            status.text = "暂无本地任务记录"
            return@action
        }
        val names = rows.map {
            val status = when (it.status) {
                "returned" -> "已退回 · "
                "returning" -> "退单待确认 · "
                else -> ""
            }
            "$status${it.name} · ${it.completedStepCount}/${it.totalStepCount}\n${it.taskId}"
        }
        AlertDialog.Builder(this@MainActivity).setTitle("手机任务记录").setItems(names.toTypedArray()) { _, index ->
            showReport(rows[index].taskId)
        }.setNegativeButton("关闭", null).show()
    }

    private fun showReport(id: String) = action {
        val record = taskStore.reportView(id) ?: return@action
        val report = record.report
        val reason = record.returnedReason
        val complete = report.status == "completed"
        val details = buildString {
            if (reason != null) appendLine("已退回 · $reason\n$id")
            record.serverReturn?.let {
                if (complete) appendLine("现场已完成，服务器已退回，未归档")
                appendLine("退回人 ${it.actor} · ${it.at}")
                if (record.requestedReason != null && record.requestedReason != reason)
                    appendLine("本机申请原因 ${record.requestedReason}")
            }
            for (photo in record.missingPhotos) appendLine("证据缺失或损坏 · ${photo.stepId} / ${photo.photoId}")
            if (record.missing != null && reason == null) {
                appendLine("暂不可导出。原眼镜仍在执行或等待完结时可请求重传。")
                if (complete && !record.canRecheck) appendLine("缺图步骤已由关联复检补拍，原件仍缺失，原单不可导出。")
                if (record.canRecheck) {
                    appendLine("若原任务已关闭，请先核对眼镜历史并通过授权 USB 保全原件。无法恢复时可新建复检。")
                    if (record.serverIssued) appendLine("复检不会退回或归档服务器原任务，请联系管理员核对并处理原单。")
                }
            }
            report.recheckOf?.let { appendLine("复检 · 原单 $it") }
            appendLine(when (record.demoFlag) {
                true -> "演示巡检"
                false -> "现场台账任务"
                null -> "无现场标记"
            })
            appendLine(if (record.serverIssued) "服务器领取 · 只回传原服务" else "本机或旧来源 · 不自动上传")
            appendLine("${report.asset.name} · ${report.asset.code} · ${report.assignee.name}")
            appendLine(report.generatedAt)
            appendLine("关注 ${report.flaggedStepCount} · 异常 ${report.abnormalStepCount} · 关机 ${report.shutdownStepCount}")
            appendLine("待机 ${report.standbyStepCount} · 不涉及 ${report.notApplicableStepCount}")
            val labels = mapOf("normal" to "正常", "abnormal" to "异常", "shutdown" to "关机", "standby" to "待机", "not_applicable" to "不涉及")
            report.steps.forEach { row ->
                appendLine(row.step.title)
                val item = row.completion
                if (item == null) appendLine("未完成")
                else {
                    appendLine("${labels[item.result] ?: "已确认"} ${item.note.orEmpty()} ${item.faultTime.orEmpty()} · 照片 ${row.photos.size}")
                    row.step.fields.forEach { f -> appendLine("${f.label} ${item.readings[f.id].orEmpty()} ${f.unit.orEmpty()}") }
                }
            }
        }
        val dialog = AlertDialog.Builder(this@MainActivity).setTitle(when {
            reason != null -> "已退回 · 只读记录"
            record.missing != null -> "证据异常 · 只读记录"
            complete -> "最终报告"
            else -> "进行中预览"
        })
            .setMessage(details).setNegativeButton("关闭", null)
        if (reason != null) {
            dialog.setNeutralButton("重发退单通知") { _, _ -> transport.sendTaskReturn(id) }
        } else if (record.missing != null) {
            dialog.setPositiveButton("请求原图") { _, _ -> requestOriginal(id) }
            if (relay == null && record.canRecheck && ::authoring.isInitialized)
                dialog.setNeutralButton("新建复检") { _, _ -> authoring.recheck(record) }
        } else if (record.canExport && relay == null) {
            dialog.setPositiveButton("另存 JSON") { _, _ -> exporting = id; saveJson.launch("inspection.json") }
                .setNeutralButton("证据包") { _, _ -> exporting = id; saveZip.launch("inspection.zip") }
        }
        dialog.show()
    }

    private fun requestOriginal(id: String) = action {
        if (!transport.canSend()) {
            status.text = "请先连接原眼镜"
            return@action
        }
        val record = taskStore.reportView(id)
        val photo = record?.missing
        if (photo == null || record.returnedReason != null) {
            status.text = "原单状态已变化，请重新打开记录核对"
            return@action
        }
        transport.requestOriginal(id, photo)
        status.text = "请重新打开历史核对原图。若眼镜任务已关闭，请保全原件或复检"
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("exporting", exporting)
        super.onSaveInstanceState(outState)
    }

    private fun write(uri: Uri?, zip: Boolean) {
        val id = exporting
        exporting = null
        if (uri == null || id == null) {
            status.text = "已取消导出"
            return
        }
        action {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val report = checkNotNull(taskStore.reportView(id)?.takeIf { it.canExport }).report
                    val temp = File.createTempFile("report-", ".tmp", cacheDir)
                    try {
                        if (zip) temp.outputStream().use { out ->
                            EvidenceArchive.write(report, out) { photo -> taskStore.evidence(id, photo) }
                        } else temp.writeText(InspectionReportCodec.encode(report))
                        checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { out ->
                            temp.inputStream().use { it.copyTo(out) }
                        }
                    } finally { temp.delete() }
                }
            }
            status.text = if (result.isSuccess) {
                if (zip) "已另存报告及照片证据包" else "已另存 JSON，照片仅含引用"
            } else "导出未完成，请检查照片是否缺失或损坏、目标位置及空间"
        }
    }

    private fun credentials() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            hint = "输入短期令牌，留空清除"
        }
        AlertDialog.Builder(this).setTitle("仅本进程使用，最长 8 小时").setView(input)
            .setPositiveButton("确认") { _, _ ->
                SyncSession.update(input.text.toString())
                input.text.clear()
                status.text = if (SyncSession.token() == null) "会话凭证已清除" else "会话凭证已录入，授权状态待服务器确认"
                InspectionSyncScheduler.enqueue(this)
            }.setNegativeButton("取消", null).show()
    }

    private fun fetch() = action {
        val token = SyncSession.token()
        if (token == null) {
            status.text = "请先输入本次会话凭证"
            return@action
        }
        val session = SyncSession.currentGeneration()
        reconcileReturn()
        if (session != SyncSession.currentGeneration() || SyncSession.token() != token) return@action
        if (taskStore.returnCandidate()?.pendingReason != null) {
            status.text = if (relay != null) "等待管理员审批" else "原任务仍待退单确认，请点击重试退单"
            return@action
        }
        relay?.let { shift ->
            val next = withContext(Dispatchers.IO) { shift.api.next(checkNotNull(shift.employee)) }
            if (!shift.current) return@action
            if (next == null) { status.text = "暂无本人任务"; return@action }
            if (!::catalog.isInitialized) { status.text = "请在台账加载后重新领取"; return@action }
            val field = next.payload.copy(demo = false)
            val payload = if (next.payload.demo == null && catalog.matchesSiteTask(field)) field else next.payload
            previewTask(ImportedTaskDispatch(next.taskId, payload), true)
            return@action
        }
        val result = InspectionServerClient.nextTask(BuildConfig.REPORT_SYNC_URL, token)
        val raw = result.getOrNull()
        if (raw == null) {
            status.text = if (result.isSuccess) "暂无服务器任务" else "领取失败，请检查服务地址、授权和网络"
            return@action
        }
        val item = withContext(Dispatchers.IO) { TaskDispatchFileParser.parse(raw) }
        if (SyncSession.token() != token || session != SyncSession.currentGeneration()) {
            status.text = "会话已变化，请重新领取任务"
            return@action
        }
        item.onSuccess {
            when {
                !::catalog.isInitialized -> status.text = "请在台账加载后重新领取"
                it.payload.demo == true -> status.text = "服务器返回演示任务，已阻止自动归档"
                else -> {
                    // v1 servers omit demo. Mark a field task only when the private
                    // catalog independently confirms its complete assignment.
                    val site = it.payload.copy(demo = false)
                    val assignment = if (it.payload.demo == null && catalog.matchesSiteTask(site))
                        it.copy(payload = site) else it
                    previewTask(assignment, true)
                }
            }
        }.onFailure { status.text = "服务器任务格式无效" }
    }

    private fun retryUpload(rejected: Boolean) = action {
        if (SyncSession.token() == null) status.text = "请先输入本次会话凭证"
        else if (PhoneSyncStore(this@MainActivity, InspectionDatabase.scoped(this@MainActivity, taskStore.scope),
                BuildConfig.REPORT_SYNC_URL, taskStore.scope).retryUnfinished(rejected)) {
            InspectionSyncScheduler.enqueue(this@MainActivity)
            status.text = "已请求后台重试，请查看报告同步状态"
        } else status.text = "队列变更未保存，请重试"
    }

    private fun syncStatus() = action {
        val rows = syncStore.load()
        if (!serverMode) {
            status.text = getString(R.string.inspection_local_archive, rows.size)
            return@action
        }
        val labels = mapOf("pending" to "待发送", "sending" to "发送中", "failed" to "可重试",
            "returned" to "服务器已退回", "rejected" to "永久拒绝", "succeeded" to "服务器已接收", "local" to "仅本地保存",
            "other" to "原服务不匹配或记录异常")
        val states = rows.map { entry ->
            val key = when {
                entry.state in setOf(InspectionSyncEntry.STATE_SUCCEEDED, InspectionSyncEntry.STATE_RETURNED) -> entry.state
                entry.serverBinding == null -> "local"
                !ReportOrigin.matches(entry, BuildConfig.REPORT_SYNC_URL) -> "other"
                else -> entry.state
            }
            entry.taskId to key
        }
        val summary = labels.entries.joinToString(" · ") { (key, label) -> "$label ${states.count { it.second == key }}" }
        val session = if (SyncSession.token() == null) "等待会话凭证\n" else ""
        AlertDialog.Builder(this@MainActivity).setTitle("报告与照片同步")
            .setMessage(session + summary + "\n" + states.joinToString("\n") { (id, state) -> "$id · ${labels[state]}" })
            .setPositiveButton("关闭", null).show()
    }

    override fun onResume() {
        super.onResume()
        val active = relay ?: return
        active.resume()
        if (!active.current || !::taskStore.isInitialized) return
        refreshShift?.cancel()
        refreshShift = lifecycleScope.launch {
            while (isActive && active.current) {
                action {
                    if (taskStore.returnCandidate() == null) {
                        // The inbox might be empty. Still verify the shift on a shared phone.
                        withContext(Dispatchers.IO) { active.api.checkSession(checkNotNull(active.employee)) }
                    } else reconcileReturn()
                }.join()
                delay(30_000)
            }
        }
    }

    override fun onPause() {
        refreshShift?.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        relay?.close()
        retry.close()
        main.removeCallbacksAndMessages(null)
        if (::preview.isInitialized) preview.dismiss()
        if (::transport.isInitialized) transport.release()
        super.onDestroy()
    }
}
