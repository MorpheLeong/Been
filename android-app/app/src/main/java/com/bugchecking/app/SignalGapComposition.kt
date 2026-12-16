package com.bugchecking.app

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal const val GAP_FILL_SEGMENT_PREFIX = "gap-fill:"
internal const val MIN_SIGNAL_GAP_MILLIS = 5 * 60_000L

internal val ManualGapFillModeOptions = listOf(
    MotionType.WALKING,
    MotionType.RUNNING,
    MotionType.BICYCLE,
    MotionType.VEHICLE,
)

internal fun gapFillSegmentId(startUtcMillis: Long, endUtcMillis: Long): String =
    "${GAP_FILL_SEGMENT_PREFIX}${startUtcMillis}-${endUtcMillis}"

internal fun JourneySegment.isManualGapFill(): Boolean =
    id.startsWith(GAP_FILL_SEGMENT_PREFIX)

internal fun JourneySegment.gapFillCorrectionId(): String =
    derivationItemId?.takeIf { it.startsWith(GAP_FILL_SEGMENT_PREFIX) } ?: id

internal data class TimeInterval(
    val startUtcMillis: Long,
    val endUtcMillis: Long,
) {
    val durationMillis: Long get() = (endUtcMillis - startUtcMillis).coerceAtLeast(0L)
}

/**
 * Subtracts [occupied] intervals (and point splits where start == end) from [target],
 * returning disjoint chronological sub-intervals with duration >= [minDurationMillis].
 */
internal fun subtractTimeIntervals(
    target: TimeInterval,
    occupied: List<TimeInterval>,
    minDurationMillis: Long = MIN_SIGNAL_GAP_MILLIS,
): List<TimeInterval> {
    if (target.endUtcMillis <= target.startUtcMillis) return emptyList()
    var remaining = listOf(target)
    val sortedOccupied = occupied.sortedWith(compareBy<TimeInterval> { it.startUtcMillis }.thenBy { it.endUtcMillis })
    for (blocker in sortedOccupied) {
        if (remaining.isEmpty()) break
        val next = mutableListOf<TimeInterval>()
        for (piece in remaining) {
            if (blocker.startUtcMillis == blocker.endUtcMillis) {
                // Point-like manual check-in splits an encompassing interval cleanly at the check-in instant.
                val splitAt = blocker.startUtcMillis
                if (splitAt > piece.startUtcMillis && splitAt < piece.endUtcMillis) {
                    next += TimeInterval(piece.startUtcMillis, splitAt)
                    next += TimeInterval(splitAt, piece.endUtcMillis)
                } else {
                    next += piece
                }
            } else if (blocker.endUtcMillis <= piece.startUtcMillis || blocker.startUtcMillis >= piece.endUtcMillis) {
                next += piece
            } else {
                if (blocker.startUtcMillis > piece.startUtcMillis) {
                    next += TimeInterval(piece.startUtcMillis, blocker.startUtcMillis)
                }
                if (blocker.endUtcMillis < piece.endUtcMillis) {
                    next += TimeInterval(blocker.endUtcMillis, piece.endUtcMillis)
                }
            }
        }
        remaining = next
    }
    return remaining.filter { it.durationMillis >= minDurationMillis }
}

internal fun passiveTimelineDates(
    segments: List<JourneySegment>,
    edits: Map<String, StayUserEdit> = emptyMap(),
    zone: ZoneId = ZoneId.systemDefault(),
): Set<LocalDate> = segments.asSequence()
    .filter { it.kind != SegmentKind.GAP && edits[it.id]?.suppressed != true }
    .mapTo(mutableSetOf()) { segment ->
        Instant.ofEpochMilli(segment.startUtcMillis).atZone(zone).toLocalDate()
    }

internal fun trackPointInterval(track: TrackPoint, dayEndUtcMillis: Long): TimeInterval {
    val durationMillis = track.stayDurationSeconds?.takeIf { it > 0L }?.times(1000L) ?: 0L
    val end = if (durationMillis > 0L) minOf(dayEndUtcMillis, track.time + durationMillis) else track.time
    return TimeInterval(track.time, maxOf(track.time, end))
}

