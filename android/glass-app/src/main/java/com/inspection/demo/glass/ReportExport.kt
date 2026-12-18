package com.inspection.demo.glass

import java.security.DigestOutputStream
import java.security.MessageDigest
import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import com.inspection.demo.protocol.EvidenceArchive
import com.inspection.demo.protocol.InspectionReport

internal fun exportReport(context: Context, report: InspectionReport, store: GlassTaskStore): String {
    require(report.status == "completed")
    val resolver = context.contentResolver
    val name = "Glass3-${uuid().replace("-", "").take(12)}.zip"
    val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Glass3/")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }))
    try {
        val written = MessageDigest.getInstance("SHA-256")
        DigestOutputStream(checkNotNull(resolver.openOutputStream(uri)), written).use {
            EvidenceArchive.write(report, it, store::photo)
        }
        // A provider may fail during close or report a successful partial write. Verify before publishing.
        val persisted = MessageDigest.getInstance("SHA-256")
        checkNotNull(resolver.openInputStream(uri)).use { source ->
            val buffer = ByteArray(32768)
            while (true) {
                val n = source.read(buffer)
                if (n < 0) break
                persisted.update(buffer, 0, n)
            }
        }
        check(MessageDigest.isEqual(written.digest(), persisted.digest()))
        check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        return name
    } catch (cause: Throwable) {
        runCatching { resolver.delete(uri, null, null) }
        throw cause
    }
}
