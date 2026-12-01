package com.bugchecking.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Route
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.style.TextOverflow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

internal sealed interface LifeTimelineEntry {
    val stableKey: String
    val timeUtcMillis: Long

    data class CheckIn(val track: TrackPoint) : LifeTimelineEntry {
        override val stableKey: String = "checkin-${track.id}"
        override val timeUtcMillis: Long = track.time
    }

    data class Segment(val segment: JourneySegment, val stayEdit: StayUserEdit? = null, val display: JourneyDisplayEvent? = null) : LifeTimelineEntry {
        override val stableKey: String = display?.key ?: "segment-${segment.id}"
        override val timeUtcMillis: Long = display?.takeIf { it.ignoredStays.isNotEmpty() }?.startUtcMillis ?: if (segment.localDate != null) segment.startUtcMillis
            else stayEdit?.arrivalUtcMillis ?: segment.startUtcMillis
    }


}

internal data class LifeTimelineDay(val date: LocalDate, val entries: List<LifeTimelineEntry>)

internal fun visibleLifeJourneySegments(
    segments: List<JourneySegment>,
    stayEdits: Map<String, StayUserEdit>,
): List<JourneySegment> {
    return segments.filter { it.kind != SegmentKind.GAP && stayEdits[it.id]?.suppressed != true }
        .sortedBy(JourneySegment::startUtcMillis)
}

internal fun composedLifeTimeline(
    tracks: List<TrackPoint>, segments: List<JourneySegment>, edits: Map<String, StayUserEdit>,
    zone: ZoneId = ZoneId.systemDefault(),
): List<LifeTimelineDay> {
    val entries = tracks.map(LifeTimelineEntry::CheckIn) + composeJourneyDisplay(segments, edits, tracks.map { it.time }, zone)
        .map { event -> LifeTimelineEntry.Segment(event.sources.first(), edits[event.sources.first().id], event) }
    return entries.groupBy { Instant.ofEpochMilli(it.timeUtcMillis).atZone(zone).toLocalDate() }
        .entries.sortedByDescending { it.key }.map { (date, rows) ->
            LifeTimelineDay(date, rows.sortedWith(compareByDescending<LifeTimelineEntry> { it.timeUtcMillis }.thenBy { it.stableKey }))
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
                if (backgroundReady) "切换到生活轨迹模式后，Been 会全天低功耗记录移动与停留；手动打卡仍然可用。"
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

@Composable
internal fun LifeSegmentContent(segment: JourneySegment, edit: StayUserEdit? = null, display: JourneyDisplayEvent? = null) {
    val title = edit?.name?.takeIf(String::isNotBlank) ?: segmentTitle(segment)
    val detail = when (segment.kind) {
        SegmentKind.STAY -> when {
            segment.isOngoing -> "停留中"
            edit?.stayDurationSeconds != null -> formatStayDurationSeconds(edit.stayDurationSeconds)
            else -> formatStayDurationSeconds((segment.endUtcMillis - segment.startUtcMillis) / 1000L)
        }
        SegmentKind.MOVEMENT -> if (segment.isOngoing) {
            "移动中 · ${formatDistance(segment.distanceMeters)}"
        } else {
            "${formatDuration(segment.endUtcMillis - segment.startUtcMillis)} · ${formatDistance(segment.distanceMeters)}"
        }
        SegmentKind.GAP -> "${formatDuration(segment.endUtcMillis - segment.startUtcMillis)} · 数据不完整"
    }
    val arrivalTime = formatLifeJourneyClockTime(
        if (segment.localDate != null) segment.startUtcMillis else edit?.arrivalUtcMillis ?: segment.startUtcMillis,
    )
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
        if (display != null && display.ignoredStays.isNotEmpty()) {
            Text(journeyContextText(display), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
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
            movementLineText(segment),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MovementModeEditorSheet(
    segment: JourneySegment,
    onDismiss: () -> Unit,
    onSelected: (MotionType) -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxWidth().padding(
                start = PassportTokens.content.cardHorizontalPadding,
                end = PassportTokens.content.cardHorizontalPadding,
                bottom = PassportSpacing.lg,
            ),
        ) {
            Text("修改出行方式", style = MaterialTheme.typography.titleLarge)
            Text(
                "${formatLifeJourneyClockTime(segment.startUtcMillis)} · " +
                    movementTimingText(segment),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = PassportSpacing.xxs, bottom = PassportSpacing.sm),
            )
            listOf(
                MotionType.WALKING,
                MotionType.RUNNING,
                MotionType.BICYCLE,
                MotionType.VEHICLE,
                MotionType.UNKNOWN,
            ).forEach { type ->
                Row(
                    Modifier.fillMaxWidth()
                        .heightIn(min = PassportSpacing.minTouchTarget)
                        .clickable { onSelected(type) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = segment.motionType == type, onClick = null)
                    Text(movementModeLabel(type), style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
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

@Composable
internal fun JourneyMovementContent(display: JourneyDisplayEvent, onSourceClick: (JourneySegment) -> Unit) {
    require(display.isMovement)
    if (display.sources.size > 1 || display.ignoredStays.isNotEmpty()) {
        val modes = display.sources.map { it.motionType }.distinct()
        val title = if (modes.size == 1) "${movementModeLabel(modes.single())}行程" else "行程"
        Text(title, style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = PassportTokens.content.cardHorizontalPadding))
        Text(journeyContextText(display), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = PassportTokens.content.cardHorizontalPadding))
    }
    display.sources.asReversed().forEach { source ->
        MovementJourneyLine(segment = source, onClick = { onSourceClick(source) })
    }
}
