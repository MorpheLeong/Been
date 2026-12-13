package com.bugchecking.app

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Infers a boot boundary from two measurements with comparable clocks. */
internal fun movementBootBoundary(before: LocationSample, after: LocationSample): Long? {
    if (after.utcMillis <= before.utcMillis || before.elapsedRealtimeNanos <= 0L ||
        after.elapsedRealtimeNanos <= 0L
    ) return null
    val beforeEpoch = before.utcMillis - before.elapsedRealtimeNanos / 1_000_000L
    val afterEpoch = after.utcMillis - after.elapsedRealtimeNanos / 1_000_000L
    if (after.elapsedRealtimeNanos >= before.elapsedRealtimeNanos &&
        abs(afterEpoch - beforeEpoch) <= StayDetectionConfig().bootEpochToleranceMillis
    ) return null
    return afterEpoch.takeIf { it in (before.utcMillis + 1)..after.utcMillis } ?: before.utcMillis + 1
}

data class MovementSegmentationConfig(
    val algorithmVersion: Int = JOURNEY_ALGORITHM_VERSION,
    val maxAccuracyMeters: Float = 100f,
    val gapResetMillis: Long = 5 * 60_000L,
    val baseWindowMillis: Long = 90_000L,
    val windowStepMillis: Long = 45_000L,
    val maxWindowMillis: Long = 5 * 60_000L,
    val pauseBridgeMillis: Long = 2 * 60_000L,
    val minimumLegMillis: Long = 60_000L,
    val maxReasonableSpeedMetersPerSecond: Double = 55.0,
    val maxNoiseAllowanceMeters: Double = 50.0,
    val activityConfidenceThreshold: Int = 60,
    val activityEvidenceMaxAgeMillis: Long = 5 * 60_000L,
    val primaryActivityProtectionMillis: Long = 2 * 60_000L,
)

data class MovementEvidencePoint(
    val sample: LocationSample,
    val effectiveDistanceFromPreviousMeters: Double? = null,
    val speedMetersPerSecond: Double? = null,
    val speedValid: Boolean = false,
)

data class MovementWindow(
    val startUtcMillis: Long,
    val endUtcMillis: Long,
    val pointIds: List<Long>,
    val speedP50MetersPerSecond: Double?,
    val speedP85MetersPerSecond: Double?,
    val effectiveDistanceMeters: Double,
    val activityType: MotionType?,
    val activityConfidence: Int,
    val sparse: Boolean,
    val chainId: Long = 0L,
)

data class DecodedMovementWindow(
    val window: MovementWindow,
    val motionType: MotionType,
    val confidence: Int,
)

internal fun resolvedStayStartUtc(
    detection: StayDetection,
    observations: List<ActivityObservation>,
    maximumSearchMillis: Long = 20 * 60_000L,
): Long {
    val stayEndCeiling = when {
        detection.completedAtUtcMillis != null -> detection.completedAtUtcMillis
        detection.state == StayDetectionState.COMPLETED_STAY -> detection.lastInsideUtcMillis
        else -> Long.MAX_VALUE
    }
    val searchEndUtcMillis = min(detection.startedAtUtcMillis + maximumSearchMillis, stayEndCeiling)
    if (searchEndUtcMillis < detection.startedAtUtcMillis) return detection.startedAtUtcMillis
    return observations.asSequence()
        .filter { it.type == MotionType.STILL && it.confidence >= 60 }
        .filter { it.utcMillis in detection.startedAtUtcMillis..searchEndUtcMillis }
        .minByOrNull(ActivityObservation::utcMillis)
        ?.utcMillis
        ?: detection.startedAtUtcMillis
}

