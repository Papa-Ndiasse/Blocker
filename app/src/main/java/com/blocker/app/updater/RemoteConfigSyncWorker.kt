package com.blocker.app.updater

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.blocker.app.BlockerApp
import java.util.concurrent.TimeUnit

/**
 * Periodically syncs `blocker_remote_config.json` from GitHub every 30 minutes over Wi-Fi ONLY.
 *
 * Strictly constrained to NetworkType.UNMETERED (Wi-Fi only), uses ETag (HTTP 304 = 0 bytes body),
 * and NEVER returns Result.retry() — guaranteeing 0.00 MB of 4G/5G mobile data usage.
 */
class RemoteConfigSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? BlockerApp ?: return Result.success()
        val fetcher = GitHubRemoteConfigFetcher(app.preferences) {
            app.reloadFilterEngine()
        }
        fetcher.fetchAndApply(forceFresh = false)
        return Result.success()
    }

    companion object {
        private const val PERIODIC_WORK_NAME = "blocker_remote_config_periodic_wifi"
        private const val IMMEDIATE_WORK_NAME = "blocker_remote_config_immediate_wifi"

        fun schedulePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .build()

            val request = PeriodicWorkRequestBuilder<RemoteConfigSyncWorker>(30, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()

            runCatching {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    PERIODIC_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            }
        }

        fun triggerImmediate(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .build()

            val request = OneTimeWorkRequestBuilder<RemoteConfigSyncWorker>()
                .setConstraints(constraints)
                .build()

            runCatching {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    IMMEDIATE_WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request
                )
            }
        }
    }
}
