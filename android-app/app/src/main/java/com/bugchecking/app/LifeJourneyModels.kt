package com.bugchecking.app

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

enum class RecordingMode { ACTIVE, PASSIVE }
enum class AppTrackingMode { MANUAL_CHECK_IN, LIFE_JOURNEY }
enum class TrackingSessionState { RECORDING, PAUSED, COMPLETED }
enum class MotionType { STILL, WALKING, RUNNING, BICYCLE, VEHICLE, UNKNOWN }
enum class SegmentKind { STAY, MOVEMENT, GAP }
enum class LocationSampleSource { FUSED, GPS, NETWORK, PASSIVE, UNKNOWN }
enum class ActivityObservationSource {
    GMS_TRANSITION, GMS_SAMPLE, SYSTEM_STEP, SYSTEM_SIGNIFICANT_MOTION,
    SPEED_HEURISTIC, SPEED_HINT, USER_CORRECTION,
}
enum class SegmentInferenceSource { ALGORITHM, USER_CORRECTION }
enum class StayDetectionState { CANDIDATE_STAY, CONFIRMED_STAY, COMPLETED_STAY }
enum class StayConfirmationSource { ALGORITHM, USER }
enum class LocationIngestChannel {
    PRIMARY, HEARTBEAT, ONE_SHOT,
    SYSTEM_PASSIVE, SYSTEM_FUSED, SYSTEM_NETWORK, SYSTEM_GPS, GMS_FUSED,
    UNKNOWN,
}
enum class LocationFreshness { FRESH, CACHED, DUPLICATE }
enum class MovementCoverageType { OBSERVED_ROUTE, ACTIVITY_ONLY, ENDPOINT_INFERRED, UNOBSERVED }
enum class BoundaryQuality { EXACT, APPROXIMATE, UNRESOLVED }
enum class DerivationRunStatus { RUNNING, SUCCEEDED, FAILED }
enum class TrackingEventType {
    COLLECTION_SCHEDULED,
    COLLECTION_STARTED,
    COLLECTION_DELAYED,
    COLLECTION_NOT_DISPATCHED,
    LOCATION_FRESH,
    LOCATION_CACHED,
    LOCATION_DUPLICATE,
    LOCATION_FAILED,
    SPEED_HINT,
    ACTIVITY_STILL,
    ACTIVITY_MOVING,
    GEOFENCE_ENTER,
    GEOFENCE_EXIT,
    CANDIDATE_CREATED,
    CANDIDATE_WITHDRAWN,
    CANDIDATE_DISMISSED,
    CANDIDATE_HANDED_OFF,
    STAY_CONFIRMED_AUTOMATIC,
    STAY_CONFIRMED_USER,
    STAY_COMPLETED,
    SYSTEM_BOOT,
    BOOT_RECOVERY_QUEUED,
    BOOT_RECOVERY_STARTED,
    BOOT_RECOVERY_REQUESTS_ISSUED,
    BOOT_RECOVERY_FAILED,
    BOOT_RECOVERY_FIRST_FRESH,
    SYSTEM_PACKAGE_REPLACED,
    APP_RESUMED,
    SUBSCRIPTION_REQUESTED,
    SUBSCRIPTION_ACCEPTED,
    SUBSCRIPTION_FAILED,
    SUBSCRIPTION_STALE,
    SUBSCRIPTION_RECOVERED,
    MOTION_SUSPECTED,
    SENSOR_STEP,
    SENSOR_SIGNIFICANT_MOTION,
    STILL_CONFIRMATION_STARTED,
    STILL_CONFIRMATION_CONFIRMED,
    STILL_CONFIRMATION_CANCELLED,
    DERIVATION_STARTED,
    DERIVATION_COMPLETED,
    DERIVATION_FAILED,
}

data class TrackingSession(
    val id: String,
    val mode: RecordingMode,
    val state: TrackingSessionState,
    val startedAtUtcMillis: Long,
    val endedAtUtcMillis: Long? = null,
    val pausedAtUtcMillis: Long? = null,
    val accumulatedPausedMillis: Long = 0L,
    val updatedAtUtcMillis: Long = startedAtUtcMillis,
) {
    fun elapsedMillis(nowUtcMillis: Long): Long {
        val end = endedAtUtcMillis ?: nowUtcMillis
        val currentPause = if (state == TrackingSessionState.PAUSED) {
            (end - (pausedAtUtcMillis ?: end)).coerceAtLeast(0L)
        } else 0L
        return (end - startedAtUtcMillis - accumulatedPausedMillis - currentPause).coerceAtLeast(0L)
    }
}

data class LocationSample(
    val id: Long = 0L,
    val sessionId: String? = null,
    val utcMillis: Long,
    val elapsedRealtimeNanos: Long,
    val latitude: Double,
    val longitude: Double,
    val horizontalAccuracyMeters: Float,
    val speedMetersPerSecond: Float? = null,
    val bearingDegrees: Float? = null,
    val altitudeMeters: Double? = null,
    val provider: String? = null,
    val source: LocationSampleSource,
    val isMock: Boolean = false,
) {
    fun isValid(): Boolean =
        latitude.isFinite() && latitude in -90.0..90.0 &&
            longitude.isFinite() && longitude in -180.0..180.0 &&
            horizontalAccuracyMeters.isFinite() && horizontalAccuracyMeters >= 0f
}

data class LocationIngestMetadata(
    val sampleId: Long,
    val receivedAtUtcMillis: Long,
    val bootSessionId: String,
    val channel: LocationIngestChannel,
    val freshness: LocationFreshness,
    val fingerprint: String,
    val subscriptionGeneration: Long = 0L,
    val requestProfile: String? = null,
)

sealed interface LocationFactAppendResult {
    data class Stored(val sample: LocationSample, val freshness: LocationFreshness) : LocationFactAppendResult
    data class Duplicate(val canonicalSampleId: Long) : LocationFactAppendResult
}

data class VisitEpisode(
    val id: String,
    val anchorSampleId: Long,
    val startUtcMillis: Long,
    val endUtcMillis: Long,
    val isOngoing: Boolean,
    val confidence: Int,
    val algorithmVersion: Int,
    val revision: Int = 1,
    val derivationItemId: String? = null,
    val reviewedEndEventId: Long? = null,
)

data class JourneyDerivationRun(
    val id: String,
    val algorithmVersion: Int,
    val rangeStartUtcMillis: Long,
    val rangeEndUtcMillis: Long,
    val locationHighWaterId: Long,
    val activityHighWaterId: Long,
    val status: DerivationRunStatus,
    val startedAtUtcMillis: Long,
    val completedAtUtcMillis: Long? = null,
    val error: String? = null,
)

data class DetectorCheckpoint(
    val detector: String,
    val algorithmVersion: Int,
    val bootSessionId: String,
    val lastLocationId: Long,
    val lastActivityId: Long,
    val state: String,
    val updatedAtUtcMillis: Long,
)

data class ActivityObservation(
    val id: Long = 0L,
    val utcMillis: Long,
    val elapsedRealtimeNanos: Long,
    val type: MotionType,
    val confidence: Int,
    val source: ActivityObservationSource,
    val rawType: String? = null,
    val receivedAtUtcMillis: Long = utcMillis,
    val bootSessionId: String? = null,
    val subscriptionGeneration: Long = 0L,
) {
    init { require(confidence in 0..100) { "activity confidence out of range: $confidence" } }
}

data class MovementCoverageSpan(
    val id: String,
    val segmentId: String,
    val sequence: Int,
    val startUtcMillis: Long,
    val endUtcMillis: Long,
    val type: MovementCoverageType,
    val confidence: Int,
    val startSampleId: Long? = null,
    val endSampleId: Long? = null,
    val observedDistanceMeters: Double = 0.0,
    val minimumDistanceMeters: Double = 0.0,
    val startBoundaryQuality: BoundaryQuality = BoundaryQuality.EXACT,
    val endBoundaryQuality: BoundaryQuality = BoundaryQuality.EXACT,
    val geometry: List<GeoPoint> = emptyList(),
) {
    init {
        require(endUtcMillis >= startUtcMillis)
        require(confidence in 0..100)
        require(observedDistanceMeters >= 0.0 && observedDistanceMeters.isFinite())
        require(minimumDistanceMeters >= 0.0 && minimumDistanceMeters.isFinite())
    }
}

