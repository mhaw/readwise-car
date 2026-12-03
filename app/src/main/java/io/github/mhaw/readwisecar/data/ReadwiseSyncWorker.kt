package io.github.mhaw.readwisecar.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.mhaw.readwisecar.ReadwiseCarApp
import kotlinx.coroutines.flow.Flow
import java.util.UUID
import java.util.concurrent.TimeUnit

class ReadwiseSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? ReadwiseCarApp ?: return Result.success()
        val isManual = inputData.getBoolean(KEY_MANUAL, false)
        if (!isManual && !app.tokenStore.autoSyncEnabled) {
            return Result.success()
        }
        if (app.tokenStore.apiToken.isBlank()) {
            return if (isManual) {
                Result.failure(workDataOf(KEY_ERROR to "Please save your Readwise token first."))
            } else {
                Result.success()
            }
        }

        var lastStatus = "Sync complete."
        setProgress(workDataOf(KEY_STATUS to "Starting sync..."))
        val res = app.repository.syncFromReadwise { msg ->
            lastStatus = msg
            setProgress(workDataOf(KEY_STATUS to msg))
        }
        return res.fold(
            onSuccess = {
                Result.success(workDataOf(KEY_STATUS to lastStatus))
            },
            onFailure = { err ->
                if (isManual) {
                    Result.failure(workDataOf(KEY_ERROR to (err.message ?: "Sync failed.")))
                } else {
                    Result.retry()
                }
            }
        )
    }

    companion object {
        private const val WORK_NAME = "readwise_wifi_auto_sync"
        private const val MANUAL_WORK_NAME = "readwise_manual_sync"
        private const val KEY_MANUAL = "manual"
        const val KEY_STATUS = "status"
        const val KEY_ERROR = "error"

        fun enqueueNow(context: Context): UUID {
            val wm = WorkManager.getInstance(context.applicationContext)
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<ReadwiseSyncWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_MANUAL to true))
                .build()
            wm.enqueueUniqueWork(
                MANUAL_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request
            )
            return request.id
        }

        fun observeManualSync(context: Context): Flow<List<WorkInfo>> =
            WorkManager.getInstance(context.applicationContext)
                .getWorkInfosForUniqueWorkFlow(MANUAL_WORK_NAME)

        fun syncSchedule(context: Context, enabled: Boolean) {
            val wm = WorkManager.getInstance(context.applicationContext)
            if (!enabled) {
                wm.cancelUniqueWork(WORK_NAME)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresBatteryNotLow(true)
                .build()
            val request = PeriodicWorkRequestBuilder<ReadwiseSyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            wm.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}
