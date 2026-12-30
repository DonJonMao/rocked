package com.inspection.demo.phone

import android.content.Context
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.inspection.demo.protocol.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The SDK and Activity can own different instances. All read/decide/write sequences use Room transactions. */
class PhoneTaskStore(
    context: Context,
    private val db: InspectionDatabase = InspectionDatabase.get(context),
    private val employee: EmployeeSession? = null,
) {
    internal val scope = employee?.scope
    // Opaque per-installation partition for the paired SDK. Never put a bearer
    // credential or a login code in a task envelope. Server auth stays on the phone.
    internal val companionId: String? by lazy {
        if (scope == null) null else {
            val prefs = app.getSharedPreferences("employee-companions", Context.MODE_PRIVATE)
            prefs.getString(scope, null) ?: ("relay-" + java.util.UUID.randomUUID().toString().replace("-", "")).also {
                check(prefs.edit().putString(scope, it).commit())
            }
        }
    }
    internal val files = if (scope == null) context.filesDir else File(context.filesDir, "relay/$scope")
    internal fun namespace(name: String) = if (scope == null) name else "$name-$scope"
    data class CompletionResult(
        val accepted: Boolean,
        val reason: String? = null,
        val terminal: Boolean = false,
        val readOnly: Boolean = false,
        val existing: Boolean = false,
        val retryable: Boolean = false,
        val requestOriginal: PhotoUploadPayload? = null,
    )

    data class State(
        val taskId: String,
        val payload: TaskDispatchPayload,
        val completedStepIds: Set<String>,
        val photoIds: Set<String>,
        val photoMetadata: Map<String, PhotoUploadPayload>,
        val completions: Map<String, StepCompletePayload>,
        val drafts: Map<String, StepDraftPayload>,
        val delivery: String,
        val serverIssued: Boolean,
        val localRecheck: Boolean,
    )

    data class HistoryRecord(
        val taskId: String,
        val status: String,
        val completedStepCount: Int,
        val totalStepCount: Int,
        val name: String,
        val startedAtEpochMs: Long,
        val updatedAtEpochMs: Long,
        val completedAtEpochMs: Long?,
    )

    private data class Snapshot(
        val envelope: ProtocolEnvelope,
        val createdAtEpochMs: Long = 0L,
        val completedStepIds: Set<String> = emptySet(),
        val photoIds: Set<String> = emptySet(),
        val photoMetadata: Map<String, PhotoUploadPayload> = emptyMap(),
        val completions: Map<String, StepCompletePayload> = emptyMap(),
        val drafts: Map<String, StepDraftPayload> = emptyMap(),
        val delivery: String? = null,
        val lastDraftAt: Long = 0L,
        // Set only on first receipt from the authenticated task channel, outside the wire envelope.
        val issuer: String? = null,
        // A local request is not proof of acceptance. Keep it distinct from the server's attribution.
        val returnReason: String? = null,
        val serverReturn: ServerReturn? = null,
        // Only a user-confirmed repair of a local archive may release the original on the glasses.
        val localRecheck: Boolean = false,
    ) {
        val id get() = checkNotNull(envelope.taskId)
        val task get() = ProtocolCodec.payload(envelope, TaskDispatchPayload::class.java) as TaskDispatchPayload
        fun state() = State(id, task, completedStepIds, photoIds, photoMetadata, completions, drafts, delivery ?: "pending", issuer != null, localRecheck)
        fun report(time: Long) = InspectionReportBuilder.build(id, task, completions, photoMetadata, iso(time))
    }

    private val app = context.applicationContext
    private val catalog by lazy { Building4Catalog(app) }
    private val prefs = app.getSharedPreferences(namespace("phone_inspection_task"), Context.MODE_PRIVATE)
    private val active = db.taskSnapshotDao()
    private val history = db.taskHistoryDao()
    private val queue = db.syncQueueDao()
    private val gson = Gson()
    private val photos = File(files, "photos")

    fun evidence(taskId: String, metadata: PhotoUploadPayload): File =
        localPhoto(photos, taskId, metadata.photoId, metadata.sha256.orEmpty(), metadata.mimeType)

    private class MissingEvidence(val photo: PhotoUploadPayload) : IllegalStateException()

    private fun verified(file: File, photo: PhotoUploadPayload): Boolean = try {
        EvidenceArchive.verify(file, photo)
        true
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: java.io.IOException) {
        false
    }

    private fun Snapshot.missingPhotos(ids: Collection<String>): Sequence<PhotoUploadPayload> =
        ids.asSequence().map(photoMetadata::getValue).filterNot { verified(evidence(id, it), it) }

    private fun Snapshot.verifyPhotos(ids: Collection<String>) {
        missingPhotos(ids).firstOrNull()?.let { throw MissingEvidence(it) }
    }

    private fun Snapshot.checked(expectedId: String): Snapshot {
        check(expectedId == id && TaskGuard.validateDispatchEnvelope(envelope).isEmpty())
        val task = task
        if (employee != null) check(!localRecheck && task.assignee.id == employee.employeeId &&
            issuer != null && issuer == ReportOrigin.issuer(employee.service + "/reports"))
        if (localRecheck) check(issuer == null && task.recheckOf != null)
        if (issuer != null) check(task.demo != true && issuer.matches(Regex("[a-f0-9]{64}")))
        val ids = task.steps.map { it.id }
        check(ids.size >= 3 && ids.distinct().size == ids.size)
        check(task.steps.first().type == "asset_check" && task.steps.last().type == "review_submit")
        check(task.steps.drop(1).dropLast(1).all { it.type == "photo_check" })
        check(completedStepIds.toList() == ids.take(completedStepIds.size))
        check(completions.keys == completedStepIds)
        completions.forEach { (id, step) ->
            check(step.expectedStepId == id && step.revision == ids.indexOf(id) + 1)
            check(StepValidator.validateReadingKeys(task.steps[step.revision - 1], step.readings).isEmpty())
            check(step.photoIds.distinct().size == step.photoIds.size)
            check(step.photoIds.all { photoMetadata[it]?.stepId == id })
        }
        check(photoIds == photoMetadata.keys)
        photoMetadata.forEach { (key, photo) ->
            check(photo.photoId == key && ids.indexOf(photo.stepId) in 0..completedStepIds.size)
        }
        check(drafts.all { (key, draft) ->
            key == ids.getOrNull(completedStepIds.size) && draft.expectedStepId == key &&
                TaskGuard.validateStepDraft(task, draft, completedStepIds).isEmpty() &&
                draft.photoIds.all { photoMetadata[it]?.stepId == key }
        })
        if (returnReason != null) check(returnReason.isNotBlank() && returnReason.length <= 200 &&
            completedStepIds.size < task.steps.size)
        if (serverReturn != null) {
            check(issuer != null)
            serverReturn.checked(id)
        }
        check(delivery == null || delivery in setOf("pending", "accepted", "rejected"))
        return this
    }

    private fun parse(raw: String, expected: String? = null): Snapshot {
        val json = JsonParser.parseString(raw).asJsonObject
        for (name in listOf("completedStepIds", "photoIds", "photoMetadata", "completions")) {
            check(json.has(name) && !json[name].isJsonNull)
        }
        val completed = json.getAsJsonArray("completedStepIds")
        check(completed.size() == completed.distinct().size)
        if (!json.has("drafts")) json.add("drafts", com.google.gson.JsonObject())
        val snapshot = gson.fromJson(json, Snapshot::class.java)
        return snapshot.checked(expected ?: snapshot.id)
    }

    private fun legacy(): Snapshot? {
        prefs.getString("state", null)?.let { return parse(it).copy(issuer = null, serverReturn = null, localRecheck = false) }
        val envelope = prefs.getString("envelope", null) ?: run {
            check(prefs.all.isEmpty())
            return null
        }
        fun <T> read(key: String, empty: String, type: TypeToken<T>): T =
            checkNotNull(gson.fromJson<T>(prefs.getString(key, empty), type.type))
        val ids = object : TypeToken<Set<String>>() {}
        val old = Snapshot(
            ProtocolCodec.decode(envelope),
            completedStepIds = read("completed_step_ids", "[]", ids),
            photoIds = read("photo_ids", "[]", ids),
            photoMetadata = read("photo_metadata", "{}", object : TypeToken<Map<String, PhotoUploadPayload>>() {}),
            completions = read("completions", "{}", object : TypeToken<Map<String, StepCompletePayload>>() {}),
        )
        return old.checked(old.id)
    }

    private suspend fun <T> transaction(block: suspend (Snapshot?) -> T): T = withContext(Dispatchers.IO) {
        var migrated = false
        val result = db.withTransaction {
            val current = active.loadActive()
            val snapshot = if (current != null) {
                val saved = parse(current.stateJson, current.taskId)
                val prior = history.find(current.taskId)
                if (prior == null) {
                    // v1/v2 did not have a history table. Backfill before another task replaces this one.
                    persist(saved, current.updatedAt, migrating = true)
                } else {
                    check(prior.stateJson == current.stateJson)
                    if (prior.status == "completed" && queue.find(saved.id) == null) {
                        // An older build could die between committing the last step and queuing the report.
                        val completedAt = checkNotNull(prior.completedAtEpochMs)
                        check(saved.completedStepIds.size == saved.task.steps.size)
                        // Keep the transaction usable for exact byte repair if a legacy report lost an image.
                        try {
                            enqueueReport(saved, completedAt, migrating = true)
                        } catch (_: MissingEvidence) {
                            // Another read or final-step replay will backfill once the original is restored.
                        }
                    }
                }
                saved
            } else legacy()?.let { old ->
                val existing = history.find(old.id)
                migrated = true
                if (existing == null) {
                    old.verifyPhotos(old.photoIds)
                    persist(old, migrating = true)
                    old
                } else {
                    // Room committed before a crash interrupted preferences cleanup. Never
                    // recreate an active task from stale data, especially after a return.
                    val saved = parse(existing.stateJson, old.id)
                    check(saved.issuer == null && saved.envelope == old.envelope &&
                        saved.completions.entries.containsAll(old.completions.entries) &&
                        saved.photoMetadata.entries.containsAll(old.photoMetadata.entries))
                    null
                }
            }
            block(snapshot)
        }
        if (migrated) prefs.edit().clear().commit()
        result
    }

    private suspend fun mutate(block: suspend (Snapshot?) -> CompletionResult) = try {
        transaction(block)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (missing: MissingEvidence) {
        CompletionResult(false, "手机原图缺失或损坏，请重传", retryable = true, requestOriginal = missing.photo)
    } catch (_: Exception) {
        CompletionResult(false, "手机记录或证据异常，或存储不足。已保留原记录，请检查后重试", retryable = true)
    }

    private suspend fun persist(value: Snapshot, now: Long = System.currentTimeMillis(), migrating: Boolean = false) {
        val snapshot = if (value.createdAtEpochMs > 0L) value else value.copy(createdAtEpochMs = now)
        snapshot.checked(snapshot.id)
        val done = snapshot.completedStepIds.size == snapshot.task.steps.size
        val raw = gson.toJson(snapshot)
        // Prevent a large JSON row from becoming unreadable in Android's CursorWindow.
        check(raw.toByteArray().size < MAX_ROW_BYTES)
        check(history.find(snapshot.id)?.completedAtEpochMs == null)
        active.saveActive(TaskSnapshotEntity(taskId = snapshot.id, stateJson = raw, updatedAt = now))
        history.upsert(TaskHistoryEntity(
            snapshot.id, raw, when {
                done -> "completed"
                snapshot.returnReason != null -> "returning"
                else -> "in_progress"
            },
            snapshot.createdAtEpochMs, now, now.takeIf { done },
        ))
        if (done) enqueueReport(snapshot, now, migrating)
    }

    private suspend fun enqueueReport(snapshot: Snapshot, now: Long, migrating: Boolean) {
        snapshot.verifyPhotos(snapshot.completions.values.flatMap { it.photoIds })
        val report = InspectionReportCodec.encode(snapshot.report(now))
        check(report.toByteArray().size < MAX_ROW_BYTES)
        val row = InspectionSyncEntry(snapshot.id, snapshot.id, report, now,
            serverBinding = snapshot.issuer?.let { ReportOrigin.binding(it, snapshot.id, report) })
        check(queue.insert(SyncQueueEntity.fromProtocol(row)) != -1L || migrating)
    }

    internal data class ReturnCandidate(
        val taskId: String, val asset: String, val progress: Int, val issuer: String?, val pendingReason: String?,
    )

    /** Do not require damaged photos to be readable to terminate an incomplete assignment. */
    internal suspend fun returnCandidate(): ReturnCandidate? = transaction { row ->
        if (row == null || row.completedStepIds.size == row.task.steps.size) return@transaction null
        ReturnCandidate(row.id, row.task.asset.name, row.completedStepIds.size, row.issuer, row.returnReason)
    }

    /** An unconfirmed server operation must survive process death, blocking edits and dispatch. */
    internal suspend fun requestReturn(taskId: String, reason: String, endpoint: String? = null) = mutate { row ->
        if (row?.id != taskId || row.completedStepIds.size == row.task.steps.size)
            return@mutate CompletionResult(false, "任务已切换或已完成")
        if (reason.isBlank() || reason.length > 200 || '\u0000' in reason)
            return@mutate CompletionResult(false, "请填写退单原因，限 200 字")
        if (row.issuer != null && endpoint?.let(ReportOrigin::issuer) != row.issuer)
            return@mutate CompletionResult(false, "请连接原派单服务再退单")
        if (row.returnReason != null && row.returnReason != reason)
            return@mutate CompletionResult(false, "退单申请已保存，请重试原申请")
        val frozen = row.copy(returnReason = reason)
        if (row.issuer == null) archiveReturn(frozen) else if (row.returnReason == null) persist(frozen)
        CompletionResult(true)
    }

    /** Only a rejection returned by the original server can reopen this worker's pending job. */
    internal suspend fun resumeRejected(taskId: String, endpoint: String, receipt: EmployeeReceipt) = mutate { row ->
        if (employee == null || row?.id != taskId || row.returnReason == null ||
            row.issuer == null || row.issuer != ReportOrigin.issuer(endpoint) || receipt.returnPending ||
            receipt.reason.isNullOrBlank() || receipt.status !in setOf("queued", "received")) {
            return@mutate CompletionResult(false, "审批记录与任务不匹配")
        }
        persist(row.copy(returnReason = null))
        CompletionResult(true)
    }

    /** Complete both sides of a return in one transaction, even if a new task is now active. */
    internal suspend fun confirmServerReturn(receipt: ServerReturn, endpoint: String, started: Long? = null) = mutate { row ->
        val id = receipt.taskId
        val prior = history.find(id)
        if (prior == null || prior.status == "returned")
            return@mutate CompletionResult(false, "退单回执与任务不匹配")
        val original = parse(prior.stateJson, id)
        if (original.issuer == null || ReportOrigin.issuer(endpoint) != original.issuer)
            return@mutate CompletionResult(false, "退单回执与原派单服务不匹配")
        val isCurrent = row?.id == id
        if (prior.status == "completed") {
            val entry = checkNotNull(queue.find(id))
            check(ReportOrigin.matches(entry.toProtocol(), endpoint))
            check(entry.state != InspectionSyncEntry.STATE_SUCCEEDED)
            if (started != null) check(entry.state == InspectionSyncEntry.STATE_SENDING && entry.sendingAtEpochMs == started)
            val returned = entry.copy(state = InspectionSyncEntry.STATE_RETURNED, lastError = null,
                sendingAtEpochMs = 0L, nextAttemptAtEpochMs = 0L)
            check(queue.update(listOf(returned)) == 1)
        } else check(isCurrent && started == null)
        archiveReturn(original.copy(serverReturn = receipt), isCurrent)
        CompletionResult(true)
    }

    private suspend fun archiveReturn(frozen: Snapshot, isCurrent: Boolean = true) {
        frozen.checked(frozen.id)
        val previous = checkNotNull(history.find(frozen.id))
        check(previous.status in setOf("in_progress", "returning", "completed"))
        if (previous.completedAtEpochMs == null) check(queue.find(frozen.id) == null)
        check(if (frozen.issuer == null) frozen.returnReason != null else frozen.serverReturn != null)
        val raw = gson.toJson(frozen)
        check(raw.toByteArray().size < MAX_ROW_BYTES)
        history.upsert(previous.copy(stateJson = raw, status = "returned", updatedAtEpochMs = System.currentTimeMillis()))
        if (isCurrent) active.clearActive()
    }

    internal suspend fun replacementOnGlasses(taskId: String): String? = withContext(Dispatchers.IO) {
        val row = active.loadActive() ?: return@withContext null
        if (row.taskId == taskId) return@withContext null
        val saved = parse(row.stateJson, row.taskId)
        saved.id.takeIf { saved.localRecheck && saved.task.recheckOf == taskId && saved.returnReason == null }
    }

    internal suspend fun returnedReason(taskId: String): String? = withContext(Dispatchers.IO) {
        val record = history.find(taskId)?.takeIf { it.status == "returned" } ?: return@withContext null
        parse(record.stateJson, taskId).let { it.serverReturn?.reason ?: it.returnReason }
    }

    /** Local, shared and file-imported tasks cannot supply their own upload destination. */
    suspend fun saveDispatch(taskId: String, payload: TaskDispatchPayload) =
        save(taskId, payload, null)

    /** Called only for the server preview after authenticating and checking the assignment. */
    internal suspend fun saveServerDispatch(taskId: String, payload: TaskDispatchPayload, endpoint: String): CompletionResult {
        val issuer = ReportOrigin.issuer(endpoint)
        if (issuer == null || payload.demo == true) return CompletionResult(false, "无法确认服务器任务来源")
        return save(taskId, payload, issuer)
    }

    internal suspend fun saveLocalRecheck(taskId: String, payload: TaskDispatchPayload) =
        save(taskId, payload, null, localRecheck = true)

    private suspend fun save(
        taskId: String, payload: TaskDispatchPayload, issuer: String?, localRecheck: Boolean = false,
    ) = mutate { current ->
        if (employee != null && (employee.employeeId != payload.assignee.id || localRecheck ||
                issuer == null || issuer != ReportOrigin.issuer(employee.service + "/reports"))) {
            return@mutate CompletionResult(false, "仅允许转发本人的服务器任务")
        }
        val envelope = ProtocolCodec.dispatch(taskId, payload, iso(System.currentTimeMillis()))
        val errors = TaskGuard.validateDispatchEnvelope(envelope) + TaskGuard.validateDispatch(payload)
        if (errors.isNotEmpty()) return@mutate CompletionResult(false, errors.joinToString("；"))
        val known = history.find(taskId)
        if (known != null) {
            if (known.status in setOf("returned", "returning"))
                return@mutate CompletionResult(false, "该任务正在退回或已退回，不可再次下发")
            val original = parse(known.stateJson, taskId)
            if (issuer != null && issuer != original.issuer) {
                return@mutate CompletionResult(false, "同编号任务来自其他来源，禁止更改原归档地址")
            }
            if (original.task != payload) return@mutate CompletionResult(false, "同一任务编号对应的内容不一致")
            check(current?.id == taskId || known.status == "completed")
            return@mutate CompletionResult(true, readOnly = known.status == "completed", existing = true)
        }
        if (issuer != null && payload.steps.any { it.requirements.minPhotos > SERVER_PHOTOS_PER_STEP }) {
            return@mutate CompletionResult(false, "服务器每项最多归档 $SERVER_PHOTOS_PER_STEP 张照片，请核对必拍数量")
        }
        if (issuer != null || payload.demo == false) {
            val issues = catalog.validateImportedTask(payload)
            if (issues.isNotEmpty()) return@mutate CompletionResult(false, issues.joinToString("；"))
        }
        if (queue.find(taskId) != null) return@mutate CompletionResult(false, "已有同编号报告，无法重新派单")
        if (current != null && current.completedStepIds.size != current.task.steps.size)
            return@mutate CompletionResult(false, "已有未完成任务，请先恢复当前任务")
        if (localRecheck) {
            // Re-read the immutable source inside the same transaction as the child. A late
            // repair or administrative return invalidates the preview, not the original.
            val source = payload.recheckOf?.let { readReport(it) }
            val schedule = payload.schedule
            if (source?.canRecheck != true || schedule == null || source.recheck(payload.assignee, schedule) != payload)
                return@mutate CompletionResult(false, "原单状态或缺图步骤已变化，请重新核对")
        }
        persist(Snapshot(envelope, issuer = issuer, localRecheck = localRecheck))
        CompletionResult(true)
    }

    suspend fun markDelivery(taskId: String, delivery: String) = mutate { current ->
        if (current?.id != taskId || current.returnReason != null || current.completedStepIds.isNotEmpty()) return@mutate CompletionResult(false)
        if (current.delivery != delivery) persist(current.copy(delivery = delivery))
        CompletionResult(true)
    }

    suspend fun markStepComplete(taskId: String, completion: StepCompletePayload) = mutate { current ->
        val snapshot = if (current?.id == taskId) current else {
            val record = history.find(taskId)?.takeIf { it.status == "completed" }
                ?: return@mutate CompletionResult(false, "任务不存在或已切换")
            parse(record.stateJson, taskId).also { archived ->
                check(archived.completedStepIds.size == archived.task.steps.size)
                if (archived.completions[completion.expectedStepId] == completion && queue.find(taskId) == null) {
                    enqueueReport(archived, checkNotNull(record.completedAtEpochMs), migrating = true)
                }
            }
        }
        if (snapshot.returnReason != null) return@mutate CompletionResult(false, "任务正在退回")
        val id = completion.expectedStepId
        val previous = snapshot.completions[id]
        if (previous != null) {
            if (previous != completion) return@mutate CompletionResult(false, "重复提交内容不一致")
            val terminal = id == snapshot.task.steps.last().id
            snapshot.verifyPhotos(if (terminal) snapshot.completions.values.flatMap { it.photoIds } else completion.photoIds)
            return@mutate CompletionResult(true, terminal = terminal)
        }
        check(snapshot == current)
        val task = snapshot.task
        val errors = TaskGuard.validateStepCompletion(task, completion, snapshot.completedStepIds, snapshot.photoMetadata)
        if (errors.isNotEmpty()) return@mutate CompletionResult(false, errors.joinToString("；"))
        // Count only selected references. Old snapshots whose required minimum exceeds
        // v1 cannot satisfy both limits, so let them retain their original local workflow.
        if (snapshot.issuer != null && completion.photoIds.size > SERVER_PHOTOS_PER_STEP &&
            task.steps[completion.revision - 1].requirements.minPhotos <= SERVER_PHOTOS_PER_STEP) {
            return@mutate CompletionResult(false, "服务器每项最多归档 $SERVER_PHOTOS_PER_STEP 张照片，请移除多余照片再提交")
        }
        snapshot.verifyPhotos(completion.photoIds)
        persist(snapshot.copy(
            completedStepIds = snapshot.completedStepIds + id,
            completions = snapshot.completions + (id to completion),
            drafts = snapshot.drafts - id,
            lastDraftAt = 0L,
            delivery = "accepted",
        ))
        CompletionResult(true, terminal = id == snapshot.task.steps.last().id)
    }

    suspend fun markStepDraft(taskId: String, draft: StepDraftPayload, issuedAt: Long = 0L) = mutate { current ->
        if (current?.id != taskId) return@mutate CompletionResult(false, "任务不存在或已切换")
        if (current.returnReason != null) return@mutate CompletionResult(false, "任务正在退回")
        val errors = TaskGuard.validateStepDraft(current.task, draft, current.completedStepIds)
        if (errors.isNotEmpty()) return@mutate CompletionResult(false, errors.joinToString("；"))
        if (draft.expectedStepId in current.completedStepIds) return@mutate CompletionResult(true)
        if (draft.photoIds.any { current.photoMetadata[it]?.stepId != draft.expectedStepId })
            return@mutate CompletionResult(false, "草稿照片与当前步骤不一致")
        if (issuedAt < current.lastDraftAt) return@mutate CompletionResult(true)
        persist(current.copy(drafts = current.drafts + (draft.expectedStepId to draft), lastDraftAt = issuedAt))
        CompletionResult(true)
    }

    /** A committed photo can only be healed from its exact original, never edited or rebound. */
    suspend fun receivePhoto(taskId: String, photo: PhotoUploadPayload, staged: File?) = mutate { current ->
        val snapshot = current?.takeIf { it.id == taskId }
            ?: history.find(taskId)?.let { parse(it.stateJson, taskId) }
            ?: return@mutate CompletionResult(false, "任务不存在")
        if (snapshot.returnReason != null || snapshot.serverReturn != null)
            return@mutate CompletionResult(false, "任务正在退回或已退回")
        val errors = TaskGuard.validatePhotoMetadata(snapshot.task, photo, snapshot.completedStepIds, snapshot.photoMetadata)
        if (errors.isNotEmpty()) return@mutate CompletionResult(false, errors.joinToString("；"))
        val known = snapshot.photoMetadata[photo.photoId]
        if (known != null) {
            if (verified(evidence(taskId, known), known)) return@mutate CompletionResult(true)
            if (staged == null) throw MissingEvidence(known)
        } else if (snapshot != current || snapshot.task.steps.getOrNull(snapshot.completedStepIds.size)?.id != photo.stepId) {
            return@mutate CompletionResult(false, "照片不属于当前步骤")
        }
        if (staged == null) return@mutate CompletionResult(false, "等待照片", retryable = true)
        if (!verified(staged, photo))
            return@mutate CompletionResult(false, "照片损坏或尺寸异常，请重传原图")
        check(photos.isDirectory || photos.mkdirs())
        val target = localPhoto(photos, taskId, photo.photoId, photo.sha256.orEmpty(), photo.mimeType, legacy = false)
        // Staging and final storage share the app's private filesystem. A rename publishes
        // the complete verified file in one operation, including after a previous crash.
        if (!target.exists() || !verified(target, photo)) check(staged.renameTo(target))
        EvidenceArchive.verify(target, photo)
        if (known != null) return@mutate CompletionResult(true)
        persist(snapshot.copy(
            photoIds = snapshot.photoIds + photo.photoId,
            photoMetadata = snapshot.photoMetadata + (photo.photoId to photo),
        ))
        CompletionResult(true)
    }

    internal data class PhotoBinding(val task: String, val step: String, val known: Collection<PhotoUploadPayload>)

    internal suspend fun photoBinding(): PhotoBinding? = transaction { row ->
        row?.takeIf { it.returnReason == null }?.task?.steps?.getOrNull(row.completedStepIds.size)?.let {
            PhotoBinding(row.id, it.id, row.photoMetadata.values)
        }
    }

    /** Navigation can still open a damaged record. Dispatch, export and terminal ACKs
     * have their own evidence checks; a summary never authorizes any of them. */
    internal suspend fun currentSummary(): State? = transaction { row ->
        row?.takeIf { it.returnReason == null && it.serverReturn == null }?.state()
    }

    suspend fun load(taskId: String? = null): State? = transaction { active ->
        val row = if (taskId == null || taskId == active?.id) active
            else history.find(taskId)?.let { parse(it.stateJson, taskId) }
        row?.takeIf { it.returnReason == null && it.serverReturn == null }?.apply { verifyPhotos(photoIds) }?.state()
    }

    suspend fun loadHistory(): List<HistoryRecord> = transaction {
        history.loadAll().map { row ->
            fun record(status: String, count: Int, total: Int, name: String) =
                HistoryRecord(row.taskId, status, count, total, name,
                    row.startedAtEpochMs, row.updatedAtEpochMs, row.completedAtEpochMs)
            runCatching {
                val snapshot = parse(row.stateJson, row.taskId)
                record(row.status, snapshot.completedStepIds.size, snapshot.task.steps.size, snapshot.task.asset.name)
            }.getOrElse { record("damaged", 0, 0, "记录损坏，已保留") }
        }
    }

    internal data class ReportView(
        val report: InspectionReport,
        val serverIssued: Boolean,
        val demoFlag: Boolean?,
        val missingPhotos: List<PhotoUploadPayload>,
        val remaining: Set<String>,
        val returnedReason: String?,
        val serverReturn: ServerReturn?,
        val requestedReason: String?,
    ) {
        val missing get() = missingPhotos.firstOrNull()
        val canExport get() = report.status == "completed" && missing == null && returnedReason == null
        val canRecheck get() = report.status == "completed" && remaining.isNotEmpty() && returnedReason == null

        fun recheck(assignee: InspectionAssignee, schedule: InspectionSchedule): TaskDispatchPayload {
            check(canRecheck)
            return TaskDispatchPayload(report.template, report.asset, assignee, report.steps.map { it.step },
                schedule, demoFlag, recheckOf = report.taskId, requiredPhotoStepIds = remaining.toList())
        }
    }

    suspend fun report(taskId: String): InspectionReport? = reportView(taskId)?.takeIf { it.missing == null }?.report

    internal suspend fun reportView(taskId: String): ReportView? = withContext(Dispatchers.IO) {
        db.withTransaction { readReport(taskId) }
    }

    private suspend fun readReport(taskId: String): ReportView? {
        val row = history.find(taskId) ?: return null
        val snapshot = parse(row.stateJson, row.taskId)
        val queued = queue.find(taskId)
        val report = if (queued != null && row.completedAtEpochMs != null) {
            val json = JsonParser.parseString(queued.reportJson).asJsonObject
            val frozen = gson.fromJson(json, InspectionReport::class.java)
            check(frozen.taskId == taskId && frozen.steps.map { it.step } == snapshot.task.steps)
            check(frozen.steps.all { it.completion == snapshot.completions[it.step.id] })
            val rebuilt = snapshot.report(checkNotNull(row.completedAtEpochMs)).copy(generatedAt = frozen.generatedAt)
            if (json.has("mode")) check(frozen == rebuilt)
            rebuilt
        } else snapshot.report(row.completedAtEpochMs ?: System.currentTimeMillis())
        val missing = snapshot.missingPhotos(report.steps.flatMap { it.completion?.photoIds.orEmpty() }).toList()
        val reason = if (row.status == "returned") snapshot.serverReturn?.reason ?: snapshot.returnReason else null
        val remaining = if (missing.isNotEmpty() && row.status == "completed")
            unresolved(snapshot, missing.map { it.stepId }.toSet()) else emptySet()
        return ReportView(report, snapshot.issuer != null, snapshot.task.demo, missing, remaining,
            reason, snapshot.serverReturn, snapshot.returnReason)
    }

    /** Only locally confirmed, completed descendants can supply evidence. A damaged unrelated
     * record must not hide the source or prevent the user from launching another inspection. */
    private suspend fun unresolved(source: Snapshot, missing: Set<String>): Set<String> {
        val original = source.task
        val replacements = history.loadAll().mapNotNull { row ->
            if (row.status != "completed" || row.taskId == source.id) return@mapNotNull null
            val saved = runCatching { parse(row.stateJson, row.taskId) }.getOrNull() ?: return@mapNotNull null
            if (!saved.localRecheck || saved.serverReturn != null) return@mapNotNull null
            val task = saved.task
            if (task.asset != original.asset || task.template != original.template || task.steps != original.steps ||
                saved.completedStepIds.size != task.steps.size) return@mapNotNull null
            RecheckEvidence(saved.id, task) { stepId ->
                val step = task.steps.singleOrNull { it.id == stepId } ?: return@RecheckEvidence false
                val ids = saved.completions[stepId]?.photoIds.orEmpty()
                ids.size >= task.minPhotosFor(step) && saved.missingPhotos(ids).none()
            }
        }
        return remainingPhotoSteps(source.id, missing, replacements)
    }

    private companion object {
        const val SERVER_PHOTOS_PER_STEP = 30
        const val MAX_ROW_BYTES = 1_900_000
        fun iso(ms: Long) = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date(ms))
    }
}

