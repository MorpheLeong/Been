package com.bugchecking.app

import android.content.res.Configuration
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private val OverlayEnterEasing = CubicBezierEasing(0f, 0f, 0f, 1f)
private val OverlayExitEasing = CubicBezierEasing(0.3f, 0f, 1f, 1f)

internal val MovementOverlayModeOptions = listOf(
    MotionType.WALKING,
    MotionType.RUNNING,
    MotionType.BICYCLE,
    MotionType.VEHICLE,
    MotionType.UNKNOWN,
)

internal sealed interface TimelineCardOverlayState {
    val segmentIds: List<String>

    data class Stay(override val segmentIds: List<String>) : TimelineCardOverlayState
    data class Movement(override val segmentIds: List<String>) : TimelineCardOverlayState
    data class SignalGap(
        val startUtcMillis: Long,
        val endUtcMillis: Long,
    ) : TimelineCardOverlayState {
        override val segmentIds: List<String> = emptyList()
    }
}

internal data class ResolvedStayOverlayPage(
    val segment: JourneySegment,
    val region: StayRegion?,
    val edit: StayUserEdit?,
)

private val ChronologicalSegmentComparator = compareBy<JourneySegment>(
    { it.startUtcMillis },
    { it.endUtcMillis },
    { it.id },
)

internal fun createStayOverlayState(entry: LifeTimelineEntry.Segment): TimelineCardOverlayState.Stay? {
    val sources = entry.display?.sources ?: listOf(entry.segment)
    val ids = sources
        .filter { it.kind == SegmentKind.STAY }
        .sortedWith(ChronologicalSegmentComparator)
        .map(JourneySegment::id)
        .distinct()
    return ids.takeIf(List<String>::isNotEmpty)?.let(TimelineCardOverlayState::Stay)
}

internal fun createMovementOverlayState(segments: List<JourneySegment>): TimelineCardOverlayState.Movement? {
    val ids = segments
        .filter { it.kind == SegmentKind.MOVEMENT }
        .sortedWith(ChronologicalSegmentComparator)
        .map(JourneySegment::id)
        .distinct()
    return ids.takeIf(List<String>::isNotEmpty)?.let(TimelineCardOverlayState::Movement)
}

internal fun resolveStayOverlayPages(
    segmentIds: List<String>,
    segments: List<JourneySegment>,
    regions: Map<String, StayRegion>,
    edits: Map<String, StayUserEdit>,
): List<ResolvedStayOverlayPage> {
    val byId = segments.associateBy(JourneySegment::id)
    return segmentIds.distinct().mapNotNull { id ->
        val segment = byId[id]?.takeIf { it.kind == SegmentKind.STAY } ?: return@mapNotNull null
        val edit = edits[id]
        if (edit?.suppressed == true) return@mapNotNull null
        ResolvedStayOverlayPage(segment = segment, region = regions[id], edit = edit)
    }.sortedWith(
        compareBy<ResolvedStayOverlayPage>(
            { it.segment.startUtcMillis },
            { it.segment.endUtcMillis },
            { it.segment.id },
        ),
    )
}

internal fun resolveMovementOverlayPages(
    segmentIds: List<String>,
    segments: List<JourneySegment>,
    edits: Map<String, StayUserEdit>,
): List<JourneySegment> {
    val byId = segments.associateBy(JourneySegment::id)
    return segmentIds.distinct().mapNotNull { id ->
        val segment = byId[id]?.takeIf { it.kind == SegmentKind.MOVEMENT } ?: return@mapNotNull null
        if (edits[id]?.suppressed == true) return@mapNotNull null
        segment
    }.sortedWith(ChronologicalSegmentComparator)
}

internal fun reconcileOverlayState(
    current: TimelineCardOverlayState?,
    segments: List<JourneySegment>,
    edits: Map<String, StayUserEdit>,
    timeline: List<LifeTimelineDay>? = null,
): TimelineCardOverlayState? {
    if (current == null) return null
    return when (current) {
        is TimelineCardOverlayState.Stay -> {
            val surviving = resolveStayOverlayPages(current.segmentIds, segments, emptyMap(), edits)
                .map { it.segment.id }
            when {
                surviving.isEmpty() -> null
                surviving == current.segmentIds -> current
                else -> TimelineCardOverlayState.Stay(surviving)
            }
        }
        is TimelineCardOverlayState.Movement -> {
            val surviving = resolveMovementOverlayPages(current.segmentIds, segments, edits)
                .map(JourneySegment::id)
            when {
                surviving.isEmpty() -> null
                surviving == current.segmentIds -> current
                else -> TimelineCardOverlayState.Movement(surviving)
            }
        }
        is TimelineCardOverlayState.SignalGap -> {
            if (timeline == null) return current
            val exists = timeline.any { day ->
                day.entries.any { entry ->
                    entry is LifeTimelineEntry.SignalGap &&
                        entry.startUtcMillis == current.startUtcMillis &&
                        entry.endUtcMillis == current.endUtcMillis
                }
            }
            if (exists) current else null
        }
    }
}

