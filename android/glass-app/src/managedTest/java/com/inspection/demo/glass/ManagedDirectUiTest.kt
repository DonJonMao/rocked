package com.inspection.demo.glass

import android.content.Context
import android.view.WindowManager
import android.widget.TextView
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
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h640dp-mdpi")
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class ManagedDirectUiTest {
    @Test fun loginClaimStartAndFileReturnRequest() {
        Fixture(BuildConfig.DIRECT_URL, "glass").use { fixture ->
            RuntimeEnvironment.getApplication().getSharedPreferences("managed-device", Context.MODE_PRIVATE)
                .edit().putString("id", fixture.terminal).commit()
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            val activity = controller.get()
            val screen = activity.screen
            fun text() = (0 until screen.childCount).map(screen::getChildAt).filterIsInstance<TextView>()
                .joinToString(" ") { it.text }
            fun tap(label: String) {
                awaitScreen("screen idle") { !screen.busy }
                repeat(35) {
                    if (screen.selected == label) {
                        screen.handle(0)
                        return
                    }
                    screen.handle(1)
                }
                error("Could not find expected command")
            }
            try {
                assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                assertTrue(text().contains(fixture.terminal))
                assertFalse(text().contains("本机巡检"))
                tap("输入登录码")
                fixture.code.forEach { tap(it.toString()) }
                assertFalse(text().contains(fixture.code))
                tap("登录")
                awaitScreen("server assignment after sign-in") {
                    !screen.busy && screen.selected == "开始巡检" && activity.job?.id == fixture.task
                }
                val job = checkNotNull(activity.job)
                assertNotNull(job.employeeScope)
                assertFalse(job.canStop)
                tap("开始巡检")
                awaitScreen("saved work") { !screen.busy && screen.selected.startsWith("现场资产码") }
                val stored = GlassTaskStore(activity, job.employeeScope).load().single()
                assertTrue(stored.started)
                assertEquals(fixture.task, stored.id)
                tap("申请退单")
                tap("派单对象有误")
                tap("提交申请")
                awaitScreen("manager approval") { !screen.busy && text().contains("待审批退单") }
                assertTrue(GlassTaskStore(activity, job.employeeScope).load().single().active)
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }
}
