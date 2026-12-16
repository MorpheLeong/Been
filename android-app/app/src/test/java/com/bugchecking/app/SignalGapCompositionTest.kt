package com.bugchecking.app

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalGapCompositionTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day1 = LocalDate.of(2026, 12, 16)
    private val day2 = LocalDate.of(2026, 12, 17)

    private fun utc(date: LocalDate, hour: Int, minute: Int): Long =
        date.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun stay(
        id: String,
        date: LocalDate,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        lat: Double = 31.2304,
        lon: Double = 121.4737,
        ongoing: Boolean = false,
    ): JourneySegment = JourneySegment(
        id = id,
        startUtcMillis = utc(date, startHour, startMinute),
        endUtcMillis = utc(date, endHour, endMinute),
        kind = SegmentKind.STAY,
        motionType = MotionType.STILL,
        confidence = 90,
        distanceMeters = 0.0,
        algorithmVersion = JOURNEY_ALGORITHM_VERSION,
        simplifiedRoute = listOf(GeoPoint(lat, lon)),
        isOngoing = ongoing,
        localDate = date,
        zoneId = zone.id,
    )

    private fun movement(
        id: String,
        date: LocalDate,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        mode: MotionType,
        distanceMeters: Double = 1200.0,
    ): JourneySegment = JourneySegment(
        id = id,
        startUtcMillis = utc(date, startHour, startMinute),
        endUtcMillis = utc(date, endHour, endMinute),
        kind = SegmentKind.MOVEMENT,
        motionType = mode,
        confidence = 85,
        distanceMeters = distanceMeters,
        algorithmVersion = JOURNEY_ALGORITHM_VERSION,
        localDate = date,
        zoneId = zone.id,
    )

    private fun checkIn(
        id: Long,
        date: LocalDate,
        hour: Int,
        minute: Int,
        durationMinutes: Long? = null,
        name: String = "咖啡馆",
    ): TrackPoint = TrackPoint(
        id = id,
        requestId = "manual-$id",
        destinationId = null,
        name = name,
        lat = 31.2400,
        lon = 121.4800,
        time = utc(date, hour, minute),
        accuracy = 10f,
        provider = PlaceProvider.MANUAL,
        entrySource = TrackEntrySource.MANUAL,
        stayDurationSeconds = durationMinutes?.times(60L),
    )

    private fun gapFill(
        date: LocalDate,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        mode: MotionType,
        createdAt: Long = 1L,
    ): JourneyCorrection {
        val start = utc(date, startHour, startMinute)
        val end = utc(date, endHour, endMinute)
        val key = gapFillSegmentId(start, end)
        return JourneyCorrection(
            id = key,
            segmentId = key,
            correctedMotionType = mode,
            correctedPlaceName = null,
            correctedStartUtcMillis = start,
            correctedEndUtcMillis = end,
            createdAtUtcMillis = createdAt,
        )
    }

    @Test
    fun ac1_sameDayUncoveredIntervalAtLeast5MinutesEmitsSignalGapAndRespectsBoundaries() {
        val stayA = stay("stay-a", day1, 9, 0, 10, 0, lat = 31.2304, lon = 121.4737)
        // 4-minute gap (10:00 -> 10:04): must NOT produce a SignalGap (< 5m).
        val stayB = stay("stay-b", day1, 10, 4, 10, 30, lat = 31.2500, lon = 121.4737)
        // 25-minute gap (10:30 -> 10:55): MUST produce a SignalGap.
        val stayC = stay("stay-c", day1, 10, 55, 11, 30, lat = 31.2700, lon = 121.4737, ongoing = true)
        // Next day morning stay (cross-midnight): must NOT create a gap across midnight or after ongoing.
        val stayNextDay = stay("stay-d", day2, 8, 0, 9, 0, lat = 31.2700, lon = 121.4737)

        val timeline = composedLifeTimeline(
            tracks = emptyList(),
            segments = listOf(stayA, stayB, stayC, stayNextDay),
            edits = emptyMap(),
            zone = zone,
        )
        val d1 = timeline.single { it.date == day1 }
        val d2 = timeline.single { it.date == day2 }

        val gapsDay1 = d1.entries.filterIsInstance<LifeTimelineEntry.SignalGap>()
        assertEquals(1, gapsDay1.size)
        assertEquals(utc(day1, 10, 30), gapsDay1.single().startUtcMillis)
        assertEquals(utc(day1, 10, 55), gapsDay1.single().endUtcMillis)
        assertTrue(d2.entries.filterIsInstance<LifeTimelineEntry.SignalGap>().isEmpty())

        // Verify descending chronological order: stayC -> gap(10:30..10:55) -> stayB -> stayA.
        assertEquals(
            listOf("display:stay-c", "signal-gap-${utc(day1, 10, 30)}-${utc(day1, 10, 55)}", "display:stay-b", "display:stay-a"),
            d1.entries.map(LifeTimelineEntry::stableKey),
        )
    }

    @Test
    fun ac2_manualOnlyDayNeverGeneratesSignalGaps() {
        val c1 = checkIn(1, day1, 9, 0, durationMinutes = 30, name = "早餐店")
        val c2 = checkIn(2, day1, 12, 0, durationMinutes = 45, name = "公司")

        val timeline = composedLifeTimeline(
            tracks = listOf(c1, c2),
            segments = emptyList(),
            edits = emptyMap(),
            zone = zone,
        )
        val d1 = timeline.single { it.date == day1 }
        assertTrue(d1.entries.filterIsInstance<LifeTimelineEntry.SignalGap>().isEmpty())
        assertEquals(2, d1.entries.size)
    }

    @Test
    fun ac6_filledGapAutomaticallyMergesWithAdjacentSameModeMovements() {
        val stayA = stay("stay-a", day1, 9, 0, 10, 0, lat = 31.2304)
        val moveBefore = movement("mov-1", day1, 10, 0, 10, 10, MotionType.VEHICLE, distanceMeters = 2_400.0)
        // Subway tunnel blank: 10:10 -> 10:35 (25 min)
        val moveAfter = movement("mov-2", day1, 10, 35, 10, 45, MotionType.VEHICLE, distanceMeters = 1_800.0)
        val stayB = stay("stay-b", day1, 10, 45, 12, 0, lat = 31.2900)
        val fill = gapFill(day1, 10, 10, 10, 35, MotionType.VEHICLE)

        val timeline = composedLifeTimeline(
            tracks = emptyList(),
            segments = listOf(stayA, moveBefore, moveAfter, stayB),
            edits = emptyMap(),
            zone = zone,
            gapFills = listOf(fill),
        )
        val d1 = timeline.single { it.date == day1 }
        assertTrue(d1.entries.filterIsInstance<LifeTimelineEntry.SignalGap>().isEmpty())

        val movementEntries = d1.entries.filterIsInstance<LifeTimelineEntry.Segment>()
            .filter { it.segment.kind == SegmentKind.MOVEMENT }
        assertEquals(1, movementEntries.size)
        val mergedDisplay = requireNotNull(movementEntries.single().display)
        assertEquals(3, mergedDisplay.sources.size)
        assertEquals(listOf("mov-1", gapFillSegmentId(utc(day1, 10, 10), utc(day1, 10, 35)), "mov-2"), mergedDisplay.sources.map(JourneySegment::id))
        assertEquals(4_200.0, mergedDisplay.recordedDistanceMeters, 0.01)
        assertEquals(utc(day1, 10, 0), mergedDisplay.startUtcMillis)
        assertEquals(utc(day1, 10, 45), mergedDisplay.endUtcMillis)
        // Filled gap contributes 0 spatially supported moving time and retains canonical DB key.
        val virtualSlice = mergedDisplay.sources[1]
        assertTrue(virtualSlice.isManualGapFill())
        assertEquals(fill.segmentId, virtualSlice.gapFillCorrectionId())
        assertEquals(0L, virtualSlice.spatiallySupportedMovingMillis())
    }

    @Test
    fun ac6_filledGapWithDifferentModeStaysSeparateMovementRow() {
        val stayA = stay("stay-a", day1, 9, 0, 10, 0, lat = 31.2304)
        val moveBefore = movement("mov-1", day1, 10, 0, 10, 10, MotionType.WALKING, distanceMeters = 600.0)
        val stayB = stay("stay-b", day1, 10, 35, 11, 0, lat = 31.2900)
        val fill = gapFill(day1, 10, 10, 10, 35, MotionType.VEHICLE)

        val timeline = composedLifeTimeline(
            tracks = emptyList(),
            segments = listOf(stayA, moveBefore, stayB),
            edits = emptyMap(),
            zone = zone,
            gapFills = listOf(fill),
        )
        val d1 = timeline.single { it.date == day1 }
        val movementEntries = d1.entries.filterIsInstance<LifeTimelineEntry.Segment>()
            .filter { it.segment.kind == SegmentKind.MOVEMENT }
        assertEquals(2, movementEntries.size)
        assertEquals(MotionType.VEHICLE, movementEntries[0].segment.motionType)
        assertTrue(movementEntries[0].segment.isManualGapFill())
        assertEquals(MotionType.WALKING, movementEntries[1].segment.motionType)
    }

    @Test
    fun ac8_manualStayCompletelyCoversOrPartiallyClipsFilledAndUnfilledGaps() {
        val stayA = stay("stay-a", day1, 9, 0, 10, 0, lat = 31.2304)
        val stayB = stay("stay-b", day1, 11, 0, 12, 0, lat = 31.2900)
        val fill = gapFill(day1, 10, 0, 11, 0, MotionType.VEHICLE)

        // 1. Complete coverage (leaving 3m + 2m < 5m residuals) -> gap fill disappears completely.
        val fullCover = checkIn(10, day1, 10, 3, durationMinutes = 55)
        val coveredTimeline = composedLifeTimeline(
            tracks = listOf(fullCover),
            segments = listOf(stayA, stayB),
            edits = emptyMap(),
            zone = zone,
            gapFills = listOf(fill),
        ).single { it.date == day1 }
        assertTrue(coveredTimeline.entries.filterIsInstance<LifeTimelineEntry.SignalGap>().isEmpty())
        assertTrue(coveredTimeline.entries.filterIsInstance<LifeTimelineEntry.Segment>().none { it.segment.isManualGapFill() })

        // 2. Partial coverage (10:20..10:40) -> clips into two surviving slices (10:00..10:20 and 10:40..11:00).
        val partialCover = checkIn(11, day1, 10, 20, durationMinutes = 20)
        val partialTimeline = composedLifeTimeline(
            tracks = listOf(partialCover),
            segments = listOf(stayA, stayB),
            edits = emptyMap(),
            zone = zone,
            gapFills = listOf(fill),
        ).single { it.date == day1 }
        val slices = partialTimeline.entries.filterIsInstance<LifeTimelineEntry.Segment>()
            .filter { it.segment.isManualGapFill() }
            .sortedBy { it.segment.startUtcMillis }
        assertEquals(2, slices.size)
        assertEquals(utc(day1, 10, 0), slices[0].segment.startUtcMillis)
        assertEquals(utc(day1, 10, 20), slices[0].segment.endUtcMillis)
        assertEquals(fill.segmentId, slices[0].segment.gapFillCorrectionId())
        assertEquals(utc(day1, 10, 40), slices[1].segment.startUtcMillis)
        assertEquals(utc(day1, 11, 0), slices[1].segment.endUtcMillis)

        // 3. Point-like check-in (duration = null) at 10:25 splits unfilled gap cleanly and sorts strictly descending.
        val pointCheckIn = checkIn(12, day1, 10, 25, durationMinutes = null)
        val splitUnfilled = composedLifeTimeline(
            tracks = listOf(pointCheckIn),
            segments = listOf(stayA, stayB),
            edits = emptyMap(),
            zone = zone,
        ).single { it.date == day1 }
        val keys = splitUnfilled.entries.map(LifeTimelineEntry::stableKey)
        assertEquals(
            listOf(
                "display:stay-b",
                "signal-gap-${utc(day1, 10, 25)}-${utc(day1, 11, 0)}",
                "checkin-12",
                "signal-gap-${utc(day1, 10, 0)}-${utc(day1, 10, 25)}",
                "display:stay-a",
            ),
            keys,
        )

        // 4. Deleting the manual stay restores the original 10:00..11:00 gap-fill losslessly.
        val restored = composedLifeTimeline(
            tracks = emptyList(),
            segments = listOf(stayA, stayB),
            edits = emptyMap(),
            zone = zone,
            gapFills = listOf(fill),
        ).single { it.date == day1 }
        val restoredFill = restored.entries.filterIsInstance<LifeTimelineEntry.Segment>().single { it.segment.isManualGapFill() }
        assertEquals(utc(day1, 10, 0), restoredFill.segment.startUtcMillis)
        assertEquals(utc(day1, 11, 0), restoredFill.segment.endUtcMillis)
    }

    @Test
    fun ac9_delayedRealSegmentAutomaticallySupersedesAndClipsGapFill() {
        val stayA = stay("stay-a", day1, 9, 0, 10, 0, lat = 31.2304)
        val delayedRealStay = stay("stay-mid", day1, 10, 15, 10, 40, lat = 31.2600)
        val stayB = stay("stay-b", day1, 10, 40, 11, 30, lat = 31.2900)
        val fill = gapFill(day1, 10, 0, 10, 40, MotionType.VEHICLE)

        val timeline = composedLifeTimeline(
            tracks = emptyList(),
            segments = listOf(stayA, delayedRealStay, stayB),
            edits = emptyMap(),
            zone = zone,
            gapFills = listOf(fill),
        ).single { it.date == day1 }

        val survivingFills = timeline.entries.filterIsInstance<LifeTimelineEntry.Segment>()
            .filter { it.segment.isManualGapFill() }
        assertEquals(1, survivingFills.size)
        assertEquals(utc(day1, 10, 0), survivingFills.single().segment.startUtcMillis)
        assertEquals(utc(day1, 10, 15), survivingFills.single().segment.endUtcMillis)
        assertTrue(timeline.entries.filterIsInstance<LifeTimelineEntry.SignalGap>().isEmpty())
    }

    @Test
    fun driftedMergedStaysDoNotCreatePhantomSignalGap() {
        // Two same-place stays 7 minutes apart (<= 10m MAX_STAY_MERGE_GAP_MILLIS) merge in display composition
        // and must NOT leave a phantom 7-minute signal gap between them.
        val stay1 = stay("stay-1", day1, 9, 0, 10, 0, lat = 31.23040, lon = 121.47370)
        val stay2 = stay("stay-2", day1, 10, 7, 11, 0, lat = 31.23050, lon = 121.47370)

        val timeline = composedLifeTimeline(
            tracks = emptyList(),
            segments = listOf(stay1, stay2),
            edits = emptyMap(),
            zone = zone,
        ).single { it.date == day1 }

        assertEquals(1, timeline.entries.size)
        assertTrue(timeline.entries.filterIsInstance<LifeTimelineEntry.SignalGap>().isEmpty())
    }

    @Test
    fun overlappingGapFillsPreferNewerCorrectionAndStayDisjoint() {
        val stayA = stay("stay-a", day1, 9, 0, 10, 0, lat = 31.2304)
        val stayB = stay("stay-b", day1, 11, 0, 12, 0, lat = 31.2900)
        val older = gapFill(day1, 10, 0, 11, 0, MotionType.WALKING, createdAt = 100L)
        val newer = gapFill(day1, 10, 20, 10, 50, MotionType.VEHICLE, createdAt = 200L)

        val virtuals = materializeGapFillSegments(
            segments = listOf(stayA, stayB),
            edits = emptyMap(),
            tracks = emptyList(),
            gapFills = listOf(older, newer),
            zone = zone,
        )
        assertEquals(3, virtuals.size)
        assertEquals(MotionType.WALKING, virtuals[0].motionType)
        assertEquals(utc(day1, 10, 0) to utc(day1, 10, 20), virtuals[0].startUtcMillis to virtuals[0].endUtcMillis)
        assertEquals(MotionType.VEHICLE, virtuals[1].motionType)
        assertEquals(utc(day1, 10, 20) to utc(day1, 10, 50), virtuals[1].startUtcMillis to virtuals[1].endUtcMillis)
        assertEquals(MotionType.WALKING, virtuals[2].motionType)
        assertEquals(utc(day1, 10, 50) to utc(day1, 11, 0), virtuals[2].startUtcMillis to virtuals[2].endUtcMillis)
    }

    @Test
    fun exactFiveMinuteThresholdBoundariesAndInvalidCorrections() {
        val stayA = stay("stay-a", day1, 9, 0, 10, 0, lat = 31.2304)
        val base = utc(day1, 10, 0)
        val stayJustUnder = stay("stay-under", day1, 10, 5, 10, 30, lat = 31.2600)
            .copy(startUtcMillis = base + MIN_SIGNAL_GAP_MILLIS - 1L)
        val timelineUnder = composedLifeTimeline(
            tracks = emptyList(),
            segments = listOf(stayA, stayJustUnder),
            edits = emptyMap(),
            zone = zone,
        ).single { it.date == day1 }
        assertTrue(timelineUnder.entries.filterIsInstance<LifeTimelineEntry.SignalGap>().isEmpty())

        val stayExact = stay("stay-exact", day1, 10, 5, 10, 30, lat = 31.2600)
            .copy(startUtcMillis = base + MIN_SIGNAL_GAP_MILLIS)
        val timelineExact = composedLifeTimeline(
            tracks = emptyList(),
            segments = listOf(stayA, stayExact),
            edits = emptyMap(),
            zone = zone,
        ).single { it.date == day1 }
        val exactGap = timelineExact.entries.filterIsInstance<LifeTimelineEntry.SignalGap>().single()
        assertEquals(base, exactGap.startUtcMillis)
        assertEquals(base + MIN_SIGNAL_GAP_MILLIS, exactGap.endUtcMillis)

        // Invalid gap-fill corrections (UNKNOWN, STILL, end<=start, manual-only day) are ignored.
        val invalidFills = listOf(
            gapFill(day1, 10, 0, 10, 5, MotionType.UNKNOWN),
            gapFill(day1, 10, 0, 10, 5, MotionType.STILL),
            JourneyCorrection("gap-fill:bad", "gap-fill:bad", MotionType.WALKING, null, base + 60_000L, base, 1L),
        )
        assertTrue(
            materializeGapFillSegments(
                segments = listOf(stayA, stayExact),
                edits = emptyMap(),
                tracks = emptyList(),
                gapFills = invalidFills,
                zone = zone,
            ).isEmpty(),
        )
        assertTrue(
            materializeGapFillSegments(
                segments = emptyList(),
                edits = emptyMap(),
                tracks = listOf(checkIn(1, day1, 9, 0), checkIn(2, day1, 12, 0)),
                gapFills = listOf(gapFill(day1, 9, 30, 11, 30, MotionType.VEHICLE)),
                zone = zone,
            ).isEmpty(),
        )
    }

    @Test
    fun crossMidnightGapFillIsClampedToSameDayVisibleBounds() {
        val lateStay = stay("stay-late", day1, 22, 0, 23, 0, lat = 31.2304)
        val endStay = stay("stay-end", day1, 23, 40, 23, 55, lat = 31.2600)
        val nextDayStay = stay("stay-next", day2, 8, 0, 9, 0, lat = 31.2600)
        val crossMidnightFill = JourneyCorrection(
            id = "gap-fill:cross",
            segmentId = "gap-fill:cross",
            correctedMotionType = MotionType.VEHICLE,
            correctedPlaceName = null,
            correctedStartUtcMillis = utc(day1, 23, 0),
            correctedEndUtcMillis = utc(day2, 8, 0),
            createdAtUtcMillis = 10L,
        )

        val virtuals = materializeGapFillSegments(
            segments = listOf(lateStay, endStay, nextDayStay),
            edits = emptyMap(),
            tracks = emptyList(),
            gapFills = listOf(crossMidnightFill),
            zone = zone,
        )
        assertEquals(1, virtuals.size)
        assertEquals(day1, virtuals.single().localDate)
        assertEquals(utc(day1, 23, 0), virtuals.single().startUtcMillis)
        assertEquals(utc(day1, 23, 40), virtuals.single().endUtcMillis)
    }

    @Test
    fun option2_manualStayFillingGapMergesWithAdjacentSamePlaceAutoStaysOnFirstFill() {
        val stayEarly = stay("stay-early", day1, 0, 43, 0, 51, lat = 31.23040, lon = 121.47370)
        val stayLate = stay("stay-late", day1, 2, 2, 14, 24, lat = 31.23050, lon = 121.47370)
        val edits = mapOf(
            stayEarly.id to StayUserEdit(stayEarly.id, "家", stayEarly.startUtcMillis, 31.23040, 121.47370, 15f, stayDurationSeconds = 480L),
            stayLate.id to StayUserEdit(stayLate.id, "家", stayLate.startUtcMillis, 31.23050, 121.47370, 15f, stayDurationSeconds = 44520L),
        )
        // Before fill: 00:51 -> 02:02 signal gap exists.
        val before = composedLifeTimeline(emptyList(), listOf(stayEarly, stayLate), edits, zone).single { it.date == day1 }
        assertEquals(1, before.entries.filterIsInstance<LifeTimelineEntry.SignalGap>().size)

        // First manual stay filling 00:51 -> 02:02 named "家" (71 min).
        val manualHome = checkIn(69L, day1, 0, 51, durationMinutes = 71, name = "家")
            .copy(lat = 31.23045, lon = 121.47370)
        val afterFirstFill = composedLifeTimeline(listOf(manualHome), listOf(stayEarly, stayLate), edits, zone).single { it.date == day1 }

        // Gap disappears immediately on the FIRST fill; all 3 stays merge into ONE unified Segment card.
        assertTrue(afterFirstFill.entries.filterIsInstance<LifeTimelineEntry.SignalGap>().isEmpty())
        assertEquals(1, afterFirstFill.entries.size)
        val mergedEntry = afterFirstFill.entries.single() as LifeTimelineEntry.Segment
        val display = requireNotNull(mergedEntry.display)
        assertEquals("家", display.displayPlaceName)
        assertEquals(utc(day1, 0, 43), display.startUtcMillis)
        assertEquals(utc(day1, 14, 24), display.endUtcMillis)
        assertEquals(listOf("stay-early", manualStaySegmentId(69L), "stay-late"), display.sources.map(JourneySegment::id))
        assertFalse(display.sources[0].isManualStaySegment())
        assertTrue(display.sources[1].isManualStaySegment())
        assertEquals(69L, display.sources[1].manualStayTrackId())
        assertFalse(display.sources[2].isManualStaySegment())

        // Even if duplicate manual stays exist for the same interval, they merge cleanly into the same card.
        val duplicateManual = manualHome.copy(id = 70L, requestId = "manual-70")
        val withDup = composedLifeTimeline(listOf(manualHome, duplicateManual), listOf(stayEarly, stayLate), edits, zone).single { it.date == day1 }
        assertEquals(1, withDup.entries.size)
        val dupDisplay = requireNotNull((withDup.entries.single() as LifeTimelineEntry.Segment).display)
        assertEquals(4, dupDisplay.sources.size)
    }

    @Test
    fun abuttingManualStayAtDifferentPlaceOrUnnamedAutoStayDoesNotSwallowAutoStayOrLoseDuration() {
        val stayEarly = stay("stay-early", day1, 0, 43, 0, 51, lat = 31.23040, lon = 121.47370)
        val stayLate = stay("stay-late", day1, 2, 2, 14, 24, lat = 31.23050, lon = 121.47370)
        val homeEdits = mapOf(
            stayEarly.id to StayUserEdit(stayEarly.id, "家", stayEarly.startUtcMillis, 31.23040, 121.47370, 15f),
            stayLate.id to StayUserEdit(stayLate.id, "家", stayLate.startUtcMillis, 31.23050, 121.47370, 15f),
        )

        // 1. Different confirmed place abutting stayEarly.end: stays standalone CheckIn, gap disappears, auto stay untouched.
        val cafe = checkIn(80L, day1, 0, 51, durationMinutes = 71, name = "便利店")
        val diffDay = composedLifeTimeline(listOf(cafe), listOf(stayEarly, stayLate), homeEdits, zone).single { it.date == day1 }
        assertTrue(diffDay.entries.filterIsInstance<LifeTimelineEntry.SignalGap>().isEmpty())
        assertEquals(3, diffDay.entries.size)
        assertTrue(diffDay.entries[0] is LifeTimelineEntry.Segment)
        assertTrue(diffDay.entries[1] is LifeTimelineEntry.CheckIn)
        assertTrue(diffDay.entries[2] is LifeTimelineEntry.Segment)

        // 2. Unnamed auto stays: Option A keeps manual stay separate and does not swallow stayEarly.
        val homeTrack = checkIn(81L, day1, 0, 51, durationMinutes = 71, name = "家")
        val unnamedDay = composedLifeTimeline(listOf(homeTrack), listOf(stayEarly, stayLate), emptyMap(), zone).single { it.date == day1 }
        assertTrue(unnamedDay.entries.filterIsInstance<LifeTimelineEntry.SignalGap>().isEmpty())
        assertEquals(3, unnamedDay.entries.size)
        assertTrue(unnamedDay.entries[2] is LifeTimelineEntry.Segment)

        // 3. Direct contract check: stayMatchesConfirmedCheckIn rejects abutting duration-backed stay with 0 overlap.
        assertFalse(stayMatchesConfirmedCheckIn(JourneyDisplayEvent(listOf(stayEarly)), homeTrack.copy(lat = 31.23040, lon = 121.47370), homeEdits))
    }
}
