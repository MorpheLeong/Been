package com.bugchecking.app

import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

/** Product scenarios, independent of worker scheduling and wall-clock waiting. */
class StayTravelSemanticsTest {
    private val base = 1_800_000_000_000L
    private val minute = 60_000L
    private val zone = ZoneId.of("UTC")
    private fun fix(id: Long, t: Long, meters: Double = 0.0, accuracy: Float = 10f) = LocationSample(
        id = id, utcMillis = base + t * minute,
        elapsedRealtimeNanos = (t + 1) * minute * 1_000_000,
        latitude = 31.23 + meters / 111_195.0, longitude = 121.47,
        horizontalAccuracyMeters = accuracy, source = LocationSampleSource.FUSED, provider = "fused",
    )
    private fun confirmation(anchor: LocationSample, id: Long = 1) = TrackingEvent(
        id, TrackingEventType.STAY_CONFIRMED_AUTOMATIC, anchor.utcMillis + 5 * minute,
        sampleId = anchor.id, stayId = "stay-anchor-${anchor.id}",
    )
    private fun input(points: List<LocationSample>, events: List<TrackingEvent>, end: Long = 120) =
        JourneyReplaySnapshot(base, base + end * minute, points.maxOf { it.id }, 1,
            points, listOf(ActivityObservation(1, base + 18 * minute,
                19 * minute * 1_000_000, MotionType.WALKING, 70, ActivityObservationSource.SYSTEM_STEP)),
            events)
    private fun derive(input: JourneyReplaySnapshot) = DefaultJourneyDerivationEngine().derive(input, zone)

    @Test fun realPLZ110IndoorFactsConvergeWithoutEndpointWalking() {
        val lines = javaClass.getResourceAsStream("/life-journey/plz110-indoor-nov15.tsv")!!
            .bufferedReader().use { it.readLines() }.filter { !it.startsWith("#") && it.isNotBlank() }
            .map { it.split('\t') }
        val points = lines.filter { it[0] == "L" }.map { row ->
            LocationSample(row[1].toLong(), utcMillis = row[2].toLong(),
                elapsedRealtimeNanos = row[3].toLong(), latitude = row[4].toDouble(),
                longitude = row[5].toDouble(), horizontalAccuracyMeters = row[6].toFloat(),
                provider = row[7].takeUnless { it == "-" }, source = LocationSampleSource.valueOf(row[8]))
        }
        val activities = lines.filter { it[0] == "A" }.map { row ->
            ActivityObservation(row[1].toLong(), row[2].toLong(), row[3].toLong(),
                MotionType.valueOf(row[4]), row[5].toInt(), ActivityObservationSource.valueOf(row[6]))
        }
        val events = lines.filter { it[0] == "E" }.map { row ->
            TrackingEvent(row[1].toLong(), TrackingEventType.valueOf(row[3]), row[2].toLong(),
                sampleId = row[4].toLong().takeIf { it > 0 },
                stayId = row[5].takeUnless { it == "-" }, reason = row[6].takeUnless { it == "-" })
        }
        val snapshot = JourneyReplaySnapshot(points.first().utcMillis, points.last().utcMillis,
            points.maxOf { it.id }, activities.maxOf { it.id }, points, activities, events)
        val result = derive(snapshot)
        assertEquals(37, points.size)
        assertEquals(83, activities.size)
        val continued = result.episodes.single { it.id == "stay-anchor-2429" }
        assertTrue(continued.isOngoing)
        assertTrue(canReopenCompletedStay(continued, points.first().utcMillis + 15 * minute, snapshot))
        assertTrue(result.dailySegments.none { it.kind == SegmentKind.MOVEMENT })
        assertEquals(result, derive(snapshot.copy(locations = points.reversed(),
            activities = activities.reversed(), events = events.reversed())))
    }

    @Test fun A_and_G_indoorChoresCoarseOffsetsAndBlackoutsKeepOneStayAcrossAllEntrances() {
        val points = listOf(fix(1, 0), fix(2, 6), fix(3, 18, accuracy = 100f),
            fix(4, 28, 229.4, 72.9f), fix(5, 40), fix(6, 60, 150.0, 100f),
            fix(7, 70, 150.0, 100f), fix(8, 90), fix(9, 120))
        val snapshot = input(points, listOf(confirmation(points.first())))
        val result = derive(snapshot)
        assertEquals(1, result.episodes.size)
        assertTrue(result.episodes.single().isOngoing)
        assertTrue(result.dailySegments.none { it.kind == SegmentKind.MOVEMENT })
        val online = DefaultStayDetector()
        val clock = object : StayClock {
            override fun utcMillis() = base + 120 * minute
            override fun elapsedRealtimeNanos() = 121 * minute * 1_000_000
        }
        val active = StayDetection("stay-anchor-1", 1, StayDetectionState.CONFIRMED_STAY,
            StayConfirmationSource.ALGORITHM, base, base + 6 * minute,
            lastInsideSampleId = 2, lastInsideUtcMillis = base + 6 * minute,
            algorithmVersion = JOURNEY_ALGORITHM_VERSION)
        assertTrue(online.evaluate(StayDetectionSnapshot(active, points, snapshot.activities), clock)
            .upserts.none { it.state == StayDetectionState.COMPLETED_STAY })
        // Removing checkpoint/confirmation does not turn the same facts into travel.
        assertTrue(derive(snapshot.copy(events = emptyList())).dailySegments.none { it.kind == SegmentKind.MOVEMENT })
    }

