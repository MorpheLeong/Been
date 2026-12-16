package com.bugchecking.app

import kotlin.math.hypot

internal enum class CapturePowerProfile {
    NORMAL,
    OS_LOW_POWER,
}

internal data class OsPowerSignals(
    val deviceIdle: Boolean = false,
    val lightDeviceIdle: Boolean = false,
    val powerSave: Boolean = false,
) {
    val isLowPower: Boolean
        get() = deviceIdle || lightDeviceIdle || powerSave
}

internal data class PrimaryLocationPlan(
    val sampling: SamplingPolicy,
    val lowPower: Boolean,
    val maxUpdateDelayMillis: Long,
    val includeRedundantSystemProviders: Boolean,
)

internal data class HeartbeatLocationPlan(
    val intervalMillis: Long,
    val minIntervalMillis: Long,
    val maxUpdateDelayMillis: Long,
    val lowPower: Boolean,
    val includeRedundantSystemProviders: Boolean,
)

internal data class LocationSubscriptionSignature(
    val motionType: MotionType,
    val profile: CapturePowerProfile,
    val highAccuracy: Boolean,
    val lowPower: Boolean,
    val intervalMillis: Long,
    val minIntervalMillis: Long,
    val minDistanceMeters: Float,
    val maxUpdateDelayMillis: Long,
    val includeRedundantSystemProviders: Boolean,
) {
    fun encode(): String = listOf(
        motionType.name,
        profile.name,
        highAccuracy,
        lowPower,
        intervalMillis,
        minIntervalMillis,
        minDistanceMeters,
        maxUpdateDelayMillis,
        includeRedundantSystemProviders,
    ).joinToString("|")
}

internal data class HeartbeatSubscriptionSignature(
    val profile: CapturePowerProfile,
    val lowPower: Boolean,
    val intervalMillis: Long,
    val minIntervalMillis: Long,
    val maxUpdateDelayMillis: Long,
    val includeRedundantSystemProviders: Boolean,
) {
    fun encode(): String = listOf(
        profile.name,
        lowPower,
        intervalMillis,
        minIntervalMillis,
        maxUpdateDelayMillis,
        includeRedundantSystemProviders,
    ).joinToString("|")
}

internal object CapturePowerPolicy {
    const val NORMAL_ACTIVITY_HEARTBEAT_INTERVAL_MILLIS = 2 * 60_000L
    const val LOW_POWER_ACTIVITY_HEARTBEAT_INTERVAL_MILLIS = 15 * 60_000L
    const val LOW_POWER_LOCATION_INTERVAL_MILLIS = 30 * 60_000L
    const val LOW_POWER_LOCATION_MIN_INTERVAL_MILLIS = 15 * 60_000L
    const val LOW_POWER_LOCATION_MAX_DELAY_MILLIS = 30 * 60_000L
    const val NORMAL_STILL_LOCATION_MAX_DELAY_MILLIS = 15 * 60_000L
    const val NORMAL_MOVING_LOCATION_MAX_DELAY_MILLIS = 2 * 60_000L
    const val NORMAL_HEARTBEAT_LOCATION_MAX_DELAY_MILLIS = 30 * 60_000L
    const val MOTION_SUSPECTED_COOLDOWN_MILLIS = 60_000L
    const val DISPLACEMENT_ACCURACY_LIMIT_METERS = 100f
    const val DISPLACEMENT_EXCESS_THRESHOLD_METERS = 50.0
    const val NORMAL_MOVING_STALE_THRESHOLD_MILLIS = 5 * 60_000L
    const val NORMAL_STILL_STALE_THRESHOLD_MILLIS = 30 * 60_000L
    const val LOW_POWER_STILL_STALE_THRESHOLD_MILLIS = 65 * 60_000L

    fun resolveProfile(
        signals: OsPowerSignals,
        motion: MotionType,
        gmsTransitionHealthy: Boolean,
    ): CapturePowerProfile = if (signals.isLowPower && motion == MotionType.STILL && gmsTransitionHealthy) {
        CapturePowerProfile.OS_LOW_POWER
    } else {
        CapturePowerProfile.NORMAL
    }