internal fun overlayStateAfterMovementCorrected(
    current: TimelineCardOverlayState?,
): TimelineCardOverlayState? {
    val movement = current as? TimelineCardOverlayState.Movement ?: return current
    return if (movement.segmentIds.size <= 1) null else movement
}

internal fun overlayStateAfterIgnoringMovement(
    current: TimelineCardOverlayState?,
    ignoredSegmentId: String,
): TimelineCardOverlayState? {
    val movement = current as? TimelineCardOverlayState.Movement ?: return current
    val remaining = movement.segmentIds.filterNot { it == ignoredSegmentId }
    return if (remaining.isEmpty()) null else TimelineCardOverlayState.Movement(remaining)
}

internal fun stayOverlayTitle(region: StayRegion?, edit: StayUserEdit?): String =
    edit?.name?.trim()?.takeIf(String::isNotBlank)
        ?: region?.placeName?.trim()?.takeIf(String::isNotBlank)
        ?: "停留"

internal fun stayOverlayAddress(edit: StayUserEdit?): String? =
    edit?.address?.trim()?.takeIf(String::isNotBlank)

internal fun formatCrossDayPrefix(
    startUtcMillis: Long,
    endUtcMillis: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val startDate = Instant.ofEpochMilli(startUtcMillis).atZone(zoneId).toLocalDate()
    val endDate = Instant.ofEpochMilli(endUtcMillis).atZone(zoneId).toLocalDate()
    val days = ChronoUnit.DAYS.between(startDate, endDate)
    return when {
        days == 0L -> ""
        days == 1L -> "次日 "
        else -> "${endDate.monthValue}/${endDate.dayOfMonth} "
    }
}

private val StayOverlayDateFormatter = DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.CHINA)

internal fun formatStayOverlayDateLabel(
    segment: JourneySegment,
    edit: StayUserEdit?,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val startUtc = if (segment.localDate != null) segment.startUtcMillis else edit?.arrivalUtcMillis ?: segment.startUtcMillis
    return Instant.ofEpochMilli(startUtc).atZone(zoneId).toLocalDate().format(StayOverlayDateFormatter)
}

internal fun formatStayOverlayStartClock(
    segment: JourneySegment,
    edit: StayUserEdit?,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val startUtc = if (segment.localDate != null) segment.startUtcMillis else edit?.arrivalUtcMillis ?: segment.startUtcMillis
    val startPrefix = if (segment.startBoundaryQuality == BoundaryQuality.APPROXIMATE) "约" else ""
    return "$startPrefix${formatLifeJourneyClockTime(startUtc, zoneId)}"
}

internal fun formatStayOverlayEndClock(
    segment: JourneySegment,
    edit: StayUserEdit?,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    if (segment.isOngoing) return "至今"
    val startUtc = if (segment.localDate != null) segment.startUtcMillis else edit?.arrivalUtcMillis ?: segment.startUtcMillis
    val customDurationMillis = edit?.stayDurationSeconds?.times(1000L)
    val endUtc = customDurationMillis?.let { startUtc + it } ?: maxOf(startUtc, segment.endUtcMillis)
    val endPrefix = if (customDurationMillis == null && segment.endBoundaryQuality == BoundaryQuality.APPROXIMATE) "约" else ""
    val dayPrefix = formatCrossDayPrefix(startUtc, endUtc, zoneId)
    return "$dayPrefix$endPrefix${formatLifeJourneyClockTime(endUtc, zoneId)}"
}

