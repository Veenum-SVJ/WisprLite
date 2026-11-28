package com.edib.openwhispr

import android.content.Context
import androidx.work.*
import java.util.concurrent.TimeUnit

class PendingDictationWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val id = inputData.getString(KEY_ID) ?: return Result.failure()
        val pending = PendingDictationRepository(applicationContext).use { it.get(id) } ?: return Result.success()
        if (PendingDictationPolicy.expired(pending.createdAt, System.currentTimeMillis())) {
            PendingDictationRepository(applicationContext).use { it.delete(id) }
            return Result.success()
        }
        val manual = inputData.getBoolean("manual", false) && runAttemptCount == 0
        if (!manual && pending.state == PendingState.FAILED && pending.failureCategory != null) {
            val automatic = pending.failureCategory == TranscriptionFailure.Category.NETWORK ||
                pending.failureCategory == TranscriptionFailure.Category.TRANSIENT_PROVIDER
            if (!automatic) return Result.success()
        }
        return when (val outcome = PendingDictationCoordinator(applicationContext).retry(id, PendingDictationCoordinator.Trigger.AUTOMATIC)) {
            is PendingDictationCoordinator.Outcome.Success -> {
                PendingDictationDelivery.deliver(applicationContext, id, outcome.text)
                Result.success()
            }
            is PendingDictationCoordinator.Outcome.Failed ->
                if (outcome.failure.retryAutomatically && runAttemptCount < 4) Result.retry() else Result.success()
            PendingDictationCoordinator.Outcome.AlreadyClaimedOrDeleted ->
                if (PendingDictationRepository(applicationContext).use { it.get(id) } != null) Result.retry() else Result.success()
        }
    }

    companion object {
        private const val KEY_ID = "pending_id"
        private const val PREFIX = "openwisper-pending-"

        fun schedule(context: Context, id: String, automatic: Boolean, initialDelaySeconds: Long = 0) {
            val request = OneTimeWorkRequestBuilder<PendingDictationWorker>()
                .setInputData(workDataOf(KEY_ID to id, "manual" to !automatic))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
                .apply { if (initialDelaySeconds > 0) setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS) }
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                PREFIX + id,
                if (automatic) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        fun cancel(context: Context, id: String) = WorkManager.getInstance(context).cancelUniqueWork(PREFIX + id)
    }
}
