package com.inspection.demo.phone

import android.content.Context
import com.google.gson.Gson
import com.inspection.demo.protocol.EvidenceArchive
import com.inspection.demo.protocol.PhotoIntegrity
import com.inspection.demo.protocol.PhotoUploadPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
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
    private data class Pending(val task: String, val photo: PhotoUploadPayload, val at: Long, val repair: Boolean)
    private data class Part(
        val name: String, val id: String?, val sha: String, val size: Long, val at: Long,
        val task: String, val step: String, val quarantined: Boolean = false,
    ) {
        fun matches(meta: Pending) = meta.task == task && meta.photo.stepId == step &&
            (id == null || id == meta.photo.photoId) && size == meta.photo.sizeBytes && sha.equals(meta.photo.sha256, true)
    }

    private val prefs = context.getSharedPreferences(store.namespace("inspection-photo-inbox"), Context.MODE_PRIVATE)
    private val directory = File(store.files, "incoming-evidence")
    private val gson = Gson()
    private fun key(pending: Pending) =
        "meta-" + PhotoIntegrity.sha256(gson.toJson(listOf(pending.task, pending.photo.photoId)).toByteArray())

    private fun pending() = prefs.all.filterKeys { it.startsWith("meta-") }.values.map { gson.fromJson(it as String, Pending::class.java) }
    private fun parts() = prefs.all.filterKeys { it.startsWith("part-") }.values.map { gson.fromJson(it as String, Part::class.java) }
    private fun file(part: Part): File {
        check(UUID.fromString(part.name).toString() == part.name)
        return File(directory, part.name)
    }

    private suspend fun <T> serialized(action: suspend (PhoneTaskStore.PhotoBinding?) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            val active = store.photoBinding()
            val expiry = System.currentTimeMillis() - DAY
            val editor = prefs.edit()
            val live = pending().filter {
                val keep = it.at >= expiry && (it.repair || (active?.task == it.task && active.step == it.photo.stepId))
                if (!keep) editor.remove(key(it))
                keep
            }
            val retained = parts().filter { part ->
                val current = active?.task == part.task && active.step == part.step
                val keep = !part.quarantined && part.at >= expiry && file(part).isFile &&
                    (current || live.any(part::matches))
                if (!keep) editor.remove("part-" + part.name)
                keep
            }.map { it.name }.toSet()
            check(editor.commit())
            // Also recover files left between fsync and preference commit after process death.
            directory.listFiles()?.filter { it.name !in retained && it.isFile }?.forEach { it.delete() }
            action(active)
        }
    }

    /** True only when the verified original still needs to be requested from the glasses. */
    suspend fun metadata(task: String, photo: PhotoUploadPayload): Boolean = serialized {
        val known = store.receivePhoto(task, photo, null)
        val meta = Pending(task, photo, System.currentTimeMillis(), known.requestOriginal == photo)
        if (known.accepted || !known.retryable) {
            if (known.accepted) prefs.edit().remove(key(meta)).commit()
            reply(task, photo, known)
            return@serialized false
        }
        if (photo.sizeBytes !in 1..PhotoIntegrity.maxBytes || photo.sha256?.matches(Regex("[A-Fa-f0-9]{64}")) != true) {
            reply(task, photo, PhoneTaskStore.CompletionResult(false, "缺少有效照片大小或摘要，请重拍"))
            return@serialized false
        }
        val list = pending()
        val previous = list.singleOrNull { key(meta) == key(it) }
        if (previous != null && previous.photo != photo) {
            reply(task, photo, PhoneTaskStore.CompletionResult(false, "照片编号冲突，请重拍"))
            return@serialized false
        }
        if ((previous == null && list.size >= MAX_ENTRIES) || !prefs.edit().putString(key(meta), gson.toJson(meta)).commit()) {
            reply(task, photo, PhoneTaskStore.CompletionResult(false, "手机暂存失败，请重试", retryable = true))
            return@serialized false
        }
        reconcile()
        meta.repair && prefs.contains(key(meta))
    }

    suspend fun stream(tag: String, data: ByteArray) = serialized { active ->
        require(tag.startsWith("inspection-photo:") && tag.length in 18..256)
        require(data.size.toLong() in 1..PhotoIntegrity.maxBytes)
        stage(data, tag.substringAfter(':'), active)
    }

    suspend fun file(source: File) = serialized { active ->
        require(source.isFile && source.length() in 1..PhotoIntegrity.maxBytes)
        stage(source.inputStream().use(EvidenceArchive::readLimited), null, active)
    }

    suspend fun resume() = serialized { reconcile() }

    private suspend fun stage(data: ByteArray, id: String?, active: PhoneTaskStore.PhotoBinding?) {
        val sha = PhotoIntegrity.sha256(data)
        val count = data.size.toLong()
        fun matches(photo: PhotoUploadPayload) = (id == null || id == photo.photoId) &&
            photo.sizeBytes == count && sha.equals(photo.sha256, true)
        val candidates = pending().filter { matches(it.photo) }
        if (candidates.size > 1) {
            status("照片存在多个可能归属，已隔离，请重新发送")
            return
        }
        val pending = candidates.singleOrNull()
        // Do not charge a duplicate delivery against the next step's staging quota.
        if (pending == null && active?.known?.any(::matches) != false) return
        val task = pending?.task ?: active?.task ?: return
        val step = pending?.photo?.stepId ?: active?.step ?: return
        val existing = parts()
        if (existing.none { it.task == task && it.step == step && it.sha == sha && it.id == id }) {
            check(existing.size < MAX_ENTRIES && count <= MAX_TOTAL - existing.sumOf { it.size })
            check(directory.isDirectory || directory.mkdirs())
            val temp = File(directory, UUID.randomUUID().toString())
            var stored = false
            try {
                FileOutputStream(temp).use { output ->
                    output.write(data)
                    output.fd.sync()
                }
                val part = Part(temp.name, id, sha, count, System.currentTimeMillis(), task, step)
                stored = prefs.edit().putString("part-" + temp.name, gson.toJson(part)).commit()
                check(stored)
            } finally {
                if (!stored) temp.delete()
            }
        }
        reconcile()
    }

    private suspend fun reconcile() {
        val metadata = pending()
        // Once ambiguous, a file must not become eligible merely because another ACK
        // removed one candidate. Retire the isolated part at the next cleanup.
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