internal fun formatStayOverlayTimeRange(
    segment: JourneySegment,
    edit: StayUserEdit?,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String = "${formatStayOverlayStartClock(segment, edit, zoneId)} – ${formatStayOverlayEndClock(segment, edit, zoneId)}"

internal fun formatStayOverlayDurationValue(
    segment: JourneySegment,
    edit: StayUserEdit?,
): String {
    if (segment.isOngoing) return "停留中"
    if (segment.startUtcMillis == segment.endUtcMillis && edit?.stayDurationSeconds == null) return "—"
    val startUtc = if (segment.localDate != null) segment.startUtcMillis else edit?.arrivalUtcMillis ?: segment.startUtcMillis
    val durationMillis = edit?.stayDurationSeconds?.times(1000L)
        ?: (segment.endUtcMillis - startUtc).coerceAtLeast(0L)
    return formatFriendlyDuration(durationMillis)
}

internal fun formatStayOverlayDuration(
    segment: JourneySegment,
    edit: StayUserEdit?,
): String {
    if (segment.isOngoing) return "停留中"
    return "停留 ${formatStayOverlayDurationValue(segment, edit)}"
}

internal fun formatMovementOverlayTimeRange(
    segment: JourneySegment,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val startPrefix = if (segment.startBoundaryQuality == BoundaryQuality.APPROXIMATE) "约" else ""
    val startText = "$startPrefix${formatLifeJourneyClockTime(segment.startUtcMillis, zoneId)}"
    if (segment.isOngoing) return "$startText – 至今"
    val endPrefix = if (segment.endBoundaryQuality == BoundaryQuality.APPROXIMATE) "约" else ""
    val dayPrefix = formatCrossDayPrefix(segment.startUtcMillis, segment.endUtcMillis, zoneId)
    return "$startText – $dayPrefix$endPrefix${formatLifeJourneyClockTime(segment.endUtcMillis, zoneId)}"
}

internal fun formatMovementOverlayMeta(segment: JourneySegment): String {
    if (segment.isManualGapFill()) {
        val elapsed = (segment.endUtcMillis - segment.startUtcMillis).coerceAtLeast(0L)
        return "约${formatFriendlyDuration(elapsed)} · 手动补录"
    }
    val timingText = if (segment.isOngoing) "移动中" else timelineMovementTimingText(segment)
    val distance = maxOf(segment.distanceMeters, segment.minimumDistanceMeters)
    val distanceText = when {
        distance <= 0.0 -> null
        segment.minimumDistanceMeters > segment.distanceMeters -> "至少${formatDistance(distance)}"
        else -> formatDistance(distance)
    }
    return listOfNotNull(timingText, distanceText).joinToString(" · ")
}

internal fun formatSignalGapOverlayTimeRange(
    startUtcMillis: Long,
    endUtcMillis: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String = "${formatLifeJourneyClockTime(startUtcMillis, zoneId)} – ${formatLifeJourneyClockTime(endUtcMillis, zoneId)}"

internal fun formatSignalGapOverlayMeta(
    startUtcMillis: Long,
    endUtcMillis: Long,
): String = "未记录 · ${formatFriendlyDuration((endUtcMillis - startUtcMillis).coerceAtLeast(0L))}"

internal fun timelineOverlayScrimAlpha(apiLevel: Int): Float =
    if (apiLevel >= Build.VERSION_CODES.S) 0.36f else 0.56f

@Composable
private fun overlayCardContainerColor(): Color =
    if (isSystemInDarkTheme()) MaterialTheme.colorScheme.surfaceContainerHigh
    else MaterialTheme.colorScheme.surfaceBright

private class OverlaySessionHolder {
    var wasVisible: Boolean = false
    var sessionId: Int = 0
}

@Composable
internal fun TimelineCardOverlayLayer(
    overlayState: TimelineCardOverlayState?,
    segments: List<JourneySegment>,
    stayRegions: Map<String, StayRegion>,
    stayUserEdits: Map<String, StayUserEdit>,
    onDismiss: () -> Unit,
    onEditStay: (String) -> Unit,
    onSelectMovementMode: (JourneySegment, MotionType) -> Unit,
    onIgnoreMovement: (JourneySegment) -> Unit,
    onFillSignalGap: (Long, Long, MotionType) -> Unit = { _, _, _ -> },
    onFillSignalGapAsStay: (Long, Long) -> Unit = { _, _ -> },
    manualStayBadge: (JourneySegment) -> String? = { if (it.isManualStaySegment()) "手动补录" else null },
    modifier: Modifier = Modifier,
) {
    val visible = overlayState != null
    val sessionHolder = remember { OverlaySessionHolder() }
    if (visible && !sessionHolder.wasVisible) {
        sessionHolder.sessionId++
    }
    sessionHolder.wasVisible = visible
    val overlaySessionId = sessionHolder.sessionId

    var renderedOverlay by remember { mutableStateOf<TimelineCardOverlayState?>(null) }
    if (overlayState != null) {
        renderedOverlay = overlayState
    }

    val liveStayPages = remember(overlayState, segments, stayRegions, stayUserEdits) {
        (overlayState as? TimelineCardOverlayState.Stay)?.let {
            resolveStayOverlayPages(it.segmentIds, segments, stayRegions, stayUserEdits)
        }.orEmpty()
    }
    val liveMovementPages = remember(overlayState, segments, stayUserEdits) {
        (overlayState as? TimelineCardOverlayState.Movement)?.let {
            resolveMovementOverlayPages(it.segmentIds, segments, stayUserEdits)
        }.orEmpty()
    }
    val liveSignalGap = overlayState as? TimelineCardOverlayState.SignalGap

    var cachedStayPages by remember { mutableStateOf<List<ResolvedStayOverlayPage>>(emptyList()) }
    var cachedMovementPages by remember { mutableStateOf<List<JourneySegment>>(emptyList()) }
    var cachedSignalGap by remember { mutableStateOf<TimelineCardOverlayState.SignalGap?>(null) }
    if (liveStayPages.isNotEmpty()) cachedStayPages = liveStayPages
    if (liveMovementPages.isNotEmpty()) cachedMovementPages = liveMovementPages
    if (liveSignalGap != null) cachedSignalGap = liveSignalGap

    val displayStayPages = liveStayPages.ifEmpty { cachedStayPages }
    val displayMovementPages = liveMovementPages.ifEmpty { cachedMovementPages }
    val displaySignalGap = liveSignalGap ?: cachedSignalGap

    val scrimAlpha = timelineOverlayScrimAlpha(Build.VERSION.SDK_INT)

    Box(modifier = modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(durationMillis = 220, easing = OverlayEnterEasing)),
            exit = fadeOut(tween(durationMillis = 180, easing = OverlayExitEasing)),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = scrimAlpha))
                    .then(
                        if (visible) {
                            Modifier.pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    down.consume()
                                    var dragged = false
                                    val slop = viewConfiguration.touchSlop
                                    val pointerId = down.id
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        event.changes.forEach { it.consume() }
                                        val change = event.changes.firstOrNull { it.id == pointerId }
                                            ?: event.changes.firstOrNull()
                                            ?: break
                                        if (!change.pressed) {
                                            if (!dragged) onDismiss()
                                            break
                                        }
                                        if ((change.position - down.position).getDistance() > slop) {
                                            dragged = true
                                        }
                                    }
                                }
                            }
                        } else {
                            Modifier
                        },
                    ),
            )
        }

        AnimatedVisibility(
            visible = visible && overlayState is TimelineCardOverlayState.Stay,
            enter = fadeIn(tween(durationMillis = 220, easing = OverlayEnterEasing)) +
                scaleIn(
                    initialScale = 0.94f,
                    animationSpec = tween(durationMillis = 220, easing = OverlayEnterEasing),
                ),
            exit = fadeOut(tween(durationMillis = 160, easing = OverlayExitEasing)) +
                scaleOut(
                    targetScale = 0.96f,
                    animationSpec = tween(durationMillis = 160, easing = OverlayExitEasing),
                ),
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            if (renderedOverlay is TimelineCardOverlayState.Stay && displayStayPages.isNotEmpty()) {
                StayCardOverlayContent(
                    sessionKey = overlaySessionId,
                    pages = displayStayPages,
                    onEditStay = { stayId ->
                        if (visible) onEditStay(stayId)
                    },
                    manualStayBadge = manualStayBadge,
                )
            }
        }

        AnimatedVisibility(
            visible = visible && overlayState is TimelineCardOverlayState.Movement,
            enter = fadeIn(tween(durationMillis = 200, easing = OverlayEnterEasing)) +
                slideInVertically(
                    initialOffsetY = { it / 3 },
                    animationSpec = tween(durationMillis = 240, easing = OverlayEnterEasing),
                ),
            exit = fadeOut(tween(durationMillis = 160, easing = OverlayExitEasing)) +
                slideOutVertically(
                    targetOffsetY = { it / 3 },
                    animationSpec = tween(durationMillis = 180, easing = OverlayExitEasing),
                ),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (renderedOverlay is TimelineCardOverlayState.Movement && displayMovementPages.isNotEmpty()) {
                MovementCardOverlayContent(
                    sessionKey = overlaySessionId,
                    pages = displayMovementPages,
                    onSelectMode = { segment, mode ->
                        if (visible) onSelectMovementMode(segment, mode)
                    },
                    onIgnore = { segment ->
                        if (visible) onIgnoreMovement(segment)
                    },
                )
            }
        }

        AnimatedVisibility(
            visible = visible && overlayState is TimelineCardOverlayState.SignalGap,
            enter = fadeIn(tween(durationMillis = 200, easing = OverlayEnterEasing)) +
                slideInVertically(
                    initialOffsetY = { it / 3 },
                    animationSpec = tween(durationMillis = 240, easing = OverlayEnterEasing),
                ),
            exit = fadeOut(tween(durationMillis = 160, easing = OverlayExitEasing)) +
                slideOutVertically(
                    targetOffsetY = { it / 3 },
                    animationSpec = tween(durationMillis = 180, easing = OverlayExitEasing),
                ),
            modifier = Modifier.fillMaxSize(),
        ) {
            val gap = displaySignalGap
            if (renderedOverlay is TimelineCardOverlayState.SignalGap && gap != null) {
                SignalGapOverlayContent(
                    startUtcMillis = gap.startUtcMillis,
                    endUtcMillis = gap.endUtcMillis,
                    onSelectMode = { mode ->
                        if (visible) onFillSignalGap(gap.startUtcMillis, gap.endUtcMillis, mode)
                    },
                    onFillAsStay = {
                        if (visible) onFillSignalGapAsStay(gap.startUtcMillis, gap.endUtcMillis)
                    },
                )
            }
        }
    }
}

