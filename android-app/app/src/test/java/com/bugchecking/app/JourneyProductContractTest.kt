package com.bugchecking.app

import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

/** Product contracts use relative clocks and anonymous geometry, never special dates or IDs. */
class JourneyProductContractTest {
    private val base = 1_800_000_000_000L
    private val minute = 60_000L
    private fun fix(id: Long, offset: Long, north: Double = 0.0, accuracy: Float = 10f) = LocationSample(
        id, utcMillis = base + offset, elapsedRealtimeNanos = (offset + 10_000) * 1_000_000,
        latitude = 31.23 + north / 111_195.0, longitude = 121.47,
        horizontalAccuracyMeters = accuracy, provider = "fused", source = LocationSampleSource.PASSIVE,
    )
    private fun fixture(name: String) = javaClass.getResourceAsStream("/life-journey/product-movement-v1.tsv")!!
        .bufferedReader().use { it.readLines() }.filter { it.startsWith("$name\t") }
        .mapIndexed { i, line ->
            val row = line.split('\t')
            fix(i + 1L, row[1].toLong(), row[2].toDouble(), row[3].toFloat())
        }
    private fun obs(offset: Long, mode: MotionType) = ActivityObservation(
        1, base + offset, (offset + 10_000) * 1_000_000, mode, 95, ActivityObservationSource.GMS_SAMPLE)
    private fun snapshot(points: List<LocationSample>, activity: List<ActivityObservation> = emptyList(),
        events: List<TrackingEvent> = emptyList(), end: Long = points.maxOf { it.utcMillis }) =
        JourneyReplaySnapshot(points.minOf { it.utcMillis }, end, points.maxOf { it.id },
            activity.maxOfOrNull { it.id } ?: 0L, points, activity, events)
    private fun derive(input: JourneyReplaySnapshot) =
        DefaultJourneyDerivationEngine().derive(input, ZoneId.of("UTC"))
    private fun confirmation(anchor: LocationSample) = TrackingEvent(
        1, TrackingEventType.STAY_CONFIRMED_AUTOMATIC, base + 5 * minute,
        sampleId = anchor.id, stayId = "stay-anchor-${anchor.id}")

    @Test fun passengerStillCannotEraseTrustedSpatialMovementOrInventItsMode() {
        val points = fixture("passenger")
        val result = derive(snapshot(points, listOf(obs(0, MotionType.STILL))))
        val movement = result.dailySegments.filter { it.kind == SegmentKind.MOVEMENT }
        assertTrue(movement.isNotEmpty())
        assertTrue(movement.all { it.motionType == MotionType.UNKNOWN })
        assertTrue(movement.sumOf { it.distanceMeters } > 2400.0)
        assertTrue(movement.all { it.startUtcMillis >= points.first().utcMillis && it.endUtcMillis <= points.last().utcMillis })
    }

    @Test fun activityClassificationAloneNeverCreatesTravel() {
        for (mode in listOf(MotionType.WALKING, MotionType.BICYCLE, MotionType.VEHICLE)) {
            val points = listOf(fix(1, 0), fix(2, 5 * minute))
            assertTrue(derive(snapshot(points, listOf(obs(0, mode)))).dailySegments.none { it.kind == SegmentKind.MOVEMENT })
        }
    }

    @Test fun indoorActivityDriftAndMissingPositionsKeepConfirmedPlace() {
        val points = fixture("stationary")
        val input = snapshot(points, listOf(obs(0, MotionType.WALKING)), listOf(confirmation(points.first())))
        val result = derive(input)
        assertTrue(result.episodes.single().isOngoing)
        assertTrue(result.dailySegments.none { it.kind == SegmentKind.MOVEMENT })
        assertEquals(result, derive(input.copy(locations = points.reversed())))
    }

    @Test fun genuineOutwardMovementStillReleasesStayEvenWhenActivitySaysStill() {
        val points = listOf(fix(1, 0), fix(2, 5 * minute), fix(3, 6 * minute, 120.0),
            fix(4, 7 * minute, 220.0), fix(5, 8 * minute, 320.0))
        val input = snapshot(points, listOf(obs(0, MotionType.STILL)), listOf(confirmation(points.first())))
        val result = derive(input)
        assertFalse(result.episodes.first().isOngoing)
        assertEquals(points[1].utcMillis, result.episodes.first().endUtcMillis)
        assertTrue(result.dailySegments.any { it.kind == SegmentKind.MOVEMENT })
    }

