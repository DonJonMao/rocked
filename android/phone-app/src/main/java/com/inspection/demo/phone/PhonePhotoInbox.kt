package com.inspection.demo.phone

import android.content.Context
import com.google.gson.Gson
import com.inspection.demo.protocol.PhotoIntegrity
import com.inspection.demo.protocol.PhotoUploadPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Both SDK file channels and BT streams can arrive before their control message.
 * Correlate by the declared digest and size, plus an exact id for tagged streams.
 * File basenames and SDK paths are never authority for a task association.
 */
internal class PhonePhotoInbox(
    context: Context,
    private val store: PhoneTaskStore,
    private val reply: (String, PhotoUploadPayload, PhoneTaskStore.CompletionResult) -> Unit,
    private val status: (String) -> Unit,
) {
    private data class Pending(val task: String, val photo: PhotoUploadPayload, val at: Long)
    private data class Part(
        val name: String, val id: String?, val sha: String, val size: Long, val at: Long,
        val task: String, val step: String, val quarantined: Boolean = false,
    ) {
        fun matches(meta: Pending) = meta.task == task && meta.photo.stepId == step &&
            (id == null || id == meta.photo.photoId) && size == meta.photo.sizeBytes && sha.equals(meta.photo.sha256, true)
    }

    private val prefs = context.getSharedPreferences("inspection-photo-inbox", Context.MODE_PRIVATE)
    private val directory = File(context.filesDir, "incoming-evidence")
    private val gson = Gson()
    private fun key(pending: Pending) =
        "meta-" + PhotoIntegrity.sha256(gson.toJson(listOf(pending.task, pending.photo.photoId)).toByteArray())

    private fun pending() = prefs.all.filterKeys { it.startsWith("meta-") }.values.map { gson.fromJson(it as String, Pending::class.java) }
    private fun parts() = prefs.all.filterKeys { it.startsWith("part-") }.values.map { gson.fromJson(it as String, Part::class.java) }
    private fun file(part: Part): File {
        check(UUID.fromString(part.name).toString() == part.name)
        return File(directory, part.name)
    }

    private suspend fun serialized(action: suspend () -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            val now = System.currentTimeMillis()
            val expiry = now - DAY
            val editor = prefs.edit()
            val old = parts().filter { !file(it).isFile || it.at < expiry }
            old.forEach { editor.remove("part-" + it.name) }
            pending().filter { it.at < expiry }.forEach { editor.remove(key(it)) }
            check(editor.commit())
            old.forEach { file(it).delete() }
            action()
        }
    }

    suspend fun metadata(task: String, photo: PhotoUploadPayload) = serialized {
        val known = store.receivePhoto(task, photo, null)
        val meta = Pending(task, photo, System.currentTimeMillis())
        if (known.accepted || !known.retryable) {
            if (known.accepted) prefs.edit().remove(key(meta)).commit()
            reply(task, photo, known)
            return@serialized
        }
        if (photo.sizeBytes !in 1..PhotoIntegrity.maxBytes || photo.sha256?.matches(Regex("[A-Fa-f0-9]{64}")) != true) {
            reply(task, photo, PhoneTaskStore.CompletionResult(false, "缺少有效照片大小或摘要，请重拍"))
            return@serialized
        }
        val list = pending()
        val previous = list.singleOrNull { key(meta) == key(it) }
        if (previous != null && previous.photo != photo) {
            reply(task, photo, PhoneTaskStore.CompletionResult(false, "照片编号冲突，请重拍"))
            return@serialized
        }
        if ((previous == null && list.size >= MAX_ENTRIES) || !prefs.edit().putString(key(meta), gson.toJson(meta)).commit()) {
            reply(task, photo, PhoneTaskStore.CompletionResult(false, "手机暂存失败，请重试", retryable = true))
            return@serialized
        }
        reconcile()
    }

    suspend fun stream(tag: String, data: ByteArray) = serialized {
        require(tag.startsWith("inspection-photo:") && tag.length in 18..256)
        require(data.size.toLong() in 1..PhotoIntegrity.maxBytes)
        data.inputStream().use { stage(it, tag.substringAfter(':')) }
    }

    suspend fun file(source: File) = serialized {
        require(source.isFile && source.length() in 1..PhotoIntegrity.maxBytes)
        source.inputStream().use { stage(it, null) }
    }

    suspend fun resume() = serialized { reconcile() }

    private suspend fun stage(input: InputStream, id: String?) {
        val (task, step) = store.photoBinding() ?: return
        val existing = parts()
        check(existing.size < MAX_ENTRIES)
        val budget = minOf(PhotoIntegrity.maxBytes, MAX_TOTAL - existing.sumOf { it.size })
        check(budget > 0 && (directory.isDirectory || directory.mkdirs()))
        val temp = File(directory, UUID.randomUUID().toString())
        var stored = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            FileOutputStream(temp).use { output ->
                val bytes = ByteArray(8192)
                while (true) {
                    val n = input.read(bytes)
                    if (n < 0) break
                    count += n
                    require(count <= budget)
                    digest.update(bytes, 0, n)
                    output.write(bytes, 0, n)
                }
                output.fd.sync()
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            if (existing.none { it.task == task && it.step == step && it.sha == sha && it.id == id && !it.quarantined }) {
                val part = Part(temp.name, id, sha, count, System.currentTimeMillis(), task, step)
                stored = prefs.edit().putString("part-" + temp.name, gson.toJson(part)).commit()
                check(stored)
            }
        } finally {
            if (!stored) temp.delete()
        }
        reconcile()
    }

    private suspend fun reconcile() {
        val metadata = pending()
        // Once ambiguous, a file must not become eligible merely because another ACK
        // removed one candidate. Leave that part isolated until the bounded expiry.
        val available = parts().filterNot { it.quarantined }.filter { part ->
            if (metadata.count { part.matches(it) } <= 1) true else {
                check(prefs.edit().putString("part-" + part.name, gson.toJson(part.copy(quarantined = true))).commit())
                status("照片存在多个可能归属，已隔离，请重新发送")
                false
            }
        }
        for (meta in metadata) {
            val unique = available.filter { it.matches(meta) }
            if (unique.isEmpty()) continue
            // Uniquely identified, byte-identical copies from file and stream channels.
            val result = store.receivePhoto(meta.task, meta.photo, file(unique.first()))
            if (!result.retryable) {
                val editor = prefs.edit().remove(key(meta))
                unique.forEach { editor.remove("part-" + it.name) }
                if (editor.commit()) unique.forEach { file(it).delete() }
                else status("暂存索引未清理，重发将核对原记录")
            }
            reply(meta.task, meta.photo, result)
        }
    }

    private companion object {
        val lock = Mutex()
        const val MAX_TOTAL = 64L * 1024L * 1024L
        const val MAX_ENTRIES = 128
        const val DAY = 24L * 60 * 60 * 1000
    }
}
