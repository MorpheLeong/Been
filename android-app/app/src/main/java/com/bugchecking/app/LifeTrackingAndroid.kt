package com.bugchecking.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityRecognitionResult
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionEvent
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.TimeUnit

internal fun hasForegroundLocation(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

internal fun hasPreciseLocation(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

internal fun hasBackgroundLocation(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

internal fun hasActivityRecognition(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

internal fun hasGoogleLocationServices(context: Context): Boolean =
    GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

@Suppress("DEPRECATION")
private fun Location.isMockCompatible(): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) isMock else isFromMockProvider

internal fun Location.toLifeSample(
    sessionId: String? = null,
    passive: Boolean = false,
): LocationSample = LocationSample(
    sessionId = sessionId,
    utcMillis = time.takeIf { it > 0L } ?: System.currentTimeMillis(),
    elapsedRealtimeNanos = elapsedRealtimeNanos.takeIf { it > 0L } ?: SystemClock.elapsedRealtimeNanos(),
    latitude = latitude,
    longitude = longitude,
    horizontalAccuracyMeters = if (hasAccuracy()) accuracy.coerceAtLeast(0f) else 10_000f,
    speedMetersPerSecond = if (hasSpeed()) speed.coerceAtLeast(0f) else null,
    bearingDegrees = if (hasBearing()) bearing else null,
    altitudeMeters = if (hasAltitude()) altitude else null,
    provider = provider,
    source = when {
        passive -> LocationSampleSource.PASSIVE
        provider.equals(LocationManager.GPS_PROVIDER, true) -> LocationSampleSource.GPS
        provider.equals(LocationManager.NETWORK_PROVIDER, true) -> LocationSampleSource.NETWORK
        provider.equals("fused", true) -> LocationSampleSource.FUSED
        else -> LocationSampleSource.UNKNOWN
    },
    isMock = isMockCompatible(),
)

class ActivityTransitionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!(ActivityTransitionResult.hasResult(intent))) return
        val pending = goAsync()
        CaptureRecovery.dispatch(context, intent, "TRANSITION") { pending.finish() }
    }
    companion object {
        internal fun process(context: Context, intent: Intent): Boolean {

                val repository = LifeJourneyRepository(PassportDb.shared(context))
                val settings = repository.settings()
                if (settings.appMode != AppTrackingMode.LIFE_JOURNEY || !settings.passiveEnabled) return false
                val nowUtcMillis = CaptureRecovery.receivedUtc(intent)
                val nowElapsedNanos = CaptureRecovery.receivedElapsed(intent)
                val observations = ActivityTransitionResult.extractResult(intent)?.transitionEvents.orEmpty()
                    .sortedBy(ActivityTransitionEvent::getElapsedRealTimeNanos)
                    .map { event -> event.toObservation(nowUtcMillis, nowElapsedNanos) }
                observations.forEach { observation ->
                    val id = CaptureRecovery.insertActivity(repository, observation, intent)
                    repository.insertTrackingEvent(TrackingEvent(
                        type = if (observation.type == MotionType.STILL) TrackingEventType.ACTIVITY_STILL
                        else if (observation.type == MotionType.UNKNOWN) TrackingEventType.ACTIVITY_MOVING
                        else TrackingEventType.ACTIVITY_MOVING,
                        utcMillis = observation.utcMillis,
                        elapsedRealtimeNanos = observation.elapsedRealtimeNanos,
                        activityObservationId = id,
                        reason = observation.rawType,
                    ))
                }
                if (!CaptureRecovery.isReplay(intent)) {
                    repository.recordCaptureDelivery("GMS_TRANSITION", fresh = true, deliveredAtUtcMillis = nowUtcMillis)
                    LifeTrackingCoordinator.recordActivityDelivery(context)
                    observations.lastOrNull()?.let { LifeTrackingCoordinator.updateMotion(context, it.type) }
                }
                LifeJourneyProcessingWorker.enqueue(context)


            return true
        }
    }
}

class ActivitySampleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!(ActivityRecognitionResult.hasResult(intent))) return
        val pending = goAsync()
        CaptureRecovery.dispatch(context, intent, "ACTIVITY") { pending.finish() }
    }
    companion object {
        internal fun process(context: Context, intent: Intent): Boolean {
            try {
                val result = ActivityRecognitionResult.extractResult(intent) ?: return false
                val repository = LifeJourneyRepository(PassportDb.shared(context))
                val settings = repository.settings()
                if (settings.appMode != AppTrackingMode.LIFE_JOURNEY || !settings.passiveEnabled) return false
                val receivedAt = CaptureRecovery.receivedUtc(intent)
                val isHeartbeat = intent.action == LifeTrackingCoordinator.ACTION_ACTIVITY_HEARTBEAT
                val channel = if (isHeartbeat) {
                    "GMS_ACTIVITY_HEARTBEAT"
                } else "GMS_ACTIVITY_SAMPLE"
                val isReplay = CaptureRecovery.isReplay(intent)
                if (!isReplay) repository.recordCaptureDelivery(channel, fresh = true, deliveredAtUtcMillis = receivedAt)
                if (!isReplay) LifeTrackingCoordinator.recordActivityDelivery(context)
                val detected = result.mostProbableActivity
                if (detected.confidence < 75) {
                    if (!isReplay) LifeTrackingCoordinator.syncPowerProfile(context)
                    return true
                }
                val motion = detectedActivityToMotion(detected.type)
                if (motion == MotionType.UNKNOWN) {
                    if (!isReplay) LifeTrackingCoordinator.syncPowerProfile(context)
                    return true
                }
                val observation = ActivityObservation(
                    utcMillis = receivedAt,
                    elapsedRealtimeNanos = CaptureRecovery.receivedElapsed(intent),
                    type = motion,
                    confidence = detected.confidence,
                    source = ActivityObservationSource.GMS_SAMPLE,
                    rawType = "SAMPLE:${detected.type}",
                    receivedAtUtcMillis = receivedAt,
                    bootSessionId = "boot-${(receivedAt - CaptureRecovery.receivedElapsed(intent) / 1_000_000L) / 120_000L}",
                )
                val id = CaptureRecovery.insertActivity(repository, observation, intent)
                repository.insertTrackingEvent(TrackingEvent(
                    type = if (motion == MotionType.STILL) TrackingEventType.ACTIVITY_STILL else TrackingEventType.ACTIVITY_MOVING,
                    utcMillis = observation.utcMillis,
                    elapsedRealtimeNanos = observation.elapsedRealtimeNanos,
                    activityObservationId = id,
                    reason = observation.rawType,
                ))
                if (!isReplay) LifeTrackingCoordinator.updateMotion(context, motion)
                val currentProfile = LifeTrackingCoordinator.currentPowerProfile(context)
                if (isReplay || CapturePowerPolicy.shouldEnqueueDerivationOnActivitySample(currentProfile, motion, isHeartbeat)) {
                    LifeJourneyProcessingWorker.enqueue(context)
                }
             } finally { if (!CaptureRecovery.isReplay(intent) && intent.action != LifeTrackingCoordinator.ACTION_ACTIVITY_HEARTBEAT) LifeTrackingCoordinator.stopBoundedActivitySample(context) }

            return true
        }
    }
}

class PassiveLocationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!(LocationResult.hasResult(intent) || intent.hasExtra(LocationManager.KEY_LOCATION_CHANGED))) return
        val pending = goAsync()
        CaptureRecovery.dispatch(context, intent, "LOCATION") { pending.finish() }
    }
    companion object {
        internal fun process(context: Context, intent: Intent, repository: LifeJourneyRepository = LifeJourneyRepository(PassportDb.shared(context))): Boolean {
            val locations = LocationResult.extractResult(intent)?.locations
                ?: IntentCompat.getParcelableExtra(intent, LocationManager.KEY_LOCATION_CHANGED, Location::class.java)?.let(::listOf)
                ?: emptyList()
            if (locations.isEmpty()) return false
            val settings = repository.settings()
            if (settings.appMode != AppTrackingMode.LIFE_JOURNEY || !settings.passiveEnabled) return false
            val receivedAt = CaptureRecovery.receivedUtc(intent)
            val channel = when (intent.action) {
                LifeTrackingCoordinator.ACTION_HEARTBEAT_LOCATION -> LocationIngestChannel.HEARTBEAT
                LifeTrackingCoordinator.ACTION_SYSTEM_LOCATION -> when (locations.firstOrNull()?.provider) {
                    LocationManager.GPS_PROVIDER -> LocationIngestChannel.SYSTEM_GPS
                    LocationManager.NETWORK_PROVIDER -> LocationIngestChannel.SYSTEM_NETWORK
                    LocationManager.PASSIVE_PROVIDER -> LocationIngestChannel.SYSTEM_PASSIVE
                    LocationManager.FUSED_PROVIDER -> LocationIngestChannel.SYSTEM_FUSED
                    else -> LocationIngestChannel.UNKNOWN
                }
                LifeTrackingCoordinator.ACTION_PRIMARY_LOCATION -> LocationIngestChannel.GMS_FUSED
                else -> LocationIngestChannel.UNKNOWN
            }
            val isReplay = CaptureRecovery.isReplay(intent)
            var hasNewlyStoredSample = false
            var hasNewlyStoredFreshSample = false
            val speedHints = locations.mapNotNull { location ->
                val sample = location.toLifeSample(passive = true)
                if (!sample.isValid()) return@mapNotNull null
                val age = receivedAt - sample.utcMillis
                val freshness = if (age in -30_000L..2 * 60_000L) LocationFreshness.FRESH else LocationFreshness.CACHED
                val appended = repository.appendLocation(
                    sample,
                    receivedAt,
                    bootSessionId(sample),
                    channel,
                    freshness,
                )
                val saved = (appended as? LocationFactAppendResult.Stored)?.sample
                if (saved != null) {
                    hasNewlyStoredSample = true
                    if (freshness == LocationFreshness.FRESH) {
                        hasNewlyStoredFreshSample = true
                        if (!isReplay) {
                            BootCaptureRecovery.recordFreshCallback(context, repository, saved.id, channel)
                        }
                    }
                }
                if (saved != null && freshness == LocationFreshness.FRESH && !isReplay && location.hasSpeed()) saved to location
                else null
            }
            if (hasNewlyStoredSample || isReplay) {
                LifeJourneyProcessingWorker.enqueue(context)
            }
            speedHints.forEach { (saved, location) ->
                    repository.insertTrackingEvent(TrackingEvent(
                        type = TrackingEventType.SPEED_HINT,
                        utcMillis = receivedAt,
                        elapsedRealtimeNanos = saved.elapsedRealtimeNanos,
                        sampleId = saved.id,
                        reason = "speed_mps=${location.speed}",
                    ))
                    if (location.speed >= 0.8f && location.accuracy <= 100f) {
                        LifeTrackingCoordinator.onMotionSuspected(context, "speed_mps=${location.speed}")
                    }
            }
            if (!isReplay) repository.recordCaptureDelivery(
                channel.name,
                fresh = locations.any { receivedAt - it.time in -30_000L..2 * 60_000L },
                deliveredAtUtcMillis = receivedAt,
            )
            if (!isReplay && hasNewlyStoredFreshSample) {
                val recent = repository.freshSamplesBetween(receivedAt - 10 * 60_000L, receivedAt + 30_000L).takeLast(2)
                if (recent.size == 2) {
                    val activeAnchor = repository.activeConfirmedStayAnchor()
                    if (CapturePowerPolicy.shouldSuspectLocationDisplacement(
                            previous = recent[0],
                            current = recent[1],
                            hasNewlyStoredFreshSample = true,
                            activeConfirmedStayAnchor = activeAnchor,
                        )
                    ) {
                        val rawDistance = distanceMeters(recent[0], recent[1])
                        LifeTrackingCoordinator.onMotionSuspected(context, "displacement_m=${rawDistance.toInt()}")
                    }
                }
            }
            if (!isReplay) {
                LifeTrackingCoordinator.recordLocationDelivery(context)
                LifeTrackingCoordinator.syncPowerProfile(context)
            }


            return true
        }
    }
}

class LifeTrackingBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        Log.i(BootCaptureRecovery.LOG_TAG, "receiver_enter action=$action")
        val app = context.applicationContext
        when (action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> BootCaptureRecovery.listenForUnlock(app)
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Unit
            else -> return
        }
        if (!isUserUnlocked(app)) {
            Log.i(BootCaptureRecovery.LOG_TAG, "receiver_waiting_for_unlock action=$action")
            return
        }
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                BootCaptureRecovery.enqueue(app, action)
            } catch (error: Exception) {
                Log.e(BootCaptureRecovery.LOG_TAG, "receiver_recovery_failed action=$action", error)
                throw error
            } finally {
                pending.finish()
            }
        }
    }
}

private fun isUserUnlocked(context: Context): Boolean =
    context.getSystemService(UserManager::class.java).isUserUnlocked

internal object BootCaptureRecovery {
    const val KEY_BOOT = "capture_recovery_boot"
    private const val PREFS = "life_capture_boot"
    private const val LOCKED_BOOT = "locked_boot"
    const val LOG_TAG = "BeenCaptureRecovery"
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_USER_UNLOCKED) return
            Log.i(LOG_TAG, "unlock_receiver_enter")
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    enqueue(context.applicationContext, Intent.ACTION_USER_UNLOCKED)
                } catch (error: Exception) {
                    Log.e(LOG_TAG, "unlock_recovery_failed", error)
                    throw error
                } finally {
                    pending.finish()
                }
            }
        }
    }
    private var listening = false

    @Synchronized
    fun listenForUnlock(context: Context) {
        if (listening) return
        val journal = context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = bootKey(context)
        journal.edit().putString(LOCKED_BOOT, key).apply()
        android.util.Log.i(LOG_TAG, "$key locked_boot_received")
        ContextCompat.registerReceiver(
            context, unlockReceiver, IntentFilter(Intent.ACTION_USER_UNLOCKED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        listening = true
        Log.i(LOG_TAG, "$key unlock_listener_registered")
    }

    @Synchronized
    private fun stopListening(context: Context) {
        if (!listening) return
        context.unregisterReceiver(unlockReceiver)
        listening = false
    }

    fun bootKey(context: Context): String =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
            .takeIf { it >= 0 }?.let { "boot-count-$it" }
            ?: "boot-" + ((System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 120_000L)

    fun recordFreshCallback(
        context: Context,
        repository: LifeJourneyRepository,
        sampleId: Long,
        channel: LocationIngestChannel,
    ) {
        runCatching {
            val boot = bootKey(context)
            if (repository.hasBootRecoveryEvent(TrackingEventType.BOOT_RECOVERY_STARTED, boot)) {
                repository.recordBootRecoveryOnce(TrackingEventType.BOOT_RECOVERY_FIRST_FRESH, boot, channel.name, sampleId)
            }
        }
    }

    fun enqueue(context: Context, action: String) {
        stopListening(context)
        val key = bootKey(context)
        android.util.Log.i(LOG_TAG, "$key received=$action")
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            repository.insertTrackingEvent(TrackingEvent(
                type = TrackingEventType.SYSTEM_PACKAGE_REPLACED,
                utcMillis = System.currentTimeMillis(),
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),
                reason = key,
            ))
            LifeTrackingCoordinator.restoreSubscriptions(context)
            return
        }
        val journal = context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lockedBootSeen = journal.getString(LOCKED_BOOT, null) == key
        repository.recordBootRecoveryOnce(
            TrackingEventType.SYSTEM_BOOT, key, "$action|locked_boot_seen=$lockedBootSeen",
        )
        if (repository.hasBootRecoveryEvent(TrackingEventType.BOOT_RECOVERY_REQUESTS_ISSUED, key)) return
        try {
            val work = OneTimeWorkRequestBuilder<LifeTrackingHealthWorker>()
                .setInputData(workDataOf(KEY_BOOT to key))
                .build()
            Log.i(LOG_TAG, "$key enqueue_requested")
            WorkManager.getInstance(context)
                .enqueueUniqueWork("life-tracking-boot-$key", ExistingWorkPolicy.KEEP, work)
                .result.get(5, TimeUnit.SECONDS)
            Log.i(LOG_TAG, "$key enqueue_accepted")
            repository.recordBootRecoveryOnce(TrackingEventType.BOOT_RECOVERY_QUEUED, key)
        } catch (error: Exception) {
            Log.e(LOG_TAG, "$key enqueue_failed", error)
            repository.recordBootRecoveryOnce(
                TrackingEventType.BOOT_RECOVERY_FAILED, key, "enqueue:" + error.javaClass.simpleName,
            )
        }
    }
}

enum class LifeTrackingRuntimeStatus { PAUSED, REGISTERING, READY, LIMITED, STALE }

data class LifeTrackingRuntimeState(
    val status: LifeTrackingRuntimeStatus,
    val locationRegistered: Boolean,
    val heartbeatRegistered: Boolean,
    val activityRegistered: Boolean,
    val lastDeliveryUtcMillis: Long? = null,
    val failureCode: String? = null,
)

private object LifeTrackingRuntimeStore {
    private const val PREFS = "life_tracking_runtime"
    private const val STALE_AFTER_MILLIS = 2 * 60 * 60_000L
    private const val KEY_REGISTERING = "registering"
    private const val KEY_LOCATION = "location_registered"
    private const val KEY_HEARTBEAT = "heartbeat_registered"
    private const val KEY_ACTIVITY = "activity_registered"
    private const val KEY_LAST_SUCCESS = "last_registration_success"
    private const val KEY_LAST_LOCATION = "last_location_delivery"
    private const val KEY_LAST_ACTIVITY = "last_activity_delivery"
    private const val KEY_FAILURE = "failure_code"
    private const val KEY_STAY_CONFIRMATION_PENDING = "stay_confirmation_pending"
    private const val KEY_MOTION = "last_motion"
    private const val KEY_POWER_PROFILE = "power_profile"
    private const val KEY_PRIMARY_SIGNATURE = "primary_location_signature"
    private const val KEY_HEARTBEAT_SIGNATURE = "heartbeat_location_signature"
    private const val KEY_ACTIVITY_HEARTBEAT_INTERVAL = "activity_heartbeat_interval"
    private const val KEY_LAST_MOTION_SUSPECTED = "last_motion_suspected"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun resetForBoot(context: Context) {
        prefs(context).edit()
            .remove(KEY_LAST_SUCCESS)
            .remove(KEY_LAST_LOCATION)
            .remove(KEY_LAST_ACTIVITY)
            .remove(KEY_STAY_CONFIRMATION_PENDING)
            .remove(KEY_MOTION)
            .remove(KEY_POWER_PROFILE)
            .remove(KEY_PRIMARY_SIGNATURE)
            .remove(KEY_HEARTBEAT_SIGNATURE)
            .remove(KEY_ACTIVITY_HEARTBEAT_INTERVAL)
            .remove(KEY_LAST_MOTION_SUSPECTED)
            .apply()
    }

