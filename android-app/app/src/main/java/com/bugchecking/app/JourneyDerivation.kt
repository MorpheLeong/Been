package com.bugchecking.app

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.max
import kotlin.math.min

data class JourneyReplaySnapshot(
    val rangeStartUtcMillis: Long,
    val rangeEndUtcMillis: Long,
    val locationHighWaterId: Long,
    val activityHighWaterId: Long,
    val locations: List<LocationSample>,
    val activities: List<ActivityObservation>,
    val events: List<TrackingEvent> = emptyList(),
    val protectedStayIds: Set<String> = emptySet(),
    val protectedTimeRanges: List<LongRange> = emptyList(),
)

data class JourneyDerivationResult(
    val episodes: List<VisitEpisode>,
    val dailySegments: List<JourneySegment>,
)

interface OnlineStayDetector {
    fun evaluate(snapshot: StayDetectionSnapshot, checkpoint: DetectorCheckpoint?, clock: StayClock): StayDetectionEvaluation
}

class DefaultOnlineStayDetector(
    private val delegate: StayDetector = DefaultStayDetector(),
) : OnlineStayDetector {
    override fun evaluate(
        snapshot: StayDetectionSnapshot,
        checkpoint: DetectorCheckpoint?,
        clock: StayClock,
    ): StayDetectionEvaluation {
        // A missing or obsolete checkpoint is intentionally harmless: persisted facts are the source of truth.
        return delegate.evaluate(snapshot, clock)
    }
}

interface JourneyDerivationEngine {
    fun derive(snapshot: JourneyReplaySnapshot, zoneId: ZoneId): JourneyDerivationResult
}

interface JourneyRecoveryCoordinator {
    fun restoreSubscriptions()
    fun replayIncrementally()
    fun rebuildRetainedHistory()
}

/**
 * Rebuilds presentation data exclusively from immutable facts. It never reads the mutable online
 * stay checkpoint, so a damaged or stale checkpoint cannot block later movement or visits.
 */
