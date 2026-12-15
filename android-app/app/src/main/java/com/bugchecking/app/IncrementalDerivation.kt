package com.bugchecking.app

import java.security.MessageDigest
import java.time.ZoneId
import kotlin.math.max
import kotlin.math.min

const val JOURNEY_ALGORITHM_VERSION = 20

/** Input scope is independent of the result boundaries discovered by a replay. */
data class DerivationWindow(val startUtcMillis: Long, val endUtcMillis: Long)

object DerivationWindowPolicy {
    const val CONTEXT_MILLIS = 20 * 60_000L
    fun resolve(item: JourneyDerivationItem, now: Long, completedEnd: Long? = null,
        ongoing: Boolean = false, historicalCutoff: Long? = null): DerivationWindow {
        val logicalEnd = completedEnd ?: if (ongoing) now else item.endUtcMillis
        return DerivationWindow((item.startUtcMillis - CONTEXT_MILLIS).coerceAtLeast(0L),
            (logicalEnd + CONTEXT_MILLIS).coerceAtMost(historicalCutoff ?: now))
    }
}

data class DerivationInputSnapshot(
    val item: JourneyDerivationItem,
    val facts: JourneyReplaySnapshot,
    val evidence: List<JourneyDerivationEvidence>,
    val digest: String,
    val editFingerprint: String,
    val calculationUtcMillis: Long,
    val historicalCandidate: Boolean,
)

/** Two recent opportunities, then one historical opportunity, also across Worker restarts. */
internal fun chooseDerivationLane(turn: Int, recentAvailable: Boolean, historyAvailable: Boolean): Boolean =
    if (!historyAvailable) true else recentAvailable && turn % 3 != 2

internal fun canonicalDerivationEvidence(item: JourneyDerivationItem, input: JourneyReplaySnapshot): List<JourneyDerivationEvidence> =
    input.locations.map { JourneyDerivationEvidence(item.id, DerivationFactType.LOCATION, it.id,
        if (it.id == item.anchorSampleId) DerivationEvidenceRole.ANCHOR else DerivationEvidenceRole.INSIDE, it.utcMillis) } +
        input.activities.map { JourneyDerivationEvidence(item.id, DerivationFactType.ACTIVITY, it.id,
            if (it.type == MotionType.STILL) DerivationEvidenceRole.STILL else DerivationEvidenceRole.MOVING, it.utcMillis) } +
        input.events.map { JourneyDerivationEvidence(item.id, DerivationFactType.EVENT, it.id, when (it.type) {
            TrackingEventType.SYSTEM_BOOT -> DerivationEvidenceRole.BOOT_BOUNDARY
            TrackingEventType.STAY_CONFIRMED_USER -> DerivationEvidenceRole.USER_CONFIRMATION
            else -> DerivationEvidenceRole.BOUNDARY
        }, it.utcMillis) }

internal fun derivationInputDigest(input: JourneyReplaySnapshot, edits: String, version: Int): String =
    stableDerivationHash("$version|${input.copy(protectedStayIds = input.protectedStayIds.toSortedSet())}|$edits")

