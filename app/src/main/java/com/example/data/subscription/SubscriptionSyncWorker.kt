package com.example.data.subscription

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.MasqueVpnApp
import com.example.data.local.SubscriptionEntity
import java.util.concurrent.TimeUnit

class SubscriptionSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val subscriptionId = inputData.getLong(KEY_SUBSCRIPTION_ID, -1L)
        if (subscriptionId <= 0L) return Result.failure()

        val repository = (applicationContext as MasqueVpnApp).repository
        val syncResult = repository.syncSubscription(subscriptionId)
        return if (syncResult.isSuccess) {
            Result.success()
        } else {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    companion object {
        const val KEY_SUBSCRIPTION_ID = "subscription_id"
    }
}

class SubscriptionScheduler(private val context: Context) {

    fun scheduleOrCancel(subscription: SubscriptionEntity) {
        val workManager = WorkManager.getInstance(context)
        val uniqueWorkName = workName(subscription.id)

        if (!subscription.autoUpdateEnabled) {
            workManager.cancelUniqueWork(uniqueWorkName)
            return
        }

        val intervalMinutes = subscription.effectiveIntervalMinutes().toLong().coerceAtLeast(15L)

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val input = Data.Builder()
            .putLong(SubscriptionSyncWorker.KEY_SUBSCRIPTION_ID, subscription.id)
            .build()

        val workRequest = PeriodicWorkRequestBuilder<SubscriptionSyncWorker>(
            intervalMinutes,
            TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .setInputData(input)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .addTag(TAG_SUBSCRIPTION_SYNC)
            .build()

        workManager.enqueueUniquePeriodicWork(
            uniqueWorkName,
            ExistingPeriodicWorkPolicy.UPDATE,
            workRequest
        )
    }

    fun cancel(subscriptionId: Long) {
        WorkManager.getInstance(context).cancelUniqueWork(workName(subscriptionId))
    }

    private fun workName(subscriptionId: Long): String = "masque_sub_sync_$subscriptionId"

    companion object {
        private const val TAG_SUBSCRIPTION_SYNC = "masque_subscription_sync"
    }
}