class DefaultJourneyDerivationEngine(
    private val algorithmVersion: Int = JOURNEY_ALGORITHM_VERSION,
) : JourneyDerivationEngine {
    override fun derive(snapshot: JourneyReplaySnapshot, zoneId: ZoneId): JourneyDerivationResult {
        val locations = snapshot.locations.asSequence()
            .filter { it.id <= snapshot.locationHighWaterId }
            .distinctBy(::locationFactKey)
            .sortedWith(compareBy<LocationSample> { it.utcMillis }.thenBy { it.id })
            .toList()
        val activities = snapshot.activities
            .filter { it.id <= snapshot.activityHighWaterId }
            .sortedBy(ActivityObservation::utcMillis)
        if (locations.isEmpty()) return JourneyDerivationResult(emptyList(), emptyList())

        val bootBoundaries = snapshot.events.filter { it.type == TrackingEventType.SYSTEM_BOOT }.mapNotNull { event ->
            event.elapsedRealtimeNanos?.takeIf { it > 0L }?.let { event.utcMillis - it / 1_000_000L }
        }
        val movementBoundaries = (bootBoundaries + locations.zipWithNext().mapNotNull { (left, right) ->
            movementBootBoundary(left, right)
        }).distinct()
        val inferred = normalizeDerivedTimeline(DefaultJourneySegmenter().segment(
            samples = locations,
            observations = activities,
            config = SegmentationConfig(algorithmVersion = algorithmVersion),
            evaluationUtcMillis = snapshot.rangeEndUtcMillis,
            evaluationElapsedRealtimeNanos = null,
        ).mapNotNull { segment ->
            val movement = if (segment.kind == SegmentKind.GAP) evidenceBackedUnknown(segment, locations)
                else segment.copy(algorithmVersion = algorithmVersion)
            movement?.takeUnless { it.kind == SegmentKind.MOVEMENT &&
                movementBoundaries.any { boundary -> boundary > it.startUtcMillis && boundary < it.endUtcMillis }
            }
        })
        val seededEpisodes = replayConfirmedEpisodes(snapshot, locations)
        val acceptedInferred = mutableListOf<VisitEpisode>()
        inferred.filter { it.kind == SegmentKind.STAY }.forEach { stay ->
            if ((seededEpisodes + acceptedInferred).any {
                stay.startUtcMillis < it.endUtcMillis && stay.endUtcMillis > it.startUtcMillis
            }) return@forEach
            val anchor = locations.firstOrNull { it.utcMillis in stay.startUtcMillis..stay.endUtcMillis &&
                it.isValid() && !it.isMock && it.horizontalAccuracyMeters <= StayDetectionConfig().maxEvidenceAccuracyMeters
            } ?: return@forEach
            val confirming = confirmingStayFix(anchor, locations) ?: return@forEach
            val departure = findStayDeparture(anchor, locations)
            if (departure != null && departure.firstOutside.utcMillis <= confirming.utcMillis) return@forEach
            val end = departure?.lastInside?.utcMillis ?: snapshot.rangeEndUtcMillis
            if (seededEpisodes.any { it.startUtcMillis < end && it.endUtcMillis > anchor.utcMillis }) return@forEach
            acceptedInferred += VisitEpisode(
                id = "stay-anchor-${anchor.id}",
                anchorSampleId = anchor.id,
                startUtcMillis = anchor.utcMillis,
                endUtcMillis = end,
                isOngoing = departure == null,
                confidence = stay.confidence,
                algorithmVersion = algorithmVersion,
            )
        }
        // A recorded confirmation and a later inferred cluster can share an anchor ID.
        // Give the recorded episode precedence before mapping the ID to daily slices.
        val episodes = (seededEpisodes + acceptedInferred).distinctBy(VisitEpisode::id)
            .sortedWith(compareBy(VisitEpisode::startUtcMillis, VisitEpisode::id))
            .fold(mutableListOf<VisitEpisode>()) { result, episode ->
                val previous = result.lastOrNull()
                val clipped = if (previous != null && episode.startUtcMillis < previous.endUtcMillis) {
                    episode.copy(startUtcMillis = previous.endUtcMillis)
                } else episode
                if (clipped.endUtcMillis > clipped.startUtcMillis) result += clipped
                result
            }
        val staySegments = episodes.mapNotNull { episode ->
            val anchor = locations.firstOrNull { it.id == episode.anchorSampleId } ?: return@mapNotNull null
            JourneySegment(
                id = episode.id,
                startUtcMillis = episode.startUtcMillis,
                endUtcMillis = episode.endUtcMillis,
                kind = SegmentKind.STAY,
                motionType = MotionType.STILL,
                confidence = episode.confidence,
                distanceMeters = 0.0,
                algorithmVersion = algorithmVersion,
                simplifiedRoute = listOf(GeoPoint(anchor.latitude, anchor.longitude)),
                isOngoing = episode.isOngoing,
                episodeId = episode.id,
                startBoundaryQuality = if (episode.startUtcMillis < anchor.utcMillis) {
                    BoundaryQuality.APPROXIMATE
                } else BoundaryQuality.EXACT,
            )
        }
        val movementBuilder = DefaultMovementSegmentBuilder(
            MovementSegmentationConfig(algorithmVersion = algorithmVersion),
        )
        val departures = episodes.mapNotNull { episode ->
            if (episode.isOngoing) return@mapNotNull null
            val anchor = locations.firstOrNull { it.id == episode.anchorSampleId } ?: return@mapNotNull null
            val departure = findStayDeparture(anchor, locations) ?: return@mapNotNull null
            episode.id to max(episode.endUtcMillis, departure.lastInside.utcMillis)
        }.toMap()
        val replayedMovements = episodes.mapIndexed { index, episode ->
            val departure = departures[episode.id]
            if (departure == null) emptyList() else movementBuilder.build(
                completedStay = episode.copy(endUtcMillis = departure).asCompletedStayDetection(),
                nextStay = episodes.getOrNull(index + 1)?.asStayDetection(),
                samples = locations,
                observations = activities,
                evaluationUtcMillis = snapshot.rangeEndUtcMillis,
                bootEvents = bootBoundaries,
            )
        }.flatten()
        val sparseUnknownMovements = evidenceBackedInterEpisodeUnknowns(
            episodes = episodes,
            locations = locations,
            existingMovements = replayedMovements,
            bootBoundaries = movementBoundaries,
            departures = departures,
        )
        val movements = if (episodes.isEmpty()) movementBuilder.buildInterval(
            snapshot.rangeStartUtcMillis, snapshot.rangeEndUtcMillis, locations, activities,
            bootEvents = bootBoundaries,
        ) else replayedMovements + sparseUnknownMovements
        val normalized = normalizeProtectedTimeline(staySegments, movements) { movementRespectsConfirmedStays(it, snapshot) }
        val episodeById = episodes.associateBy(VisitEpisode::id)
        val slices = normalized.flatMap { segment ->
            splitAtLocalMidnights(segment, segment.episodeId?.let(episodeById::get), zoneId)
        }
        return JourneyDerivationResult(episodes, slices.sortedBy(JourneySegment::startUtcMillis))
    }

    private fun replayConfirmedEpisodes(
        snapshot: JourneyReplaySnapshot,
        locations: List<LocationSample>,
    ): List<VisitEpisode> {
        val events = snapshot.events
        val locationById = locations.associateBy(LocationSample::id)
        val confirmations = events.asSequence()
            .filter { it.type in setOf(TrackingEventType.STAY_CONFIRMED_AUTOMATIC, TrackingEventType.STAY_CONFIRMED_USER) }
            .filter { !it.stayId.isNullOrBlank() }
            .sortedWith(compareByDescending<TrackingEvent> { it.type == TrackingEventType.STAY_CONFIRMED_USER }
                .thenBy(TrackingEvent::utcMillis).thenBy(TrackingEvent::id))
            .distinctBy(TrackingEvent::stayId)
            .sortedBy(TrackingEvent::utcMillis)
            .toList()
        val completions = events.filter { it.type == TrackingEventType.STAY_COMPLETED }
            .groupBy(TrackingEvent::stayId)
        return confirmations.mapNotNull { confirmation ->
            val stayId = confirmation.stayId ?: return@mapNotNull null
            val anchor = confirmation.sampleId?.let(locationById::get)
                ?: locations.firstOrNull { it.utcMillis >= confirmation.utcMillis }
                ?: return@mapNotNull null
            val recorded = completions[stayId].orEmpty().asSequence()
                .mapNotNull { event -> event.sampleId?.let(locationById::get)?.let { event to it } }
                .filter { (_, sample) -> sample.utcMillis >= anchor.utcMillis }
                .minByOrNull { (_, sample) -> sample.utcMillis }
            val canReview = recorded?.first?.reason == "outside_pair" &&
                confirmation.type == TrackingEventType.STAY_CONFIRMED_AUTOMATIC &&
                stayId !in snapshot.protectedStayIds
            val assessment = if (recorded == null || canReview) assessStayDeparture(anchor, locations) else null
            val newEnd = assessment?.departure?.lastInside?.takeIf { candidateEnd ->
                if (!canReview || candidateEnd.utcMillis <= recorded.second.utcMillis) {
                    return@takeIf false
                }
                val hasReturn = assessment.offsetReturns.any { rejoin ->
                    rejoin.originalInside.id == recorded.second.id &&
                        recorded.first.utcMillis in rejoin.correlatedAtUtcMillis..rejoin.returnedInside.utcMillis &&
                        rejoin.returnedInside.utcMillis <= candidateEnd.utcMillis
                }
                val crossesProtection = snapshot.protectedTimeRanges.any {
                    it.first < candidateEnd.utcMillis && it.last > recorded.second.utcMillis
                } || confirmations.any { other ->
                    val protected = other.type == TrackingEventType.STAY_CONFIRMED_USER ||
                        other.stayId in snapshot.protectedStayIds
                    if (!protected || other.stayId == stayId) return@any false
                    val otherStart = other.sampleId?.let(locationById::get)?.utcMillis ?: other.utcMillis
                    val otherEnd = completions[other.stayId].orEmpty()
                        .mapNotNull { it.sampleId?.let(locationById::get)?.utcMillis }
                        .filter { it >= otherStart }.minOrNull() ?: Long.MAX_VALUE
                    otherStart < candidateEnd.utcMillis && otherEnd > recorded.second.utcMillis
                }
                hasReturn && !crossesProtection
            }
            val provisional = VisitEpisode(
                id = stayId, anchorSampleId = anchor.id, startUtcMillis = anchor.utcMillis,
                endUtcMillis = snapshot.rangeEndUtcMillis, isOngoing = true, confidence = 85,
                algorithmVersion = algorithmVersion,
            )
            val reopen = canReview &&
                canReopenCompletedStay(provisional, recorded.second.utcMillis, snapshot)
            val departure = if (reopen) null else newEnd ?: recorded?.second ?: assessment?.departure?.lastInside
            val inferredStart = confirmation.reason
                ?.substringAfter("started_at_utc=", "")
                ?.substringBefore('|')
                ?.toLongOrNull()
                ?.coerceAtMost(anchor.utcMillis)
                ?: anchor.utcMillis
            VisitEpisode(
                id = stayId,
                anchorSampleId = anchor.id,
                startUtcMillis = inferredStart,
                endUtcMillis = (departure?.utcMillis ?: snapshot.rangeEndUtcMillis).coerceAtLeast(anchor.utcMillis + 1L),
                isOngoing = departure == null,
                confidence = 85,
                algorithmVersion = algorithmVersion,
                reviewedEndEventId = recorded?.first?.id?.takeIf { newEnd != null || reopen },
            )
        }
    }

    private fun evidenceBackedInterEpisodeUnknowns(
        episodes: List<VisitEpisode>,
        locations: List<LocationSample>,
        existingMovements: List<JourneySegment>,
        bootBoundaries: List<Long>,
        departures: Map<String, Long>,
    ): List<JourneySegment> = episodes.zipWithNext().mapNotNull { (previous, next) ->
        val start = departures[previous.id] ?: return@mapNotNull null
        val end = next.startUtcMillis
        if (end <= start || bootBoundaries.any { it > start && it < end } || existingMovements.any { it.startUtcMillis < end && it.endUtcMillis > start }) {
            return@mapNotNull null
        }
        val from = locations.lastOrNull { it.utcMillis <= start } ?: return@mapNotNull null
        val to = locations.firstOrNull { it.id == next.anchorSampleId }
            ?: locations.firstOrNull { it.utcMillis >= end }
            ?: return@mapNotNull null
        val inferred = endpointMovement(from, to, algorithmVersion) ?: return@mapNotNull null
        val clippedStart = max(start, inferred.startUtcMillis)
        val clippedEnd = min(end, inferred.endUtcMillis)
        if (clippedEnd <= clippedStart) return@mapNotNull null
        clipMovement(inferred, clippedStart, clippedEnd).copy(id = "movement-unknown-between-${from.id}-${to.id}")
    }

    private fun evidenceBackedUnknown(gap: JourneySegment, locations: List<LocationSample>): JourneySegment? {
        val before = locations.lastOrNull { it.utcMillis <= gap.startUtcMillis } ?: return null
        val after = locations.firstOrNull { it.utcMillis >= gap.endUtcMillis } ?: return null
        return endpointMovement(before, after, algorithmVersion)

    }
}

