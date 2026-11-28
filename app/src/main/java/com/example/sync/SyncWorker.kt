package com.example.sync

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.PosApp
import com.example.security.LicenseSecurityManager
import java.util.concurrent.TimeUnit

/**
 * WorkManager background worker executing bidirectional Offline-First Cloud Sync
 * whenever network connectivity is available, with exponential backoff on transient failures.
 */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            val posApp = applicationContext as? PosApp ?: return Result.success()
            val syncManager = posApp.appContainer.syncManager
            if (!syncManager.isAutoSyncReady()) {
                return Result.success()
            }
            val deviceId = LicenseSecurityManager.getDeviceId(applicationContext)
            val result = syncManager.performBackgroundSync(deviceId)
            when {
                result.ok -> Result.success()
                result.accountSuspended -> Result.failure()
                else -> Result.retry()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Background sync failed; scheduling retry", t)
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "SyncWorker"
        const val PERIODIC_WORK_NAME = "RmPosCloudPeriodicSync"
        const val IMMEDIATE_WORK_NAME = "RmPosCloudImmediateSync"

        private fun connectedConstraints(): Constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(connectedConstraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun enqueueImmediate(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(connectedConstraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request
            )
        }
    }
}
