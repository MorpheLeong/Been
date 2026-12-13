package com.bugchecking.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MovementArbitrationAndBoundaryTest {

    private fun sample(
        id: Long,
        utcMillis: Long,
        lat: Double,
        lon: Double = 121.4700,
        accuracy: Float = 8f,
        speed: Float? = null,
    ) = LocationSample(
        id = id,
        utcMillis = utcMillis,
        elapsedRealtimeNanos = utcMillis * 1_000_000L,
        latitude = lat,
        longitude = lon,
        horizontalAccuracyMeters = accuracy,
        speedMetersPerSecond = speed,
        source = LocationSampleSource.FUSED,
    )

    private fun observation(
        id: Long,
        utcMillis: Long,
        type: MotionType,
        confidence: Int,
        source: ActivityObservationSource,
    ) = ActivityObservation(
        id = id,
        utcMillis = utcMillis,
        elapsedRealtimeNanos = utcMillis * 1_000_000L,
        type = type,
        confidence = confidence,
        source = source,
    )

    @Test
    fun resolvedStayStartUtcDoesNotCrossCompletedShortStayEnd() {
        val minute = 60_000L
        val shortStay = StayDetection(
            id = "stay-short",
            anchorSampleId = 10,
            state = StayDetectionState.COMPLETED_STAY,
            startedAtUtcMillis = 10 * minute,
            confirmedAtUtcMillis = 13 * minute,
            completedAtUtcMillis = 15 * minute,
            lastInsideSampleId = 11,
            lastInsideUtcMillis = 15 * minute,
            algorithmVersion = JOURNEY_ALGORITHM_VERSION,
        )
        val observations = listOf(
            observation(1, 25 * minute, MotionType.STILL, 100, ActivityObservationSource.GMS_TRANSITION),
        )

        assertEquals(10 * minute, resolvedStayStartUtc(shortStay, observations))
    }

    @Test
    fun resolvedStayStartUtcStillAlignsToStillInsideStayBoundary() {
        val minute = 60_000L
        val completedStay = StayDetection(
            id = "stay-long",
            anchorSampleId = 10,
            state = StayDetectionState.COMPLETED_STAY,
            startedAtUtcMillis = 10 * minute,
            confirmedAtUtcMillis = 15 * minute,
            completedAtUtcMillis = 40 * minute,
            lastInsideSampleId = 12,
            lastInsideUtcMillis = 40 * minute,
            algorithmVersion = JOURNEY_ALGORITHM_VERSION,
        )
        val ongoingStay = completedStay.copy(
            id = "stay-ongoing",
            state = StayDetectionState.CONFIRMED_STAY,
            completedAtUtcMillis = null,
        )
        val observations = listOf(
            observation(1, 13 * minute, MotionType.STILL, 95, ActivityObservationSource.GMS_TRANSITION),
        )

        assertEquals(13 * minute, resolvedStayStartUtc(completedStay, observations))
        assertEquals(13 * minute, resolvedStayStartUtc(ongoingStay, observations))
    }

    @Test
    fun significantMotionUnknownDoesNotMaskFreshGmsBicycle() {
        val minute = 60_000L
        val points = MovementEvidencePreprocessor().preprocess(
            (0..6).map { i ->
                sample(i + 1L, i * 30_000L, 31.2300 + i * 0.0012, speed = 4.5f)
            },
        )
        val observations = listOf(
            observation(1, 0L, MotionType.BICYCLE, 97, ActivityObservationSource.GMS_TRANSITION),
            observation(2, 30_000L, MotionType.UNKNOWN, 60, ActivityObservationSource.SYSTEM_SIGNIFICANT_MOTION),
        )

        val decoded = MovementModeDecoder().decode(
            MovementWindower().window(points, observations, 0L, 3 * minute),
        )

        assertTrue(decoded.isNotEmpty())
        assertTrue(decoded.all { it.motionType == MotionType.BICYCLE })
    }

    @Test
    fun systemStepDoesNotOverrideFreshGmsBicycle() {
        val minute = 60_000L
        val points = MovementEvidencePreprocessor().preprocess(
            (0..8).map { i ->
                sample(i + 1L, i * 30_000L, 31.2300 + i * 0.0014, speed = 5.0f)
            },
        )
        val observations = listOf(
            observation(1, 0L, MotionType.BICYCLE, 98, ActivityObservationSource.GMS_TRANSITION),
            observation(2, 60_000L, MotionType.WALKING, 70, ActivityObservationSource.SYSTEM_STEP),
        )

        val decoded = MovementModeDecoder().decode(
            MovementWindower().window(points, observations, 0L, 4 * minute),
        )

        assertTrue(decoded.isNotEmpty())
        assertTrue(decoded.all { it.motionType == MotionType.BICYCLE })
    }

    @Test
    fun systemStepStillClassifiesPureWalkingAndWakesFromStill() {
        val minute = 60_000L
        val points = MovementEvidencePreprocessor().preprocess(
            (0..6).map { i ->
                sample(i + 1L, i * 30_000L, 31.2300 + i * 0.00035, speed = 1.3f)
            },
        )
        val pureStepObservations = listOf(
            observation(1, 0L, MotionType.WALKING, 70, ActivityObservationSource.SYSTEM_STEP),
        )
        val wakeFromStillObservations = listOf(
            observation(1, 0L, MotionType.STILL, 95, ActivityObservationSource.GMS_TRANSITION),
            observation(2, 20_000L, MotionType.WALKING, 70, ActivityObservationSource.SYSTEM_STEP),
        )

        val pureDecoded = MovementModeDecoder().decode(
            MovementWindower().window(points, pureStepObservations, 0L, 3 * minute),
        )
        val wakeDecoded = MovementModeDecoder().decode(
            MovementWindower().window(points, wakeFromStillObservations, 0L, 3 * minute),
        )

        assertTrue(pureDecoded.isNotEmpty())
        assertTrue(pureDecoded.all { it.motionType == MotionType.WALKING })
        assertTrue(wakeDecoded.isNotEmpty())
        assertTrue(wakeDecoded.all { it.motionType == MotionType.WALKING })
    }

    @Test
    fun systemStepTakesOverAfterAgingGmsBicycleWhenWalkingSpeedMatches() {
        val minute = 60_000L
        var lat = 31.2300
        val points = MovementEvidencePreprocessor().preprocess(
            (0..10).map { i ->
                val time = i * 30_000L
                val walking = time >= 2 * minute
                if (i > 0) lat += if (walking) 0.00035 else 0.0014
                sample(
                    id = i + 1L,
                    utcMillis = time,
                    lat = lat,
                    speed = if (walking) 1.2f else 5.0f,
                )
            },
        )
        val observations = listOf(
            observation(1, 0L, MotionType.BICYCLE, 97, ActivityObservationSource.GMS_TRANSITION),
            observation(2, 150_000L, MotionType.WALKING, 70, ActivityObservationSource.SYSTEM_STEP),
        )

        val decoded = MovementModeDecoder().decode(
            MovementWindower().window(points, observations, 0L, 5 * minute),
        )

        assertTrue(decoded.any { it.window.startUtcMillis < 2 * minute && it.motionType == MotionType.BICYCLE })
        assertTrue(decoded.any { it.window.startUtcMillis >= 150_000L && it.motionType == MotionType.WALKING })
    }
}