private fun VisitEpisode.asStayDetection(): StayDetection = StayDetection(
    id = id,
    anchorSampleId = anchorSampleId,
    state = if (isOngoing) StayDetectionState.CONFIRMED_STAY else StayDetectionState.COMPLETED_STAY,
    confirmationSource = StayConfirmationSource.ALGORITHM,
    startedAtUtcMillis = startUtcMillis,
    confirmedAtUtcMillis = startUtcMillis,
    completedAtUtcMillis = endUtcMillis.takeUnless { isOngoing },
    lastInsideSampleId = anchorSampleId,
    lastInsideUtcMillis = endUtcMillis,
    algorithmVersion = algorithmVersion,
    revision = revision,
)

private fun VisitEpisode.asCompletedStayDetection(): StayDetection = asStayDetection().copy(
    state = StayDetectionState.COMPLETED_STAY,
    completedAtUtcMillis = endUtcMillis,
)

/**
 * Publication boundary: activity and endpoint inference may classify a journey only after
 * spatial evidence releases every retained confirmed stay overlapping its beginning.
 * The same guard is used by replay and SQLite publication; manual corrections stay authoritative.
 */
internal fun movementRespectsConfirmedStays(segment: JourneySegment, input: JourneyReplaySnapshot): Boolean {
    if (segment.inferenceSource == SegmentInferenceSource.USER_CORRECTION) return true
    return input.events.filter {
        it.type in setOf(TrackingEventType.STAY_CONFIRMED_AUTOMATIC, TrackingEventType.STAY_CONFIRMED_USER)
    }.all { confirmation ->
        val anchor = input.locations.firstOrNull { it.id == confirmation.sampleId } ?: return@all true
        if (anchor.utcMillis >= segment.endUtcMillis) return@all true
        val departure = findStayDeparture(anchor, input.locations)
        departure != null && segment.startUtcMillis >= departure.lastInside.utcMillis
    }
}