/** Verify both old task.ack and current task.resume handshakes against the requested durable report. */
internal suspend fun TaskCompletionRecovery.terminalFor(
    envelope: ProtocolEnvelope, store: PhoneTaskStore, requestOriginal: suspend (PhotoUploadPayload) -> Unit = {},
): String? =
    withContext(Dispatchers.IO) {
        val id = envelope.taskId?.takeIf { it.isNotBlank() } ?: return@withContext null
        if (envelope.version != 1 || envelope.type !in setOf("task.ack", "task.resume")) return@withContext null
        val ack = runCatching { ProtocolCodec.payload(envelope, TaskAckPayload::class.java) as TaskAckPayload }
            .getOrNull() ?: return@withContext null
        if (!ack.accepted) return@withContext null
        if (envelope.type == "task.resume" && envelope.commandId != ProtocolCommandIds.taskResume(id)) return@withContext null
        val view = store.reportView(id) ?: return@withContext null
        if (view.returnedReason != null) return@withContext null
        val report = view.report
        if (report.taskId != id || report.status != "completed" || report.completedStepCount != report.totalStepCount ||
            report.steps.size != report.totalStepCount || report.steps.lastOrNull()?.step?.type != "review_submit") return@withContext null
        report.steps.forEachIndexed { index, row ->
            val completion = row.completion ?: return@withContext null
            if (completion.expectedStepId != row.step.id || completion.revision != index + 1 ||
                completion.photoIds != row.photos.map { it.photoId }) return@withContext null
        }
        view.missing?.let {
            requestOriginal(it)
            return@withContext null
        }
        if (envelope.type == "task.resume") return@withContext id
        val snapshot = TaskCompletionRecovery.Snapshot(id, report.steps.map { it.step.id },
            report.steps.mapNotNull { it.completion?.expectedStepId }.toSet())
        var reply: String? = null
        onTaskAcknowledged(envelope, { snapshot }) { reply = it }
        reply
    }
