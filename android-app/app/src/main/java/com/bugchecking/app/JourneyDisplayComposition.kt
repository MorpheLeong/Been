package com.bugchecking.app

import java.time.Instant
import java.time.ZoneId
import java.util.Locale

private const val MAX_STAY_MERGE_GAP_MILLIS = 10 * 60_000L
private const val MAX_IGNORE_ABSORB_GAP_MILLIS = 2 * 60_000L
private const val MAX_SAME_MODE_MOVEMENT_GAP_MILLIS = 60_000L
private const val MAX_STAY_DRIFT_METERS = 150.0
private const val MAX_SAME_NAME_PLACE_METERS = 300.0

internal const val MANUAL_STAY_SEGMENT_PREFIX = "manual-stay:"

internal fun manualStaySegmentId(trackId: Long): String = "${MANUAL_STAY_SEGMENT_PREFIX}${trackId}"

internal fun manualStayTrackId(segmentId: String): Long? =
    segmentId.takeIf { it.startsWith(MANUAL_STAY_SEGMENT_PREFIX) }
        ?.removePrefix(MANUAL_STAY_SEGMENT_PREFIX)
        ?.toLongOrNull()

internal fun JourneySegment.isManualStaySegment(): Boolean = id.startsWith(MANUAL_STAY_SEGMENT_PREFIX)

internal fun JourneySegment.manualStayTrackId(): Long? = manualStayTrackId(id)

internal data class FusedManualStayBundle(
    val segments: List<JourneySegment> = emptyList(),
    val edits: Map<String, StayUserEdit> = emptyMap(),
    val fusedTrackIds: Set<Long> = emptySet(),
)

/** Presentation only. Sources are the original immutable formal objects, never extended copies. */
internal data class JourneyDisplayEvent(
    val sources: List<JourneySegment>,
    val ignoredStays: List<JourneySegment> = emptyList(),
    val ignoredMovements: List<JourneySegment> = emptyList(),
    val userEdits: Map<String, StayUserEdit> = emptyMap(),
    val displayPlaceId: String? = null,
    val displayPlaceName: String? = null,
) {
    private val allSegments: List<JourneySegment> get() = sources + ignoredStays + ignoredMovements
    val startUtcMillis: Long get() = allSegments.minOf { it.startUtcMillis }
    val endUtcMillis: Long get() = allSegments.maxOf { it.endUtcMillis }
    val elapsedMillis: Long get() = (endUtcMillis - startUtcMillis).coerceAtLeast(0L)
    val supportedMovingMillis: Long get() = sources.sumOf { it.spatiallySupportedMovingMillis() }
    val recordedDistanceMeters: Double get() = sources.sumOf { it.distanceMeters }
    val observedDistanceMeters: Double get() = sources.flatMap { it.coverageSpans }
        .filter { it.type == MovementCoverageType.OBSERVED_ROUTE }.sumOf { it.observedDistanceMeters }
    val ignoredMillis: Long get() = (ignoredStays + ignoredMovements).sumOf { it.endUtcMillis - it.startUtcMillis }
    val unresolvedMillis: Long get() = (elapsedMillis - supportedMovingMillis - ignoredMillis -
        sources.filter { it.kind == SegmentKind.STAY }.sumOf { it.endUtcMillis - it.startUtcMillis }).coerceAtLeast(0L)
    val sourceRevisions: Map<String, Int> get() = allSegments.associate { it.id to it.revision }
    val key: String get() = "display:" + sources.joinToString("|") { it.id }
    val isMovement: Boolean get() = sources.all { it.kind == SegmentKind.MOVEMENT }
    val isStay: Boolean get() = sources.all { it.kind == SegmentKind.STAY }
    fun editingSource(id: String): JourneySegment = sources.single { it.id == id }
}

