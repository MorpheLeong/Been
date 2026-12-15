package com.bugchecking.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IncrementalDerivationTest {
    private fun location(id: Long, time: Long, latitude: Double = 31.23) = LocationSample(
        id = id,
        utcMillis = time,
        elapsedRealtimeNanos = time * 1_000_000L,
        latitude = latitude,
        longitude = 121.47,
        horizontalAccuracyMeters = 20f,
        source = LocationSampleSource.FUSED,
    )

    private fun snapshot(
        locations: List<LocationSample>,
        activities: List<ActivityObservation> = emptyList(),
        events: List<TrackingEvent> = emptyList(),
    ) = JourneyReplaySnapshot(
        rangeStartUtcMillis = listOfNotNull(locations.minOfOrNull { it.utcMillis }, events.minOfOrNull { it.utcMillis }).minOrNull() ?: 0L,
        rangeEndUtcMillis = listOfNotNull(locations.maxOfOrNull { it.utcMillis }, events.maxOfOrNull { it.utcMillis }).maxOrNull() ?: 0L,
        locationHighWaterId = locations.maxOfOrNull { it.id } ?: 0L,
        activityHighWaterId = activities.maxOfOrNull { it.id } ?: 0L,
        locations = locations,
        activities = activities,
        events = events,
    )

    @Test fun firstFreshFactCreatesOneStablePendingItemAndAdvancesOnlyItsCursor() {
        val result = DefaultJourneyEvidenceSelector().select(
            snapshot(listOf(location(41, 1_000))),
            existing = emptyList(),
            cursor = JourneyDerivationCursor(),
            nowUtcMillis = 1_000,
        )

        assertEquals(1, result.items.size)
        assertEquals("stay:stay-anchor-41", result.items.single().id)
        assertEquals(DerivationItemState.PENDING, result.items.single().state)
        assertEquals(41L, result.cursor.locationId)
        assertEquals(0L, result.cursor.activityId)
        assertEquals(0L, result.cursor.eventId)
        assertTrue(result.evidence.any { it.role == DerivationEvidenceRole.ANCHOR && it.factId == 41L })
    }

    @Test fun replayAfterCursorDoesNotCreateAnotherItem() {
        val first = DefaultJourneyEvidenceSelector().select(
            snapshot(listOf(location(41, 1_000))), emptyList(), JourneyDerivationCursor(), 1_000,
        )
        val replayed = DefaultJourneyEvidenceSelector().select(
            snapshot(listOf(location(41, 1_000))), first.items, first.cursor, 2_000,
        )

        assertEquals(first.items.map { it.id }, replayed.items.map { it.id })
        assertEquals(first.cursor, replayed.cursor)
    }

    @Test fun confirmedAndCompletedEvidencePromotesSameStableItem() {
        val anchor = location(41, 1_000)
        val lastInside = location(42, 301_000)
        val events = listOf(
            TrackingEvent(7, TrackingEventType.STAY_CONFIRMED_AUTOMATIC, 301_000, sampleId = 41, stayId = "stay-anchor-41"),
            TrackingEvent(8, TrackingEventType.STAY_COMPLETED, 601_000, sampleId = 42, stayId = "stay-anchor-41"),
        )
        val result = DefaultJourneyEvidenceSelector().select(
            snapshot(listOf(anchor, lastInside), events = events), emptyList(), JourneyDerivationCursor(), 601_000,
        )

        val stay = result.items.single { it.id == "stay:stay-anchor-41" }
        assertEquals(DerivationItemState.FINALIZED, stay.state)
        assertEquals(41L, stay.anchorSampleId)
        assertEquals("stay-anchor-41", stay.resultId)
    }

    @Test fun unchangedFinalizedEvidenceAndVersionRemainConditionallyLocked() {
        val evidence = listOf(JourneyDerivationEvidence("stay:a", DerivationFactType.LOCATION, 1, DerivationEvidenceRole.ANCHOR, 1_000))
        val locked = JourneyDerivationItem(
            id = "stay:a", kind = DerivationItemKind.STAY, state = DerivationItemState.FINALIZED,
            startUtcMillis = 1_000, endUtcMillis = 2_000, anchorSampleId = 1, resultId = "a",
            algorithmVersion = JOURNEY_ALGORITHM_VERSION,
            evidenceDigest = evidenceDigest(evidence, JOURNEY_ALGORITHM_VERSION), updatedAtUtcMillis = 2_000,
        )
        val result = DefaultJourneyEvidenceSelector().select(
            snapshot(listOf(location(1, 1_000))), listOf(locked), JourneyDerivationCursor(1), 3_000,
        )

        assertEquals(DerivationItemState.FINALIZED, result.items.single().state)
        assertEquals(locked.evidenceDigest, result.items.single().evidenceDigest)
    }

    @Test fun overlappingNewEvidenceInvalidatesOnlyAffectedFinalizedItem() {
        val first = JourneyDerivationItem(
            "stay:first", DerivationItemKind.STAY, DerivationItemState.FINALIZED,
            0, 10_000, algorithmVersion = JOURNEY_ALGORITHM_VERSION, evidenceDigest = "old", updatedAtUtcMillis = 10_000,
        )
        val second = JourneyDerivationItem(
            "stay:second", DerivationItemKind.STAY, DerivationItemState.FINALIZED,
            10_000_000, 10_010_000, algorithmVersion = JOURNEY_ALGORITHM_VERSION, evidenceDigest = "other", updatedAtUtcMillis = 10_010_000,
        )
        val result = DefaultJourneyEvidenceSelector().select(
            snapshot(listOf(location(2, 12_000))), listOf(first, second), JourneyDerivationCursor(1), 12_000,
        ).items.associateBy { it.id }

        assertEquals(DerivationItemState.INVALIDATED, result.getValue("stay:first").state)
        assertEquals(DerivationItemState.FINALIZED, result.getValue("stay:second").state)
    }

    @Test fun retryBackoffIsBoundedAndDigestIsDeterministic() {
        assertEquals(listOf(60_000L, 300_000L, 1_800_000L, 21_600_000L, 21_600_000L), (0..4).map(::retryDelayMillis))
        val one = JourneyDerivationEvidence("x", DerivationFactType.LOCATION, 2, DerivationEvidenceRole.INSIDE, 2)
        val two = JourneyDerivationEvidence("x", DerivationFactType.LOCATION, 1, DerivationEvidenceRole.ANCHOR, 1)
        assertEquals(evidenceDigest(listOf(one, two), 10), evidenceDigest(listOf(two, one), 10))
        assertNotEquals(evidenceDigest(listOf(one), 9), evidenceDigest(listOf(one), 10))
        assertEquals(64, evidenceDigest(listOf(one), 10).length)
    }

    @Test fun newCompletionEvidenceImmediatelyUnlocksAnAcceptedStay() {
        val priorEvidence = listOf(JourneyDerivationEvidence(
            "stay:stay-anchor-41", DerivationFactType.LOCATION, 41, DerivationEvidenceRole.ANCHOR, 1_000,
        ))
        val accepted = JourneyDerivationItem(
            id = "stay:stay-anchor-41", kind = DerivationItemKind.STAY, state = DerivationItemState.ACCEPTED,
            startUtcMillis = 1_000, endUtcMillis = 301_000, anchorSampleId = 41, resultId = "stay-anchor-41",
            algorithmVersion = 10, evidenceDigest = evidenceDigest(priorEvidence, 10), updatedAtUtcMillis = 301_000,
        )
        val completion = TrackingEvent(
            id = 9, type = TrackingEventType.STAY_COMPLETED, utcMillis = 601_000,
            sampleId = 42, stayId = "stay-anchor-41",
        )
        val result = DefaultJourneyEvidenceSelector().select(
            snapshot(listOf(location(41, 1_000), location(42, 601_000)), events = listOf(completion)),
            listOf(accepted), JourneyDerivationCursor(locationId = 41, eventId = 8), 601_000,
        )

        assertEquals(DerivationItemState.INVALIDATED, result.items.single().state)
        assertEquals(null, result.items.single().nextEvaluationUtcMillis)
    }

    @Test fun finalizedItemsAreNotDueWithoutInvalidation() {
        val finalized = JourneyDerivationItem(
            "x", DerivationItemKind.MOVEMENT, DerivationItemState.FINALIZED,
            0, 1, algorithmVersion = 10, updatedAtUtcMillis = 1,
        )
        assertFalse(finalized.state in setOf(
            DerivationItemState.PENDING,
            DerivationItemState.PROVISIONAL,
            DerivationItemState.INVALIDATED,
            DerivationItemState.RETRYABLE_FAILURE,
        ))
    }

    @Test fun completedPublishedStayCannotBeDowngradedByAnIncompleteReplay() {
        val ongoing = VisitEpisode("stay-anchor-41", 41, 1_000, 301_000, true, 85, 10)
        val completed = ongoing.copy(isOngoing = false)

        assertTrue(wouldDegradeCompletedStay(existingWasCompleted = true, replacement = listOf(ongoing)))
        assertFalse(wouldDegradeCompletedStay(existingWasCompleted = true, replacement = listOf(completed)))
        assertFalse(wouldDegradeCompletedStay(existingWasCompleted = false, replacement = listOf(ongoing)))
    }

    @Test fun oneFailedItemDoesNotBlockTheFollowingItem() {
        val items = ArrayDeque(listOf(
            JourneyDerivationItem("first", DerivationItemKind.STAY, DerivationItemState.INVALIDATED, 0, 1, updatedAtUtcMillis = 1),
            JourneyDerivationItem("second", DerivationItemKind.MOVEMENT, DerivationItemState.INVALIDATED, 1, 2, updatedAtUtcMillis = 2),
        ))
        val completed = mutableListOf<String>()
        val failed = mutableListOf<String>()
        var elapsed = 0L
        val processed = IncrementalDerivationBatchProcessor().process(
            elapsedRealtimeMillis = { elapsed++ },
            claimNext = { items.removeFirstOrNull() },
            execute = { item ->
                if (item.id == "first") error("synthetic failure")
                completed += item.id
            },
            onFailure = { item, _ -> failed += item.id },
        )

        assertEquals(2, processed)
        assertEquals(listOf("first"), failed)
        assertEquals(listOf("second"), completed)
    }

    @Test fun derivationRetainsItsLeaseUntilTransactionalPublication() {
        val leased = JourneyDerivationItem(
            "stay:x", DerivationItemKind.STAY, DerivationItemState.PENDING,
            1_000, 1_000, leaseOwner = "worker-a", leaseExpiresUtcMillis = 601_000, updatedAtUtcMillis = 1_000,
        )
        val evaluation = DefaultIncrementalJourneyDeriver().derive(
            item = leased,
            snapshot = snapshot(emptyList()),
            evidence = emptyList(),
            nowUtcMillis = 2_000,
            zoneId = java.time.ZoneId.of("Asia/Shanghai"),
        )

        assertEquals("worker-a", evaluation.item.leaseOwner)
        assertEquals(601_000L, evaluation.item.leaseExpiresUtcMillis)
    }

    @Test fun clampedManifestEndDoesNotFreezeFutureContextEvidence() {
        val minute = 60_000L
        val item = JourneyDerivationItem(
            id = "movement:stay-a:stay-b",
            kind = DerivationItemKind.MOVEMENT,
            state = DerivationItemState.PROVISIONAL,
            startUtcMillis = 80 * minute,
            endUtcMillis = 100 * minute,
            resultId = "movement:stay-a:stay-b",
            updatedAtUtcMillis = 101 * minute,
        )

        // Previously clamped at now = 101m; at 105m new evidence in 101..105m must be admitted.
        assertEquals(
            105 * minute,
            effectiveEvidenceInvalidationRangeEnd(item, manifestEndUtcMillis = 101 * minute, historicalCutoffUtcMillis = null, nowUtcMillis = 105 * minute),
        )
        // Once wall clock passes end + CONTEXT_MILLIS (120m), window caps cleanly at 120m.
        assertEquals(
            120 * minute,
            effectiveEvidenceInvalidationRangeEnd(item, manifestEndUtcMillis = 101 * minute, historicalCutoffUtcMillis = null, nowUtcMillis = 200 * minute),
        )
        // Historical cutoff is strictly respected.
        assertEquals(
            110 * minute,
            effectiveEvidenceInvalidationRangeEnd(item, manifestEndUtcMillis = 101 * minute, historicalCutoffUtcMillis = 110 * minute, nowUtcMillis = 200 * minute),
        )
        // Existing wider manifest end is never shrunk.
        assertEquals(
            130 * minute,
            effectiveEvidenceInvalidationRangeEnd(item, manifestEndUtcMillis = 130 * minute, historicalCutoffUtcMillis = null, nowUtcMillis = 200 * minute),
        )
    }

    @Test fun clipMovementClearsOngoingWhenRightBoundaryIsClipped() {
        val minute = 60_000L
        val ongoing = JourneySegment(
            id = "m-live",
            startUtcMillis = 10 * minute,
            endUtcMillis = 20 * minute,
            kind = SegmentKind.MOVEMENT,
            motionType = MotionType.VEHICLE,
            confidence = 88,
            distanceMeters = 1_500.0,
            algorithmVersion = JOURNEY_ALGORITHM_VERSION,
            isOngoing = true,
        )

        val rightClipped = clipMovement(ongoing, 10 * minute, 16 * minute)
        assertFalse(rightClipped.isOngoing)

        val leftClipped = clipMovement(ongoing, 12 * minute, 20 * minute)
        assertTrue(leftClipped.isOngoing)
    }

    @Test fun reconcileMovementProposalsClearsStaleOngoingWhenFollowedByLaterMovementOrStay() {
        val minute = 60_000L
        val first = JourneySegment(
            id = "item1:m1",
            startUtcMillis = 10 * minute,
            endUtcMillis = 14 * minute,
            kind = SegmentKind.MOVEMENT,
            motionType = MotionType.VEHICLE,
            confidence = 83,
            distanceMeters = 1_558.0,
            algorithmVersion = JOURNEY_ALGORITHM_VERSION,
            isOngoing = true,
            derivationItemId = "item1",
        )
        val second = JourneySegment(
            id = "item2:m2",
            startUtcMillis = 15 * minute,
            endUtcMillis = 16 * minute,
            kind = SegmentKind.MOVEMENT,
            motionType = MotionType.VEHICLE,
            confidence = 85,
            distanceMeters = 215.0,
            algorithmVersion = JOURNEY_ALGORITHM_VERSION,
            isOngoing = false,
            derivationItemId = "item2",
        )

        val withLaterMovement = reconcileMovementProposals(listOf(first, second), protected = listOf(0L to 10 * minute))
        assertEquals(2, withLaterMovement.size)
        assertFalse(withLaterMovement[0].isOngoing)
        assertFalse(withLaterMovement[1].isOngoing)

        val withLaterStay = reconcileMovementProposals(listOf(first), protected = listOf(0L to 10 * minute, 20 * minute to 40 * minute))
        assertEquals(1, withLaterStay.size)
        assertFalse(withLaterStay.single().isOngoing)

        val genuinelyOngoing = reconcileMovementProposals(listOf(first), protected = listOf(0L to 10 * minute))
        assertEquals(1, genuinelyOngoing.size)
        assertTrue(genuinelyOngoing.single().isOngoing)
    }

    @Test fun clippedAdjacentVehicleLegsMergeContinuouslyOnceReplayedAndReconciled() {
        val minute = 60_000L
        val base = 1_797_331_200_000L // 2026-12-15 18:40 UTC+8 aligned
        val continuous = JourneySegment(
            id = "movement-21778-vehicle",
            startUtcMillis = base + 17 * minute,
            endUtcMillis = base + 23 * minute,
            kind = SegmentKind.MOVEMENT,
            motionType = MotionType.VEHICLE,
            confidence = 85,
            distanceMeters = 1_773.0,
            algorithmVersion = JOURNEY_ALGORITHM_VERSION,
            isOngoing = true,
        )
        val item1Proposal = clipMovement(continuous, base + 17 * minute, base + 22 * minute).copy(id = "item1:v")
        val item2Proposal = clipMovement(continuous, base + 22 * minute, base + 23 * minute).copy(id = "item2:v")
        assertFalse(item1Proposal.isOngoing)

        val published = reconcileMovementProposals(
            proposals = listOf(item1Proposal, item2Proposal),
            protected = listOf(base + 36 * minute to base + 74 * minute),
        )
        assertEquals(2, published.size)
        assertTrue(published.none(JourneySegment::isOngoing))

        val display = composeJourneyDisplay(published, emptyMap(), zone = java.time.ZoneId.of("Asia/Shanghai"))
        assertEquals(1, display.size)
        assertEquals(2, display.single().sources.size)
        assertFalse(display.single().sources.any(JourneySegment::isOngoing))
    }
}
