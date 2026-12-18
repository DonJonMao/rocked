package com.inspection.demo.glass

import android.content.ContentValues
import android.content.ContentProvider
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.View
import android.widget.TextView
import com.inspection.demo.protocol.*
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class GlassDisplayTest {
    private fun runLayout(density: Int) {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(density, context.resources.displayMetrics.densityDpi)
        val view = TempleScreen(context)
        var chosen = 0
        view.show("循环泵 · 冷冻泵与冷却泵功率", "选择当前读数\n单位 kW，请保留仪表原始值",
            listOf("冷冻泵功率 1.25", "冷却泵功率 -1.25", "正常", "异常", "关机", "待机",
                "不涉及", "拍照", "完成本项").mapIndexed { index, label -> Action(label) { chosen = index } }) {}
        view.error("冷冻泵功率必须为有效数字")
        val error = view.message
        val bounds = mutableListOf<String>()
        repeat(9) { index ->
            view.measure(View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 480, 640)
            val selected = (0 until view.childCount).map(view::getChildAt).filterIsInstance<TextView>()
                .single { it.visibility == View.VISIBLE && it.text.startsWith("▶") }
            bounds += "${selected.top}-${selected.bottom}"
            assertTrue(selected.top >= 160 && selected.bottom <= 560)
            assertTrue(selected.width <= 480)
            assertTrue(selected.text.endsWith(view.selected))
            view.status("第 $index 次连接回调")
            assertEquals(error, view.message)
            view.handle(0)
            assertEquals(index, chosen)
            view.handle(1)
        }
        println("480x640 densityDpi=$density focus=$bounds")
    }

    @Test @Config(qualifiers = "w480dp-h640dp-mdpi")
    fun mdpi() = runLayout(160)

    @Test @Config(qualifiers = "w240dp-h320dp-xhdpi")
    fun xhdpi() = runLayout(320)

    @Test fun downloadsProviderPublishesOnlyClosedVerifiedArchiveAndRollsBackOnFailure() {
        val app = RuntimeEnvironment.getApplication()
        val store = GlassTaskStore(app)
        val task = Building4Catalog(app.assets.open("building4-catalog.json").bufferedReader()).loadTask(
            taskId = "sample", schedule = InspectionSchedule("2026-12-18", "03:00", "夜班"))
        var saved = Job("sample", task, true)
        task.steps.forEach { step ->
            val data = if (step.type == "photo_check") Draft(result = "standby", note = "备用设备")
                else Draft(confirmed = true, assetCode = task.asset.code.takeIf { step.type == "asset_check" })
            saved = saved.copy(draft = data).let { it.submit(it.candidate()) }
        }
        val report = checkNotNull(saved.report)
        val file = File(app.cacheDir, "download")
        var pending = false
        var withdrawn = false
        var full = false
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/zip"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri {
                assertEquals(MediaStore.Downloads.EXTERNAL_CONTENT_URI, uri)
                pending = values!!.getAsInteger("is_pending") == 1
                assertEquals("Download/Glass3/", values.getAsString("relative_path"))
                return Uri.withAppendedPath(uri, "123")
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                check(pending)
                if (mode == "r") {
                    if (full) file.writeBytes(byteArrayOf(0))
                    return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                }
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY or
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
            }
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
                ZipFile(file).use { assertNotNull(it.getEntry("manifest.json")) }
                pending = values!!.getAsInteger("is_pending") != 0
                return 1
            }
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
                withdrawn = true
                return 1
            }
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", provider)
        assertTrue(exportReport(app, report, store).matches(Regex("Glass3-[a-f0-9]{12}\\.zip")))
        assertFalse(pending || withdrawn)
        full = true
        assertThrows(Exception::class.java) { exportReport(app, report, store) }
        assertTrue(withdrawn)
    }
}