internal fun displayEventInterval(
    event: JourneyDisplayEvent,
    edits: Map<String, StayUserEdit>,
): TimeInterval {
    val isMerged = event.sources.size > 1 || event.ignoredStays.isNotEmpty() || event.ignoredMovements.isNotEmpty()
    if (isMerged) {
        return TimeInterval(event.startUtcMillis, maxOf(event.startUtcMillis, event.endUtcMillis))
    }
    val source = event.sources.first()
    val edit = edits[source.id]?.takeUnless(StayUserEdit::suppressed)
    val start = if (source.localDate != null) source.startUtcMillis else edit?.arrivalUtcMillis ?: source.startUtcMillis
    val end = if (source.kind == SegmentKind.STAY && edit?.stayDurationSeconds != null) {
        start + edit.stayDurationSeconds.coerceAtLeast(0L) * 1000L
    } else {
        maxOf(start, source.endUtcMillis)
    }
    return TimeInterval(start, maxOf(start, end))
}

/**
 * Presentation-only materialization of persisted `gap-fill:` corrections into transient in-memory
 * movement segments. Real visible segments and manual check-ins always take precedence: any
 * covered or <5-minute residual slice is automatically clipped/suppressed without mutating storage.
 */
internal fun materializeGapFillSegments(
    segments: List<JourneySegment>,
    edits: Map<String, StayUserEdit>,
    tracks: List<TrackPoint>,
    gapFills: List<JourneyCorrection>,
    zone: ZoneId = ZoneId.systemDefault(),
    regions: Map<String, StayRegion> = emptyMap(),
    minGapMillis: Long = MIN_SIGNAL_GAP_MILLIS,
): List<JourneySegment> {
    if (gapFills.isEmpty()) return emptyList()
    val passiveDays = passiveTimelineDates(segments, edits, zone)
    if (passiveDays.isEmpty()) return emptyList()

    val baseDisplayEvents = composeJourneyDisplay(segments, edits, tracks.map(TrackPoint::time), zone, regions)
    val baseEventsByDay = baseDisplayEvents.groupBy { event ->
        Instant.ofEpochMilli(event.startUtcMillis).atZone(zone).toLocalDate()
    }
    val tracksByDay = tracks.groupBy { track ->
        Instant.ofEpochMilli(track.time).atZone(zone).toLocalDate()
    }
    val validGapFills = gapFills.asSequence()
        .filter { it.segmentId.startsWith(GAP_FILL_SEGMENT_PREFIX) }
        .filter { it.correctedMotionType in ManualGapFillModeOptions }
        .filter { it.correctedStartUtcMillis != null && it.correctedEndUtcMillis != null }
        .filter { it.correctedEndUtcMillis!! > it.correctedStartUtcMillis!! }
        .sortedWith(compareByDescending<JourneyCorrection> { it.createdAtUtcMillis }.thenBy { it.segmentId })
        .toList()
    if (validGapFills.isEmpty()) return emptyList()

    val materialized = mutableListOf<JourneySegment>()
    for (day in passiveDays.sorted()) {
        val dayStartUtc = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEndUtc = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEvents = baseEventsByDay[day].orEmpty()
        val dayTracks = tracksByDay[day].orEmpty()
        val occupied = buildList {
            dayEvents.forEach { event ->
                val raw = displayEventInterval(event, edits)
                val clampedStart = raw.startUtcMillis.coerceIn(dayStartUtc, dayEndUtc)
                val clampedEnd = raw.endUtcMillis.coerceIn(clampedStart, dayEndUtc)
                add(TimeInterval(clampedStart, clampedEnd))
            }
            dayTracks.forEach { track ->
                add(trackPointInterval(track, dayEndUtc))
            }
        }
        if (occupied.size < 2) continue
        val dayMinUtc = occupied.minOf(TimeInterval::startUtcMillis)
        val dayMaxUtc = occupied.maxOf(TimeInterval::endUtcMillis)
        if (dayMaxUtc - dayMinUtc < minGapMillis) continue

        val acceptedBlockers = occupied.toMutableList()
        for (correction in validGapFills) {
            val rawStart = correction.correctedStartUtcMillis!!
            val rawEnd = correction.correctedEndUtcMillis!!
            val clampedStart = maxOf(rawStart, dayMinUtc, dayStartUtc)
            val clampedEnd = minOf(rawEnd, dayMaxUtc, dayEndUtc)
            if (clampedEnd - clampedStart < minGapMillis) continue
            val surviving = subtractTimeIntervals(
                target = TimeInterval(clampedStart, clampedEnd),
                occupied = acceptedBlockers,
                minDurationMillis = minGapMillis,
            )
            val motionType = correction.correctedMotionType!!
            for (slice in surviving) {
                acceptedBlockers += slice
                val segId = gapFillSegmentId(slice.startUtcMillis, slice.endUtcMillis)
                materialized += JourneySegment(
                    id = segId,
                    startUtcMillis = slice.startUtcMillis,
                    endUtcMillis = slice.endUtcMillis,
                    kind = SegmentKind.MOVEMENT,
                    motionType = motionType,
                    confidence = 100,
                    distanceMeters = 0.0,
                    algorithmVersion = JOURNEY_ALGORITHM_VERSION,
                    inferenceSource = SegmentInferenceSource.USER_CORRECTION,
                    isOngoing = false,
                    localDate = day,
                    zoneId = zone.id,
                    derivationItemId = correction.segmentId,
                    minimumDistanceMeters = 0.0,
                    startBoundaryQuality = BoundaryQuality.APPROXIMATE,
                    endBoundaryQuality = BoundaryQuality.APPROXIMATE,
                    coverageSpans = listOf(
                        MovementCoverageSpan(
                            id = "$segId:coverage:0",
                            segmentId = segId,
                            sequence = 0,
                            startUtcMillis = slice.startUtcMillis,
                            endUtcMillis = slice.endUtcMillis,
                            type = MovementCoverageType.UNOBSERVED,
                            confidence = 0,
                            observedDistanceMeters = 0.0,
                            startBoundaryQuality = BoundaryQuality.APPROXIMATE,
                            endBoundaryQuality = BoundaryQuality.APPROXIMATE,
                        ),
                    ),
                )
            }
        }
    }
    return materialized.sortedWith(compareBy<JourneySegment> { it.startUtcMillis }.thenBy { it.endUtcMillis }.thenBy { it.id })
}