    @Test fun B_realSpatialDepartureStillEndsStayAndAllowsTravel() {
        val points = listOf(fix(1, 0), fix(2, 6), fix(3, 18),
            fix(4, 19, 100.0), fix(5, 20, 180.0), fix(6, 21, 260.0),
            fix(7, 22, 340.0), fix(8, 28, 340.0))
        val snapshot = input(points, listOf(confirmation(points.first())), 29)
        val result = derive(snapshot)
        val home = result.episodes.first()
        assertFalse(home.isOngoing)
        assertEquals(base + 18 * minute, home.endUtcMillis)
        assertTrue(result.dailySegments.any { it.kind == SegmentKind.MOVEMENT })
        result.dailySegments.filter { it.kind == SegmentKind.MOVEMENT }.forEach {
            assertTrue(movementRespectsConfirmedStays(it, snapshot))
            assertTrue(it.startUtcMillis >= home.endUtcMillis)
        }
    }

    @Test fun C_blackoutEndpointsCannotReleaseConfirmedStayButPreciseLegRemainsLegal() {
        val anchor = fix(1, 0)
        val endpoint = fix(3, 28, 229.4, 72.9f)
        val snapshot = input(listOf(anchor, fix(2, 6), endpoint), listOf(confirmation(anchor)))
        val proposed = JourneySegment("endpoint", base + 6 * minute, endpoint.utcMillis,
            SegmentKind.MOVEMENT, MotionType.WALKING, 35, 0.0, JOURNEY_ALGORITHM_VERSION)
        assertFalse(movementRespectsConfirmedStays(proposed, snapshot))
        assertNotNull(credibleEndpointDistance(fix(4, 18, accuracy = 100f), endpoint))
        // Existence is assessed with full uncertainty; the confirmed-stay gate still blocks this proposal.
        assertNotNull(credibleEndpointDistance(anchor, endpoint.copy(horizontalAccuracyMeters = 10f)))
        assertTrue(movementRespectsConfirmedStays(proposed, snapshot.copy(events = emptyList())))
        val preciseGap = snapshot.copy(events = emptyList(), locations = listOf(anchor,
            endpoint.copy(horizontalAccuracyMeters = 10f)))
        assertTrue(derive(preciseGap).dailySegments.any { it.kind == SegmentKind.MOVEMENT })
    }

    @Test fun D_replayRetryAndFactOrderUseTheSameSpatialMeaning() {
        val points = listOf(fix(1, 0), fix(2, 6), fix(3, 18, accuracy = 100f),
            fix(4, 28, 229.4, 72.9f), fix(5, 90), fix(6, 120))
        val snapshot = input(points, listOf(confirmation(points.first())))
        val expected = derive(snapshot)
        assertEquals(expected, derive(snapshot))
        assertEquals(expected, derive(snapshot.copy(locations = points.reversed())))
        assertEquals(expected, derive(snapshot.copy(locations = points + points[3])))
    }

    @Test fun E_legacyAutomaticEndRequiresPreciseContinuationAndNeverInventsIt() {
        val anchor = fix(1, 0)
        val snapshot = input(listOf(anchor, fix(2, 6), fix(3, 30), fix(4, 40)),
            listOf(confirmation(anchor)))
        val episode = derive(snapshot).episodes.single()
        assertTrue(canReopenCompletedStay(episode, base + 18 * minute, snapshot))
        assertFalse(canReopenCompletedStay(episode, base + 18 * minute,
            snapshot.copy(locations = snapshot.locations.take(3))))
        assertFalse(canReopenCompletedStay(episode, base + 18 * minute,
            snapshot.copy(locations = snapshot.locations.map { it.copy(horizontalAccuracyMeters = 100f) })))
    }

    @Test fun F_manualConfirmationEditsAndProtectedRangesBlockAutomaticReopen() {
        val anchor = fix(1, 0)
        val snapshot = input(listOf(anchor, fix(2, 6), fix(3, 30), fix(4, 40)), listOf(confirmation(anchor)))
        val episode = derive(snapshot).episodes.single()
        assertFalse(canReopenCompletedStay(episode, base + 18 * minute,
            snapshot.copy(protectedStayIds = setOf(episode.id))))
        assertFalse(canReopenCompletedStay(episode, base + 18 * minute,
            snapshot.copy(protectedTimeRanges = listOf((base + 20 * minute)..(base + 25 * minute)))))
        assertFalse(canReopenCompletedStay(episode, base + 18 * minute,
            snapshot.copy(events = listOf(confirmation(anchor).copy(type = TrackingEventType.STAY_CONFIRMED_USER)))))
    }
}