/**
 * A negative publication needs affirmative continuity evidence, not an empty result.
 * Reuse the same guarded, reversible spatial stay proof used for legacy reopening.
 */
internal fun canRefuteMovementRange(input: JourneyReplaySnapshot, start: Long, end: Long): Boolean {
    if (end <= start || input.rangeStartUtcMillis > start || input.rangeEndUtcMillis <= end ||
        input.protectedTimeRanges.any { it.first < end && it.last > start }) return false
    return input.events.filter { it.type == TrackingEventType.STAY_CONFIRMED_AUTOMATIC }.any { confirmation ->
        val anchor = input.locations.firstOrNull { it.id == confirmation.sampleId } ?: return@any false
        val id = confirmation.stayId ?: return@any false
        anchor.utcMillis <= start && canReopenCompletedStay(
            VisitEpisode(id, anchor.id, anchor.utcMillis, input.rangeEndUtcMillis, true, 85, JOURNEY_ALGORITHM_VERSION),
            end, input)
    }
}

internal fun canReopenCompletedStay(
    episode: VisitEpisode, previousEndUtc: Long, input: JourneyReplaySnapshot,
): Boolean {
    if (!episode.isOngoing || episode.endUtcMillis <= previousEndUtc || episode.id in input.protectedStayIds ||
        input.protectedTimeRanges.any { it.first < episode.endUtcMillis && it.last > previousEndUtc }
    ) return false
    val confirmation = input.events.firstOrNull {
        it.type == TrackingEventType.STAY_CONFIRMED_AUTOMATIC &&
            it.stayId == episode.id && it.sampleId == episode.anchorSampleId
    } ?: return false
    if (input.events.any {
        it.type == TrackingEventType.STAY_CONFIRMED_USER &&
            (it.stayId == episode.id || it.utcMillis in (previousEndUtc + 1) until episode.endUtcMillis)
    }) return false
    val anchor = input.locations.firstOrNull { it.id == confirmation.sampleId } ?: return false
    val assessment = assessStayDeparture(anchor, input.locations)
    if (assessment.departure != null || !hasPreciseStayContinuation(anchor, input.locations, previousEndUtc)) return false
    val completions = input.events.filter { it.type == TrackingEventType.STAY_COMPLETED && it.stayId == episode.id }
    return completions.isEmpty() || completions.all { event ->
        event.reason == "outside_pair" && assessment.offsetReturns.any {
            it.originalInside.id == event.sampleId &&
                event.utcMillis in it.correlatedAtUtcMillis..it.returnedInside.utcMillis
        }
    }
}

