package com.bugchecking.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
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
    val mergedStayKeys = mutableSetOf<String>()
    val checkInEntries = standaloneTracks.map { track ->
        val matchedStay = displayEvents.firstOrNull { event ->
            event.key !in mergedStayKeys && stayMatchesConfirmedCheckIn(event, track, effectiveEdits, regions)
        }
        if (matchedStay != null) {
            mergedStayKeys += matchedStay.key
            val trackDurationMillis = track.stayDurationSeconds?.takeIf { it > 0L }?.times(1000L) ?: 0L
            val mergedStart = if (trackDurationMillis > 0L) minOf(matchedStay.startUtcMillis, track.time) else matchedStay.startUtcMillis
            val mergedEnd = if (trackDurationMillis > 0L) maxOf(matchedStay.endUtcMillis, track.time + trackDurationMillis) else matchedStay.endUtcMillis
            LifeTimelineEntry.CheckIn(
                track = track,
                mergedStayStartUtcMillis = mergedStart,
                mergedStayDurationMillis = (mergedEnd - mergedStart).coerceAtLeast(0L),
            )
        } else {
            LifeTimelineEntry.CheckIn(track)
        }
    }
    val segmentEntries = displayEvents
        .filter { it.key !in mergedStayKeys }
        .map { event ->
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
internal fun LifeSegmentContent(segment: JourneySegment, edit: StayUserEdit? = null, display: JourneyDisplayEvent? = null) {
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
        Text("$displayedArrivalTime · $detail", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
    val dark = isSystemInDarkTheme()
    val solidColor = MaterialTheme.colorScheme.outlineVariant
    val gapLineColor = MaterialTheme.colorScheme.outline.copy(alpha = if (dark) 0.65f else 0.55f)
    Box(modifier.width(TimelineRailTokens.railWidth).fillMaxHeight()) {
        when (kind) {
            TimelineRailKind.MOVEMENT -> {
                Box(
                    Modifier.align(Alignment.Center)
                        .width(TimelineRailTokens.lineWidth)
                        .fillMaxHeight()
                        .background(solidColor),
                )
            }
            TimelineRailKind.SIGNAL_GAP -> {
                Canvas(Modifier.fillMaxWidth().fillMaxHeight()) {
                    val centerX = size.width / 2f
                    val strokePx = TimelineRailTokens.lineWidth.toPx()
                    val dashPx = TimelineRailTokens.gapDashLength.toPx()
                    val gapPx = TimelineRailTokens.gapDashGap.toPx()
                    drawLine(
                        color = gapLineColor,
                        start = Offset(centerX, 0f),
                        end = Offset(centerX, size.height),
                        strokeWidth = strokePx,
                        cap = StrokeCap.Round,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(dashPx, gapPx), 0f),
                    )
                }
            }
            TimelineRailKind.NODE -> {
                if (hasAbove) Box(
                    Modifier.align(Alignment.TopCenter)
                        .width(TimelineRailTokens.lineWidth)
                        .fillMaxHeight(0.5f)
                        .background(solidColor),
                )
                if (hasBelow) Box(
                    Modifier.align(Alignment.BottomCenter)
                        .width(TimelineRailTokens.lineWidth)
                        .fillMaxHeight(0.5f)
                        .background(solidColor),
                )
                Surface(
                    modifier = Modifier.align(Alignment.Center).size(TimelineRailTokens.nodeSize),
                    shape = PassportTokens.shapes.full,
                    color = MaterialTheme.colorScheme.tertiary,
                ) {}
            }
        }
    }
}

@Composable
internal fun SignalGapTimelineRow(
    gap: LifeTimelineEntry.SignalGap,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    zoneId: ZoneId = ZoneId.systemDefault(),
) {
    val dark = isSystemInDarkTheme()
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (dark) 0.55f else 0.50f)
    val durationText = formatFriendlyDuration(gap.durationMillis)
    val startClock = formatLifeJourneyClockTime(gap.startUtcMillis, zoneId)
    val endClock = formatLifeJourneyClockTime(gap.endUtcMillis, zoneId)
    val cornerRadiusDp = PassportTokens.shapes.fieldCornerRadius
    val strokeWidthDp = PassportTokens.borders.standard

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = PassportSpacing.minTouchTarget)
            .clip(PassportTokens.shapes.fieldShape)
            .background(Color.Transparent)
            .drawBehind {
                val strokePx = strokeWidthDp.toPx()
                val dashPx = TimelineRailTokens.placeholderDashLength.toPx()
                val gapPx = TimelineRailTokens.placeholderDashGap.toPx()
                val radiusPx = cornerRadiusDp.toPx()
                drawRoundRect(
                    color = borderColor,
                    topLeft = Offset(strokePx / 2f, strokePx / 2f),
                    size = androidx.compose.ui.geometry.Size(
                        (size.width - strokePx).coerceAtLeast(0f),
                        (size.height - strokePx).coerceAtLeast(0f),
                    ),
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                    style = Stroke(
                        width = strokePx,
                        cap = StrokeCap.Round,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(dashPx, gapPx), 0f),
                    ),
                )
            }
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
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "未记录 · $durationText",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Spacer(Modifier.width(PassportSpacing.sm))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = "补录",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
            )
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
