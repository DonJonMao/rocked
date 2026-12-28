package com.inspection.demo.phone

import android.content.Intent
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.core.view.descendants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class PhoneImportUiTest {
    @Before fun resetPhoneHistory() {
        installSqliteForLinuxArm()
        // The Activity uses a process-wide Room instance across Robolectric methods.
        val db = InspectionDatabase.get(RuntimeEnvironment.getApplication())
        runBlocking(Dispatchers.IO) { db.clearAllTables() }
    }

    private fun incoming() = Intent(Intent.ACTION_SEND)
        .putExtra(Intent.EXTRA_TEXT, File("../../protocol/task-dispatch.example.json").readText())
        .setType("application/json")

    private fun await(condition: () -> Boolean) {
        repeat(400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail("Timed out waiting for Android UI or Room")
    }

    @Test fun cancellingAndRotatingNeverSaveAndExplicitConfirmationIsIdempotent() {
        val ui = Robolectric.buildActivity(MainActivity::class.java, incoming()).setup()
        val store = PhoneTaskStore(ui.get())
        fun dialog(): AlertDialog {
            await { ShadowDialog.getLatestDialog()?.isShowing == true }
            return ShadowDialog.getLatestDialog() as AlertDialog
        }
        assertNull(runBlocking { store.load() })
        dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        ui.recreate()
        assertNull(runBlocking { store.load() })
        ui.newIntent(incoming())
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { runBlocking { store.load() } != null }
        val before = runBlocking { store.load()!! }
        assertEquals("pending", before.delivery)
        ui.newIntent(incoming())
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(before, runBlocking { store.load() })
        assertEquals(1, runBlocking { store.loadHistory().size })
        ui.pause().stop().destroy()
    }

    @Test fun returningAnImportedTaskRequiresConfirmationAndRetainsItsReason() {
        val ui = Robolectric.buildActivity(MainActivity::class.java, incoming()).setup()
        val store = PhoneTaskStore(ui.get())
        fun dialog(): AlertDialog {
            await { ShadowDialog.getLatestDialog()?.isShowing == true }
            return ShadowDialog.getLatestDialog() as AlertDialog
        }
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { runBlocking { store.load() } != null }
        val id = runBlocking { store.load()!!.taskId }
        val button = (ui.get().window.decorView as ViewGroup).descendants
            .filterIsInstance<Button>().single { it.text.startsWith("退回未完成任务") }
        button.performClick()
        dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(id, runBlocking { store.load()!!.taskId })
        button.performClick()
        val confirm = dialog()
        (confirm.window!!.decorView as ViewGroup).descendants.filterIsInstance<EditText>()
            .single().setText("误领任务")
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { runBlocking { store.returnedReason(id) } == "误领任务" }
        assertNull(runBlocking { store.load() })
        assertEquals("returned", runBlocking { store.loadHistory().single().status })
        ui.pause().stop().destroy()
    }
}
