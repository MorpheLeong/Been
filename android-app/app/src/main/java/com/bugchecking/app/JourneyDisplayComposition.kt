package com.bugchecking.app

import java.time.Instant
import java.time.ZoneId

/** Presentation only. Sources are the original immutable formal objects, never extended copies. */
internal data class JourneyDisplayEvent(
    val sources: List<JourneySegment>,
    val ignoredStays: List<JourneySegment> = emptyList(),
    val userEdits: Map<String, StayUserEdit> = emptyMap(),
) {
    val startUtcMillis: Long get() = (sources + ignoredStays).minOf { it.startUtcMillis }
    val endUtcMillis: Long get() = (sources + ignoredStays).maxOf { it.endUtcMillis }
    val elapsedMillis: Long get() = endUtcMillis - startUtcMillis
    val supportedMovingMillis: Long get() = sources.sumOf { it.spatiallySupportedMovingMillis() }
    val recordedDistanceMeters: Double get() = sources.sumOf { it.distanceMeters }
    val observedDistanceMeters: Double get() = sources.flatMap { it.coverageSpans }
        .filter { it.type == MovementCoverageType.OBSERVED_ROUTE }.sumOf { it.observedDistanceMeters }
    val ignoredMillis: Long get() = ignoredStays.sumOf { it.endUtcMillis - it.startUtcMillis }
    val unresolvedMillis: Long get() = (elapsedMillis - supportedMovingMillis - ignoredMillis -
        sources.filter { it.kind == SegmentKind.STAY }.sumOf { it.endUtcMillis - it.startUtcMillis }).coerceAtLeast(0L)
    val sourceRevisions: Map<String, Int> get() = (sources + ignoredStays).associate { it.id to it.revision }
    val key: String get() = "display:" + sources.joinToString("|") { it.id }
    val isMovement: Boolean get() = sources.all { it.kind == SegmentKind.MOVEMENT }
    fun editingSource(id: String): JourneySegment = sources.single { it.id == id }
}

/** Exact adjacency is deliberate: no raw evidence interpretation, gap filling or stay merging. */
internal fun composeJourneyDisplay(
    segments: List<JourneySegment>, edits: Map<String, StayUserEdit>,
    checkInTimes: List<Long> = emptyList(), zone: ZoneId = ZoneId.systemDefault(),
): List<JourneyDisplayEvent> {
    fun day(s: JourneySegment) = Instant.ofEpochMilli(s.startUtcMillis).atZone(zone).toLocalDate()
    fun blocked(start: Long, end: Long) = checkInTimes.any { it in start..end }
    val ordered = segments.sortedWith(compareBy<JourneySegment> { it.startUtcMillis }.thenBy { it.endUtcMillis }.thenBy { it.id })
    return ordered.groupBy(::day).values.flatMap { daily ->
        val ignored = daily.filter { it.kind == SegmentKind.STAY && edits[it.id]?.suppressed == true }.toSet()
        val events = daily.filter { it.kind != SegmentKind.GAP && it !in ignored }
            .map { JourneyDisplayEvent(listOf(it)) }.toMutableList()
        var index = 0
        while (index < daily.size) {
            if (daily[index] !in ignored) { index++; continue }
            val startIndex = index
            while (index + 1 < daily.size && daily[index + 1] in ignored &&
                daily[index].endUtcMillis == daily[index + 1].startUtcMillis) index++
            val hidden = daily.subList(startIndex, index + 1)
            val leftSource = daily.getOrNull(startIndex - 1)
            val rightSource = daily.getOrNull(index + 1)
            fun eligible(source: JourneySegment?, left: Boolean): Int {
                if (source == null || source.kind == SegmentKind.GAP || source in ignored) return -1
                if (source.kind == SegmentKind.STAY && edits[source.id] != null) return -1
                val a = if (left) source.endUtcMillis else hidden.last().endUtcMillis
                val b = if (left) hidden.first().startUtcMillis else source.startUtcMillis
                if (a != b || blocked(minOf(source.startUtcMillis, hidden.first().startUtcMillis), maxOf(source.endUtcMillis, hidden.last().endUtcMillis))) return -1
                return events.indexOfFirst { source in it.sources }
            }
            val left = eligible(leftSource, true)
            val right = eligible(rightSource, false)
            if (left >= 0 && right >= 0 && left != right && events[left].isMovement && events[right].isMovement) {
                val merged = JourneyDisplayEvent(events[left].sources + events[right].sources,
                    events[left].ignoredStays + hidden + events[right].ignoredStays)
                events[left] = merged; events.removeAt(right)
            } else {
                val target = if (right >= 0) right else left
                if (target >= 0) events[target] = events[target].copy(ignoredStays = events[target].ignoredStays + hidden)
            }
            index++
        }
        events.sortedBy { it.startUtcMillis }.fold(mutableListOf<JourneyDisplayEvent>()) { result, next ->
            val previous = result.lastOrNull()
            if (previous != null && previous.isMovement && next.isMovement &&
                previous.endUtcMillis == next.startUtcMillis && !blocked(previous.startUtcMillis, next.endUtcMillis)) {
                result[result.lastIndex] = JourneyDisplayEvent(previous.sources + next.sources, previous.ignoredStays + next.ignoredStays)
            } else result += next
            result
        }
    }.map { event -> event.copy(userEdits = edits.filterKeys { id ->
        (event.sources + event.ignoredStays).any { it.id == id }
    }) }.sortedWith(compareBy<JourneyDisplayEvent> { it.startUtcMillis }.thenBy { it.key })
}