internal fun normalizeDerivedTimeline(input: List<JourneySegment>): List<JourneySegment> {
    val stays = mutableListOf<JourneySegment>()
    input.filter { it.kind == SegmentKind.STAY }.sortedBy(JourneySegment::startUtcMillis).forEach { stay ->
        val previous = stays.lastOrNull()
        val clippedStart = max(stay.startUtcMillis, previous?.endUtcMillis ?: stay.startUtcMillis)
        if (stay.endUtcMillis > clippedStart) {
            stays += if (clippedStart == stay.startUtcMillis) stay else stay.copy(startUtcMillis = clippedStart)
        }
    }
    val movements = input.filter { it.kind == SegmentKind.MOVEMENT }.flatMap { movement ->
        var pieces = listOf(movement)
        stays.forEach { stay ->
            pieces = pieces.flatMap { piece -> subtractInterval(piece, stay.startUtcMillis, stay.endUtcMillis) }
        }
        pieces
    }.sortedBy(JourneySegment::startUtcMillis).fold(mutableListOf<JourneySegment>()) { result, movement ->
        val previous = result.lastOrNull()
        val clippedStart = max(movement.startUtcMillis, previous?.endUtcMillis ?: movement.startUtcMillis)
        if (movement.endUtcMillis > clippedStart) {
            result += if (clippedStart == movement.startUtcMillis) movement
            else clipMovement(movement, clippedStart, movement.endUtcMillis)
        }
        result
    }
    return (stays + movements).sortedWith(
        compareBy<JourneySegment> { it.startUtcMillis }.thenBy { if (it.kind == SegmentKind.STAY) 0 else 1 },
    )
}