    fun markRegistering(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_REGISTERING, true)
            .putBoolean(KEY_LOCATION, false)
            .putBoolean(KEY_HEARTBEAT, false)
            .putBoolean(KEY_ACTIVITY, false)
            .remove(KEY_FAILURE)
            .remove(KEY_PRIMARY_SIGNATURE)
            .remove(KEY_HEARTBEAT_SIGNATURE)
            .remove(KEY_ACTIVITY_HEARTBEAT_INTERVAL)
            .apply()
    }

    fun markPaused(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_REGISTERING, false)
            .putBoolean(KEY_LOCATION, false)
            .putBoolean(KEY_HEARTBEAT, false)
            .putBoolean(KEY_ACTIVITY, false)
            .remove(KEY_FAILURE)
            .remove(KEY_POWER_PROFILE)
            .remove(KEY_PRIMARY_SIGNATURE)
            .remove(KEY_HEARTBEAT_SIGNATURE)
            .remove(KEY_ACTIVITY_HEARTBEAT_INTERVAL)
            .remove(KEY_LAST_MOTION_SUSPECTED)
            .apply()
    }

    fun setActivityRegistration(context: Context, registered: Boolean, failureCode: String? = null) {
        updateRegistration(context, KEY_ACTIVITY, registered, failureCode)
    }

    fun setPrimaryLocationRegistration(context: Context, registered: Boolean, failureCode: String? = null) {
        updateRegistration(context, KEY_LOCATION, registered, failureCode)
    }

    fun setHeartbeatRegistration(context: Context, registered: Boolean, failureCode: String? = null) {
        updateRegistration(context, KEY_HEARTBEAT, registered, failureCode)
    }

    fun setLocationRegistration(
        context: Context,
        primary: Boolean,
        heartbeat: Boolean,
        failureCode: String? = null,
    ) {
        val edit = prefs(context).edit()
            .putBoolean(KEY_REGISTERING, false)
            .putBoolean(KEY_LOCATION, primary)
            .putBoolean(KEY_HEARTBEAT, heartbeat)
        if (failureCode == null) edit.remove(KEY_FAILURE) else edit.putString(KEY_FAILURE, failureCode)
        edit.apply()
    }

    private fun updateRegistration(context: Context, key: String, registered: Boolean, failureCode: String?) {
        val edit = prefs(context).edit()
            .putBoolean(KEY_REGISTERING, false)
            .putBoolean(key, registered)
        if (registered) {
            edit.putLong(KEY_LAST_SUCCESS, System.currentTimeMillis())
            if (allRegistered(context, key)) edit.remove(KEY_FAILURE)
        } else if (failureCode != null) {
            edit.putString(KEY_FAILURE, failureCode)
        }
        edit.apply()
    }

    private fun allRegistered(context: Context, pendingTrueKey: String): Boolean {
        val values = prefs(context)
        return listOf(KEY_LOCATION, KEY_HEARTBEAT, KEY_ACTIVITY).all { key ->
            key == pendingTrueKey || values.getBoolean(key, false)
        }
    }

    fun recordLocationDelivery(context: Context) {
        prefs(context).edit().putLong(KEY_LAST_LOCATION, System.currentTimeMillis()).apply()
    }

    @Synchronized
    fun claimStayConfirmation(context: Context): Boolean {
        val values = prefs(context)
        if (values.getBoolean(KEY_STAY_CONFIRMATION_PENDING, false)) return false
        values.edit().putBoolean(KEY_STAY_CONFIRMATION_PENDING, true).apply()
        return true
    }

    fun releaseStayConfirmation(context: Context) {
        prefs(context).edit().putBoolean(KEY_STAY_CONFIRMATION_PENDING, false).apply()
    }

    fun recordActivityDelivery(context: Context) {
        prefs(context).edit().putLong(KEY_LAST_ACTIVITY, System.currentTimeMillis()).apply()
    }

    fun lastMotion(context: Context): MotionType = runCatching {
        MotionType.valueOf(prefs(context).getString(KEY_MOTION, MotionType.UNKNOWN.name).orEmpty())
    }.getOrDefault(MotionType.UNKNOWN)

    fun setLastMotion(context: Context, motionType: MotionType) {
        prefs(context).edit().putString(KEY_MOTION, motionType.name).apply()
    }

    fun powerProfile(context: Context): CapturePowerProfile = runCatching {
        CapturePowerProfile.valueOf(prefs(context).getString(KEY_POWER_PROFILE, CapturePowerProfile.NORMAL.name).orEmpty())
    }.getOrDefault(CapturePowerProfile.NORMAL)

    fun setPowerProfile(context: Context, profile: CapturePowerProfile) {
        prefs(context).edit().putString(KEY_POWER_PROFILE, profile.name).apply()
    }

    fun primaryLocationSignature(context: Context): String? =
        prefs(context).getString(KEY_PRIMARY_SIGNATURE, null)

    fun setPrimaryLocationSignature(context: Context, signature: String?) {
        val edit = prefs(context).edit()
        if (signature == null) edit.remove(KEY_PRIMARY_SIGNATURE) else edit.putString(KEY_PRIMARY_SIGNATURE, signature)
        edit.apply()
    }

    fun heartbeatLocationSignature(context: Context): String? =
        prefs(context).getString(KEY_HEARTBEAT_SIGNATURE, null)

    fun setHeartbeatLocationSignature(context: Context, signature: String?) {
        val edit = prefs(context).edit()
        if (signature == null) edit.remove(KEY_HEARTBEAT_SIGNATURE) else edit.putString(KEY_HEARTBEAT_SIGNATURE, signature)
        edit.apply()
    }

    fun activityHeartbeatInterval(context: Context): Long =
        prefs(context).getLong(KEY_ACTIVITY_HEARTBEAT_INTERVAL, 0L)

    fun setActivityHeartbeatInterval(context: Context, intervalMillis: Long) {
        val edit = prefs(context).edit()
        if (intervalMillis <= 0L) edit.remove(KEY_ACTIVITY_HEARTBEAT_INTERVAL) else edit.putLong(KEY_ACTIVITY_HEARTBEAT_INTERVAL, intervalMillis)
        edit.apply()
    }

    fun lastMotionSuspectedAt(context: Context): Long =
        prefs(context).getLong(KEY_LAST_MOTION_SUSPECTED, 0L)

    fun setLastMotionSuspectedAt(context: Context, utcMillis: Long) {
        prefs(context).edit().putLong(KEY_LAST_MOTION_SUSPECTED, utcMillis).apply()
    }

    fun state(context: Context, settings: LifeTrackingSettings): LifeTrackingRuntimeState {
        val values = prefs(context)
        val location = values.getBoolean(KEY_LOCATION, false)
        val heartbeat = values.getBoolean(KEY_HEARTBEAT, false)
        val activity = values.getBoolean(KEY_ACTIVITY, false)
        val lastDelivery = maxOf(
            values.getLong(KEY_LAST_LOCATION, 0L),
            values.getLong(KEY_LAST_ACTIVITY, 0L),
        ).takeIf { it > 0L }
        val state = when {
            settings.appMode != AppTrackingMode.LIFE_JOURNEY || !settings.passiveEnabled -> LifeTrackingRuntimeStatus.PAUSED
            !hasForegroundLocation(context) || !hasBackgroundLocation(context) || !hasActivityRecognition(context) ->
                LifeTrackingRuntimeStatus.LIMITED
            values.getBoolean(KEY_REGISTERING, false) -> LifeTrackingRuntimeStatus.REGISTERING
            location && heartbeat && isLocationStale(context, values) -> LifeTrackingRuntimeStatus.STALE
            location && heartbeat && activity -> LifeTrackingRuntimeStatus.READY
            location && heartbeat -> LifeTrackingRuntimeStatus.LIMITED
            location || heartbeat || activity -> LifeTrackingRuntimeStatus.LIMITED
            else -> LifeTrackingRuntimeStatus.STALE
        }
        return LifeTrackingRuntimeState(
            status = state,
            locationRegistered = location,
            heartbeatRegistered = heartbeat,
            activityRegistered = activity,
            lastDeliveryUtcMillis = lastDelivery,
            failureCode = values.getString(KEY_FAILURE, null),
        )
    }

    private fun isStale(values: android.content.SharedPreferences, lastDelivery: Long?): Boolean {
        val reference = lastDelivery ?: values.getLong(KEY_LAST_SUCCESS, 0L)
        return reference <= 0L || System.currentTimeMillis() - reference > STALE_AFTER_MILLIS
    }

    private fun isLocationStale(context: Context, values: android.content.SharedPreferences): Boolean {
        val last = values.getLong(KEY_LAST_LOCATION, 0L)
        val motion = lastMotion(context)
        val profile = powerProfile(context)
        val threshold = CapturePowerPolicy.locationStaleThresholdMillis(motion, profile)
        return last <= 0L || System.currentTimeMillis() - last > threshold
    }
}