/** Cleans immutable location facts before they participate in movement inference. */
class MovementEvidencePreprocessor(
    private val config: MovementSegmentationConfig = MovementSegmentationConfig(),
) {
    fun preprocess(samples: List<LocationSample>): List<MovementEvidencePoint> {
        val ordered = arbitrateLocationEvidence(samples).asSequence()
            .filter { it.isValid() && !it.isMock && it.horizontalAccuracyMeters <= config.maxAccuracyMeters }
            .distinctBy { if (it.id > 0L) "id:${it.id}" else "${it.utcMillis}:${it.latitude}:${it.longitude}" }
            .sortedWith(compareBy<LocationSample> { it.utcMillis }.thenBy { it.elapsedRealtimeNanos })
            .toList()
        if (ordered.isEmpty()) return emptyList()

        var previous: LocationSample? = null
        var previousValidSpeed: Double? = null
        return ordered.map { sample ->
            val prior = previous
            previous = sample
            if (prior == null) return@map MovementEvidencePoint(sample)
            val dtMillis = sample.utcMillis - prior.utcMillis
            if (dtMillis <= 0L || dtMillis > config.gapResetMillis || movementBootBoundary(prior, sample) != null) {
                previousValidSpeed = null
                return@map MovementEvidencePoint(sample)
            }
            val rawDistance = distanceMeters(prior, sample)
            val noiseAllowance = min(
                config.maxNoiseAllowanceMeters,
                sqrt(prior.horizontalAccuracyMeters.toDouble().let { it * it } +
                    sample.horizontalAccuracyMeters.toDouble().let { it * it }),
            )
            val effectiveDistance = max(0.0, rawDistance - noiseAllowance)
            val derived = effectiveDistance / (dtMillis / 1000.0)
            val stored = sample.speedMetersPerSecond?.toDouble()?.takeIf { it >= 0.0 }
            val speed = when {
                stored == 0.0 && effectiveDistance > max(sample.horizontalAccuracyMeters.toDouble(), 50.0) -> derived
                stored != null -> stored
                else -> derived
            }
            val acceleration = previousValidSpeed?.let { abs(speed - it) / (dtMillis / 1000.0) }
            val speedValid = speed <= config.maxReasonableSpeedMetersPerSecond &&
                (acceleration == null || acceleration <= 12.0)
            val displacementValid = derived <= config.maxReasonableSpeedMetersPerSecond
            if (speedValid) previousValidSpeed = speed
            MovementEvidencePoint(
                sample = sample,
                effectiveDistanceFromPreviousMeters = effectiveDistance.takeIf { displacementValid },
                speedMetersPerSecond = speed.takeIf { speedValid },
                speedValid = speedValid,
            )
        }
    }
}

