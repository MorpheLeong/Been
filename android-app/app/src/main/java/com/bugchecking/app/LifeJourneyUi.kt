package com.bugchecking.app

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Route
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

internal sealed interface LifeTimelineEntry {
    val stableKey: String
    val timeUtcMillis: Long

    data class CheckIn(
        val track: TrackPoint,
        val mergedStayStartUtcMillis: Long? = null,
        val mergedStayDurationMillis: Long? = null,
    ) : LifeTimelineEntry {
        override val stableKey: String = "checkin-${track.id}"
        override val timeUtcMillis: Long = mergedStayStartUtcMillis ?: track.time
    }

    data class Segment(val segment: JourneySegment, val stayEdit: StayUserEdit? = null, val display: JourneyDisplayEvent? = null) : LifeTimelineEntry {
        override val stableKey: String = display?.key ?: "segment-${segment.id}"
        override val timeUtcMillis: Long = display?.takeIf {
            it.sources.size > 1 || it.ignoredStays.isNotEmpty() || it.ignoredMovements.isNotEmpty()
        }?.startUtcMillis ?: if (segment.localDate != null) segment.startUtcMillis
            else stayEdit?.arrivalUtcMillis ?: segment.startUtcMillis
    }

    data class SignalGap(
        val startUtcMillis: Long,
        val endUtcMillis: Long,
    ) : LifeTimelineEntry {
        override val stableKey: String = "signal-gap-$startUtcMillis-$endUtcMillis"
        override val timeUtcMillis: Long = startUtcMillis
        val durationMillis: Long get() = (endUtcMillis - startUtcMillis).coerceAtLeast(0L)
    }
}

internal enum class TimelineRailKind { NODE, MOVEMENT, SIGNAL_GAP }

internal data class LifeTimelineDay(val date: LocalDate, val entries: List<LifeTimelineEntry>)

internal fun visibleLifeJourneySegments(
    segments: List<JourneySegment>,
    stayEdits: Map<String, StayUserEdit>,
): List<JourneySegment> {
    return segments.filter { it.kind != SegmentKind.GAP && stayEdits[it.id]?.suppressed != true }
        .sortedBy(JourneySegment::startUtcMillis)
}

internal fun composedLifeTimeline(
    tracks: List<TrackPoint>,
    segments: List<JourneySegment>,
    edits: Map<String, StayUserEdit>,
    zone: ZoneId = ZoneId.systemDefault(),
    regions: Map<String, StayRegion> = emptyMap(),
    gapFills: List<JourneyCorrection> = emptyList(),
    preMaterializedGapFills: List<JourneySegment>? = null,
    preFusedManualStays: FusedManualStayBundle? = null,
): List<LifeTimelineDay> {
    val passiveDays = passiveTimelineDates(segments, edits, zone)
    val virtualGapFills = preMaterializedGapFills
        ?: materializeGapFillSegments(segments, edits, tracks, gapFills, zone, regions)
    val fusedManualStays = preFusedManualStays
        ?: materializeFusedManualStays(segments, edits, tracks, zone, regions)
    val standaloneTracks = if (fusedManualStays.fusedTrackIds.isEmpty()) {
        tracks
    } else {
        tracks.filterNot { it.id in fusedManualStays.fusedTrackIds }
    }
    val effectiveSegments = buildList(segments.size + virtualGapFills.size + fusedManualStays.segments.size) {
        addAll(segments)
        addAll(virtualGapFills)
        addAll(fusedManualStays.segments)
    }
    val effectiveEdits = if (fusedManualStays.edits.isEmpty()) edits else edits + fusedManualStays.edits
    val displayEvents = composeJourneyDisplay(effectiveSegments, effectiveEdits, standaloneTracks.map { it.time }, zone, regions)
    val checkInEntries = standaloneTracks.map { track -> LifeTimelineEntry.CheckIn(track) }
    val segmentEntries = displayEvents.map { event ->
        val primaryEdit = event.sources.firstNotNullOfOrNull { effectiveEdits[it.id]?.takeUnless(StayUserEdit::suppressed) }
            ?: effectiveEdits[event.sources.first().id]
        LifeTimelineEntry.Segment(event.sources.first(), primaryEdit, event)
    }
    val entries = checkInEntries + segmentEntries
    return entries.groupBy { Instant.ofEpochMilli(it.timeUtcMillis).atZone(zone).toLocalDate() }
        .entries.sortedByDescending { it.key }.map { (date, rows) ->
            val withGaps = if (date in passiveDays) rows + detectDaySignalGaps(rows) else rows
            LifeTimelineDay(
                date,
                withGaps.sortedWith(
                    compareByDescending<LifeTimelineEntry> { it.timeUtcMillis }
                        .thenByDescending { timelineEntryInterval(it).endUtcMillis }
                        .thenBy { it.stableKey },
                ),
            )
        }
}