    @Test fun coarseConflictingFixCannotResetMorePreciseDepartureSequence() {
        val anchor = fix(1, 0)
        val inside = fix(2, 5 * minute)
        val first = fix(3, 6 * minute, 200.0, 10f)
        val coarse = fix(4, 6 * minute + 2_000, 0.0, 100f).copy(provider = "network")
        val second = fix(5, 7 * minute, 300.0, 10f)
        val points = listOf(anchor, inside, first, coarse, second)
        val departure = requireNotNull(findStayDeparture(anchor, points))
        assertEquals(inside.id, departure.lastInside.id)
        assertFalse(arbitrateLocationEvidence(points).any { it.id == coarse.id })
        // A precise actual return is retained, rather than suppressed by an old outside fix.
        val returned = fix(6, 7 * minute + 10_000)
        assertTrue(arbitrateLocationEvidence(points + returned).any { it.id == returned.id })
    }

    @Test fun shortSparseTripHasSpatialExistenceWithoutForcedBicycleClassification() {
        for (scenario in listOf("short", "sparse")) {
            val points = fixture(scenario)
            val result = derive(snapshot(points))
            assertTrue(scenario, result.dailySegments.any { it.kind == SegmentKind.MOVEMENT })
            assertTrue(result.dailySegments.filter { it.kind == SegmentKind.MOVEMENT }.all { it.motionType == MotionType.UNKNOWN })
            assertTrue(result.dailySegments.all { it.endUtcMillis <= points.last().utcMillis })
        }
    }

    @Test fun missingTimeIsNeverSplitByMidpointOrAssignedToNearbyModes() {
        val points = fixture("blackout")
        val input = snapshot(points, listOf(obs(0, MotionType.VEHICLE), obs(70 * minute, MotionType.WALKING).copy(id = 2)))
        val movement = derive(input).dailySegments.filter { it.kind == SegmentKind.MOVEMENT }
        assertTrue(movement.any { it.motionType == MotionType.VEHICLE })
        assertTrue(movement.any { it.motionType == MotionType.WALKING })
        val middle = movement.filter { it.startUtcMillis < base + 70 * minute && it.endUtcMillis > base + 2 * minute }
        assertTrue(middle.isNotEmpty())
        assertTrue(middle.all { it.motionType == MotionType.UNKNOWN && it.hasOnlyEndpointTiming() })
        assertTrue(middle.all { it.distanceMeters == 0.0 })
        assertTrue(middle.all { movementLineText(it).contains("时长未确定") })
        assertTrue(movement.filter { it.motionType == MotionType.VEHICLE }.all { it.endUtcMillis <= base + 2 * minute })
        assertTrue(movement.filter { it.motionType == MotionType.WALKING }.all { it.startUtcMillis >= base + 70 * minute })
        assertEquals(derive(input), derive(input.copy(locations = points.reversed(), activities = input.activities.reversed())))
    }

    @Test fun isolatedCoarseEndpointsAndStepsCannotBreakEstablishedStay() {
        val points = listOf(fix(1, 0), fix(2, 5 * minute), fix(3, 10 * minute, accuracy = 100f),
            fix(4, 20 * minute, 229.0, 73f), fix(5, 25 * minute))
        val activity = obs(10 * minute, MotionType.WALKING).copy(source = ActivityObservationSource.SYSTEM_STEP)
        assertTrue(derive(snapshot(points, listOf(activity), listOf(confirmation(points.first()))))
            .dailySegments.none { it.kind == SegmentKind.MOVEMENT })
    }

    @Test fun bootBoundaryCannotBecomeAnEndpointJourney() {
        val before = fix(1, 0)
        val after = fix(2, 60 * minute, 10_000.0).copy(elapsedRealtimeNanos = minute * 1_000_000)
        assertTrue(derive(snapshot(listOf(before, after))).dailySegments.none { it.kind == SegmentKind.MOVEMENT })
    }