/** Creates overlapping adaptive windows; gaps remain explicit chain boundaries. */
class MovementWindower(
    private val config: MovementSegmentationConfig = MovementSegmentationConfig(),
) {
    fun window(
        points: List<MovementEvidencePoint>,
        observations: List<ActivityObservation>,
        startUtcMillis: Long,
        endUtcMillis: Long,
    ): List<MovementWindow> {
        if (endUtcMillis <= startUtcMillis) return emptyList()
        val relevantPoints = points.filter { it.sample.utcMillis in startUtcMillis..endUtcMillis }
            .sortedWith(compareBy<MovementEvidencePoint> { it.sample.utcMillis }.thenBy { it.sample.id })
        val relevantObservations = observations.sortedWith(compareBy(ActivityObservation::utcMillis, ActivityObservation::id))
        val chains = mutableListOf<MutableList<MovementEvidencePoint>>()
        relevantPoints.forEach { point ->
            val previous = chains.lastOrNull()?.lastOrNull()
            if (previous == null || point.effectiveDistanceFromPreviousMeters == null ||
                point.sample.utcMillis - previous.sample.utcMillis > config.gapResetMillis ||
                movementBootBoundary(previous.sample, point.sample) != null
            ) chains += mutableListOf(point) else chains.last() += point
        }
        return chains.flatMap { chain ->
            if (chain.size < 2) return@flatMap emptyList()
            val first = chain.first().sample.utcMillis
            val last = chain.last().sample.utcMillis
            if (last <= first) return@flatMap emptyList()
            val edges = chain.zipWithNext()
            val windows = mutableListOf<MovementWindow>()
            var cursor = first
            while (cursor < last) {
                val localDeltas = edges.map { it.second.sample.utcMillis - it.first.sample.utcMillis }
                    .filter { it in 1..config.gapResetMillis }.sorted()
                val adaptive = max(config.baseWindowMillis,
                    (localDeltas.getOrNull(localDeltas.size / 2) ?: 0L) * 3).coerceAtMost(config.maxWindowMillis)
                val end = min(last, cursor + adaptive)
                val members = chain.filter { it.sample.utcMillis in cursor..end }
                val support = edges.filter { (left, right) ->
                    left.sample.utcMillis < end && right.sample.utcMillis > cursor
                }
                val speeds = support.mapNotNull { it.second.speedMetersPerSecond }.sorted()
                // Interpolate only inside a validated, bounded measurement edge.
                // Missing chains never acquire windows through activity observations.
                val distance = support.sumOf { (left, right) ->
                    val overlap = (min(end, right.sample.utcMillis) - max(cursor, left.sample.utcMillis)).coerceAtLeast(0L)
                    (right.effectiveDistanceFromPreviousMeters ?: 0.0) * overlap /
                        (right.sample.utcMillis - left.sample.utcMillis).coerceAtLeast(1L)
                }
                val speedP50 = percentile(speeds, 0.5)
                val speedP85 = percentile(speeds, 0.85)
                val activity = activityAt(
                    relevantObservations,
                    cursor + (end - cursor) / 2,
                    speedP50,
                    speedP85,
                )
                windows += MovementWindow(cursor, end, members.map { it.sample.id },
                    speedP50, speedP85, distance,
                    activity?.type, activity?.confidence ?: 0,
                    support.size < 2 || support.any { it.second.sample.utcMillis - it.first.sample.utcMillis > config.baseWindowMillis },
                    chainId = chain.first().sample.id.takeIf { it > 0L } ?: first)
                cursor += config.windowStepMillis
            }
            windows
        }
    }

    private fun activityAt(
        observations: List<ActivityObservation>,
        utcMillis: Long,
        speedP50MetersPerSecond: Double?,
        speedP85MetersPerSecond: Double?,
    ): ActivityObservation? {
        val eligible = observations.filter {
            it.utcMillis <= utcMillis &&
                utcMillis - it.utcMillis <= config.activityEvidenceMaxAgeMillis &&
                it.type != MotionType.UNKNOWN &&
                it.confidence >= config.activityConfidenceThreshold
        }
        if (eligible.isEmpty()) return null

        val latestPrimary = eligible.lastOrNull { it.source in primaryActivitySources }
        val latestAuxiliary = eligible.lastOrNull { it.source !in primaryActivitySources }

        if (latestPrimary == null) return latestAuxiliary
        if (latestAuxiliary == null || latestPrimary.utcMillis >= latestAuxiliary.utcMillis) return latestPrimary

        // An auxiliary step signal can wake a walk out of STILL, or take over after an aging
        // primary mode once measured speed clearly matches walking. It must not overwrite a
        // fresh high-authority GMS cycling/vehicle/running classification.
        if (latestAuxiliary.source == ActivityObservationSource.SYSTEM_STEP) {
            if (latestPrimary.type == MotionType.STILL) return latestAuxiliary
            val primaryAged = utcMillis - latestPrimary.utcMillis > config.primaryActivityProtectionMillis
            val walkingSpeedCorroborated = speedP50MetersPerSecond != null &&
                speedP85MetersPerSecond != null &&
                speedP50MetersPerSecond <= 2.0 &&
                speedP85MetersPerSecond <= 2.4
            if (primaryAged && walkingSpeedCorroborated) return latestAuxiliary
        }
        return latestPrimary
    }

    private fun percentile(values: List<Double>, fraction: Double): Double? {
        if (values.isEmpty()) return null
        val rank = fraction * (values.size - 1)
        val lower = values[rank.toInt()]
        val upper = values[kotlin.math.ceil(rank).toInt()]
        return lower + (upper - lower) * (rank - rank.toInt())
    }

    private companion object {
        val primaryActivitySources = setOf(
            ActivityObservationSource.USER_CORRECTION,
            ActivityObservationSource.GMS_TRANSITION,
            ActivityObservationSource.GMS_SAMPLE,
        )
    }
}