data class StayDetection(
    val id: String,
    val anchorSampleId: Long,
    val state: StayDetectionState,
    val confirmationSource: StayConfirmationSource? = null,
    val startedAtUtcMillis: Long,
    val confirmedAtUtcMillis: Long? = null,
    val completedAtUtcMillis: Long? = null,
    val lastInsideSampleId: Long = anchorSampleId,
    val lastInsideUtcMillis: Long = startedAtUtcMillis,
    val algorithmVersion: Int,
    val revision: Int = 1,
)

data class TrackingEvent(
    val id: Long = 0L,
    val type: TrackingEventType,
    val utcMillis: Long,
    val elapsedRealtimeNanos: Long? = null,
    val sampleId: Long? = null,
    val activityObservationId: Long? = null,
    val stayId: String? = null,
    val reason: String? = null,
)

sealed interface LocationCollectionResult {
    data class Fresh(val sample: LocationSample) : LocationCollectionResult
    data class Cached(val sample: LocationSample, val ageMillis: Long) : LocationCollectionResult
    data class Failed(val reason: String) : LocationCollectionResult
    data class NotDispatched(val reason: String) : LocationCollectionResult
    data class Delayed(val delayMillis: Long) : LocationCollectionResult
}

data class LocationCollectionRequest(
    val reason: String,
    val requestedAtUtcMillis: Long,
    val highAccuracy: Boolean = false,
)

interface LocationCollector {
    suspend fun collect(request: LocationCollectionRequest): LocationCollectionResult
}

interface JourneyFactStore {
    fun appendLocation(
        sample: LocationSample,
        receivedAtUtcMillis: Long,
        bootSessionId: String,
        channel: LocationIngestChannel,
        freshness: LocationFreshness,
    ): LocationFactAppendResult

    fun appendActivity(observation: ActivityObservation): Long
    fun appendSystemEvent(event: TrackingEvent): Long
}

interface StayClock {
    fun utcMillis(): Long
    fun elapsedRealtimeNanos(): Long
}

data class StayDetectionConfig(
    val algorithmVersion: Int = JOURNEY_ALGORITHM_VERSION,
    val confirmationSpanMillis: Long = 5 * 60_000L,
    val maxEvidenceAccuracyMeters: Float = 100f,
    val stayRadiusMeters: Double = 50.0,
    val maxNoiseAllowanceMeters: Double = 50.0,
    val bootEpochToleranceMillis: Long = 2 * 60_000L,
    val correlatedFixWindowMillis: Long = 1_000L,
    val correlatedFixRadiusMeters: Double = 3.0,
    val coarseOffsetAccuracyMeters: Float = 25f,
    val coarseOffsetClusterMeters: Double = 15.0,
    val offsetReturnWindowMillis: Long = 20 * 60_000L,
    val movingConfidenceThreshold: Int = 60,
    val movingEvidenceMaxAgeMillis: Long = 5 * 60_000L,
    val sourceArbitrationWindowMillis: Long = 2 * 60_000L,
    val sourceArbitrationAccuracyAdvantageMeters: Float = 20f,
)

data class StayDetectionSnapshot(
    val active: StayDetection?,
    val freshSamples: List<LocationSample>,
    val observations: List<ActivityObservation> = emptyList(),
    val geofenceEvents: List<TrackingEvent> = emptyList(),
    val dismissedAnchorSampleIds: Set<Long> = emptySet(),
)

data class StayStateTransition(
    val type: TrackingEventType,
    val stayId: String,
    val sampleId: Long? = null,
    val reason: String? = null,
)

data class StayDetectionEvaluation(
    val upserts: List<StayDetection> = emptyList(),
    val deleteIds: Set<String> = emptySet(),
    val transitions: List<StayStateTransition> = emptyList(),
    val needsLocationEvidence: Boolean = false,
)

interface StayDetector {
    fun evaluate(snapshot: StayDetectionSnapshot, clock: StayClock): StayDetectionEvaluation
    fun confirmByUser(current: StayDetection, clock: StayClock): StayDetectionEvaluation
}