internal fun stableDerivationHash(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

enum class DerivationItemKind { STAY, MOVEMENT }
enum class DerivationItemState { PENDING, PROVISIONAL, ACCEPTED, FINALIZED, INVALIDATED, RETRYABLE_FAILURE }
enum class DerivationFactType { LOCATION, ACTIVITY, EVENT }
enum class DerivationEvidenceRole {
    ANCHOR, INSIDE, OUTSIDE, STILL, MOVING, BOOT_BOUNDARY, USER_CONFIRMATION, BOUNDARY,
}

data class JourneyDerivationItem(
    val id: String,
    val kind: DerivationItemKind,
    val state: DerivationItemState,
    val startUtcMillis: Long,
    val endUtcMillis: Long,
    val anchorSampleId: Long? = null,
    val resultId: String? = null,
    val algorithmVersion: Int = 0,
    val evidenceDigest: String = "",
    val nextEvaluationUtcMillis: Long? = null,
    val attemptCount: Int = 0,
    val lastError: String? = null,
    val leaseOwner: String? = null,
    val leaseExpiresUtcMillis: Long? = null,
    val resultRevision: Int = 0,
    val updatedAtUtcMillis: Long,
)

data class JourneyDerivationEvidence(
    val itemId: String,
    val factType: DerivationFactType,
    val factId: Long,
    val role: DerivationEvidenceRole,
    val utcMillis: Long,
)

data class JourneyDerivationCursor(
    val locationId: Long = 0L,
    val activityId: Long = 0L,
    val eventId: Long = 0L,
)

data class EvidenceSelection(
    val items: List<JourneyDerivationItem>,
    val evidence: List<JourneyDerivationEvidence>,
    val cursor: JourneyDerivationCursor,
)

enum class DerivationDisposition { SUPPORTED, INSUFFICIENT, REFUTED }

data class IncrementalDerivationEvaluation(
    val item: JourneyDerivationItem,
    val episodes: List<VisitEpisode> = emptyList(),
    val segments: List<JourneySegment> = emptyList(),
    val input: JourneyReplaySnapshot? = null,
    val claimedItem: JourneyDerivationItem? = null,
    val disposition: DerivationDisposition = if (segments.isNotEmpty()) DerivationDisposition.SUPPORTED
        else DerivationDisposition.INSUFFICIENT,
    val unresolvedRanges: List<LongRange> = emptyList(),
    val generation: DerivationInputSnapshot? = null,
)

interface JourneyEvidenceSelector {
    fun select(
        snapshot: JourneyReplaySnapshot,
        existing: List<JourneyDerivationItem>,
        cursor: JourneyDerivationCursor,
        nowUtcMillis: Long,
    ): EvidenceSelection
}

interface DerivationWorkRepository {
    fun derivationCursor(): JourneyDerivationCursor
    fun selectAndPersistEvidence(snapshot: JourneyReplaySnapshot, nowUtcMillis: Long): Int
    fun claimDueDerivationItems(owner: String, nowUtcMillis: Long, limit: Int): List<JourneyDerivationItem>
    fun evidenceForItem(itemId: String): List<JourneyDerivationEvidence>
    fun completeDerivationItem(evaluation: IncrementalDerivationEvaluation, nowUtcMillis: Long)
    fun failDerivationItem(item: JourneyDerivationItem, error: Throwable, nowUtcMillis: Long)
    fun hasDueDerivationItems(nowUtcMillis: Long): Boolean
}

interface IncrementalJourneyDeriver {
    fun derive(
        item: JourneyDerivationItem,
        snapshot: JourneyReplaySnapshot,
        evidence: List<JourneyDerivationEvidence>,
        nowUtcMillis: Long,
        zoneId: ZoneId,
        historicalCandidate: Boolean = false,
    ): IncrementalDerivationEvaluation
}

interface JourneyResultPublisher {
    fun publish(evaluation: IncrementalDerivationEvaluation, nowUtcMillis: Long)
}

interface DerivationInvalidator {
    fun invalidateForAlgorithm(algorithmVersion: Int, nowUtcMillis: Long): Int
    fun invalidateRange(startUtcMillis: Long, endUtcMillis: Long, nowUtcMillis: Long): Int
}

class IncrementalDerivationBatchProcessor(
    private val maxItems: Int = 32,
    private val maxDurationMillis: Long = 8_000L,
) {
    fun process(
        elapsedRealtimeMillis: () -> Long,
        claimNext: () -> JourneyDerivationItem?,
        execute: (JourneyDerivationItem) -> Unit,
        onFailure: (JourneyDerivationItem, Throwable) -> Unit,
    ): Int {
        val deadline = elapsedRealtimeMillis() + maxDurationMillis
        var processed = 0
        while (processed < maxItems && elapsedRealtimeMillis() < deadline) {
            val item = claimNext() ?: break
            try {
                execute(item)
            } catch (error: Throwable) {
                onFailure(item, error)
            }
            processed += 1
        }
        return processed
    }
}

/**
 * Converts immutable facts into small, stable units of work. It never decides a visit or transport
 * mode; it only records which facts may affect which interval.
 */
class DefaultJourneyEvidenceSelector(
    private val algorithmVersion: Int = JOURNEY_ALGORITHM_VERSION,
    private val contextMillis: Long = 20 * 60_000L,
    private val historicalCutoffs: Map<String, Long> = emptyMap(),
    private val compareEvidenceDigests: Boolean = true,
) : JourneyEvidenceSelector {
    override fun select(
        snapshot: JourneyReplaySnapshot,
        existing: List<JourneyDerivationItem>,
        cursor: JourneyDerivationCursor,
        nowUtcMillis: Long,
    ): EvidenceSelection {
        val existingIds = existing.mapTo(hashSetOf(), JourneyDerivationItem::id)
        val items = existing.associateByTo(linkedMapOf(), JourneyDerivationItem::id)
        val locationsById = snapshot.locations.associateBy(LocationSample::id)
        val completions = snapshot.events.filter { it.type == TrackingEventType.STAY_COMPLETED }
            .groupBy(TrackingEvent::stayId)

        snapshot.events.asSequence()
            .filter { it.id > cursor.eventId }
            .filter { it.type in setOf(TrackingEventType.STAY_CONFIRMED_AUTOMATIC, TrackingEventType.STAY_CONFIRMED_USER) }
            .forEach { event ->
                val stayId = event.stayId ?: return@forEach
                if (stayId in historicalCutoffs) return@forEach
                val anchor = event.sampleId?.let(locationsById::get) ?: return@forEach
                val completion = completions[stayId].orEmpty().asSequence()
                    .mapNotNull { it.sampleId?.let(locationsById::get) }
                    .filter { it.utcMillis >= anchor.utcMillis }
                    .minByOrNull(LocationSample::utcMillis)
                val id = "stay:$stayId"
                val previous = items[id]
                items[id] = JourneyDerivationItem(
                    id = id,
                    kind = DerivationItemKind.STAY,
                    state = if (completion == null) DerivationItemState.ACCEPTED else DerivationItemState.FINALIZED,
                    startUtcMillis = anchor.utcMillis,
                    endUtcMillis = completion?.utcMillis ?: max(previous?.endUtcMillis ?: anchor.utcMillis, nowUtcMillis),
                    anchorSampleId = anchor.id,
                    resultId = stayId,
                    algorithmVersion = previous?.algorithmVersion ?: algorithmVersion,
                    evidenceDigest = previous?.evidenceDigest.orEmpty(),
                    resultRevision = previous?.resultRevision ?: 0,
                    updatedAtUtcMillis = nowUtcMillis,
                )
            }

        snapshot.locations.asSequence().filter { it.id > cursor.locationId }.forEach { sample ->
            val affected = items.values.filter {
                val end = min(it.endUtcMillis + contextMillis, historicalCutoffs[it.resultId] ?: Long.MAX_VALUE)
                sample.utcMillis in (it.startUtcMillis - contextMillis)..end
            }
            if (affected.isEmpty()) {
                val id = "stay:stay-anchor-${sample.id}"
                items.putIfAbsent(id, JourneyDerivationItem(
                    id = id,
                    kind = DerivationItemKind.STAY,
                    state = DerivationItemState.PENDING,
                    startUtcMillis = sample.utcMillis,
                    endUtcMillis = sample.utcMillis,
                    anchorSampleId = sample.id,
                    resultId = "stay-anchor-${sample.id}",
                    algorithmVersion = algorithmVersion,
                    updatedAtUtcMillis = nowUtcMillis,
                ))
            } else affected.forEach { item ->
                if ((item.id in existingIds && item.state == DerivationItemState.FINALIZED) || item.algorithmVersion != algorithmVersion) {
                    items[item.id] = item.copy(
                        state = DerivationItemState.INVALIDATED,
                        nextEvaluationUtcMillis = null,
                        attemptCount = 0,
                        lastError = null,
                        updatedAtUtcMillis = nowUtcMillis,
                    )
                } else if (item.state != DerivationItemState.FINALIZED) {
                    items[item.id] = item.copy(
                        endUtcMillis = max(item.endUtcMillis, sample.utcMillis),
                        updatedAtUtcMillis = nowUtcMillis,
                    )
                }
            }
        }

        val stays = items.values.filter { it.kind == DerivationItemKind.STAY }
            .sortedBy(JourneyDerivationItem::startUtcMillis)
        stays.zipWithNext().forEach { (left, right) ->
            if (right.startUtcMillis <= left.endUtcMillis) return@forEach
            val overlappingMovements = items.values.filter {
                it.kind == DerivationItemKind.MOVEMENT &&
                    it.startUtcMillis < right.startUtcMillis && it.endUtcMillis > left.endUtcMillis
            }
            if (overlappingMovements.isNotEmpty()) {
                overlappingMovements.filter { it.algorithmVersion != algorithmVersion }.forEach { movement ->
                    items[movement.id] = movement.copy(
                        state = DerivationItemState.INVALIDATED,
                        nextEvaluationUtcMillis = null,
                        attemptCount = 0,
                        lastError = null,
                        updatedAtUtcMillis = nowUtcMillis,
                    )
                }
                return@forEach
            }
            val id = "movement:${left.resultId ?: left.id}:${right.resultId ?: right.id}"
            val previous = items[id]
            val boundariesFinal = left.state == DerivationItemState.FINALIZED && right.state == DerivationItemState.FINALIZED
            items[id] = (previous ?: JourneyDerivationItem(
                id = id,
                kind = DerivationItemKind.MOVEMENT,
                state = if (boundariesFinal) DerivationItemState.INVALIDATED else DerivationItemState.PROVISIONAL,
                startUtcMillis = left.endUtcMillis,
                endUtcMillis = right.startUtcMillis,
                resultId = id,
                updatedAtUtcMillis = nowUtcMillis,
            )).copy(
                startUtcMillis = left.endUtcMillis,
                endUtcMillis = right.startUtcMillis,
                state = when {
                    previous == null -> if (boundariesFinal) DerivationItemState.INVALIDATED else DerivationItemState.PROVISIONAL
                    previous.algorithmVersion != algorithmVersion -> DerivationItemState.INVALIDATED
                    previous.state == DerivationItemState.FINALIZED && boundariesFinal -> previous.state
                    else -> previous.state
                },
                updatedAtUtcMillis = nowUtcMillis,
            )
        }

        val evidence = buildList {
            items.values.forEach { item ->
                val start = item.startUtcMillis - contextMillis
                val end = min(item.endUtcMillis + contextMillis, historicalCutoffs[item.resultId] ?: Long.MAX_VALUE)
                snapshot.locations.filter { it.utcMillis in start..end }.forEach { sample ->
                    add(JourneyDerivationEvidence(
                        item.id,
                        DerivationFactType.LOCATION,
                        sample.id,
                        if (sample.id == item.anchorSampleId) DerivationEvidenceRole.ANCHOR else DerivationEvidenceRole.INSIDE,
                        sample.utcMillis,
                    ))
                }
                snapshot.activities.filter { it.utcMillis in start..end }.forEach { activity ->
                    add(JourneyDerivationEvidence(
                        item.id,
                        DerivationFactType.ACTIVITY,
                        activity.id,
                        if (activity.type == MotionType.STILL) DerivationEvidenceRole.STILL else DerivationEvidenceRole.MOVING,
                        activity.utcMillis,
                    ))
                }
                snapshot.events.filter { it.utcMillis in start..end ||
                    (item.resultId !in historicalCutoffs && it.stayId == item.resultId) }.forEach { event ->
                    val role = when (event.type) {
                        TrackingEventType.SYSTEM_BOOT -> DerivationEvidenceRole.BOOT_BOUNDARY
                        TrackingEventType.STAY_CONFIRMED_USER -> DerivationEvidenceRole.USER_CONFIRMATION
                        else -> DerivationEvidenceRole.BOUNDARY
                    }
                    add(JourneyDerivationEvidence(item.id, DerivationFactType.EVENT, event.id, role, event.utcMillis))
                }
            }
        }.distinctBy { listOf(it.itemId, it.factType, it.factId, it.role) }

        val evidenceByItem = evidence.groupBy(JourneyDerivationEvidence::itemId)
        val normalizedItems = items.values.map { item ->
            if (!compareEvidenceDigests) return@map item
            val itemEvidence = evidenceByItem[item.id].orEmpty()
            val digest = evidenceDigest(itemEvidence, algorithmVersion)
            when {
                itemEvidence.isEmpty() && item.algorithmVersion == algorithmVersion -> item
                item.algorithmVersion == algorithmVersion && item.evidenceDigest == digest &&
                    item.state == DerivationItemState.FINALIZED -> item
                item.id in existingIds && item.evidenceDigest != digest &&
                    item.state in setOf(
                        DerivationItemState.ACCEPTED,
                        DerivationItemState.FINALIZED,
                        DerivationItemState.RETRYABLE_FAILURE,
                    ) -> item.copy(
                        state = DerivationItemState.INVALIDATED,
                        nextEvaluationUtcMillis = null,
                        attemptCount = 0,
                        lastError = null,
                        updatedAtUtcMillis = nowUtcMillis,
                    )
                item.id in existingIds && item.evidenceDigest != digest &&
                    item.state in setOf(DerivationItemState.PENDING, DerivationItemState.PROVISIONAL) -> item.copy(
                        nextEvaluationUtcMillis = null,
                        attemptCount = 0,
                        lastError = null,
                        updatedAtUtcMillis = nowUtcMillis,
                    )
                else -> item
            }
        }
        return EvidenceSelection(
            items = normalizedItems.sortedBy(JourneyDerivationItem::startUtcMillis),
            evidence = evidence,
            cursor = JourneyDerivationCursor(
                locationId = max(cursor.locationId, snapshot.locations.maxOfOrNull(LocationSample::id) ?: 0L),
                activityId = max(cursor.activityId, snapshot.activities.maxOfOrNull(ActivityObservation::id) ?: 0L),
                eventId = max(cursor.eventId, snapshot.events.maxOfOrNull(TrackingEvent::id) ?: 0L),
            ),
        )
    }
}

class DefaultIncrementalJourneyDeriver(
    private val algorithmVersion: Int = JOURNEY_ALGORITHM_VERSION,
) : IncrementalJourneyDeriver {
    override fun derive(
        item: JourneyDerivationItem,
        snapshot: JourneyReplaySnapshot,
        evidence: List<JourneyDerivationEvidence>,
        nowUtcMillis: Long,
        zoneId: ZoneId,
        historicalCandidate: Boolean,
    ): IncrementalDerivationEvaluation {
        val digest = evidenceDigest(evidence, algorithmVersion)
        val derived = DefaultJourneyDerivationEngine(algorithmVersion).derive(snapshot, zoneId)
        return when (item.kind) {
            DerivationItemKind.STAY -> {
                val episode = derived.episodes.firstOrNull {
                    (!historicalCandidate || !it.isOngoing) &&
                        (it.id == item.resultId || it.anchorSampleId == item.anchorSampleId)
                }
                if (episode == null) {
                    val next = if (nowUtcMillis - item.startUtcMillis >= StayDetectionConfig().confirmationSpanMillis) {
                        Long.MAX_VALUE
                    } else item.startUtcMillis + StayDetectionConfig().confirmationSpanMillis
                    IncrementalDerivationEvaluation(item.copy(
                        state = if (evidence.size > 1) DerivationItemState.PROVISIONAL else DerivationItemState.PENDING,
                        algorithmVersion = algorithmVersion,
                        evidenceDigest = digest,
                        nextEvaluationUtcMillis = next,
                        updatedAtUtcMillis = nowUtcMillis,
                    ))
                } else {
                    val slices = derived.dailySegments.filter { it.episodeId == episode.id }
                    IncrementalDerivationEvaluation(
                        item = item.copy(
                            state = if (episode.isOngoing) DerivationItemState.ACCEPTED else DerivationItemState.FINALIZED,
                            startUtcMillis = episode.startUtcMillis,
                            endUtcMillis = episode.endUtcMillis,
                            anchorSampleId = episode.anchorSampleId,
                            resultId = episode.id,
                            algorithmVersion = algorithmVersion,
                            evidenceDigest = digest,
                            nextEvaluationUtcMillis = null,
                            attemptCount = 0,
                            lastError = null,
                            resultRevision = item.resultRevision + 1,
                            updatedAtUtcMillis = nowUtcMillis,
                        ),
                        episodes = listOf(episode),
                        segments = slices,
                        disposition = DerivationDisposition.SUPPORTED,
                    )
                }
            }
            DerivationItemKind.MOVEMENT -> {
                val segments = derived.dailySegments.filter {
                    it.kind == SegmentKind.MOVEMENT &&
                        it.startUtcMillis < item.endUtcMillis && it.endUtcMillis > item.startUtcMillis
                }.mapNotNull { segment ->
                    val start = max(segment.startUtcMillis, item.startUtcMillis)
                    val end = min(segment.endUtcMillis, item.endUtcMillis)
                    segment.takeIf { end > start }?.let { clipMovement(it, start, end) }
                }
                val unresolved = uncoveredTimeRanges(item.startUtcMillis, item.endUtcMillis,
                    segments.map { it.startUtcMillis to it.endUtcMillis } +
                        derived.dailySegments.filter { it.kind == SegmentKind.STAY }.map { it.startUtcMillis to it.endUtcMillis })
                val refuted = segments.isEmpty() && canRefuteMovementRange(snapshot, item.startUtcMillis, item.endUtcMillis)
                val finalized = segments.isNotEmpty() && unresolved.isEmpty() && segments.all {
                    it.startBoundaryQuality == BoundaryQuality.EXACT && it.endBoundaryQuality == BoundaryQuality.EXACT
                }
                IncrementalDerivationEvaluation(
                    item = item.copy(
                        state = if (finalized) DerivationItemState.FINALIZED else DerivationItemState.PROVISIONAL,
                        algorithmVersion = algorithmVersion,
                        evidenceDigest = digest,
                        nextEvaluationUtcMillis = if (finalized) null else Long.MAX_VALUE,
                        attemptCount = 0,
                        lastError = null,
                        resultRevision = item.resultRevision + if (segments.isEmpty()) 0 else 1,
                        updatedAtUtcMillis = nowUtcMillis,
                    ),
                    segments = segments,
                    disposition = when {
                        segments.isNotEmpty() -> DerivationDisposition.SUPPORTED
                        refuted -> DerivationDisposition.REFUTED
                        else -> DerivationDisposition.INSUFFICIENT
                    },
                    unresolvedRanges = unresolved,
                )
            }
        }
    }
}

/** Unknown time stays unknown; task completion is not inferred from one nonempty leg. */
internal fun uncoveredTimeRanges(start: Long, end: Long, covered: List<Pair<Long, Long>>): List<LongRange> {
    var cursor = start
    return buildList {
        for ((left, right) in covered.sortedWith(compareBy<Pair<Long, Long>> { it.first }.thenBy { it.second })) {
            if (right <= cursor || left >= end) continue
            if (left > cursor) add(cursor until min(left, end))
            cursor = max(cursor, right.coerceAtMost(end))
        }
        if (cursor < end) add(cursor until end)
    }
}

/** Clip metrics at their measured edges, never at a whole journey's duration ratio. */
internal fun clipMovementCoverage(span: MovementCoverageSpan, start: Long, end: Long): MovementCoverageSpan? {
    val left = max(start, span.startUtcMillis)
    val right = min(end, span.endUtcMillis)
    if (right <= left) return null
    if (left == span.startUtcMillis && right == span.endUtcMillis) return span
    val duration = (span.endUtcMillis - span.startUtcMillis).coerceAtLeast(1L).toDouble()
    val timedEdge = span.type == MovementCoverageType.OBSERVED_ROUTE && span.geometry.size == 2
    fun interpolate(time: Long): GeoPoint {
        val fraction = (time - span.startUtcMillis) / duration
        val a = span.geometry.first()
        val b = span.geometry.last()
        // Short sampled edges can be interpolated; unknown gaps cannot.
        val longitudeDelta = ((b.longitude - a.longitude + 540.0) % 360.0) - 180.0
        return GeoPoint(a.latitude + (b.latitude - a.latitude) * fraction,
            ((a.longitude + longitudeDelta * fraction + 540.0) % 360.0) - 180.0)
    }
    return span.copy(
        startUtcMillis = left, endUtcMillis = right,
        observedDistanceMeters = if (timedEdge) span.observedDistanceMeters * (right - left) / duration else 0.0,
        // The endpoint lower bound belongs to the whole bracket, not any arbitrary subrange.
        minimumDistanceMeters = 0.0,
        geometry = if (timedEdge) listOf(interpolate(left), interpolate(right)) else emptyList(),
        startSampleId = span.startSampleId.takeIf { left == span.startUtcMillis },
        endSampleId = span.endSampleId.takeIf { right == span.endUtcMillis },
        startBoundaryQuality = if (left == span.startUtcMillis) span.startBoundaryQuality else BoundaryQuality.APPROXIMATE,
        endBoundaryQuality = if (right == span.endUtcMillis) span.endBoundaryQuality else BoundaryQuality.APPROXIMATE,
    )
}

internal fun effectiveEvidenceInvalidationRangeEnd(
    candidate: JourneyDerivationItem,
    manifestEndUtcMillis: Long?,
    historicalCutoffUtcMillis: Long?,
    nowUtcMillis: Long,
    contextMillis: Long = DerivationWindowPolicy.CONTEXT_MILLIS,
): Long {
    val logicalEnd = minOf(
        candidate.endUtcMillis + contextMillis,
        historicalCutoffUtcMillis ?: Long.MAX_VALUE,
        nowUtcMillis,
    )
    return if (manifestEndUtcMillis == null) logicalEnd else max(manifestEndUtcMillis, logicalEnd)
}

internal fun clipMovement(segment: JourneySegment, start: Long, end: Long): JourneySegment {
    if (start == segment.startUtcMillis && end == segment.endUtcMillis) return segment
    val coverage = segment.coverageSpans.mapNotNull { clipMovementCoverage(it, start, end) }
    return segment.copy(
        startUtcMillis = start, endUtcMillis = end,
        distanceMeters = coverage.sumOf(MovementCoverageSpan::observedDistanceMeters),
        minimumDistanceMeters = coverage.maxOfOrNull(MovementCoverageSpan::minimumDistanceMeters) ?: 0.0,
        simplifiedRoute = coverage.filter { it.type == MovementCoverageType.OBSERVED_ROUTE }
            .flatMap(MovementCoverageSpan::geometry).distinct(),
        isOngoing = segment.isOngoing && end == segment.endUtcMillis,
        coverageSpans = coverage,
        startBoundaryQuality = if (start == segment.startUtcMillis) segment.startBoundaryQuality else BoundaryQuality.APPROXIMATE,
        endBoundaryQuality = if (end == segment.endUtcMillis) segment.endBoundaryQuality else BoundaryQuality.APPROXIMATE,
    )
}

internal fun uncoveredMovement(
    segment: JourneySegment,
    published: List<Pair<Long, Long>>,
): List<JourneySegment> {
    var start = segment.startUtcMillis
    return buildList {
        for ((left, right) in published.sortedBy { it.first }) {
            if (right <= start || left >= segment.endUtcMillis) continue
            if (left > start) add(clipMovement(segment, start, left))
            start = max(start, right)
        }
        if (start < segment.endUtcMillis) add(clipMovement(segment, start, segment.endUtcMillis))
    }
}

internal fun reconcileMovementProposals(
    proposals: List<JourneySegment>,
    protected: List<Pair<Long, Long>>,
): List<JourneySegment> {
    val occupied = protected.toMutableList()
    val reconciled = proposals.sortedWith(
        compareByDescending<JourneySegment> { it.algorithmVersion }
            .thenByDescending { it.coverageSpans.any { span -> span.type == MovementCoverageType.OBSERVED_ROUTE } }
            .thenByDescending { it.confidence }
            .thenBy { it.startUtcMillis }.thenBy { it.endUtcMillis }
            .thenBy { it.id }.thenBy { it.derivationItemId.orEmpty() },
    ).flatMap { proposal ->
        uncoveredMovement(proposal, occupied).map { piece ->
            occupied += piece.startUtcMillis to piece.endUtcMillis
            piece.copy(id = "${proposal.id}:part:${piece.startUtcMillis}:${piece.endUtcMillis}")
        }
    }.sortedBy(JourneySegment::startUtcMillis)
    val latestProtectedStart = protected.maxOfOrNull { it.first } ?: Long.MIN_VALUE
    val latestProtectedEnd = protected.maxOfOrNull { it.second } ?: Long.MIN_VALUE
    return reconciled.mapIndexed { index, segment ->
        if (!segment.isOngoing) segment
        else {
            val hasLaterMovement = index < reconciled.lastIndex
            val hasLaterProtected = latestProtectedStart >= segment.endUtcMillis ||
                latestProtectedEnd > segment.endUtcMillis
            if (hasLaterMovement || hasLaterProtected) segment.copy(isOngoing = false) else segment
        }
    }
}

internal fun evidenceDigest(evidence: List<JourneyDerivationEvidence>, algorithmVersion: Int): String {
    val value = buildString {
        append(algorithmVersion)
        evidence.sortedWith(compareBy<JourneyDerivationEvidence> { it.factType.name }.thenBy { it.factId }.thenBy { it.role.name })
            .forEach { append('|').append(it.factType).append(':').append(it.factId).append(':').append(it.role) }
    }
    return MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
}

internal fun retryDelayMillis(attemptCount: Int): Long = when (attemptCount) {
    0 -> 60_000L
    1 -> 5 * 60_000L
    2 -> 30 * 60_000L
    else -> 6 * 60 * 60_000L
}

internal fun wouldDegradeCompletedStay(existingWasCompleted: Boolean, replacement: List<VisitEpisode>): Boolean =
    existingWasCompleted && replacement.any(VisitEpisode::isOngoing)