internal fun mergeLifeTimeline(
    tracks: List<TrackPoint>,
    segments: List<JourneySegment>,
    zoneId: ZoneId = ZoneId.systemDefault(),
    stayEdits: Map<String, StayUserEdit> = emptyMap(),
): List<LifeTimelineDay> = (
    tracks.map(LifeTimelineEntry::CheckIn) +
        segments.map { LifeTimelineEntry.Segment(it, stayEdits[it.id]) }
    )
    .groupBy { Instant.ofEpochMilli(it.timeUtcMillis).atZone(zoneId).toLocalDate() }
    .entries
    .sortedByDescending(Map.Entry<LocalDate, List<LifeTimelineEntry>>::key)
    .map { (date, entries) -> LifeTimelineDay(date, entries.sortedByDescending(LifeTimelineEntry::timeUtcMillis)) }

@Composable
internal fun LifeTrackingSuggestionCard(
    backgroundReady: Boolean,
    onEnable: () -> Unit,
    onLater: () -> Unit,
) {
    Card(
        shape = PassportTokens.shapes.cardShape,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(
                horizontal = PassportTokens.content.cardHorizontalPadding,
                vertical = PassportTokens.content.cardVerticalPadding,
            ),
            verticalArrangement = Arrangement.spacedBy(PassportSpacing.sm),
        ) {
            Icon(Icons.Default.Route, contentDescription = null)
            Text("选择你的记录模式", style = MaterialTheme.typography.titleMedium)
            Text(
                if (backgroundReady) "切换到生活轨迹模式后，Been 会全天低功耗记录移动与停留；手动打点仍然可用。"
                else "生活轨迹模式需要系统定位权限。也可以保留手动打卡模式，之后再从设置切换。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onLater, shape = PassportTokens.shapes.buttonShape) { Text("使用手动打卡") }
                Spacer(Modifier.width(PassportSpacing.xs))
                Button(onClick = onEnable, shape = PassportTokens.shapes.buttonShape) { Text("使用生活轨迹") }
            }
        }
    }
}

internal fun resolveStayDisplayDurationMillis(
    segment: JourneySegment,
    edit: StayUserEdit?,
    display: JourneyDisplayEvent?,
): Long {
    val isMerged = display != null && (display.sources.size > 1 || display.ignoredStays.isNotEmpty() || display.ignoredMovements.isNotEmpty())
    return if (!isMerged && edit?.stayDurationSeconds != null) {
        edit.stayDurationSeconds * 1000L
    } else {
        display?.elapsedMillis ?: (segment.endUtcMillis - segment.startUtcMillis)
    }
}

@Composable
internal fun LifeSegmentContent(
    segment: JourneySegment,
    edit: StayUserEdit? = null,
    display: JourneyDisplayEvent? = null,
    trailingReserve: Dp = 0.dp,
) {
    val title = display?.displayPlaceName ?: edit?.name?.takeIf(String::isNotBlank) ?: segmentTitle(segment)
    val isOngoing = display?.sources?.any(JourneySegment::isOngoing) ?: segment.isOngoing
    val detail = when (segment.kind) {
        SegmentKind.STAY -> when {
            isOngoing -> "停留中"
            else -> formatFriendlyDuration(resolveStayDisplayDurationMillis(segment, edit, display))
        }
        SegmentKind.MOVEMENT -> if (isOngoing) {
            "移动中 · ${formatDistance(display?.recordedDistanceMeters ?: segment.distanceMeters)}"
        } else {
            "${formatFriendlyDuration(display?.elapsedMillis ?: (segment.endUtcMillis - segment.startUtcMillis))} · ${formatDistance(display?.recordedDistanceMeters ?: segment.distanceMeters)}"
        }
        SegmentKind.GAP -> "${formatFriendlyDuration(segment.endUtcMillis - segment.startUtcMillis)} · 数据不完整"
    }
    val isMerged = display != null && (display.sources.size > 1 || display.ignoredStays.isNotEmpty() || display.ignoredMovements.isNotEmpty())
    val startUtc = display?.takeIf { isMerged }?.startUtcMillis ?: if (segment.localDate != null) segment.startUtcMillis else edit?.arrivalUtcMillis ?: segment.startUtcMillis
    val arrivalTime = formatLifeJourneyClockTime(startUtc)
    val displayedArrivalTime = if (segment.startBoundaryQuality == BoundaryQuality.APPROXIMATE) "约$arrivalTime" else arrivalTime
    Column(
        Modifier.fillMaxWidth().padding(
            horizontal = PassportTokens.content.cardHorizontalPadding,
            vertical = PassportTokens.content.compactCardVerticalPadding,
        ),
        verticalArrangement = Arrangement.spacedBy(PassportSpacing.xxs),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            "$displayedArrivalTime · $detail",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = trailingReserve),
        )
    }
}