class DefaultStayDetector(
    private val config: StayDetectionConfig = StayDetectionConfig(),
) : StayDetector {
    override fun confirmByUser(current: StayDetection, clock: StayClock): StayDetectionEvaluation {
        if (current.state != StayDetectionState.CANDIDATE_STAY) return StayDetectionEvaluation()
        val confirmed = current.copy(
            state = StayDetectionState.CONFIRMED_STAY,
            confirmationSource = StayConfirmationSource.USER,
            confirmedAtUtcMillis = clock.utcMillis(),
            revision = current.revision + 1,
        )
        return StayDetectionEvaluation(
            upserts = listOf(confirmed),
            transitions = listOf(StayStateTransition(
                TrackingEventType.STAY_CONFIRMED_USER,
                current.id,
                current.anchorSampleId,
                "started_at_utc=${current.startedAtUtcMillis}",
            )),
        )
    }

    override fun evaluate(snapshot: StayDetectionSnapshot, clock: StayClock): StayDetectionEvaluation {
        val samples = arbitrateLocationEvidence(snapshot.freshSamples, config).let { selected ->
            val anchor = snapshot.active?.anchorSampleId?.let { id -> snapshot.freshSamples.firstOrNull { it.id == id } }
            if (anchor != null && selected.none { it.id == anchor.id }) selected + anchor else selected
        }.asSequence()
            .filter(::isTrusted)
            .distinctBy { if (it.id > 0L) "id:${it.id}" else "${it.utcMillis}:${it.latitude}:${it.longitude}" }
            .sortedWith(compareBy<LocationSample> { it.utcMillis }.thenBy { it.elapsedRealtimeNanos })
            .toList()
        val active = snapshot.active
        if (active == null) {
            val anchor = samples.firstOrNull { it.id !in snapshot.dismissedAnchorSampleIds }
                ?: return StayDetectionEvaluation(needsLocationEvidence = true)
            val candidate = candidateFrom(anchor, inferredUnlocatedDwellStart(anchor, snapshot.observations))
            return StayDetectionEvaluation(
                upserts = listOf(candidate),
                transitions = listOf(StayStateTransition(TrackingEventType.CANDIDATE_CREATED, candidate.id, anchor.id)),
                needsLocationEvidence = true,
            )
        }
        if (active.state == StayDetectionState.COMPLETED_STAY) return StayDetectionEvaluation()
        val anchor = samples.firstOrNull { it.id == active.anchorSampleId }
            ?: return StayDetectionEvaluation(needsLocationEvidence = true)
        val subsequent = samples.filter { it.id != anchor.id && it.utcMillis >= anchor.utcMillis }
        // A boot boundary invalidates elapsed-time duration comparisons, not spatial evidence.
        // Excluding every post-boot point here used to make a confirmed stay impossible to end.
        val inside = subsequent.filter { isCoLocated(anchor, it) }
        val outside = subsequent.filterNot { isCoLocated(anchor, it) }
        val geofenceExitSuspected = snapshot.geofenceEvents.any {
            it.type == TrackingEventType.GEOFENCE_EXIT && it.utcMillis >= active.startedAtUtcMillis
        }
        val departure = findStayDeparture(anchor, subsequent, config)
        if (departure != null) {
            val outsideAnchor = departure.firstOutside
            val next = candidateFrom(outsideAnchor)
            return if (active.state == StayDetectionState.CANDIDATE_STAY) {
                StayDetectionEvaluation(
                    upserts = listOf(next),
                    deleteIds = setOf(active.id),
                    transitions = listOf(
                        StayStateTransition(TrackingEventType.CANDIDATE_WITHDRAWN, active.id, outsideAnchor.id, "corroborated_departure"),
                        StayStateTransition(TrackingEventType.CANDIDATE_CREATED, next.id, outsideAnchor.id),
                    ),
                    needsLocationEvidence = true,
                )
            } else {
                val completed = active.copy(
                    state = StayDetectionState.COMPLETED_STAY,
                    completedAtUtcMillis = departure.lastInside.utcMillis,
                    lastInsideUtcMillis = departure.lastInside.utcMillis,
                    lastInsideSampleId = departure.lastInside.id,
                    revision = active.revision + 1,
                )
                StayDetectionEvaluation(
                    upserts = listOf(completed, next),
                    transitions = listOf(
                        StayStateTransition(TrackingEventType.STAY_COMPLETED, active.id, departure.lastInside.id, departure.reason),
                        StayStateTransition(TrackingEventType.CANDIDATE_CREATED, next.id, outsideAnchor.id),
                    ),
                    needsLocationEvidence = true,
                )
            }
        }
        val latestInside = inside.maxByOrNull(LocationSample::utcMillis)
        if (active.state == StayDetectionState.CANDIDATE_STAY) {
            val confirming = confirmingStayFix(anchor, inside, config)
            if (confirming != null) {
                val confirmed = active.copy(
                    state = StayDetectionState.CONFIRMED_STAY,
                    confirmationSource = StayConfirmationSource.ALGORITHM,
                    confirmedAtUtcMillis = clock.utcMillis(),
                    lastInsideSampleId = confirming.id,
                    lastInsideUtcMillis = confirming.utcMillis,
                    revision = active.revision + 1,
                )
                return StayDetectionEvaluation(
                    upserts = listOf(confirmed),
                    transitions = listOf(StayStateTransition(
                        TrackingEventType.STAY_CONFIRMED_AUTOMATIC,
                        active.id,
                        active.anchorSampleId,
                        "started_at_utc=${active.startedAtUtcMillis}",
                    )),
                )
            }
            val postBootAnchor = inside.firstOrNull { !sameBoot(anchor, it) }
            if (postBootAnchor != null) {
                val replacement = candidateFrom(postBootAnchor)
                return StayDetectionEvaluation(
                    upserts = listOf(replacement),
                    deleteIds = setOf(active.id),
                    transitions = listOf(
                        StayStateTransition(
                            TrackingEventType.CANDIDATE_WITHDRAWN,
                            active.id,
                            postBootAnchor.id,
                            "boot_session_changed",
                        ),
                        StayStateTransition(TrackingEventType.CANDIDATE_CREATED, replacement.id, postBootAnchor.id),
                    ),
                    needsLocationEvidence = true,
                )
            }
            return StayDetectionEvaluation(needsLocationEvidence = true)
        }
        if (latestInside != null && latestInside.utcMillis > active.lastInsideUtcMillis) {
            return StayDetectionEvaluation(
                upserts = listOf(active.copy(
                    lastInsideSampleId = latestInside.id,
                    lastInsideUtcMillis = latestInside.utcMillis,
                    revision = active.revision + 1,
                )),
            )
        }
        return StayDetectionEvaluation(needsLocationEvidence = outside.isNotEmpty() || geofenceExitSuspected)
    }

    private fun candidateFrom(anchor: LocationSample, inferredStartUtcMillis: Long? = null) = StayDetection(
        id = "stay-anchor-${anchor.id}",
        anchorSampleId = anchor.id,
        state = StayDetectionState.CANDIDATE_STAY,
        startedAtUtcMillis = inferredStartUtcMillis?.coerceAtMost(anchor.utcMillis) ?: anchor.utcMillis,
        lastInsideSampleId = anchor.id,
        lastInsideUtcMillis = anchor.utcMillis,
        algorithmVersion = config.algorithmVersion,
    )

    private fun inferredUnlocatedDwellStart(
        anchor: LocationSample,
        observations: List<ActivityObservation>,
    ): Long? {
        val recent = observations.asSequence()
            .filter { it.utcMillis in (anchor.utcMillis - 2 * 60 * 60_000L)..anchor.utcMillis }
            .filter { it.confidence >= config.movingConfidenceThreshold }
            .sortedBy(ActivityObservation::utcMillis)
            .toList()
        val lastMoving = recent.lastOrNull { it.type in movingModes }
        val still = recent.filter {
            it.type == MotionType.STILL && (lastMoving == null || it.utcMillis > lastMoving.utcMillis)
        }
        if (still.size < 2) return null
        val spansEnoughTime = still.last().utcMillis - still.first().utcMillis >= 2 * 60_000L
        val independentSources = still.map(ActivityObservation::source).distinct().size >= 2
        if (!spansEnoughTime && !independentSources) return null
        if (recent.any { it.utcMillis > still.first().utcMillis && it.type in movingModes }) return null
        return still.first().utcMillis
    }

    private fun isTrusted(sample: LocationSample): Boolean =
        sample.id > 0L && sample.isValid() && !sample.isMock &&
            sample.horizontalAccuracyMeters <= config.maxEvidenceAccuracyMeters

    private fun isCoLocated(first: LocationSample, second: LocationSample) =
        isWithinStay(first, second, config)

    private fun sameBoot(first: LocationSample, second: LocationSample) =
        sameStayBoot(first, second, config)

    private companion object {
        val movingModes = setOf(MotionType.WALKING, MotionType.RUNNING, MotionType.BICYCLE, MotionType.VEHICLE)
    }
}

/**
 * Pure evidence selection, shared by stay and travel. PASSIVE is a delivery mode,
 * so provider arbitration cannot depend on the LocationSampleSource enum alone.
 * Raw positions remain unchanged. Clearly conflicting lower-precision fixes wait
 * for corroboration instead of resetting a stronger spatial sequence.
 */
internal fun arbitrateLocationEvidence(
    samples: List<LocationSample>, config: StayDetectionConfig = StayDetectionConfig(),
): List<LocationSample> {
    val ordered = samples.filter { it.isValid() && !it.isMock }
        .sortedWith(compareBy(LocationSample::utcMillis, LocationSample::id))
    var lower = 0
    return ordered.filter { sample ->
        while (lower < ordered.size &&
            ordered[lower].utcMillis < sample.utcMillis - config.sourceArbitrationWindowMillis) lower++
        var index = lower
        var conflict = false
        while (index < ordered.size &&
            ordered[index].utcMillis <= sample.utcMillis + config.sourceArbitrationWindowMillis) {
            val other = ordered[index++]
            if (other.id == sample.id && other.utcMillis == sample.utcMillis) continue
            if (movementBootBoundary(
                    if (sample.utcMillis <= other.utcMillis) sample else other,
                    if (sample.utcMillis <= other.utcMillis) other else sample,
                ) != null) continue
            if (other.horizontalAccuracyMeters + config.sourceArbitrationAccuracyAdvantageMeters < sample.horizontalAccuracyMeters &&
                distanceMeters(sample, other) - sample.horizontalAccuracyMeters - other.horizontalAccuracyMeters >
                    config.stayRadiusMeters) {
                conflict = true
                break
            }
        }
        !conflict
    }
}

internal fun stayDistance(
    first: LocationSample, second: LocationSample, config: StayDetectionConfig,
): Double = max(0.0, distanceMeters(first, second) - min(config.maxNoiseAllowanceMeters,
    kotlin.math.hypot(first.horizontalAccuracyMeters.toDouble(), second.horizontalAccuracyMeters.toDouble())))

internal fun isWithinStay(
    anchor: LocationSample, sample: LocationSample, config: StayDetectionConfig = StayDetectionConfig(),
): Boolean = stayDistance(anchor, sample, config) <= config.stayRadiusMeters

private fun sameStayBoot(first: LocationSample, second: LocationSample, config: StayDetectionConfig): Boolean =
    first.elapsedRealtimeNanos > 0 && second.elapsedRealtimeNanos >= first.elapsedRealtimeNanos &&
        kotlin.math.abs((second.utcMillis - first.utcMillis) -
            (second.elapsedRealtimeNanos - first.elapsedRealtimeNanos) / 1_000_000L) <= config.bootEpochToleranceMillis

internal fun confirmingStayFix(
    anchor: LocationSample, samples: List<LocationSample>, config: StayDetectionConfig = StayDetectionConfig(),
): LocationSample? = arbitrateLocationEvidence(samples, config).firstOrNull {
    it.isValid() && !it.isMock && it.horizontalAccuracyMeters <= config.maxEvidenceAccuracyMeters &&
        it.utcMillis - anchor.utcMillis >= config.confirmationSpanMillis &&
        sameStayBoot(anchor, it, config) && isWithinStay(anchor, it, config)
}

internal fun hasPreciseStayContinuation(
    anchor: LocationSample, samples: List<LocationSample>, afterUtc: Long,
    config: StayDetectionConfig = StayDetectionConfig(),
): Boolean {
    val inside = samples.filter {
        it.utcMillis > afterUtc && it.isValid() && !it.isMock &&
            it.horizontalAccuracyMeters < config.coarseOffsetAccuracyMeters && isWithinStay(anchor, it, config)
    }
    return inside.any { fix -> confirmingStayFix(fix, inside, config) != null }
}

