package com.inspection.demo.phone

import android.content.Intent
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class PhoneImportUiTest {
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
        installSqliteForLinuxArm()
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
}
