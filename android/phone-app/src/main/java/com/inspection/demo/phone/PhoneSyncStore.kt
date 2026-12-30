package com.inspection.demo.phone

import android.content.Context
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.inspection.demo.protocol.InspectionSyncEntry
import com.inspection.demo.protocol.InspectionSyncQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** All readers and writers, including the final task transaction, share the same Room queue. */
class PhoneSyncStore(
    context: Context,
    private val db: InspectionDatabase = InspectionDatabase.get(context),
    // Without a destination this is the complete local archive, including unreleasable and old rows.
    private val endpoint: String? = null,
    scope: String? = null,
) {
    private val preferences = context.applicationContext.getSharedPreferences(
        if (scope == null) "phone_inspection_sync" else "phone_inspection_sync-$scope", Context.MODE_PRIVATE)
    private val dao = db.syncQueueDao()

    private suspend fun <T> transaction(action: suspend (List<InspectionSyncEntry>) -> T): T = withContext(Dispatchers.IO) {
        val legacy = preferences.getString("entries", null)
        val result = db.withTransaction {
            if (legacy != null) {
                val type = object : TypeToken<List<InspectionSyncEntry>>() {}.type
                val items = checkNotNull(Gson().fromJson<List<InspectionSyncEntry>>(legacy, type))
                items.forEach {
                    check(it.reportId == it.taskId && it.reportJson.isNotBlank())
                    val previous = dao.find(it.reportId)
                    // A preferences record predates authenticated provenance. Never grant
                    // it upload rights, even if a future JSON adapter preserves extra fields.
                    if (previous == null) dao.insert(SyncQueueEntity.fromProtocol(it.copy(serverBinding = null)))
                    else check(previous.reportJson == it.reportJson)
                }
            }
            val entries = dao.loadAll().map(SyncQueueEntity::toProtocol)
            action(if (endpoint == null) entries else entries.filter { ReportOrigin.matches(it, endpoint) })
        }
        if (legacy != null) preferences.edit().remove("entries").commit()
        result
    }

    suspend fun load(): List<InspectionSyncEntry> = transaction { it }

    suspend fun due(nowEpochMs: Long = System.currentTimeMillis()): List<InspectionSyncEntry> =
        InspectionSyncQueue.due(load(), nowEpochMs)

    private suspend fun change(update: (List<InspectionSyncEntry>) -> List<InspectionSyncEntry>?): Boolean = try {
        transaction { rows ->
            val next = update(rows) ?: return@transaction false
            val changed = next.filterIndexed { i, entry -> rows[i] != entry }
            if (changed.isNotEmpty()) check(dao.update(changed.map(SyncQueueEntity::fromProtocol)) == changed.size)
            true
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        false
    }

    suspend fun recoverStaleSending(nowEpochMs: Long = System.currentTimeMillis()) =
        change { InspectionSyncQueue.recoverStaleSending(it, nowEpochMs) }

    suspend fun markSending(id: String, nowEpochMs: Long = System.currentTimeMillis()) = change { rows ->
        if (InspectionSyncQueue.due(rows, nowEpochMs).none { it.reportId == id }) null
        else InspectionSyncQueue.markSending(rows, id, nowEpochMs)
    }

    private suspend fun finish(
        id: String, started: Long?, update: (List<InspectionSyncEntry>) -> List<InspectionSyncEntry>,
    ) = change { rows ->
        val entry = rows.singleOrNull { it.reportId == id }
        if (entry?.state != InspectionSyncEntry.STATE_SENDING || (started != null && entry.sendingAtEpochMs != started)) null
        else update(rows)
    }

    suspend fun markSucceeded(id: String, started: Long? = null) =
        finish(id, started) { InspectionSyncQueue.markSucceeded(it, id) }

    suspend fun markFailed(id: String, reason: String, started: Long? = null) =
        finish(id, started) { InspectionSyncQueue.markFailed(it, id, System.currentTimeMillis(), reason) }

    suspend fun markRejected(id: String, reason: String, started: Long? = null) =
        finish(id, started) { InspectionSyncQueue.markRejected(it, id, reason) }

    /** Rejected entries require an explicit operator decision after correcting the cause. */
    suspend fun retryUnfinished(includeRejected: Boolean = false) = change { rows ->
        rows.map { entry ->
            if (entry.state == InspectionSyncEntry.STATE_FAILED || (includeRejected && entry.state == InspectionSyncEntry.STATE_REJECTED)) {
                entry.copy(state = InspectionSyncEntry.STATE_PENDING, nextAttemptAtEpochMs = 0L, lastError = null)
            } else entry
        }
    }
}
