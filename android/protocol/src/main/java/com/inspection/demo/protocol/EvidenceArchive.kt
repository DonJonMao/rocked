package com.inspection.demo.protocol

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.gson.Gson
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Bounded, byte-verified evidence shared by the phone and the glasses. */
object EvidenceArchive {
    private val extensions = mapOf("image/jpeg" to "jpg", "image/png" to "png", "image/webp" to "webp")

    fun readLimited(input: InputStream): ByteArray {
        val buffer = ByteArray(32768)
        val out = ByteArrayOutputStream()
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(out.size() + count <= PhotoIntegrity.maxBytes) { "照片超过 10 MiB" }
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun bytes(file: File): ByteArray {
        require(file.isFile && file.length() in 1..PhotoIntegrity.maxBytes) { "照片缺失、为空或超过 10 MiB" }
        return file.inputStream().use(::readLimited)
    }

    private fun decoder(data: ByteArray): BitmapFactory.Options {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(data.inputStream(), null, opts)
        require(opts.outMimeType in extensions && opts.outHeight in 1..8192 && opts.outWidth in 1..8192 &&
            opts.outHeight.toLong() * opts.outWidth <= 16_000_000L) { "图片尺寸或格式无效" }
        val end = data.size
        val complete = when (opts.outMimeType) {
            "image/jpeg" -> end >= 4 && data[0].toInt() == -1 && data[1].toInt() == -40 &&
                data[end - 2].toInt() == -1 && data[end - 1].toInt() == -39
            "image/png" -> end > 20 && data.copyOfRange(end - 8, end).contentEquals(
                byteArrayOf(73, 69, 78, 68, -82, 66, 96, -126))
            "image/webp" -> end > 12 && String(data, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(data, 8, 4, Charsets.US_ASCII) == "WEBP" &&
                java.nio.ByteBuffer.wrap(data, 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int == end - 8
            else -> false
        }
        require(complete) { "图片截断或格式错误" }
        opts.inJustDecodeBounds = false
        opts.inSampleSize = 1
        while (maxOf(opts.outHeight, opts.outWidth) / opts.inSampleSize > 1024) opts.inSampleSize *= 2
        return opts
    }

    private fun decode(data: ByteArray, opts: BitmapFactory.Options): Bitmap =
        requireNotNull(BitmapFactory.decodeStream(data.inputStream(), null, opts)) { "照片无法解码" }

    fun describe(file: File, id: String, stepId: String): PhotoUploadPayload {
        val data = bytes(file)
        val opts = decoder(data)
        val meta = PhotoUploadPayload(id, stepId, file.name, opts.outMimeType, opts.outWidth, opts.outHeight,
            PhotoIntegrity.sha256(data), data.size.toLong())
        decode(data, opts).recycle()
        return meta
    }

    private fun checked(data: ByteArray, meta: PhotoUploadPayload): Bitmap {
        val opts = decoder(data)
        require(opts.outWidth == meta.width && opts.outHeight == meta.height && opts.outMimeType == meta.mimeType &&
            meta.sizeBytes == data.size.toLong() && !meta.sha256.isNullOrBlank() &&
            PhotoIntegrity.validate(meta, data).isEmpty()) { "照片尺寸、格式、长度或摘要不匹配" }
        return decode(data, opts)
    }

    fun verify(file: File, metadata: PhotoUploadPayload) = checked(bytes(file), metadata).recycle()
    fun preview(file: File, metadata: PhotoUploadPayload): Bitmap = checked(bytes(file), metadata)

    /** No external identifier is ever used as a member path. Write to an unpublished destination. */
    fun write(report: InspectionReport, output: OutputStream, resolve: (PhotoUploadPayload) -> File) {
        val seen = mutableSetOf<String>()
        report.requiredPhotoStepIds?.let { targets ->
            require(!report.recheckOf.isNullOrBlank() && report.recheckOf != report.taskId &&
                targets.isNotEmpty() && targets.distinct().size == targets.size &&
                targets.all { id -> report.steps.singleOrNull { it.step.id == id }?.photos?.isNotEmpty() == true }) {
                "复检原单或指定步骤的补拍照片缺失"
            }
        }
        val items = mutableListOf<Map<String, Any>>()
        val json = InspectionReportCodec.encode(report).toByteArray()
        ZipOutputStream(output.buffered()).use { zip ->
            fun member(path: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry(path).apply { time = 0 })
                zip.write(data)
                zip.closeEntry()
            }
            member("report.json", json)
            report.steps.forEachIndexed { index, row ->
                require(row.completion?.photoIds.orEmpty() == row.photos.map { it.photoId }) {
                    "第 ${index + 1} 项照片引用缺失"
                }
                row.photos.forEachIndexed { ordinal, photo ->
                    require(photo.stepId == row.step.id && seen.add(photo.photoId)) { "照片重复或归属错误" }
                    val data = try {
                        bytes(resolve(photo)).also { checked(it, photo).recycle() }
                    } catch (cause: Exception) {
                        throw IllegalStateException("第 ${index + 1} 项照片 ${ordinal + 1} 缺失或损坏", cause)
                    }
                    val path = "photos/${index + 1}-${ordinal + 1}.${extensions.getValue(photo.mimeType)}"
                    member(path, data)
                    items.add(mapOf("path" to path, "stepId" to photo.stepId, "photoId" to photo.photoId,
                        "sha256" to PhotoIntegrity.sha256(data), "sizeBytes" to photo.sizeBytes))
                }
            }
            member("manifest.json", Gson().toJson(mapOf("taskId" to report.taskId, "photos" to items,
                "reportSha256" to PhotoIntegrity.sha256(json))).toByteArray())
        }
    }
}