private data class DisplayPlaceIdentity(
    val placeId: String?,
    val canonicalUrl: String?,
    val normalizedName: String?,
    val rawName: String?,
    val lat: Double?,
    val lon: Double?,
) {
    val hasCoords: Boolean get() = lat != null && lon != null && (lat != 0.0 || lon != 0.0)
    val hasExplicitPlace: Boolean get() = placeId != null || canonicalUrl != null || normalizedName != null
}

private fun normalizeDisplayPlaceName(name: String?): String? =
    name?.trim()?.takeIf { it.isNotBlank() && it != "停留" }?.lowercase(Locale.ROOT)

private fun segmentPlaceIdentity(
    segment: JourneySegment,
    edits: Map<String, StayUserEdit>,
    regions: Map<String, StayRegion>,
): DisplayPlaceIdentity {
    val edit = edits[segment.id]?.takeUnless { it.suppressed }
    val region = regions[segment.id]
    val rawName = edit?.name?.trim()?.takeIf { it.isNotBlank() && it != "停留" }
    val lat = edit?.latitude?.takeIf { it != 0.0 || edit.longitude != 0.0 }
        ?: region?.centerLatitude
        ?: segment.simplifiedRoute.firstOrNull()?.latitude
    val lon = edit?.longitude?.takeIf { it != 0.0 || edit.latitude != 0.0 }
        ?: region?.centerLongitude
        ?: segment.simplifiedRoute.firstOrNull()?.longitude
    return DisplayPlaceIdentity(
        placeId = edit?.placeId?.trim()?.takeIf(String::isNotBlank),
        canonicalUrl = edit?.canonicalUrl?.trim()?.takeIf(String::isNotBlank),
        normalizedName = normalizeDisplayPlaceName(rawName),
        rawName = rawName,
        lat = lat,
        lon = lon,
    )
}

private fun eventPlaceIdentity(
    event: JourneyDisplayEvent,
    edits: Map<String, StayUserEdit>,
    regions: Map<String, StayRegion>,
): DisplayPlaceIdentity {
    val identities = event.sources.map { segmentPlaceIdentity(it, edits, regions) }
    val named = identities.firstOrNull { it.hasExplicitPlace }
    val withCoords = named?.takeIf { it.hasCoords } ?: identities.firstOrNull { it.hasCoords }
    return DisplayPlaceIdentity(
        placeId = named?.placeId,
        canonicalUrl = named?.canonicalUrl,
        normalizedName = named?.normalizedName,
        rawName = named?.rawName,
        lat = withCoords?.lat,
        lon = withCoords?.lon,
    )
}

private fun approxDistanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double =
    distanceMeters(GeoPoint(lat1, lon1), GeoPoint(lat2, lon2))

private fun identitiesConflict(a: DisplayPlaceIdentity, b: DisplayPlaceIdentity): Boolean {
    if (a.placeId != null && b.placeId != null) return a.placeId != b.placeId
    if (a.canonicalUrl != null && b.canonicalUrl != null) return a.canonicalUrl != b.canonicalUrl
    if (a.normalizedName != null && b.normalizedName != null) {
        if (a.normalizedName != b.normalizedName) return true
        if (a.hasCoords && b.hasCoords &&
            approxDistanceMeters(a.lat!!, a.lon!!, b.lat!!, b.lon!!) > MAX_SAME_NAME_PLACE_METERS
        ) return true
        return false
    }
    if (a.hasCoords && b.hasCoords &&
        approxDistanceMeters(a.lat!!, a.lon!!, b.lat!!, b.lon!!) > MAX_STAY_DRIFT_METERS
    ) return true
    return false
}