/**
 * Decides whether a CANDIDATE_STAY whose anchor predates the live 30-minute window should be
 * handed off to historical derivation. If the user is still at that same anchor with confirming
 * fixes and no corroborated departure in the same boot session, keep the candidate online so it
 * can be promoted to CONFIRMED_STAY instead of being cut off at [liveStartUtcMillis].
 */
internal fun shouldHandOffStaleCandidate(
    active: StayDetection?,
    anchor: LocationSample?,
    liveStartUtcMillis: Long,
    oldestRetainedContextUtcMillis: Long,
    newBootBoundaryUtcMillis: Long?,
    samplesSinceAnchor: List<LocationSample>,
    config: StayDetectionConfig = StayDetectionConfig(),
): Boolean {
    if (active == null || active.state != StayDetectionState.CANDIDATE_STAY) return false
    if (anchor == null || newBootBoundaryUtcMillis != null) return true
    if (anchor.utcMillis >= liveStartUtcMillis) return false
    if (anchor.utcMillis < oldestRetainedContextUtcMillis) return true
    val evidence = (samplesSinceAnchor + anchor).distinctBy(LocationSample::id)
        .filter { it.utcMillis >= anchor.utcMillis }
    val stillConfirmableInPlace = findStayDeparture(anchor, evidence, config) == null &&
        confirmingStayFix(anchor, evidence, config) != null
    return !stillConfirmableInPlace
}

/**
 * Runs [DefaultOnlineStayDetector.evaluate] and, when the pass creates a brand-new CANDIDATE_STAY
 * (whether from idle, after a prior stay completed, or after a prior candidate was withdrawn),
 * immediately runs a follow-up confirmation pass against the same snapshot. This prevents a
 * delayed departure from leaving a newly created candidate unconfirmed when confirming fixes are
 * already persisted in the snapshot.
 */
internal fun evaluateOnlineStayWithFollowUp(
    detector: DefaultOnlineStayDetector,
    snapshot: StayDetectionSnapshot,
    checkpoint: DetectorCheckpoint?,
    clock: StayClock,
): StayDetectionEvaluation {
    val first = detector.evaluate(snapshot, checkpoint, clock)
    val createdCandidate = first.upserts.lastOrNull()?.takeIf {
        it.state == StayDetectionState.CANDIDATE_STAY && it.id != snapshot.active?.id
    } ?: return first
    val followUp = detector.evaluate(snapshot.copy(active = createdCandidate), null, clock)
    val confirmed = followUp.upserts.singleOrNull()?.takeIf {
        it.id == createdCandidate.id && it.state == StayDetectionState.CONFIRMED_STAY
    } ?: return first
    val advanced = detector.evaluate(snapshot.copy(active = confirmed), null, clock)
    val finalConfirmed = advanced.upserts.singleOrNull()?.takeIf {
        it.id == confirmed.id && it.state == StayDetectionState.CONFIRMED_STAY && advanced.transitions.isEmpty()
    } ?: confirmed
    return StayDetectionEvaluation(
        upserts = first.upserts.filterNot { it.id == createdCandidate.id } + finalConfirmed,
        deleteIds = first.deleteIds + followUp.deleteIds,
        transitions = first.transitions + followUp.transitions,
        needsLocationEvidence = advanced.needsLocationEvidence,
    )
}

/**
 * Endpoint evidence is a lower bound on spatial change, not proof of a route or duration.
 * It has a different purpose from stay anchoring: uncertainty is deducted in full.
 */
internal fun credibleEndpointDistance(
    before: LocationSample, after: LocationSample, config: StayDetectionConfig = StayDetectionConfig(),
): Double? {
    if (!before.isValid() || !after.isValid() || before.isMock || after.isMock ||
        before.horizontalAccuracyMeters > config.maxEvidenceAccuracyMeters ||
        after.horizontalAccuracyMeters > config.maxEvidenceAccuracyMeters ||
        movementBootBoundary(before, after) != null) return null
    return (distanceMeters(before, after) - before.horizontalAccuracyMeters - after.horizontalAccuracyMeters)
        .takeIf { it > config.stayRadiusMeters }
}

internal data class StayDeparture(
    val lastInside: LocationSample,
    val firstOutside: LocationSample,
    val reason: String,
)

internal data class CorrelatedOffsetReturn(
    val originalInside: LocationSample,
    val correlatedAtUtcMillis: Long,
    val returnedInside: LocationSample,
)

internal data class StayDepartureAssessment(
    val departure: StayDeparture?,
    val offsetReturns: List<CorrelatedOffsetReturn>,
)

/** An inside fix resets suspicion. Activity never supplies an outside fix. */
internal fun findStayDeparture(
    anchor: LocationSample,
    samples: List<LocationSample>,
    config: StayDetectionConfig = StayDetectionConfig(),
): StayDeparture? = assessStayDeparture(anchor, samples, config).departure

internal fun assessStayDeparture(
    anchor: LocationSample,
    samples: List<LocationSample>,
    config: StayDetectionConfig = StayDetectionConfig(),
): StayDepartureAssessment {
    fun effectiveDistance(a: LocationSample, b: LocationSample) = stayDistance(a, b, config)
    var lastInside = anchor
    var firstOutside: LocationSample? = null
    var previousOutside: LocationSample? = null
    var correlatedOutside: LocationSample? = null
    val offsetReturns = mutableListOf<CorrelatedOffsetReturn>()
    val ordered = arbitrateLocationEvidence(samples, config).asSequence().filter {
        it.utcMillis > anchor.utcMillis && it.isValid() && !it.isMock &&
            it.horizontalAccuracyMeters <= config.maxEvidenceAccuracyMeters
    }.sortedWith(compareBy(LocationSample::utcMillis, LocationSample::elapsedRealtimeNanos, LocationSample::id))
    for (sample in ordered) {
        if (effectiveDistance(anchor, sample) <= config.stayRadiusMeters) {
            val offset = correlatedOutside
            if (offset != null && sample.utcMillis - offset.utcMillis in 1..config.offsetReturnWindowMillis &&
                movementBootBoundary(offset, sample) == null &&
                sample.horizontalAccuracyMeters < config.coarseOffsetAccuracyMeters &&
                distanceMeters(anchor, sample) <= config.stayRadiusMeters
            ) {
                offsetReturns += CorrelatedOffsetReturn(lastInside, offset.utcMillis, sample)
            }
            lastInside = sample
            correlatedOutside = null
            firstOutside = null
            previousOutside = null
            continue
        }
        val previous = previousOutside
        if (previous == null || sample.elapsedRealtimeNanos < previous.elapsedRealtimeNanos ||
            kotlin.math.abs((sample.utcMillis - previous.utcMillis) -
                (sample.elapsedRealtimeNanos - previous.elapsedRealtimeNanos) / 1_000_000L) > config.bootEpochToleranceMillis
        ) {
            firstOutside = sample
            correlatedOutside = null
        } else if (sample.utcMillis > previous.utcMillis && sample.elapsedRealtimeNanos > previous.elapsedRealtimeNanos) {
            val utcDelta = sample.utcMillis - previous.utcMillis
            val elapsedDelta = sample.elapsedRealtimeNanos - previous.elapsedRealtimeNanos
            // A near-simultaneous repeat can be a second delivery of the same estimate.
            // Keep the earlier outside fix as the reference for later evidence.
            val separation = distanceMeters(previous, sample)
            val sameDelivery = utcDelta <= config.correlatedFixWindowMillis &&
                elapsedDelta <= config.correlatedFixWindowMillis * 1_000_000L &&
                separation <= config.correlatedFixRadiusMeters
            val sameCoarseOffset = separation <= config.coarseOffsetClusterMeters &&
                previous.horizontalAccuracyMeters >= config.coarseOffsetAccuracyMeters &&
                sample.horizontalAccuracyMeters >= config.coarseOffsetAccuracyMeters &&
                shareLocationInputs(previous, sample)
            if (sameDelivery || sameCoarseOffset) {
                if (correlatedOutside == null) correlatedOutside = sample
                continue
            }
            val coLocated = effectiveDistance(previous, sample) <= config.stayRadiusMeters &&
                min(previous.horizontalAccuracyMeters, sample.horizontalAccuracyMeters) < config.coarseOffsetAccuracyMeters
            val progressing = effectiveDistance(anchor, sample) - effectiveDistance(anchor, previous) >
                max(config.stayRadiusMeters, previous.horizontalAccuracyMeters + sample.horizontalAccuracyMeters.toDouble())
            if (coLocated || progressing) return StayDepartureAssessment(
                StayDeparture(lastInside, firstOutside ?: previous, if (coLocated) "outside_pair" else "outward_progress"),
                offsetReturns,
            )
        }
        previousOutside = sample
    }
    return StayDepartureAssessment(null, offsetReturns)
}

