package com.inspection.demo.glass

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.inspection.demo.protocol.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.OffsetDateTime
import java.util.UUID

internal fun now(): String = OffsetDateTime.now().format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME)
internal fun uuid(): String = UUID.randomUUID().toString()

internal data class Draft(
    val result: String? = null,
    val readings: Map<String, String> = emptyMap(),
    val note: String? = null,
    val assetCode: String? = null,
    val confirmed: Boolean = false,
    val faultTime: String? = null,
)

/** The outbox, draft, current index and final report share a single commit. */
internal data class Job(
    val id: String,
    val task: TaskDispatchPayload,
    val local: Boolean,
    val started: Boolean = local,
    val paused: Boolean = false,
    val index: Int = 0,
    val draft: Draft = Draft(),
    val records: Map<String, StepCompletePayload> = emptyMap(),
    val photos: Map<String, PhotoUploadPayload> = emptyMap(),
    val sending: Set<String> = emptySet(),
    val rejected: Set<String> = emptySet(),
    val capture: String? = null,
    val pending: StepCompletePayload? = null,
    val terminal: Boolean = false,
    val finished: String? = null,
    val report: InspectionReport? = null,
    val legacyCount: Int = 0,
    val serial: Long = 0,
) {
    val current get() = task.steps.getOrNull(index)
    val editable get() = started && !paused && pending == null && current != null && finished == null
    val previousIds get() = task.steps.take(index).map { it.id }.toSet()
    val currentPhotos get() = photos.values.filter { it.stepId == current?.id }
    val waitingTerminal get() = !local && current == null && finished == null
    val recovery get() = pending ?: if (waitingTerminal) records[task.steps.last().id] else null
    val mode get() = if (local) "本机" else "手机"
    val demo get() = if (task.demo == false) "现场" else "演示"

    fun candidate(): StepCompletePayload {
        val step = checkNotNull(current)
        return StepCompletePayload(
            step.id, index + 1, draft.result, draft.readings, draft.note?.takeUnless { it.isBlank() },
            currentPhotos.map { it.photoId }, draft.assetCode?.trim(), step.type == "photo_check" || draft.confirmed,
            draft.faultTime?.takeIf { draft.result == "abnormal" && it.isNotBlank() }, now(), uuid(),
        )
    }

    fun errors(payload: StepCompletePayload): List<String> = when {
        capture != null -> listOf("拍摄未完成，请重拍或明确放弃")
        rejected.isNotEmpty() -> listOf("照片被拒，请重拍或放弃")
        sending.isNotEmpty() -> listOf("照片待手机确认，可重发或放弃")
        else -> TaskGuard.validateStepCompletion(task, payload, previousIds, photos)
    }

    fun submit(payload: StepCompletePayload): Job {
        check(editable && errors(payload).isEmpty() && payload.photoIds == currentPhotos.map { it.photoId })
        return if (local) advance(payload) else copy(pending = payload)
    }

    fun acknowledge(ack: StepAckPayload): Job {
        val sent = pending ?: return this
        if (ack.expectedStepId != sent.expectedStepId || ack.revision != sent.revision ||
            ack.requestId != sent.requestId) return this
        return if (ack.accepted) advance(sent) else copy(pending = null, terminal = false)
    }

    fun receiveTerminal(): Job {
        if (local || finished != null || terminal) return this
        return when {
            waitingTerminal -> copy(terminal = true).finish()
            pending != null && index == task.steps.lastIndex -> copy(terminal = true)
            else -> this
        }
    }

    private fun advance(sent: StepCompletePayload): Job {
        val next = copy(index = index + 1, draft = Draft(), pending = null,
            records = records + (sent.expectedStepId to sent))
        return if (next.current == null && (local || terminal)) next.finish() else next
    }

    fun preview(time: String = now()) = InspectionReportBuilder.build(id, task, records, photos, time,
        if (local) "local" else "phone")

    private fun finish(): Job {
        val at = now()
        return copy(finished = at, report = if (legacyCount == 0) preview(at) else null)
    }

    fun photoAck(ack: PhotoAckPayload): Job {
        val key = ack.photoId
        if (key !in sending || (!ack.accepted && ack.retryable)) return this
        return copy(sending = sending - key, rejected = if (ack.accepted) rejected else rejected + key)
    }

    fun checkShape() {
        require(id.isNotBlank() && task.steps.size >= 3 && index in 0..task.steps.size && legacyCount in 0..index)
        require(task.steps.map { it.id }.distinct().size == task.steps.size)
        require(!local || (legacyCount == 0 && !terminal && pending == null && sending.isEmpty() && rejected.isEmpty()))
        require(!paused || (started && pending == null && current != null))
        require(started || (index == 0 && pending == null))
        require(!terminal || (index == task.steps.size || (pending != null && index == task.steps.lastIndex)))
        require((finished != null) == (current == null && (local || terminal)))
        require((report != null) == (finished != null && legacyCount == 0))
        require(records.keys.toList() == previousIds.drop(legacyCount))
        require(legacyCount != 0 || task.steps.first().type == "asset_check")
        require(current != null || draft == Draft())
        records.forEach { (key, value) ->
            require(value.expectedStepId == key && task.steps[value.revision - 1].id == key)
            require(value.photoIds.toSet().size == value.photoIds.size && value.photoIds.all { photos[it]?.stepId == key })
            require(value.readings.keys.all { name -> task.steps[value.revision - 1].fields.any { it.id == name } })
        }
        if (report != null) require(report.status == "completed" && report == preview(checkNotNull(finished)))
        require(photos.all { (key, value) -> key == value.photoId &&
            (value.stepId == current?.id || value.stepId in previousIds) && safeName.matches(value.fileName) && value.fileName == "$key.jpg" })
        require((sending + rejected).all { photos[it]?.stepId == current?.id })
        require(capture == null || (current != null && pending == null && capture.matches(token)))
        current?.let { require(StepValidator.validateReadingKeys(it, draft.readings).isEmpty()) }
        pending?.let {
            require(it.expectedStepId == current?.id && it.revision == index + 1 && errors(it).isEmpty())
            require(it.photoIds.toSet() == currentPhotos.map { photo -> photo.photoId }.toSet())
        }
    }
}