object LifeTrackingCoordinator {
    private const val PASSIVE_LOCATION_REQUEST_CODE = 7311
    private const val ACTIVITY_REQUEST_CODE = 7312
    private const val ACTIVITY_SAMPLE_REQUEST_CODE = 7314
    private const val HEARTBEAT_LOCATION_REQUEST_CODE = 7313
    private const val SYSTEM_LOCATION_REQUEST_CODE = 7315
    private const val ACTIVITY_HEARTBEAT_REQUEST_CODE = 7316
    const val ACTION_STATE_CHANGED = "com.bugchecking.app.action.LIFE_TRACKING_STATE_CHANGED"
    const val ACTION_PRIMARY_LOCATION = "com.bugchecking.app.action.LIFE_PRIMARY_LOCATION"
    const val ACTION_HEARTBEAT_LOCATION = "com.bugchecking.app.action.LIFE_HEARTBEAT_LOCATION"
    const val ACTION_SYSTEM_LOCATION = "com.bugchecking.app.action.LIFE_SYSTEM_LOCATION"
    const val ACTION_ACTIVITY_HEARTBEAT = "com.bugchecking.app.action.LIFE_ACTIVITY_HEARTBEAT"
    private val policy = DefaultTrackingPolicyEngine()
    private var osPowerObserverRegistered = false
    private val osPowerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val app = context.applicationContext
            val pending = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    runCatching { onOsPowerStateChanged(app) }
                } finally {
                    pending.finish()
                }
            }
        }
    }

    @Synchronized
    fun registerOsPowerObserver(context: Context) {
        if (osPowerObserverRegistered) return
        val app = context.applicationContext
        val filter = IntentFilter().apply {
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                addAction(PowerManager.ACTION_DEVICE_LIGHT_IDLE_MODE_CHANGED)
            }
        }
        ContextCompat.registerReceiver(app, osPowerReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        osPowerObserverRegistered = true
    }

    internal fun currentOsPowerSignals(context: Context): OsPowerSignals {
        val pm = context.getSystemService(PowerManager::class.java) ?: return OsPowerSignals()
        val deviceIdle = pm.isDeviceIdleMode
        val lightDeviceIdle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.isDeviceLightIdleMode
        } else {
            false
        }
        val powerSave = pm.isPowerSaveMode
        return OsPowerSignals(
            deviceIdle = deviceIdle,
            lightDeviceIdle = lightDeviceIdle,
            powerSave = powerSave,
        )
    }

    internal fun currentPowerProfile(context: Context): CapturePowerProfile =
        LifeTrackingRuntimeStore.powerProfile(context)

    fun onOsPowerStateChanged(context: Context) {
        syncPowerProfile(context)
    }

    @Synchronized
    fun syncPowerProfile(
        context: Context,
        forceLocation: Boolean = false,
        forceActivityHeartbeat: Boolean = false,
    ) {
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        val settings = repository.settings()
        if (settings.appMode != AppTrackingMode.LIFE_JOURNEY || !settings.passiveEnabled ||
            settings.passivePausedUntilUtcMillis?.let { it > System.currentTimeMillis() } == true
        ) return
        val motion = LifeTrackingRuntimeStore.lastMotion(context)
        val gmsTransitionHealthy = hasGoogleLocationServices(context) &&
            hasActivityRecognition(context) &&
            repository.isCaptureChannelHealthy("GMS_TRANSITION")
        val gmsFusedHealthy = hasGoogleLocationServices(context) &&
            repository.isCaptureChannelHealthy("GMS_FUSED")
        val profile = CapturePowerPolicy.resolveProfile(
            signals = currentOsPowerSignals(context),
            motion = motion,
            gmsTransitionHealthy = gmsTransitionHealthy,
        )
        LifeTrackingRuntimeStore.setPowerProfile(context, profile)
        registerPrimaryLocation(context, motion, profile, gmsFusedHealthy = gmsFusedHealthy, force = forceLocation)
        registerHeartbeatLocation(context, profile, gmsFusedHealthy = gmsFusedHealthy, force = forceLocation)
        val hadActivityHeartbeat = LifeTrackingRuntimeStore.activityHeartbeatInterval(context) > 0L
        if (gmsTransitionHealthy || forceActivityHeartbeat || hadActivityHeartbeat) {
            registerActivityHeartbeat(context, profile, force = forceActivityHeartbeat)
        }
    }

    fun enablePassive(context: Context): Boolean {
        if (!hasForegroundLocation(context) || !hasActivityRecognition(context)) return false
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        if (repository.settings().appMode != AppTrackingMode.LIFE_JOURNEY) return false
        repository.apply {
            setOnboardingSeen()
            setPassiveEnabled(true)
        }
        restoreSubscriptions(context)
        CaptureRecovery.schedule(context, "tracking_enabled")
        return true
    }

    fun disablePassive(context: Context) {
        CaptureRestoreGate.failed()
        LifeJourneyRepository(PassportDb.shared(context)).setPassiveEnabled(false)
        unregisterActivity(context)
        unregisterPassiveLocation(context)
        LifeMotionSensorMonitor.stop(context)
        LifeTrackingRuntimeStore.markPaused(context)
        WorkManager.getInstance(context).cancelUniqueWork(LifeJourneyProcessingWorker.UNIQUE_RECOVERY_WORK)
        notifyStateChanged(context)
    }

    @Synchronized
    fun restoreSubscriptions(context: Context) {
        val settings = LifeJourneyRepository(PassportDb.shared(context)).settings()
        if (settings.appMode != AppTrackingMode.LIFE_JOURNEY || !settings.passiveEnabled ||
            settings.passivePausedUntilUtcMillis?.let { it > System.currentTimeMillis() } == true
        ) {
            CaptureRestoreGate.failed()
            LifeTrackingRuntimeStore.markPaused(context)
            notifyStateChanged(context)
            return
        }
        val capabilityKey = (if (hasForegroundLocation(context)) 1 else 0) or
            (if (hasPreciseLocation(context)) 2 else 0) or (if (hasBackgroundLocation(context)) 4 else 0) or
            (if (hasActivityRecognition(context)) 8 else 0) or (if (hasGoogleLocationServices(context)) 16 else 0)
        if (!CaptureRestoreGate.begin(settings, LifeTrackingRuntimeStore.state(context, settings).status == LifeTrackingRuntimeStatus.STALE, capabilityKey)) return
        try {
        registerOsPowerObserver(context)
        LifeTrackingRuntimeStore.markRegistering(context)
        notifyStateChanged(context)
        val motion = LifeTrackingRuntimeStore.lastMotion(context)
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        val gmsTransitionHealthy = hasGoogleLocationServices(context) &&
            hasActivityRecognition(context) &&
            repository.isCaptureChannelHealthy("GMS_TRANSITION")
        val profile = CapturePowerPolicy.resolveProfile(
            signals = currentOsPowerSignals(context),
            motion = motion,
            gmsTransitionHealthy = gmsTransitionHealthy,
        )
        LifeTrackingRuntimeStore.setPowerProfile(context, profile)
        registerActivity(context)
        registerPassiveLocation(context, motion, profile, force = true)
        LifeMotionSensorMonitor.start(context)
        LifeJourneyProcessingWorker.ensurePeriodicRecovery(context)
        LifeJourneyProcessingWorker.reconcileStayConfirmation(context)
        LifeJourneyProcessingWorker.enqueue(context)
        CaptureRestoreGate.complete()
        } catch (failure: Exception) { CaptureRestoreGate.failed(); throw failure }
    }

    internal fun runtimeState(context: Context, settings: LifeTrackingSettings): LifeTrackingRuntimeState {
        val state = LifeTrackingRuntimeStore.state(context, settings)
        return if (state.status != LifeTrackingRuntimeStatus.PAUSED && CaptureRecovery.failureCode(context) != null) state.copy(status = LifeTrackingRuntimeStatus.LIMITED, failureCode = "capture_recovery_pending") else state
    }
    fun runtimeState(context: Context): LifeTrackingRuntimeState = runtimeState(context, LifeJourneyRepository(PassportDb.shared(context)).settings())

    fun recordActivityDelivery(context: Context) {
        LifeTrackingRuntimeStore.recordActivityDelivery(context)
        notifyStateChanged(context)
    }

    fun recordLocationDelivery(context: Context) {
        LifeTrackingRuntimeStore.recordLocationDelivery(context)
        notifyStateChanged(context)
    }

    fun updateMotion(context: Context, motionType: MotionType) {
        val effectiveMotion = if (motionType == MotionType.STILL && !isStillSamplingConfirmed(context)) {
            LifeJourneyRepository(PassportDb.shared(context)).insertTrackingEvent(TrackingEvent(
                type = TrackingEventType.STILL_CONFIRMATION_STARTED,
                utcMillis = System.currentTimeMillis(),
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),
                reason = "single_still_keeps_unknown_policy",
            ))
            MotionType.UNKNOWN
        } else motionType
        val previous = LifeTrackingRuntimeStore.lastMotion(context)
        LifeTrackingRuntimeStore.setLastMotion(context, effectiveMotion)
        if (LifeJourneyRepository(PassportDb.shared(context)).settings().passiveEnabled) {
            syncPowerProfile(context, forceLocation = false, forceActivityHeartbeat = false)
        }
        if (previous != effectiveMotion) {
            notifyStateChanged(context)
        }
    }

    @Synchronized
    fun onMotionSuspected(context: Context, reason: String) {
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        val now = System.currentTimeMillis()
        val settings = repository.settings()
        if (settings.appMode != AppTrackingMode.LIFE_JOURNEY || !settings.passiveEnabled ||
            settings.passivePausedUntilUtcMillis?.let { it > now } == true
        ) return
        val lastMotion = LifeTrackingRuntimeStore.lastMotion(context)
        val lastSuspectedAt = LifeTrackingRuntimeStore.lastMotionSuspectedAt(context)
        if (CapturePowerPolicy.shouldThrottleMotionSuspected(lastMotion, lastSuspectedAt, now)) {
            return
        }
        LifeTrackingRuntimeStore.setLastMotionSuspectedAt(context, now)
        repository.insertTrackingEvent(TrackingEvent(
            type = TrackingEventType.MOTION_SUSPECTED,
            utcMillis = now,
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),
            reason = reason,
        ))
        LifeTrackingRuntimeStore.setLastMotion(context, MotionType.UNKNOWN)
        syncPowerProfile(context)
        requestBoundedActivitySample(context)
        scheduleHealthAudit(context)
        LifeJourneyProcessingWorker.enqueue(context)
    }

    private fun isStillSamplingConfirmed(context: Context): Boolean {
        val now = System.currentTimeMillis()
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        val samples = repository.freshSamplesBetween(now - 10 * 60_000L, now)
        val spatial = samples.zipWithNext().any { (first, second) ->
            second.utcMillis - first.utcMillis >= 5 * 60_000L && distanceMeters(first, second) <=
                50.0 + minOf(50.0, first.horizontalAccuracyMeters + second.horizontalAccuracyMeters.toDouble())
        }
        val still = repository.observationsBetween(now - 10 * 60_000L, now)
            .filter { it.type == MotionType.STILL && it.confidence >= 60 }
        val activity = still.size >= 2 && (
            still.last().utcMillis - still.first().utcMillis >= 2 * 60_000L ||
                still.map(ActivityObservation::source).distinct().size >= 2
            )
        if (spatial || activity) repository.insertTrackingEvent(TrackingEvent(
            type = TrackingEventType.STILL_CONFIRMATION_CONFIRMED,
            utcMillis = now,
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),
        ))
        return spatial || activity
    }

    @SuppressLint("MissingPermission")
    private fun registerActivity(context: Context) {
        if (!hasGoogleLocationServices(context) || !hasActivityRecognition(context)) {
            LifeTrackingRuntimeStore.setActivityRegistration(context, false, "activity_unavailable")
            notifyStateChanged(context)
            return
        }
        val types = listOf(
            DetectedActivity.STILL,
            DetectedActivity.WALKING,
            DetectedActivity.RUNNING,
            DetectedActivity.ON_BICYCLE,
            DetectedActivity.IN_VEHICLE,
            DetectedActivity.ON_FOOT,
        )
        val transitions = types.flatMap { type ->
            listOf(ActivityTransition.ACTIVITY_TRANSITION_ENTER, ActivityTransition.ACTIVITY_TRANSITION_EXIT).map { transition ->
                ActivityTransition.Builder().setActivityType(type).setActivityTransition(transition).build()
            }
        }
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        val generation = repository.beginCaptureSubscription(
            "GMS_TRANSITION",
            System.currentTimeMillis() + 6 * 60_000L,
            currentBootSessionId(),
        )
        ActivityRecognition.getClient(context).requestActivityTransitionUpdates(
            ActivityTransitionRequest(transitions),
            activityPendingIntent(context),
        ).addOnSuccessListener {
            CaptureRecovery.control(context) {

            repository.acceptCaptureSubscription("GMS_TRANSITION", generation)
            LifeTrackingRuntimeStore.setActivityRegistration(context, true)
            syncPowerProfile(context, forceActivityHeartbeat = true)
            if (LifeTrackingRuntimeStore.lastMotion(context) == MotionType.UNKNOWN) requestBoundedActivitySample(context)
            notifyStateChanged(context)

            }
        }.addOnFailureListener { error ->
            CaptureRecovery.control(context) {
                CaptureRestoreGate.failed()

            repository.failCaptureSubscription("GMS_TRANSITION", generation, error.javaClass.simpleName)
            LifeTrackingRuntimeStore.setActivityRegistration(context, false, error.javaClass.simpleName)
            syncPowerProfile(context)
            notifyStateChanged(context)

            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerActivityHeartbeat(
        context: Context,
        profile: CapturePowerProfile = LifeTrackingRuntimeStore.powerProfile(context),
        force: Boolean = false,
    ) {
        if (!hasGoogleLocationServices(context) || !hasActivityRecognition(context)) return
        val intervalMillis = CapturePowerPolicy.activityHeartbeatIntervalMillis(profile)
        val previousInterval = LifeTrackingRuntimeStore.activityHeartbeatInterval(context)
        if (!CapturePowerPolicy.shouldReregisterActivityHeartbeat(previousInterval, intervalMillis, force)) return
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        val generation = repository.beginCaptureSubscription(
            "GMS_ACTIVITY_HEARTBEAT",
            System.currentTimeMillis() + maxOf(6 * 60_000L, intervalMillis * 2),
            currentBootSessionId(),
        )
        ActivityRecognition.getClient(context).requestActivityUpdates(
            intervalMillis,
            activityHeartbeatPendingIntent(context),
        ).addOnSuccessListener {
            CaptureRecovery.control(context) {

            LifeTrackingRuntimeStore.setActivityHeartbeatInterval(context, intervalMillis)
            repository.acceptCaptureSubscription("GMS_ACTIVITY_HEARTBEAT", generation)

            }
        }.addOnFailureListener { error ->
            CaptureRecovery.control(context) {
                CaptureRestoreGate.failed()

            LifeTrackingRuntimeStore.setActivityHeartbeatInterval(context, 0L)
            repository.failCaptureSubscription("GMS_ACTIVITY_HEARTBEAT", generation, error.javaClass.simpleName)

            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestBoundedActivitySample(context: Context) {
        if (!hasGoogleLocationServices(context) || !hasActivityRecognition(context)) return
        ActivityRecognition.getClient(context).requestActivityUpdates(
            30_000L,
            activitySamplePendingIntent(context),
        ).addOnSuccessListener {
            CaptureRecovery.control(context) {

            WorkManager.getInstance(context).enqueueUniqueWork(
                ActivitySampleCleanupWorker.UNIQUE_WORK,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<ActivitySampleCleanupWorker>()
                    .setInitialDelay(2, TimeUnit.MINUTES)
                    .build(),
            )

            }
        }
    }

    @SuppressLint("MissingPermission")
    internal fun stopBoundedActivitySample(context: Context, cancelCleanup: Boolean = true) {
        if (!hasGoogleLocationServices(context)) return
        runCatching {
            ActivityRecognition.getClient(context).removeActivityUpdates(activitySamplePendingIntent(context))
        }
        if (cancelCleanup) WorkManager.getInstance(context).cancelUniqueWork(ActivitySampleCleanupWorker.UNIQUE_WORK)
    }

    @SuppressLint("MissingPermission")
    private fun registerPassiveLocation(
        context: Context,
        motionType: MotionType,
        profile: CapturePowerProfile = LifeTrackingRuntimeStore.powerProfile(context),
        force: Boolean = false,
    ) {
        if (!hasForegroundLocation(context)) {
            LifeTrackingRuntimeStore.setLocationRegistration(context, primary = false, heartbeat = false, "location_permission")
            notifyStateChanged(context)
            return
        }
        val gmsFusedHealthy = hasGoogleLocationServices(context) &&
            LifeJourneyRepository(PassportDb.shared(context)).isCaptureChannelHealthy("GMS_FUSED")
        registerPrimaryLocation(context, motionType, profile, gmsFusedHealthy = gmsFusedHealthy, force = force)
        registerHeartbeatLocation(context, profile, gmsFusedHealthy = gmsFusedHealthy, force = force)
    }

    @SuppressLint("MissingPermission")
    private fun registerPrimaryLocation(
        context: Context,
        motionType: MotionType,
        profile: CapturePowerProfile = LifeTrackingRuntimeStore.powerProfile(context),
        gmsFusedHealthy: Boolean? = null,
        force: Boolean = false,
    ) {
        if (!hasForegroundLocation(context)) return
        val capability = LocationCapability(true, hasPreciseLocation(context), hasBackgroundLocation(context), "passive")
        val baseSampling = policy.policy(RecordingMode.PASSIVE, motionType, capability)
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        val gmsAvailable = hasGoogleLocationServices(context)
        val effectiveGmsFusedHealthy = gmsAvailable && (gmsFusedHealthy ?: repository.isCaptureChannelHealthy("GMS_FUSED"))
        val plan = CapturePowerPolicy.primaryLocationPlan(baseSampling, motionType, profile, effectiveGmsFusedHealthy)
        val signature = CapturePowerPolicy.locationSubscriptionSignature(motionType, profile, plan)
        if (!CapturePowerPolicy.shouldReregisterPrimaryLocation(
                previousSignature = LifeTrackingRuntimeStore.primaryLocationSignature(context),
                nextSignature = signature,
                force = force,
            )
        ) {
            return
        }
        LifeTrackingRuntimeStore.setPrimaryLocationSignature(context, signature.encode())
        val systemRegistered = registerSystemPrimaryLocation(context, plan)
        if (gmsAvailable) {
            val deadlineMillis = when {
                plan.lowPower -> CapturePowerPolicy.LOW_POWER_STILL_STALE_THRESHOLD_MILLIS
                motionType == MotionType.STILL -> 30 * 60_000L
                else -> 5 * 60_000L
            }
            val generation = repository.beginCaptureSubscription(
                "GMS_FUSED",
                System.currentTimeMillis() + deadlineMillis,
                currentBootSessionId(),
            )
            val priority = when {
                plan.lowPower -> Priority.PRIORITY_LOW_POWER
                plan.sampling.highAccuracy -> Priority.PRIORITY_HIGH_ACCURACY
                else -> Priority.PRIORITY_BALANCED_POWER_ACCURACY
            }
            val request = LocationRequest.Builder(priority, plan.sampling.intervalMillis)
                .setMinUpdateIntervalMillis(plan.sampling.minIntervalMillis)
                .setMinUpdateDistanceMeters(plan.sampling.minDistanceMeters)
                .setMaxUpdateDelayMillis(plan.maxUpdateDelayMillis)
                .build()
            LocationServices.getFusedLocationProviderClient(context)
                .requestLocationUpdates(request, passiveLocationPendingIntent(context))
                .addOnSuccessListener {
            CaptureRecovery.control(context) {

                    repository.acceptCaptureSubscription("GMS_FUSED", generation)
                    LifeTrackingRuntimeStore.setPrimaryLocationRegistration(context, true)
                    notifyStateChanged(context)

            }
        }
                .addOnFailureListener { error ->
            CaptureRecovery.control(context) {
                CaptureRestoreGate.failed()

                    LifeTrackingRuntimeStore.setPrimaryLocationSignature(context, null)
                    repository.failCaptureSubscription("GMS_FUSED", generation, error.javaClass.simpleName)
                    val fallbackRegistered = if (!plan.includeRedundantSystemProviders) {
                        registerSystemPrimaryLocation(context, plan.copy(includeRedundantSystemProviders = true))
                    } else {
                        systemRegistered
                    }
                    LifeTrackingRuntimeStore.setPrimaryLocationRegistration(
                        context,
                        fallbackRegistered,
                        if (fallbackRegistered) null else error.javaClass.simpleName,
                    )

            }
        }
            return
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerSystemPrimaryLocation(context: Context, plan: PrimaryLocationPlan): Boolean {
        val manager = context.getSystemService(LocationManager::class.java)
        val sampling = plan.sampling
        if (!plan.includeRedundantSystemProviders) {
            runCatching { manager.removeUpdates(systemLocationPendingIntent(context)) }
        }
        val providers = buildList {
            add(LocationManager.PASSIVE_PROVIDER)
            if (plan.includeRedundantSystemProviders) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
                if (sampling.highAccuracy) add(LocationManager.GPS_PROVIDER)
            }
        }.distinct()
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        val registered = providers.map { provider ->
            val channel = systemChannel(provider).name
            val deadlineMillis = when {
                plan.lowPower -> CapturePowerPolicy.LOW_POWER_STILL_STALE_THRESHOLD_MILLIS
                sampling.highAccuracy -> 5 * 60_000L
                else -> 30 * 60_000L
            }
            val generation = repository.beginCaptureSubscription(
                channel,
                System.currentTimeMillis() + deadlineMillis,
                currentBootSessionId(),
            )
            val success = runCatching {
                if (provider != LocationManager.PASSIVE_PROVIDER && !manager.isProviderEnabled(provider)) return@runCatching false
                manager.requestLocationUpdates(
                    provider,
                    sampling.intervalMillis,
                    sampling.minDistanceMeters,
                    systemLocationPendingIntent(context),
                )
                repository.acceptCaptureSubscription(channel, generation)
                true
            }.getOrElse {
                repository.failCaptureSubscription(channel, generation, it.javaClass.simpleName)
                false
            }
            if (!success && provider != LocationManager.PASSIVE_PROVIDER && !manager.isProviderEnabled(provider)) {
                repository.failCaptureSubscription(channel, generation, "provider_disabled")
            }
            success
        }.any { it }
        LifeTrackingRuntimeStore.setPrimaryLocationRegistration(
            context,
            registered,
            if (registered) null else "system_location_unavailable",
        )
        notifyStateChanged(context)
        return registered
    }

    @SuppressLint("MissingPermission")
    private fun registerHeartbeatLocation(
        context: Context,
        profile: CapturePowerProfile = LifeTrackingRuntimeStore.powerProfile(context),
        gmsFusedHealthy: Boolean? = null,
        force: Boolean = false,
    ) {
        if (!hasForegroundLocation(context)) return
        val capability = LocationCapability(true, hasPreciseLocation(context), hasBackgroundLocation(context), "heartbeat")
        val baseStillSampling = policy.policy(RecordingMode.PASSIVE, MotionType.STILL, capability)
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        val gmsAvailable = hasGoogleLocationServices(context)
        val effectiveGmsFusedHealthy = gmsAvailable && (gmsFusedHealthy ?: repository.isCaptureChannelHealthy("GMS_FUSED"))
        val plan = CapturePowerPolicy.heartbeatLocationPlan(baseStillSampling, profile, effectiveGmsFusedHealthy)
        val signature = CapturePowerPolicy.heartbeatSubscriptionSignature(profile, plan)
        if (!CapturePowerPolicy.shouldReregisterHeartbeatLocation(
                previousSignature = LifeTrackingRuntimeStore.heartbeatLocationSignature(context),
                nextSignature = signature,
                force = force,
            )
        ) {
            return
        }
        LifeTrackingRuntimeStore.setHeartbeatLocationSignature(context, signature.encode())
        val systemRegistered = registerSystemHeartbeatLocation(context, plan)
        if (gmsAvailable) {
            val priority = if (plan.lowPower) Priority.PRIORITY_LOW_POWER
            else Priority.PRIORITY_BALANCED_POWER_ACCURACY
            val request = LocationRequest.Builder(priority, plan.intervalMillis)
                .setMinUpdateIntervalMillis(plan.minIntervalMillis)
                .setMinUpdateDistanceMeters(0f)
                .setMaxUpdateDelayMillis(plan.maxUpdateDelayMillis)
                .build()
            LocationServices.getFusedLocationProviderClient(context)
                .requestLocationUpdates(request, heartbeatLocationPendingIntent(context))
                .addOnSuccessListener {
            CaptureRecovery.control(context) {

                    LifeTrackingRuntimeStore.setHeartbeatRegistration(context, true)
                    notifyStateChanged(context)

            }
        }
                .addOnFailureListener { error ->
            CaptureRecovery.control(context) {
                CaptureRestoreGate.failed()

                    LifeTrackingRuntimeStore.setHeartbeatLocationSignature(context, null)
                    val fallbackRegistered = if (!plan.includeRedundantSystemProviders) {
                        registerSystemHeartbeatLocation(context, plan.copy(includeRedundantSystemProviders = true))
                    } else {
                        systemRegistered
                    }
                    LifeTrackingRuntimeStore.setHeartbeatRegistration(
                        context,
                        fallbackRegistered,
                        if (fallbackRegistered) null else error.javaClass.simpleName,
                    )

            }
        }
            return
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerSystemHeartbeatLocation(context: Context, plan: HeartbeatLocationPlan): Boolean {
        val manager = context.getSystemService(LocationManager::class.java)
        if (!plan.includeRedundantSystemProviders) {
            runCatching { manager.removeUpdates(systemLocationPendingIntent(context)) }
        }
        val providers = buildList {
            add(LocationManager.PASSIVE_PROVIDER)
            if (plan.includeRedundantSystemProviders) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
            }
        }.distinct()
        val registered = providers.map { provider ->
            runCatching {
                if (provider != LocationManager.PASSIVE_PROVIDER && !manager.isProviderEnabled(provider)) return@runCatching false
                manager.requestLocationUpdates(
                    provider,
                    plan.intervalMillis,
                    0f,
                    systemLocationPendingIntent(context),
                )
                true
            }.getOrDefault(false)
        }.any { it }
        LifeTrackingRuntimeStore.setHeartbeatRegistration(
            context,
            registered,
            if (registered) null else "system_heartbeat_unavailable",
        )
        notifyStateChanged(context)
        return registered
    }

    @SuppressLint("MissingPermission")
    private fun unregisterActivity(context: Context) {
        if (!hasGoogleLocationServices(context) || !hasActivityRecognition(context)) return
        runCatching {
            ActivityRecognition.getClient(context)
                .removeActivityTransitionUpdates(activityPendingIntent(context))
        }
        runCatching {
            ActivityRecognition.getClient(context).removeActivityUpdates(activitySamplePendingIntent(context))
        }
        runCatching {
            ActivityRecognition.getClient(context).removeActivityUpdates(activityHeartbeatPendingIntent(context))
        }
    }

    private fun unregisterPassiveLocation(context: Context) {
        val pendingIntents = listOf(
            passiveLocationPendingIntent(context), heartbeatLocationPendingIntent(context), systemLocationPendingIntent(context),
        )
        pendingIntents.forEach { pendingIntent ->
            if (hasGoogleLocationServices(context)) {
                LocationServices.getFusedLocationProviderClient(context).removeLocationUpdates(pendingIntent)
            }
            runCatching { context.getSystemService(LocationManager::class.java).removeUpdates(pendingIntent) }
        }
    }

    private fun activityPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        ACTIVITY_REQUEST_CODE,
        Intent(context, ActivityTransitionReceiver::class.java),
        mutablePendingIntentFlags(),
    )

    private fun activitySamplePendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        ACTIVITY_SAMPLE_REQUEST_CODE,
        Intent(context, ActivitySampleReceiver::class.java),
        mutablePendingIntentFlags(),
    )

    private fun activityHeartbeatPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        ACTIVITY_HEARTBEAT_REQUEST_CODE,
        Intent(context, ActivitySampleReceiver::class.java).setAction(ACTION_ACTIVITY_HEARTBEAT),
        mutablePendingIntentFlags(),
    )

    private fun passiveLocationPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        PASSIVE_LOCATION_REQUEST_CODE,
        Intent(context, PassiveLocationReceiver::class.java).setAction(ACTION_PRIMARY_LOCATION),
        mutablePendingIntentFlags(),
    )

    private fun heartbeatLocationPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        HEARTBEAT_LOCATION_REQUEST_CODE,
        Intent(context, PassiveLocationReceiver::class.java).setAction(ACTION_HEARTBEAT_LOCATION),
        mutablePendingIntentFlags(),
    )

    private fun systemLocationPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        SYSTEM_LOCATION_REQUEST_CODE,
        Intent(context, PassiveLocationReceiver::class.java).setAction(ACTION_SYSTEM_LOCATION),
        mutablePendingIntentFlags(),
    )

    private fun scheduleHealthAudit(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            LifeTrackingHealthWorker.UNIQUE_WORK,
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<LifeTrackingHealthWorker>().setInitialDelay(5, TimeUnit.MINUTES).build(),
        )
    }

    private fun mutablePendingIntentFlags(): Int = PendingIntent.FLAG_UPDATE_CURRENT or
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0

    private fun notifyStateChanged(context: Context) {
        context.sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(context.packageName))
    }

    private fun systemChannel(provider: String): LocationIngestChannel = when (provider) {
        LocationManager.GPS_PROVIDER -> LocationIngestChannel.SYSTEM_GPS
        LocationManager.NETWORK_PROVIDER -> LocationIngestChannel.SYSTEM_NETWORK
        LocationManager.PASSIVE_PROVIDER -> LocationIngestChannel.SYSTEM_PASSIVE
        LocationManager.FUSED_PROVIDER -> LocationIngestChannel.SYSTEM_FUSED
        else -> LocationIngestChannel.UNKNOWN
    }

    private fun currentBootSessionId(): String {
        val now = System.currentTimeMillis()
        return "boot-${(now - SystemClock.elapsedRealtime()) / 120_000L}"
    }
}