    @Test fun clippingCannotMoveLateMeasuredDistanceIntoEarlierUnknownTime() {
        val id = "travel"
        fun span(sequence: Int, start: Long, end: Long, distance: Double) = MovementCoverageSpan(
            "edge-$sequence", id, sequence, base + start, base + end, MovementCoverageType.OBSERVED_ROUTE, 80,
            observedDistanceMeters = distance, geometry = listOf(GeoPoint(31.23,121.47), GeoPoint(31.231,121.47)))
        val leg = JourneySegment(id, base, base + 21 * minute, SegmentKind.MOVEMENT, MotionType.UNKNOWN, 80,
            500.0, JOURNEY_ALGORITHM_VERSION, coverageSpans = listOf(span(0,0,minute,100.0),span(1,20*minute,21*minute,400.0)))
        val early = clipMovement(leg, base, base + 10 * minute)
        assertEquals(100.0, early.distanceMeters, 0.001)
        assertTrue(early.coverageSpans.all { it.endUtcMillis <= base + minute })
        val partial = clipMovement(leg, base, base + minute / 2)
        assertEquals(50.0, partial.distanceMeters, 0.001)
        assertEquals(BoundaryQuality.APPROXIMATE, partial.endBoundaryQuality)
    }

    @Test fun endpointLowerBoundCannotBeProratedIntoAClippedInterval() {
        val points = fixture("sparse")
        val leg = derive(snapshot(points)).dailySegments.single { it.kind == SegmentKind.MOVEMENT }
        assertTrue(leg.minimumDistanceMeters > 0)
        val partial = clipMovement(leg, leg.startUtcMillis, leg.startUtcMillis + minute)
        assertEquals(0.0, partial.minimumDistanceMeters, 0.0)
        assertTrue(partial.coverageSpans.all { it.geometry.isEmpty() })
    }

    @Test fun refutationRequiresPositiveContinuityAndProtectsUserAuthority() {
        val points = listOf(fix(1,0), fix(2,5*minute), fix(3,20*minute),fix(4,25*minute))
        val input = snapshot(points, events = listOf(confirmation(points.first())), end = base + 30 * minute)
        assertTrue(canRefuteMovementRange(input, base + 5 * minute, base + 15 * minute))
        assertFalse(canRefuteMovementRange(input.copy(events = emptyList()), base + 5 * minute, base + 15 * minute))
        assertFalse(canRefuteMovementRange(input.copy(locations = points.dropLast(1)), base + 5 * minute, base + 15 * minute))
        assertFalse(canRefuteMovementRange(input.copy(protectedStayIds = setOf("stay-anchor-1")), base + 5 * minute, base + 15 * minute))
        assertFalse(canRefuteMovementRange(input.copy(protectedTimeRanges = listOf((base+5*minute)..(base+15*minute))), base+5*minute,base+15*minute))
    }

    @Test fun endpointBracketsDoNotBecomeConfirmedDurationOrDailyMovingTime() {
        val points=fixture("sparse")
        val leg=derive(snapshot(points)).dailySegments.single { it.kind==SegmentKind.MOVEMENT }
        assertEquals(0L,leg.spatiallySupportedMovingMillis())
        val edited=leg.copy(motionType=MotionType.BICYCLE,inferenceSource=SegmentInferenceSource.USER_CORRECTION)
        assertTrue(movementLineText(edited).contains("时长未确定"))
        assertEquals(0L,edited.spatiallySupportedMovingMillis())
    }

    @Test fun midnightSlicesConserveTimedEvidenceWithoutAssigningUnknownDistance() {
        val midnight=java.time.LocalDate.of(2027,1,1).atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli()
        val start=midnight-minute
        val end=midnight+minute
        val span=MovementCoverageSpan("edge","trip",0,start,end,MovementCoverageType.OBSERVED_ROUTE,80,
            observedDistanceMeters=200.0,geometry=listOf(GeoPoint(31.23,121.47),GeoPoint(31.232,121.47)))
        val leg=JourneySegment("trip",start,end,SegmentKind.MOVEMENT,MotionType.UNKNOWN,80,200.0,
            JOURNEY_ALGORITHM_VERSION,coverageSpans=listOf(span))
        val slices=splitAtLocalMidnights(leg,null,ZoneId.of("UTC"))
        assertEquals(2,slices.size)
        assertEquals(200.0,slices.sumOf { it.distanceMeters },0.001)
        assertEquals(2*minute,slices.sumOf { it.spatiallySupportedMovingMillis() })
    }

