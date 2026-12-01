package com.bugchecking.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class LifeJourneyTest {
    @Test fun onlineAndReplayKeepIndoorStayOpenWithStepsAndOneDriftFix() {
        val minute = 60_000L
        val anchor = sample(minute, 31.2304, 121.4737).copy(id = 1)
        val inside = sample(6 * minute, 31.2304, 121.4737).copy(id = 2)
        val outside = sample(9 * minute, 31.2325, 121.4760, accuracy = 80f).copy(id = 3)
        val steps = activity(8 * minute, MotionType.WALKING, 70)
            .copy(id = 1, source = ActivityObservationSource.SYSTEM_STEP)
        val confirmed = StayDetection(
            id = "stay-anchor-1",
            anchorSampleId = anchor.id,
            state = StayDetectionState.CONFIRMED_STAY,
            startedAtUtcMillis = anchor.utcMillis,
            lastInsideSampleId = inside.id,
            lastInsideUtcMillis = inside.utcMillis,
            algorithmVersion = JOURNEY_ALGORITHM_VERSION,
        )
        val locations = listOf(anchor, inside, outside)
        val online = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(confirmed, locations, listOf(steps)),
            object : StayClock {
                override fun utcMillis() = 10 * minute
                override fun elapsedRealtimeNanos() = 10 * minute * 1_000_000
            },
        )
        val replay = DefaultJourneyDerivationEngine().derive(
            JourneyReplaySnapshot(
                0, 10 * minute, 3, 1, locations, listOf(steps),
                listOf(TrackingEvent(
                    type = TrackingEventType.STAY_CONFIRMED_AUTOMATIC,
                    utcMillis = inside.utcMillis,
                    sampleId = anchor.id,
                    stayId = confirmed.id,
                )),
            ),
            ZoneId.of("UTC"),
        )

        assertTrue(online.upserts.isEmpty())
        val replayed = replay.episodes.single { it.id == confirmed.id }
        assertTrue(replayed.isOngoing)
    }

    private fun sample(
        time: Long,
        lat: Double,
        lon: Double,
        accuracy: Float = 5f,
        speed: Float? = null,
    ) = LocationSample(
        utcMillis = time,
        elapsedRealtimeNanos = time * 1_000_000,
        latitude = lat,
        longitude = lon,
        horizontalAccuracyMeters = accuracy,
        speedMetersPerSecond = speed,
        source = LocationSampleSource.GPS,
    )

    private fun activity(time: Long, type: MotionType, confidence: Int = 100) = ActivityObservation(
        utcMillis = time,
        elapsedRealtimeNanos = time * 1_000_000,
        type = type,
        confidence = confidence,
        source = ActivityObservationSource.GMS_TRANSITION,
    )

    @Test fun segmenterSortsDeduplicatesAndMakesExplicitGap() {
        val samples = listOf(
            sample(0, 31.2304, 121.4737),
            sample(60_000, 31.2310, 121.4740),
            sample(60_000, 31.2310, 121.4740),
            sample(10 * 60_000, 31.2400, 121.4800),
        ).reversed()
        val segments = DefaultJourneySegmenter().segment(samples, emptyList())

        assertTrue(segments.zipWithNext().all { (a, b) -> a.startUtcMillis <= b.startUtcMillis })
        assertTrue(segments.any { it.kind == SegmentKind.GAP && it.distanceMeters == 0.0 })
        assertTrue(segments.all { it.endUtcMillis >= it.startUtcMillis && it.distanceMeters >= 0.0 })
    }

    @Test fun longStationaryClusterBecomesStayWithoutInventingDistance() {
        val samples = (0..6).map { minute ->
            sample(minute * 60_000L, 31.2304 + minute * 0.000001, 121.4737)
        }
        val segment = DefaultJourneySegmenter().segment(samples, emptyList()).single()

        assertEquals(SegmentKind.STAY, segment.kind)
        assertEquals(MotionType.STILL, segment.motionType)
        assertEquals(0.0, segment.distanceMeters, 0.0)
    }

    @Test fun sparseStationaryHeartbeatsBecomeOneOngoingStayWithoutGaps() {
        val samples = listOf(
            sample(0, 31.230400, 121.473700),
            sample(10 * 60_000, 31.230405, 121.473704),
            sample(20 * 60_000, 31.230402, 121.473706),
        )

        val segments = DefaultJourneySegmenter().segment(
            samples,
            emptyList(),
            evaluationUtcMillis = 20 * 60_000L,
            evaluationElapsedRealtimeNanos = 20 * 60_000L * 1_000_000L,
        )

        assertEquals(1, segments.size)
        assertEquals(SegmentKind.STAY, segments.single().kind)
        assertTrue(segments.single().isOngoing)
        assertFalse(segments.any { it.kind == SegmentKind.GAP })
    }

    @Test fun oneAnchorWithStillEvidenceBecomesOngoingAfterFiveMinutes() {
        val anchor = sample(0, 31.2304, 121.4737)

        val segments = DefaultJourneySegmenter().segment(
            listOf(anchor),
            listOf(activity(0, MotionType.STILL)),
            evaluationUtcMillis = 5 * 60_000L,
            evaluationElapsedRealtimeNanos = 5 * 60_000L * 1_000_000L,
        )

        assertEquals(1, segments.size)
        assertTrue(segments.single().isOngoing)
        assertEquals(5 * 60_000L, segments.single().endUtcMillis)
    }

    @Test fun oneAnchorWithoutStillEvidenceDoesNotBecomeAStay() {
        val anchor = sample(0, 31.2304, 121.4737)

        val segments = DefaultJourneySegmenter().segment(
            listOf(anchor),
            emptyList(),
            evaluationUtcMillis = 30 * 60_000L,
            evaluationElapsedRealtimeNanos = 30 * 60_000L * 1_000_000L,
        )

        assertTrue(segments.isEmpty())
    }

    @Test fun movementClassificationWithoutDisplacementDoesNotPreventStayCreation() {
        val anchor = sample(0, 31.2304, 121.4737)
        val observations = listOf(
            activity(0, MotionType.STILL),
            activity(4 * 60_000L, MotionType.WALKING),
        )

        val segments = DefaultJourneySegmenter().segment(
            listOf(anchor),
            observations,
            evaluationUtcMillis = 10 * 60_000L,
            evaluationElapsedRealtimeNanos = 10 * 60_000L * 1_000_000L,
        )

        assertEquals(1, segments.size)
        assertEquals(SegmentKind.STAY, segments.single().kind)
        assertTrue(segments.single().isOngoing)
    }

    @Test fun activityClassificationAloneDoesNotEndOngoingStayOrChangeItsId() {
        val anchor = sample(0, 31.2304, 121.4737)
        val still = activity(0, MotionType.STILL)
        val ongoing = DefaultJourneySegmenter().segment(
            listOf(anchor),
            listOf(still),
            evaluationUtcMillis = 6 * 60_000L,
            evaluationElapsedRealtimeNanos = 6 * 60_000L * 1_000_000L,
        ).single()
        val final = DefaultJourneySegmenter().segment(
            listOf(anchor),
            listOf(still, activity(10 * 60_000L, MotionType.WALKING)),
            evaluationUtcMillis = 10 * 60_000L,
            evaluationElapsedRealtimeNanos = 10 * 60_000L * 1_000_000L,
        ).single()

        assertEquals(ongoing.id, final.id)
        assertTrue(final.isOngoing)
        assertEquals(10 * 60_000L, final.endUtcMillis)
    }

    @Test fun elapsedRealtimeResetCannotCreateAnOngoingStayAcrossReboot() {
        val anchor = sample(100_000, 31.2304, 121.4737)

        val segments = DefaultJourneySegmenter().segment(
            listOf(anchor),
            listOf(activity(100_000, MotionType.STILL)),
            evaluationUtcMillis = 20 * 60_000L,
            evaluationElapsedRealtimeNanos = 50_000L,
        )

        assertTrue(segments.isEmpty())
    }

    @Test fun lowQualityOrImpossibleSamplesCannotOverwriteFacts() {
        val valid = sample(0, 31.2304, 121.4737)
        val inaccurate = sample(60_000, 31.2305, 121.4738, accuracy = 2_000f)
        val impossible = sample(120_000, 40.0, 100.0)
        val segments = DefaultJourneySegmenter().segment(listOf(valid, inaccurate, impossible), emptyList())

        assertTrue(segments.isEmpty())
    }

    @Test fun oneFreshLocationCreatesCandidateButNoFormalStaySegment() {
        val anchor = sample(100_000, 31.2304, 121.4737).copy(id = 1)
        assertTrue(DefaultJourneySegmenter().segment(listOf(anchor), emptyList()).isEmpty())
        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(null, listOf(anchor)),
            object : StayClock {
                override fun utcMillis() = anchor.utcMillis
                override fun elapsedRealtimeNanos() = anchor.elapsedRealtimeNanos
            },
        )
        assertEquals(StayDetectionState.CANDIDATE_STAY, result.upserts.single().state)
    }

    @Test fun activityClassifierFallsBackToUnknownWhenEvidenceIsMissing() {
        assertEquals(MotionType.UNKNOWN, SpeedActivityClassifier.classify(null))
        assertEquals(0, SpeedActivityClassifier.confidence(null))
        assertEquals(MotionType.UNKNOWN, SpeedActivityClassifier.classify(0.1f))
        assertEquals(0, SpeedActivityClassifier.confidence(0.1f))
        assertEquals(MotionType.WALKING, SpeedActivityClassifier.classify(1.2f))
        assertEquals(MotionType.VEHICLE, SpeedActivityClassifier.classify(12f))
    }

    @Test fun formalTimelineConsumesPublishedSegmentsAndManualTracksOnly() {
        val manual = TrackPoint(
            id = 1, requestId = "manual", destinationId = null, name = "Home",
            lat = 31.0, lon = 121.0, time = 60_000, accuracy = 5f,
        )
        val entries = mergeLifeTimeline(listOf(manual), emptyList(), ZoneId.of("UTC"))
            .flatMap(LifeTimelineDay::entries)
        assertEquals(1, entries.size)
        assertTrue(entries.single() is LifeTimelineEntry.CheckIn)
    }

    @Test fun passivePolicyUsesFiftyMeterFallbackAndTimeBasedStillHeartbeat() {
        val engine = DefaultTrackingPolicyEngine()
        val capability = LocationCapability(true, precise = true, background = true, providerName = "test")

        assertEquals(50f, engine.policy(RecordingMode.PASSIVE, MotionType.UNKNOWN, capability).minDistanceMeters)
        assertEquals(0f, engine.policy(RecordingMode.PASSIVE, MotionType.STILL, capability).minDistanceMeters)
    }

    @Test fun stationarySensorEvidenceSuppressesKilometerScaleGpsDrift() {
        val samples = listOf(
            sample(0, 31.2304, 121.4737, speed = 0f),
            sample(2 * 60_000, 31.2330, 121.4770, speed = 0f),
            sample(4 * 60_000, 31.2370, 121.4830, speed = 0f),
            sample(6 * 60_000, 31.2400, 121.4900, speed = 0f),
        )
        val segments = DefaultJourneySegmenter().segment(samples, listOf(activity(0, MotionType.STILL)))

        assertEquals(1, segments.size)
        assertEquals(SegmentKind.STAY, segments.single().kind)
        assertEquals(0.0, segments.single().distanceMeters, 0.0)
        assertEquals(1, segments.single().simplifiedRoute.size)
    }

    @Test fun largeJumpWithoutIndependentMotionEvidenceDoesNotCreateDistance() {
        val samples = listOf(
            sample(0, 31.2304, 121.4737),
            sample(5 * 60_000, 31.2400, 121.4850),
        )
        val segment = DefaultJourneySegmenter().segment(samples, emptyList()).single()

        assertEquals(0.0, segment.distanceMeters, 0.0)
        assertEquals(1, segment.simplifiedRoute.size)
    }

    @Test fun corroboratedMovementRetainsRealRouteAndDistance() {
        val samples = listOf(
            sample(0, 31.2304, 121.4737, speed = 4f),
            sample(60_000, 31.2320, 121.4750, speed = 4f),
            sample(120_000, 31.2340, 121.4770, speed = 4f),
        )
        val segment = DefaultJourneySegmenter().segment(samples, listOf(activity(0, MotionType.BICYCLE))).single()

        assertEquals(SegmentKind.MOVEMENT, segment.kind)
        assertEquals(MotionType.BICYCLE, segment.motionType)
        assertTrue(segment.distanceMeters > 300.0)
        assertTrue(segment.simplifiedRoute.size >= 2)
    }

    @Test fun laterMovementEvidenceClearsAnOlderStillAnchor() {
        val samples = listOf(
            sample(0, 31.2304, 121.4737, speed = 0f),
            sample(60_000, 31.2304, 121.4737, speed = 0f),
            sample(120_000, 31.2310, 121.4742, speed = 1.2f),
            sample(180_000, 31.2320, 121.4750, speed = 1.2f),
        )
        val observations = listOf(
            activity(0, MotionType.STILL, 65),
            activity(120_000, MotionType.WALKING, 45),
        )
        val segments = DefaultJourneySegmenter().segment(samples, observations)

        assertTrue(segments.sumOf(JourneySegment::distanceMeters) > 100.0)
    }

    @Test fun timelineKeepsCheckInsAndInferredSegmentsAsSeparateEntries() {
        val track = TrackPoint(7, "r", null, "外滩", 31.23, 121.47, 1_000, 5f)
        val segment = JourneySegment(
            id = "stay", startUtcMillis = 500, endUtcMillis = 1_500,
            kind = SegmentKind.STAY, motionType = MotionType.STILL, confidence = 80,
            distanceMeters = 0.0, algorithmVersion = 1,
        )
        val entries = mergeLifeTimeline(listOf(track), listOf(segment), ZoneId.of("UTC")).single().entries

        assertEquals(2, entries.size)
        assertTrue(entries.any { it is LifeTimelineEntry.CheckIn })
        assertTrue(entries.any { it is LifeTimelineEntry.Segment })
    }

    @Test fun completeJourneyTimelineShowsMovementButStillHidesGaps() {
        val stay = JourneySegment("stay", 0, 1, SegmentKind.STAY, MotionType.STILL, 85, 0.0, 3)
        val movement = JourneySegment("move", 1, 2, SegmentKind.MOVEMENT, MotionType.WALKING, 80, 10.0, 3)
        val gap = JourneySegment("gap", 2, 3, SegmentKind.GAP, MotionType.UNKNOWN, 0, 0.0, 3)

        assertEquals(listOf(stay, movement), visibleLifeJourneySegments(listOf(stay, movement, gap), emptyMap()))
    }

    @Test fun movementBuilderCreatesStableOngoingRouteAfterCompletedStay() {
        val completed = StayDetection(
            id = "stay-anchor-1",
            anchorSampleId = 1,
            state = StayDetectionState.COMPLETED_STAY,
            startedAtUtcMillis = 0,
            confirmedAtUtcMillis = 300_000,
            completedAtUtcMillis = 600_000,
            lastInsideSampleId = 2,
            lastInsideUtcMillis = 600_000,
            algorithmVersion = 4,
        )
        val candidate = StayDetection(
            id = "stay-anchor-3",
            anchorSampleId = 3,
            state = StayDetectionState.CANDIDATE_STAY,
            startedAtUtcMillis = 660_000,
            lastInsideSampleId = 3,
            lastInsideUtcMillis = 660_000,
            algorithmVersion = 4,
        )
        val samples = listOf(
            sample(600_000, 31.2300, 121.4700, accuracy = 10f).copy(id = 2),
            sample(660_000, 31.2320, 121.4720, accuracy = 10f).copy(id = 3),
            sample(720_000, 31.2340, 121.4740, accuracy = 10f).copy(id = 4),
        )

        val movements = DefaultMovementSegmentBuilder().build(
            completed,
            candidate,
            samples,
            listOf(activity(610_000, MotionType.BICYCLE)),
            evaluationUtcMillis = 720_000,
        )
        val movement = movements.single()

        assertTrue(movement.id.startsWith("movement-"))
        assertTrue(movement.isOngoing)
        assertEquals(MotionType.BICYCLE, movement.motionType)
        assertTrue(movement.distanceMeters > 0.0)
        assertTrue(movement.simplifiedRoute.size >= 2)
    }

    @Test fun movementBuilderRejectsAccuracyOnlyDrift() {
        val completed = StayDetection(
            id = "stay-anchor-1", anchorSampleId = 1, state = StayDetectionState.COMPLETED_STAY,
            startedAtUtcMillis = 0, completedAtUtcMillis = 600_000,
            lastInsideSampleId = 1, lastInsideUtcMillis = 600_000, algorithmVersion = 4,
        )
        val samples = listOf(
            sample(600_000, 31.2300, 121.4700, accuracy = 100f).copy(id = 1),
            sample(660_000, 31.2302, 121.4702, accuracy = 100f).copy(id = 2),
        )

        assertTrue(DefaultMovementSegmentBuilder().build(completed, null, samples, emptyList(), 660_000).isEmpty())
    }

    @Test fun storedSpeedCannotLaunderAnImplausibleLocationJumpIntoDistance() {
        val points = MovementEvidencePreprocessor().preprocess(listOf(
            sample(0, 31.23, 121.47, accuracy = 5f, speed = 1.0f).copy(id = 1),
            sample(60_000, -20.0, 40.0, accuracy = 5f, speed = 1.0f).copy(id = 2),
        ))

        assertTrue(points.last().speedValid)
        assertEquals(null, points.last().effectiveDistanceFromPreviousMeters)
    }

    @Test fun movementBuilderSplitsBicycleAndWalkingInsteadOfUsingLastObservationForWholeWindow() {
        val completed = StayDetection(
            id = "stay-anchor-1", anchorSampleId = 1, state = StayDetectionState.COMPLETED_STAY,
            startedAtUtcMillis = -600_000, completedAtUtcMillis = 0,
            lastInsideSampleId = 1, lastInsideUtcMillis = 0, algorithmVersion = 4,
        )
        val next = StayDetection(
            id = "stay-anchor-99", anchorSampleId = 99, state = StayDetectionState.CONFIRMED_STAY,
            startedAtUtcMillis = 10 * 60_000L, confirmedAtUtcMillis = 15 * 60_000L,
            lastInsideSampleId = 99, lastInsideUtcMillis = 15 * 60_000L, algorithmVersion = 4,
        )
        val samples = (0..20).map { index ->
            val time = index * 30_000L
            val bicycle = time < 6 * 60_000L
            sample(
                time,
                31.2300 + index * if (bicycle) 0.00030 else 0.00008,
                121.4700,
                accuracy = 8f,
                speed = if (bicycle) 4.0f else 1.2f,
            ).copy(id = index + 1L)
        }

        val movements = DefaultMovementSegmentBuilder().build(
            completed,
            next,
            samples,
            listOf(
                activity(0, MotionType.BICYCLE),
                activity(6 * 60_000L, MotionType.WALKING),
            ),
            evaluationUtcMillis = 10 * 60_000L,
        )

        // The first activity observation expires before walking begins. Preserve that
        // small spatial interval as unknown instead of dropping it or inventing running.
        assertEquals(listOf(MotionType.BICYCLE, MotionType.UNKNOWN, MotionType.WALKING),
            movements.map { it.motionType }.distinct())
        assertTrue(movements.zipWithNext().all { (a, b) -> a.endUtcMillis <= b.startUtcMillis })
        assertTrue(movements.all { it.distanceMeters >= 0.0 })
    }

    @Test fun movementAssemblerKeepsUserCorrectedTimeRangeOutOfAutomaticOutput() {
        val windows = listOf(
            DecodedMovementWindow(
                MovementWindow(0, 120_000, listOf(1, 2), 4.0, 4.5, 200.0, MotionType.BICYCLE, 90, false),
                MotionType.BICYCLE,
                90,
            ),
            DecodedMovementWindow(
                MovementWindow(60_000, 180_000, listOf(2, 3), 4.0, 4.5, 200.0, MotionType.BICYCLE, 90, false),
                MotionType.BICYCLE,
                90,
            ),
        )
        val points = listOf(
            MovementEvidencePoint(sample(0, 31.23, 121.47).copy(id = 1)),
            MovementEvidencePoint(sample(90_000, 31.231, 121.47).copy(id = 2), 100.0, 1.1, true),
            MovementEvidencePoint(sample(180_000, 31.232, 121.47).copy(id = 3), 100.0, 1.1, true),
        )

        val segments = MovementLegAssembler().assemble(
            windows,
            points,
            revision = 1,
            ongoing = false,
            protectedRanges = listOf(60_000L..120_000L),
        )

        assertTrue(segments.none { it.startUtcMillis < 120_000L && it.endUtcMillis > 60_000L })
    }

    @Test fun movementLineUsesTruthfulUnknownCopyWithoutCardDiagnostics() {
        val segment = JourneySegment(
            "unknown", 0, 120_000, SegmentKind.MOVEMENT, MotionType.UNKNOWN, 0, 0.0, 4,
        )

        assertEquals("方式待确认 · 2 分钟", movementLineText(segment))
    }

    @Test fun passivePolicyUsesHighAccuracyOnlyForTrustedMovement() {
        val engine = DefaultTrackingPolicyEngine()
        val precise = LocationCapability(true, precise = true, background = true, providerName = "fused")

        assertTrue(engine.policy(RecordingMode.PASSIVE, MotionType.BICYCLE, precise).highAccuracy)
        assertFalse(engine.policy(RecordingMode.PASSIVE, MotionType.STILL, precise).highAccuracy)
        assertFalse(engine.policy(RecordingMode.PASSIVE, MotionType.UNKNOWN, precise).highAccuracy)
    }

    @Test fun developerAnnotationKeepsAccuracyAndConfidenceOutsideCardContent() {
        assertEquals(
            "开发批注 · 定位精度 ±24米 · 推断置信度 85%",
            formatLifeJourneyDeveloperAnnotation(24.4f, 85),
        )
    }

    @Test fun timelineOrdersNewestFirstAndUsesCorrectedArrivalTime() {
        val older = TrackPoint(1, "old", null, "旧记录", 31.2, 121.4, 1_000, 5f)
        val stay = JourneySegment(
            id = "stay-new", startUtcMillis = 2_000, endUtcMillis = 8_000,
            kind = SegmentKind.STAY, motionType = MotionType.STILL, confidence = 80,
            distanceMeters = 0.0, algorithmVersion = 1,
        )
        val edit = StayUserEdit("stay-new", "修正停留", 9_000, 31.2, 121.4, 10f)
        val entries = mergeLifeTimeline(
            listOf(older), listOf(stay), ZoneId.of("UTC"), mapOf(stay.id to edit),
        ).single().entries

        assertEquals("segment-stay-new", entries.first().stableKey)
        assertEquals(9_000, entries.first().timeUtcMillis)
    }

    @Test fun stayDurationFormattingKeepsSecondsAndAllowsLongDurations() {
        assertEquals("08秒", formatStayDurationSeconds(8))
        assertEquals("2小时 13分钟 08秒", formatStayDurationSeconds(2 * 3600L + 13 * 60L + 8))
        assertEquals("27:00:05", formatStayDurationInput(27 * 3600L + 5))
        assertEquals("", formatStayDurationInput(null))
    }

    @Test fun trackingStatusCopyNeverClaimsReadyForStaleOrLimitedSubscriptions() {
        assertEquals("全天低功耗记录已就绪", lifeTrackingHeadline(LifeTrackingRuntimeStatus.READY))
        assertEquals("生活轨迹记录可能已中断", lifeTrackingHeadline(LifeTrackingRuntimeStatus.STALE))
        assertEquals(
            "部分系统能力不可用；记录可能不完整",
            lifeTrackingSupportingText(LifeTrackingRuntimeStatus.LIMITED, locationGranted = true, retentionDays = 30),
        )
    }

    @Test fun mapRoutesUseSeparateLineStringsAndNeverConnectGaps() {
        val movementA = JourneySegment(
            "a", 0, 60_000, SegmentKind.MOVEMENT, MotionType.WALKING, 80, 100.0, 1,
            simplifiedRoute = listOf(GeoPoint(31.23, 121.47), GeoPoint(31.231, 121.471)),
        )
        val gap = JourneySegment("gap", 60_000, 600_000, SegmentKind.GAP, MotionType.UNKNOWN, 0, 0.0, 1)
        val movementB = JourneySegment(
            "b", 600_000, 660_000, SegmentKind.MOVEMENT, MotionType.VEHICLE, 70, 500.0, 1,
            simplifiedRoute = listOf(GeoPoint(31.24, 121.48), GeoPoint(31.25, 121.49)),
        )

        val features = trackRouteFeatureCollection(
            emptyList(), ZoneId.of("UTC"), listOf(movementA, gap, movementB),
        ).features().orEmpty()
        assertEquals(2, features.size)
        assertFalse(features.any { it.getStringProperty("segment_id") == "gap" })
    }

    @Test fun crossMidnightStayCreatesTwoDailySlicesWithOneEpisode() {
        val zone = ZoneId.of("UTC")
        val start = ZonedDateTime.of(2026, 11, 8, 23, 55, 0, 0, zone).toInstant().toEpochMilli()
        val locations = listOf(
            sample(start, 31.2304, 121.4737).copy(id = 1),
            sample(start + 10 * 60_000L, 31.230401, 121.473701).copy(id = 2),
        )
        val snapshot = JourneyReplaySnapshot(
            start,
            start + 15 * 60_000L,
            2,
            0,
            locations,
            emptyList(),
        )

        val result = DefaultJourneyDerivationEngine().derive(snapshot, zone)

        assertEquals(1, result.episodes.size)
        val staySlices = result.dailySegments.filter { it.kind == SegmentKind.STAY }
        assertEquals(2, staySlices.size)
        assertEquals(1, staySlices.mapNotNull(JourneySegment::episodeId).distinct().size)
        assertEquals(listOf("2026-11-08", "2026-11-09"), staySlices.map { it.localDate.toString() })
        assertTrue(staySlices.last().isOngoing)
    }

    @Test fun retainedFactReplayIsDeterministicAndDoesNotReadStuckOnlineState() {
        val locations = listOf(
            sample(0, 31.2304, 121.4737).copy(id = 442),
            sample(10 * 60_000L, 31.2304, 121.4737).copy(id = 443),
            sample(20 * 60_000L, 31.2404, 121.4837).copy(id = 925),
            sample(21 * 60_000L, 31.2405, 121.4838).copy(id = 926),
        )
        val snapshot = JourneyReplaySnapshot(0, 30 * 60_000L, 926, 0, locations, emptyList())
        val engine = DefaultJourneyDerivationEngine()

        val first = engine.derive(snapshot, ZoneId.of("UTC"))
        val second = engine.derive(snapshot, ZoneId.of("UTC"))

        assertEquals(first, second)
        assertTrue(first.dailySegments.any { it.startUtcMillis >= 10 * 60_000L })
    }

    @Test fun confirmedEventHistoryPreservesDistinctVisitsAndEndsStuckVisitAfterRebootDeparture() {
        val locations = listOf(
            sample(0, 31.2304, 121.4737).copy(id = 414),
            sample(5 * 60_000L, 31.2304, 121.4737).copy(id = 427),
            sample(10 * 60_000L, 31.2404, 121.4837).copy(id = 429),
            sample(15 * 60_000L, 31.2404, 121.4837).copy(id = 440),
            sample(20 * 60_000L, 31.2504, 121.4937).copy(id = 442),
            sample(30 * 60_000L, 31.2504, 121.4937).copy(id = 923),
            sample(40 * 60_000L, 31.2604, 121.5037).copy(
                id = 925,
                elapsedRealtimeNanos = 60_000L * 1_000_000L,
            ),
            sample(41 * 60_000L, 31.2605, 121.5038).copy(
                id = 926,
                elapsedRealtimeNanos = 2 * 60_000L * 1_000_000L,
            ),
        )
        val events = listOf(
            TrackingEvent(type = TrackingEventType.STAY_CONFIRMED_AUTOMATIC, utcMillis = 0, sampleId = 414, stayId = "stay-anchor-414"),
            TrackingEvent(type = TrackingEventType.STAY_COMPLETED, utcMillis = 6 * 60_000L, sampleId = 427, stayId = "stay-anchor-414"),
            TrackingEvent(type = TrackingEventType.STAY_CONFIRMED_AUTOMATIC, utcMillis = 10 * 60_000L, sampleId = 429, stayId = "stay-anchor-429"),
            TrackingEvent(type = TrackingEventType.STAY_COMPLETED, utcMillis = 16 * 60_000L, sampleId = 440, stayId = "stay-anchor-429"),
            TrackingEvent(type = TrackingEventType.STAY_CONFIRMED_AUTOMATIC, utcMillis = 20 * 60_000L, sampleId = 442, stayId = "stay-anchor-442"),
        )

        val result = DefaultJourneyDerivationEngine().derive(
            JourneyReplaySnapshot(0, 50 * 60_000L, 926, 0, locations, emptyList(), events),
            ZoneId.of("UTC"),
        )

        assertEquals(listOf("stay-anchor-414", "stay-anchor-429", "stay-anchor-442"), result.episodes.map(VisitEpisode::id))
        assertEquals(5 * 60_000L, result.episodes[0].endUtcMillis)
        assertEquals(15 * 60_000L, result.episodes[1].endUtcMillis)
        assertEquals(30 * 60_000L, result.episodes[2].endUtcMillis)
        assertFalse(result.episodes[2].isOngoing)
        assertTrue(result.dailySegments.zipWithNext().all { (left, right) -> left.endUtcMillis <= right.startUtcMillis })
        val movements = result.dailySegments.filter { it.kind == SegmentKind.MOVEMENT }
        assertTrue(movements.any { it.startUtcMillis < 10 * 60_000L && it.endUtcMillis > 5 * 60_000L })
        assertTrue(movements.any { it.startUtcMillis < 20 * 60_000L && it.endUtcMillis > 15 * 60_000L })
        val sparseFallbacks = movements.filter { it.id.startsWith("movement-unknown-between-") }
        assertTrue(sparseFallbacks.all { it.distanceMeters == 0.0 && it.confidence == 0 })
    }

    @Test fun sparseObjectiveDisplacementBecomesUnknownMovementInsteadOfDisappearing() {
        val locations = listOf(
            sample(0, 31.2304, 121.4737, accuracy = 20f).copy(id = 1),
            sample(12 * 60_000L, 31.2404, 121.4837, accuracy = 20f).copy(id = 2),
        )
        val result = DefaultJourneyDerivationEngine().derive(
            JourneyReplaySnapshot(0, 12 * 60_000L, 2, 0, locations, emptyList()),
            ZoneId.of("UTC"),
        )

        val movement = result.dailySegments.single()
        assertEquals(SegmentKind.MOVEMENT, movement.kind)
        assertEquals(MotionType.UNKNOWN, movement.motionType)
        assertEquals(0.0, movement.distanceMeters, 0.0)
    }

    @Test fun locationFactKeyDeduplicatesPrimaryAndHeartbeatDeliveryOfSameOsFix() {
        val primary = sample(60_000, 31.23, 121.47).copy(id = 1, provider = "fused")
        val heartbeat = primary.copy(id = 2, source = LocationSampleSource.PASSIVE, provider = "network")

        assertEquals(locationFactKey(primary), locationFactKey(heartbeat))
    }

    @Test fun ignoredStayTimeMergesIntoFollowingMovementWithoutCreatingAVisibleHole() {
        val ignored = JourneySegment("ignored", 60_000, 360_000, SegmentKind.STAY, MotionType.STILL, 70, 0.0, 11)
        val following = JourneySegment("walk", 360_000, 600_000, SegmentKind.MOVEMENT, MotionType.WALKING, 75, 300.0, 11)

        val merged = composeJourneyDisplay(
            listOf(ignored, following),
            mapOf("ignored" to StayUserEdit("ignored", "", 60_000, 31.23, 121.47, 20f, suppressed = true)),
        ).single()
        assertEquals(60_000L, merged.startUtcMillis)
        assertEquals(listOf(ignored), merged.ignoredStays)
        assertEquals(listOf(following), merged.sources)
        assertEquals(360_000L, merged.editingSource("walk").startUtcMillis)
        assertEquals(300.0, merged.recordedDistanceMeters, 0.0)
    }

    @Test fun derivationNeverAssignsTheSameInstantToStayAndMovement() {
        val stay = JourneySegment("stay", 60_000, 180_000, SegmentKind.STAY, MotionType.STILL, 85, 0.0, 6)
        val movement = JourneySegment("move", 0, 240_000, SegmentKind.MOVEMENT, MotionType.UNKNOWN, 0, 0.0, 6)

        val normalized = normalizeDerivedTimeline(listOf(movement, stay))

        assertTrue(normalized.zipWithNext().all { (left, right) -> left.endUtcMillis <= right.startUtcMillis })
        assertEquals(1, normalized.count { it.kind == SegmentKind.STAY })
        assertEquals(2, normalized.count { it.kind == SegmentKind.MOVEMENT })
    }

    @Test fun normalizationDropsFullyCoveredLaterSegmentBeforeConstructingInvalidBounds() {
        val outer = JourneySegment("outer", 0, 300_000, SegmentKind.MOVEMENT, MotionType.BICYCLE, 80, 800.0, 7)
        val covered = JourneySegment("covered", 60_000, 120_000, SegmentKind.MOVEMENT, MotionType.WALKING, 70, 50.0, 7)

        val normalized = normalizeDerivedTimeline(listOf(outer, covered))

        assertEquals(listOf("outer"), normalized.map(JourneySegment::id))
    }

    @Test fun isolatedStillEventCannotStretchSingleLocationAcrossDays() {
        val anchor = sample(0, 31.2304, 121.4737).copy(id = 1)
        val result = DefaultJourneySegmenter().segment(
            listOf(anchor),
            listOf(activity(0, MotionType.STILL)),
            evaluationUtcMillis = 3 * 24 * 60 * 60_000L,
            evaluationElapsedRealtimeNanos = null,
        )

        val stay = result.single()
        assertFalse(stay.isOngoing)
        assertTrue(stay.endUtcMillis - stay.startUtcMillis <= 15 * 60_000L)
    }

    @Test fun staleActivityDoesNotFillAProlongedLocationBlackout() {
        val windows = MovementWindower().window(
            points = emptyList(),
            observations = listOf(activity(0, MotionType.VEHICLE)),
            startUtcMillis = 0,
            endUtcMillis = 60 * 60_000L,
        )

        assertTrue(windows.isEmpty())
        val points = MovementEvidencePreprocessor().preprocess(listOf(
            sample(10 * 60_000L,31.23,121.47).copy(id=1),
            sample(11 * 60_000L,31.231,121.47).copy(id=2),
        ))
        val spatial = MovementWindower().window(points,listOf(activity(0,MotionType.VEHICLE)),
            10*60_000L,11*60_000L)
        assertTrue(spatial.isNotEmpty())
        assertTrue(spatial.all { it.activityType == null })
    }

    @Test fun activityOnlyWalkingRemainsEvidenceAndDoesNotPublishAJourney() {
        val observations = listOf(
            activity(0, MotionType.WALKING),
            activity(2 * 60_000L, MotionType.WALKING),
            activity(4 * 60_000L, MotionType.WALKING),
        )
        val windows = MovementWindower().window(emptyList(), observations, 0, 7 * 60_000L)
        val legs = MovementLegAssembler().assemble(
            MovementModeDecoder().decode(windows), emptyList(), revision = 1, ongoing = false,
        )

        assertTrue(legs.isEmpty())
    }

    @Test fun walkingInsideAStationaryRegionRemainsOneStay() {
        val samples = listOf(
            sample(0, 31.2304, 121.4737, accuracy = 15f),
            sample(5 * 60_000L, 31.23042, 121.47372, accuracy = 15f),
            sample(10 * 60_000L, 31.23041, 121.47371, accuracy = 15f),
        )
        val observations = listOf(
            activity(2 * 60_000L, MotionType.WALKING, 90),
            activity(7 * 60_000L, MotionType.WALKING, 90),
        )

        val segments = DefaultJourneySegmenter().segment(samples, observations)

        assertEquals(1, segments.size)
        assertEquals(SegmentKind.STAY, segments.single().kind)
        assertTrue(segments.none { it.kind == SegmentKind.MOVEMENT })
    }

    @Test fun rebootCutsWalkingAtBootAndDoesNotJoinIsolatedEndpoints() {
        val minute = 60_000L
        val before = (0L..3L).map { offset ->
            sample((100 + offset) * minute, 31.2304 + offset * 0.0005, 121.4737, speed = 1.4f)
                .copy(id = offset + 1)
        }
        val boot = 104 * minute
        val after = sample(123 * minute, 31.236, 121.4737, accuracy = 100f)
            .copy(id = 5, elapsedRealtimeNanos = 19 * minute * 1_000_000)
        val observations = (0L..3L).map { activity((100 + it) * minute, MotionType.WALKING) } +
            activity(after.utcMillis, MotionType.STILL)
        val completed = StayDetection(
            id = "previous", anchorSampleId = 1, state = StayDetectionState.COMPLETED_STAY,
            startedAtUtcMillis = 90 * minute, completedAtUtcMillis = before.first().utcMillis,
            lastInsideSampleId = 1, lastInsideUtcMillis = before.first().utcMillis,
            algorithmVersion = JOURNEY_ALGORITHM_VERSION,
        )

        val legs = DefaultMovementSegmentBuilder().build(
            completed, null, before + after, observations, 125 * minute,
        )
        assertTrue(legs.any { it.motionType == MotionType.WALKING && it.distanceMeters > 0 })
        assertTrue(legs.all { it.endUtcMillis <= boot })
        assertTrue(legs.none { leg -> leg.coverageSpans.any { it.endSampleId == after.id } })
        assertTrue(UnlocatedMovementResolver().resolve(
            MovementEvidencePreprocessor().preprocess(listOf(before.last(), after)),
            observations, before.last().utcMillis, after.utcMillis, emptyList(),
        ).isEmpty())
    }

    @Test fun endpointEvidenceAddsMinimumDistanceAndDashedGeometryToActivityMovement() {
        val before = sample(0, 31.2304, 121.4737).copy(id = 1)
        val after = sample(70 * 60_000L, 31.2320, 121.4755).copy(id = 2)
        val points = MovementEvidencePreprocessor().preprocess(listOf(before, after))
        val walking = JourneySegment(
            "walk", 0, 10 * 60_000L, SegmentKind.MOVEMENT, MotionType.WALKING, 70, 0.0, 11,
            coverageSpans = listOf(MovementCoverageSpan(
                "walk:activity", "walk", 0, 0, 10 * 60_000L,
                MovementCoverageType.ACTIVITY_ONLY, 70,
            )),
        )
        val resolved = UnlocatedMovementResolver().resolve(
            points,
            listOf(activity(0, MotionType.WALKING), activity(10 * 60_000L, MotionType.STILL)),
            0,
            70 * 60_000L,
            listOf(walking),
        ).single()

        assertTrue(resolved.minimumDistanceMeters > 50.0)
        assertEquals(BoundaryQuality.APPROXIMATE, resolved.startBoundaryQuality)
        assertEquals(MotionType.UNKNOWN, resolved.motionType)
        assertTrue(resolved.coverageSpans.any {
            it.type == MovementCoverageType.ENDPOINT_INFERRED && it.geometry.size == 2
        })
        assertEquals(1, inferredTrackRouteFeatureCollection(listOf(resolved)).features().orEmpty().size)
        assertTrue(movementLineText(resolved).contains("至少"))
    }

    @Test fun blackoutEvidenceCannotAttachToAnEarlierNonOverlappingLeg() {
        val before = sample(10 * 60_000L, 31.2304, 121.4737).copy(id = 1)
        val after = sample(30 * 60_000L, 31.2320, 121.4755).copy(id = 2)
        val earlier = JourneySegment(
            "earlier", 0, 8 * 60_000L, SegmentKind.MOVEMENT, MotionType.WALKING, 70, 150.0, 13,
        )
        val resolved = UnlocatedMovementResolver().resolve(
            MovementEvidencePreprocessor().preprocess(listOf(before, after)),
            listOf(activity(11 * 60_000L, MotionType.WALKING)),
            0, after.utcMillis, listOf(earlier),
        )
        assertEquals(earlier, resolved.first())
        assertEquals(before.utcMillis, resolved.last().startUtcMillis)
        assertTrue(resolved.last().coverageSpans.all { it.startUtcMillis < it.endUtcMillis })
    }

    @Test fun highSpeedBlackoutEndpointRemainsAContinuousUnknownJourney() {
        val before = sample(0, 31.2304, 121.4737).copy(id = 1)
        val after = sample(70 * 60_000L, 32.2304, 122.4737).copy(id = 2)
        val resolved = UnlocatedMovementResolver().resolve(
            MovementEvidencePreprocessor().preprocess(listOf(before, after)),
            listOf(activity(5 * 60_000L, MotionType.VEHICLE)),
            0,
            70 * 60_000L,
            emptyList(),
        ).single()

        assertEquals(MotionType.UNKNOWN, resolved.motionType)
        assertTrue(resolved.minimumDistanceMeters > 100_000.0)
        assertEquals(0.0, resolved.distanceMeters, 0.0)
        assertTrue(resolved.coverageSpans.single().type == MovementCoverageType.ENDPOINT_INFERRED)
        assertTrue(movementLineText(resolved).contains("部分路线未记录"))
    }
}
