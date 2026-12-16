package com.bugchecking.app

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal object SystemStayClock : StayClock {
    override fun utcMillis(): Long = System.currentTimeMillis()
    override fun elapsedRealtimeNanos(): Long = SystemClock.elapsedRealtimeNanos()
}

internal class AndroidLocationCollector(
    private val context: Context,
    private val clock: StayClock = SystemStayClock,
) : LocationCollector {
    @SuppressLint("MissingPermission")
    override suspend fun collect(request: LocationCollectionRequest): LocationCollectionResult {
        if (!hasForegroundLocation(context)) return LocationCollectionResult.Failed("location_permission")
        return runCatching {
            val current = withTimeoutOrNull(COLLECTION_TIMEOUT_MILLIS) {
                if (hasGoogleLocationServices(context)) currentFused(request.highAccuracy) else currentSystem(request.highAccuracy)
            }
            if (current != null) {
                val sample = current.toLifeSample(passive = true)
                val age = (clock.utcMillis() - sample.utcMillis).coerceAtLeast(0L)
                if (age <= MAX_CURRENT_AGE_MILLIS) LocationCollectionResult.Fresh(sample)
                else LocationCollectionResult.Cached(sample, age)
            } else {
                val cached = if (hasGoogleLocationServices(context)) lastFused() else lastSystem(request.highAccuracy)
                if (cached == null) LocationCollectionResult.Failed("location_unavailable")
                else LocationCollectionResult.Cached(
                    cached.toLifeSample(passive = true),
                    (clock.utcMillis() - cached.time).coerceAtLeast(0L),
                )
            }
        }.getOrElse { LocationCollectionResult.Failed(it.javaClass.simpleName) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun currentFused(highAccuracy: Boolean): Location? = suspendCancellableCoroutine { continuation ->
        val cancellation = CancellationTokenSource()
        val currentRequest = CurrentLocationRequest.Builder()
            .setPriority(if (highAccuracy) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY)
            .setMaxUpdateAgeMillis(MAX_CURRENT_AGE_MILLIS)
            .setDurationMillis(COLLECTION_TIMEOUT_MILLIS)
            .build()
        LocationServices.getFusedLocationProviderClient(context)
            .getCurrentLocation(currentRequest, cancellation.token)
            .addOnSuccessListener { if (continuation.isActive) continuation.resume(it) }
            .addOnFailureListener { if (continuation.isActive) continuation.resume(null) }
        continuation.invokeOnCancellation { cancellation.cancel() }
    }

    @SuppressLint("MissingPermission")
    private suspend fun lastFused(): Location? = suspendCancellableCoroutine { continuation ->
        LocationServices.getFusedLocationProviderClient(context).lastLocation
            .addOnSuccessListener { if (continuation.isActive) continuation.resume(it) }
            .addOnFailureListener { if (continuation.isActive) continuation.resume(null) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun currentSystem(highAccuracy: Boolean): Location? = suspendCancellableCoroutine { continuation ->
        val manager = context.getSystemService(LocationManager::class.java)
        val provider = preferredProvider(manager, highAccuracy) ?: run {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        val cancellation = CancellationSignal()
        LocationManagerCompat.getCurrentLocation(
            manager,
            provider,
            cancellation,
            ContextCompat.getMainExecutor(context),
        ) { location -> if (continuation.isActive) continuation.resume(location) }
        continuation.invokeOnCancellation { cancellation.cancel() }
    }

    @SuppressLint("MissingPermission")
    private fun lastSystem(highAccuracy: Boolean): Location? {
        val manager = context.getSystemService(LocationManager::class.java)
        val provider = preferredProvider(manager, highAccuracy) ?: return null
        return manager.getLastKnownLocation(provider)
    }

    private fun preferredProvider(manager: LocationManager, highAccuracy: Boolean): String? {
        val preferred = if (highAccuracy) LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
        return preferred.takeIf { manager.allProviders.contains(it) }
            ?: LocationManager.PASSIVE_PROVIDER.takeIf { manager.allProviders.contains(it) }
            ?: manager.allProviders.firstOrNull()
    }

    private companion object {
        const val COLLECTION_TIMEOUT_MILLIS = 30_000L
        const val MAX_CURRENT_AGE_MILLIS = 30_000L
    }
}

internal object StayTrackingPolicy {
    fun shouldCollect(
        active: StayDetection?,
        freshSamples: List<LocationSample>,
        nowUtcMillis: Long,
        config: StayDetectionConfig = StayDetectionConfig(),
    ): Boolean {
        if (active == null) return freshSamples.none { nowUtcMillis - it.utcMillis in 0..2 * 60_000L }
        if (active.state != StayDetectionState.CANDIDATE_STAY) return false
        if (nowUtcMillis - active.startedAtUtcMillis < config.confirmationSpanMillis) return false
        val confirmationThreshold = active.startedAtUtcMillis + config.confirmationSpanMillis
        return freshSamples.none {
            it.id != active.anchorSampleId && it.utcMillis >= confirmationThreshold
        }
    }
}

internal object StayDetectionProcessor {
    private const val LIVE_CANDIDATE_WINDOW_MILLIS = 30 * 60_000L
    private const val CONFIRMED_CONTEXT_MILLIS = 2 * 24 * 60 * 60_000L

    fun evaluatePersistedEvidence(
        repository: LifeJourneyRepository,
        clock: StayClock = SystemStayClock,
    ): StayDetectionEvaluation = repository.onlineStayTransaction {
        val now = clock.utcMillis()
        val elapsed = clock.elapsedRealtimeNanos()
        val active = repository.activeStayDetection()
        val anchor = active?.anchorSampleId?.let(repository::locationSample)
        val liveStart = (now - LIVE_CANDIDATE_WINDOW_MILLIS).coerceAtLeast(0)
        val recent = repository.freshSamplesBetween(liveStart, now)
        val config = StayDetectionConfig()
        val newest = recent.lastOrNull {
            it.isValid() && !it.isMock && it.horizontalAccuracyMeters <= config.maxEvidenceAccuracyMeters
        }
        val newBootBoundary = if (anchor != null && newest != null) movementBootBoundary(anchor, newest) else null
        val retainedContextStart = (now - CONFIRMED_CONTEXT_MILLIS).coerceAtLeast(0)
        val candidateSamplesSinceAnchor = if (
            active?.state == StayDetectionState.CANDIDATE_STAY &&
            anchor != null &&
            newBootBoundary == null &&
            anchor.utcMillis in retainedContextStart until liveStart
        ) {
            repository.freshSamplesBetween(anchor.utcMillis, now)
        } else {
            emptyList()
        }
        val handedOff = active?.takeIf {
            shouldHandOffStaleCandidate(
                active = it,
                anchor = anchor,
                liveStartUtcMillis = liveStart,
                oldestRetainedContextUtcMillis = retainedContextStart,
                newBootBoundaryUtcMillis = newBootBoundary,
                samplesSinceAnchor = candidateSamplesSinceAnchor,
                config = config,
            )
        }
        val candidateStart = maxOf(liveStart, newBootBoundary ?: liveStart)
        if (handedOff != null) {
            repository.handOffCandidate(handedOff, candidateStart - 1L, now, elapsed)
        }

        val online = active.takeUnless { handedOff != null }
        val start = when (online?.state) {
            StayDetectionState.CONFIRMED_STAY -> retainedContextStart
            StayDetectionState.CANDIDATE_STAY -> minOf(liveStart, anchor?.utcMillis ?: liveStart).coerceAtLeast(retainedContextStart)
            null -> if (handedOff != null) candidateStart else
                maxOf(liveStart, (repository.historicalCandidateCutoff() ?: -1L) + 1L)
            else -> liveStart
        }
        val samples = when {
            start == liveStart -> recent
            candidateSamplesSinceAnchor.isNotEmpty() && start == anchor?.utcMillis -> candidateSamplesSinceAnchor
            else -> repository.freshSamplesBetween(start, now)
        }
        val lastInside = online?.lastInsideSampleId?.let(repository::locationSample)
        val observations = repository.observationsBetween(start, now)
        val geofenceEvents = repository.trackingEventsBetween(
            start, now, setOf(TrackingEventType.GEOFENCE_ENTER, TrackingEventType.GEOFENCE_EXIT),
        )
        val state = online?.checkpointKey().orEmpty()
        val latestLocationId = samples.maxOfOrNull(LocationSample::id) ?: 0L
        val latestActivityId = observations.maxOfOrNull(ActivityObservation::id) ?: 0L
        val latestGeofenceId = geofenceEvents.maxOfOrNull(TrackingEvent::id) ?: 0L
        val checkpoint = repository.detectorCheckpoint()
        val checkpointState = "$state|geofence=$latestGeofenceId"
        if (handedOff == null && checkpoint?.algorithmVersion == config.algorithmVersion &&
            checkpoint.state == checkpointState && checkpoint.lastLocationId == latestLocationId &&
            checkpoint.lastActivityId == latestActivityId
        ) {
            return@onlineStayTransaction StayDetectionEvaluation(
                needsLocationEvidence = online == null || online.state == StayDetectionState.CANDIDATE_STAY,
            )
        }

        val snapshot = StayDetectionSnapshot(
            active = online,
            freshSamples = samples + listOfNotNull(anchor.takeIf { online != null }, lastInside),
            observations = observations,
            geofenceEvents = geofenceEvents,
            dismissedAnchorSampleIds = repository.dismissedAnchorSampleIds(),
        )
        val detector = DefaultOnlineStayDetector()
        val evaluation = evaluateOnlineStayWithFollowUp(detector, snapshot, checkpoint, clock)
        repository.applyStayEvaluation(evaluation, now, elapsed)
        val next = evaluation.upserts.lastOrNull() ?: online
        repository.saveDetectorCheckpoint(DetectorCheckpoint(
            detector = "stay",
            algorithmVersion = config.algorithmVersion,
            bootSessionId = newest?.let(::bootSessionId).orEmpty(),
            lastLocationId = latestLocationId,
            lastActivityId = latestActivityId,
            state = "${next?.checkpointKey().orEmpty()}|geofence=$latestGeofenceId",
            updatedAtUtcMillis = now,
        ))
        evaluation
    }

    private fun StayDetection.checkpointKey() = "$id:${state.name}:$revision"

    fun persistCollectionResult(
        repository: LifeJourneyRepository,
        result: LocationCollectionResult,
        clock: StayClock = SystemStayClock,
    ) {
        when (result) {
            is LocationCollectionResult.Fresh -> repository.appendLocation(
                result.sample,
                clock.utcMillis(),
                bootSessionId(result.sample),
                LocationIngestChannel.ONE_SHOT,
                LocationFreshness.FRESH,
            )
            is LocationCollectionResult.Cached -> repository.appendLocation(
                result.sample,
                clock.utcMillis(),
                bootSessionId(result.sample),
                LocationIngestChannel.ONE_SHOT,
                LocationFreshness.CACHED,
            )
            is LocationCollectionResult.Failed -> repository.insertTrackingEvent(TrackingEvent(
                type = TrackingEventType.LOCATION_FAILED,
                utcMillis = clock.utcMillis(),
                elapsedRealtimeNanos = clock.elapsedRealtimeNanos(),
                reason = result.reason,
            ))
            is LocationCollectionResult.NotDispatched -> repository.insertTrackingEvent(TrackingEvent(
                type = TrackingEventType.COLLECTION_NOT_DISPATCHED,
                utcMillis = clock.utcMillis(),
                elapsedRealtimeNanos = clock.elapsedRealtimeNanos(),
                reason = result.reason,
            ))
            is LocationCollectionResult.Delayed -> repository.insertTrackingEvent(TrackingEvent(
                type = TrackingEventType.COLLECTION_DELAYED,
                utcMillis = clock.utcMillis(),
                elapsedRealtimeNanos = clock.elapsedRealtimeNanos(),
                reason = "delay_ms=${result.delayMillis}",
            ))
        }
    }
}

internal object StayGeofenceCoordinator {
    private const val PREFS = "life_stay_geofence"
    private const val KEY_ANCHOR = "anchor_sample_id"
    private const val REQUEST_ID = "been.active.stay"
    private const val REQUEST_CODE = 7314

    @SuppressLint("MissingPermission")
    fun sync(context: Context, repository: LifeJourneyRepository) {
        if (!hasGoogleLocationServices(context) || !hasBackgroundLocation(context)) return
        val active = repository.activeStayDetection()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val client = LocationServices.getGeofencingClient(context)
        val pendingIntent = pendingIntent(context)
        if (active == null) {
            client.removeGeofences(pendingIntent)
            prefs.edit().remove(KEY_ANCHOR).apply()
            return
        }
        if (prefs.getLong(KEY_ANCHOR, -1L) == active.anchorSampleId) return
        val anchor = repository.locationSample(active.anchorSampleId) ?: return
        val geofence = Geofence.Builder()
            .setRequestId(REQUEST_ID)
            .setCircularRegion(anchor.latitude, anchor.longitude, StayDetectionConfig().stayRadiusMeters.toFloat())
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_EXIT or Geofence.GEOFENCE_TRANSITION_ENTER)
            .build()
        val request = GeofencingRequest.Builder()
            .setInitialTrigger(0)
            .addGeofence(geofence)
            .build()
        client.removeGeofences(pendingIntent).addOnCompleteListener {
            client.addGeofences(request, pendingIntent)
                .addOnSuccessListener { prefs.edit().putLong(KEY_ANCHOR, active.anchorSampleId).apply() }
        }
    }

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, StayGeofenceReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0,
    )
}

class StayGeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) return
        val type = when (event.geofenceTransition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> TrackingEventType.GEOFENCE_ENTER
            Geofence.GEOFENCE_TRANSITION_EXIT -> TrackingEventType.GEOFENCE_EXIT
            else -> return
        }
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val repository = LifeJourneyRepository(PassportDb.shared(context))
                repository.insertTrackingEvent(TrackingEvent(
                    type = type,
                    utcMillis = System.currentTimeMillis(),
                    elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),
                    stayId = repository.activeStayDetection()?.id,
                ))
                if (type == TrackingEventType.GEOFENCE_EXIT) {
                    LifeTrackingCoordinator.onMotionSuspected(context, "geofence_exit")
                }
                LifeJourneyProcessingWorker.enqueue(context)
            } finally {
                pending.finish()
            }
        }
    }
}