private val token = Regex("[a-f0-9-]{36}")
private val safeName = Regex("photo-[a-f0-9-]{36}\\.jpg")

internal class GlassTaskStore(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.filesDir, "inspections")
    private val gson = Gson()
    private val old = app.getSharedPreferences("inspection_task", Context.MODE_PRIVATE)
    private val outbox = app.getSharedPreferences("glass_photo_outbox", Context.MODE_PRIVATE)

    companion object {
        private val lock = Any()
    }

    private fun path(id: String) = File(root, PhotoIntegrity.sha256(id.toByteArray()) + ".json")
    fun photo(meta: PhotoUploadPayload): File {
        require(safeName.matches(meta.fileName))
        return File(app.filesDir, "photos/${meta.fileName}")
    }

    private fun read(file: File): Job {
        val data = file.readText()
        require(data.length > 65 && PhotoIntegrity.sha256(data.substring(65).toByteArray()) == data.take(64))
        return gson.fromJson(data.substring(65), Job::class.java).also {
            require(path(it.id) == file)
            it.checkShape()
        }
    }

    // New dispatches always use strict load(). Recovery can expose intact records
    // alongside a warning, but cannot start a second job or replace an unknown one.
    fun load(onUnreadable: (() -> Unit)? = null): List<Job> = synchronized(lock) {
        if (!root.isDirectory && !root.mkdirs()) throw IOException("无法打开本机记录")
        var partial = false
        val all = checkNotNull(root.listFiles()).filter { it.extension == "json" }.mapNotNull { file ->
            try {
                read(file)
            } catch (e: Exception) {
                if (onUnreadable == null) throw e
                partial = true
                onUnreadable()
                null
            }
        }.toMutableList()
        if (old.contains("envelope")) {
            require(!partial) // Never migrate or clear legacy data over an unreadable record.
            val migrated = legacy()
            val saved = all.find { it.id == migrated.id }
            if (saved == null) {
                require(all.none { it.finished == null })
                write(migrated)
                all += migrated
            } else require(!saved.local && saved.task == migrated.task)
            // A failed cleanup can safely repeat without reviving a stale outbox.
            if (old.edit().clear().commit()) {
                outbox.edit().also { edit -> migrated.photos.keys.forEach { edit.remove("photo:$it") } }.commit()
            }
        } else require(old.all.isEmpty())
        require(all.count { it.finished == null } <= 1)
        val keys = all.flatMap { it.photos.keys }
        require(keys.size == keys.distinct().size)
        all.sortedByDescending { it.finished }
    }

    fun damaged(job: Job): Set<String> = job.photos.filterValues { meta ->
        runCatching { EvidenceArchive.verify(photo(meta), meta) }.isFailure
    }.keys

    fun save(before: Job?, proposed: Job): Job = synchronized(lock) {
        val file = path(proposed.id)
        if (before == null) {
            require(load().none { it.finished == null || it.id == proposed.id })
            require(!file.exists() && TaskGuard.validateDispatch(proposed.task).isEmpty())
        } else {
            require(before.id == proposed.id && before.task == proposed.task && before.local == proposed.local &&
                before.finished == null && proposed.serial == before.serial && before.serial == read(file).serial) { "任务已变更，请重新打开" }
        }
        if (before != null && (before.index != proposed.index || proposed.finished != null ||
                before.pending != proposed.pending && proposed.pending != null)) {
            val evidence = if (proposed.finished != null) proposed.photos.values else before.currentPhotos
            evidence.forEach { meta ->
                try {
                    EvidenceArchive.verify(photo(meta), meta)
                } catch (cause: Exception) {
                    val number = proposed.task.steps.indexOfFirst { it.id == meta.stepId } + 1
                    throw IllegalArgumentException("第 ${number} 项照片损坏或缺失，无法提交", cause)
                }
            }
        }
        val next = proposed.copy(serial = proposed.serial + 1)
        write(next)
        // A process can die after the private rename but before linking the new photo.
        // Only discard the original request's unlinked file on an explicit cancel/retry.
        val prior = before?.capture
        if (prior != null && prior != next.capture && "photo-$prior" !in next.photos) {
            File(app.filesDir, "staging/photo-$prior.jpg").delete()
            if (loadUnreferenced("photo-$prior")) File(app.filesDir, "photos/photo-$prior.jpg").delete()
        }
        next
    }

    private fun loadUnreferenced(key: String) = runCatching {
        checkNotNull(root.listFiles()).filter { it.extension == "json" }.none { key in read(it).photos }
    }.getOrDefault(false)

    private fun write(next: Job) {
        next.checkShape()
        val json = gson.toJson(next)
        val target = path(next.id)
        val tmp = File.createTempFile("commit-", ".tmp", root)
        try {
            tmp.outputStream().use { output ->
                output.write((PhotoIntegrity.sha256(json.toByteArray()) + "\n" + json).toByteArray())
                output.fd.sync()
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private data class OldEntry(val taskId: String, val stepId: String, val photoId: String, val payload: PhotoUploadPayload)

    private fun legacy(): Job {
        val envelope = ProtocolCodec.decode(checkNotNull(old.getString("envelope", null)))
        require(TaskGuard.validateDispatchEnvelope(envelope).isEmpty())
        val task = ProtocolCodec.payload(envelope, TaskDispatchPayload::class.java) as TaskDispatchPayload
        val index = old.getInt("step_index", 0)
        val id = checkNotNull(envelope.taskId)
        val step = task.steps.getOrNull(index)
        val drafts = gson.fromJson<Map<String, Draft>>(old.getString("drafts_by_step", "{}"),
            object : TypeToken<Map<String, Draft>>() {}.type)
        val ids = gson.fromJson<Map<String, List<String>>>(old.getString("photo_ids_by_step", "{}"),
            object : TypeToken<Map<String, List<String>>>() {}.type)
        val photos = mutableMapOf<String, PhotoUploadPayload>()
        val queue = mutableSetOf<String>()
        ids.forEach { (key, list) ->
            list.forEach { pid ->
                val name = "$pid.jpg"
                require(safeName.matches(name) && pid !in photos)
                photos[pid] = EvidenceArchive.describe(File(app.filesDir, "photos/$name"), pid, key)
            }
        }
        outbox.all.filterKeys { it.startsWith("photo:") }.forEach { (_, raw) ->
            val entry = gson.fromJson(raw as String, OldEntry::class.java)
            if (entry.taskId == id && entry.photoId !in photos) {
                require(entry.stepId == step?.id)
                queue += entry.photoId
                photos[entry.photoId] = entry.payload
            }
        }
        val done = old.getBoolean("completed", false)
        return Job(id, task, false, old.getBoolean("started", true), old.getBoolean("paused", false),
            index, drafts[step?.id] ?: Draft(), photos = photos, sending = queue,
            pending = old.getString("pending_completion", null)?.let { gson.fromJson(it, StepCompletePayload::class.java) },
            legacyCount = index, terminal = done, finished = if (done) "旧版时间缺失" else null)
    }
}
