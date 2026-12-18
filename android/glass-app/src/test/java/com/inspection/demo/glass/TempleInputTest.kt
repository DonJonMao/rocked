package com.inspection.demo.glass

import android.Manifest
import android.os.Looper
import android.view.KeyEvent
import com.inspection.demo.protocol.Building4Catalog
import com.inspection.demo.protocol.InspectionSchedule
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h640dp-mdpi")
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class TempleInputTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val catalog get() = Building4Catalog(File("../../seed/building4-catalog.json").bufferedReader())
    private val screen by lazy { TempleScreen(context) }
    private val keys = TempleKeys { screen.handle(it) }
    private var swipes = 0
    private var taps = 0
    private var typed = ""
    private var confirmed = false

    private fun key(keyCode: Int) {
        keys.key(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        keys.key(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    // Use actual menu ordering and focus. Only the test driver looks ahead to choose a direction.
    private fun labels(): List<String> {
        val field = TempleScreen::class.java.getDeclaredField("actions").apply { isAccessible = true }
        return (field.get(screen) as List<*>).map { (it as Action).label }
    }

    private fun select(label: String) {
        val choices = labels()
        val index = choices.indexOf(label)
        check(index >= 0) { "Cannot reach $label from $choices" }
        val forwards = (index - choices.indexOf(screen.selected) + choices.size) % choices.size
        val backwards = choices.size - forwards
        repeat(minOf(forwards, backwards)) {
            swipes++
            key(if (forwards <= backwards) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
        }
        assertEquals(label, screen.selected)
        taps++
        key(KeyEvent.KEYCODE_ENTER)
    }

    private fun start(value: String = "") {
        taps = 0
        swipes = 0
        typed = value
        confirmed = false
        TempleEditor(screen, "现场资产码", "code", value, { current, resume ->
            typed = current
            resume()
        }) { confirmed = true }.open()
        assertEquals(value, typed)
        assertFalse(confirmed)
    }

    private fun enter(char: Char) {
        if (char in 'A'..'Z') {
            val group = labels().firstOrNull { it.startsWith("大写 ") && char in it }
            select(group ?: "ABC 字母")
        }
        select(char.toString())
    }

    // Exact two-direction model in the review kit. It has no knowledge of the new menu.
    private fun original(value: String): Pair<Int, Int> {
        fun distance(i: Int, j: Int, n: Int) = minOf((i - j + n) % n, (j - i + n) % n)
        var previous = 0
        var moves = 0
        var clicks = 1
        for (char in value) {
            val letter = char in 'A'..'Z'
            val target = if (letter) 13 else "0123456789-".indexOf(char) + 2
            moves += distance(previous, target, 18)
            if (letter) moves += distance(0, char - 'A', 26)
            clicks += if (letter) 2 else 1
            previous = target
        }
        return moves + distance(previous, 0, 18) to clicks
    }

    @Test fun allThirtyCodesUseFewerActionsAndWrongCodeCannotAdvance() {
        val seed = catalog
        val counts = mutableListOf<Pair<Int, Int>>()
        seed.listTemplates().forEach { template ->
            seed.listAssets(template.id).forEach { asset ->
                val task = seed.loadTask(template.id, asset.id, "entry",
                    schedule = InspectionSchedule("2026-12-18", "03:00", "夜班"))
                start()
                asset.code.forEachIndexed { index, char ->
                    enter(char)
                    assertEquals(asset.code.take(index + 1), typed)
                    assertFalse(confirmed)
                }
                select("确认输入")
                assertTrue(confirmed)
                val ready = Job("entry", task, true, draft = Draft(assetCode = typed, confirmed = true))
                val candidate = ready.candidate()
                assertTrue(ready.errors(candidate).isEmpty())
                val wrong = candidate.copy(assetCode = typed + "X")
                assertTrue(ready.errors(wrong).any { it.contains("资产码") })
                assertThrows(IllegalStateException::class.java) { ready.submit(wrong) }
                val (beforeSwipes, beforeTaps) = original(asset.code)
                println("TEMPLE ${asset.code} $beforeSwipes $beforeTaps $swipes $taps wrong=rejected")
                counts += (beforeSwipes + beforeTaps) to (swipes + taps)
            }
        }
        assertEquals(30, counts.size)
        assertEquals(85 to 21, original("B4-CHILLER-1"))
        assertTrue("Not faster: $counts", counts.all { (old, new) -> new < old })
    }

    @Test fun mixedCasePunctuationBackspaceAndLengthLimitPreserveText() {
        start("a".repeat(252))
        select("abc 字母")
        select("b")
        select("符号 / 空格")
        select("空格")
        enter('8')
        select("退格")
        enter('-')
        enter('Z')
        assertEquals("a".repeat(252) + "b -Z", typed)
        enter('1')
        assertEquals("a".repeat(252) + "b -Z", typed)
        assertTrue(screen.message.contains("256"))
        select("确认输入")
        assertTrue(confirmed)
    }

    @Test fun missingCameraFileHasActionableErrorAndNoEvidence() {
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA)
        File(context.filesDir, "inspections").deleteRecursively()
        val task = catalog.loadTask("chiller", taskId = "shot",
            schedule = InspectionSchedule("2026-12-18", "03:00", "夜班"))
        val job = Job("shot", task, true, draft = Draft(assetCode = task.asset.code, confirmed = true))
        GlassTaskStore(context).save(null, job.submit(job.candidate()))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val ui = activity.screen
            fun idle() {
                MainActivity.disk.submit {}.get(10, TimeUnit.SECONDS)
                shadowOf(Looper.getMainLooper()).idle()
            }
            idle()
            activity.camera = Camera { _, complete -> complete(true) }
            repeat(40) { if (!ui.selected.startsWith("拍照")) ui.handle(1) }
            assertTrue(ui.selected.startsWith("拍照"))
            ui.handle(0)
            idle()
            for (attempt in 1..200) {
                Thread.sleep(10)
                idle()
                if (!ui.message.contains("拍摄中") && ui.message.isNotEmpty()) break
            }
            assertTrue(ui.message, ui.message.contains("文件不可读"))
            assertTrue(activity.job!!.photos.isEmpty())
            assertNotNull(activity.job!!.capture)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