/** Fuses activity state and speed evidence without allowing either to invent a stay. */
class MovementModeDecoder(
    private val config: MovementSegmentationConfig = MovementSegmentationConfig(),
) {
    fun decode(windows: List<MovementWindow>): List<DecodedMovementWindow> {
        val raw = windows.map { window ->
            val activity = window.activityType?.takeIf {
                window.activityConfidence >= config.activityConfidenceThreshold && it != MotionType.UNKNOWN
            }
            val speedMode = classifySpeed(window.speedP50MetersPerSecond, window.speedP85MetersPerSecond)
            val mode = when {
                window.effectiveDistanceMeters > 0.0 && activity == MotionType.STILL -> MotionType.UNKNOWN
                activity in movingModes && speedMode == MotionType.STILL && window.effectiveDistanceMeters <= 0.0 -> MotionType.UNKNOWN
                activity != null -> activity
                window.sparse -> MotionType.UNKNOWN
                else -> speedMode
            }
            val confidence = when {
                activity != null && speedMode == activity -> max(window.activityConfidence, 85)
                activity != null -> window.activityConfidence.coerceAtMost(90)
                speedMode != MotionType.UNKNOWN -> if (window.sparse) 55 else 70
                else -> 0
            }
            DecodedMovementWindow(window, mode, confidence)
        }.toMutableList()

        var index = 0
        while (index < raw.size) {
            val first = index
            val mode = raw[index].motionType
            val chain = raw[index].window.chainId
            while (index + 1 < raw.size && raw[index + 1].motionType == mode &&
                raw[index + 1].window.chainId == chain &&
                raw[index].window.endUtcMillis >= raw[index + 1].window.startUtcMillis) index++
            val previous = raw.getOrNull(first - 1)
            val next = raw.getOrNull(index + 1)
            if (mode in setOf(MotionType.STILL, MotionType.UNKNOWN) && previous != null && next != null &&
                previous.window.chainId == chain && next.window.chainId == chain &&
                previous.window.endUtcMillis >= raw[first].window.startUtcMillis &&
                raw[index].window.endUtcMillis >= next.window.startUtcMillis &&
                previous.motionType == next.motionType && previous.motionType in movingModes &&
                next.window.startUtcMillis - raw[first].window.startUtcMillis <= config.pauseBridgeMillis
            ) for (pause in first..index) raw[pause] = raw[pause].copy(
                motionType = previous.motionType, confidence = min(previous.confidence, next.confidence))
            index++
        }
        return raw
    }

    private fun classifySpeed(p50: Double?, p85: Double?): MotionType {
        val median = p50 ?: return MotionType.UNKNOWN
        val high = p85 ?: median
        return when {
            high < 0.45 -> MotionType.STILL
            median <= 2.4 -> MotionType.WALKING
            median <= 4.2 -> MotionType.RUNNING
            median <= 12.0 -> MotionType.BICYCLE
            else -> MotionType.VEHICLE
        }
    }

    private companion object {
        val movingModes = setOf(MotionType.WALKING, MotionType.RUNNING, MotionType.BICYCLE, MotionType.VEHICLE)
    }
}