private fun subtractInterval(segment: JourneySegment, start: Long, end: Long): List<JourneySegment> {
    if (end <= segment.startUtcMillis || start >= segment.endUtcMillis) return listOf(segment)
    return buildList {
        if (start > segment.startUtcMillis) add(clipMovement(segment, segment.startUtcMillis,
            min(start, segment.endUtcMillis)).copy(id = "${segment.id}:before:$start"))
        if (end < segment.endUtcMillis) add(clipMovement(segment, max(end, segment.startUtcMillis),
            segment.endUtcMillis).copy(id = "${segment.id}:after:$end"))
    }.filter { it.endUtcMillis > it.startUtcMillis }
}

internal fun splitAtLocalMidnights(
    segment: JourneySegment,
    episode: VisitEpisode?,
    zoneId: ZoneId,
): List<JourneySegment> {
    val startDate = Instant.ofEpochMilli(segment.startUtcMillis).atZone(zoneId).toLocalDate()
    val endProbe = if (segment.endUtcMillis > segment.startUtcMillis) segment.endUtcMillis - 1 else segment.endUtcMillis
    val endDate = Instant.ofEpochMilli(endProbe).atZone(zoneId).toLocalDate()
    val days = generateSequence(startDate) { current -> current.plusDays(1).takeIf { !it.isAfter(endDate) } }.toList()
    val totalDuration = (segment.endUtcMillis - segment.startUtcMillis).coerceAtLeast(1L)
    return days.map { date ->
        val dayStart = date.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val dayEnd = date.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
        val start = max(segment.startUtcMillis, dayStart)
        val end = min(segment.endUtcMillis, dayEnd)
        val fraction = (end - start).coerceAtLeast(0L).toDouble() / totalDuration
        val logicalId = episode?.id
        val sliceId = if (days.size == 1 && logicalId != null) logicalId else "${logicalId ?: segment.id}@${date}"
        val clipped = if (segment.kind == SegmentKind.MOVEMENT) clipMovement(segment, start, end) else segment
        val sliceCoverage = clipped.coverageSpans.mapIndexed { index, coverage ->
            coverage.copy(id = "$sliceId:coverage:$index", segmentId = sliceId, sequence = index)
        }
        segment.copy(
            id = sliceId,
            startUtcMillis = start,
            endUtcMillis = end,
            distanceMeters = clipped.distanceMeters,
            minimumDistanceMeters = clipped.minimumDistanceMeters,
            simplifiedRoute = clipped.simplifiedRoute,
            episodeId = logicalId,
            localDate = date,
            zoneId = zoneId.id,
            isOngoing = segment.isOngoing && date == endDate,
            coverageSpans = sliceCoverage,
        )
    }
}

internal fun locationFactKey(sample: LocationSample): String =
    "${bootSessionId(sample)}|${sample.elapsedRealtimeNanos}|${sample.latitude.toBits()}|${sample.longitude.toBits()}|${sample.horizontalAccuracyMeters.toBits()}"


/** Clip against stays first. Rejected candidates must not consume a sibling's time range. */
internal fun normalizeProtectedTimeline(
    stays: List<JourneySegment>, movements: List<JourneySegment>,
    allowed: (JourneySegment) -> Boolean,
): List<JourneySegment> {
    val bounded = movements.flatMap { movement ->
        normalizeDerivedTimeline(stays + movement).filter { it.kind == SegmentKind.MOVEMENT }
    }.filter(allowed)
    return normalizeDerivedTimeline(stays + bounded)
}