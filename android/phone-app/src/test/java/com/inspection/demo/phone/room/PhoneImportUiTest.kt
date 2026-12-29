package com.inspection.demo.phone

import android.content.Intent
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import com.inspection.demo.protocol.Building4Catalog
import com.inspection.demo.protocol.ProtocolCodec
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

    @Test fun authoringRejectsBlankAndInvalidDatesAndAllowsCorrection() {
        val ui = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = ui.get()
        val form = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var prepared: ImportedTaskDispatch? = null
        PhoneTaskAuthoring(activity, Building4Catalog(activity)) { prepared = it }.addTo(form)
        activity.setContentView(form)
        await { form.descendants.filterIsInstance<Spinner>().elementAt(1).count > 0 }
        val date = form.descendants.filterIsInstance<EditText>().first()
        val preview = form.descendants.filterIsInstance<Button>().single()
        for (invalid in listOf("", "   ", "2026-02-29")) {
            date.setText(invalid)
            preview.performClick()
            assertNotNull(date.error)
            assertNull(prepared)
        }
        date.setText("2026-02-28")
        preview.performClick()
        assertNull(date.error)
        assertEquals("2026-02-28", prepared?.payload?.schedule?.date)
        ui.pause().stop().destroy()
    }

    @Test fun previewSeparatesLegacyFilesFromMandatoryReinspectionAndNeverReleasesAnImportedParent() {
        val ui = Robolectric.buildActivity(MainActivity::class.java, incoming()).setup()
        val store = PhoneTaskStore(ui.get())
        fun dialog(): AlertDialog {
            await { ShadowDialog.getLatestDialog()?.isShowing == true }
            return ShadowDialog.getLatestDialog() as AlertDialog
        }
        fun message() = dialog().findViewById<TextView>(android.R.id.message)!!.text.toString()
        assertTrue(message().contains("仅普通巡检"))
        dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val original = TaskDispatchFileParser.parse(incoming().getStringExtra(Intent.EXTRA_TEXT)!!).getOrThrow()
        val recheck = original.payload.copy(recheckOf = original.taskId, requiredPhotoStepIds = listOf("chiller-pressure"))
        val envelope = ProtocolCodec.dispatch("external", recheck, "2026-12-23T10:15:30Z")
        ui.newIntent(incoming().putExtra(Intent.EXTRA_TEXT, ProtocolCodec.encode(envelope)))
        val text = message()
        assertTrue(text.contains(original.taskId))
        assertTrue(text.contains("chiller-pressure"))
        assertTrue(text.contains("至少 1 张"))
        assertFalse(text.contains("仅普通巡检"))
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { runBlocking { store.load()?.taskId } == "external" }
        assertNull(runBlocking { store.replacementOnGlasses(original.taskId) })
        ui.pause().stop().destroy()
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