@Composable
private fun OverlayPagerDots(
    pageCount: Int,
    currentPage: Int,
    activeColor: Color,
    inactiveColor: Color,
    modifier: Modifier = Modifier,
) {
    if (pageCount <= 1) return
    val clampedPage = currentPage.coerceIn(0, pageCount - 1)
    Row(
        modifier = modifier.semantics {
            contentDescription = "第 ${clampedPage + 1} 段，共 $pageCount 段"
        },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(pageCount) { index ->
            val selected = index == clampedPage
            val width by animateDpAsState(
                targetValue = if (selected) 16.dp else 6.dp,
                animationSpec = tween(durationMillis = 180, easing = OverlayEnterEasing),
                label = "overlay dot width",
            )
            Box(
                modifier = Modifier
                    .width(width)
                    .height(6.dp)
                    .clip(if (selected) PassportTokens.shapes.full else CircleShape)
                    .background(if (selected) activeColor else inactiveColor),
            )
        }
    }
}

@Composable
internal fun StayCardOverlayContent(
    sessionKey: Int,
    pages: List<ResolvedStayOverlayPage>,
    onEditStay: (String) -> Unit,
    modifier: Modifier = Modifier,
    manualStayBadge: (JourneySegment) -> String? = { if (it.isManualStaySegment()) "手动补录" else null },
) {
    val pagerState = rememberPagerState(
        initialPage = 0,
        pageCount = { pages.size },
    )
    LaunchedEffect(sessionKey) {
        if (pagerState.currentPage != 0) {
            pagerState.scrollToPage(0)
        }
    }
    LaunchedEffect(pages.size) {
        if (pages.isNotEmpty() && pagerState.currentPage > pages.lastIndex) {
            pagerState.scrollToPage(pages.lastIndex)
        }
    }
    val currentPageIndex = pagerState.currentPage.coerceIn(0, (pages.size - 1).coerceAtLeast(0))

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = PassportSpacing.lg),
        contentAlignment = Alignment.Center,
    ) {
        val cardHeight = (maxHeight * 0.60f)
            .coerceIn(360.dp, 500.dp)
            .coerceAtMost((maxHeight - 120.dp).coerceAtLeast(240.dp))
        val horizontalPadding = maxOf(PassportTokens.content.cardHorizontalPadding, 28.dp)
        val verticalPadding = 28.dp
        Column(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (pages.size > 1) {
                OverlayPagerDots(
                    pageCount = pages.size,
                    currentPage = currentPageIndex,
                    activeColor = Color.White,
                    inactiveColor = Color.White.copy(alpha = 0.40f),
                )
                Spacer(Modifier.height(PassportSpacing.sm))
            }

            Surface(
                shape = PassportTokens.shapes.centeredOverlayShape,
                color = overlayCardContainerColor(),
                contentColor = MaterialTheme.colorScheme.onSurface,
                tonalElevation = 0.dp,
                shadowElevation = 8.dp,
                border = floatingControlBorder(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(cardHeight)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
            ) {
                HorizontalPager(
                    state = pagerState,
                    userScrollEnabled = pages.size > 1,
                    key = { index -> pages.getOrNull(index)?.segment?.id ?: index },
                    modifier = Modifier.fillMaxSize(),
                ) { index ->
                    val page = pages.getOrNull(index) ?: return@HorizontalPager
                    val dateLabel = formatStayOverlayDateLabel(page.segment, page.edit)
                    val title = stayOverlayTitle(page.region, page.edit)
                    val address = stayOverlayAddress(page.edit)
                    val durationValue = formatStayOverlayDurationValue(page.segment, page.edit)
                    val startClock = formatStayOverlayStartClock(page.segment, page.edit)
                    val endClock = formatStayOverlayEndClock(page.segment, page.edit)

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = (cardHeight - verticalPadding * 2).coerceAtLeast(0.dp)),
                            verticalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = dateLabel,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (page.segment.isOngoing) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(8.dp)
                                                    .clip(CircleShape)
                                                    .background(MaterialTheme.colorScheme.tertiary),
                                            )
                                            Text(
                                                text = "停留中",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    } else {
                                        val badge = manualStayBadge(page.segment)
                                        if (badge != null) {
                                            Text(
                                                text = badge,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }

                                Spacer(Modifier.height(20.dp))

                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    contentColor = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(44.dp),
                                ) {
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Default.LocationOn,
                                            contentDescription = null,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                }

                                Spacer(Modifier.height(14.dp))

                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.headlineMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )

                                if (address != null) {
                                    Spacer(Modifier.height(PassportSpacing.xs))
                                    Text(
                                        text = address,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }

                            Column(modifier = Modifier.fillMaxWidth().padding(top = PassportSpacing.lg)) {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                                )
                                Spacer(Modifier.height(20.dp))
                                Text(
                                    text = "停留时间",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(PassportSpacing.xxs))
                                Text(
                                    text = durationValue,
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(Modifier.height(PassportSpacing.md))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(PassportSpacing.md),
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(PassportSpacing.xxs),
                                    ) {
                                        Text(
                                            text = "到达",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            text = startClock,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(PassportSpacing.xxs),
                                    ) {
                                        Text(
                                            text = "离开",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            text = endClock,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(PassportSpacing.lg))

            Surface(
                onClick = {
                    pages.getOrNull(currentPageIndex)?.segment?.id?.let(onEditStay)
                },
                shape = PassportTokens.shapes.circular,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                tonalElevation = 0.dp,
                shadowElevation = PassportTokens.components.floatingFabDefaultElevation,
                border = floatingControlBorder(),
                modifier = Modifier
                    .size(56.dp)
                    .semantics { contentDescription = "编辑此停留" },
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MovementCardOverlayContent(
    sessionKey: Int,
    pages: List<JourneySegment>,
    onSelectMode: (JourneySegment, MotionType) -> Unit,
    onIgnore: (JourneySegment) -> Unit,
    modifier: Modifier = Modifier,
) {
    val pagerState = rememberPagerState(
        initialPage = 0,
        pageCount = { pages.size },
    )
    LaunchedEffect(sessionKey) {
        if (pagerState.currentPage != 0) {
            pagerState.scrollToPage(0)
        }
    }
    LaunchedEffect(pages.size) {
        if (pages.isNotEmpty() && pagerState.currentPage > pages.lastIndex) {
            pagerState.scrollToPage(pages.lastIndex)
        }
    }
    val currentPageIndex = pagerState.currentPage.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
    val dark = isSystemInDarkTheme()

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val cardMaxHeight = (maxHeight * 0.60f).coerceAtLeast(240.dp)
        Surface(
            shape = PassportTokens.shapes.bottomDrawerOverlayShape,
            color = overlayCardContainerColor(),
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 0.dp,
            shadowElevation = 8.dp,
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .heightIn(max = cardMaxHeight)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (pages.size > 1) {
                    OverlayPagerDots(
                        pageCount = pages.size,
                        currentPage = currentPageIndex,
                        activeColor = MaterialTheme.colorScheme.onSurface,
                        inactiveColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                        modifier = Modifier.padding(top = PassportSpacing.lg, bottom = PassportSpacing.xs),
                    )
                }

                HorizontalPager(
                    state = pagerState,
                    userScrollEnabled = pages.size > 1,
                    key = { index -> pages.getOrNull(index)?.id ?: index },
                    modifier = Modifier.fillMaxWidth(),
                ) { index ->
                    val segment = pages.getOrNull(index) ?: return@HorizontalPager
                    val isGapFill = segment.isManualGapFill()
                    val timeRange = formatMovementOverlayTimeRange(segment)
                    val metaText = formatMovementOverlayMeta(segment)
                    val modeOptions = if (isGapFill) ManualGapFillModeOptions else MovementOverlayModeOptions

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(
                                start = PassportTokens.content.cardHorizontalPadding,
                                end = PassportTokens.content.cardHorizontalPadding,
                                top = if (pages.size > 1) PassportSpacing.xs else 28.dp,
                                bottom = PassportSpacing.md,
                            ),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(PassportSpacing.xxs)) {
                            Text(
                                text = timeRange,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = metaText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        Spacer(Modifier.height(PassportSpacing.md))

                        MovementModeChipRow(
                            options = modeOptions,
                            selectedMode = segment.motionType,
                            dark = dark,
                            onSelectMode = { mode -> onSelectMode(segment, mode) },
                        )

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = PassportSpacing.sm),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        )

                        TextButton(
                            onClick = { onIgnore(segment) },
                            shape = PassportTokens.shapes.buttonShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = PassportSpacing.minTouchTarget),
                        ) {
                            Text(
                                text = if (isGapFill) "清除补录" else "忽略这段移动",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MovementModeChipRow(
    options: List<MotionType>,
    selectedMode: MotionType?,
    dark: Boolean,
    onSelectMode: (MotionType) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(PassportSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(PassportSpacing.xs),
    ) {
        options.forEach { mode ->
            val isSelected = selectedMode == mode
            val containerColor = when {
                isSelected -> MaterialTheme.colorScheme.primaryContainer
                dark -> MaterialTheme.colorScheme.surfaceContainerHighest
                else -> MaterialTheme.colorScheme.surfaceContainerLow
            }
            val contentColor = if (isSelected) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            }
            val border = if (isSelected) {
                null
            } else {
                BorderStroke(
                    PassportTokens.borders.standard,
                    MaterialTheme.colorScheme.outlineVariant,
                )
            }

            Surface(
                onClick = { onSelectMode(mode) },
                shape = PassportTokens.shapes.buttonShape,
                color = containerColor,
                contentColor = contentColor,
                border = border,
                modifier = Modifier
                    .heightIn(min = PassportSpacing.minTouchTarget)
                    .semantics {
                        selected = isSelected
                        role = if (selectedMode != null) Role.RadioButton else Role.Button
                    },
            ) {
                Row(
                    modifier = Modifier.padding(
                        horizontal = PassportSpacing.md,
                        vertical = PassportSpacing.sm,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(PassportSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = timelineModeLabel(mode),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

@Composable
internal fun SignalGapOverlayContent(
    startUtcMillis: Long,
    endUtcMillis: Long,
    onSelectMode: (MotionType) -> Unit,
    onFillAsStay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dark = isSystemInDarkTheme()
    val timeRange = formatSignalGapOverlayTimeRange(startUtcMillis, endUtcMillis)
    val metaText = formatSignalGapOverlayMeta(startUtcMillis, endUtcMillis)

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val cardMaxHeight = (maxHeight * 0.60f).coerceAtLeast(240.dp)
        Surface(
            shape = PassportTokens.shapes.bottomDrawerOverlayShape,
            color = overlayCardContainerColor(),
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 0.dp,
            shadowElevation = 8.dp,
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .heightIn(max = cardMaxHeight)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = PassportTokens.content.cardHorizontalPadding,
                        end = PassportTokens.content.cardHorizontalPadding,
                        top = 28.dp,
                        bottom = PassportSpacing.md,
                    ),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(PassportSpacing.xxs)) {
                    Text(
                        text = timeRange,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = metaText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Spacer(Modifier.height(PassportSpacing.md))

                Text(
                    text = "补录这段出行方式",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(PassportSpacing.xs))

                MovementModeChipRow(
                    options = ManualGapFillModeOptions,
                    selectedMode = null,
                    dark = dark,
                    onSelectMode = onSelectMode,
                )

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = PassportSpacing.sm),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                )

                TextButton(
                    onClick = onFillAsStay,
                    shape = PassportTokens.shapes.buttonShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = PassportSpacing.minTouchTarget),
                ) {
                    Text(
                        text = "补录为停留",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun previewStaySegment(
    id: String,
    startUtcMillis: Long,
    endUtcMillis: Long,
    ongoing: Boolean = false,
): JourneySegment = JourneySegment(
    id = id,
    kind = SegmentKind.STAY,
    startUtcMillis = startUtcMillis,
    endUtcMillis = endUtcMillis,
    motionType = MotionType.STILL,
    confidence = 90,
    distanceMeters = 0.0,
    algorithmVersion = 20,
    isOngoing = ongoing,
    inferenceSource = SegmentInferenceSource.ALGORITHM,
    revision = 1,
)

private fun previewMovementSegment(
    id: String,
    startUtcMillis: Long,
    endUtcMillis: Long,
    motionType: MotionType,
    distanceMeters: Double,
): JourneySegment = JourneySegment(
    id = id,
    kind = SegmentKind.MOVEMENT,
    startUtcMillis = startUtcMillis,
    endUtcMillis = endUtcMillis,
    motionType = motionType,
    confidence = 85,
    distanceMeters = distanceMeters,
    algorithmVersion = 20,
    isOngoing = false,
    inferenceSource = SegmentInferenceSource.ALGORITHM,
    revision = 1,
)

@Preview(name = "Stay Overlay · Single · Light", showBackground = true, widthDp = 393, heightDp = 852)
@Preview(
    name = "Stay Overlay · Single · Dark",
    showBackground = true,
    widthDp = 393,
    heightDp = 852,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun StayOverlaySinglePreview() {
    val seg = previewStaySegment("stay-1", 1_760_000_000_000L, 1_760_003_600_000L)
    val edit = StayUserEdit(
        segmentId = "stay-1",
        name = "示例咖啡馆",
        arrivalUtcMillis = seg.startUtcMillis,
        latitude = 31.22,
        longitude = 121.43,
        accuracyMeters = 15f,
        provider = PlaceProvider.MANUAL,
        address = "示例路 88 号",
    )
    PassportTheme {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.36f))) {
            StayCardOverlayContent(
                sessionKey = 1,
                pages = listOf(ResolvedStayOverlayPage(seg, null, edit)),
                onEditStay = {},
            )
        }
    }
}

@Preview(name = "Stay Overlay · Merged · Light", showBackground = true, widthDp = 393, heightDp = 852)
@Preview(
    name = "Stay Overlay · Merged · Dark",
    showBackground = true,
    widthDp = 393,
    heightDp = 852,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun StayOverlayMergedPreview() {
    val seg1 = previewStaySegment("stay-1", 1_760_000_000_000L, 1_760_003_600_000L)
    val seg2 = previewStaySegment("stay-2", 1_760_004_200_000L, 1_760_007_800_000L, ongoing = true)
    PassportTheme {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.36f))) {
            StayCardOverlayContent(
                sessionKey = 1,
                pages = listOf(
                    ResolvedStayOverlayPage(seg1, StayRegion("stay-1", 31.22, 121.43, 30.0, "示例广场"), null),
                    ResolvedStayOverlayPage(seg2, null, null),
                ),
                onEditStay = {},
            )
        }
    }
}

@Preview(name = "Movement Overlay · Single · Light", showBackground = true, widthDp = 393, heightDp = 852)
@Preview(
    name = "Movement Overlay · Single · Dark",
    showBackground = true,
    widthDp = 393,
    heightDp = 852,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun MovementOverlaySinglePreview() {
    val seg = previewMovementSegment("mov-single", 1_760_000_000_000L, 1_760_000_900_000L, MotionType.VEHICLE, 4_200.0)
    PassportTheme {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.36f))) {
            MovementCardOverlayContent(
                sessionKey = 1,
                pages = listOf(seg),
                onSelectMode = { _, _ -> },
                onIgnore = {},
            )
        }
    }
}

@Preview(name = "Movement Overlay · Multi · Light", showBackground = true, widthDp = 393, heightDp = 852)
@Preview(
    name = "Movement Overlay · Multi · Dark",
    showBackground = true,
    widthDp = 393,
    heightDp = 852,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun MovementOverlayMultiPreview() {
    val seg1 = previewMovementSegment("mov-1", 1_760_000_000_000L, 1_760_000_720_000L, MotionType.WALKING, 860.0)
    val seg2 = previewMovementSegment("mov-2", 1_760_000_760_000L, 1_760_001_360_000L, MotionType.UNKNOWN, 540.0)
    PassportTheme {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.36f))) {
            MovementCardOverlayContent(
                sessionKey = 1,
                pages = listOf(seg1, seg2),
                onSelectMode = { _, _ -> },
                onIgnore = {},
            )
        }
    }
}

@Preview(name = "Signal Gap Overlay · Light", showBackground = true, widthDp = 393, heightDp = 852)
@Preview(
    name = "Signal Gap Overlay · Dark",
    showBackground = true,
    widthDp = 393,
    heightDp = 852,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun SignalGapOverlayPreview() {
    PassportTheme {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.36f))) {
            SignalGapOverlayContent(
                startUtcMillis = 1_760_000_000_000L,
                endUtcMillis = 1_760_001_500_000L,
                onSelectMode = {},
                onFillAsStay = {},
            )
        }
    }
}

@Preview(name = "Movement Overlay · Merged Gap Fill · Light", showBackground = true, widthDp = 393, heightDp = 852)
@Preview(
    name = "Movement Overlay · Merged Gap Fill · Dark",
    showBackground = true,
    widthDp = 393,
    heightDp = 852,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun MovementOverlayMergedGapFillPreview() {
    val realSeg = previewMovementSegment("mov-real", 1_760_000_000_000L, 1_760_000_600_000L, MotionType.VEHICLE, 3_400.0)
    val gapFillSeg = previewMovementSegment(
        id = gapFillSegmentId(1_760_000_600_000L, 1_760_001_680_000L),
        startUtcMillis = 1_760_000_600_000L,
        endUtcMillis = 1_760_001_680_000L,
        motionType = MotionType.VEHICLE,
        distanceMeters = 0.0,
    ).copy(
        inferenceSource = SegmentInferenceSource.USER_CORRECTION,
        startBoundaryQuality = BoundaryQuality.APPROXIMATE,
        endBoundaryQuality = BoundaryQuality.APPROXIMATE,
    )
    PassportTheme {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.36f))) {
            MovementCardOverlayContent(
                sessionKey = 1,
                pages = listOf(gapFillSeg, realSeg),
                onSelectMode = { _, _ -> },
                onIgnore = {},
            )
        }
    }
}

@Preview(name = "Signal Gap Timeline Row · Light", showBackground = true, widthDp = 393)
@Preview(
    name = "Signal Gap Timeline Row · Dark",
    showBackground = true,
    widthDp = 393,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun SignalGapTimelineRowPreview() {
    PassportTheme {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .padding(horizontal = PassportSpacing.md, vertical = PassportSpacing.sm)
                .height(56.dp),
        ) {
            TimelineRail(kind = TimelineRailKind.SIGNAL_GAP, hasAbove = true, hasBelow = true)
            SignalGapTimelineRow(
                gap = LifeTimelineEntry.SignalGap(1_760_000_000_000L, 1_760_001_080_000L),
                onClick = {},
                modifier = Modifier.weight(1f),
            )
        }
    }
}