private fun shareLocationInputs(first: LocationSample, second: LocationSample): Boolean {
    fun family(sample: LocationSample) = sample.provider?.lowercase() ?: sample.source.name.lowercase()
    val left = family(first)
    val right = family(second)
    return left == right || (left == "network" && right == "fused") || (left == "fused" && right == "network")
}

data class JourneySegment(
    val id: String,
    val startUtcMillis: Long,
    val endUtcMillis: Long,
    val kind: SegmentKind,
    val motionType: MotionType,
    val confidence: Int,
    val distanceMeters: Double,
    val algorithmVersion: Int,
    val revision: Int = 1,
    val inferenceSource: SegmentInferenceSource = SegmentInferenceSource.ALGORITHM,
    val simplifiedRoute: List<GeoPoint> = emptyList(),
    val isOngoing: Boolean = false,
    val episodeId: String? = null,
    val localDate: LocalDate? = null,
    val zoneId: String? = null,
    val derivationItemId: String? = null,
    val minimumDistanceMeters: Double = 0.0,
    val startBoundaryQuality: BoundaryQuality = BoundaryQuality.EXACT,
    val endBoundaryQuality: BoundaryQuality = BoundaryQuality.EXACT,
    val coverageSpans: List<MovementCoverageSpan> = emptyList(),
) {
    init {
        require(endUtcMillis >= startUtcMillis) { "segment $id ends before it starts: $startUtcMillis..$endUtcMillis" }
        require(confidence in 0..100) { "segment $id confidence out of range: $confidence" }
        require(distanceMeters.isFinite() && distanceMeters >= 0.0) { "segment $id invalid distance: $distanceMeters" }
        require(minimumDistanceMeters.isFinite() && minimumDistanceMeters >= 0.0) {
            "segment $id invalid minimum distance: $minimumDistanceMeters"
        }
    }
}

/** An endpoint bracket is not an observed duration, even after a mode-only user correction. */
internal fun JourneySegment.hasOnlyEndpointTiming(): Boolean =
    coverageSpans.isNotEmpty() && coverageSpans.all { it.type == MovementCoverageType.ENDPOINT_INFERRED }

/** Count only time with spatial support; do not put an entire blackout into daily moving time. */
internal fun JourneySegment.spatiallySupportedMovingMillis(): Long {
    if (kind != SegmentKind.MOVEMENT || hasOnlyEndpointTiming()) return 0L
    if (inferenceSource == SegmentInferenceSource.USER_CORRECTION && coverageSpans.isEmpty())
        return (endUtcMillis - startUtcMillis).coerceAtLeast(0L)
    var cursor = startUtcMillis
    var result = 0L
    coverageSpans.filter { it.type == MovementCoverageType.OBSERVED_ROUTE }
        .sortedBy(MovementCoverageSpan::startUtcMillis).forEach { span ->
            val left = max(cursor, max(startUtcMillis, span.startUtcMillis))
            val right = min(endUtcMillis, span.endUtcMillis)
            if (right > left) { result += right - left; cursor = right }
        }
    return result
}

data class StayRegion(
    val segmentId: String,
    val centerLatitude: Double,
    val centerLongitude: Double,
    val radiusMeters: Double,
    val placeName: String? = null,
    val placeMatchState: String = "UNMATCHED",
)

data class CheckInSegmentLink(
    val checkInId: Long,
    val segmentId: String,
    val relation: String,
    val score: Double,
    val confirmed: Boolean = false,
)

data class JourneyCorrection(
    val id: String,
    val segmentId: String,
    val correctedMotionType: MotionType? = null,
    val correctedPlaceName: String? = null,
    val correctedStartUtcMillis: Long? = null,
    val correctedEndUtcMillis: Long? = null,
    val createdAtUtcMillis: Long,
)

data class StayUserEdit(
    val segmentId: String,
    val name: String,
    val arrivalUtcMillis: Long,
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val provider: PlaceProvider = PlaceProvider.MANUAL,
    val address: String? = null,
    val placeId: String? = null,
    val originalUrl: String? = null,
    val canonicalUrl: String? = null,
    val resolutionState: PlaceResolutionState = PlaceResolutionState.MANUAL_CONFIRMATION,
    val stayDurationSeconds: Long? = null,
    val suppressed: Boolean = false,
    val updatedAtUtcMillis: Long = System.currentTimeMillis(),
)

data class DailyJourneySummary(
    val date: LocalDate,
    val zoneId: String,
    val distanceMeters: Double,
    val movingMillis: Long,
    val stayMillis: Long,
    val gapMillis: Long,
    val simplifiedRoute: List<GeoPoint>,
    val algorithmVersion: Int,
    val updatedAtUtcMillis: Long,
)

data class HealthOverlay(
    val id: String,
    val startUtcMillis: Long,
    val endUtcMillis: Long,
    val activeCaloriesKilocalories: Double,
    val sourcePackage: String,
    val sourceRecordId: String? = null,
    val updatedAtUtcMillis: Long,
)

data class LifeTrackingSettings(
    val onboardingSeen: Boolean = false,
    val passiveEnabled: Boolean = false,
    val passivePausedUntilUtcMillis: Long? = null,
    val retentionDays: Int = 30,
    val appMode: AppTrackingMode = AppTrackingMode.MANUAL_CHECK_IN,
)

data class GeoPoint(val latitude: Double, val longitude: Double) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0) { "invalid latitude: $latitude" }
        require(longitude.isFinite() && longitude in -180.0..180.0) { "invalid longitude: $longitude" }
    }
}

data class LocationCapability(
    val available: Boolean,
    val precise: Boolean,
    val background: Boolean,
    val providerName: String,
    val reason: String? = null,
)

data class TrackingPolicyConfig(
    val version: Int = 2,
    val activeIntervalMillis: Long = 10_000L,
    val activeMinIntervalMillis: Long = 5_000L,
    val activeMinDistanceMeters: Float = 5f,
    val passiveStillIntervalMillis: Long = 15 * 60_000L,
    val passiveWalkingIntervalMillis: Long = 30_000L,
    val passiveRunningIntervalMillis: Long = 15_000L,
    val passiveBicycleIntervalMillis: Long = 10_000L,
    val passiveVehicleIntervalMillis: Long = 15_000L,
    val passiveUnknownIntervalMillis: Long = 2 * 60_000L,
)

data class SegmentationConfig(
    val algorithmVersion: Int = JOURNEY_ALGORITHM_VERSION,
    val maxAcceptedAccuracyMeters: Float = 300f,
    val maxReasonableSpeedMetersPerSecond: Double = 70.0,
    val stationaryConfidenceThreshold: Int = 60,
    val activityEvidenceMaxAgeMillis: Long = 20 * 60_000L,
    val accuracyNoiseMultiplier: Double = 1.0,
    val maxUncorroboratedJumpMeters: Double = 250.0,
    val gapThresholdMillis: Long = 5 * 60_000L,
    val ongoingStayThresholdMillis: Long = 5 * 60_000L,
    val stationarySparseGapAllowanceMillis: Long = 15 * 60_000L,
    val stayRadiusMeters: Double = 80.0,
    val minimumStayMillis: Long = 5 * 60_000L,
    val checkInTimeToleranceMillis: Long = 5 * 60_000L,
    val checkInDistanceMeters: Double = 100.0,
    val routeSimplificationToleranceMeters: Double = 8.0,
)

data class SamplingPolicy(
    val intervalMillis: Long,
    val minIntervalMillis: Long,
    val minDistanceMeters: Float,
    val highAccuracy: Boolean,
)

interface ActivityProvider {
    val name: String
    fun isAvailable(): Boolean
}

interface LocationProvider {
    val name: String
    fun capability(): LocationCapability
}

interface TrackingPolicyEngine {
    fun policy(mode: RecordingMode, motionType: MotionType, capability: LocationCapability): SamplingPolicy
}