internal object LifeMotionSensorMonitor : SensorEventListener {
    private var appContext: Context? = null
    private var sensorManager: SensorManager? = null
    private var stepWindowStartedAt = 0L
    private var stepCount = 0
    private var lastStepEvidenceAt = 0L
    private var significantMotion: Sensor? = null
    private val triggerListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            val context = appContext ?: return
            val now = System.currentTimeMillis()
            val repository = LifeJourneyRepository(PassportDb.shared(context))
            val observation = ActivityObservation(
                utcMillis = now,
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),
                type = MotionType.UNKNOWN,
                confidence = 60,
                source = ActivityObservationSource.SYSTEM_SIGNIFICANT_MOTION,
                rawType = "SIGNIFICANT_MOTION",
                receivedAtUtcMillis = now,
                bootSessionId = "boot-${(now - SystemClock.elapsedRealtime()) / 120_000L}",
            )
            val id = repository.insertActivityObservation(observation)
            repository.insertTrackingEvent(TrackingEvent(
                type = TrackingEventType.SENSOR_SIGNIFICANT_MOTION,
                utcMillis = now,
                elapsedRealtimeNanos = observation.elapsedRealtimeNanos,
                activityObservationId = id,
            ))
            LifeTrackingCoordinator.onMotionSuspected(context, "significant_motion")
            significantMotion?.let { sensorManager?.requestTriggerSensor(this, it) }
        }
    }

    @Synchronized
    fun start(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val manager = context.getSystemService(SensorManager::class.java)
        sensorManager = manager
        manager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)?.let {
            manager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        significantMotion = manager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
        significantMotion?.let { manager.requestTriggerSensor(triggerListener, it) }
    }

    @Synchronized
    fun stop(context: Context) {
        sensorManager?.unregisterListener(this)
        significantMotion?.let { sensorManager?.cancelTriggerSensor(triggerListener, it) }
        appContext = null
        sensorManager = null
        significantMotion = null
        stepCount = 0
        stepWindowStartedAt = 0L
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_STEP_DETECTOR) return
        val context = appContext ?: return
        val now = System.currentTimeMillis()
        if (stepWindowStartedAt == 0L || now - stepWindowStartedAt > 2 * 60_000L) {
            stepWindowStartedAt = now
            stepCount = 0
        }
        stepCount += 1
        if (stepCount < 8 || now - lastStepEvidenceAt < 2 * 60_000L) return
        lastStepEvidenceAt = now
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        val observation = ActivityObservation(
            utcMillis = stepWindowStartedAt,
            elapsedRealtimeNanos = event.timestamp,
            type = MotionType.WALKING,
            confidence = 70,
            source = ActivityObservationSource.SYSTEM_STEP,
            rawType = "STEP_WINDOW:$stepCount",
            receivedAtUtcMillis = now,
            bootSessionId = "boot-${(now - SystemClock.elapsedRealtime()) / 120_000L}",
        )
        val id = repository.insertActivityObservation(observation)
        repository.insertTrackingEvent(TrackingEvent(
            type = TrackingEventType.SENSOR_STEP,
            utcMillis = now,
            elapsedRealtimeNanos = event.timestamp,
            activityObservationId = id,
            reason = "steps=$stepCount",
        ))
        LifeTrackingCoordinator.onMotionSuspected(context, "step_window=$stepCount")
        stepWindowStartedAt = now
        stepCount = 0
    }
}

class LifeTrackingHealthWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val boot = inputData.getString(BootCaptureRecovery.KEY_BOOT)
        if (boot != null) {
            Log.i(BootCaptureRecovery.LOG_TAG, "$boot worker_enter attempt=$runAttemptCount")
            return withContext(Dispatchers.IO) { restoreAfterBoot(boot) }
        }
        val previousProfile = LifeTrackingCoordinator.currentPowerProfile(applicationContext)
        LifeTrackingCoordinator.syncPowerProfile(applicationContext)
        val exitedLowPowerJustNow = previousProfile == CapturePowerProfile.OS_LOW_POWER &&
            LifeTrackingCoordinator.currentPowerProfile(applicationContext) == CapturePowerProfile.NORMAL
        if (!exitedLowPowerJustNow &&
            LifeTrackingCoordinator.runtimeState(applicationContext).status == LifeTrackingRuntimeStatus.STALE
        ) {
            LifeJourneyRepository(PassportDb.shared(applicationContext)).insertTrackingEvent(TrackingEvent(
                type = TrackingEventType.SUBSCRIPTION_STALE,
                utcMillis = System.currentTimeMillis(),
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),
                reason = "health_audit",
            ))
            LifeTrackingCoordinator.restoreSubscriptions(applicationContext)
        }
        return Result.success()
    }

    private fun restoreAfterBoot(boot: String): Result {
        val context = applicationContext
        if (!isUserUnlocked(context) || BootCaptureRecovery.bootKey(context) != boot) return Result.success()
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        if (repository.hasBootRecoveryEvent(TrackingEventType.BOOT_RECOVERY_REQUESTS_ISSUED, boot)) {
            return Result.success()
        }
        val settings = repository.settings()
        if (settings.appMode != AppTrackingMode.LIFE_JOURNEY || !settings.passiveEnabled ||
            settings.passivePausedUntilUtcMillis?.let { it > System.currentTimeMillis() } == true
        ) return Result.success()
        val firstAttempt = !repository.hasBootRecoveryEvent(TrackingEventType.BOOT_RECOVERY_STARTED, boot)
        if (firstAttempt) LifeTrackingRuntimeStore.resetForBoot(context)
        repository.recordBootRecoveryOnce(TrackingEventType.BOOT_RECOVERY_STARTED, boot)
        if (!hasBackgroundLocation(context)) {
            repository.recordBootRecoveryOnce(TrackingEventType.BOOT_RECOVERY_FAILED, boot, "background_location_permission")
            return Result.success()
        }
        return try {
            LifeTrackingCoordinator.restoreSubscriptions(context)
            // Registration alone does not imply acceptance or a fresh location callback.
            repository.recordBootRecoveryOnce(TrackingEventType.BOOT_RECOVERY_REQUESTS_ISSUED, boot)
            Result.success()
        } catch (error: Exception) {
            repository.recordBootRecoveryOnce(
                TrackingEventType.BOOT_RECOVERY_FAILED, boot, "restore:" + error.javaClass.simpleName,
            )
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }

    companion object { const val UNIQUE_WORK = "life-tracking-health-audit" }
}