    @Test fun trustworthyModeCanDescribeAShortSpatialTripButNotAnUnmovedPhone() {
        val points=fixture("short")
        assertTrue(derive(snapshot(points,listOf(obs(0,MotionType.BICYCLE)))).dailySegments
            .any { it.kind==SegmentKind.MOVEMENT && it.motionType==MotionType.BICYCLE })
        assertTrue(derive(snapshot(listOf(points.first(),points.last().copy(latitude=points.first().latitude)),
            listOf(obs(0,MotionType.BICYCLE)))).dailySegments.none { it.kind==SegmentKind.MOVEMENT })
    }

    @Test fun trafficPauseWithinOneMeasuredChainDoesNotFragmentTransport() {
        val points=(0L..12L).map { n ->
            val north=when { n<4 -> n*150.0; n<=6 ->450.0; else ->450.0+(n-6)*150.0 }
            fix(n+1,n*30_000,north)
        }
        val activities=listOf(obs(0,MotionType.VEHICLE),obs(120_000,MotionType.STILL).copy(id=2),
            obs(180_000,MotionType.VEHICLE).copy(id=3))
        val segments=derive(snapshot(points,activities)).dailySegments.filter { it.kind==SegmentKind.MOVEMENT }
        assertEquals(1,segments.size)
        assertEquals(MotionType.VEHICLE,segments.single().motionType)
        assertEquals(points.first().utcMillis,segments.single().startUtcMillis)
        assertEquals(points.last().utcMillis,segments.single().endUtcMillis)
    }

    @Test fun corroboratedShortMovementIsNotDiscardedSolelyForBeingUnderAMinute() {
        val points=listOf(fix(1,0),fix(2,10_000,100.0))
        assertTrue(derive(snapshot(points,listOf(obs(0,MotionType.BICYCLE)))).dailySegments
            .any { it.kind==SegmentKind.MOVEMENT && it.distanceMeters>50 })
        val jitter=listOf(fix(1,0),fix(2,10_000,8.0))
        assertTrue(derive(snapshot(jitter,listOf(obs(0,MotionType.BICYCLE)))).dailySegments
            .none { it.kind==SegmentKind.MOVEMENT })
    }

    @Test fun theSameScenarioHasTheSameMeaningAtAFutureClockOriginAndDifferentPlace() {
        val points=fixture("passenger")
        val first=snapshot(points,listOf(obs(0,MotionType.STILL)))
        val shift=173*24*60*minute
        val translated=first.copy(
            rangeStartUtcMillis=first.rangeStartUtcMillis+shift,rangeEndUtcMillis=first.rangeEndUtcMillis+shift,
            locations=points.map { it.copy(utcMillis=it.utcMillis+shift,latitude=it.latitude+0.03,longitude=it.longitude-0.1) },
            activities=first.activities.map { it.copy(utcMillis=it.utcMillis+shift,receivedAtUtcMillis=it.receivedAtUtcMillis+shift) },
        )
        fun meaning(input: JourneyReplaySnapshot)=derive(input).dailySegments.map {
            listOf(it.kind,it.motionType,it.startUtcMillis-input.rangeStartUtcMillis,
                it.endUtcMillis-input.rangeStartUtcMillis,it.startBoundaryQuality,it.endBoundaryQuality)
        }
        assertEquals(meaning(first),meaning(translated))
    }

    @Test fun partialResultsDoNotDeclareTheWholeItemFinalized() {
        val points = fixture("short")
        val input = snapshot(points, end = base + 10 * minute)
        val item = JourneyDerivationItem("trip",DerivationItemKind.MOVEMENT,DerivationItemState.PENDING,
            base,base+10*minute,algorithmVersion=JOURNEY_ALGORITHM_VERSION,updatedAtUtcMillis=base)
        val result = DefaultIncrementalJourneyDeriver().derive(item,input,emptyList(),base+10*minute,ZoneId.of("UTC"))
        assertEquals(DerivationDisposition.SUPPORTED,result.disposition)
        assertEquals(DerivationItemState.PROVISIONAL,result.item.state)
        assertTrue(result.unresolvedRanges.isNotEmpty())
        assertEquals(Long.MAX_VALUE,result.item.nextEvaluationUtcMillis)
    }
}