class MovementLegAssembler(
    private val config: MovementSegmentationConfig = MovementSegmentationConfig(),
) {
    fun assemble(
        decoded: List<DecodedMovementWindow>,
        points: List<MovementEvidencePoint>,
        revision: Int,
        ongoing: Boolean,
        protectedRanges: List<LongRange> = emptyList(),
    ): List<JourneySegment> {
        if (decoded.isEmpty()) return emptyList()
        fun overlapBoundary(left: DecodedMovementWindow?, right: DecodedMovementWindow?): Long? {
            if (left == null || right == null || left.window.chainId != right.window.chainId ||
                left.window.endUtcMillis < right.window.startUtcMillis) return null
            return (left.window.endUtcMillis + right.window.startUtcMillis) / 2L
        }
        val owned = decoded.mapIndexed { index, item ->
            val start = overlapBoundary(decoded.getOrNull(index - 1), item) ?: item.window.startUtcMillis
            val end = overlapBoundary(item, decoded.getOrNull(index + 1)) ?: item.window.endUtcMillis
            item.copy(window = item.window.copy(
                startUtcMillis = max(item.window.startUtcMillis, start),
                endUtcMillis = min(item.window.endUtcMillis, end)))
        }
        val available = owned.flatMap { subtractProtected(it, protectedRanges) }
        val runs = mutableListOf<MutableList<DecodedMovementWindow>>()
        available.forEach { item ->
            val previous = runs.lastOrNull()?.lastOrNull()
            if (previous?.motionType == item.motionType && previous.window.chainId == item.window.chainId &&
                previous.window.endUtcMillis == item.window.startUtcMillis
            ) runs.last() += item
            else runs += mutableListOf(item)
        }
        return runs.mapNotNull { run ->
            val decodedMode = run.first().motionType
            if (decodedMode == MotionType.STILL) return@mapNotNull null
            val start = run.first().window.startUtcMillis
            val end = run.last().window.endUtcMillis
            // A short speed-only blip is spatial evidence, not a reliable new mode.
            val motion = if (end - start < config.minimumLegMillis && run.none {
                    it.window.activityType == decodedMode && it.window.activityConfidence >= config.activityConfidenceThreshold
                }) MotionType.UNKNOWN else decodedMode
            val legPoints = points.filter { it.sample.utcMillis in start..end }
            val distance = points.zipWithNext().sumOf { (left, right) ->
                val overlap = (min(end, right.sample.utcMillis) - max(start, left.sample.utcMillis)).coerceAtLeast(0L)
                if (right.effectiveDistanceFromPreviousMeters == null) 0.0
                else right.effectiveDistanceFromPreviousMeters * overlap /
                    (right.sample.utcMillis - left.sample.utcMillis).coerceAtLeast(1L)
            }
            // Activity and sensor classifications describe *how* confirmed displacement happened.
            // They cannot establish that a journey exists by themselves. Endpoint recovery is
            // handled separately by UnlocatedMovementResolver after spatial corroboration.
            if (distance <= 0.0 || (end - start < config.minimumLegMillis &&
                distance <= StayDetectionConfig().stayRadiusMeters)) return@mapNotNull null
            val firstEvidenceId = legPoints.firstOrNull()?.sample?.id ?: run.first().window.chainId
            val segmentId = "movement-$firstEvidenceId-$start-${motion.name.lowercase()}"
            val coverage = coverageForRun(segmentId, run, points)
            val route = simplifyRoute(coverage.filter { it.type == MovementCoverageType.OBSERVED_ROUTE }
                .flatMap(MovementCoverageSpan::geometry).fold(mutableListOf<GeoPoint>()) { result, point ->
                    if (result.lastOrNull() != point) result += point
                    result
                }, SegmentationConfig().routeSimplificationToleranceMeters)
            JourneySegment(
                id = segmentId,
                startUtcMillis = start,
                endUtcMillis = end,
                kind = SegmentKind.MOVEMENT,
                motionType = motion,
                confidence = run.map(DecodedMovementWindow::confidence).average().toInt().coerceIn(0, 100),
                distanceMeters = distance,
                algorithmVersion = config.algorithmVersion,
                revision = revision,
                simplifiedRoute = route,
                isOngoing = ongoing && run === runs.last(),
                startBoundaryQuality = if (run.any { it.window.sparse }) BoundaryQuality.APPROXIMATE
                    else coverage.firstOrNull()?.startBoundaryQuality ?: BoundaryQuality.EXACT,
                endBoundaryQuality = if (run.any { it.window.sparse }) BoundaryQuality.APPROXIMATE
                    else coverage.lastOrNull()?.endBoundaryQuality ?: BoundaryQuality.EXACT,
                coverageSpans = coverage,
            )
        }.sortedBy(JourneySegment::startUtcMillis)
    }

    private fun coverageForRun(
        segmentId: String,
        run: List<DecodedMovementWindow>,
        points: List<MovementEvidencePoint>,
    ): List<MovementCoverageSpan> {
        val start = run.first().window.startUtcMillis
        val end = run.last().window.endUtcMillis
        return points.zipWithNext().mapNotNull { (left, right) ->
            val distance = right.effectiveDistanceFromPreviousMeters ?: return@mapNotNull null
            if (right.sample.utcMillis <= left.sample.utcMillis ||
                right.sample.utcMillis - left.sample.utcMillis > config.gapResetMillis) return@mapNotNull null
            clipMovementCoverage(MovementCoverageSpan(
                id = "$segmentId:edge:${left.sample.id}:${right.sample.id}",
                segmentId = segmentId, sequence = 0,
                startUtcMillis = left.sample.utcMillis, endUtcMillis = right.sample.utcMillis,
                type = MovementCoverageType.OBSERVED_ROUTE,
                confidence = run.map(DecodedMovementWindow::confidence).average().toInt().coerceIn(0, 100),
                startSampleId = left.sample.id, endSampleId = right.sample.id,
                observedDistanceMeters = distance,
                geometry = listOf(GeoPoint(left.sample.latitude, left.sample.longitude),
                    GeoPoint(right.sample.latitude, right.sample.longitude)),
            ), start, end)
        }.mapIndexed { index, span -> span.copy(sequence = index) }
    }

    private fun subtractProtected(
        item: DecodedMovementWindow,
        protectedRanges: List<LongRange>,
    ): List<DecodedMovementWindow> {
        var pieces = listOf(item)
        protectedRanges.sortedBy(LongRange::first).forEach { range ->
            pieces = pieces.flatMap { piece ->
                val start = piece.window.startUtcMillis
                val end = piece.window.endUtcMillis
                if (range.last <= start || range.first >= end) return@flatMap listOf(piece)
                buildList {
                    if (range.first > start) add(piece.copy(window = piece.window.copy(endUtcMillis = range.first)))
                    if (range.last < end) add(piece.copy(window = piece.window.copy(startUtcMillis = range.last)))
                }
            }
        }
        return pieces.filter { it.window.endUtcMillis > it.window.startUtcMillis }
    }
}