internal fun formatLifeJourneyClockTime(utcMillis: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
    val time = Instant.ofEpochMilli(utcMillis).atZone(zoneId)
    return "${time.hour.toString().padStart(2, '0')}:${time.minute.toString().padStart(2, '0')}"
}

@Composable
internal fun MovementJourneyLine(
    segment: JourneySegment,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    textOverride: String? = null,
) {
    require(segment.kind == SegmentKind.MOVEMENT)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = PassportSpacing.minTouchTarget)
            .clickable(onClick = onClick)
            .padding(
                horizontal = PassportTokens.content.cardHorizontalPadding,
                vertical = PassportSpacing.xs,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            textOverride ?: timelineMovementLineText(segment),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun movementLineText(segment: JourneySegment): String = buildList {
    add(movementModeLabel(segment.motionType))
    add(movementTimingText(segment))
    val minimum = maxOf(segment.distanceMeters, segment.minimumDistanceMeters)
    when {
        segment.minimumDistanceMeters > 0.0 -> add("至少${formatDistance(minimum)}")
        segment.distanceMeters > 0.0 -> add(formatDistance(segment.distanceMeters))
    }
    if (segment.coverageSpans.any { it.type != MovementCoverageType.OBSERVED_ROUTE }) {
        add("部分路线未记录")
    }
}.joinToString(" · ")

internal fun movementModeLabel(type: MotionType): String = when (type) {
    MotionType.WALKING -> "步行"
    MotionType.RUNNING -> "跑步"
    MotionType.BICYCLE -> "骑行"
    MotionType.VEHICLE -> "乘坐交通工具"
    MotionType.UNKNOWN -> "方式待确认"
    MotionType.STILL -> "短暂停留"
}

@Composable
internal fun LifeJourneySettingsSection(
    settings: LifeTrackingSettings,
    runtimeState: LifeTrackingRuntimeState,
    locationGranted: Boolean,
    healthConnected: Boolean,
    onModeChanged: (AppTrackingMode) -> Unit,
    onPassiveChanged: (Boolean) -> Unit,
    onLocationPermissionChanged: (Boolean) -> Unit,
    onHealthPermissionChanged: (Boolean) -> Unit,
) {
    Text("记录模式", style = MaterialTheme.typography.titleMedium)
    Card(
        shape = PassportTokens.shapes.cardShape,
        colors = CardDefaults.cardColors(
            containerColor = primaryPageCardColor(),
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(PassportTokens.content.cardHorizontalPadding),
            verticalArrangement = Arrangement.spacedBy(PassportSpacing.md),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(PassportSpacing.xs)) {
                listOf(
                    AppTrackingMode.MANUAL_CHECK_IN to "手动打卡模式",
                    AppTrackingMode.LIFE_JOURNEY to "生活轨迹模式",
                ).forEach { (mode, label) ->
                    androidx.compose.material3.FilterChip(
                        selected = settings.appMode == mode,
                        onClick = { onModeChanged(mode) },
                        shape = PassportTokens.shapes.buttonShape,
                        modifier = Modifier.weight(1f),
                        label = { Text(label, maxLines = 1) },
                    )
                }
            }
            Text(
                if (settings.appMode == AppTrackingMode.LIFE_JOURNEY) {
                    lifeTrackingHeadline(runtimeState.status)
                } else "依靠 AI Passport 或手动添加轨迹",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (settings.appMode == AppTrackingMode.LIFE_JOURNEY) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("低功耗被动记录", style = MaterialTheme.typography.titleSmall)
                    Text(
                        lifeTrackingSupportingText(runtimeState.status, locationGranted, settings.retentionDays),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = settings.passiveEnabled && locationGranted, onCheckedChange = onPassiveChanged)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("系统定位权限", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (locationGranted) "已允许后台定位" else "未允许；点击开关前往授权",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = locationGranted, onCheckedChange = onLocationPermissionChanged)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("系统健康数据权限", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (healthConnected) "已允许读取活动热量；只作可信补充" else "可选；与位置权限分开授权",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = healthConnected, onCheckedChange = onHealthPermissionChanged)
            }
            }
        }
    }
}

