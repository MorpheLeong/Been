package com.bugchecking.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CapturePowerPolicyTest {
    private val defaultPolicy = DefaultTrackingPolicyEngine()
    private val passiveCapability = LocationCapability(
        available = true,
        precise = true,
        background = true,
        providerName = "passive",
    )

    private fun sample(
        id: Long,
        lat: Double,
        lon: Double,
        accuracy: Float,
        utcMillis: Long = 1_700_000_000_000L + id * 60_000L,
    ): LocationSample = LocationSample(
        id = id,
        utcMillis = utcMillis,
        elapsedRealtimeNanos = id * 60_000_000_000L,
        latitude = lat,
        longitude = lon,
        horizontalAccuracyMeters = accuracy,
        source = LocationSampleSource.FUSED,
    )

    // --- Module 1: Displacement & Indoor Ping-Pong Governance ---

    @Test
    fun displacementIgnoresDuplicateOrCachedDeliveriesWithoutNewFreshSample() {
        val prev = sample(id = 1, lat = 31.2304, lon = 121.4737, accuracy = 15f)
        val curr = sample(id = 2, lat = 31.2340, lon = 121.4737, accuracy = 15f) // ~400m away
        assertFalse(
            CapturePowerPolicy.shouldSuspectLocationDisplacement(
                previous = prev,
                current = curr,
                hasNewlyStoredFreshSample = false,
                activeConfirmedStayAnchor = null,
            ),
        )
    }

    @Test
    fun displacementRejectsIndoorNetworkFusedPingPongWithUncappedAccuracyAllowance() {
        // Real PLZ110 overnight case: 126m jump between 15m (fused) and 100m (network/cell).
        // Old minOf(50.0, hypot) allowed 50m -> 126 - 50 = 76 > 50 (FALSE positive).
        // Uncapped hypot(15, 100) = 101.1m -> 126 - 101.1 = 24.9 <= 50 (suppressed).
        val prev = sample(id = 1, lat = 31.230400, lon = 121.473700, accuracy = 15f)
        val curr = sample(id = 2, lat = 31.231533, lon = 121.473700, accuracy = 100f) // ~126m north
        val dist = distanceMeters(prev, curr)
        assertTrue("Expected ~126m separation, got $dist", dist in 120.0..132.0)
        assertFalse(
            CapturePowerPolicy.shouldSuspectLocationDisplacement(
                previous = prev,
                current = curr,
                hasNewlyStoredFreshSample = true,
                activeConfirmedStayAnchor = null,
            ),
        )
    }

    @Test
    fun displacementSuppressesDriftWithinConfirmedStayAnchorRadius() {
        val anchor = sample(id = 1, lat = 31.230400, lon = 121.473700, accuracy = 15f)
        // Previous drifted 70m south, current bounced 40m north of anchor (110m between prev and curr,
        // acc=15m -> hypot=21.2m -> 110 - 21.2 = 88.8 > 50, yet current is only 40m from stay anchor).
        val prev = sample(id = 2, lat = 31.229770, lon = 121.473700, accuracy = 15f)
        val curr = sample(id = 3, lat = 31.230760, lon = 121.473700, accuracy = 15f)
        assertTrue(
            CapturePowerPolicy.shouldSuspectLocationDisplacement(
                previous = prev,
                current = curr,
                hasNewlyStoredFreshSample = true,
                activeConfirmedStayAnchor = null,
            ),
        )
        assertFalse(
            CapturePowerPolicy.shouldSuspectLocationDisplacement(
                previous = prev,
                current = curr,
                hasNewlyStoredFreshSample = true,
                activeConfirmedStayAnchor = anchor,
            ),
        )
    }

    @Test
    fun displacementTriggersOnGenuineDepartureOutsideConfirmedStayAnchor() {
        val anchor = sample(id = 1, lat = 31.230400, lon = 121.473700, accuracy = 15f)
        val prev = sample(id = 2, lat = 31.230450, lon = 121.473700, accuracy = 15f)
        val curr = sample(id = 3, lat = 31.232000, lon = 121.473700, accuracy = 20f) // ~178m from anchor
        assertTrue(
            CapturePowerPolicy.shouldSuspectLocationDisplacement(
                previous = prev,
                current = curr,
                hasNewlyStoredFreshSample = true,
                activeConfirmedStayAnchor = anchor,
            ),
        )
    }

    @Test
    fun displacementRejectsInaccurateSamplesOver100m() {
        val prev = sample(id = 1, lat = 31.2304, lon = 121.4737, accuracy = 15f)
        val curr = sample(id = 2, lat = 31.2350, lon = 121.4737, accuracy = 120f)
        assertFalse(
            CapturePowerPolicy.shouldSuspectLocationDisplacement(
                previous = prev,
                current = curr,
                hasNewlyStoredFreshSample = true,
                activeConfirmedStayAnchor = null,
            ),
        )
    }

    // --- Module 1: Motion Suspected Cooldown & Idempotent Signatures ---

    @Test
    fun motionSuspectedNeverThrottlesWakeupFromStill() {
        val now = 1_700_000_010_000L
        assertFalse(
            CapturePowerPolicy.shouldThrottleMotionSuspected(
                lastMotion = MotionType.STILL,
                lastSuspectedAtUtcMillis = now - 5_000L,
                nowUtcMillis = now,
            ),
        )
    }

    @Test
    fun motionSuspectedThrottlesRepeatedCallsWhileAlreadyAwakeWithinCooldown() {
        val last = 1_700_000_000_000L
        assertTrue(
            CapturePowerPolicy.shouldThrottleMotionSuspected(
                lastMotion = MotionType.UNKNOWN,
                lastSuspectedAtUtcMillis = last,
                nowUtcMillis = last + 59_999L,
            ),
        )
        assertFalse(
            CapturePowerPolicy.shouldThrottleMotionSuspected(
                lastMotion = MotionType.UNKNOWN,
                lastSuspectedAtUtcMillis = last,
                nowUtcMillis = last + 60_000L,
            ),
        )
        // Backward clock skew must not lock out future suspected motion.
        assertFalse(
            CapturePowerPolicy.shouldThrottleMotionSuspected(
                lastMotion = MotionType.UNKNOWN,
                lastSuspectedAtUtcMillis = last,
                nowUtcMillis = last - 1_000L,
            ),
        )
    }

    @Test
    fun primaryLocationRegistrationIsIdempotentForIdenticalSignature() {
        val base = defaultPolicy.policy(RecordingMode.PASSIVE, MotionType.UNKNOWN, passiveCapability)
        val plan = CapturePowerPolicy.primaryLocationPlan(
            baseSampling = base,
            motion = MotionType.UNKNOWN,
            profile = CapturePowerProfile.NORMAL,
            gmsFusedHealthy = true,
        )
        val sig = CapturePowerPolicy.locationSubscriptionSignature(MotionType.UNKNOWN, CapturePowerProfile.NORMAL, plan)
        assertTrue(CapturePowerPolicy.shouldReregisterPrimaryLocation(null, sig))
        assertFalse(CapturePowerPolicy.shouldReregisterPrimaryLocation(sig.encode(), sig))
        assertTrue(CapturePowerPolicy.shouldReregisterPrimaryLocation(sig.encode(), sig, force = true))
    }

    // --- Module 2: OS-Signal-Driven Low Power Profile & Capability Gates ---

    @Test
    fun entersOsLowPowerOnlyWhenOsSignalsLowPowerAndStillAndGmsTransitionHealthy() {
        assertEquals(
            CapturePowerProfile.OS_LOW_POWER,
            CapturePowerPolicy.resolveProfile(
                signals = OsPowerSignals(deviceIdle = true),
                motion = MotionType.STILL,
                gmsTransitionHealthy = true,
            ),
        )
        assertEquals(
            CapturePowerProfile.OS_LOW_POWER,
            CapturePowerPolicy.resolveProfile(
                signals = OsPowerSignals(lightDeviceIdle = true),
                motion = MotionType.STILL,
                gmsTransitionHealthy = true,
            ),
        )
        assertEquals(
            CapturePowerProfile.OS_LOW_POWER,
            CapturePowerPolicy.resolveProfile(
                signals = OsPowerSignals(powerSave = true),
                motion = MotionType.STILL,
                gmsTransitionHealthy = true,
            ),
        )
        // No OS signal -> stays NORMAL even when STILL.
        assertEquals(
            CapturePowerProfile.NORMAL,
            CapturePowerPolicy.resolveProfile(
                signals = OsPowerSignals(),
                motion = MotionType.STILL,
                gmsTransitionHealthy = true,
            ),
        )
        // Moving or UNKNOWN -> immediately exits to NORMAL even if OS is still in Doze/PowerSave.
        assertEquals(
            CapturePowerProfile.NORMAL,
            CapturePowerPolicy.resolveProfile(
                signals = OsPowerSignals(deviceIdle = true, powerSave = true),
                motion = MotionType.UNKNOWN,
                gmsTransitionHealthy = true,
            ),
        )
        assertEquals(
            CapturePowerProfile.NORMAL,
            CapturePowerPolicy.resolveProfile(
                signals = OsPowerSignals(deviceIdle = true),
                motion = MotionType.WALKING,
                gmsTransitionHealthy = true,
            ),
        )
        // GMS Transition unhealthy/failed -> capability gate keeps NORMAL.
        assertEquals(
            CapturePowerProfile.NORMAL,
            CapturePowerPolicy.resolveProfile(
                signals = OsPowerSignals(deviceIdle = true),
                motion = MotionType.STILL,
                gmsTransitionHealthy = false,
            ),
        )
    }

    @Test
    fun lowPowerLocationPlanDropsRedundantSystemProvidersOnlyWhenGmsFusedHealthy() {
        val baseStill = defaultPolicy.policy(RecordingMode.PASSIVE, MotionType.STILL, passiveCapability)
        val healthyPlan = CapturePowerPolicy.primaryLocationPlan(
            baseSampling = baseStill,
            motion = MotionType.STILL,
            profile = CapturePowerProfile.OS_LOW_POWER,
            gmsFusedHealthy = true,
        )
        assertTrue(healthyPlan.lowPower)
        assertEquals(30 * 60_000L, healthyPlan.sampling.intervalMillis)
        assertEquals(30 * 60_000L, healthyPlan.maxUpdateDelayMillis)
        assertFalse(healthyPlan.includeRedundantSystemProviders)

        val fallbackPlan = CapturePowerPolicy.primaryLocationPlan(
            baseSampling = baseStill,
            motion = MotionType.STILL,
            profile = CapturePowerProfile.OS_LOW_POWER,
            gmsFusedHealthy = false,
        )
        assertTrue(fallbackPlan.lowPower)
        assertTrue(fallbackPlan.includeRedundantSystemProviders)

        val sigHealthy = CapturePowerPolicy.locationSubscriptionSignature(MotionType.STILL, CapturePowerProfile.OS_LOW_POWER, healthyPlan)
        val sigFallback = CapturePowerPolicy.locationSubscriptionSignature(MotionType.STILL, CapturePowerProfile.OS_LOW_POWER, fallbackPlan)
        assertNotEquals(sigHealthy.encode(), sigFallback.encode())
    }

    @Test
    fun activityHeartbeatAndDerivationAndStaleThresholdRespondToPowerProfile() {
        assertEquals(2 * 60_000L, CapturePowerPolicy.activityHeartbeatIntervalMillis(CapturePowerProfile.NORMAL))
        assertEquals(15 * 60_000L, CapturePowerPolicy.activityHeartbeatIntervalMillis(CapturePowerProfile.OS_LOW_POWER))

        // Stationary heartbeat skips derivation enqueue only in OS_LOW_POWER.
        assertFalse(
            CapturePowerPolicy.shouldEnqueueDerivationOnActivitySample(
                profile = CapturePowerProfile.OS_LOW_POWER,
                motion = MotionType.STILL,
                isActivityHeartbeat = true,
            ),
        )
        assertTrue(
            CapturePowerPolicy.shouldEnqueueDerivationOnActivitySample(
                profile = CapturePowerProfile.NORMAL,
                motion = MotionType.STILL,
                isActivityHeartbeat = true,
            ),
        )
        assertTrue(
            CapturePowerPolicy.shouldEnqueueDerivationOnActivitySample(
                profile = CapturePowerProfile.OS_LOW_POWER,
                motion = MotionType.WALKING,
                isActivityHeartbeat = true,
            ),
        )
        assertTrue(
            CapturePowerPolicy.shouldEnqueueDerivationOnActivitySample(
                profile = CapturePowerProfile.OS_LOW_POWER,
                motion = MotionType.STILL,
                isActivityHeartbeat = false,
            ),
        )

        // Stale threshold expands to 65 minutes in OS_LOW_POWER + STILL to avoid false SUBSCRIPTION_STALE.
        assertEquals(65 * 60_000L, CapturePowerPolicy.locationStaleThresholdMillis(MotionType.STILL, CapturePowerProfile.OS_LOW_POWER))
        assertEquals(30 * 60_000L, CapturePowerPolicy.locationStaleThresholdMillis(MotionType.STILL, CapturePowerProfile.NORMAL))
        assertEquals(5 * 60_000L, CapturePowerPolicy.locationStaleThresholdMillis(MotionType.UNKNOWN, CapturePowerProfile.OS_LOW_POWER))
        assertEquals(5 * 60_000L, CapturePowerPolicy.locationStaleThresholdMillis(MotionType.WALKING, CapturePowerProfile.NORMAL))
    }

    @Test
    fun displacementHandlesNullSameIdPreviousInaccurateAndExactBoundary() {
        val prev = sample(id = 1, lat = 31.2304, lon = 121.4737, accuracy = 15f)
        val curr = sample(id = 2, lat = 31.2340, lon = 121.4737, accuracy = 15f)
        assertFalse(CapturePowerPolicy.shouldSuspectLocationDisplacement(null, curr, true, null))
        assertFalse(CapturePowerPolicy.shouldSuspectLocationDisplacement(prev, null, true, null))
        assertFalse(CapturePowerPolicy.shouldSuspectLocationDisplacement(prev, prev.copy(), true, null))
        assertFalse(
            CapturePowerPolicy.shouldSuspectLocationDisplacement(
                previous = prev.copy(horizontalAccuracyMeters = 105f),
                current = curr,
                hasNewlyStoredFreshSample = true,
                activeConfirmedStayAnchor = null,
            ),
        )
        // Exact boundary: accuracy 0m + 0m, displacement ~49.5m -> <= 50.0 -> false.
        val nearPrev = sample(id = 10, lat = 31.230400, lon = 121.473700, accuracy = 0f)
        val nearCurr = sample(id = 11, lat = 31.230845, lon = 121.473700, accuracy = 0f)
        val nearDist = distanceMeters(nearPrev, nearCurr)
        assertTrue("Expected <=50m, got $nearDist", nearDist <= 50.0)
        assertFalse(CapturePowerPolicy.shouldSuspectLocationDisplacement(nearPrev, nearCurr, true, null))
    }

    @Test
    fun motionSuspectedHandlesFirstCallAndMovingStateWithinCooldown() {
        val now = 1_700_000_010_000L
        assertFalse(
            CapturePowerPolicy.shouldThrottleMotionSuspected(
                lastMotion = MotionType.UNKNOWN,
                lastSuspectedAtUtcMillis = 0L,
                nowUtcMillis = now,
            ),
        )
        assertTrue(
            CapturePowerPolicy.shouldThrottleMotionSuspected(
                lastMotion = MotionType.WALKING,
                lastSuspectedAtUtcMillis = now - 10_000L,
                nowUtcMillis = now,
            ),
        )
    }

    @Test
    fun heartbeatLocationPlanAndSignaturesEnforceCapabilityGateAndIdempotency() {
        val baseStill = defaultPolicy.policy(RecordingMode.PASSIVE, MotionType.STILL, passiveCapability)
        val normalPlan = CapturePowerPolicy.heartbeatLocationPlan(baseStill, CapturePowerProfile.NORMAL, gmsFusedHealthy = true)
        assertFalse(normalPlan.lowPower)
        assertEquals(baseStill.intervalMillis, normalPlan.intervalMillis)
        assertTrue(normalPlan.includeRedundantSystemProviders)

        val lowPowerHealthy = CapturePowerPolicy.heartbeatLocationPlan(baseStill, CapturePowerProfile.OS_LOW_POWER, gmsFusedHealthy = true)
        assertTrue(lowPowerHealthy.lowPower)
        assertEquals(30 * 60_000L, lowPowerHealthy.intervalMillis)
        assertFalse(lowPowerHealthy.includeRedundantSystemProviders)

        val lowPowerFallback = CapturePowerPolicy.heartbeatLocationPlan(baseStill, CapturePowerProfile.OS_LOW_POWER, gmsFusedHealthy = false)
        assertTrue(lowPowerFallback.lowPower)
        assertTrue(lowPowerFallback.includeRedundantSystemProviders)

        val sigHealthy = CapturePowerPolicy.heartbeatSubscriptionSignature(CapturePowerProfile.OS_LOW_POWER, lowPowerHealthy)
        val sigFallback = CapturePowerPolicy.heartbeatSubscriptionSignature(CapturePowerProfile.OS_LOW_POWER, lowPowerFallback)
        assertNotEquals(sigHealthy.encode(), sigFallback.encode())
        assertTrue(CapturePowerPolicy.shouldReregisterHeartbeatLocation(null, sigHealthy))
        assertFalse(CapturePowerPolicy.shouldReregisterHeartbeatLocation(sigHealthy.encode(), sigHealthy))
        assertTrue(CapturePowerPolicy.shouldReregisterHeartbeatLocation(sigHealthy.encode(), sigHealthy, force = true))
    }

    @Test
    fun activityHeartbeatReregistrationAndPrimaryNonStillGuard() {
        assertFalse(CapturePowerPolicy.shouldReregisterActivityHeartbeat(120_000L, 120_000L))
        assertTrue(CapturePowerPolicy.shouldReregisterActivityHeartbeat(120_000L, 900_000L))
        assertTrue(CapturePowerPolicy.shouldReregisterActivityHeartbeat(120_000L, 120_000L, force = true))

        // Defensive check: even if OS_LOW_POWER were passed with non-STILL motion, primary stays normal.
        val baseWalking = defaultPolicy.policy(RecordingMode.PASSIVE, MotionType.WALKING, passiveCapability)
        val walkingPlan = CapturePowerPolicy.primaryLocationPlan(
            baseSampling = baseWalking,
            motion = MotionType.WALKING,
            profile = CapturePowerProfile.OS_LOW_POWER,
            gmsFusedHealthy = true,
        )
        assertFalse(walkingPlan.lowPower)
        assertTrue(walkingPlan.includeRedundantSystemProviders)
        assertEquals(baseWalking, walkingPlan.sampling)
    }
}
