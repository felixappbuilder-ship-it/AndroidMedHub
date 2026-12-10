package com.medhurb.app.data.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.medhurb.app.data.local.MedVixDatabase
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Native Android WorkManager worker guaranteeing background synchronization and
 * offline mutation queue delivery across app restarts and Doze mode.
 *
 * Replaces the background timer and offline queue flushing portions of
 * scripts/sync.js and scripts/offline.js.
 */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val UNIQUE_PERIODIC_SYNC_WORK = "medvix_periodic_background_sync"
        private const val UNIQUE_QUEUE_FLUSH_WORK = "medvix_offline_queue_flush"
        private const val UNIQUE_IMMEDIATE_SYNC_WORK = "medvix_immediate_full_sync"

        const val KEY_QUEUE_ONLY = "queue_only"
        const val KEY_FORCE_FULL_SYNC = "force_full_sync"
        const val KEY_FORCE_PUBLIC_ASSETS = "force_public_assets"

        private const val MAX_RETRY_ATTEMPTS = 5
        private const val INITIAL_BACKOFF_SECONDS = 30L

        

        /**
         * Registers the 30-minute periodic background sync job (with a 5-minute flex window,
         * matching sync.js periodic timing) constrained to active internet connectivity.
         * Safe to call on every Application.onCreate() due to ExistingPeriodicWorkPolicy.KEEP.
         */
        fun schedulePeriodicBackgroundSync(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(
                repeatInterval = 30L,
                repeatIntervalTimeUnit = TimeUnit.MINUTES,
                flexTimeInterval = 5L,
                flexTimeIntervalUnit = TimeUnit.MINUTES
            )
                .setConstraints(ResourceGuard.periodicSyncWorkConstraints())
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    INITIAL_BACKOFF_SECONDS,
                    TimeUnit.SECONDS
                )
                .setInputData(
                    workDataOf(
                        KEY_QUEUE_ONLY to false,
                        KEY_FORCE_FULL_SYNC to false,
                        KEY_FORCE_PUBLIC_ASSETS to false
                    )
                )
                .build()

            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(
                    UNIQUE_PERIODIC_SYNC_WORK,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
        }

        /**
         * Enqueues an immediate, network-constrained one-time worker to drain the offline
         * sync_queue as soon as connectivity is available. Call this right after inserting
         * an offline action into MedVixDatabase.enqueueSyncItem().
         */
        fun enqueueImmediateQueueFlush(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(ResourceGuard.criticalQueueWorkConstraints())
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    INITIAL_BACKOFF_SECONDS,
                    TimeUnit.SECONDS
                )
                .setInputData(
                    workDataOf(
                        KEY_QUEUE_ONLY to true,
                        KEY_FORCE_FULL_SYNC to false,
                        KEY_FORCE_PUBLIC_ASSETS to false
                    )
                )
                .build()

            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(
                    UNIQUE_QUEUE_FLUSH_WORK,
                    ExistingWorkPolicy.APPEND_OR_REPLACE,
                    request
                )
        }

        /**
         * Enqueues an immediate bidirectional sync (push deltas, drain queue, pull history/notes,
         * and check public asset versions).
         */
        fun enqueueImmediateFullSync(
            context: Context,
            forceFullSync: Boolean = false,
            forcePublicAssets: Boolean = false
        ) {
            val constraints = if (forceFullSync || forcePublicAssets) {
                ResourceGuard.criticalQueueWorkConstraints()
            } else {
                ResourceGuard.periodicSyncWorkConstraints()
            }
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    INITIAL_BACKOFF_SECONDS,
                    TimeUnit.SECONDS
                )
                .setInputData(
                    workDataOf(
                        KEY_QUEUE_ONLY to false,
                        KEY_FORCE_FULL_SYNC to forceFullSync,
                        KEY_FORCE_PUBLIC_ASSETS to forcePublicAssets
                    )
                )
                .build()

            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(
                    UNIQUE_IMMEDIATE_SYNC_WORK,
                    if (forceFullSync) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                    request
                )
        }

        /**
         * Cancels all scheduled background sync jobs (e.g., on user sign-out or local reset).
         */
        fun cancelAllSyncWork(context: Context) {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(UNIQUE_PERIODIC_SYNC_WORK)
            wm.cancelUniqueWork(UNIQUE_QUEUE_FLUSH_WORK)
            wm.cancelUniqueWork(UNIQUE_IMMEDIATE_SYNC_WORK)
        }
    }

    override suspend fun doWork(): Result {
        val syncManager = runCatching { SyncManager.getInstance() }.getOrNull()
            ?: return if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()

        val queueOnly = inputData.getBoolean(KEY_QUEUE_ONLY, false)
        val forceFullSync = inputData.getBoolean(KEY_FORCE_FULL_SYNC, false)
        val forcePublicAssets = inputData.getBoolean(KEY_FORCE_PUBLIC_ASSETS, false)

        val isUserForced = forceFullSync || forcePublicAssets
        val requiredTier = if (queueOnly) {
            ResourceGuard.WorkloadTier.CRITICAL_QUEUE
        } else {
            ResourceGuard.WorkloadTier.STANDARD_DELTA
        }

        // If deferred by battery saver, roaming, or low RAM, return Result.success()
        // (NOT Result.retry()) so WorkManager does not spin-wake every 30 seconds.
        val verdict = ResourceGuard.evaluate(
            context = applicationContext,
            tier = requiredTier,
            userInitiated = isUserForced
        )
        if (verdict is ResourceGuard.GuardVerdict.Deferred) {
            return Result.success()
        }

        return try {
            if (queueOnly) {
                syncManager.processSyncQueue()
            } else {
                val syncOk = syncManager.syncIfNeeded(force = forceFullSync)
                if (forcePublicAssets) {
                    syncManager.syncPublicAssets(force = true)
                }
                if (!syncOk && runAttemptCount < MAX_RETRY_ATTEMPTS) {
                    return Result.retry()
                }
            }

            // If transient errors left items in sync_queue, schedule exponential backoff retry
            val remainingPending = MedVixDatabase.getInstance(applicationContext)
                .syncQueueDao()
                .getPendingCount()

            if (remainingPending > 0 && runAttemptCount < MAX_RETRY_ATTEMPTS) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (_: IOException) {
            if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()
        } catch (_: Exception) {
            if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()
        }
    }
}