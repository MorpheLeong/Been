package com.bugchecking.app

import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Track2DisplayCompositionTest {

    private val zone = ZoneId.of("UTC")

    private fun stay(id: String, startMin: Long, endMin: Long) = JourneySegment(
        id = id,
        startUtcMillis = startMin * 60_000L,
        endUtcMillis = endMin * 60_000L,
        kind = SegmentKind.STAY,
        motionType = MotionType.STILL,
        confidence = 85,
        distanceMeters = 0.0,
        algorithmVersion = JOURNEY_ALGORITHM_VERSION,
    )

    private fun move(id: String, startMin: Long, endMin: Long, mode: MotionType = MotionType.BICYCLE, distance: Double = 300.0) = JourneySegment(
        id = id,
        startUtcMillis = startMin * 60_000L,
        endUtcMillis = endMin * 60_000L,
        kind = SegmentKind.MOVEMENT,
        motionType = mode,
        confidence = 85,
        distanceMeters = distance,
        algorithmVersion = JOURNEY_ALGORITHM_VERSION,
        coverageSpans = listOf(
            MovementCoverageSpan(
                id = "edge-$id",
                segmentId = id,
                sequence = 0,
                startUtcMillis = startMin * 60_000L,
                endUtcMillis = endMin * 60_000L,
                type = MovementCoverageType.OBSERVED_ROUTE,
                confidence = 85,
                observedDistanceMeters = distance,
            ),
        ),
    )

    private fun edit(
        segment: JourneySegment,
        name: String = "",
        lat: Double = 31.2300,
        lon: Double = 121.4700,
        placeId: String? = null,
        suppressed: Boolean = false,
    ) = StayUserEdit(
        segmentId = segment.id,
        name = name,
        arrivalUtcMillis = segment.startUtcMillis,
        latitude = lat,
        longitude = lon,
        accuracyMeters = 10f,
        placeId = placeId,
        suppressed = suppressed,
        updatedAtUtcMillis = 0L,
    )

    private fun checkIn(
        id: Long,
        minute: Long,
        name: String,
        lat: Double = 31.2300,
        lon: Double = 121.4700,
        placeId: String? = null,
    ) = TrackPoint(
        id = id,
        requestId = "req-$id",
        destinationId = null,
        name = name,
        lat = lat,
        lon = lon,
        time = minute * 60_000L,
        accuracy = 10f,
        placeId = placeId,
    )

    @Test
    fun nov23ThreeDriftedStaysMergeIntoSingleContinuousStay() {
        val s1 = stay("s1", 0, 167)
        val s2 = stay("s2", 167, 925)
        val s3 = stay("s3", 928, 934) // 3-minute drift gap

        val result = composeJourneyDisplay(listOf(s1, s2, s3), emptyMap(), emptyList(), zone)
        val merged = result.single()

        assertEquals(0L, merged.startUtcMillis)
        assertEquals(934 * 60_000L, merged.endUtcMillis)
        assertEquals(listOf("s1", "s2", "s3"), merged.sources.map { it.id })
    }

    @Test
    fun staysWithDifferentConfirmedPlacesDoNotMerge() {
        val s1 = stay("s1", 0, 60)
        val s2 = stay("s2", 60, 120)
        val edits = mapOf(
            s1.id to edit(s1, name = "家"),
            s2.id to edit(s2, name = "咖啡馆"),
        )

        val result = composeJourneyDisplay(listOf(s1, s2), edits, emptyList(), zone)
        assertEquals(2, result.size)
    }

    @Test
    fun ignoringIndoorWalkMergesSurroundingStaysWithoutMutatingFacts() {
        val s1 = stay("s1", 0, 60)
        val walk = move("walk", 60, 63, MotionType.WALKING, 40.0)
        val s2 = stay("s2", 63, 180)
        val edits = mapOf(walk.id to edit(walk, suppressed = true))

        val merged = composeJourneyDisplay(listOf(s1, walk, s2), edits, emptyList(), zone).single()

        assertTrue(merged.isStay)
        assertEquals(0L, merged.startUtcMillis)
        assertEquals(180 * 60_000L, merged.endUtcMillis)
        assertEquals(listOf(s1, s2), merged.sources)
        assertEquals(listOf(walk), merged.ignoredMovements)
    }

    @Test
    fun ignoringMovementBetweenStayAndRideAbsorbsIntoStayNotRide() {
        val home = stay("home", 0, 60)
        val indoorWalk = move("indoor", 60, 62, MotionType.WALKING, 30.0)
        val ride = move("ride", 62, 75, MotionType.BICYCLE, 2500.0)
        val edits = mapOf(indoorWalk.id to edit(indoorWalk, suppressed = true))

        val result = composeJourneyDisplay(listOf(home, indoorWalk, ride), edits, emptyList(), zone)
        assertEquals(2, result.size)
        assertEquals(0L, result[0].startUtcMillis)
        assertEquals(62 * 60_000L, result[0].endUtcMillis)
        assertEquals(listOf(indoorWalk), result[0].ignoredMovements)
        assertEquals(62 * 60_000L, result[1].startUtcMillis)
        assertEquals(75 * 60_000L, result[1].endUtcMillis)
    }

    @Test
    fun optionACheckInMergesOnlyWhenStayConfirmedAsSamePlace() {
        val autoStay = stay("stay-1", 600, 690) // 10:00 - 11:30
        val manual = checkIn(1L, 630, "Manner Coffee", placeId = "place-manner")

        // Case 1: Unnamed stay -> 2 flat entries (Option A)
        val unnamedDay = composedLifeTimeline(listOf(manual), listOf(autoStay), emptyMap(), zone).single()
        assertEquals(2, unnamedDay.entries.size)

        // Case 2: Different confirmed place -> 2 flat entries
        val diffEdits = mapOf(autoStay.id to edit(autoStay, name = "静安大悦城", placeId = "place-mall"))
        val diffDay = composedLifeTimeline(listOf(manual), listOf(autoStay), diffEdits, zone).single()
        assertEquals(2, diffDay.entries.size)

        // Case 3: Same confirmed place -> 1 flat Segment entry fusing auto stay + manual check-in
        val sameEdits = mapOf(autoStay.id to edit(autoStay, name = "Manner Coffee", placeId = "place-manner"))
        val sameDay = composedLifeTimeline(listOf(manual), listOf(autoStay), sameEdits, zone).single()
        val entry = sameDay.entries.single() as LifeTimelineEntry.Segment
        val display = entry.display!!
        assertEquals(setOf("stay-1", "manual-stay:1"), display.sources.map { it.id }.toSet())
        assertEquals(600 * 60_000L, display.startUtcMillis)
        assertEquals(690 * 60_000L, display.endUtcMillis)
    }

    @Test
    fun mainTimelineMovementCopyIsHumanFriendlyWithoutGeekDiagnostics() {
        val endpoint = move("ep", 0, 10, MotionType.UNKNOWN, 0.0).copy(
            minimumDistanceMeters = 500.0,
            coverageSpans = listOf(
                MovementCoverageSpan(
                    id = "ep:endpoint",
                    segmentId = "ep",
                    sequence = 0,
                    startUtcMillis = 0L,
                    endUtcMillis = 10 * 60_000L,
                    type = MovementCoverageType.ENDPOINT_INFERRED,
                    confidence = 35,
                    minimumDistanceMeters = 500.0,
                ),
            ),
        )
        val text = timelineMovementLineText(endpoint)
        assertTrue(text.contains("待确认"))
        assertTrue(text.contains("约10 分钟"))
        assertFalse(text.contains("时长未确定"))
        assertFalse(text.contains("部分路线未记录"))
        assertFalse(text.contains("记录跨度"))
        assertEquals("乘车", timelineModeLabel(MotionType.VEHICLE))
    }

    @Test
    fun dec13FourConsecutiveVehiclesFollowedByWalkMergeIntoVehiclePlusWalk() {
        val v1 = move("v1", 0, 39, MotionType.VEHICLE, 8000.0)
        val v2 = move("v2", 39, 42, MotionType.VEHICLE, 600.0).copy(inferenceSource = SegmentInferenceSource.USER_CORRECTION)
        val v3 = move("v3", 42, 43, MotionType.VEHICLE, 200.0)
        val v4 = move("v4", 43, 45, MotionType.VEHICLE, 500.0)
        val w1 = move("w1", 45, 51, MotionType.WALKING, 350.0)

        val result = composeJourneyDisplay(listOf(v1, v2, v3, v4, w1), emptyMap(), emptyList(), zone)

        assertEquals(2, result.size)
        assertEquals(listOf("v1", "v2", "v3", "v4"), result[0].sources.map { it.id })
        assertEquals(listOf("w1"), result[1].sources.map { it.id })
    }

    @Test
    fun sameModeMovementsWithSmallGapUnderOneMinuteMerge() {
        val m1 = move("m1", 0, 2, MotionType.UNKNOWN, 100.0)
        val m2 = move("m2", 2, 4, MotionType.UNKNOWN, 100.0).copy(
            startUtcMillis = 2 * 60_000L + 1_000L, // 1s gap
            endUtcMillis = 4 * 60_000L + 1_000L,
        )

        val merged = composeJourneyDisplay(listOf(m1, m2), emptyMap(), emptyList(), zone).single()
        assertEquals(listOf("m1", "m2"), merged.sources.map { it.id })
    }

    @Test
    fun mergedStayIgnoresFirstSubStayEditedDuration() {
        val sub1 = stay("sub1", 0, 144) // 2h 24m (144m = 8640s)
        val sub2 = stay("sub2", 144, 1128) // 16h 24m
        val edits = mapOf(
            sub1.id to StayUserEdit(segmentId = sub1.id, name = "家", arrivalUtcMillis = 0L, latitude = 0.0, longitude = 0.0, accuracyMeters = 0f, stayDurationSeconds = 8640L),
            sub2.id to StayUserEdit(segmentId = sub2.id, name = "家", arrivalUtcMillis = 144 * 60_000L, latitude = 0.0, longitude = 0.0, accuracyMeters = 0f)
        )

        val mergedDisplay = composeJourneyDisplay(listOf(sub1, sub2), edits, emptyList(), zone).single()
        val mergedDuration = resolveStayDisplayDurationMillis(sub1, edits[sub1.id], mergedDisplay)
        assertEquals(1128 * 60_000L, mergedDuration) // 18h 48m

        val unmergedDuration = resolveStayDisplayDurationMillis(sub1, edits[sub1.id], null)
        assertEquals(8640 * 1000L, unmergedDuration) // 2h 24m
    }

    @Test
    fun checkInWithParenthesizedNameAndNoPlaceIdFusesIntoAutoStay() {
        val autoStay = stay("stay-cafe", 435, 470) // 07:15 - 07:50
        val checkInTrack = TrackPoint(
            id = 10L,
            requestId = "req-cafe",
            destinationId = null,
            name = "栗Cafe（陆家嘴店）",
            lat = 31.23040,
            lon = 121.47370,
            time = 438 * 60_000L, // 07:18
            accuracy = 12f,
            entrySource = TrackEntrySource.CHECK_IN,
            favoriteTier = 2,
            stayDurationSeconds = 1800L, // 30m
        )
        val edits = mapOf(
            autoStay.id to edit(autoStay, name = "栗Cafe（陆家嘴店）", placeId = null, lat = 31.23040, lon = 121.47370),
        )

        val day = composedLifeTimeline(listOf(checkInTrack), listOf(autoStay), edits, zone).single()
        val entry = day.entries.single() as LifeTimelineEntry.Segment
        val display = entry.display!!
        assertEquals(setOf("stay-cafe", "manual-stay:10"), display.sources.map { it.id }.toSet())
        assertEquals(435 * 60_000L, display.startUtcMillis)
        assertEquals(470 * 60_000L, display.endUtcMillis)
    }

    @Test
    fun stayMatchesConfirmedCheckInMatchesParenthesizedNameWithoutPlaceId() {
        val autoStay = stay("stay-lunch", 720, 795)
        val checkInTrack = TrackPoint(
            id = 11L,
            requestId = "req-lunch",
            destinationId = null,
            name = "楼外楼（孤山路店）",
            lat = 31.23040,
            lon = 121.47370,
            time = 725 * 60_000L,
            accuracy = 12f,
            entrySource = TrackEntrySource.CHECK_IN,
            stayDurationSeconds = 3900L,
        )
        val edits = mapOf(
            autoStay.id to edit(autoStay, name = "楼外楼（孤山路店）", placeId = null, lat = 31.23040, lon = 121.47370),
        )

        assertTrue(stayMatchesConfirmedCheckIn(JourneyDisplayEvent(listOf(autoStay)), checkInTrack, edits))
    }

    @Test
    fun pointInTimeCheckInFusesInsideSamePlaceStayAndFormatsDashDuration() {
        val autoStay = stay("stay-point", 600, 660)
        val checkInTrack = TrackPoint(
            id = 12L,
            requestId = "req-point",
            destinationId = null,
            name = "滨江书店",
            lat = 31.23040,
            lon = 121.47370,
            time = 615 * 60_000L,
            accuracy = 12f,
            entrySource = TrackEntrySource.CHECK_IN,
            stayDurationSeconds = null,
        )
        val edits = mapOf(
            autoStay.id to edit(autoStay, name = "滨江书店", placeId = null, lat = 31.23040, lon = 121.47370),
        )

        val day = composedLifeTimeline(listOf(checkInTrack), listOf(autoStay), edits, zone).single()
        val entry = day.entries.single() as LifeTimelineEntry.Segment
        val manualSeg = entry.display!!.sources.single { it.id == "manual-stay:12" }
        assertEquals(checkInTrack.time, manualSeg.startUtcMillis)
        assertEquals(checkInTrack.time, manualSeg.endUtcMillis)
        assertEquals("—", formatStayOverlayDurationValue(manualSeg, entry.display!!.userEdits[manualSeg.id]))
    }

    @Test
    fun checkInWithDifferentPlaceNameDoesNotFuseWithAutoStay() {
        val autoStay = stay("stay-a", 600, 660)
        val checkInTrack = TrackPoint(
            id = 13L,
            requestId = "req-b",
            destinationId = null,
            name = "地点B",
            lat = 31.23040,
            lon = 121.47370,
            time = 615 * 60_000L,
            accuracy = 12f,
            entrySource = TrackEntrySource.CHECK_IN,
            stayDurationSeconds = 1800L,
        )
        val edits = mapOf(
            autoStay.id to edit(autoStay, name = "地点A", placeId = null, lat = 31.23040, lon = 121.47370),
        )

        val day = composedLifeTimeline(listOf(checkInTrack), listOf(autoStay), edits, zone).single()
        assertEquals(2, day.entries.size)
    }

    @Test
    fun pointInTimeCheckInMoreThanTwoMinutesAfterStayDoesNotFuse() {
        val autoStay = stay("stay-far", 600, 660)
        val checkInTrack = TrackPoint(
            id = 14L,
            requestId = "req-far",
            destinationId = null,
            name = "滨江书店",
            lat = 31.23040,
            lon = 121.47370,
            time = 663 * 60_000L, // 3 minutes after stay end
            accuracy = 12f,
            entrySource = TrackEntrySource.CHECK_IN,
            stayDurationSeconds = null,
        )
        val edits = mapOf(
            autoStay.id to edit(autoStay, name = "滨江书店", placeId = null, lat = 31.23040, lon = 121.47370),
        )

        val day = composedLifeTimeline(listOf(checkInTrack), listOf(autoStay), edits, zone).single()
        assertEquals(2, day.entries.size)
    }
}
