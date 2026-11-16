package com.inspection.demo.phone

import android.content.Context
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.inspection.demo.protocol.InspectionReport
import com.inspection.demo.protocol.InspectionSyncEntry
import com.inspection.demo.protocol.InspectionSyncQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Offline report queue. It deliberately has no network dependency: the
 * WorkManager worker reads due entries, uploads reportJson, then applies the
 * same success/failure transitions.
 */
class PhoneSyncStore(context: Context, private val database: InspectionDatabase = InspectionDatabase.get(context)) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val dao = database.syncQueueDao()
    private val gson = Gson()

    fun enqueue(report: InspectionReport, nowEpochMs: Long = System.currentTimeMillis()): Boolean =
        update { InspectionSyncQueue.enqueue(it, report, nowEpochMs) }

    fun load(): List<InspectionSyncEntry> {
        synchronized(LOCK) {
            val entries = runBlocking(Dispatchers.IO) { database.withTransaction { loadLocked() } }
            preferences.edit().clear().commit()
            return entries
        }
    }

    private suspend fun loadLocked(): List<InspectionSyncEntry> {
        val stored = dao.loadAll()
        if (!preferences.contains(KEY_ENTRIES)) return stored.map(SyncQueueEntity::toProtocol)
        val type = object : TypeToken<List<InspectionSyncEntry>>() {}.type
        val legacy = runCatching {
            gson.fromJson<List<InspectionSyncEntry>>(preferences.getString(KEY_ENTRIES, "[]"), type)
                ?: emptyList()
        }.getOrDefault(emptyList())
        // The task store may already have inserted a new report before this
        // one-way migration runs. Merge old entries without resetting newer
        // upload state or discarding either set of reports.
        legacy.forEach { dao.insertIfAbsent(SyncQueueEntity.fromProtocol(it)) }
        return dao.loadAll().map(SyncQueueEntity::toProtocol)
    }

    fun due(nowEpochMs: Long = System.currentTimeMillis()): List<InspectionSyncEntry> =
        InspectionSyncQueue.due(load(), nowEpochMs)

    fun recoverStaleSending(nowEpochMs: Long = System.currentTimeMillis()): Boolean =
        update { InspectionSyncQueue.recoverStaleSending(it, nowEpochMs) }

    fun markSending(reportId: String, nowEpochMs: Long = System.currentTimeMillis()): Boolean =
        update { InspectionSyncQueue.markSending(it, reportId, nowEpochMs) }

    fun markSucceeded(reportId: String): Boolean = update { InspectionSyncQueue.markSucceeded(it, reportId) }

    fun markFailed(reportId: String, reason: String, nowEpochMs: Long = System.currentTimeMillis()): Boolean =
        update { InspectionSyncQueue.markFailed(it, reportId, nowEpochMs, reason) }

    fun markRejected(reportId: String, reason: String): Boolean = update { InspectionSyncQueue.markRejected(it, reportId, reason) }

    fun pendingCount(): Int = load().count {
        it.state != InspectionSyncEntry.STATE_SUCCEEDED
    }

    private fun update(transform: (List<InspectionSyncEntry>) -> List<InspectionSyncEntry>): Boolean = synchronized(LOCK) {
        runCatching {
            runBlocking(Dispatchers.IO) {
                // A final step can insert a report from a separate store.
                // Read-modify-write must hold the same database transaction
                // so that replacing the queue cannot delete that new report.
                database.withTransaction {
                    dao.replaceAll(transform(loadLocked()).map(SyncQueueEntity::fromProtocol))
                }
            }
            preferences.edit().clear().commit()
            true
        }.getOrDefault(false)
    }

    private companion object {
        val LOCK = Any()
        const val PREFERENCES = "phone_inspection_sync"
        const val KEY_ENTRIES = "entries"
    }
}
