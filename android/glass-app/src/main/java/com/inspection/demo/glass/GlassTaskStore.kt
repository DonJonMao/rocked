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

/** Absence retains the active/completed semantics of the 0.2.0 snapshot. */
internal data class StopRecord(val status: String, val reason: String, val at: String, val damaged: Set<String>)

internal class EvidenceFailure(val meta: PhotoUploadPayload, message: String, cause: Exception) :
    IllegalArgumentException(message, cause)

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
    val stopped: StopRecord? = null,
    // Legacy local snapshots stored the link here before dispatches carried it.
    val recheckOf: String? = task.recheckOf,
    // Immutable observation at phone confirmation. Export always checks the current files.
    val missingOnReceipt: Set<String>? = null,
    val employeeScope: String? = null,
) {
    val current get() = task.steps.getOrNull(index)
    val active get() = finished == null && stopped == null
    val legacyRecheck get() = local && recheckOf != null && task.recheckOf == null
    val editable get() = active && !legacyRecheck && started && !paused && pending == null && current != null
    val canStop get() = local && employeeScope == null && active && pending == null && !terminal && current != null
    val untouched get() = index == 0 && draft == Draft() && photos.isEmpty() && capture == null
    val archivedAt get() = finished ?: stopped?.at
    val previousIds get() = task.steps.take(index).map { it.id }.toSet()
    val currentPhotos get() = photos.values.filter { it.stepId == current?.id }
    val waitingTerminal get() = active && !local && current == null
    val recovery get() = if (!active) null else pending ?: if (waitingTerminal) records[task.steps.last().id] else null
    val mode get() = if (!local) "手机" else if (employeeScope != null) "直连" else "本机"
    val demo get() = if (task.demo == false) "现场" else "演示"

    fun stop(reason: String, damaged: Set<String> = emptySet()): Job {
        require(canStop && reason.isNotBlank())
        val status = when {
            damaged.isNotEmpty() -> "review"
            untouched -> "cancelled"
            else -> "aborted"
        }
        return copy(paused = false, capture = null, stopped = StopRecord(status, reason, now(), damaged))
    }

    val canInspectEvidence get() = employeeScope == null && local && (stopped?.status == "review" || (finished != null && photos.isNotEmpty()))

    /** A stopped inspection owes its inherited targets too. A finished inspection already met them. */
    fun missingSteps(missing: Set<String> = emptySet()): Set<String> {
        require(canInspectEvidence)
        val required = mutableSetOf<String>()
        if (stopped != null) required += task.requiredPhotoStepIds.orEmpty()
        for (photoId in stopped?.damaged.orEmpty() + missing) {
            val stepId = photos.getValue(photoId).stepId
            require(photoId in records.getValue(stepId).photoIds)
            required += stepId
        }
        return required
    }

    fun recheck(
        assignee: InspectionAssignee,
        schedule: InspectionSchedule,
        newId: String = "glass-" + uuid(),
        steps: Set<String> = missingSteps(),
    ): Job {
        require(canInspectEvidence && newId != id && steps.isNotEmpty())
        val targets = task.steps.map { it.id }.filter { it in steps }
        require(targets.size == steps.size)
        val replacement = task.copy(assignee = assignee, schedule = schedule, recheckOf = id,
            requiredPhotoStepIds = targets)
        return Job(newId, replacement, local = true)
    }

    /** Only a frozen or recorded step can supply an original. Never relay a draft. */
    fun originalForRetry(taskId: String, ack: PhotoAckPayload): PhotoUploadPayload? {
        if (local || !active || taskId != id || !ack.requestOriginal || ack.accepted || !ack.retryable) return null
        val meta = photos[ack.photoId] ?: return null
        val submitted = records[meta.stepId] ?: pending?.takeIf { it.expectedStepId == meta.stepId }
        return meta.takeIf { it.photoId in submitted?.photoIds.orEmpty() }
    }

    fun photoLabel(meta: PhotoUploadPayload): String {
        val number = task.steps.indexOfFirst { it.id == meta.stepId } + 1
        val ids = records[meta.stepId]?.photoIds ?: currentPhotos.map { it.photoId }
        return "第 $number 项 · 照片 ${ids.indexOf(meta.photoId) + 1}"
    }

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
        employeeScope != null && payload.photoIds.size > 30 -> listOf("服务器每步最多归档 30 张照片")
        rejected.isNotEmpty() -> listOf("照片被拒，请重拍或放弃")
        sending.isNotEmpty() -> listOf("照片待手机确认，可重发或放弃")
        else -> TaskGuard.validateStepCompletion(task, payload, previousIds, photos)
    }

    fun submit(payload: StepCompletePayload): Job {
        check(editable && errors(payload).isEmpty() && payload.photoIds == currentPhotos.map { it.photoId })
        return if (local) advance(payload) else copy(pending = payload)
    }

    fun acknowledge(ack: StepAckPayload): Job {
        if (!active) return this
        val sent = pending ?: return this
        if (ack.expectedStepId != sent.expectedStepId || ack.revision != sent.revision ||
            ack.requestId != sent.requestId) return this
        return if (ack.accepted) advance(sent) else copy(pending = null, terminal = false)
    }

    fun receiveTerminal(): Job {
        if (local || !active || terminal) return this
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
        if (local) "local" else "phone").copy(recheckOf = recheckOf)

    private fun finish(): Job {
        val at = now()
        return copy(finished = at, report = if (legacyCount == 0) preview(at) else null)
    }

    fun photoAck(ack: PhotoAckPayload): Job {
        if (!active) return this
        val key = ack.photoId
        if (key !in sending || (!ack.accepted && ack.retryable)) return this
        return copy(sending = sending - key, rejected = if (ack.accepted) rejected else rejected + key)
    }

    fun checkShape() {
        require(employeeScope == null || employeeScope.matches(Regex("[a-f0-9]{64}")))
        require(id.isNotBlank() && task.steps.size >= 3 && index in 0..task.steps.size && legacyCount in 0..index)
        require(serial >= 0 && (recheckOf == null || (recheckOf.isNotBlank() && recheckOf != id)))
        require(legacyRecheck || task.recheckOf == recheckOf)
        missingOnReceipt?.let { ids ->
            require(!local && finished != null && ids.all { id -> id in records[photos.getValue(id).stepId]?.photoIds.orEmpty() })
        }
        stopped?.let { stop ->
            require(finished == null && report == null && capture == null && !paused)
            require(stop.reason.isNotBlank() && stop.reason.length <= 256 && OffsetDateTime.parse(stop.at).year > 0)
            if (local && employeeScope == null) require(current != null && stop.status in setOf("cancelled", "aborted", "review"))
            else require(stop.status == "returned")
            require(stop.status != "cancelled" || untouched)
            require((stop.status == "review") == stop.damaged.isNotEmpty())
            require(stop.damaged.all { id -> id in records[photos.getValue(id).stepId]?.photoIds.orEmpty() })
        }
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
            if (key in task.requiredPhotoStepIds.orEmpty()) {
                require(value.photoIds.size >= task.minPhotosFor(task.steps[value.revision - 1]))
            }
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

internal class GlassTaskStore(context: Context, private val scope: String? = null) {
    private val app = context.applicationContext
    val files = if (scope == null) app.filesDir else {
        require(scope.matches(Regex("[a-f0-9]{64}")))
        File(app.filesDir, "employee/$scope")
    }
    private val root = File(files, "inspections")
    private val gson = Gson()
    private val old = app.getSharedPreferences("inspection_task", Context.MODE_PRIVATE)
    private val outbox = app.getSharedPreferences("glass_photo_outbox", Context.MODE_PRIVATE)

    companion object {
        private val lock = Any()
    }

    private fun path(id: String) = File(root, PhotoIntegrity.sha256(id.toByteArray()) + ".json")
    private fun returnMarker(id: String) = File(root, PhotoIntegrity.sha256(id.toByteArray()) + ".returned")
    fun photo(meta: PhotoUploadPayload): File {
        require(safeName.matches(meta.fileName))
        return File(files, "photos/${meta.fileName}")
    }

    private fun read(file: File): Job {
        val data = file.readText()
        require(data.length > 65 && PhotoIntegrity.sha256(data.substring(65).toByteArray()) == data.take(64))
        return gson.fromJson(data.substring(65), Job::class.java).also {
            require(path(it.id) == file && it.employeeScope == scope)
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
        if (scope == null && old.contains("envelope")) {
            require(!partial) // Never migrate or clear legacy data over an unreadable record.
            val migrated = legacy()
            val saved = all.find { it.id == migrated.id }
            if (saved == null) {
                require(all.none { it.active })
                write(migrated)
                all += migrated
            } else require(!saved.local && saved.task == migrated.task)
            // A failed cleanup can safely repeat without reviving a stale outbox.
            if (old.edit().clear().commit()) {
                outbox.edit().also { edit -> migrated.photos.keys.forEach { edit.remove("photo:$it") } }.commit()
            }
        } else if (scope == null) require(old.all.isEmpty())
        require(all.count { it.active } <= 1)
        val keys = all.flatMap { it.photos.keys }
        require(keys.size == keys.distinct().size)
        all.sortedByDescending { it.archivedAt }
    }

    private fun intact(meta: PhotoUploadPayload) =
        runCatching { EvidenceArchive.verify(photo(meta), meta) }.isSuccess

    fun damaged(job: Job): Set<String> = job.photos.filterValues { !intact(it) }.keys

    fun missingSubmitted(job: Job): Set<String> = job.records.values
        .flatMap { it.photoIds }.filterTo(mutableSetOf()) { !intact(job.photos.getValue(it)) }

    /** Trace each missing step only through children that were assigned to replace it.
     * A review in progress owns its targets. Unscoped legacy reports cannot prove coverage. */
    fun recheckSteps(source: Job, jobs: Collection<Job> = load()): Set<String> {
        val due = source.missingSteps(missingSubmitted(source))
        if (due.isEmpty()) return due
        val replacements = jobs.filter {
            it.local && !it.legacyRecheck && it.recheckOf != null && (it.finished != null || it.stopped?.status == "review")
        }.map { child ->
            RecheckEvidence(child.id, child.task) { step ->
                // An interrupted retake already owns its targets, resume from that record.
                if (child.stopped?.status == "review") true else {
                    val ids = child.records.getValue(step).photoIds
                    ids.isNotEmpty() && ids.all { intact(child.photos.getValue(it)) }
                }
            }
        }
        return remainingPhotoSteps(source.id, due, replacements)
    }

    fun wasReturned(taskId: String): Boolean = synchronized(lock) {
        returnMarker(taskId).exists() || path(taskId).let { it.isFile && read(it).stopped?.status == "returned" }
    }

    /** A return can beat delivery. The marker reserves the unknown ID without creating a fake job. */
    fun returnRemote(taskId: String, reason: String): Job? = synchronized(lock) {
        require(taskId.isNotBlank() && reason.isNotBlank() && reason.length <= 256)
        val file = path(taskId)
        if (!file.exists() && old.contains("envelope")) load()
        if (!file.exists()) {
            if (!root.isDirectory && !root.mkdirs()) throw IOException("无法保存退单记录")
            returnMarker(taskId).createNewFile()
            return@synchronized null
        }
        val original = read(file)
        if ((original.local && scope == null) || original.finished != null) return@synchronized null
        if (original.stopped != null) return@synchronized original
        // Keep the last submitted-but-unacknowledged payload for audit only.
        original.copy(capture = null, paused = false, serial = original.serial + 1,
            stopped = StopRecord("returned", reason, now(), emptySet())).also(::write)
    }

    fun save(before: Job?, proposed: Job): Job = synchronized(lock) {
        require(proposed.employeeScope == scope && (before == null || before.employeeScope == scope))
        val file = path(proposed.id)
        if (before == null) {
            val jobs = load()
            require(jobs.none { it.active || it.id == proposed.id || it.photos.keys.any(proposed.photos::containsKey) })
            require(proposed.stopped == null && !returnMarker(proposed.id).exists())
            if (proposed.local) proposed.recheckOf?.let { source ->
                val prior = jobs.single { it.id == source }
                require(proposed == prior.recheck(proposed.task.assignee, requireNotNull(proposed.task.schedule),
                    proposed.id, recheckSteps(prior, jobs)))
            }
            require(!file.exists() && TaskGuard.validateDispatch(proposed.task).isEmpty())
        } else {
            require(before.id == proposed.id && before.task == proposed.task && before.local == proposed.local &&
                before.active && before.recheckOf == proposed.recheckOf && proposed.serial == before.serial && before == read(file)) { "任务已变更，请重新打开" }
        }
        if (before != null) {
            // The archive transition can close the capture request but cannot edit any evidence.
            proposed.stopped?.let { stop ->
                require(before.canStop && proposed == before.copy(paused = false, capture = null, stopped = stop))
                require((stop.status == "cancelled") == before.untouched)
                if (stop.status == "review") require(stop.damaged == missingSubmitted(before))
            }
            before.pending?.let { frozen ->
                require(proposed.photos == before.photos && (proposed.pending == null || proposed.pending == frozen))
                if (proposed.index != before.index) {
                    require(proposed.index == before.index + 1 && proposed.records[frozen.expectedStepId] == frozen)
                }
            }
            require(before.records.all { (key, record) -> proposed.records[key] == record })
            require(before.photos.values.filter { it.stepId in before.previousIds }.all { proposed.photos[it.photoId] == it })
            if (proposed.capture != null && proposed.capture != before.capture) {
                require(before.editable && canClaimPhoto("photo-${proposed.capture}")) {
                    "拍照编号冲突，已保留原件"
                }
            }
            // The callback may have been delayed while another task or capture took over.
            // Recheck both ownership and the actual bytes at the commit boundary.
            for ((id, meta) in proposed.photos) {
                val existing = before.photos[id]
                if (existing != null) {
                    require(existing == meta)
                } else {
                    require(before.editable && before.capture != null && proposed.capture == null &&
                        id == "photo-${before.capture}" && meta.stepId == before.current?.id &&
                        proposed.index == before.index && canClaimPhoto(id)) { "照片与本次拍摄请求不符" }
                    EvidenceArchive.verify(photo(meta), meta)
                }
            }
        }
        // Outbound submissions require intact originals before either device can commit.
        // Inbound confirmations record the phone's already durable decision. Local loss
        // must not prevent replay of that decision or keep the active slot reserved.
        require(proposed.missingOnReceipt == before?.missingOnReceipt)
        if (before != null && before.pending == null && (proposed.pending != null || proposed.index != before.index)) {
            val evidence = if (before.index == before.task.steps.lastIndex) proposed.photos.values else before.currentPhotos
            evidence.forEach { meta ->
                try {
                    EvidenceArchive.verify(photo(meta), meta)
                } catch (cause: Exception) {
                    throw EvidenceFailure(meta, "${before.photoLabel(meta)} 缺失或损坏，无法提交", cause)
                }
            }
        }
        val missing = if (!proposed.local && proposed.finished != null)
            missingSubmitted(proposed).takeIf { it.isNotEmpty() } else null
        val next = proposed.copy(serial = proposed.serial + 1, missingOnReceipt = missing)
        write(next)
        // A process can die after the private rename but before linking the new photo.
        // Only discard the original request's unlinked file on an explicit cancel/retry.
        val prior = before?.capture
        if (prior != null && prior != next.capture && "photo-$prior" !in next.photos) {
            // Cleanup failure cannot turn an already committed transition into an apparent failure.
            runCatching {
                File(files, "staging/photo-$prior.jpg").delete()
                if (loadUnreferenced("photo-$prior")) File(files, "photos/photo-$prior.jpg").delete()
            }
        }
        next
    }

    fun discardUnlinked(meta: PhotoUploadPayload) = synchronized(lock) {
        if (loadUnreferenced(meta.photoId)) photo(meta).delete()
    }

    // Gson emits the ASCII photo UUID verbatim. A corrupt neighbouring JSON can
    // still reserve its IDs without preventing an intact job from taking new photos.
    // Deletion below always requires a complete, verified read of every owner.
    private fun canClaimPhoto(key: String): Boolean =
        checkNotNull(root.listFiles()).filter { it.extension == "json" }.none { file ->
            key in file.readText()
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
                photos[pid] = EvidenceArchive.describe(File(files, "photos/$name"), pid, key)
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
