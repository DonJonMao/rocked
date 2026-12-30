package com.inspection.demo.glass

import android.widget.TextView
import com.inspection.demo.protocol.ProtocolCodec
import com.inspection.demo.testing.awaitScreen
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.SQLiteMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h640dp-mdpi")
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class ManagedCompanionUiTest {
    @Test fun requiresPhoneRedispatchAfterRestartAndDoesNotOfferUnscopedHistory() {
        assertTrue(BuildConfig.EMPLOYEE_COMPANION)
        val dispatch = ProtocolCodec.decode(File("../../protocol/task-dispatch.example.json").readText())
        val scoped = dispatch.copy(deviceId = "relay-" + uuid().replace("-", ""))
        for (attempt in 1..2) {
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            val activity = controller.get()
            val screen = activity.screen
            try {
                awaitScreen("companion home") { !screen.busy && screen.selected == "接收员工任务" }
                val labels = (0 until screen.childCount).map(screen::getChildAt).filterIsInstance<TextView>()
                    .joinToString(" ") { it.text }
                assertFalse(labels.contains("本机巡检") || labels.contains("历史报告"))
                assertNull(activity.job)
                screen.handle(0)
                activity.accept(dispatch)
                assertNull(activity.job)
                activity.accept(scoped)
                awaitScreen("scoped SDK dispatch") { !screen.busy && activity.job?.id == dispatch.taskId }
                assertFalse(checkNotNull(activity.job).local)
                if (attempt == 1) {
                    assertEquals("开始巡检", screen.selected)
                    screen.handle(0)
                    awaitScreen("started") { !screen.busy && activity.job?.started == true }
                } else {
                    assertTrue(checkNotNull(activity.job).started)
                    assertTrue(screen.selected.startsWith("现场资产码"))
                }
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }
}
