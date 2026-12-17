package com.bugchecking.app

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineRailGeometryTest {
    private val baseUtc = 1_760_000_000_000L

    private fun movement(
        id: String,
        mode: MotionType,
        startMin: Long,
        endMin: Long,
        ongoing: Boolean = false,
    ): JourneySegment = JourneySegment(
        id = id,
        startUtcMillis = baseUtc + startMin * 60_000L,
        endUtcMillis = baseUtc + endMin * 60_000L,
        kind = SegmentKind.MOVEMENT,
        motionType = mode,
        confidence = 90,
        distanceMeters = 500.0,
        algorithmVersion = JOURNEY_ALGORITHM_VERSION,
        isOngoing = ongoing,
    )

    @Test
    fun `stay capsule is slightly wider than movement rail and matches card vertical inset`() {
        assertEquals(12.dp, TimelineRailTokens.movementLineWidth)
        assertEquals(16.dp, TimelineRailTokens.stayCapsuleWidth)
        assertTrue(TimelineRailTokens.stayCapsuleWidth > TimelineRailTokens.movementLineWidth)
        assertTrue(TimelineRailTokens.stayCapsuleWidth < TimelineRailTokens.railWidth)
        assertEquals(PassportSpacing.xxs, TimelineRailTokens.stayCapsuleVerticalInset)
        assertEquals(0.12f, TimelineRailTokens.signalGapRailAlpha, 0.0001f)
        assertTrue(TimelineRailTokens.movementMinRowHeight >= PassportSpacing.minTouchTarget)
        assertEquals(48.dp, TimelineRailTokens.movementMinRowHeight)
        assertEquals(300.dp, TimelineRailTokens.movementMaxRowHeight)
    }

    @Test
    fun `all five movement modes have distinct harmonized colors in light and dark themes`() {
        val modes = listOf(
            MotionType.WALKING,
            MotionType.RUNNING,
            MotionType.BICYCLE,
            MotionType.VEHICLE,
            MotionType.UNKNOWN,
        )
        val lightColors = modes.map { motionTypeRailColor(it, darkTheme = false) }
        val darkColors = modes.map { motionTypeRailColor(it, darkTheme = true) }

        assertEquals(modes.size, lightColors.distinct().size)
        assertEquals(modes.size, darkColors.distinct().size)
        // Stay capsule tertiary color stays distinct from every movement mode color.
        lightColors.forEach { assertNotEquals(PassportLightScheme.tertiary, it) }
        darkColors.forEach { assertNotEquals(PassportDarkScheme.tertiary, it) }
    }

    @Test
    fun `nonlinear duration height is monotonic bounded and creates clear contrast across trip scales`() {
        assertEquals(48f, movementTimelineRowHeightDpValue(-60_000L), 0.001f)
        assertEquals(48f, movementTimelineRowHeightDpValue(0L), 0.001f)
        assertEquals(48f, movementTimelineRowHeightDpValue(2L * 60_000L), 0.001f)

        val checkpointsMin = listOf(1L, 3L, 10L, 18L, 40L, 60L, 135L, 240L, 360L, 720L)
        val heights = checkpointsMin.map { movementTimelineRowHeightDpValue(it * 60_000L) }

        for (i in 1 until heights.size) {
            assertTrue("Expected monotonic height at index $i: ${heights[i - 1]} <= ${heights[i]}", heights[i] >= heights[i - 1])
        }
        val h3m = movementTimelineRowHeightDpValue(3L * 60_000L)
        val h40m = movementTimelineRowHeightDpValue(40L * 60_000L)
        val h135m = movementTimelineRowHeightDpValue(135L * 60_000L)
        val h360m = movementTimelineRowHeightDpValue(360L * 60_000L)

        assertTrue("3m ($h3m) should stay compact well below 40m ($h40m)", h40m - h3m >= 50f)
        assertTrue("40m ($h40m) should sit clearly below 2h15m ($h135m)", h135m - h40m >= 65f)
        assertEquals(300f, h360m, 0.01f)
        assertEquals(300f, movementTimelineRowHeightDpValue(Long.MAX_VALUE), 0.01f)
    }

    @Test
    fun `multi-run movement joins only internal runs and keeps outer ends decoupled from stays`() {
        val walk = movement("m-walk", MotionType.WALKING, 0L, 5L)
        val vehicle = movement("m-vehicle", MotionType.VEHICLE, 5L, 40L)
        val runOngoing = movement("m-run", MotionType.RUNNING, 40L, 55L, ongoing = true)
        val display = JourneyDisplayEvent(sources = listOf(walk, vehicle, runOngoing))

        val atDayTop = resolveMovementRunSpecs(display, hasEntryAbove = false)
        assertEquals(3, atDayTop.size)
        // Visual order: latest -> earliest
        assertEquals(MotionType.RUNNING, atDayTop[0].motionType)
        assertEquals(MotionType.VEHICLE, atDayTop[1].motionType)
        assertEquals(MotionType.WALKING, atDayTop[2].motionType)

        // Topmost run has rounded/faded outer top and joins flush into middle run.
        assertFalse(atDayTop[0].joinAbove)
        assertTrue(atDayTop[0].joinBelow)
        assertTrue(atDayTop[0].fadeTop)

        // Middle run joins flush on both sides.
        assertTrue(atDayTop[1].joinAbove)
        assertTrue(atDayTop[1].joinBelow)
        assertFalse(atDayTop[1].fadeTop)

        // Bottommost run joins flush above and keeps rounded outer bottom decoupled from any stay below.
        assertTrue(atDayTop[2].joinAbove)
        assertFalse(atDayTop[2].joinBelow)
        assertFalse(atDayTop[2].fadeTop)

        assertTrue(atDayTop[1].rowHeight > atDayTop[0].rowHeight)
        assertTrue(atDayTop[0].rowHeight > atDayTop[2].rowHeight)

        // When a stay or entry sits above, ongoing fade is suppressed and top becomes a rounded outer cap.
        val withEntryAbove = resolveMovementRunSpecs(display, hasEntryAbove = true)
        assertFalse(withEntryAbove[0].joinAbove)
        assertFalse(withEntryAbove[0].fadeTop)
        assertFalse(withEntryAbove[2].joinBelow)
    }

    @Test
    fun `single movement between stays keeps both ends rounded with no length inflation`() {
        val solo = movement("m-solo", MotionType.BICYCLE, 0L, 25L, ongoing = false)
        val specs = resolveMovementRunSpecs(
            display = JourneyDisplayEvent(sources = listOf(solo)),
            hasEntryAbove = true,
        )
        assertEquals(1, specs.size)
        val spec = specs.single()
        assertEquals(MotionType.BICYCLE, spec.motionType)
        assertFalse(spec.joinAbove)
        assertFalse(spec.joinBelow)
        assertFalse(spec.fadeTop)
        assertEquals(movementTimelineRowHeight(25L * 60_000L), spec.rowHeight)
    }

    @Test
    fun `gap-filled movement merged with adjacent same mode updates color and combined height`() {
        val realVehicle = movement("m-real", MotionType.VEHICLE, 0L, 15L)
        val filledVehicle = movement(
            id = "${GAP_FILL_SEGMENT_PREFIX}100-200",
            mode = MotionType.VEHICLE,
            startMin = 15L,
            endMin = 60L,
        )
        val merged = JourneyDisplayEvent(sources = listOf(realVehicle, filledVehicle))
        val specs = resolveMovementRunSpecs(merged, hasEntryAbove = true)
        assertEquals(1, specs.size)
        assertEquals(MotionType.VEHICLE, specs.single().motionType)
        assertEquals(60L * 60_000L, specs.single().elapsedMillis)
        assertTrue(specs.single().rowHeight > movementTimelineRowHeight(15L * 60_000L))
    }
}