interface JourneySegmenter {
    fun segment(
        samples: List<LocationSample>,
        observations: List<ActivityObservation>,
        config: SegmentationConfig = SegmentationConfig(),
        evaluationUtcMillis: Long = samples.maxOfOrNull(LocationSample::utcMillis) ?: 0L,
        evaluationElapsedRealtimeNanos: Long? = null,
    ): List<JourneySegment>
}

interface EventFusionEngine {
    fun linkCheckIns(
        checkIns: List<TrackPoint>,
        segments: List<JourneySegment>,
        stays: Map<String, StayRegion>,
        config: SegmentationConfig = SegmentationConfig(),
    ): List<CheckInSegmentLink>
}

interface TimelineRepository {
    fun segmentsForDay(date: LocalDate, zoneId: ZoneId = ZoneId.systemDefault()): List<JourneySegment>
}

interface HealthOverlayProvider {
    suspend fun readActiveCalories(startUtcMillis: Long, endUtcMillis: Long): List<HealthOverlay>
}

class DefaultTrackingPolicyEngine(
    private val config: TrackingPolicyConfig = TrackingPolicyConfig(),
) : TrackingPolicyEngine {
    override fun policy(
        mode: RecordingMode,
        motionType: MotionType,
        capability: LocationCapability,
    ): SamplingPolicy {
        if (!capability.available) return SamplingPolicy(Long.MAX_VALUE, Long.MAX_VALUE, Float.MAX_VALUE, false)
        if (mode == RecordingMode.ACTIVE) return SamplingPolicy(
            intervalMillis = config.activeIntervalMillis,
            minIntervalMillis = config.activeMinIntervalMillis,
            minDistanceMeters = config.activeMinDistanceMeters,
            highAccuracy = capability.precise,
        )
        val interval = when (motionType) {
            MotionType.STILL -> config.passiveStillIntervalMillis
            MotionType.WALKING -> config.passiveWalkingIntervalMillis
            MotionType.RUNNING -> config.passiveRunningIntervalMillis
            MotionType.BICYCLE -> config.passiveBicycleIntervalMillis
            MotionType.VEHICLE -> config.passiveVehicleIntervalMillis
            MotionType.UNKNOWN -> config.passiveUnknownIntervalMillis
        }
        val distance = when (motionType) {
            MotionType.STILL -> 0f
            MotionType.WALKING, MotionType.RUNNING -> 20f
            MotionType.BICYCLE -> 30f
            MotionType.VEHICLE -> 75f
            MotionType.UNKNOWN -> 50f
        }
        val moving = motionType in setOf(
            MotionType.WALKING,
            MotionType.RUNNING,
            MotionType.BICYCLE,
            MotionType.VEHICLE,
        )
        return SamplingPolicy(interval, max(5_000L, interval / 2), distance, capability.precise && moving)
    }
}

/** Builds one or more evidence-backed movement legs after a completed stay. */
class DefaultMovementSegmentBuilder(
    private val config: MovementSegmentationConfig = MovementSegmentationConfig(),
    private val preprocessor: MovementEvidencePreprocessor = MovementEvidencePreprocessor(config),
    private val windower: MovementWindower = MovementWindower(config),
    private val decoder: MovementModeDecoder = MovementModeDecoder(config),
    private val assembler: MovementLegAssembler = MovementLegAssembler(config),
) {
    fun build(
        completedStay: StayDetection,
        nextStay: StayDetection?,
        samples: List<LocationSample>,
        observations: List<ActivityObservation>,
        evaluationUtcMillis: Long,
        protectedRanges: List<LongRange> = emptyList(),
        bootEvents: List<Long> = emptyList(),
    ): List<JourneySegment> {
        require(completedStay.state == StayDetectionState.COMPLETED_STAY) {
            "movement origin ${completedStay.id} must be completed, was ${completedStay.state}"
        }
        val start = completedStay.completedAtUtcMillis ?: completedStay.lastInsideUtcMillis
        val completedAtNextStay = nextStay
            ?.takeUnless { it.state == StayDetectionState.CANDIDATE_STAY }
            ?.let { resolvedStayStartUtc(it, observations) }
        val completed = completedAtNextStay != null
        val end = completedAtNextStay ?: evaluationUtcMillis
        if (end <= start) return emptyList()
        return buildInterval(start, end, samples, observations, completedStay.revision, !completed,
            protectedRanges, bootEvents)
    }

    internal fun buildInterval(
        start: Long, end: Long, samples: List<LocationSample>, observations: List<ActivityObservation>,
        revision: Int = 1, ongoing: Boolean = false, protectedRanges: List<LongRange> = emptyList(),
        bootEvents: List<Long> = emptyList(),
    ): List<JourneySegment> {
        if (end <= start) return emptyList()
        val points = preprocessor.preprocess(samples.filter { it.utcMillis in start..end })
        val measuredBoundaries = points.zipWithNext().mapNotNull { (left, right) ->
            movementBootBoundary(left.sample, right.sample)
        }
        val bootBoundaries = (bootEvents + measuredBoundaries).filter { it > start && it < end }.distinct().sorted()
        return (listOf(start) + bootBoundaries + end).zipWithNext().flatMap { (left, right) ->
            val intervalPoints = points.filter { it.sample.utcMillis >= left &&
                (it.sample.utcMillis < right || right == end && it.sample.utcMillis == right)
            }.mapIndexed { index, point ->
                if (index == 0 && left != start) MovementEvidencePoint(point.sample) else point
            }
            val intervalObservations = observations.filter { it.utcMillis < right &&
                (left == start || it.utcMillis >= left)
            }
            val assembled = assembler.assemble(
                decoded = decoder.decode(windower.window(intervalPoints, intervalObservations, left, right)),
                points = intervalPoints,
                revision = revision,
                ongoing = ongoing && right == end,
                protectedRanges = protectedRanges,
            )
            UnlocatedMovementResolver(config).resolve(intervalPoints, intervalObservations, left, right, assembled)
        }
    }
}

class DefaultJourneySegmenter : JourneySegmenter {
    override fun segment(
        samples: List<LocationSample>,
        observations: List<ActivityObservation>,
        config: SegmentationConfig,
        evaluationUtcMillis: Long,
        evaluationElapsedRealtimeNanos: Long?,
    ): List<JourneySegment> {
        val ordered = filterSamples(samples, observations, config)
        if (ordered.isEmpty()) return emptyList()
        val result = mutableListOf<JourneySegment>()
        var chunkStart = 0
        for (index in 1..ordered.size) {
            val atEnd = index == ordered.size
            val isGap = !atEnd &&
                ordered[index].utcMillis - ordered[index - 1].utcMillis > config.gapThresholdMillis &&
                !isExpectedStationarySparsePair(ordered[index - 1], ordered[index], config)
            if (atEnd || isGap) {
                result += segmentChunk(
                    samples = ordered.subList(chunkStart, index),
                    observations = observations,
                    config = config,
                    evaluationUtcMillis = evaluationUtcMillis,
                    evaluationElapsedRealtimeNanos = evaluationElapsedRealtimeNanos,
                    allowOngoing = atEnd,
                )
                if (isGap) {
                    result += JourneySegment(
                        id = segmentId("gap", ordered[index - 1].utcMillis, ordered[index].utcMillis),
                        startUtcMillis = ordered[index - 1].utcMillis,
                        endUtcMillis = ordered[index].utcMillis,
                        kind = SegmentKind.GAP,
                        motionType = MotionType.UNKNOWN,
                        confidence = 0,
                        distanceMeters = 0.0,
                        algorithmVersion = config.algorithmVersion,
                    )
                }
                chunkStart = index
            }
        }
        return result.sortedBy(JourneySegment::startUtcMillis)
    }

