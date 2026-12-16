package com.bugchecking.app

import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineCardOverlayTest {
    private val utc = ZoneOffset.UTC

    private fun utcMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute).toInstant(utc).toEpochMilli()

    private fun staySegment(
        id: String,
        startUtcMillis: Long,
        endUtcMillis: Long,
        ongoing: Boolean = false,
        localDate: LocalDate? = null,
        startQuality: BoundaryQuality = BoundaryQuality.EXACT,
        endQuality: BoundaryQuality = BoundaryQuality.EXACT,
    ): JourneySegment = JourneySegment(
        id = id,
        startUtcMillis = startUtcMillis,
        endUtcMillis = endUtcMillis,
        kind = SegmentKind.STAY,
        motionType = MotionType.STILL,
        confidence = 90,
        distanceMeters = 0.0,
        algorithmVersion = 20,
        isOngoing = ongoing,
        localDate = localDate,
        startBoundaryQuality = startQuality,
        endBoundaryQuality = endQuality,
    )

    private fun movementSegment(
        id: String,
        startUtcMillis: Long,
        endUtcMillis: Long,
        motionType: MotionType = MotionType.WALKING,
        confidence: Int = 85,
        distanceMeters: Double = 500.0,
        minimumDistanceMeters: Double = 0.0,
        inferenceSource: SegmentInferenceSource = SegmentInferenceSource.ALGORITHM,
        ongoing: Boolean = false,
        startQuality: BoundaryQuality = BoundaryQuality.EXACT,
        endQuality: BoundaryQuality = BoundaryQuality.EXACT,
        coverageSpans: List<MovementCoverageSpan> = emptyList(),
    ): JourneySegment = JourneySegment(
        id = id,
        startUtcMillis = startUtcMillis,
        endUtcMillis = endUtcMillis,
        kind = SegmentKind.MOVEMENT,
        motionType = motionType,
        confidence = confidence,
        distanceMeters = distanceMeters,
        algorithmVersion = 20,
        inferenceSource = inferenceSource,
        isOngoing = ongoing,
        minimumDistanceMeters = minimumDistanceMeters,
        startBoundaryQuality = startQuality,
        endBoundaryQuality = endQuality,
        coverageSpans = coverageSpans,
    )

    private fun stayEdit(
        segmentId: String,
        name: String = "测试地点",
        arrivalUtcMillis: Long = utcMillis(2026, 5, 1, 9, 0),
        address: String? = null,
        stayDurationSeconds: Long? = null,
        suppressed: Boolean = false,
    ): StayUserEdit = StayUserEdit(
        segmentId = segmentId,
        name = name,
        arrivalUtcMillis = arrivalUtcMillis,
        latitude = 10.0,
        longitude = 20.0,
        accuracyMeters = 12f,
        address = address,
        stayDurationSeconds = stayDurationSeconds,
        suppressed = suppressed,
        updatedAtUtcMillis = 0L,
    )

    @Test
    fun `shouldConfirmMovementCorrection truth table`() {
        val t0 = utcMillis(2026, 5, 1, 8, 0)
        val t1 = utcMillis(2026, 5, 1, 8, 20)

        val unknownHigh = movementSegment("u-hi", t0, t1, MotionType.UNKNOWN, confidence = 95, inferenceSource = SegmentInferenceSource.ALGORITHM)
        val unknownLow = movementSegment("u-lo", t0, t1, MotionType.UNKNOWN, confidence = 20, inferenceSource = SegmentInferenceSource.ALGORITHM)
        val knownBoundary60 = movementSegment("k-60", t0, t1, MotionType.WALKING, confidence = 60, inferenceSource = SegmentInferenceSource.ALGORITHM)
        val knownHigh = movementSegment("k-85", t0, t1, MotionType.VEHICLE, confidence = 85, inferenceSource = SegmentInferenceSource.ALGORITHM)
        val knownLow59 = movementSegment("k-59", t0, t1, MotionType.WALKING, confidence = 59, inferenceSource = SegmentInferenceSource.ALGORITHM)
        val userCorrected = movementSegment("u-corr", t0, t1, MotionType.BICYCLE, confidence = 100, inferenceSource = SegmentInferenceSource.USER_CORRECTION)

        assertFalse(shouldConfirmMovementCorrection(unknownHigh, MotionType.WALKING))
        assertFalse(shouldConfirmMovementCorrection(unknownLow, MotionType.VEHICLE))
        assertFalse(shouldConfirmMovementCorrection(knownHigh, MotionType.VEHICLE))
        assertTrue(shouldConfirmMovementCorrection(knownBoundary60, MotionType.BICYCLE))
        assertTrue(shouldConfirmMovementCorrection(knownHigh, MotionType.UNKNOWN))
        assertFalse(shouldConfirmMovementCorrection(knownLow59, MotionType.BICYCLE))
        assertFalse(shouldConfirmMovementCorrection(userCorrected, MotionType.WALKING))
    }

    @Test
    fun `createStayOverlayState handles single merged unsorted and excludes ignored segments`() {
        val s1 = staySegment("s1", utcMillis(2026, 5, 1, 9, 0), utcMillis(2026, 5, 1, 10, 0))
        val s2 = staySegment("s2", utcMillis(2026, 5, 1, 10, 5), utcMillis(2026, 5, 1, 11, 0))
        val ignoredStay = staySegment("s-ign", utcMillis(2026, 5, 1, 10, 1), utcMillis(2026, 5, 1, 10, 4))
        val ignoredMove = movementSegment("m-ign", utcMillis(2026, 5, 1, 10, 0), utcMillis(2026, 5, 1, 10, 1))

        val single = createStayOverlayState(LifeTimelineEntry.Segment(s1))
        assertEquals(TimelineCardOverlayState.Stay(listOf("s1")), single)

        val mergedEvent = JourneyDisplayEvent(
            sources = listOf(s2, s1, s1),
            ignoredStays = listOf(ignoredStay),
            ignoredMovements = listOf(ignoredMove),
        )
        val merged = createStayOverlayState(LifeTimelineEntry.Segment(s2, display = mergedEvent))
        assertEquals(TimelineCardOverlayState.Stay(listOf("s1", "s2")), merged)

        val movementOnly = createStayOverlayState(LifeTimelineEntry.Segment(ignoredMove))
        assertNull(movementOnly)
    }

    @Test
    fun `createMovementOverlayState sorts ascending filters non-movement and deduplicates`() {
        val m1 = movementSegment("m1", utcMillis(2026, 5, 1, 8, 0), utcMillis(2026, 5, 1, 8, 10))
        val m2 = movementSegment("m2", utcMillis(2026, 5, 1, 8, 11), utcMillis(2026, 5, 1, 8, 25))
        val stay = staySegment("s1", utcMillis(2026, 5, 1, 8, 10), utcMillis(2026, 5, 1, 8, 11))

        assertEquals(
            TimelineCardOverlayState.Movement(listOf("m1", "m2")),
            createMovementOverlayState(listOf(m2, stay, m1, m2)),
        )
        assertNull(createMovementOverlayState(listOf(stay)))
        assertNull(createMovementOverlayState(emptyList()))
    }

    @Test
    fun `movementDisplayRuns groups consecutive same-mode runs in ascending chronological order`() {
        val w1 = movementSegment("w1", utcMillis(2026, 5, 1, 8, 0), utcMillis(2026, 5, 1, 8, 5), MotionType.WALKING)
        val w2 = movementSegment("w2", utcMillis(2026, 5, 1, 8, 6), utcMillis(2026, 5, 1, 8, 10), MotionType.WALKING)
        val b1 = movementSegment("b1", utcMillis(2026, 5, 1, 8, 11), utcMillis(2026, 5, 1, 8, 20), MotionType.BICYCLE)
        val w3 = movementSegment("w3", utcMillis(2026, 5, 1, 8, 21), utcMillis(2026, 5, 1, 8, 26), MotionType.WALKING)

        val singleModeRuns = movementDisplayRuns(JourneyDisplayEvent(sources = listOf(w2, w1)))
        assertEquals(1, singleModeRuns.size)
        assertEquals(listOf("w1", "w2"), singleModeRuns.single().map(JourneySegment::id))

        val multiModeRuns = movementDisplayRuns(JourneyDisplayEvent(sources = listOf(w3, b1, w2, w1)))
        assertEquals(3, multiModeRuns.size)
        assertEquals(listOf("w1", "w2"), multiModeRuns[0].map(JourneySegment::id))
        assertEquals(listOf("b1"), multiModeRuns[1].map(JourneySegment::id))
        assertEquals(listOf("w3"), multiModeRuns[2].map(JourneySegment::id))
    }

    @Test
    fun `resolveStayOverlayPages and resolveMovementOverlayPages filter invalid suppressed and preserve ascending order`() {
        val s1 = staySegment("s1", utcMillis(2026, 5, 1, 9, 0), utcMillis(2026, 5, 1, 10, 0))
        val s2 = staySegment("s2", utcMillis(2026, 5, 1, 11, 0), utcMillis(2026, 5, 1, 12, 0))
        val sSup = staySegment("s-sup", utcMillis(2026, 5, 1, 10, 0), utcMillis(2026, 5, 1, 11, 0))
        val m1 = movementSegment("m1", utcMillis(2026, 5, 1, 8, 0), utcMillis(2026, 5, 1, 8, 15))
        val m2 = movementSegment("m2", utcMillis(2026, 5, 1, 8, 16), utcMillis(2026, 5, 1, 8, 30))
        val mSup = movementSegment("m-sup", utcMillis(2026, 5, 1, 8, 31), utcMillis(2026, 5, 1, 8, 40))

        val allSegments = listOf(s2, m2, s1, m1, sSup, mSup)
        val regions = mapOf("s1" to StayRegion("s1", 10.0, 20.0, 30.0, "一楼大厅"))
        val edits = mapOf(
            "s-sup" to stayEdit("s-sup", suppressed = true),
            "m-sup" to stayEdit("m-sup", suppressed = true),
            "s2" to stayEdit("s2", name = "二楼书店"),
        )

        val stayPages = resolveStayOverlayPages(
            segmentIds = listOf("s2", "missing", "m1", "s-sup", "s1", "s1"),
            segments = allSegments,
            regions = regions,
            edits = edits,
        )
        assertEquals(listOf("s1", "s2"), stayPages.map { it.segment.id })
        assertEquals("一楼大厅", stayPages[0].region?.placeName)
        assertEquals("二楼书店", stayPages[1].edit?.name)

        val movePages = resolveMovementOverlayPages(
            segmentIds = listOf("m2", "missing", "s1", "m-sup", "m1", "m2"),
            segments = allSegments,
            edits = edits,
        )
        assertEquals(listOf("m1", "m2"), movePages.map(JourneySegment::id))
    }

    @Test
    fun `reconcileOverlayState handles unchanged partial shrinkage and full invalidation`() {
        val s1 = staySegment("s1", utcMillis(2026, 5, 1, 9, 0), utcMillis(2026, 5, 1, 10, 0))
        val s2 = staySegment("s2", utcMillis(2026, 5, 1, 10, 5), utcMillis(2026, 5, 1, 11, 0))
        val m1 = movementSegment("m1", utcMillis(2026, 5, 1, 8, 0), utcMillis(2026, 5, 1, 8, 15))
        val m2 = movementSegment("m2", utcMillis(2026, 5, 1, 8, 16), utcMillis(2026, 5, 1, 8, 30))

        assertNull(reconcileOverlayState(null, listOf(s1), emptyMap()))

        val stayState = TimelineCardOverlayState.Stay(listOf("s1", "s2"))
        assertSame(stayState, reconcileOverlayState(stayState, listOf(s1, s2), emptyMap()))
        assertEquals(
            TimelineCardOverlayState.Stay(listOf("s2")),
            reconcileOverlayState(stayState, listOf(s1, s2), mapOf("s1" to stayEdit("s1", suppressed = true))),
        )
        assertNull(reconcileOverlayState(stayState, emptyList(), emptyMap()))

        val moveState = TimelineCardOverlayState.Movement(listOf("m1", "m2"))
        assertSame(moveState, reconcileOverlayState(moveState, listOf(m1, m2), emptyMap()))
        assertEquals(
            TimelineCardOverlayState.Movement(listOf("m1")),
            reconcileOverlayState(moveState, listOf(m1), emptyMap()),
        )
        assertNull(
            reconcileOverlayState(
                moveState,
                listOf(m1, m2),
                mapOf(
                    "m1" to stayEdit("m1", suppressed = true),
                    "m2" to stayEdit("m2", suppressed = true),
                ),
            ),
        )
    }

    @Test
    fun `overlayStateAfterMovementCorrected closes single and keeps multi open`() {
        val single = TimelineCardOverlayState.Movement(listOf("m1"))
        val multi = TimelineCardOverlayState.Movement(listOf("m1", "m2"))
        val stay = TimelineCardOverlayState.Stay(listOf("s1"))

        assertNull(overlayStateAfterMovementCorrected(single))
        assertSame(multi, overlayStateAfterMovementCorrected(multi))
        assertSame(stay, overlayStateAfterMovementCorrected(stay))
        assertNull(overlayStateAfterMovementCorrected(null))
    }

    @Test
    fun `overlayStateAfterIgnoringMovement shrinks multi and closes last`() {
        val multi = TimelineCardOverlayState.Movement(listOf("m1", "m2", "m3"))
        val single = TimelineCardOverlayState.Movement(listOf("m1"))
        val stay = TimelineCardOverlayState.Stay(listOf("s1"))

        assertEquals(
            TimelineCardOverlayState.Movement(listOf("m1", "m3")),
            overlayStateAfterIgnoringMovement(multi, "m2"),
        )
        assertNull(overlayStateAfterIgnoringMovement(single, "m1"))
        assertSame(stay, overlayStateAfterIgnoringMovement(stay, "s1"))
        assertNull(overlayStateAfterIgnoringMovement(null, "m1"))
    }

    @Test
    fun `stayOverlayTitle and stayOverlayAddress follow fallback and blank rules`() {
        val region = StayRegion("s1", 10.0, 20.0, 25.0, "  中心公园  ")
        val namedEdit = stayEdit("s1", name = "  星光书店  ", address = "  示例路 88 号  ")
        val blankEdit = stayEdit("s1", name = "   ", address = "   ")

        assertEquals("星光书店", stayOverlayTitle(region, namedEdit))
        assertEquals("中心公园", stayOverlayTitle(region, blankEdit))
        assertEquals("停留", stayOverlayTitle(region.copy(placeName = "  "), blankEdit))
        assertEquals("停留", stayOverlayTitle(null, null))

        assertEquals("示例路 88 号", stayOverlayAddress(namedEdit))
        assertNull(stayOverlayAddress(blankEdit))
        assertNull(stayOverlayAddress(null))
    }

    @Test
    fun `formatStayOverlayTimeRange and formatStayOverlayDuration cover cross-day approximate ongoing custom duration and arrival edit`() {
        val sameDay = staySegment("s1", utcMillis(2026, 5, 1, 9, 0), utcMillis(2026, 5, 1, 10, 30))
        assertEquals("09:00 – 10:30", formatStayOverlayTimeRange(sameDay, null, utc))
        assertEquals("停留 1 小时 30 分", formatStayOverlayDuration(sameDay, null))

        val nextDay = staySegment("s2", utcMillis(2026, 5, 1, 23, 30), utcMillis(2026, 5, 2, 1, 15))
        assertEquals("23:30 – 次日 01:15", formatStayOverlayTimeRange(nextDay, null, utc))

        val multiDay = staySegment("s3", utcMillis(2026, 5, 1, 22, 0), utcMillis(2026, 5, 3, 8, 30))
        assertEquals("22:00 – 5/3 08:30", formatStayOverlayTimeRange(multiDay, null, utc))

        val approx = staySegment(
            "s4",
            utcMillis(2026, 5, 1, 14, 0),
            utcMillis(2026, 5, 1, 15, 0),
            startQuality = BoundaryQuality.APPROXIMATE,
            endQuality = BoundaryQuality.APPROXIMATE,
        )
        assertEquals("约14:00 – 约15:00", formatStayOverlayTimeRange(approx, null, utc))

        val customDurationEdit = stayEdit(
            "s4",
            arrivalUtcMillis = utcMillis(2026, 5, 1, 14, 15),
            stayDurationSeconds = 5400L,
        )
        assertEquals("约14:15 – 15:45", formatStayOverlayTimeRange(approx, customDurationEdit, utc))
        assertEquals("停留 1 小时 30 分", formatStayOverlayDuration(approx, customDurationEdit))

        val arrivalOnlyEdit = stayEdit(
            "s1",
            arrivalUtcMillis = utcMillis(2026, 5, 1, 9, 30),
            stayDurationSeconds = null,
        )
        assertEquals("09:30 – 10:30", formatStayOverlayTimeRange(sameDay, arrivalOnlyEdit, utc))
        assertEquals("停留 1 小时", formatStayOverlayDuration(sameDay, arrivalOnlyEdit))

        val lateArrivalEdit = stayEdit(
            "s1",
            arrivalUtcMillis = utcMillis(2026, 5, 1, 11, 0),
            stayDurationSeconds = null,
        )
        assertEquals("11:00 – 11:00", formatStayOverlayTimeRange(sameDay, lateArrivalEdit, utc))
        assertEquals("停留 < 1 分钟", formatStayOverlayDuration(sameDay, lateArrivalEdit))

        val sliced = approx.copy(localDate = LocalDate.of(2026, 5, 1))
        assertEquals("约14:00 – 15:30", formatStayOverlayTimeRange(sliced, customDurationEdit, utc))

        val ongoing = staySegment(
            "s5",
            utcMillis(2026, 5, 1, 16, 20),
            utcMillis(2026, 5, 1, 16, 50),
            ongoing = true,
            startQuality = BoundaryQuality.APPROXIMATE,
        )
        assertEquals("约16:20 – 至今", formatStayOverlayTimeRange(ongoing, null, utc))
        assertEquals("停留中", formatStayOverlayDuration(ongoing, null))

        val underOneMin = staySegment("s6", utcMillis(2026, 5, 1, 12, 0), utcMillis(2026, 5, 1, 12, 0) + 30_000L)
        assertEquals("停留 < 1 分钟", formatStayOverlayDuration(underOneMin, null))
    }

    @Test
    fun `formatMovementOverlayTimeRange and formatMovementOverlayMeta cover normal minimumDistance zero and ongoing`() {
        val normal = movementSegment(
            "m1",
            utcMillis(2026, 5, 1, 8, 15),
            utcMillis(2026, 5, 1, 8, 27),
            distanceMeters = 860.0,
        )
        assertEquals("08:15 – 08:27", formatMovementOverlayTimeRange(normal, utc))
        assertEquals("12 分钟 · 860 m", formatMovementOverlayMeta(normal))

        val crossDay = movementSegment(
            "m2",
            utcMillis(2026, 5, 1, 23, 50),
            utcMillis(2026, 5, 2, 0, 10),
            startQuality = BoundaryQuality.APPROXIMATE,
            endQuality = BoundaryQuality.APPROXIMATE,
            distanceMeters = 200.0,
            minimumDistanceMeters = 1500.0,
        )
        assertEquals("约23:50 – 次日 约00:10", formatMovementOverlayTimeRange(crossDay, utc))
        assertEquals("约20 分钟 · 至少${formatDistance(1500.0)}", formatMovementOverlayMeta(crossDay))

        val zeroDist = movementSegment(
            "m3",
            utcMillis(2026, 5, 1, 10, 0),
            utcMillis(2026, 5, 1, 10, 8),
            distanceMeters = 0.0,
            minimumDistanceMeters = 0.0,
        )
        assertEquals("8 分钟", formatMovementOverlayMeta(zeroDist))

        val ongoing = movementSegment(
            "m4",
            utcMillis(2026, 5, 1, 11, 0),
            utcMillis(2026, 5, 1, 11, 5),
            distanceMeters = 420.0,
            ongoing = true,
        )
        assertEquals("11:00 – 至今", formatMovementOverlayTimeRange(ongoing, utc))
        assertEquals("移动中 · 420 m", formatMovementOverlayMeta(ongoing))

        val ongoingZero = ongoing.copy(distanceMeters = 0.0)
        assertEquals("移动中", formatMovementOverlayMeta(ongoingZero))
    }

    @Test
    fun `timelineOverlayScrimAlpha switches at API 31`() {
        assertEquals(0.36f, timelineOverlayScrimAlpha(31), 0.0001f)
        assertEquals(0.36f, timelineOverlayScrimAlpha(36), 0.0001f)
        assertEquals(0.56f, timelineOverlayScrimAlpha(30), 0.0001f)
        assertEquals(0.56f, timelineOverlayScrimAlpha(26), 0.0001f)
    }

    @Test
    fun `stay overlay split fields and overlay shape tokens stay consistent`() {
        val seg = staySegment("s1", utcMillis(2026, 5, 1, 9, 30), utcMillis(2026, 5, 1, 11, 45))
        assertEquals("5月1日 星期五", formatStayOverlayDateLabel(seg, null, utc))
        assertEquals("09:30", formatStayOverlayStartClock(seg, null, utc))
        assertEquals("11:45", formatStayOverlayEndClock(seg, null, utc))
        assertEquals("2 小时 15 分", formatStayOverlayDurationValue(seg, null))

        val ongoing = seg.copy(isOngoing = true)
        assertEquals("至今", formatStayOverlayEndClock(ongoing, null, utc))
        assertEquals("停留中", formatStayOverlayDurationValue(ongoing, null))

        val shapes = PassportShapeTokens(screenCornerRadius = 45.7.dp)
        assertEquals(29.7.dp, shapes.centeredOverlayCornerRadius)
        assertEquals(
            androidx.compose.foundation.shape.RoundedCornerShape(
                topStart = 45.7.dp,
                topEnd = 45.7.dp,
                bottomEnd = 0.dp,
                bottomStart = 0.dp,
            ),
            shapes.bottomDrawerOverlayShape,
        )
    }

    @Test
    fun `signalGap overlay reconciliation formatting and manual gap-fill confirmation bypass`() {
        val start = utcMillis(2026, 5, 1, 10, 10)
        val end = utcMillis(2026, 5, 1, 10, 35)
        val gapState = TimelineCardOverlayState.SignalGap(start, end)
        val day = java.time.LocalDate.of(2026, 5, 1)
        val timelineWithGap = listOf(LifeTimelineDay(day, listOf(LifeTimelineEntry.SignalGap(start, end))))
        val timelineWithoutGap = listOf(LifeTimelineDay(day, emptyList()))

        assertSame(gapState, reconcileOverlayState(gapState, emptyList(), emptyMap(), timelineWithGap))
        assertNull(reconcileOverlayState(gapState, emptyList(), emptyMap(), timelineWithoutGap))
        assertEquals("10:10 – 10:35", formatSignalGapOverlayTimeRange(start, end, utc))
        assertEquals("未记录 · 25 分钟", formatSignalGapOverlayMeta(start, end))

        val gapFillSeg = movementSegment(
            id = gapFillSegmentId(start, end),
            startUtcMillis = start,
            endUtcMillis = end,
            motionType = MotionType.VEHICLE,
            confidence = 100,
            distanceMeters = 0.0,
            inferenceSource = SegmentInferenceSource.USER_CORRECTION,
        )
        assertEquals("约25 分钟 · 手动补录", formatMovementOverlayMeta(gapFillSeg))
        assertFalse(shouldConfirmMovementCorrection(gapFillSeg, MotionType.WALKING))
    }
}