internal fun lifeTrackingHeadline(status: LifeTrackingRuntimeStatus): String = when (status) {
    LifeTrackingRuntimeStatus.READY -> "全天低功耗记录已就绪"
    LifeTrackingRuntimeStatus.REGISTERING -> "正在恢复低功耗记录"
    LifeTrackingRuntimeStatus.LIMITED -> "生活轨迹记录能力受限"
    LifeTrackingRuntimeStatus.STALE -> "生活轨迹记录可能已中断"
    LifeTrackingRuntimeStatus.PAUSED -> "生活轨迹模式未就绪"
}

internal fun lifeTrackingSupportingText(
    status: LifeTrackingRuntimeStatus,
    locationGranted: Boolean,
    retentionDays: Int,
): String = when {
    !locationGranted -> "请先允许系统定位权限"
    status == LifeTrackingRuntimeStatus.READY -> "已开启；原始观测保留 $retentionDays 天"
    status == LifeTrackingRuntimeStatus.REGISTERING -> "正在向系统注册定位与活动识别"
    status == LifeTrackingRuntimeStatus.LIMITED -> "部分系统能力不可用；记录可能不完整"
    status == LifeTrackingRuntimeStatus.STALE -> "系统长时间未交付数据；关闭后重新开启可恢复"
    else -> "已暂停自动记录"
}

internal fun openAppLocationSettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
    )
}

private fun segmentTitle(segment: JourneySegment): String = when (segment.kind) {
    SegmentKind.STAY -> "停留"
    SegmentKind.GAP -> "轨迹缺口"
    SegmentKind.MOVEMENT -> when (segment.motionType) {
        MotionType.WALKING -> "步行"
        MotionType.RUNNING -> "跑步"
        MotionType.BICYCLE -> "骑行"
        MotionType.VEHICLE -> "乘坐交通工具"
        MotionType.STILL -> "短暂停留"
        MotionType.UNKNOWN -> "移动"
    }
}

internal fun formatDuration(millis: Long): String {
    val totalMinutes = (millis.coerceAtLeast(0L) / 60_000L)
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return when {
        hours > 0L && minutes > 0L -> String.format(Locale.getDefault(), "%d 小时 %d 分", hours, minutes)
        hours > 0L -> String.format(Locale.getDefault(), "%d 小时", hours)
        else -> String.format(Locale.getDefault(), "%d 分钟", minutes)
    }
}

internal fun formatStayDurationSeconds(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    val hours = safe / 3600L
    val minutes = (safe % 3600L) / 60L
    val remainingSeconds = safe % 60L
    return buildList {
        if (hours > 0L) add("${hours}小时")
        if (minutes > 0L || hours > 0L) add("${minutes}分钟")
        add(String.format(Locale.getDefault(), "%02d秒", remainingSeconds))
    }.joinToString(" ")
}

internal fun formatStayDurationInput(seconds: Long?): String = seconds?.coerceAtLeast(0L)?.let {
    String.format(Locale.ROOT, "%02d:%02d:%02d", it / 3600L, (it % 3600L) / 60L, it % 60L)
}.orEmpty()

internal fun formatDistance(meters: Double): String = when {
    meters >= 1000.0 -> String.format(Locale.getDefault(), "%.1f km", meters / 1000.0)
    else -> String.format(Locale.getDefault(), "%.0f m", meters.coerceAtLeast(0.0))
}

/** A context envelope is not a measured moving or stay duration. */
internal fun journeyContextText(display: JourneyDisplayEvent): String = buildList {
    add("记录跨度${formatDuration(display.elapsedMillis)}")
    if (display.isMovement) add("有定位支持${formatDuration(display.supportedMovingMillis)}")
    if (display.ignoredMillis > 0L) add("含已忽略停留${formatDuration(display.ignoredMillis)}")
    if (display.unresolvedMillis > 0L) add("部分时长未确定")
}.joinToString(" · ")