    /**
     * Module 1: Displacement check for PassiveLocationReceiver.
     * - Requires at least one newly stored FRESH sample in the current delivery.
     * - Requires both compared samples to have accuracy <= 100m.
     * - Uses uncapped hypot(acc0, acc1) so indoor network/fused ping-pong does not trigger false wakes.
     * - If an active CONFIRMED_STAY anchor exists, the latest sample must also clear the anchor's
     *   stay radius plus combined accuracy allowance.
     */
    fun shouldSuspectLocationDisplacement(
        previous: LocationSample?,
        current: LocationSample?,
        hasNewlyStoredFreshSample: Boolean,
        activeConfirmedStayAnchor: LocationSample?,
        stayRadiusMeters: Double = StayDetectionConfig().stayRadiusMeters,
    ): Boolean {
        if (!hasNewlyStoredFreshSample || previous == null || current == null) return false
        if (previous.id != 0L && previous.id == current.id) return false
        if (previous.horizontalAccuracyMeters > DISPLACEMENT_ACCURACY_LIMIT_METERS ||
            current.horizontalAccuracyMeters > DISPLACEMENT_ACCURACY_LIMIT_METERS
        ) {
            return false
        }
        val rawDistance = distanceMeters(previous, current)
        val noiseAllowance = hypot(
            previous.horizontalAccuracyMeters.toDouble(),
            current.horizontalAccuracyMeters.toDouble(),
        )
        if (rawDistance - noiseAllowance <= DISPLACEMENT_EXCESS_THRESHOLD_METERS) return false
        if (activeConfirmedStayAnchor != null) {
            val anchorDistance = distanceMeters(activeConfirmedStayAnchor, current)
            val anchorAllowance = hypot(
                minOf(activeConfirmedStayAnchor.horizontalAccuracyMeters.toDouble(), DISPLACEMENT_ACCURACY_LIMIT_METERS.toDouble()),
                current.horizontalAccuracyMeters.toDouble(),
            )
            if (anchorDistance <= stayRadiusMeters + anchorAllowance) return false
        }
        return true
    }

    fun shouldThrottleMotionSuspected(
        lastMotion: MotionType,
        lastSuspectedAtUtcMillis: Long,
        nowUtcMillis: Long,
        cooldownMillis: Long = MOTION_SUSPECTED_COOLDOWN_MILLIS,
    ): Boolean {
        if (lastMotion == MotionType.STILL) return false
        if (lastSuspectedAtUtcMillis <= 0L) return false
        val elapsed = nowUtcMillis - lastSuspectedAtUtcMillis
        return elapsed in 0L until cooldownMillis
    }

    fun primaryLocationPlan(
        baseSampling: SamplingPolicy,
        motion: MotionType,
        profile: CapturePowerProfile,
        gmsFusedHealthy: Boolean,
    ): PrimaryLocationPlan {
        if (profile == CapturePowerProfile.OS_LOW_POWER && motion == MotionType.STILL) {
            return PrimaryLocationPlan(
                sampling = SamplingPolicy(
                    intervalMillis = LOW_POWER_LOCATION_INTERVAL_MILLIS,
                    minIntervalMillis = LOW_POWER_LOCATION_MIN_INTERVAL_MILLIS,
                    minDistanceMeters = 0f,
                    highAccuracy = false,
                ),
                lowPower = true,
                maxUpdateDelayMillis = LOW_POWER_LOCATION_MAX_DELAY_MILLIS,
                includeRedundantSystemProviders = !gmsFusedHealthy,
            )
        }
        return PrimaryLocationPlan(
            sampling = baseSampling,
            lowPower = false,
            maxUpdateDelayMillis = if (motion == MotionType.STILL) {
                NORMAL_STILL_LOCATION_MAX_DELAY_MILLIS
            } else {
                NORMAL_MOVING_LOCATION_MAX_DELAY_MILLIS
            },
            includeRedundantSystemProviders = true,
        )
    }