internal fun stayMatchesConfirmedCheckIn(
    stayEvent: JourneyDisplayEvent,
    track: TrackPoint,
    edits: Map<String, StayUserEdit>,
    regions: Map<String, StayRegion> = emptyMap(),
): Boolean {
    if (!stayEvent.isStay) return false
    val durationMillis = track.stayDurationSeconds?.takeIf { it > 0L }?.times(1000L)
    if (durationMillis != null) {
        // A duration-backed manual stay only deduplicates against an auto stay when their
        // intervals genuinely overlap; abutting stays (e.g. 00:43-00:51 + 00:51-02:02) must
        // never be swallowed into the earlier stay and lose their manual duration.
        val trackEnd = track.time + durationMillis
        val overlapStart = maxOf(stayEvent.startUtcMillis, track.time)
        val overlapEnd = minOf(stayEvent.endUtcMillis, trackEnd)
        if (overlapEnd <= overlapStart) return false
    } else if (track.time !in (stayEvent.startUtcMillis - MAX_IGNORE_ABSORB_GAP_MILLIS)..(stayEvent.endUtcMillis + MAX_IGNORE_ABSORB_GAP_MILLIS)) {
        return false
    }
    val stayId = eventPlaceIdentity(stayEvent, edits, regions)
    // Option A: unnamed default stays stay separate until the user confirms a place.
    if (!stayId.hasExplicitPlace) return false
    val trackPlaceId = track.placeId?.trim()?.takeIf(String::isNotBlank)
    val trackCanonicalUrl = track.canonicalUrl?.trim()?.takeIf(String::isNotBlank)
    val trackName = normalizeDisplayPlaceName(track.name)
    if (stayId.placeId != null && trackPlaceId != null) return stayId.placeId == trackPlaceId
    if (stayId.canonicalUrl != null && trackCanonicalUrl != null) return stayId.canonicalUrl == trackCanonicalUrl
    if (stayId.normalizedName == null || trackName == null || stayId.normalizedName != trackName) return false
    val trackHasCoords = track.lat != 0.0 || track.lon != 0.0
    if (stayId.hasCoords && trackHasCoords &&
        approxDistanceMeters(stayId.lat!!, stayId.lon!!, track.lat, track.lon) > MAX_SAME_NAME_PLACE_METERS
    ) return false
    return true
}

private fun trackPlaceIdentity(track: TrackPoint): DisplayPlaceIdentity {
    val rawName = track.name.trim().takeIf { it.isNotBlank() && it != "停留" }
    val hasCoords = track.lat != 0.0 || track.lon != 0.0
    return DisplayPlaceIdentity(
        placeId = track.placeId?.trim()?.takeIf(String::isNotBlank),
        canonicalUrl = track.canonicalUrl?.trim()?.takeIf(String::isNotBlank),
        normalizedName = normalizeDisplayPlaceName(rawName),
        rawName = rawName,
        lat = if (hasCoords) track.lat else null,
        lon = if (hasCoords) track.lon else null,
    )
}

/**
 * Presentation-only fusion for manual stays and check-ins (`MANUAL` and `CHECK_IN`) that sit adjacent
 * (<= 10 min gap when duration-backed, or within +/- 2 min when point-in-time) or overlapping with a
 * same-day, same-confirmed-place auto stay. They become transient display stay segments so
 * `composeJourneyDisplay` merges them seamlessly into a single flat stay card while preserving each
 * page's independent edit target (auto -> StayEdit, manual/check-in -> TrackEdit).
 */