internal fun movementTimingText(segment: JourneySegment): String {
    if (segment.hasOnlyEndpointTiming()) return "时长未确定"
    val elapsed = segment.endUtcMillis - segment.startUtcMillis
    val supported = segment.spatiallySupportedMovingMillis()
    if (segment.coverageSpans.isNotEmpty() && supported < elapsed) {
        return if (supported > 0L) "已记录移动${formatDuration(supported)} · 其余时长未确定" else "时长未确定"
    }
    val approximate = segment.startBoundaryQuality == BoundaryQuality.APPROXIMATE ||
        segment.endBoundaryQuality == BoundaryQuality.APPROXIMATE
    return "${if (approximate) "约" else ""}${formatDuration(elapsed)}"
}

internal fun formatFriendlyDuration(millis: Long): String {
    val safe = millis.coerceAtLeast(0L)
    if (safe < 60_000L) return "< 1 分钟"
    return formatDuration(safe)
}

internal fun timelineModeLabel(type: MotionType): String = when (type) {
    MotionType.WALKING -> "步行"
    MotionType.RUNNING -> "跑步"
    MotionType.BICYCLE -> "骑行"
    MotionType.VEHICLE -> "乘车"
    MotionType.UNKNOWN -> "待确认"
    MotionType.STILL -> "停留"
}

internal fun timelineMovementTimingText(segment: JourneySegment): String {
    val elapsed = (segment.endUtcMillis - segment.startUtcMillis).coerceAtLeast(0L)
    val approximate = segment.hasOnlyEndpointTiming() ||
        segment.startBoundaryQuality == BoundaryQuality.APPROXIMATE ||
        segment.endBoundaryQuality == BoundaryQuality.APPROXIMATE ||
        (segment.coverageSpans.isNotEmpty() && segment.spatiallySupportedMovingMillis() < elapsed)
    return "${if (approximate) "约" else ""}${formatFriendlyDuration(elapsed)}"
}

internal fun timelineMovementLineText(segment: JourneySegment): String = buildList {
    add(timelineModeLabel(segment.motionType))
    add(timelineMovementTimingText(segment))
    val distance = maxOf(segment.distanceMeters, segment.minimumDistanceMeters)
    if (distance > 0.0) add(formatDistance(distance))
}.joinToString(" · ")

internal fun timelineDisplayMovementText(display: JourneyDisplayEvent): String {
    require(display.isMovement)
    val mode = display.sources.first().motionType
    val approximate = display.sources.any {
        it.hasOnlyEndpointTiming() ||
            it.startBoundaryQuality == BoundaryQuality.APPROXIMATE ||
            it.endBoundaryQuality == BoundaryQuality.APPROXIMATE
    }
    val distance = maxOf(
        display.recordedDistanceMeters,
        display.sources.sumOf(JourneySegment::minimumDistanceMeters),
    )
    return buildList {
        add(timelineModeLabel(mode))
        add("${if (approximate) "约" else ""}${formatFriendlyDuration(display.elapsedMillis)}")
        if (distance > 0.0) add(formatDistance(distance))
    }.joinToString(" · ")
}

internal fun movementDisplayRuns(display: JourneyDisplayEvent): List<List<JourneySegment>> {
    require(display.isMovement)
    val chronological = display.sources.sortedWith(
        compareBy<JourneySegment> { it.startUtcMillis }.thenBy { it.endUtcMillis }.thenBy { it.id },
    )
    val modes = chronological.map(JourneySegment::motionType).distinct()
    if (modes.size <= 1) return listOf(chronological)
    val runs = mutableListOf<MutableList<JourneySegment>>()
    chronological.forEach { source ->
        if (runs.lastOrNull()?.lastOrNull()?.motionType == source.motionType) {
            runs.last() += source
        } else {
            runs += mutableListOf(source)
        }
    }
    return runs
}

@Composable
internal fun TimelineRail(
    kind: TimelineRailKind,
    hasAbove: Boolean,
    hasBelow: Boolean,
    modifier: Modifier = Modifier,
) {
    @Suppress("UNUSED_VARIABLE") val unusedAbove = hasAbove
    @Suppress("UNUSED_VARIABLE") val unusedBelow = hasBelow
    when (kind) {
        TimelineRailKind.MOVEMENT -> MovementTimelineRail(
            motionType = MotionType.UNKNOWN,
            joinAbove = false,
            joinBelow = false,
            modifier = modifier,
        )
        TimelineRailKind.SIGNAL_GAP -> SignalGapTimelineRail(modifier = modifier)
        TimelineRailKind.NODE -> StayCapsuleTimelineRail(modifier = modifier)
    }
}