    fun heartbeatLocationPlan(
        baseStillSampling: SamplingPolicy,
        profile: CapturePowerProfile,
        gmsFusedHealthy: Boolean,
    ): HeartbeatLocationPlan {
        if (profile == CapturePowerProfile.OS_LOW_POWER) {
            return HeartbeatLocationPlan(
                intervalMillis = LOW_POWER_LOCATION_INTERVAL_MILLIS,
                minIntervalMillis = LOW_POWER_LOCATION_MIN_INTERVAL_MILLIS,
                maxUpdateDelayMillis = LOW_POWER_LOCATION_MAX_DELAY_MILLIS,
                lowPower = true,
                includeRedundantSystemProviders = !gmsFusedHealthy,
            )
        }
        return HeartbeatLocationPlan(
            intervalMillis = baseStillSampling.intervalMillis,
            minIntervalMillis = baseStillSampling.minIntervalMillis,
            maxUpdateDelayMillis = NORMAL_HEARTBEAT_LOCATION_MAX_DELAY_MILLIS,
            lowPower = false,
            includeRedundantSystemProviders = true,
        )
    }

    fun locationSubscriptionSignature(
        motion: MotionType,
        profile: CapturePowerProfile,
        plan: PrimaryLocationPlan,
    ): LocationSubscriptionSignature = LocationSubscriptionSignature(
        motionType = motion,
        profile = profile,
        highAccuracy = plan.sampling.highAccuracy,
        lowPower = plan.lowPower,
        intervalMillis = plan.sampling.intervalMillis,
        minIntervalMillis = plan.sampling.minIntervalMillis,
        minDistanceMeters = plan.sampling.minDistanceMeters,
        maxUpdateDelayMillis = plan.maxUpdateDelayMillis,
        includeRedundantSystemProviders = plan.includeRedundantSystemProviders,
    )

    fun heartbeatSubscriptionSignature(
        profile: CapturePowerProfile,
        plan: HeartbeatLocationPlan,
    ): HeartbeatSubscriptionSignature = HeartbeatSubscriptionSignature(
        profile = profile,
        lowPower = plan.lowPower,
        intervalMillis = plan.intervalMillis,
        minIntervalMillis = plan.minIntervalMillis,
        maxUpdateDelayMillis = plan.maxUpdateDelayMillis,
        includeRedundantSystemProviders = plan.includeRedundantSystemProviders,
    )

    fun shouldReregisterPrimaryLocation(
        previousSignature: String?,
        nextSignature: LocationSubscriptionSignature,
        force: Boolean = false,
    ): Boolean = force || previousSignature != nextSignature.encode()

    fun shouldReregisterHeartbeatLocation(
        previousSignature: String?,
        nextSignature: HeartbeatSubscriptionSignature,
        force: Boolean = false,
    ): Boolean = force || previousSignature != nextSignature.encode()

    fun activityHeartbeatIntervalMillis(profile: CapturePowerProfile): Long = when (profile) {
        CapturePowerProfile.NORMAL -> NORMAL_ACTIVITY_HEARTBEAT_INTERVAL_MILLIS
        CapturePowerProfile.OS_LOW_POWER -> LOW_POWER_ACTIVITY_HEARTBEAT_INTERVAL_MILLIS
    }

    fun shouldReregisterActivityHeartbeat(
        previousIntervalMillis: Long,
        nextIntervalMillis: Long,
        force: Boolean = false,
    ): Boolean = force || previousIntervalMillis != nextIntervalMillis

    fun shouldEnqueueDerivationOnActivitySample(
        profile: CapturePowerProfile,
        motion: MotionType,
        isActivityHeartbeat: Boolean,
    ): Boolean = !(profile == CapturePowerProfile.OS_LOW_POWER && motion == MotionType.STILL && isActivityHeartbeat)

    fun locationStaleThresholdMillis(
        motion: MotionType,
        profile: CapturePowerProfile,
    ): Long = when {
        motion != MotionType.STILL -> NORMAL_MOVING_STALE_THRESHOLD_MILLIS
        profile == CapturePowerProfile.OS_LOW_POWER -> LOW_POWER_STILL_STALE_THRESHOLD_MILLIS
        else -> NORMAL_STILL_STALE_THRESHOLD_MILLIS
    }
}
