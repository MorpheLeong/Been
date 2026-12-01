package com.bugchecking.app

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteDatabaseLockedException
import android.os.Parcel
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.work.*
import kotlinx.coroutines.*
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Process-local registration gate. Failed attempts release it; configuration changes invalidate it. */
internal object CaptureRestoreGate {
    private var key: LifeTrackingSettings? = null
    private var inFlight = false
    private var completed = false
    private var capabilities = 0
    @Synchronized fun begin(settings: LifeTrackingSettings, stale: Boolean, capabilityKey: Int = 0): Boolean {
        if (inFlight || (completed && key == settings && capabilities == capabilityKey && !stale)) return false
        key = settings; capabilities = capabilityKey; inFlight = true; completed = false
        return true
    }
    @Synchronized fun complete() { if (inFlight) { inFlight = false; completed = true } }
    @Synchronized fun failed() { inFlight = false; completed = false }
}

/** Only failed deliveries enter this private journal; no schema or sensor-policy changes. */
internal object CaptureRecovery {
    private val errorEpoch = java.util.concurrent.atomic.AtomicLong(0)
    internal fun failureEpoch(): Long = errorEpoch.get()
    private const val RECEIVED = "been.capture.received"
    private const val ELAPSED = "been.capture.elapsed"
    private const val KIND = "been.capture.kind"
    private const val ID = "been.capture.receipt"
    private const val REPLAY = "been.capture.replay"
    private const val WORK = "been-capture-storage-recovery"
    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences(WORK, Context.MODE_PRIVATE)
    private fun directory(context: Context) = File(context.applicationContext.noBackupFilesDir, WORK).also { check(it.exists() || it.mkdirs()) }
    internal fun isReplay(intent: Intent): Boolean = intent.getBooleanExtra(REPLAY, false)
    internal fun failureCode(context: Context): String? = preferences(context).getString("last_error", null)
    fun receivedUtc(intent: Intent): Long = intent.getLongExtra(RECEIVED, System.currentTimeMillis())
    fun receivedElapsed(intent: Intent): Long = intent.getLongExtra(ELAPSED, SystemClock.elapsedRealtimeNanos())
    internal fun stamp(intent: Intent, kind: String): Intent = Intent(intent).apply {
        if (!hasExtra(RECEIVED)) putExtra(RECEIVED, System.currentTimeMillis())
        if (!hasExtra(ELAPSED)) putExtra(ELAPSED, SystemClock.elapsedRealtimeNanos())
        if (!hasExtra(ID)) putExtra(ID, UUID.randomUUID().toString())
        putExtra(KIND, kind)
    }
    internal fun pending(context: Context): List<File> = directory(context).listFiles { f -> f.extension == "parcel" }.orEmpty().sortedBy { it.name }
    internal fun save(context: Context, receipt: Intent): File {
        val id = requireNotNull(receipt.getStringExtra(ID)); require(id.matches(Regex("[a-zA-Z0-9-]+")))
        val parcel = Parcel.obtain()
        val bytes = try { receipt.writeToParcel(parcel, 0); parcel.marshall() } finally { parcel.recycle() }
        val file = File(directory(context), "$id.parcel"); val atomic = AtomicFile(file); val stream = atomic.startWrite()
        try { stream.write(bytes); atomic.finishWrite(stream) } catch (failure: Throwable) { atomic.failWrite(stream); throw failure }
        return file
    }
    internal fun read(file: File): Intent {
        val bytes = AtomicFile(file).readFully(); val parcel = Parcel.obtain()
        return try { parcel.unmarshall(bytes, 0, bytes.size); parcel.setDataPosition(0); Intent.CREATOR.createFromParcel(parcel).apply { setExtrasClassLoader(CaptureRecovery::class.java.classLoader); putExtra(REPLAY, true) } } finally { parcel.recycle() }
    }
    internal fun process(context: Context, intent: Intent): Boolean {
        return when (intent.getStringExtra(KIND)) {
            "LOCATION" -> PassiveLocationReceiver.process(context, intent)
            "ACTIVITY" -> ActivitySampleReceiver.process(context, intent)
            "TRANSITION" -> ActivityTransitionReceiver.process(context, intent)
            else -> error("Unknown capture receipt kind")
        }
    }
    @Synchronized internal fun error(context: Context, phase: String, failure: Throwable) {
        errorEpoch.incrementAndGet()
        Log.e("BeenCaptureRecovery", "capture_failed phase=$phase type=${failure.javaClass.simpleName}", failure)
        preferences(context).edit().putString("last_error", "$phase:${failure.javaClass.simpleName}").putLong("failed_at", System.currentTimeMillis()).commit()
        CaptureRestoreGate.failed()
        context.sendBroadcast(Intent(LifeTrackingCoordinator.ACTION_STATE_CHANGED).setPackage(context.packageName))
    }
    /** SQLite failures are diagnosed and preserved; cancellation and programming errors retain semantics. */
    internal fun attempt(context: Context, receipt: Intent, requestRecovery: () -> Unit = { schedule(context, "delivery_failure") }, operation: () -> Unit): Boolean {
        return try { operation(); true } catch (failure: SQLiteException) {
            error(context, "delivery", failure)
            // AtomicFile failure remains visible; never report a delivery as saved if journaling failed.
            try { save(context, receipt) } catch (storage: Exception) { Log.e("BeenCaptureRecovery", "capture_journal_failed", storage); error(context, "journal_terminal", storage) }
            try { requestRecovery() } catch (queue: Exception) { if (queue is CancellationException) throw queue; error(context, "recovery_enqueue", queue) }
            false
        }
    }
    /** Async subscription acknowledgements have no raw receipt to replay. A lock invalidates the
     * registration gate and remains visible until the next natural recovery opportunity. */
    internal fun control(context: Context, operation: () -> Unit): Job = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        try { operation() } catch (failure: SQLiteException) { error(context, "subscription_callback", failure) }
    }
    fun dispatch(context: Context, original: Intent, kind: String, finish: () -> Unit) {
        val app = context.applicationContext; val receipt = stamp(original, kind)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try { attempt(app, receipt) { process(app, receipt) } } finally { finish() }
        }
    }
    fun schedule(context: Context, reason: String) {
        try {
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(WORK, if (reason == "process_start") ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<CaptureStorageRecoveryWorker>()
                .setInputData(workDataOf("reason" to reason))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())
        } catch (failure: Exception) { error(context, "recovery_enqueue", failure) }
    }
    internal fun insertActivity(repository: LifeJourneyRepository, value: ActivityObservation, intent: Intent): Long =
        repository.insertCaptureActivity(value, intent.getBooleanExtra(REPLAY, false))
    @Synchronized internal fun replay(context: Context, deliver: (Intent) -> Boolean = { process(context, it) }): Int {
        var count = 0
        for (file in pending(context)) {
            if (!deliver(read(file))) return count
            check(file.delete()) { "Cannot acknowledge capture receipt ${file.name}" }
            count++
        }
        return count
    }
    @Synchronized internal fun clearErrorIfUnchanged(context: Context, startedEpoch: Long): Boolean {
        if (startedEpoch != errorEpoch.get()) return false
        val hadError = failureCode(context) != null
        preferences(context).edit().remove("last_error").remove("failed_at").commit()
        if (hadError) context.sendBroadcast(Intent(LifeTrackingCoordinator.ACTION_STATE_CHANGED).setPackage(context.packageName))
        return true
    }
}

class CaptureStorageRecoveryWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val startedEpoch = CaptureRecovery.failureEpoch()
        try {
            CaptureRecovery.replay(applicationContext)
            LifeTrackingCoordinator.restoreSubscriptions(applicationContext)
            val clean = CaptureRecovery.pending(applicationContext).isEmpty() && CaptureRecovery.clearErrorIfUnchanged(applicationContext, startedEpoch)
            if (clean) Result.success()
            else if (runAttemptCount < 2) Result.retry()
            else Result.failure(workDataOf("error" to "recovery_changed_during_attempt"))
        } catch (failure: SQLiteDatabaseLockedException) {
            CaptureRecovery.error(applicationContext, "recovery", failure)
            // Three bounded attempts; receipts survive failure and the next natural process start.
            if (runAttemptCount < 2) Result.retry() else Result.failure(workDataOf("error" to "SQLITE_BUSY"))
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            CaptureRecovery.error(applicationContext, "recovery_terminal", failure)
            Result.failure(workDataOf("error" to failure.javaClass.simpleName))
        }
    }
}