    private fun filterSamples(
        samples: List<LocationSample>,
        observations: List<ActivityObservation>,
        config: SegmentationConfig,
    ): List<LocationSample> {
        val ordered = samples.asSequence()
            .filter(LocationSample::isValid)
            .filter { it.horizontalAccuracyMeters <= config.maxAcceptedAccuracyMeters }
            .distinctBy { Triple(it.utcMillis, it.latitude, it.longitude) }
            .sortedBy(LocationSample::utcMillis)
            .toList()
        if (ordered.size < 2) return ordered
        val accepted = mutableListOf<LocationSample>()
        var stationaryAnchor: LocationSample? = null
        ordered.forEachIndexed { index, rawCandidate ->
            val stationary = motionEvidenceAt(rawCandidate.utcMillis, observations, config)?.type == MotionType.STILL
            val candidate = if (stationary) {
                val anchor = stationaryAnchor ?: accepted.lastOrNull() ?: rawCandidate
                stationaryAnchor = anchor
                rawCandidate.copy(latitude = anchor.latitude, longitude = anchor.longitude)
            } else {
                stationaryAnchor = null
                rawCandidate
            }
            if (index == 0 || accepted.isEmpty()) {
                accepted += candidate
                return@forEachIndexed
            }
            val previous = accepted.last()
            val seconds = (candidate.utcMillis - previous.utcMillis) / 1000.0
            val stepDistance = distanceMeters(previous, candidate)
            val speed = if (seconds > 0.0) stepDistance / seconds else Double.MAX_VALUE
            val accuracyCanExplainJump = previous.horizontalAccuracyMeters + candidate.horizontalAccuracyMeters >=
                stepDistance
            if (speed <= config.maxReasonableSpeedMetersPerSecond || accuracyCanExplainJump || stationary) {
                accepted += candidate
            }
        }
        return accepted
    }

    private fun segmentChunk(
        samples: List<LocationSample>,
        observations: List<ActivityObservation>,
        config: SegmentationConfig,
        evaluationUtcMillis: Long,
        evaluationElapsedRealtimeNanos: Long?,
        allowOngoing: Boolean,
    ): List<JourneySegment> {
        if (samples.isEmpty()) return emptyList()
        if (samples.size == 1) {
            val anchor = samples.single()
            val evidenceEnd = min(
                evaluationUtcMillis,
                anchor.utcMillis + config.stationarySparseGapAllowanceMillis,
            )
            val eligible = elapsedSinceAnchorMillis(
                anchor,
                evidenceEnd,
                evaluationElapsedRealtimeNanos,
            ) >= config.ongoingStayThresholdMillis
            val hasStillEvidence = observations.any {
                it.utcMillis in anchor.utcMillis..evidenceEnd &&
                    it.type == MotionType.STILL && it.confidence >= config.stationaryConfidenceThreshold
            }
            if (!hasStillEvidence || !eligible) return emptyList()
            val ongoing = allowOngoing && evaluationUtcMillis <= evidenceEnd &&
                evaluationUtcMillis - anchor.utcMillis <= config.stationarySparseGapAllowanceMillis
            return listOf(staySegment(listOf(anchor), config, evidenceEnd, ongoing, confidence = 85))
        }
        val result = mutableListOf<JourneySegment>()
        var movementStart = 0
        var index = 0
        while (index < samples.lastIndex) {
            val anchor = samples[index]
            var end = index
            while (end + 1 < samples.size && isAccuracyAwareStationaryPair(anchor, samples[end + 1], config)) end++
            val duration = samples[end].utcMillis - anchor.utcMillis
            if (end > index && duration >= config.minimumStayMillis) {
                if (movementStart < index) result += movementSegment(samples.subList(movementStart, index + 1), observations, config)
                val staySamples = samples.subList(index, end + 1)
                val ongoing = allowOngoing && end == samples.lastIndex &&
                    evaluationUtcMillis - samples[end].utcMillis <= config.stationarySparseGapAllowanceMillis &&
                    elapsedSinceAnchorMillis(anchor, evaluationUtcMillis, evaluationElapsedRealtimeNanos) >=
                        config.ongoingStayThresholdMillis
                result += staySegment(
                    staySamples,
                    config,
                    endUtcMillis = if (ongoing) evaluationUtcMillis else staySamples.last().utcMillis,
                    isOngoing = ongoing,
                    confidence = if (hasStationaryObservation(anchor.utcMillis, evaluationUtcMillis, observations, config)) 85 else 75,
                )
                index = end + 1
                movementStart = index
            } else index++
        }
        if (movementStart < samples.size) result += movementSegment(samples.subList(movementStart, samples.size), observations, config)
        return result.filterNot { it.kind == SegmentKind.MOVEMENT && it.startUtcMillis == it.endUtcMillis && result.size > 1 }
    }

    private fun staySegment(
        samples: List<LocationSample>,
        config: SegmentationConfig,
        endUtcMillis: Long,
        isOngoing: Boolean,
        confidence: Int,
    ): JourneySegment {
        val center = GeoPoint(samples.map { it.latitude }.average(), samples.map { it.longitude }.average())
        return JourneySegment(
            id = segmentId("stay", samples.first().utcMillis, samples.first().utcMillis),
            startUtcMillis = samples.first().utcMillis,
            endUtcMillis = endUtcMillis.coerceAtLeast(samples.first().utcMillis),
            kind = SegmentKind.STAY,
            motionType = MotionType.STILL,
            confidence = confidence,
            distanceMeters = 0.0,
            algorithmVersion = config.algorithmVersion,
            simplifiedRoute = listOf(center),
            isOngoing = isOngoing,
        )
    }

    private fun elapsedSinceAnchorMillis(
        anchor: LocationSample,
        evaluationUtcMillis: Long,
        evaluationElapsedRealtimeNanos: Long?,
    ): Long {
        if (evaluationElapsedRealtimeNanos != null && anchor.elapsedRealtimeNanos > 0L) {
            if (evaluationElapsedRealtimeNanos < anchor.elapsedRealtimeNanos) return -1L
            return (evaluationElapsedRealtimeNanos - anchor.elapsedRealtimeNanos) / 1_000_000L
        }
        return evaluationUtcMillis - anchor.utcMillis
    }

    private fun isExpectedStationarySparsePair(
        first: LocationSample,
        second: LocationSample,
        config: SegmentationConfig,
    ): Boolean {
        val interval = second.utcMillis - first.utcMillis
        if (interval !in 0..config.stationarySparseGapAllowanceMillis) return false
        return isAccuracyAwareStationaryPair(first, second, config)
    }

    private fun isAccuracyAwareStationaryPair(
        first: LocationSample,
        second: LocationSample,
        config: SegmentationConfig,
    ): Boolean {
        val noiseRadius = config.accuracyNoiseMultiplier * sqrt(
            first.horizontalAccuracyMeters.toDouble().let { it * it } +
                second.horizontalAccuracyMeters.toDouble().let { it * it },
        )
        val threshold = max(config.stayRadiusMeters, min(config.stayRadiusMeters * 2.0, noiseRadius))
        return distanceMeters(first, second) <= threshold
    }

    private fun hasStationaryObservation(
        startUtcMillis: Long,
        endUtcMillis: Long,
        observations: List<ActivityObservation>,
        config: SegmentationConfig,
    ): Boolean = observations.any {
        it.utcMillis in startUtcMillis..endUtcMillis &&
            it.type == MotionType.STILL && it.confidence >= config.stationaryConfidenceThreshold
    }

    private fun movementSegment(
        samples: List<LocationSample>,
        observations: List<ActivityObservation>,
        config: SegmentationConfig,
    ): JourneySegment {
        val start = samples.first().utcMillis
        val end = samples.last().utcMillis
        val trustedSamples = trustedRouteSamples(samples, config)
        val route = trustedSamples.map { GeoPoint(it.latitude, it.longitude) }
        val distance = trustedSamples.zipWithNext().sumOf { (a, b) ->
            trustedStepDistance(a, b, observations, config)
        }
        val relevant = observations.filter { it.utcMillis in start..end && it.confidence > 0 }
        val best = relevant.groupBy(ActivityObservation::type)
            .maxByOrNull { (_, values) -> values.sumOf(ActivityObservation::confidence) }
        val durationSeconds = ((end - start) / 1000.0).coerceAtLeast(1.0)
        val inferred = best?.key ?: SpeedActivityClassifier.classify((distance / durationSeconds).toFloat())
        val confidence = best?.value?.map(ActivityObservation::confidence)?.average()?.toInt()
            ?: SpeedActivityClassifier.confidence((distance / durationSeconds).toFloat())
        return JourneySegment(
            id = segmentId("move", start, end),
            startUtcMillis = start,
            endUtcMillis = end,
            kind = SegmentKind.MOVEMENT,
            motionType = inferred,
            confidence = confidence.coerceIn(0, 100),
            distanceMeters = distance,
            algorithmVersion = config.algorithmVersion,
            simplifiedRoute = simplifyRoute(route, config.routeSimplificationToleranceMeters),
        )
    }