internal fun materializeFusedManualStays(
    segments: List<JourneySegment>,
    edits: Map<String, StayUserEdit>,
    tracks: List<TrackPoint>,
    zone: ZoneId = ZoneId.systemDefault(),
    regions: Map<String, StayRegion> = emptyMap(),
): FusedManualStayBundle {
    if (segments.isEmpty() || tracks.isEmpty()) return FusedManualStayBundle()
    val candidateTracks = tracks.filter { trackPlaceIdentity(it).hasExplicitPlace }
    if (candidateTracks.isEmpty()) return FusedManualStayBundle()

    val blockingCheckInTimes = tracks.filterNot { trackPlaceIdentity(it).hasExplicitPlace }.map(TrackPoint::time)
    val baseStaysByDay = composeJourneyDisplay(segments, edits, blockingCheckInTimes, zone, regions)
        .filter { it.isStay }
        .groupBy { Instant.ofEpochMilli(it.startUtcMillis).atZone(zone).toLocalDate() }
    if (baseStaysByDay.isEmpty()) return FusedManualStayBundle()

    val fusedSegments = mutableListOf<JourneySegment>()
    val fusedEdits = mutableMapOf<String, StayUserEdit>()
    val fusedTrackIds = mutableSetOf<Long>()

    for (track in candidateTracks) {
        val day = Instant.ofEpochMilli(track.time).atZone(zone).toLocalDate()
        val dayStays = baseStaysByDay[day].orEmpty()
        if (dayStays.isEmpty()) continue
        val trackIdentity = trackPlaceIdentity(track)
        if (!trackIdentity.hasExplicitPlace) continue

        val dayEndUtc = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val durationSeconds = track.stayDurationSeconds?.takeIf { it > 0L }
        val trackEnd = if (durationSeconds != null) {
            minOf(dayEndUtc, track.time + durationSeconds * 1000L).coerceAtLeast(track.time)
        } else {
            track.time
        }
        val matchesAdjacentOrOverlappingStay = dayStays.any { stayEvent ->
            val stayIdentity = eventPlaceIdentity(stayEvent, edits, regions)
            if (!stayIdentity.hasExplicitPlace) return@any false
            if (identitiesConflict(stayIdentity, trackIdentity)) return@any false
            val withinMergeWindow = if (durationSeconds != null) {
                track.time <= stayEvent.endUtcMillis + MAX_STAY_MERGE_GAP_MILLIS &&
                    stayEvent.startUtcMillis <= trackEnd + MAX_STAY_MERGE_GAP_MILLIS
            } else {
                track.time in (stayEvent.startUtcMillis - MAX_IGNORE_ABSORB_GAP_MILLIS)..(stayEvent.endUtcMillis + MAX_IGNORE_ABSORB_GAP_MILLIS)
            }
            val mergeStart = minOf(stayEvent.startUtcMillis, track.time)
            val mergeEnd = maxOf(stayEvent.endUtcMillis, trackEnd)
            val blockedByCheckIn = blockingCheckInTimes.any { it in mergeStart..mergeEnd }
            withinMergeWindow && !blockedByCheckIn
        }
        if (!matchesAdjacentOrOverlappingStay) continue

        val segId = manualStaySegmentId(track.id)
        fusedTrackIds += track.id
        fusedSegments += JourneySegment(
            id = segId,
            startUtcMillis = track.time,
            endUtcMillis = trackEnd,
            kind = SegmentKind.STAY,
            motionType = MotionType.STILL,
            confidence = 100,
            distanceMeters = 0.0,
            algorithmVersion = JOURNEY_ALGORITHM_VERSION,
            inferenceSource = SegmentInferenceSource.USER_CORRECTION,
            simplifiedRoute = if (track.lat != 0.0 || track.lon != 0.0) {
                listOf(GeoPoint(track.lat, track.lon))
            } else emptyList(),
            isOngoing = false,
            localDate = day,
            zoneId = zone.id,
        )
        fusedEdits[segId] = StayUserEdit(
            segmentId = segId,
            name = track.name,
            arrivalUtcMillis = track.time,
            latitude = track.lat,
            longitude = track.lon,
            accuracyMeters = track.accuracy,
            provider = track.provider,
            address = track.address,
            placeId = track.placeId,
            originalUrl = track.originalUrl,
            canonicalUrl = track.canonicalUrl,
            resolutionState = track.resolutionState,
            stayDurationSeconds = track.stayDurationSeconds,
            suppressed = false,
        )
    }

    return FusedManualStayBundle(
        segments = fusedSegments.sortedWith(compareBy<JourneySegment> { it.startUtcMillis }.thenBy { it.endUtcMillis }.thenBy { it.id }),
        edits = fusedEdits,
        fusedTrackIds = fusedTrackIds,
    )
}