@Composable
internal fun StayCapsuleTimelineRail(
    modifier: Modifier = Modifier,
) {
    val capsuleColor = MaterialTheme.colorScheme.tertiary
    Canvas(modifier.width(TimelineRailTokens.railWidth).fillMaxHeight()) {
        if (size.height <= 0f) return@Canvas
        val capsuleWidth = TimelineRailTokens.stayCapsuleWidth.toPx()
        val inset = TimelineRailTokens.stayCapsuleVerticalInset.toPx()
        val top = inset.coerceAtMost(size.height / 2f)
        val bottom = (size.height - inset).coerceAtLeast(top)
        val capsuleHeight = bottom - top
        if (capsuleHeight <= 0f) return@Canvas
        val left = (size.width - capsuleWidth) / 2f
        val radius = minOf(capsuleWidth / 2f, capsuleHeight / 2f)
        drawRoundRect(
            color = capsuleColor,
            topLeft = Offset(left, top),
            size = Size(capsuleWidth, capsuleHeight),
            cornerRadius = CornerRadius(radius, radius),
        )
    }
}

@Composable
internal fun MovementTimelineRail(
    motionType: MotionType,
    joinAbove: Boolean,
    joinBelow: Boolean,
    modifier: Modifier = Modifier,
    fadeTop: Boolean = false,
) {
    val barColor = motionTypeRailColor(motionType)
    Canvas(modifier.width(TimelineRailTokens.railWidth).fillMaxHeight()) {
        if (size.height <= 0f) return@Canvas
        val barWidth = TimelineRailTokens.movementLineWidth.toPx()
        val edgeInset = TimelineRailTokens.railSegmentEdgeInset.toPx()
        val top = if (joinAbove || fadeTop) 0f else edgeInset.coerceAtMost(size.height / 2f)
        val bottom = if (joinBelow) size.height else (size.height - edgeInset).coerceAtLeast(top)
        val barHeight = bottom - top
        if (barHeight <= 0f) return@Canvas
        val left = (size.width - barWidth) / 2f
        val radius = minOf(barWidth / 2f, barHeight / 2f)
        val roundTop = !joinAbove && !fadeTop
        val roundBottom = !joinBelow
        val fadePx = if (fadeTop) {
            minOf(TimelineRailTokens.ongoingTopFadeHeight.toPx(), barHeight)
        } else {
            0f
        }
        val brush = if (fadePx > 0f) {
            val stop = (fadePx / barHeight).coerceIn(0f, 1f)
            Brush.verticalGradient(
                colorStops = arrayOf(
                    0f to barColor.copy(alpha = 0f),
                    stop to barColor,
                    1f to barColor,
                ),
                startY = top,
                endY = bottom,
            )
        } else {
            null
        }
        if (roundTop || roundBottom) {
            val topCorner = if (roundTop) CornerRadius(radius, radius) else CornerRadius.Zero
            val bottomCorner = if (roundBottom) CornerRadius(radius, radius) else CornerRadius.Zero
            val path = Path().apply {
                addRoundRect(
                    RoundRect(
                        left = left,
                        top = top,
                        right = left + barWidth,
                        bottom = bottom,
                        topLeftCornerRadius = topCorner,
                        topRightCornerRadius = topCorner,
                        bottomRightCornerRadius = bottomCorner,
                        bottomLeftCornerRadius = bottomCorner,
                    ),
                )
            }
            if (brush != null) drawPath(path = path, brush = brush) else drawPath(path = path, color = barColor)
        } else {
            if (brush != null) {
                drawRect(brush = brush, topLeft = Offset(left, top), size = Size(barWidth, barHeight))
            } else {
                drawRect(color = barColor, topLeft = Offset(left, top), size = Size(barWidth, barHeight))
            }
        }
    }
}

@Composable
internal fun SignalGapTimelineRail(
    modifier: Modifier = Modifier,
) {
    val fogColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = TimelineRailTokens.signalGapRailAlpha)
    Canvas(modifier.width(TimelineRailTokens.railWidth).fillMaxHeight()) {
        if (size.height <= 0f) return@Canvas
        val barWidth = TimelineRailTokens.movementLineWidth.toPx()
        val edgeInset = TimelineRailTokens.railSegmentEdgeInset.toPx()
        val top = edgeInset.coerceAtMost(size.height / 2f)
        val bottom = (size.height - edgeInset).coerceAtLeast(top)
        val barHeight = bottom - top
        if (barHeight <= 0f) return@Canvas
        val left = (size.width - barWidth) / 2f
        val radius = minOf(barWidth / 2f, barHeight / 2f)
        drawRoundRect(
            color = fogColor,
            topLeft = Offset(left, top),
            size = Size(barWidth, barHeight),
            cornerRadius = CornerRadius(radius, radius),
        )
    }
}

