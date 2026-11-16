package com.inspection.demo.phone

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object InspectionSyncScheduler {
    private const val UNIQUE_WORK_NAME = "inspection-report-sync"

    fun enqueue(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<InspectionSyncWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            // Preserve a wake-up if a report arrives after the current worker's
            // final queue read but before it finishes. A successor runs serially;
            // cancelled or failed chains can start again without losing reports.
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }
}
