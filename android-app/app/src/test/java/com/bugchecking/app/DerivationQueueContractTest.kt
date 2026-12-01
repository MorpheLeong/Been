package com.bugchecking.app

import org.junit.Assert.*
import org.junit.Test

class DerivationQueueContractTest {
    private val minute = 60_000L
    private fun item() = JourneyDerivationItem("old", DerivationItemKind.STAY,
        DerivationItemState.INVALIDATED, 1_000 * minute, 1_006 * minute, updatedAtUtcMillis = 0)

    @Test fun completedScopeDoesNotFollowTheWallClock() {
        val first = DerivationWindowPolicy.resolve(item(), 9_000 * minute, 1_030 * minute)
        val later = DerivationWindowPolicy.resolve(item(), 99_000 * minute, 1_030 * minute)
        assertEquals(first, later)
        assertEquals(1_050 * minute, first.endUtcMillis)
    }

    @Test fun ongoingScopePreservesCrossDayAnchorAndHonorsHistoricalHandoff() {
        val old = item().copy(startUtcMillis = minute, endUtcMillis = minute)
        assertEquals(3_000 * minute, DerivationWindowPolicy.resolve(old, 3_000 * minute, ongoing = true).endUtcMillis)
        assertEquals(2_000 * minute, DerivationWindowPolicy.resolve(old, 3_000 * minute,
            ongoing = true, historicalCutoff = 2_000 * minute).endUtcMillis)
        assertEquals(0L, DerivationWindowPolicy.resolve(old, 3_000 * minute, ongoing = true).startUtcMillis)
    }

    @Test fun laneRotationNeverStarvesEitherSideEvenWithOneItemPerWorker() {
        assertEquals(listOf(true, true, false, true, true, false),
            (0..5).map { chooseDerivationLane(it % 3, true, true) })
        assertTrue(chooseDerivationLane(2, true, false))
        assertFalse(chooseDerivationLane(0, false, true))
    }

    @Test fun digestIncludesScopeAndProtectedValuesWithoutDependingOnGlobalWatermarks() {
        val facts = JourneyReplaySnapshot(0, minute, 0, 0, emptyList(), emptyList())
        val digest = derivationInputDigest(facts, "edit-a", JOURNEY_ALGORITHM_VERSION)
        assertEquals(digest, derivationInputDigest(facts.copy(), "edit-a", JOURNEY_ALGORITHM_VERSION))
        assertNotEquals(digest, derivationInputDigest(facts.copy(rangeEndUtcMillis = 2 * minute), "edit-a", JOURNEY_ALGORITHM_VERSION))
        assertNotEquals(digest, derivationInputDigest(facts, "edit-b", JOURNEY_ALGORITHM_VERSION))
        assertNotEquals(digest, derivationInputDigest(facts, "edit-a", JOURNEY_ALGORITHM_VERSION - 1))
    }
}
