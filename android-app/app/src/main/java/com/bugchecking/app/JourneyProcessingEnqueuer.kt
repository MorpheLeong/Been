package com.bugchecking.app

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** One pending successor covers all facts committed before it starts. Running work is not
 * sufficient: KEEP would lose a request after the worker's final persisted-progress check. */
internal object JourneyProcessingEnqueuer {
    private const val NAME = "life-journey-processing"
    private val requests = Channel<Context>(Channel.CONFLATED)
    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            for (context in requests) {
                try {
                    val manager = WorkManager.getInstance(context)
                    val pending = manager.getWorkInfos(WorkQuery.Builder.fromUniqueWorkNames(listOf(NAME))
                        .addStates(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED)).build())
                        .get(5, TimeUnit.SECONDS)
                    if (pending.isEmpty()) {
                        manager.enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE,
                            OneTimeWorkRequestBuilder<LifeJourneyProcessingWorker>().build())
                            .result.get(5, TimeUnit.SECONDS)
                    }
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    CaptureRecovery.error(context, "journey_enqueue", failure)
                    // A single durable fallback; do not kill the consumer or silently lose future requests.
                    try {
                        WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE,
                            OneTimeWorkRequestBuilder<LifeJourneyProcessingWorker>().build()).result.get(5, TimeUnit.SECONDS)
                    } catch (fallback: Exception) {
                        if (fallback is CancellationException) throw fallback
                        CaptureRecovery.error(context, "journey_enqueue_fallback", fallback)
                    }
                }
            }
        }
    }
    fun enqueue(context: Context) {
        check(requests.trySend(context.applicationContext).isSuccess) { "journey_enqueue_closed" }
    }
}
