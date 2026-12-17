package com.bugchecking.app

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.pow

internal const val MOVEMENT_RAIL_DURATION_FLOOR_MINUTES: Double = 2.0
internal const val MOVEMENT_RAIL_DURATION_CAP_MINUTES: Double = 360.0
internal const val MOVEMENT_RAIL_DURATION_EXPONENT: Double = 0.65

internal data class TimelineMovementRunSpec(
    val run: List<JourneySegment>,
    val display: JourneyDisplayEvent,
    val motionType: MotionType,
    val elapsedMillis: Long,
    val rowHeight: Dp,
    val joinAbove: Boolean,
    val joinBelow: Boolean,
    val fadeTop: Boolean,
)

/**
 * Monotonic, bounded power-law duration-to-height mapping for timeline movement rails.
 * Keeps touch targets >= 48dp while creating unmistakable visual contrast across short walks,
 * commutes, and multi-hour trips relative to fixed-height stay capsules (~76dp).
 */
internal fun movementTimelineRowHeightDpValue(elapsedMillis: Long): Float {
    val minDp = TimelineRailTokens.movementMinRowHeight.value
    val maxDp = TimelineRailTokens.movementMaxRowHeight.value
    if (elapsedMillis <= 0L) return minDp
    val minutes = elapsedMillis.toDouble() / 60_000.0
    if (minutes <= MOVEMENT_RAIL_DURATION_FLOOR_MINUTES) return minDp
    val span = MOVEMENT_RAIL_DURATION_CAP_MINUTES - MOVEMENT_RAIL_DURATION_FLOOR_MINUTES
    val normalized = ((minutes - MOVEMENT_RAIL_DURATION_FLOOR_MINUTES) / span).coerceIn(0.0, 1.0)
    val ratio = normalized.pow(MOVEMENT_RAIL_DURATION_EXPONENT)
    return (minDp + (maxDp - minDp) * ratio).toFloat().coerceIn(minDp, maxDp)
}

internal fun movementTimelineRowHeight(elapsedMillis: Long): Dp =
    movementTimelineRowHeightDpValue(elapsedMillis).dp

/**
 * Splits a movement display event into reverse-chronological visual rows.
 * Only consecutive runs within the same movement event join flush (`joinAbove`/`joinBelow`);
 * outer ends remain rounded capsules decoupled from neighboring stay capsules so movement lengths stay accurate.
 */
internal fun resolveMovementRunSpecs(
    display: JourneyDisplayEvent,
    hasEntryAbove: Boolean,
): List<TimelineMovementRunSpec> {
    require(display.isMovement)
    val runs = movementDisplayRuns(display)
    val visualRuns = runs.asReversed()
    return visualRuns.mapIndexed { runIndex, run ->
        val runDisplay = if (runs.size == 1) display else JourneyDisplayEvent(sources = run)
        val joinAbove = runIndex > 0
        val joinBelow = runIndex < visualRuns.lastIndex
        val elapsedMillis = runDisplay.elapsedMillis
        TimelineMovementRunSpec(
            run = run,
            display = runDisplay,
            motionType = run.first().motionType,
            elapsedMillis = elapsedMillis,
            rowHeight = movementTimelineRowHeight(elapsedMillis),
            joinAbove = joinAbove,
            joinBelow = joinBelow,
            fadeTop = !hasEntryAbove && !joinAbove && run.any(JourneySegment::isOngoing),
        )
    }
}
