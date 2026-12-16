package com.bugchecking.app

import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StayDetectorTest {
    private val baseUtc = 1_800_000_000_000L
    private val baseElapsed = 10_000_000_000L

    private fun sample(
        id: Long,
        minutes: Long,
        lat: Double = 31.2304,
        lon: Double = 121.4737,
        accuracy: Float = 10f,
        elapsedOffsetMinutes: Long = minutes,
        mock: Boolean = false,
    ) = LocationSample(
        id = id,
        utcMillis = baseUtc + minutes * 60_000L,
        elapsedRealtimeNanos = baseElapsed + elapsedOffsetMinutes * 60_000_000_000L,
        latitude = lat,
        longitude = lon,
        horizontalAccuracyMeters = accuracy,
        source = LocationSampleSource.FUSED,
        isMock = mock,
    )

    private fun clock(minutes: Long) = object : StayClock {
        override fun utcMillis() = baseUtc + minutes * 60_000L
        override fun elapsedRealtimeNanos() = baseElapsed + minutes * 60_000_000_000L
    }

    private fun candidate(anchor: LocationSample) = DefaultStayDetector()
        .evaluate(StayDetectionSnapshot(null, listOf(anchor)), clock(0))
        .upserts.single()

    @Test fun persistentOffsetsDoNotEndStayButIndependentOutwardFixesDo() {
        // Relative distances, reported accuracies and minutes between observations
        // are from 15:33 and 19:46, with synthetic coordinates.
        for ((distance, minutes, accuracy) in listOf(Triple(130.7, 10L, 100f), Triple(109.3, 6L, 36f))) {
            val anchorProvider = if (accuracy == 100f) "network" else "fused"
            val anchorAccuracy = if (accuracy == 100f) 15f else 100f
            val anchor = sample(1, 0, accuracy = anchorAccuracy).copy(provider = anchorProvider)
            val inside = sample(2, 6, accuracy = anchorAccuracy).copy(provider = anchorProvider)
            val provider = if (accuracy == 100f) "fused" else "network"
            val first = offsetFix(3, 7, anchor, distance, accuracy, provider)
            val repeat = offsetFix(4, 7 + minutes, anchor, distance, accuracy, provider)
            val confirmed = DefaultStayDetector().evaluate(
                StayDetectionSnapshot(candidate(anchor), listOf(anchor, inside)), clock(6),
            ).upserts.single()

            val fixes = listOf(anchor, inside, first, repeat)
            assertNull(findStayDeparture(anchor, fixes))
            val switched = repeat.copy(provider = if (provider == "fused") "network" else "fused")
            assertNull(findStayDeparture(anchor, listOf(anchor, inside, first, switched)))
            assertFalse(DefaultStayDetector().evaluate(
                StayDetectionSnapshot(confirmed, fixes), clock(20),
            ).transitions.any { it.type == TrackingEventType.STAY_COMPLETED })

            val rejoin = sample(5, 20)
            val walking = listOf(
                offsetFix(6, 21, anchor, 110.0, 8f, "gps"),
                offsetFix(7, 22, anchor, 185.0, 8f, "gps"),
            )
            val departure = requireNotNull(findStayDeparture(anchor, fixes + rejoin + walking))
            assertEquals(rejoin.id, departure.lastInside.id)
            assertEquals(walking.first().id, departure.firstOutside.id)
        }
    }

    @Test fun replayCorrectsOnlyCorrelatedEndWithVerifiedReturnAndLaterDeparture() {
        val anchor = sample(1, 0)
        val inside = sample(2, 6)
        val first = offsetFix(3, 7, anchor, 130.7, 100f, "fused")
        val repeat = offsetFix(4, 17, anchor, 130.7, 100f, "fused")
        val returned = sample(5, 19)
        val walking = listOf(
            offsetFix(6, 21, anchor, 85.0, 8f, "gps"),
            offsetFix(7, 22, anchor, 160.0, 8f, "gps"),
        )
        val stayId = "stay-anchor-1"
        val events = listOf(
            TrackingEvent(id = 1L, type = TrackingEventType.STAY_CONFIRMED_AUTOMATIC,
                utcMillis = inside.utcMillis, sampleId = anchor.id, stayId = stayId),
            TrackingEvent(id = 2L, type = TrackingEventType.STAY_COMPLETED,
                utcMillis = repeat.utcMillis + 1, sampleId = inside.id, stayId = stayId, reason = "outside_pair"),
        )
        fun replay(fixes: List<LocationSample>, protectedStays: Set<String> = emptySet(), protectedRanges: List<LongRange> = emptyList()) =
            DefaultJourneyDerivationEngine().derive(JourneyReplaySnapshot(
                rangeStartUtcMillis = anchor.utcMillis,
                rangeEndUtcMillis = clock(24).utcMillis(),
                locationHighWaterId = fixes.maxOf(LocationSample::id),
                activityHighWaterId = 0,
                locations = fixes,
                activities = emptyList(),
                events = events,
                protectedStayIds = protectedStays,
                protectedTimeRanges = protectedRanges,
            ), ZoneId.of("UTC")).episodes.single { it.id == stayId }

        val incomplete = listOf(anchor, inside, first, repeat, returned)
        val complete = incomplete + walking
        assertEquals(returned.utcMillis, replay(complete).endUtcMillis)
        assertFalse(replay(complete).isOngoing)
        assertEquals(2L, replay(complete).reviewedEndEventId)
        assertEquals(inside.utcMillis, replay(incomplete).endUtcMillis)
        assertEquals(inside.utcMillis, replay(complete - returned).endUtcMillis)
        assertEquals(inside.utcMillis, replay(complete, protectedStays = setOf(stayId)).endUtcMillis)
        assertEquals(inside.utcMillis, replay(complete,
            protectedRanges = listOf(first.utcMillis..repeat.utcMillis)).endUtcMillis)
    }

    private fun offsetFix(
        id: Long, minutes: Long, anchor: LocationSample, distance: Double, accuracy: Float, provider: String,
    ): LocationSample = sample(id, minutes, lat = anchor.latitude + distance / 111_195.0, accuracy = accuracy).copy(
        provider = provider, source = LocationSampleSource.PASSIVE, speedMetersPerSecond = 0f,
    )

    @Test fun nearDuplicateNetworkFixesCannotEndConfirmedStay() {
        // Relative distances and timing from the PLZ110 traces, using synthetic coordinates.
        val cases = listOf(
            Triple(117.1, 30f, 15_959_739L),
            Triple(93.7, 40f, 16_357_395L),
        )
        for ((distance, accuracy, elapsedDelta) in cases) {
            val anchor = sample(1, 0).copy(
                horizontalAccuracyMeters = if (accuracy == 30f) 100f else 8f,
            )
            val inside = sample(2, 6).copy(horizontalAccuracyMeters = anchor.horizontalAccuracyMeters)
            val first = sample(3, 7, lat = anchor.latitude + distance / 111_195.0, accuracy = accuracy).copy(
                provider = "network", source = LocationSampleSource.PASSIVE, speedMetersPerSecond = 0f,
            )
            val nearDuplicate = first.copy(
                id = 4,
                utcMillis = first.utcMillis + if (accuracy == 30f) 16 else 17,
                elapsedRealtimeNanos = first.elapsedRealtimeNanos + elapsedDelta,
            )
            val confirmed = DefaultStayDetector().evaluate(
                StayDetectionSnapshot(candidate(anchor), listOf(anchor, inside)), clock(6),
            ).upserts.single()
            val observations = listOf(anchor, inside, first, nearDuplicate)

            assertNull("Correlated network fixes at $distance m", findStayDeparture(anchor, observations))
            assertFalse(DefaultStayDetector().evaluate(
                StayDetectionSnapshot(confirmed, observations), clock(8),
            ).transitions.any { it.type == TrackingEventType.STAY_COMPLETED })
            val replay = DefaultJourneyDerivationEngine().derive(JourneyReplaySnapshot(
                rangeStartUtcMillis = anchor.utcMillis,
                rangeEndUtcMillis = clock(8).utcMillis(),
                locationHighWaterId = nearDuplicate.id,
                activityHighWaterId = 0,
                locations = observations,
                activities = emptyList(),
                events = listOf(TrackingEvent(
                    type = TrackingEventType.STAY_CONFIRMED_AUTOMATIC,
                    utcMillis = inside.utcMillis,
                    sampleId = anchor.id,
                    stayId = confirmed.id,
                )),
            ), ZoneId.of("UTC"))
            assertTrue(replay.episodes.single { it.id == confirmed.id }.isOngoing)

            val later = first.copy(
                id = 5,
                utcMillis = first.utcMillis + 10_000L,
                elapsedRealtimeNanos = first.elapsedRealtimeNanos + 10_000_000_000L,
                latitude = first.latitude + 8.0 / 111_195.0,
                provider = "gps",
                horizontalAccuracyMeters = 8f,
            )
            val departure = requireNotNull(findStayDeparture(anchor, observations + later))
            assertEquals(inside.id, departure.lastInside.id)
            assertEquals(first.id, departure.firstOutside.id)
        }
    }

    @Test fun firstFreshLocationImmediatelyCreatesCandidate() {
        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(null, listOf(sample(1, 0))),
            clock(0),
        )

        assertEquals(StayDetectionState.CANDIDATE_STAY, result.upserts.single().state)
        assertEquals("stay-anchor-1", result.upserts.single().id)
        assertTrue(result.needsLocationEvidence)
    }

    @Test fun coLocatedFreshLocationsFiveMinutesApartConfirmSameStay() {
        val anchor = sample(1, 0)
        val current = candidate(anchor)
        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(current, listOf(anchor, sample(2, 5, lat = 31.23042))),
            clock(8),
        )

        assertEquals(StayDetectionState.CONFIRMED_STAY, result.upserts.single().state)
        assertEquals(current.id, result.upserts.single().id)
        assertEquals(StayConfirmationSource.ALGORITHM, result.upserts.single().confirmationSource)
    }

    @Test fun oneLocationTenMinutesLaterRemainsCandidate() {
        val anchor = sample(1, 0)
        val current = candidate(anchor)
        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(current, listOf(anchor)),
            clock(10),
        )

        assertTrue(result.upserts.isEmpty())
        assertTrue(result.needsLocationEvidence)
    }

    @Test fun distantSecondLocationDoesNotConfirmSameStay() {
        val anchor = sample(1, 0)
        val current = candidate(anchor)
        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(current, listOf(anchor, sample(2, 5, lat = 31.2404))),
            clock(5),
        )

        assertTrue(result.upserts.isEmpty())
        assertFalse(result.deleteIds.contains(current.id))
    }

    @Test fun stillWithoutSpatialEvidenceCannotConfirmPlace() {
        val still = ActivityObservation(
            utcMillis = baseUtc,
            elapsedRealtimeNanos = baseElapsed,
            type = MotionType.STILL,
            confidence = 100,
            source = ActivityObservationSource.GMS_TRANSITION,
        )
        val noAnchor = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(null, emptyList(), listOf(still)),
            clock(10),
        )
        assertTrue(noAnchor.upserts.isEmpty())

        val anchor = sample(1, 0)
        val withAnchor = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(candidate(anchor), listOf(anchor), listOf(still)),
            clock(10),
        )
        assertTrue(withAnchor.upserts.isEmpty())
    }

    @Test fun restoredCandidateContinuesWithPersistedIdentity() {
        val anchor = sample(1, 0)
        val persisted = candidate(anchor)
        val restoredResult = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(persisted.copy(), listOf(anchor, sample(2, 6))),
            clock(20),
        )

        assertEquals(persisted.id, restoredResult.upserts.single().id)
        assertEquals(StayDetectionState.CONFIRMED_STAY, restoredResult.upserts.single().state)
    }

    @Test fun delayedWorkerCannotChangeResultWithoutNewEvidence() {
        val anchor = sample(1, 0)
        val persisted = candidate(anchor)

        val afterHour = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(persisted, listOf(anchor)),
            clock(60),
        )

        assertTrue(afterHour.upserts.isEmpty())
        assertTrue(afterHour.needsLocationEvidence)
    }

    @Test fun rebootedCoLocatedSampleReanchorsCandidateWithoutFalseConfirmation() {
        val anchor = sample(1, 0)
        val persisted = candidate(anchor)
        val outOfOrder = sample(2, -1)
        val rebooted = sample(3, 10, elapsedOffsetMinutes = -1)
        val drift = sample(4, 6, lat = 31.3304)

        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(persisted, listOf(drift, rebooted, anchor, outOfOrder)),
            clock(10),
        )

        val replacement = result.upserts.single()
        assertEquals(StayDetectionState.CANDIDATE_STAY, replacement.state)
        assertEquals(rebooted.id, replacement.anchorSampleId)
        assertNull(replacement.confirmedAtUtcMillis)
        assertTrue(persisted.id in result.deleteIds)
    }

    @Test fun twoCorroboratingOutsideLocationsWithdrawCandidateAndStartNext() {
        val anchor = sample(1, 0)
        val persisted = candidate(anchor)
        val outside1 = sample(2, 5, lat = 31.2404)
        val outside2 = sample(3, 6, lat = 31.24042)

        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(persisted, listOf(anchor, outside1, outside2)),
            clock(6),
        )

        assertTrue(persisted.id in result.deleteIds)
        assertEquals("stay-anchor-2", result.upserts.single().id)
        assertEquals(StayDetectionState.CANDIDATE_STAY, result.upserts.single().state)
    }

    @Test fun userConfirmationKeepsStableIdentityWithoutCompletingStay() {
        val anchor = sample(1, 0)
        val persisted = candidate(anchor)

        val result = DefaultStayDetector().confirmByUser(persisted, clock(2))

        val confirmed = result.upserts.single()
        assertEquals(persisted.id, confirmed.id)
        assertEquals(StayDetectionState.CONFIRMED_STAY, confirmed.state)
        assertEquals(StayConfirmationSource.USER, confirmed.confirmationSource)
        assertNull(confirmed.completedAtUtcMillis)
    }

    @Test fun confirmedStayCompletesAtLastInsideEvidenceAfterCorroboratedDeparture() {
        val anchor = sample(1, 0)
        val confirmed = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(candidate(anchor), listOf(anchor, sample(2, 5))),
            clock(5),
        ).upserts.single()
        val outside1 = sample(3, 6, lat = 31.2404)
        val outside2 = sample(4, 7, lat = 31.24042)

        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(confirmed, listOf(anchor, sample(2, 5), outside1, outside2)),
            clock(7),
        )

        val completed = result.upserts.first { it.id == confirmed.id }
        assertEquals(StayDetectionState.COMPLETED_STAY, completed.state)
        assertEquals(baseUtc + 5 * 60_000L, completed.completedAtUtcMillis)
        assertTrue(result.upserts.any { it.id == "stay-anchor-3" })
    }

    @Test fun confirmedStayCanEndFromCorroboratedEvidenceAfterPhoneReboot() {
        val anchor = sample(1, 0)
        val inside = sample(2, 5)
        val confirmed = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(candidate(anchor), listOf(anchor, inside)),
            clock(5),
        ).upserts.single()
        val outsideAfterBoot = sample(3, 10, lat = 31.2404, elapsedOffsetMinutes = 1)
        val corroboratingAfterBoot = sample(4, 11, lat = 31.24042, elapsedOffsetMinutes = 2)

        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(
                confirmed,
                listOf(anchor, inside, outsideAfterBoot, corroboratingAfterBoot),
            ),
            clock(11),
        )

        val completed = result.upserts.first { it.id == confirmed.id }
        assertEquals(StayDetectionState.COMPLETED_STAY, completed.state)
        assertEquals(inside.utcMillis, completed.completedAtUtcMillis)
        assertTrue(result.upserts.any { it.anchorSampleId == outsideAfterBoot.id })
    }

    @Test fun movingActivityAndOneOutsideSampleCannotEndConfirmedStay() {
        val anchor = sample(1, 0)
        val inside = sample(2, 5)
        val confirmed = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(candidate(anchor), listOf(anchor, inside)),
            clock(5),
        ).upserts.single()
        val outside = sample(3, 10, lat = 31.2404, elapsedOffsetMinutes = 1)
        val walking = ActivityObservation(
            utcMillis = outside.utcMillis,
            elapsedRealtimeNanos = outside.elapsedRealtimeNanos,
            type = MotionType.WALKING,
            confidence = 100,
            source = ActivityObservationSource.GMS_TRANSITION,
        )

        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(confirmed, listOf(anchor, inside, outside), listOf(walking)),
            clock(10),
        )

        assertTrue(result.upserts.isEmpty())
        assertTrue(result.needsLocationEvidence)
    }

    @Test fun sustainedOutwardProgressCompletesStayWithoutCoLocatedOutsideFixes() {
        val anchor = sample(1, 0)
        val inside = sample(2, 5)
        val detector = DefaultStayDetector()
        val confirmed = detector.evaluate(
            StayDetectionSnapshot(candidate(anchor), listOf(anchor, inside)),
            clock(5),
        ).upserts.single()
        val outside = listOf(
            sample(3, 6, lat = 31.2324),
            sample(4, 7, lat = 31.2344),
            sample(5, 8, lat = 31.2364),
        )
        val result = detector.evaluate(
            StayDetectionSnapshot(confirmed, listOf(anchor, inside) + outside),
            clock(8),
        )

        val completed = result.upserts.first { it.id == confirmed.id }
        assertEquals(StayDetectionState.COMPLETED_STAY, completed.state)
        assertEquals(inside.utcMillis, completed.completedAtUtcMillis)
        assertEquals("outward_progress", result.transitions.first().reason)
    }

    @Test fun indoorStepsAndOneDriftingFixDoNotSplitConfirmedStay() {
        val anchor = sample(1, 0, accuracy = 15f)
        val inside = sample(2, 5, accuracy = 15f)
        val confirmed = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(candidate(anchor), listOf(anchor, inside)),
            clock(5),
        ).upserts.single()
        val drift = sample(3, 8, lat = 31.2325, lon = 121.4760, accuracy = 80f)
        val steps = ActivityObservation(
            utcMillis = drift.utcMillis,
            elapsedRealtimeNanos = drift.elapsedRealtimeNanos,
            type = MotionType.WALKING,
            confidence = 70,
            source = ActivityObservationSource.SYSTEM_STEP,
        )

        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(confirmed, listOf(anchor, inside, drift), listOf(steps)),
            clock(8),
        )

        assertTrue(result.upserts.isEmpty())
        assertTrue(result.needsLocationEvidence)
    }

    @Test fun geofenceExitAloneRequestsEvidenceButDoesNotEndCandidate() {
        val anchor = sample(1, 0)
        val current = candidate(anchor)
        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(
                active = current,
                freshSamples = listOf(anchor),
                geofenceEvents = listOf(TrackingEvent(
                    type = TrackingEventType.GEOFENCE_EXIT,
                    utcMillis = baseUtc + 60_000L,
                )),
            ),
            clock(2),
        )

        assertTrue(result.upserts.isEmpty())
        assertTrue(result.needsLocationEvidence)
    }

    @Test fun trackingPolicyOnlyRequestsMissingEvidenceWhenCandidateIsDue() {
        val anchor = sample(1, 0)
        val current = candidate(anchor)

        assertFalse(StayTrackingPolicy.shouldCollect(current, listOf(anchor), clock(4).utcMillis()))
        assertTrue(StayTrackingPolicy.shouldCollect(current, listOf(anchor), clock(5).utcMillis()))
        assertTrue(
            StayTrackingPolicy.shouldCollect(
                current,
                listOf(anchor, sample(2, 2)),
                clock(8).utcMillis(),
            ),
        )
        assertFalse(
            StayTrackingPolicy.shouldCollect(
                current,
                listOf(anchor, sample(2, 5)),
                clock(8).utcMillis(),
            ),
        )
    }

    @Test fun recoveredLocationAnchorsPreviouslyUnlocatedSustainedStillness() {
        val recovered = sample(10, 70, lat = 31.2315, lon = 121.4748)
        val observations = listOf(
            ActivityObservation(
                utcMillis = baseUtc,
                elapsedRealtimeNanos = baseElapsed,
                type = MotionType.WALKING,
                confidence = 80,
                source = ActivityObservationSource.SYSTEM_STEP,
            ),
            ActivityObservation(
                utcMillis = baseUtc + 10 * 60_000L,
                elapsedRealtimeNanos = baseElapsed + 10 * 60_000_000_000L,
                type = MotionType.STILL,
                confidence = 90,
                source = ActivityObservationSource.GMS_TRANSITION,
            ),
            ActivityObservation(
                utcMillis = baseUtc + 15 * 60_000L,
                elapsedRealtimeNanos = baseElapsed + 15 * 60_000_000_000L,
                type = MotionType.STILL,
                confidence = 85,
                source = ActivityObservationSource.GMS_SAMPLE,
            ),
        )

        val result = DefaultStayDetector().evaluate(
            StayDetectionSnapshot(null, listOf(recovered), observations),
            clock(70),
        )

        val candidate = result.upserts.single()
        assertEquals(baseUtc + 10 * 60_000L, candidate.startedAtUtcMillis)
        assertEquals(recovered.id, candidate.anchorSampleId)
        assertEquals(StayDetectionState.CANDIDATE_STAY, candidate.state)
    }

    @Test fun delayedDepartureFollowUpConfirmsNewStayAndAdvancesLastInside() {
        // Stay A is anchored ~126m away (acc=81.4m), followed by >70m of stationary coarse fixes
        // (acc=100m), then a single ~267m outlier triggers outward_progress on Stay A.
        // The newly created Stay B must be confirmed immediately in the same evaluation
        // so it is never left as a stale CANDIDATE_STAY and handed off/dropped 1s later.
        val detector = DefaultOnlineStayDetector()
        val a0 = sample(10, 0, lat = 31.23040, lon = 121.47370, accuracy = 81.4f).copy(provider = "fused")
        val aInside = sample(11, 8, lat = 31.23129, lon = 121.47370, accuracy = 15f).copy(provider = "network")
        val confirmedA = detector.evaluate(
            StayDetectionSnapshot(candidate(a0), listOf(a0, aInside)),
            null,
            clock(8),
        ).upserts.single()
        assertEquals(StayDetectionState.CONFIRMED_STAY, confirmedA.state)

        val cluster1 = sample(12, 22, lat = 31.23153, lon = 121.47358, accuracy = 100f).copy(provider = "fused")
        val cluster2 = sample(13, 40, lat = 31.23153, lon = 121.47358, accuracy = 100f).copy(provider = "fused")
        val cluster3 = sample(14, 78, lat = 31.23153, lon = 121.47358, accuracy = 100f).copy(provider = "fused")
        val cluster4 = sample(15, 94, lat = 31.23137, lon = 121.47376, accuracy = 40f).copy(provider = "network")
        val outlier = sample(16, 99, lat = 31.23393, lon = 121.47358, accuracy = 26.4f).copy(provider = "fused")

        val evaluation = evaluateOnlineStayWithFollowUp(
            detector = detector,
            snapshot = StayDetectionSnapshot(
                active = confirmedA,
                freshSamples = listOf(a0, aInside, cluster1, cluster2, cluster3, cluster4, outlier),
            ),
            checkpoint = null,
            clock = clock(100),
        )

        val completedA = evaluation.upserts.first { it.id == confirmedA.id }
        val confirmedB = evaluation.upserts.first { it.id == "stay-anchor-12" }
        assertEquals(StayDetectionState.COMPLETED_STAY, completedA.state)
        assertEquals(aInside.utcMillis, completedA.completedAtUtcMillis)
        assertEquals(StayDetectionState.CONFIRMED_STAY, confirmedB.state)
        assertEquals(cluster1.utcMillis, confirmedB.startedAtUtcMillis)
        assertEquals(cluster4.id, confirmedB.lastInsideSampleId)
        assertEquals(cluster4.utcMillis, confirmedB.lastInsideUtcMillis)
        assertTrue(evaluation.transitions.any { it.type == TrackingEventType.STAY_COMPLETED && it.stayId == confirmedA.id })
        assertTrue(evaluation.transitions.any { it.type == TrackingEventType.CANDIDATE_CREATED && it.stayId == confirmedB.id })
        assertTrue(evaluation.transitions.any { it.type == TrackingEventType.STAY_CONFIRMED_AUTOMATIC && it.stayId == confirmedB.id })
    }

    @Test fun withdrawnCandidateFollowUpConfirmsReplacementWhilePreservingDeletion() {
        val detector = DefaultOnlineStayDetector()
        val oldAnchor = sample(1, 0, lat = 31.2304, lon = 121.4737)
        val oldCandidate = candidate(oldAnchor)
        val newAnchor = sample(2, 5, lat = 31.2404, lon = 121.4737)
        val newConfirm = sample(3, 12, lat = 31.24042, lon = 121.4737)

        val evaluation = evaluateOnlineStayWithFollowUp(
            detector = detector,
            snapshot = StayDetectionSnapshot(oldCandidate, listOf(oldAnchor, newAnchor, newConfirm)),
            checkpoint = null,
            clock = clock(12),
        )

        assertTrue(oldCandidate.id in evaluation.deleteIds)
        val replacement = evaluation.upserts.single()
        assertEquals("stay-anchor-2", replacement.id)
        assertEquals(StayDetectionState.CONFIRMED_STAY, replacement.state)
        assertTrue(evaluation.transitions.any { it.type == TrackingEventType.CANDIDATE_WITHDRAWN && it.stayId == oldCandidate.id })
        assertTrue(evaluation.transitions.any { it.type == TrackingEventType.STAY_CONFIRMED_AUTOMATIC && it.stayId == replacement.id })
    }

    @Test fun staleCandidateWithConfirmingFixesAndNoDepartureStaysOnlineInsteadOfHandingOff() {
        val anchor = sample(1, 0, lat = 31.2304, lon = 121.4737, accuracy = 40f)
        val confirm = sample(2, 15, lat = 31.23045, lon = 121.4737, accuracy = 40f)
        val latest = sample(3, 55, lat = 31.23042, lon = 121.4737, accuracy = 40f)
        val now = baseUtc + 60 * 60_000L
        assertFalse(
            shouldHandOffStaleCandidate(
                active = candidate(anchor),
                anchor = anchor,
                liveStartUtcMillis = now - 30 * 60_000L,
                oldestRetainedContextUtcMillis = now - 2 * 24 * 60 * 60_000L,
                newBootBoundaryUtcMillis = null,
                samplesSinceAnchor = listOf(anchor, confirm, latest),
            ),
        )
    }

    @Test fun staleCandidateWithDepartureHandsOffToHistoricalDerivation() {
        val anchor = sample(1, 0, lat = 31.2304, lon = 121.4737)
        val inside = sample(2, 6, lat = 31.2304, lon = 121.4737)
        val away1 = sample(3, 9, lat = 31.2404, lon = 121.4737)
        val away2 = sample(4, 11, lat = 31.2404, lon = 121.4737)
        val current = sample(5, 70, lat = 31.2604, lon = 121.4737)
        val now = baseUtc + 70 * 60_000L
        assertTrue(
            shouldHandOffStaleCandidate(
                active = candidate(anchor),
                anchor = anchor,
                liveStartUtcMillis = now - 30 * 60_000L,
                oldestRetainedContextUtcMillis = now - 2 * 24 * 60 * 60_000L,
                newBootBoundaryUtcMillis = null,
                samplesSinceAnchor = listOf(anchor, inside, away1, away2, current),
            ),
        )
    }

    @Test fun staleCandidateAcrossRebootOrWithoutConfirmingFixHandsOff() {
        val anchor = sample(1, 0, lat = 31.2304, lon = 121.4737)
        val confirm = sample(2, 10, lat = 31.2304, lon = 121.4737)
        val now = baseUtc + 60 * 60_000L
        // Reboot boundary forces handoff even when co-located.
        assertTrue(
            shouldHandOffStaleCandidate(
                active = candidate(anchor),
                anchor = anchor,
                liveStartUtcMillis = now - 30 * 60_000L,
                oldestRetainedContextUtcMillis = now - 2 * 24 * 60 * 60_000L,
                newBootBoundaryUtcMillis = baseUtc + 20 * 60_000L,
                samplesSinceAnchor = listOf(anchor, confirm),
            ),
        )
        // Unconfirmed single fix older than 30m hands off.
        assertTrue(
            shouldHandOffStaleCandidate(
                active = candidate(anchor),
                anchor = anchor,
                liveStartUtcMillis = now - 30 * 60_000L,
                oldestRetainedContextUtcMillis = now - 2 * 24 * 60 * 60_000L,
                newBootBoundaryUtcMillis = null,
                samplesSinceAnchor = listOf(anchor),
            ),
        )
        // Missing anchor or anchor older than retained context hands off.
        assertTrue(
            shouldHandOffStaleCandidate(
                active = candidate(anchor),
                anchor = null,
                liveStartUtcMillis = now - 30 * 60_000L,
                oldestRetainedContextUtcMillis = now - 2 * 24 * 60 * 60_000L,
                newBootBoundaryUtcMillis = null,
                samplesSinceAnchor = emptyList(),
            ),
        )
        assertTrue(
            shouldHandOffStaleCandidate(
                active = candidate(anchor),
                anchor = anchor,
                liveStartUtcMillis = now - 30 * 60_000L,
                oldestRetainedContextUtcMillis = anchor.utcMillis + 1L,
                newBootBoundaryUtcMillis = null,
                samplesSinceAnchor = listOf(anchor, confirm),
            ),
        )
        // Fresh candidate or already-confirmed stay never hands off.
        assertFalse(
            shouldHandOffStaleCandidate(
                active = candidate(anchor),
                anchor = anchor,
                liveStartUtcMillis = anchor.utcMillis,
                oldestRetainedContextUtcMillis = anchor.utcMillis - 60_000L,
                newBootBoundaryUtcMillis = null,
                samplesSinceAnchor = listOf(anchor),
            ),
        )
        assertFalse(
            shouldHandOffStaleCandidate(
                active = candidate(anchor).copy(state = StayDetectionState.CONFIRMED_STAY),
                anchor = anchor,
                liveStartUtcMillis = now - 30 * 60_000L,
                oldestRetainedContextUtcMillis = now - 2 * 24 * 60 * 60_000L,
                newBootBoundaryUtcMillis = null,
                samplesSinceAnchor = listOf(anchor),
            ),
        )
    }
}