/** Presentation-only timeline organizer: merges drifted stay fragments and folds ignored items into context. */
internal fun composeJourneyDisplay(
    segments: List<JourneySegment>,
    edits: Map<String, StayUserEdit>,
    checkInTimes: List<Long> = emptyList(),
    zone: ZoneId = ZoneId.systemDefault(),
    regions: Map<String, StayRegion> = emptyMap(),
): List<JourneyDisplayEvent> {
    fun day(s: JourneySegment) = Instant.ofEpochMilli(s.startUtcMillis).atZone(zone).toLocalDate()
    fun blocked(start: Long, end: Long) = checkInTimes.any { it in start..end }
    fun addIgnored(event: JourneyDisplayEvent, hidden: List<JourneySegment>): JourneyDisplayEvent {
        val (hiddenStays, hiddenMoves) = hidden.partition { it.kind == SegmentKind.STAY }
        return event.copy(
            ignoredStays = event.ignoredStays + hiddenStays,
            ignoredMovements = event.ignoredMovements + hiddenMoves,
        )
    }

    val ordered = segments.sortedWith(compareBy<JourneySegment> { it.startUtcMillis }.thenBy { it.endUtcMillis }.thenBy { it.id })
    return ordered.groupBy(::day).values.flatMap { daily ->
        val ignored = daily.filter { it.kind != SegmentKind.GAP && edits[it.id]?.suppressed == true }.toSet()
        val events = daily.filter { it.kind != SegmentKind.GAP && it !in ignored }
            .map { JourneyDisplayEvent(listOf(it)) }.toMutableList()

        var index = 0
        while (index < daily.size) {
            if (daily[index] !in ignored) { index++; continue }
            val startIndex = index
            while (index + 1 < daily.size && daily[index + 1] in ignored &&
                (daily[index + 1].startUtcMillis - daily[index].endUtcMillis) in 0L..MAX_IGNORE_ABSORB_GAP_MILLIS
            ) index++
            val hidden = daily.subList(startIndex, index + 1)
            val leftSource = daily.getOrNull(startIndex - 1)
            val rightSource = daily.getOrNull(index + 1)

            fun eligible(source: JourneySegment?, left: Boolean): Int {
                if (source == null || source.kind == SegmentKind.GAP || source in ignored) return -1
                if (source.kind == SegmentKind.STAY && edits[source.id]?.stayDurationSeconds != null) return -1
                val gap = if (left) hidden.first().startUtcMillis - source.endUtcMillis
                    else source.startUtcMillis - hidden.last().endUtcMillis
                if (gap !in 0L..MAX_IGNORE_ABSORB_GAP_MILLIS) return -1
                if (blocked(minOf(source.startUtcMillis, hidden.first().startUtcMillis),
                        maxOf(source.endUtcMillis, hidden.last().endUtcMillis))) return -1
                return events.indexOfFirst { source in it.sources }
            }

            val left = eligible(leftSource, true)
            val right = eligible(rightSource, false)
            when {
                // Symmetric movement sandwich (e.g. ignored red-light stay between two rides).
                left >= 0 && right >= 0 && left != right && events[left].isMovement && events[right].isMovement -> {
                    val (hiddenStays, hiddenMoves) = hidden.partition { it.kind == SegmentKind.STAY }
                    val merged = JourneyDisplayEvent(
                        sources = events[left].sources + events[right].sources,
                        ignoredStays = events[left].ignoredStays + hiddenStays + events[right].ignoredStays,
                        ignoredMovements = events[left].ignoredMovements + hiddenMoves + events[right].ignoredMovements,
                    )
                    events[left] = merged
                    events.removeAt(right)
                }
                // Symmetric stay sandwich (e.g. ignored indoor walk between two stays).
                left >= 0 && right >= 0 && left != right && events[left].isStay && events[right].isStay -> {
                    val leftPlace = eventPlaceIdentity(events[left], edits, regions)
                    val rightPlace = eventPlaceIdentity(events[right], edits, regions)
                    if (!identitiesConflict(leftPlace, rightPlace)) {
                        val (hiddenStays, hiddenMoves) = hidden.partition { it.kind == SegmentKind.STAY }
                        val merged = JourneyDisplayEvent(
                            sources = events[left].sources + events[right].sources,
                            ignoredStays = events[left].ignoredStays + hiddenStays + events[right].ignoredStays,
                            ignoredMovements = events[left].ignoredMovements + hiddenMoves + events[right].ignoredMovements,
                        )
                        events[left] = merged
                        events.removeAt(right)
                    } else {
                        // Different confirmed places: do not merge; absorb into closer stay, defaulting to preceding.
                        val hiddenId = segmentPlaceIdentity(hidden.first(), edits, regions)
                        val target = if (hiddenId.hasCoords && leftPlace.hasCoords && rightPlace.hasCoords) {
                            val dLeft = approxDistanceMeters(hiddenId.lat!!, hiddenId.lon!!, leftPlace.lat!!, leftPlace.lon!!)
                            val dRight = approxDistanceMeters(hiddenId.lat, hiddenId.lon, rightPlace.lat!!, rightPlace.lon!!)
                            if (dRight + 20.0 < dLeft) right else left
                        } else left
                        events[target] = addIgnored(events[target], hidden)
                    }
                }
                // Asymmetric neighbors (stay + movement): always prefer absorbing into the stay side
                // so ignored micro-stays or indoor walks never inflate movement duration.
                left >= 0 && right >= 0 && left != right -> {
                    val target = when {
                        events[left].isStay && !events[right].isStay -> left
                        events[right].isStay && !events[left].isStay -> right
                        else -> right
                    }
                    events[target] = addIgnored(events[target], hidden)
                }
                left >= 0 -> events[left] = addIgnored(events[left], hidden)
                right >= 0 -> events[right] = addIgnored(events[right], hidden)
            }
            index++
        }

        // Fold adjacent compatible stays (drifted stay fragments) and exact-adjacent movements.
        events.sortedBy { it.startUtcMillis }.fold(mutableListOf<JourneyDisplayEvent>()) { result, next ->
            val previous = result.lastOrNull()
            val canMergeMovements = previous != null && previous.isMovement && next.isMovement &&
                previous.sources.last().motionType == next.sources.first().motionType &&
                (next.startUtcMillis - previous.endUtcMillis) in 0L..MAX_SAME_MODE_MOVEMENT_GAP_MILLIS &&
                !blocked(previous.startUtcMillis, next.endUtcMillis)
            val canMergeStays = previous != null && previous.isStay && next.isStay &&
                next.startUtcMillis - previous.endUtcMillis <= MAX_STAY_MERGE_GAP_MILLIS &&
                !blocked(previous.startUtcMillis, next.endUtcMillis) &&
                !identitiesConflict(
                    eventPlaceIdentity(previous, edits, regions),
                    eventPlaceIdentity(next, edits, regions),
                )
            if (canMergeMovements || canMergeStays) {
                result[result.lastIndex] = JourneyDisplayEvent(
                    sources = previous!!.sources + next.sources,
                    ignoredStays = previous.ignoredStays + next.ignoredStays,
                    ignoredMovements = previous.ignoredMovements + next.ignoredMovements,
                )
            } else {
                result += next
            }
            result
        }
    }.map { event ->
        val id = eventPlaceIdentity(event, edits, regions)
        event.copy(
            userEdits = edits.filterKeys { key ->
                (event.sources + event.ignoredStays + event.ignoredMovements).any { it.id == key }
            },
            displayPlaceId = id.placeId,
            displayPlaceName = id.rawName,
        )
    }.sortedWith(compareBy<JourneyDisplayEvent> { it.startUtcMillis }.thenBy { it.key })
}