@Composable
internal fun SignalGapTimelineRow(
    gap: LifeTimelineEntry.SignalGap,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    zoneId: ZoneId = ZoneId.systemDefault(),
) {
    val durationText = formatFriendlyDuration(gap.durationMillis)
    val startClock = formatLifeJourneyClockTime(gap.startUtcMillis, zoneId)
    val endClock = formatLifeJourneyClockTime(gap.endUtcMillis, zoneId)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = PassportSpacing.minTouchTarget)
            .clickable(onClick = onClick)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "未记录路段，$startClock 至 $endClock，时长 $durationText，点按补录"
            }
            .padding(
                horizontal = PassportTokens.content.cardHorizontalPadding,
                vertical = PassportSpacing.xs,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "未记录 · $durationText · 补录",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.68f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun TimelineMovementRunsColumn(
    display: JourneyDisplayEvent,
    hasEntryAbove: Boolean,
    onRunClick: (List<JourneySegment>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val specs = resolveMovementRunSpecs(
        display = display,
        hasEntryAbove = hasEntryAbove,
    )
    Column(modifier = modifier.fillMaxWidth()) {
        specs.forEach { spec ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                MovementTimelineRail(
                    motionType = spec.motionType,
                    joinAbove = spec.joinAbove,
                    joinBelow = spec.joinBelow,
                    fadeTop = spec.fadeTop,
                )
                MovementJourneyLine(
                    segment = spec.run.first(),
                    onClick = { onRunClick(spec.run) },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = spec.rowHeight),
                    textOverride = timelineDisplayMovementText(spec.display),
                )
            }
        }
    }
}

@Composable
internal fun JourneyMovementContent(
    display: JourneyDisplayEvent,
    onRunClick: (List<JourneySegment>) -> Unit,
) {
    require(display.isMovement)
    val runs = movementDisplayRuns(display)
    if (runs.size == 1) {
        val run = runs.single()
        MovementJourneyLine(
            segment = run.first(),
            onClick = { onRunClick(run) },
            textOverride = timelineDisplayMovementText(display),
        )
    } else {
        runs.asReversed().forEach { run ->
            val runEvent = JourneyDisplayEvent(sources = run)
            MovementJourneyLine(
                segment = run.first(),
                onClick = { onRunClick(run) },
                textOverride = timelineDisplayMovementText(runEvent),
            )
        }
    }
}

private fun previewTimelineSegment(
    id: String,
    kind: SegmentKind,
    motionType: MotionType,
    startUtcMillis: Long,
    endUtcMillis: Long,
    distanceMeters: Double = 0.0,
    isOngoing: Boolean = false,
): JourneySegment = JourneySegment(
    id = id,
    startUtcMillis = startUtcMillis,
    endUtcMillis = endUtcMillis,
    kind = kind,
    motionType = motionType,
    confidence = 90,
    distanceMeters = distanceMeters,
    algorithmVersion = JOURNEY_ALGORITHM_VERSION,
    isOngoing = isOngoing,
)

private fun previewStayEdit(segment: JourneySegment, name: String): StayUserEdit = StayUserEdit(
    segmentId = segment.id,
    name = name,
    arrivalUtcMillis = segment.startUtcMillis,
    latitude = 31.2304,
    longitude = 121.4737,
    accuracyMeters = 15f,
    updatedAtUtcMillis = segment.startUtcMillis,
)

