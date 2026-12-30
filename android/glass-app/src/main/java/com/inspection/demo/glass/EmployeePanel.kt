package com.inspection.demo.glass

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.inspection.demo.protocol.Building4Catalog
import com.inspection.demo.protocol.EmployeeApi
import com.inspection.demo.protocol.EmployeeSession
import com.inspection.demo.protocol.ServiceProblem
import java.io.IOException
import java.util.concurrent.Executors
import javax.net.ssl.SSLException

/** Only a direct build enters this panel. Staff cannot reach the demo builder,
 * phone pairing, unscoped history, public export, or local assignment overrides. */
internal class EmployeePanel(
    private val activity: MainActivity,
    private val service: String,
    private val ready: (EmployeeInbox) -> Unit,
    private val redraw: (String) -> Unit,
) {
    private val ui get() = activity.screen
    private val main = Handler(Looper.getMainLooper())
    private val network = Executors.newSingleThreadExecutor()
    private val terminal by lazy {
        val prefs = activity.getSharedPreferences("managed-device", Context.MODE_PRIVATE)
        prefs.getString("id", null) ?: ("g-" + uuid().replace("-", "").take(12)).also {
            check(prefs.edit().putString("id", it).commit())
        }
    }
    @Volatile private var closed = false
    @Volatile private var deadline = Long.MAX_VALUE
    private var foreground = false
    private var running = false
    private var scheduled = false
    private var session: EmployeeSession? = null
    private val api = EmployeeApi(service) { !closed && SystemClock.elapsedRealtime() < deadline }
    private val tick = Runnable { sync() }
    private val expire = Runnable { end("当班登录已过期，请重新登录") }
    lateinit var inbox: EmployeeInbox
        private set

    fun start() {
        ui.progress("员工巡检  /  直连")
        ui.show("员工登录", "终端编号  $terminal\n请管理员为本人和本终端签发 8 位登录码。", listOf(
            Action("输入登录码") { enter("") },
            Action("查看连接信息") { readPages(ui, "连接信息", "$service\n$terminal") { start() } },
            Action("退出", activity::finish)
        ), onBack = activity::finish)
    }

    private fun enter(value: String, selected: Int = 0) {
        val actions = buildList {
            if (value.length == 8) add(Action("登录") { authenticate(value) })
            else "0123456789".forEachIndexed { i, c ->
                add(Action(c.toString()) { enter(value + c, if (value.length == 7) 0 else i) })
            }
            if (value.isNotEmpty()) add(Action("退格") { enter(value.dropLast(1)) })
            add(Action("取消", ::start))
        }
        ui.show("登录码  ${value.length} / 8", "终端  $terminal\n" + "● ".repeat(value.length) +
            "— ".repeat(8 - value.length), actions, selected, onBack = ::start)
    }

    private fun authenticate(code: String) {
        if (closed || running) return
        ui.busy = true
        ui.status("核对员工与终端…")
        running = true
        network.execute {
            val result = runCatching {
                val who = api.signIn(terminal, code)
                val catalog = activity.assets.open("building4-catalog.json").bufferedReader().use { Building4Catalog(it) }
                who to EmployeeInbox(activity.applicationContext, who, api, catalog)
            }
            main.post {
                if (closed) {
                    result.getOrNull()?.first?.let { signedIn ->
                        Thread { runCatching { EmployeeApi(service).logout(signedIn) } }.start()
                    }
                    return@post
                }
                running = false
                ui.busy = false
                ui.status("")
                result.fold({ (who, store) ->
                    val remaining = who.remainingMillis()
                    if (remaining <= 0) {
                        network.execute { runCatching { api.logout(who) } }
                        start()
                        ui.error("请核对眼镜时间后重新登录")
                        return@post
                    }
                    deadline = SystemClock.elapsedRealtime() + remaining
                    main.postDelayed(expire, remaining)
                    session = who
                    inbox = store
                    ready(store)
                }, { error ->
                    start()
                    ui.error(if (error is ServiceProblem && error.status == 401) "核对编号和登录码，或请管理员重新签发" else hint(error))
                })
            }
        }
    }

    fun resume() {
        foreground = true
        if (SystemClock.elapsedRealtime() >= deadline) expire.run()
        else if (session != null) sync()
    }

    fun pause() {
        foreground = false
        main.removeCallbacks(tick)
    }

    fun close() {
        val previous = session
        session = null
        closed = true
        main.removeCallbacksAndMessages(null)
        if (previous != null) network.execute { runCatching { EmployeeApi(service).logout(previous) } }
        network.shutdown()
    }

    private fun end(message: String) {
        if (closed) return
        val previous = session
        session = null
        val revoke = previous != null && SystemClock.elapsedRealtime() < deadline
        closed = true
        main.removeCallbacksAndMessages(null)
        ui.progress("员工巡检")
        ui.status("")
        android.widget.Toast.makeText(activity.applicationContext, message, android.widget.Toast.LENGTH_SHORT).show()
        ui.busy = false
        // Destroy the Activity immediately to remove old views and in-flight callbacks.
        if (revoke) network.execute { runCatching { EmployeeApi(service).logout(checkNotNull(previous)) } }
        activity.recreate()
    }

    fun home(saved: Job?, history: List<Job>, unreadable: Int, resume: () -> Unit, reports: () -> Unit, device: () -> Unit) {
        val who = session ?: return
        val pending = history.count { it.finished != null && inbox.state(it.id) !in setOf("returned", "complete") }
        ui.progress("${who.name}  /  ${who.employeeId}")
        val detail = when {
            unreadable != 0 -> "有 $unreadable 份记录无法读取，已暂停领取"
            saved != null -> "${saved.task.asset.name}  ${inbox.label(saved.id)}"
            pending > 0 -> "$pending 份本地报告待归档"
            else -> "等待本人任务，每 30 秒检查一次"
        }
        ui.show("员工巡检", "$detail\n终端  $terminal", buildList {
            if (saved != null) add(Action("查看当前任务", resume))
            add(Action("领取与同步") { sync(manual = true) })
            add(Action("本人历史报告", reports))
            add(Action("设备检查", device))
            add(Action("退出登录") { signOut { home(saved, history, unreadable, resume, reports, device) } })
            add(Action("关闭应用", activity::finish))
        }, onBack = activity::finish)
    }

    fun signOut(back: () -> Unit) {
        ui.show("退出本班", "本人草稿和待归档记录保留。再次进入需重新登录。", listOf(
            Action("取消", back), Action("确认退出") { end("退出成功") }
        ), onBack = back)
    }

    fun locked(job: Job, home: () -> Unit): Boolean {
        val state = inbox.state(job.id)
        if (state == "received") return false
        ui.show(inbox.label(job.id), "${job.task.asset.name}\n" + when (state) {
            "new" -> "已保存，等待服务器确认领取"
            "pending" -> "管理员审批后才能继续。原单和照片已保留。"
            else -> inbox.note(job.id)
        }, listOf(Action("核对服务器状态") { sync(manual = true) }, Action("返回工作台", home)), onBack = home)
        return true
    }

    fun request(saved: Job, back: () -> Unit) {
        ui.show("申请退单", "请选原因。管理员审批前原单仍保留。", listOf(Action("取消", back)) +
            listOf("派单对象有误", "现场条件不满足", "需更换执行人", "原件缺失，需复检").map { reason ->
                Action(reason) {
                    ui.show("确认申请", reason, listOf(Action("取消", back),
                        Action("提交申请") { sync(manual = true, request = saved to reason) }), onBack = back)
                }
            }, onBack = back)
    }

    private fun hint(error: Throwable): String = when (error) {
        is ServiceProblem -> when (error.status) {
            409 -> "状态冲突，请核对服务器"
            422 -> "数据校验失败，请联系管理员"
            else -> "同步未完成 HTTP ${error.status}"
        }
        is SSLException -> "请核对服务器证书与眼镜时间"
        is IOException -> "暂未同步，请核对网络和存储"
        else -> "同步失败，请核对记录和照片"
    }

    /** Local disk writes remain available offline and never queue behind the network. */
    fun sync(manual: Boolean = false, request: Pair<Job, String>? = null) {
        if (closed || session == null || !foreground) return
        if (running) {
            if (request != null) ui.error("正在同步，请稍后再提交")
            else { scheduled = true; if (manual) ui.status("正在同步…") }
            return
        }
        main.removeCallbacks(tick)
        running = true
        val current = activity.job
        val id = current?.id
        val state = id?.let(inbox::state)
        val pull = current == null
        if (manual) ui.status("正在同步…")
        network.execute {
            val result = runCatching {
                if (request != null) inbox.requestReturn(request.first, request.second) else inbox.sync(pull)
            }
            val active = runCatching { inbox.store.load().firstOrNull { it.active }?.id }.getOrNull()
            main.post {
                if (closed) return@post
                running = false
                val error = result.exceptionOrNull()
                if (error is ServiceProblem && error.status in setOf(401, 403)) {
                    end("会话失效，请重新登录")
                    return@post
                }
                val updated = id?.let(inbox::state)
                val changed = state != updated || (active != null && active != id) || updated == "returned"
                val notice = when {
                    error != null -> hint(error)
                    request != null -> "已申请，等待管理员审批"
                    state == "pending" && updated == "received" -> "已驳回，可继续执行"
                    updated == "complete" -> "服务器已归档"
                    active == null -> "已同步，暂无待领任务"
                    else -> "已同步"
                }
                if (changed || manual && error == null && request == null) redraw(notice)
                else if (manual || error != null || updated == "complete") ui.status(notice)
                if (foreground) main.postDelayed(tick, if (scheduled) 200L else 30_000L)
                scheduled = false
            }
        }
    }
}