/** Shared endpoint contract for online-derived, replay and inter-episode recovery paths. */
internal fun endpointMovement(
    before: LocationSample, after: LocationSample, algorithmVersion: Int,
): JourneySegment? {
    val minimum = credibleEndpointDistance(before, after) ?: return null
    if (after.utcMillis <= before.utcMillis) return null
    val id = "movement-endpoint-${before.id}-${after.id}"
    return JourneySegment(
        id, before.utcMillis, after.utcMillis, SegmentKind.MOVEMENT, MotionType.UNKNOWN, 35, 0.0,
        algorithmVersion, minimumDistanceMeters = minimum,
        startBoundaryQuality = BoundaryQuality.APPROXIMATE, endBoundaryQuality = BoundaryQuality.APPROXIMATE,
        coverageSpans = listOf(MovementCoverageSpan(
            "$id:endpoint", id, 0, before.utcMillis, after.utcMillis,
            MovementCoverageType.ENDPOINT_INFERRED, 35, before.id, after.id,
            minimumDistanceMeters = minimum,
            startBoundaryQuality = BoundaryQuality.APPROXIMATE, endBoundaryQuality = BoundaryQuality.APPROXIMATE,
            geometry = listOf(GeoPoint(before.latitude, before.longitude), GeoPoint(after.latitude, after.longitude)),
        )),
    )
}

/** Resolves a positioning blackout without treating its straight connector as a sampled route. */
class UnlocatedMovementResolver(
    private val config: MovementSegmentationConfig = MovementSegmentationConfig(),
) {
    fun resolve(
        points: List<MovementEvidencePoint>,
        observations: List<ActivityObservation>,
        startUtcMillis: Long,
        endUtcMillis: Long,
        legs: List<JourneySegment>,
    ): List<JourneySegment> {
        val result = legs.filter { it.inferenceSource == SegmentInferenceSource.USER_CORRECTION ||
            it.distanceMeters > 0.0 || it.minimumDistanceMeters > 0.0 }.toMutableList()
        points.sortedBy { it.sample.utcMillis }.zipWithNext().forEach { (left, right) ->
            val before = left.sample
            val after = right.sample
            if (after.utcMillis - before.utcMillis <= config.gapResetMillis ||
                before.utcMillis < startUtcMillis || after.utcMillis > endUtcMillis ||
                movementBootBoundary(before, after) != null) return@forEach
            val inferred = endpointMovement(before, after, config.algorithmVersion) ?: return@forEach
            // Keep a blackout separate from measured legs. A nearby activity cannot label all of it.
            result += uncoveredMovement(inferred, result.map { it.startUtcMillis to it.endUtcMillis })
        }
        return result.sortedWith(compareBy(JourneySegment::startUtcMillis, JourneySegment::id))
    }

    private companion object {
        val movingModes = setOf(MotionType.WALKING, MotionType.RUNNING, MotionType.BICYCLE, MotionType.VEHICLE)
    }
}

/** Keeps preliminary arrival walking outside a stay and prevents timeline overlap. */
class VisitMovementReconciler {
    fun reconcile(legs: List<JourneySegment>, stay: JourneySegment?): Pair<List<JourneySegment>, JourneySegment?> {
        if (stay == null) return legs to null
        val movingAtArrival = legs.lastOrNull { it.endUtcMillis > stay.startUtcMillis && it.confidence >= 60 }
            ?: return legs to stay
        val adjustedStay = stay.copy(startUtcMillis = min(stay.endUtcMillis, movingAtArrival.endUtcMillis))
        val adjustedLegs = legs.mapNotNull { leg ->
            if (leg.startUtcMillis >= adjustedStay.startUtcMillis) null
            else leg.copy(endUtcMillis = min(leg.endUtcMillis, adjustedStay.startUtcMillis))
                .takeIf { it.endUtcMillis > it.startUtcMillis }
        }
        return adjustedLegs to adjustedStay
    }
}