internal fun timelineEntryInterval(entry: LifeTimelineEntry): TimeInterval = when (entry) {
    is LifeTimelineEntry.CheckIn -> {
        val start = entry.mergedStayStartUtcMillis ?: entry.track.time
        val duration = entry.mergedStayDurationMillis
            ?: entry.track.stayDurationSeconds?.takeIf { it > 0L }?.times(1000L)
            ?: 0L
        TimeInterval(start, start + duration)
    }
    is LifeTimelineEntry.Segment -> {
        val start = entry.timeUtcMillis
        val end = if (entry.display != null) {
            val isMerged = entry.display.sources.size > 1 ||
                entry.display.ignoredStays.isNotEmpty() ||
                entry.display.ignoredMovements.isNotEmpty()
            if (!isMerged && entry.segment.kind == SegmentKind.STAY && entry.stayEdit?.stayDurationSeconds != null) {
                start + entry.stayEdit.stayDurationSeconds.coerceAtLeast(0L) * 1000L
            } else {
                maxOf(start, entry.display.endUtcMillis)
            }
        } else {
            maxOf(start, entry.segment.endUtcMillis)
        }
        TimeInterval(start, end)
    }
    is LifeTimelineEntry.SignalGap -> TimeInterval(entry.startUtcMillis, entry.endUtcMillis)
}

/**
 * Detects uncovered same-day intervals >= [minGapMillis] between consecutive visible entries.
 * Never produces gaps before the first entry, after the last/ongoing entry, or across midnight.
 */
internal fun detectDaySignalGaps(
    dayEntries: List<LifeTimelineEntry>,
    minGapMillis: Long = MIN_SIGNAL_GAP_MILLIS,
): List<LifeTimelineEntry.SignalGap> {
    if (dayEntries.size < 2) return emptyList()
    val ordered = dayEntries.map { it to timelineEntryInterval(it) }
        .sortedWith(compareBy<Pair<LifeTimelineEntry, TimeInterval>> { it.second.startUtcMillis }
            .thenBy { it.second.endUtcMillis }
            .thenBy { it.first.stableKey })
    val gaps = mutableListOf<LifeTimelineEntry.SignalGap>()
    var coveredEnd = ordered.first().second.endUtcMillis
    for (index in 1 until ordered.size) {
        val interval = ordered[index].second
        if (interval.startUtcMillis - coveredEnd >= minGapMillis) {
            gaps += LifeTimelineEntry.SignalGap(
                startUtcMillis = coveredEnd,
                endUtcMillis = interval.startUtcMillis,
            )
        }
        coveredEnd = maxOf(coveredEnd, interval.endUtcMillis)
    }
    return gaps
}
