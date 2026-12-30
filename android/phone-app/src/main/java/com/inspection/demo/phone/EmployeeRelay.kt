package com.inspection.demo.phone

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.inspection.demo.protocol.EmployeeApi
import com.inspection.demo.protocol.EmployeeSession
import com.inspection.demo.protocol.ServiceProblem
import kotlinx.coroutines.*
import java.io.IOException
import java.util.UUID

/** The issuing service chooses both the employee and the receiving terminal.
 * Only the immutable session object survives rotation, never process death. */
internal class EmployeeRelay(private val host: MainActivity, private val endpoint: String) {
    private val base = endpoint.removeSuffix("/reports")
    private val main = Handler(Looper.getMainLooper())
    val employee = SyncSession.worker()
    val current get() = employee != null && SyncSession.worker() === employee
    val api = EmployeeApi(base) { current }
    private val expire = Runnable { leave("当班会话已过期，请重新登录") }
    private var leaving = false

    fun open(): Boolean {
        host.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (employee != null && current) {
            main.postDelayed(expire, employee.remainingMillis())
            return true
        }
        val prefs = host.getSharedPreferences("relay-terminal", Context.MODE_PRIVATE)
        val terminal = prefs.getString("id", null) ?: ("p-" + UUID.randomUUID().toString().replace("-", "").take(12)).also {
            check(prefs.edit().putString("id", it).commit())
        }
        val message = TextView(host).apply { textSize = 16f }
        val input = EditText(host).apply {
            hint = "8 位登录码"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(8))
            isSaveEnabled = false
            if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val login = Button(host).apply { text = "员工登录" }
        val content = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
            addView(TextView(host).apply { text = "员工巡检 · 手机中转"; textSize = 24f })
            addView(TextView(host).apply {
                text = host.getString(R.string.inspection_login_help, terminal)
                textSize = 18f
            })
            addView(input)
            addView(login)
            addView(message)
        }
        host.setContentView(ScrollView(host).apply { addView(content) })
        login.setOnClickListener {
            val code = input.text.toString()
            input.text.clear()
            if (!code.matches(Regex("[0-9]{8}"))) {
                message.text = "请输入 8 位数字"
                return@setOnClickListener
            }
            login.isEnabled = false
            message.text = "正在核对员工与终端…"
            host.lifecycleScope.launch {
                try {
                    val worker = withContext(Dispatchers.IO) { EmployeeApi(base).signIn(terminal, code) }
                    SyncSession.begin(worker, endpoint)
                    host.recreate()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    message.text = when (error) {
                        is ServiceProblem -> "请核对编号和登录码，或请管理员重新签发"
                        is IOException -> "暂时无法连接，请核对网络和服务器证书"
                        else -> "无法登录，请核对本机时间和服务器设置"
                    }
                    login.isEnabled = true
                }
            }
        }
        return false
    }

    fun resume() {
        if (employee != null && !current) leave("当班会话已过期，请重新登录")
    }

    fun close() {
        main.removeCallbacksAndMessages(null)
        if (host.isFinishing) revoke()
    }

    private fun revoke() {
        val previous = employee ?: return
        if (!current) return
        SyncSession.update("")
        // Logout must not depend on the Activity's soon-to-be-cancelled scope.
        Thread { runCatching { EmployeeApi(base).logout(previous) } }.start()
    }

    fun leave(message: String = "已退出当班登录") {
        if (leaving) return
        leaving = true
        revoke()
        Toast.makeText(host.applicationContext, message, Toast.LENGTH_SHORT).show()
        host.recreate()
    }

    fun problem(error: ServiceProblem): String {
        if (error.status == 401 || error.status == 403) leave("会话失效，请重新登录")
        return if (error.status == 409) "状态有变，请重新核对任务" else "同步未完成（HTTP ${error.status}）"
    }
}
