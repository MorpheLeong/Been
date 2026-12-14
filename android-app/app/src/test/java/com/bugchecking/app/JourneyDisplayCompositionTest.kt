package com.bugchecking.app

import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class JourneyDisplayCompositionTest {
    private val zone = ZoneId.of("UTC")
    private fun move(id: String, start: Long, end: Long, mode: MotionType = MotionType.BICYCLE) =
        JourneySegment(id, start * 60_000, end * 60_000, SegmentKind.MOVEMENT, mode, 85, 100.0, 20,
            coverageSpans = listOf(MovementCoverageSpan("edge-$id", id, 0, start * 60_000, end * 60_000,
                MovementCoverageType.OBSERVED_ROUTE, 85, observedDistanceMeters = 100.0)))
    private fun stay(id: String, start: Long, end: Long) =
        JourneySegment(id, start * 60_000, end * 60_000, SegmentKind.STAY, MotionType.STILL, 85, 0.0, 20)
    private fun edit(s: JourneySegment, suppressed: Boolean = true) =
        StayUserEdit(s.id, "place", s.startUtcMillis, 10.0, 20.0, 10f, suppressed = suppressed, updatedAtUtcMillis = 0L)
    private fun compose(rows: List<JourneySegment>, edits: Map<String, StayUserEdit> = emptyMap(), checks: List<Long> = emptyList()) =
        composeJourneyDisplay(rows, edits, checks, zone)

    @Test fun ignoredPauseProduces14MinuteJourneyButOnly12MinutesOfSupportedMovement() {
        val a = move("a", 0, 5); val hidden = stay("ignored", 5, 7); val b = move("b", 7, 14)
        val originals = listOf(a, hidden, b)
        val edits = mapOf(hidden.id to edit(hidden))
        val result = compose(originals, edits).single()
        assertEquals(14 * 60_000L, result.elapsedMillis)
        assertEquals(12 * 60_000L, result.supportedMovingMillis)
        assertEquals(200.0, result.observedDistanceMeters, 0.0)
        assertEquals(listOf(hidden), result.ignoredStays)
        assertEquals(listOf(a, b), result.sources)
        assertSame(b, result.editingSource("b"))
        assertEquals(7 * 60_000L, result.editingSource("b").startUtcMillis)
        assertEquals(listOf(a, hidden, b), originals)
        assertEquals(edit(hidden), edits[hidden.id])
        assertEquals(edits, result.userEdits)
        assertEquals(2 * 60_000L, result.ignoredMillis)
        assertEquals(0L, result.unresolvedMillis)
    }
    @Test fun differentModesRemainIndividuallyEditableAndCorrectionIsPreserved() {
        val a = move("a", 0, 5, MotionType.WALKING)
        val b = move("b", 5, 10).copy(inferenceSource = SegmentInferenceSource.USER_CORRECTION, confidence = 100)
        val result = compose(listOf(a, b))
        assertEquals(2, result.size)
        assertEquals(listOf(MotionType.WALKING, MotionType.BICYCLE), result.map { it.sources.single().motionType })
        assertSame(b, result[1].editingSource("b"))
        assertEquals(SegmentInferenceSource.USER_CORRECTION, result[1].editingSource("b").inferenceSource)
    }
    @Test fun adjacentUnnamedStaysMergeWhileTripSeparatedStaysRemainSeparate() {
        assertEquals(3, compose(listOf(stay("home1", 0, 5), move("trip", 5, 7), stay("home2", 7, 12))).size)
        val merged = compose(listOf(stay("a", 0, 5), stay("b", 5, 10))).single()
        assertEquals(0L, merged.startUtcMillis)
        assertEquals(10 * 60_000L, merged.endUtcMillis)
        assertEquals(listOf("a", "b"), merged.sources.map { it.id })
    }
    @Test fun ignoredStayBetweenCompatibleStaysMergesIntoOneContinuousStay() {
        val hidden = stay("ignored", 5, 7)
        val result = compose(listOf(stay("a", 0, 5), hidden, stay("b", 7, 12)), mapOf(hidden.id to edit(hidden)))
        val merged = result.single()
        assertEquals(0L, merged.startUtcMillis)
        assertEquals(12 * 60_000L, merged.endUtcMillis)
        assertEquals(listOf("a", "b"), merged.sources.map { it.id })
        assertEquals(listOf(hidden), merged.ignoredStays)
    }
    @Test fun mixedNeighborsPreferStaySideAndDoNotInflateMovement() {
        val hidden = stay("ignored", 5, 7)
        val result = compose(listOf(move("a", 0, 5), hidden, stay("b", 7, 12)), mapOf(hidden.id to edit(hidden)))
        assertEquals(2, result.size)
        assertFalse(result.last().isMovement)
        assertEquals(listOf(hidden), result.last().ignoredStays)
    }
    @Test fun trailingIgnoredStayUsesPreviousAndIsolatedIgnoreDisappears() {
        val hidden = stay("ignored", 5, 7)
        assertEquals(7 * 60_000L, compose(listOf(move("a", 0, 5), hidden), mapOf(hidden.id to edit(hidden))).single().endUtcMillis)
        assertTrue(compose(listOf(hidden), mapOf(hidden.id to edit(hidden))).isEmpty())
    }
    @Test fun gapsAndIndependentCheckInsPreventCombination() {
        assertEquals(2, compose(listOf(move("a", 0, 5), move("b", 7, 10))).size)
        assertEquals(2, compose(listOf(move("a", 0, 5), move("b", 5, 10)), checks = listOf(5 * 60_000L)).size)
        val hidden = stay("ignored", 5, 7)
        assertEquals(2, compose(listOf(move("a", 0, 5), hidden, move("b", 7, 10)),
            mapOf(hidden.id to edit(hidden)), listOf(6 * 60_000L)).size)
    }
    @Test fun stayWithExplicitCustomDurationIsNotExtendedByAnIgnoredNeighbor() {
        val hidden = stay("ignored", 5, 7); val next = stay("edited", 7, 10)
        val result = compose(
            listOf(hidden, next),
            mapOf(hidden.id to edit(hidden), next.id to edit(next, false).copy(stayDurationSeconds = 180L)),
        ).single()
        assertEquals(7 * 60_000L, result.startUtcMillis)
        assertTrue(result.ignoredStays.isEmpty())
    }
    @Test fun crossDaySlicesRemainDailyAndSortingIsDeterministic() {
        val a = stay("episode@day1", 1430, 1440).copy(episodeId = "episode")
        val b = stay("episode@day2", 1440, 1450).copy(episodeId = "episode")
        assertEquals(2, compose(listOf(a, b)).size)
        assertEquals(compose(listOf(a, b)), compose(listOf(b, a)))
        val hidden = stay("ignored", 5, 7)
        val rows = listOf(move("a", 0, 5), hidden, move("b", 7, 14))
        assertEquals(compose(rows, mapOf(hidden.id to edit(hidden))), compose(rows.reversed(), mapOf(hidden.id to edit(hidden))))
    }
    @Test fun independentMeaningfulStayAlwaysSeparatesJourneys() {
        assertEquals(3, compose(listOf(move("a", 0, 5), stay("shop", 5, 7), move("b", 7, 10))).size)
    }
    @Test fun contextCaptionSeparatesIgnoredTimeFromSupportedMovement() {
        val a = move("a", 0, 5); val hidden = stay("hidden", 5, 7); val b = move("b", 7, 14)
        val event = compose(listOf(a, hidden, b), mapOf(hidden.id to edit(hidden))).single()
        val text = journeyContextText(event)
        assertTrue(text.contains("记录跨度14 分钟"))
        assertTrue(text.contains("有定位支持12 分钟"))
        assertTrue(text.contains("已忽略停留2 分钟"))
        assertEquals(listOf(a, b), event.sources)
    }
    @Test fun endpointUnknownIsNotRenderedAsConfirmedWalkingOrMovingDuration() {
        val source = move("endpoint", 0, 10, MotionType.UNKNOWN)
        val endpoint = source.copy(coverageSpans = source.coverageSpans.map { it.copy(type = MovementCoverageType.ENDPOINT_INFERRED) })
        assertTrue(movementLineText(endpoint).contains("方式待确认"))
        assertTrue(movementLineText(endpoint).contains("时长未确定"))
        assertFalse(movementLineText(endpoint).contains("步行"))
        assertFalse(movementLineText(endpoint).contains("10 分钟"))
    }
    @Test fun partialRouteDoesNotClaimEntireEnvelopeAsMovingTime() {
        val source = move("partial", 0, 10)
        val partial = source.copy(coverageSpans = listOf(source.coverageSpans.single().copy(endUtcMillis = 3 * 60_000L),
            source.coverageSpans.single().copy(id="unrecorded", startUtcMillis=3 * 60_000L, type=MovementCoverageType.ENDPOINT_INFERRED)))
        assertTrue(movementTimingText(partial).contains("已记录移动3 分钟"))
        assertTrue(movementTimingText(partial).contains("其余时长未确定"))
        assertFalse(movementTimingText(partial).contains("10 分钟"))
    }
}