@Preview(name = "P5 Moves Timeline Rail · Light", showBackground = true, widthDp = 393, heightDp = 852)
@Preview(
    name = "P5 Moves Timeline Rail · Dark",
    showBackground = true,
    widthDp = 393,
    heightDp = 852,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun MovesTimelineRailPreview() {
    val base = 1_760_000_000_000L
    val ongoingRun = previewTimelineSegment(
        id = "p-run",
        kind = SegmentKind.MOVEMENT,
        motionType = MotionType.RUNNING,
        startUtcMillis = base + 195 * 60_000L,
        endUtcMillis = base + 210 * 60_000L,
        distanceMeters = 2_400.0,
        isOngoing = true,
    )
    val stayTop = previewTimelineSegment(
        id = "p-stay-top",
        kind = SegmentKind.STAY,
        motionType = MotionType.STILL,
        startUtcMillis = base + 140 * 60_000L,
        endUtcMillis = base + 195 * 60_000L,
    )
    val mixedWalk = previewTimelineSegment(
        id = "p-walk",
        kind = SegmentKind.MOVEMENT,
        motionType = MotionType.WALKING,
        startUtcMillis = base + 135 * 60_000L,
        endUtcMillis = base + 140 * 60_000L,
        distanceMeters = 360.0,
    )
    val mixedVehicle = previewTimelineSegment(
        id = "p-vehicle",
        kind = SegmentKind.MOVEMENT,
        motionType = MotionType.VEHICLE,
        startUtcMillis = base + 75 * 60_000L,
        endUtcMillis = base + 135 * 60_000L,
        distanceMeters = 28_400.0,
    )
    val stayMid = previewTimelineSegment(
        id = "p-stay-mid",
        kind = SegmentKind.STAY,
        motionType = MotionType.STILL,
        startUtcMillis = base + 55 * 60_000L,
        endUtcMillis = base + 75 * 60_000L,
    )
    val gap = LifeTimelineEntry.SignalGap(
        startUtcMillis = base + 35 * 60_000L,
        endUtcMillis = base + 55 * 60_000L,
    )
    val stayBottom = previewTimelineSegment(
        id = "p-stay-bottom",
        kind = SegmentKind.STAY,
        motionType = MotionType.STILL,
        startUtcMillis = base + 20 * 60_000L,
        endUtcMillis = base + 35 * 60_000L,
    )
    val bikeAndUnknown = listOf(
        previewTimelineSegment(
            id = "p-unknown",
            kind = SegmentKind.MOVEMENT,
            motionType = MotionType.UNKNOWN,
            startUtcMillis = base,
            endUtcMillis = base + 3 * 60_000L,
            distanceMeters = 180.0,
        ),
        previewTimelineSegment(
            id = "p-bike",
            kind = SegmentKind.MOVEMENT,
            motionType = MotionType.BICYCLE,
            startUtcMillis = base + 3 * 60_000L,
            endUtcMillis = base + 20 * 60_000L,
            distanceMeters = 4_100.0,
        ),
    )

    PassportTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxWidth().padding(PassportSpacing.md)) {
                TimelineMovementRunsColumn(
                    display = JourneyDisplayEvent(sources = listOf(ongoingRun)),
                    hasEntryAbove = false,
                    onRunClick = {},
                )
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    StayCapsuleTimelineRail()
                    Card(
                        shape = PassportTokens.shapes.cardShape,
                        colors = CardDefaults.cardColors(containerColor = primaryPageCardColor()),
                        modifier = Modifier.weight(1f).padding(vertical = PassportSpacing.xxs),
                    ) {
                        LifeSegmentContent(
                            segment = stayTop,
                            edit = previewStayEdit(stayTop, "滨江公园"),
                        )
                    }
                }
                TimelineMovementRunsColumn(
                    display = JourneyDisplayEvent(sources = listOf(mixedVehicle, mixedWalk)),
                    hasEntryAbove = true,
                    onRunClick = {},
                )
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    StayCapsuleTimelineRail()
                    Card(
                        shape = PassportTokens.shapes.cardShape,
                        colors = CardDefaults.cardColors(containerColor = primaryPageCardColor()),
                        modifier = Modifier.weight(1f).padding(vertical = PassportSpacing.xxs),
                    ) {
                        LifeSegmentContent(
                            segment = stayMid,
                            edit = previewStayEdit(stayMid, "咖啡馆"),
                        )
                    }
                }
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    SignalGapTimelineRail()
                    SignalGapTimelineRow(
                        gap = gap,
                        onClick = {},
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    StayCapsuleTimelineRail()
                    Card(
                        shape = PassportTokens.shapes.cardShape,
                        colors = CardDefaults.cardColors(containerColor = primaryPageCardColor()),
                        modifier = Modifier.weight(1f).padding(vertical = PassportSpacing.xxs),
                    ) {
                        LifeSegmentContent(
                            segment = stayBottom,
                            edit = previewStayEdit(stayBottom, "家"),
                        )
                    }
                }
                TimelineMovementRunsColumn(
                    display = JourneyDisplayEvent(sources = bikeAndUnknown),
                    hasEntryAbove = true,
                    onRunClick = {},
                )
            }
        }
    }
}
