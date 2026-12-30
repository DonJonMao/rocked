package com.inspection.demo.phone

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.work.testing.WorkManagerTestInitHelper
import com.inspection.demo.testing.Fixture
import com.inspection.demo.testing.awaitScreen
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class ManagedPhoneUiTest {
    private fun views(v: View): List<View> = listOf(v) + if (v is ViewGroup)
        (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    @Test fun relayLoginClaimAndAck() {
        installSqliteForLinuxArm()
        WorkManagerTestInitHelper.initializeTestWorkManager(RuntimeEnvironment.getApplication())
        SyncSession.update("")
        assertTrue(BuildConfig.EMPLOYEE_RELAY)
        Fixture(BuildConfig.REPORT_SYNC_URL.removeSuffix("/reports"), "phone").use { fixture ->
            RuntimeEnvironment.getApplication().getSharedPreferences("relay-terminal", Context.MODE_PRIVATE)
                .edit().putString("id", fixture.terminal).commit()
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            fun screen() = views(controller.get().window.decorView)
            fun text() = screen().filterIsInstance<TextView>().joinToString(" ") { it.text }
            fun tap(name: String) = screen().filterIsInstance<Button>().first { it.text == name }.performClick()
            try {
                assertTrue(text().contains(fixture.terminal))
                screen().filterIsInstance<EditText>().single().setText(fixture.code)
                tap("员工登录")
                awaitScreen("relay authenticated") {
                    if (text().contains("操作未完成")) error("relay store or worker initialization failed")
                    SyncSession.worker() != null && text().contains("手机暂无任务")
                }
                assertFalse(text().contains("导入 Web"))
                assertFalse(text().contains("新建"))
                assertFalse(text().contains("历史记录与导出"))
                tap("领取服务器任务")
                awaitScreen("assignment preview") { ShadowDialog.getLatestDialog()?.isShowing == true }
                val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                awaitScreen("acknowledgement committed") { text().contains("手机已保存，待发送") }
                val who = checkNotNull(SyncSession.worker())
                val host = controller.get()
                val db = InspectionDatabase.scoped(host, who.scope)
                val entry = kotlinx.coroutines.runBlocking { PhoneTaskStore(host, db, who).currentSummary() }
                assertEquals(fixture.task, entry?.taskId)
                assertEquals(who.employeeId, entry?.payload?.assignee?.id)
                tap("退出当班登录")
                awaitScreen("login after logout") { SyncSession.worker() == null && text().contains("员工登录") }
            } finally {
                controller.pause().stop().destroy()
                SyncSession.update("")
            }
        }
    }
}
