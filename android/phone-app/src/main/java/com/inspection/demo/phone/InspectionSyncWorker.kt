package com.inspection.demo.phone

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.Worker
import com.inspection.demo.protocol.ReportSyncPolicy
import com.inspection.demo.protocol.EmployeeSession

/** Recovery schedules the same unique uploader; it never uploads concurrently. */
class InspectionSyncRecoveryWorker(appContext: Context, workerParams: WorkerParameters) : Worker(appContext, workerParams) {
    override fun doWork(): Result {
        if (BuildConfig.REPORT_SYNC_URL.isNotBlank() && SyncSession.token() != null)
            InspectionSyncScheduler.enqueueConfigured(applicationContext, recovery = true)
        return Result.success()
    }
}

/**
 * Uploads due report snapshots and photos, then waits for the final archive
 * receipt when an HTTPS endpoint is configured. The queue
 * remains entirely local when REPORT_SYNC_URL is blank; this is intentional for
 * offline demos and prevents accidental requests to an unknown server.
 */
class InspectionSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val endpoint = BuildConfig.REPORT_SYNC_URL.trim()
        if (endpoint.isBlank()) return Result.success()
        val token = SyncSession.token() ?: return Result.success()
        return try {
            val employee = SyncSession.worker()
            if (BuildConfig.EMPLOYEE_RELAY && employee?.tokenForReports(endpoint) != token) return Result.success()
            upload(endpoint, token, InspectionDatabase.scoped(applicationContext, employee?.scope), employee)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Result.retry()
        }
    }

    internal suspend fun upload(
        endpoint: String,
        token: String,
        db: InspectionDatabase = InspectionDatabase.get(applicationContext),
        employee: EmployeeSession? = null,
    ): Result {
        // Scope recovery, selection, leases AND retry decisions. An old local-only
        // backlog must never enter a network batch, even when it fills the first page.
        val session = SyncSession.currentGeneration()
        val sessionActive = { SyncSession.isCurrent(session, token) }
        if (employee != null && employee.tokenForReports(endpoint) != token) return Result.success()
        val store = PhoneSyncStore(applicationContext, db, endpoint, employee?.scope)
        val tasks = PhoneTaskStore(applicationContext, db, employee)
        if (!store.recoverStaleSending()) return Result.retry()
        val dueEntries = store.due().take(MAX_BATCH_SIZE)

        for (entry in dueEntries) {
            if (!sessionActive()) return Result.success()
            val started = System.currentTimeMillis()
            if (!store.markSending(entry.reportId, started)) return Result.retry()
            when (val result = InspectionServerClient.uploadBundle(
                endpoint, token, entry,
                java.io.File(tasks.files, "photos"),
                sessionActive = sessionActive,
            )) {
                ReportUploadResult.Success -> {
                    // The server archived the report and all photo bytes. Keep the
                    // WorkManager run alive until the local acknowledgement is
                    // durable, otherwise a DB failure could strand the entry
                    // in `sending` without another scheduled attempt.
                    if (!store.markSucceeded(entry.reportId, started)) return Result.retry()
                }
                is ReportUploadResult.Retry -> {
                    if (!store.markFailed(entry.reportId, result.reason, started)) return Result.retry()
                    return Result.retry()
                }
                is ReportUploadResult.PermanentFailure -> {
                    // A 409 can mean a conflicting report OR a remote return racing completion.
                    // Confirm against the issuing service before changing local history.
                    if (result.httpStatus == 409) {
                        val status = if (sessionActive()) {
                            InspectionServerClient.taskStatus(endpoint, token, entry.taskId)
                        } else null
                        if (status == null || !sessionActive() || status.exceptionOrNull() is java.io.IOException) {
                            store.markFailed(entry.reportId, "待核对原任务状态", started)
                            return Result.retry()
                        }
                        val returned = status.getOrNull()?.returned
                        if (returned != null) {
                            val confirmed = tasks.confirmServerReturn(returned, endpoint, started)
                            if (!confirmed.accepted) return Result.retry()
                            continue
                        }
                    }
                    if (!store.markRejected(entry.reportId, result.reason, started)) return Result.retry()
                }
            }
        }
        // Backoff and interrupted in-flight entries still require a future wake-up.
        return if (ReportSyncPolicy.requiresRetry(store.load())) Result.retry() else Result.success()
    }

    private companion object {
        const val MAX_BATCH_SIZE = 10
    }
}

/** Enter a short-lived device token on the phone. Never include it in the APK, prefs or work data. */
internal object SyncSession {
    private var value: String? = null
    private var employee: EmployeeSession? = null
    private var expires = 0L
    private var generation = 0L

    @Synchronized fun currentGeneration(): Long = generation

    @Synchronized fun isCurrent(session: Long, expected: String): Boolean =
        generation == session && token() == expected

    @Synchronized fun update(input: String) {
        generation++
        employee = null
        value = input.trim().takeIf { it.isNotEmpty() }
        expires = android.os.SystemClock.elapsedRealtime() + 8L * 60 * 60 * 1000
    }

    @Synchronized fun begin(worker: EmployeeSession, endpoint: String) {
        val remaining = worker.remainingMillis()
        require(remaining > 0)
        val bearer = worker.tokenForReports(endpoint)
        generation++
        employee = worker
        value = bearer
        expires = android.os.SystemClock.elapsedRealtime() + remaining
    }

    @Synchronized fun worker(): EmployeeSession? = token()?.let { employee }

    @Synchronized fun token(): String? {
        if (android.os.SystemClock.elapsedRealtime() >= expires) {
            value = null
            employee = null
        }
        return value
    }
}