    private fun trustedRouteSamples(
        samples: List<LocationSample>,
        config: SegmentationConfig,
    ): List<LocationSample> {
        if (samples.size < 2) return samples
        val result = mutableListOf(samples.first())
        samples.drop(1).forEach { candidate ->
            val previous = result.last()
            val rawDistance = distanceMeters(previous, candidate)
            if (rawDistance <= config.maxUncorroboratedJumpMeters ||
                hasKinematicDisplacementEvidence(previous, candidate, rawDistance, config)
            ) result += candidate
        }
        return result
    }

    private fun trustedStepDistance(
        first: LocationSample,
        second: LocationSample,
        observations: List<ActivityObservation>,
        config: SegmentationConfig,
    ): Double {
        val rawDistance = distanceMeters(first, second)
        val evidence = motionEvidenceAt(second.utcMillis, observations, config)
        if (evidence?.type == MotionType.STILL && evidence.confidence >= config.stationaryConfidenceThreshold) return 0.0
        if (rawDistance > config.maxUncorroboratedJumpMeters &&
            !hasKinematicDisplacementEvidence(first, second, rawDistance, config)
        ) return 0.0
        val movingEvidence = hasMovingEvidence(first, second, observations, config)
        if (!movingEvidence) {
            val noiseRadius = config.accuracyNoiseMultiplier * sqrt(
                first.horizontalAccuracyMeters.toDouble().let { it * it } +
                    second.horizontalAccuracyMeters.toDouble().let { it * it },
            )
            if (rawDistance <= noiseRadius) return 0.0
        }
        return rawDistance
    }

    private fun hasKinematicDisplacementEvidence(
        first: LocationSample,
        second: LocationSample,
        rawDistance: Double,
        config: SegmentationConfig,
    ): Boolean {
        val seconds = (second.utcMillis - first.utcMillis) / 1000.0
        if (seconds <= 0.0 || seconds > config.gapThresholdMillis / 1000.0) return false
        val reported = listOfNotNull(first.speedMetersPerSecond, second.speedMetersPerSecond)
            .filter { it >= 0.5f }
        if (reported.isEmpty()) return false
        val reportedSpeed = reported.map(Float::toDouble).average()
        val impliedSpeed = rawDistance / seconds
        return impliedSpeed <= config.maxReasonableSpeedMetersPerSecond &&
            kotlin.math.abs(impliedSpeed - reportedSpeed) <= max(3.0, reportedSpeed * 2.0)
    }

    private fun hasMovingEvidence(
        first: LocationSample,
        second: LocationSample,
        observations: List<ActivityObservation>,
        config: SegmentationConfig,
    ): Boolean {
        val motion = motionEvidenceAt(second.utcMillis, observations, config)?.type
        if (motion in setOf(MotionType.WALKING, MotionType.RUNNING, MotionType.BICYCLE, MotionType.VEHICLE)) return true
        return listOfNotNull(first.speedMetersPerSecond, second.speedMetersPerSecond).any { it >= 0.5f }
    }

    private fun motionEvidenceAt(
        utcMillis: Long,
        observations: List<ActivityObservation>,
        config: SegmentationConfig,
    ): ActivityObservation? {
        val latest = observations.asSequence()
            .filter { it.utcMillis <= utcMillis && utcMillis - it.utcMillis <= config.activityEvidenceMaxAgeMillis }
            .maxWithOrNull(compareBy<ActivityObservation> { it.utcMillis }.thenBy { it.elapsedRealtimeNanos })
        return latest?.takeUnless {
            it.type == MotionType.STILL && it.confidence < config.stationaryConfidenceThreshold
        }
    }
}

class DefaultEventFusionEngine : EventFusionEngine {
    override fun linkCheckIns(
        checkIns: List<TrackPoint>,
        segments: List<JourneySegment>,
        stays: Map<String, StayRegion>,
        config: SegmentationConfig,
    ): List<CheckInSegmentLink> = checkIns.mapNotNull { checkIn ->
        val candidates = segments.asSequence()
            .filter { it.kind == SegmentKind.STAY }
            .mapNotNull { segment -> stays[segment.id]?.let { segment to it } }
            .filter { (segment, _) -> checkIn.time in
                (segment.startUtcMillis - config.checkInTimeToleranceMillis)..
                    (segment.endUtcMillis + config.checkInTimeToleranceMillis) }
            .map { (segment, stay) ->
                val distance = distanceMeters(
                    GeoPoint(checkIn.lat, checkIn.lon),
                    GeoPoint(stay.centerLatitude, stay.centerLongitude),
                )
                val threshold = max(config.checkInDistanceMeters, stay.radiusMeters + checkIn.accuracy)
                Triple(segment, stay, if (distance <= threshold) 1.0 - distance / threshold else -1.0)
            }
            .filter { it.third >= 0.0 }
            .sortedByDescending { it.third }
            .toList()
        val best = candidates.firstOrNull() ?: return@mapNotNull null
        val ambiguous = candidates.getOrNull(1)?.let { best.third - it.third < 0.12 } == true
        CheckInSegmentLink(checkIn.id, best.first.id, if (ambiguous) "CANDIDATE" else "OVERLAPS", best.third, false)
    }
}

object SpeedActivityClassifier {
    fun classify(speedMetersPerSecond: Float?): MotionType = when {
        speedMetersPerSecond == null || !speedMetersPerSecond.isFinite() -> MotionType.UNKNOWN
        speedMetersPerSecond < 0.35f -> MotionType.UNKNOWN
        speedMetersPerSecond < 2.2f -> MotionType.WALKING
        speedMetersPerSecond < 4.5f -> MotionType.RUNNING
        speedMetersPerSecond < 9.0f -> MotionType.BICYCLE
        else -> MotionType.VEHICLE
    }

    fun confidence(speedMetersPerSecond: Float?): Int = when (classify(speedMetersPerSecond)) {
        MotionType.UNKNOWN -> 0
        else -> 45
    }
}

fun distanceMeters(a: LocationSample, b: LocationSample): Double =
    distanceMeters(GeoPoint(a.latitude, a.longitude), GeoPoint(b.latitude, b.longitude))

fun distanceMeters(a: GeoPoint, b: GeoPoint): Double {
    val radius = 6_371_000.0
    val lat1 = a.latitude * PI / 180.0
    val lat2 = b.latitude * PI / 180.0
    val dLat = (b.latitude - a.latitude) * PI / 180.0
    val dLon = (b.longitude - a.longitude) * PI / 180.0
    val h = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
    return 2 * radius * asin(min(1.0, sqrt(h)))
}

fun simplifyRoute(points: List<GeoPoint>, toleranceMeters: Double): List<GeoPoint> {
    if (points.size <= 2 || toleranceMeters <= 0.0) return points
    var maxDistance = 0.0
    var index = 0
    for (candidate in 1 until points.lastIndex) {
        val distance = perpendicularDistanceMeters(points[candidate], points.first(), points.last())
        if (distance > maxDistance) {
            maxDistance = distance
            index = candidate
        }
    }
    if (maxDistance <= toleranceMeters) return listOf(points.first(), points.last())
    val left = simplifyRoute(points.subList(0, index + 1), toleranceMeters)
    val right = simplifyRoute(points.subList(index, points.size), toleranceMeters)
    return left.dropLast(1) + right
}

private fun perpendicularDistanceMeters(point: GeoPoint, start: GeoPoint, end: GeoPoint): Double {
    if (start == end) return distanceMeters(point, start)
    val referenceLatitude = (start.latitude + end.latitude + point.latitude) / 3.0
    val metersPerLongitudeDegree = 111_320.0 * cos(referenceLatitude * PI / 180.0)
    val px = (point.longitude - start.longitude) * metersPerLongitudeDegree
    val py = (point.latitude - start.latitude) * 110_540.0
    val ex = (end.longitude - start.longitude) * metersPerLongitudeDegree
    val ey = (end.latitude - start.latitude) * 110_540.0
    val t = ((px * ex + py * ey) / (ex * ex + ey * ey)).coerceIn(0.0, 1.0)
    val dx = px - ex * t
    val dy = py - ey * t
    return sqrt(dx * dx + dy * dy)
}

fun JourneySegment.localDate(zoneId: ZoneId = ZoneId.systemDefault()): LocalDate =
    Instant.ofEpochMilli(startUtcMillis).atZone(zoneId).toLocalDate()

private fun segmentId(prefix: String, start: Long, end: Long): String = "$prefix-$start-$end"