class AndroidJourneyRecoveryCoordinator(context: Context) : JourneyRecoveryCoordinator {
    private val appContext = context.applicationContext

    override fun restoreSubscriptions() = LifeTrackingCoordinator.restoreSubscriptions(appContext)

    override fun replayIncrementally() = LifeJourneyProcessingWorker.enqueue(appContext)

    override fun rebuildRetainedHistory() {
        LifeJourneyRepository(PassportDb.shared(appContext)).requestDerivationRebuild()
        LifeJourneyProcessingWorker.enqueue(appContext)
    }
}

class ActivitySampleCleanupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        LifeTrackingCoordinator.stopBoundedActivitySample(applicationContext, cancelCleanup = false)
        return Result.success()
    }

    companion object {
        const val UNIQUE_WORK = "life-journey-activity-sample-cleanup"
    }
}

class LifeJourneySamplingWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        LifeTrackingRuntimeStore.releaseStayConfirmation(context)
        val repository = LifeJourneyRepository(PassportDb.shared(context))
        val settings = repository.settings()
        val now = System.currentTimeMillis()
        if (settings.appMode != AppTrackingMode.LIFE_JOURNEY || !settings.passiveEnabled ||
            (settings.passivePausedUntilUtcMillis ?: 0L) > now
        ) return Result.success()
        val scheduledFor = inputData.getLong(KEY_SCHEDULED_FOR, 0L)
        if (scheduledFor > 0L && now > scheduledFor + 60_000L) {
            StayDetectionProcessor.persistCollectionResult(repository, LocationCollectionResult.Delayed(now - scheduledFor))
        }
        val active = repository.activeStayDetection()
        val recent = repository.freshSamplesBetween(now - 2L * 24 * 60 * 60_000L, now)
        if (!StayTrackingPolicy.shouldCollect(active, recent, now)) return Result.success()
        val reason = if (active == null) "unanchored" else "candidate_follow_up"
        repository.insertTrackingEvent(TrackingEvent(
            type = TrackingEventType.COLLECTION_STARTED,
            utcMillis = now,
            stayId = active?.id,
            reason = reason,
        ))
        try {
            val collection = AndroidLocationCollector(context).collect(
                LocationCollectionRequest(reason = reason, requestedAtUtcMillis = now),
            )
            StayDetectionProcessor.persistCollectionResult(repository, collection)
        } finally {
            LifeJourneyProcessingWorker.enqueue(context)
        }
        return Result.success()
    }

    companion object { const val KEY_SCHEDULED_FOR = "scheduled_for_utc" }
}

class LifeJourneyProcessingWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = processingMutex.withLock { runCatching {
        val db = PassportDb.shared(applicationContext)
        val repository = LifeJourneyRepository(db)
        val settings = repository.settings()
        if (settings.appMode != AppTrackingMode.LIFE_JOURNEY || !settings.passiveEnabled) return@runCatching
        val zone = ZoneId.systemDefault()
        val end = System.currentTimeMillis()
        val scheduledFor = inputData.getLong(KEY_SCHEDULED_FOR, 0L)
        // An upgrade can leave a previously scheduled confirmation pointing at this worker.
        if (scheduledFor > 0L) LifeTrackingRuntimeStore.releaseStayConfirmation(applicationContext)
        val incrementalStart = end - 2L * 24L * 60L * 60L * 1000L
        val cursor = repository.derivationCursor()
        val start = if (repository.derivationRebuildRequired() || repository.hasOlderDerivationItems() || cursor == JourneyDerivationCursor()) {
            repository.retainedFactStartUtcMillis(incrementalStart)
        } else repository.expandedIncrementalStartUtcMillis(incrementalStart)
        runCatching {
            val evaluation = StayDetectionProcessor.evaluatePersistedEvidence(repository)
            if (evaluation.needsLocationEvidence) enqueueStayConfirmation(applicationContext)
            StayGeofenceCoordinator.sync(applicationContext, repository)
        }.onFailure { error ->
            repository.insertTrackingEvent(TrackingEvent(
                type = TrackingEventType.DERIVATION_FAILED,
                utcMillis = end,
                reason = "online_stay:${error.javaClass.simpleName}",
            ))
        }
        val replay = repository.replaySnapshot(start, end)
        repository.invalidateForAlgorithm(JOURNEY_ALGORITHM_VERSION, end)
        repository.selectAndPersistEvidence(replay, end)
        val owner = "worker-${id}-${UUID.randomUUID()}"
        val deriver = DefaultIncrementalJourneyDeriver()
        IncrementalDerivationBatchProcessor(MAX_ITEMS_PER_RUN, MAX_PROCESSING_MILLIS).process(
            elapsedRealtimeMillis = SystemClock::elapsedRealtime,
            claimNext = { repository.claimDueDerivationItems(owner, System.currentTimeMillis(), 1).singleOrNull() },
            execute = { item ->
                val generation = repository.captureDerivationInput(item, end)
                val result = deriver.derive(
                    item = item,
                    snapshot = generation.facts,
                    evidence = generation.evidence,
                    nowUtcMillis = generation.calculationUtcMillis,
                    zoneId = zone,
                    historicalCandidate = generation.historicalCandidate,
                )
                repository.completeDerivationItem(
                    result.copy(item = result.item.copy(evidenceDigest = generation.digest),
                        input = generation.facts, claimedItem = item, generation = generation),
                    System.currentTimeMillis(),
                )
            },
            onFailure = { item, error -> repository.failDerivationItem(item, error, end) },
        )
        val segments = repository.segmentsBetween(start, end)
        val staySegments = segments.filter { it.kind == SegmentKind.STAY }
        val stays = repository.stayRegions(staySegments.map(JourneySegment::id))
        val links = DefaultEventFusionEngine().linkCheckIns(db.tracks(), staySegments, stays)
        repository.replaceCheckInLinks(links, staySegments.map(JourneySegment::id))
        segments.groupBy { it.localDate(zone) }.forEach { (date, daySegments) ->
            repository.upsertDailySummary(
                DailyJourneySummary(
                    date = date,
                    zoneId = zone.id,
                    distanceMeters = daySegments.sumOf(JourneySegment::distanceMeters),
                    movingMillis = daySegments.sumOf(JourneySegment::spatiallySupportedMovingMillis),
                    stayMillis = daySegments.filter { it.kind == SegmentKind.STAY }.sumOf { it.endUtcMillis - it.startUtcMillis },
                    gapMillis = daySegments.filter { it.kind == SegmentKind.GAP }.sumOf { it.endUtcMillis - it.startUtcMillis } +
                        daySegments.filter { it.kind == SegmentKind.MOVEMENT }
                            .sumOf { (it.endUtcMillis - it.startUtcMillis - it.spatiallySupportedMovingMillis()).coerceAtLeast(0L) },
                    simplifiedRoute = daySegments.filter { it.kind == SegmentKind.MOVEMENT }.flatMap(JourneySegment::simplifiedRoute),
                    algorithmVersion = JOURNEY_ALGORITHM_VERSION,
                    updatedAtUtcMillis = end,
                ),
            )
        }
        repository.pruneRawData(end)
        val finishedAt = System.currentTimeMillis()
        if (BuildConfig.DEBUG) android.util.Log.d("BeenJourney", repository.derivationDiagnostics(finishedAt).toString())
        if (repository.hasDueDerivationItems(finishedAt) ||
            repository.hasUnselectedFactsBetween(start, finishedAt)
        ) enqueueContinuation(applicationContext)
        applicationContext.sendBroadcast(
            Intent(LifeTrackingCoordinator.ACTION_STATE_CHANGED).setPackage(applicationContext.packageName),
        )
    }.fold(onSuccess = { Result.success() }, onFailure = { Result.retry() }) }

    companion object {
        // Periodic recovery and ordinary work use different WorkManager names. Both must
        // execute the existing inference/publisher pipeline serially in this process.
        private val processingMutex = kotlinx.coroutines.sync.Mutex()
        private const val MAX_ITEMS_PER_RUN = 32
        private const val MAX_PROCESSING_MILLIS = 8_000L
        private const val DERIVATION_CONTEXT_MILLIS = 20 * 60_000L
        private const val UNIQUE_WORK = "life-journey-processing"
        private const val UNIQUE_STAY_CONFIRMATION = "life-journey-stay-confirmation"
        const val UNIQUE_RECOVERY_WORK = "life-journey-periodic-recovery"
        private const val KEY_SCHEDULED_FOR = "scheduled_for_utc"
        fun enqueue(context: Context) = JourneyProcessingEnqueuer.enqueue(context)

        private fun enqueueContinuation(context: Context) = JourneyProcessingEnqueuer.enqueue(context)

        fun ensurePeriodicRecovery(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_RECOVERY_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<LifeJourneyProcessingWorker>(6, TimeUnit.HOURS).build(),
            )
        }

        fun enqueueStayConfirmation(context: Context) {
            if (!LifeTrackingRuntimeStore.claimStayConfirmation(context)) return
            val delay = StayDetectionConfig().confirmationSpanMillis
            val scheduledFor = System.currentTimeMillis() + delay
            val repository = LifeJourneyRepository(PassportDb.shared(context))
            repository.insertTrackingEvent(TrackingEvent(
                type = TrackingEventType.COLLECTION_SCHEDULED,
                utcMillis = scheduledFor,
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),
                stayId = repository.activeStayDetection()?.id,
                reason = "candidate_follow_up",
            ))
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_STAY_CONFIRMATION,
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<LifeJourneySamplingWorker>()
                    .setInputData(workDataOf(LifeJourneySamplingWorker.KEY_SCHEDULED_FOR to scheduledFor))
                    .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                    .build(),
            )
        }

        /**
         * Audits the persisted candidate against WorkManager without treating an ENQUEUED job as
         * missing. App resume still schedules ordinary processing separately; this method only
         * records the distinction between delayed work and work that is genuinely absent/terminal.
         */
        fun reconcileStayConfirmation(context: Context) {
            val appContext = context.applicationContext
            val repository = LifeJourneyRepository(PassportDb.shared(appContext))
            val active = repository.activeStayDetection() ?: return
            if (active.state != StayDetectionState.CANDIDATE_STAY) return
            if (System.currentTimeMillis() - active.startedAtUtcMillis < StayDetectionConfig().confirmationSpanMillis) return
            val future = WorkManager.getInstance(appContext).getWorkInfosForUniqueWork(UNIQUE_STAY_CONFIRMATION)
            future.addListener({
                val work = runCatching { future.get() }.getOrNull().orEmpty()
                val dispatched = work.any {
                    it.state == WorkInfo.State.ENQUEUED ||
                        it.state == WorkInfo.State.RUNNING ||
                        it.state == WorkInfo.State.BLOCKED
                }
                if (!dispatched) {
                    LifeTrackingRuntimeStore.releaseStayConfirmation(appContext)
                    StayDetectionProcessor.persistCollectionResult(
                        repository,
                        LocationCollectionResult.NotDispatched(
                            if (work.isEmpty()) "missing_work" else "terminal_work:${work.last().state.name}",
                        ),
                    )
                }
            }, ContextCompat.getMainExecutor(appContext))
        }
    }
}

private fun ActivityTransitionEvent.toObservation(
    nowUtcMillis: Long,
    nowElapsedRealtimeNanos: Long,
): ActivityObservation {
    val detectedMotion = detectedActivityToMotion(activityType)
    val entering = transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER
    val eventAgeMillis = ((nowElapsedRealtimeNanos - elapsedRealTimeNanos).coerceAtLeast(0L) / 1_000_000L)
    return ActivityObservation(
        utcMillis = nowUtcMillis - eventAgeMillis,
        elapsedRealtimeNanos = elapsedRealTimeNanos,
        type = if (entering) detectedMotion else MotionType.UNKNOWN,
        confidence = 100,
        source = ActivityObservationSource.GMS_TRANSITION,
        rawType = "${if (entering) "ENTER" else "EXIT"}:$activityType",
        receivedAtUtcMillis = nowUtcMillis,
        bootSessionId = "boot-${(nowUtcMillis - nowElapsedRealtimeNanos / 1_000_000L) / 120_000L}",
    )
}

private fun detectedActivityToMotion(activityType: Int): MotionType = when (activityType) {
    DetectedActivity.STILL -> MotionType.STILL
    DetectedActivity.WALKING, DetectedActivity.ON_FOOT -> MotionType.WALKING
    DetectedActivity.RUNNING -> MotionType.RUNNING
    DetectedActivity.ON_BICYCLE -> MotionType.BICYCLE
    DetectedActivity.IN_VEHICLE -> MotionType.VEHICLE
    else -> MotionType.UNKNOWN
}
