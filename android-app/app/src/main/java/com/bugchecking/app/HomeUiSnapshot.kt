package com.bugchecking.app

import android.os.Build
import android.os.Looper
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

internal data class HomeUiSnapshot(
    val destinations: List<Destination>, val qrs: List<PassportQr>, val tracks: List<TrackPoint>,
    val places: List<SavedPlace>, val profile: PassportProfile, val volume: Int, val timeout: Int,
    val settings: LifeTrackingSettings, val runtime: LifeTrackingRuntimeState,
    val segments: List<JourneySegment>, val regions: Map<String, StayRegion>, val edits: Map<String, StayUserEdit>,
    val timeline: List<LifeTimelineDay>, val revision: Long, val zone: String,
    val gapFills: List<JourneyCorrection> = emptyList(),
    val overlaySegments: List<JourneySegment> = segments,
    val overlayEdits: Map<String, StayUserEdit> = edits,
    val allPlaces: List<SavedPlace> = places,
)
internal data class HomeLoadState(val snapshot: HomeUiSnapshot? = null, val loading: Boolean = true, val failed: Boolean = false)
internal class ObsoleteHomeLoad : RuntimeException()

/** Single reader with a conflated mailbox. Old loads stop between queries; they never publish. */
internal class LatestHomeLoader<T>(scope: CoroutineScope, private val read: suspend (() -> Unit) -> T, private val publish: (T) -> Unit, private val fail: (Throwable) -> Unit) {
    private val latest = AtomicLong(0)
    private val requests = Channel<Long>(Channel.CONFLATED)
    init { scope.launch(Dispatchers.IO) {
        for (generation in requests) {
            val ownerJob = currentCoroutineContext()[Job]!!
            val checkpoint: () -> Unit = { ownerJob.ensureActive(); if (generation != latest.get()) throw ObsoleteHomeLoad() }
            try { val value = read(checkpoint); checkpoint(); withContext(Dispatchers.Main.immediate) { checkpoint(); publish(value) } }
            catch (_: ObsoleteHomeLoad) { }
            catch (failure: CancellationException) { throw failure }
            catch (failure: Exception) { withContext(Dispatchers.Main.immediate) { if (generation == latest.get()) fail(failure) } }
        }
    } }
    fun request() { requests.trySend(latest.incrementAndGet()) }
}

internal fun readHomeUiSnapshot(db: PassportDb, context: android.content.Context, checkpoint: () -> Unit = {}, focus: TrackPoint? = null, previous: HomeUiSnapshot? = null): HomeUiSnapshot {
    check(Looper.myLooper() != Looper.getMainLooper()) { "Home database reads must not run on main" }
    checkpoint()
    val database = db.readableDatabase
    // One SQLite snapshot for all formal rows, edits, settings and composition. No cache truncation.
    if (Build.VERSION.SDK_INT >= 35) database.beginTransactionReadOnly() else database.beginTransactionNonExclusive()
    try {
        val repository = LifeJourneyRepository(db)
        checkpoint(); val destinations = db.destinations()
        checkpoint(); val qrs = db.qrs()
        checkpoint(); val saved = db.tracks()
        val incomingTracks = if (focus == null || saved.any { it.id == focus.id }) saved else (saved + focus).sortedByDescending { it.time }
        val tracks = previous?.tracks?.takeIf { it == incomingTracks } ?: incomingTracks
        checkpoint(); val incomingAllPlaces = db.savedPlaces(favoritesOnly = false)
        val allPlaces = previous?.allPlaces?.takeIf { it == incomingAllPlaces } ?: incomingAllPlaces
        val places = allPlaces.filter { it.favoriteTier in 1..3 }
        checkpoint(); val profile = db.profile()
        checkpoint(); val volume = db.soundVolume()
        checkpoint(); val timeout = db.screenTimeoutSeconds()
        checkpoint(); val settings = repository.settings()
        checkpoint(); val runtime = LifeTrackingCoordinator.runtimeState(context, settings)
        checkpoint(); val end = System.currentTimeMillis() + 1
        val incomingSegments = repository.segmentsBetween(end - 31L * 24 * 60 * 60 * 1000, end)
        val segments = previous?.segments?.takeIf { it == incomingSegments } ?: incomingSegments
        checkpoint(); val regions = repository.stayRegions(segments.map { it.id })
        checkpoint(); val incomingEdits = repository.stayUserEdits(segments.map { it.id })
        val edits = previous?.edits?.takeIf { it == incomingEdits } ?: incomingEdits
        checkpoint(); val incomingGapFills = repository.gapFillsBetween(end - 31L * 24 * 60 * 60 * 1000, end)
        val gapFills = previous?.gapFills?.takeIf { it == incomingGapFills } ?: incomingGapFills
        val zone = java.time.ZoneId.systemDefault()
        val sameInputs = previous != null &&
            previous.zone == zone.id &&
            previous.tracks === tracks &&
            previous.allPlaces === allPlaces &&
            previous.segments === segments &&
            previous.edits === edits &&
            previous.regions === regions &&
            previous.gapFills === gapFills
        checkpoint(); val autoMatchedEdits = if (sameInputs) emptyMap() else {
            synthesizeAutoMatchedStayEdits(segments, edits, regions, allPlaces)
        }
        val displayEdits = if (sameInputs) {
            emptyMap()
        } else if (autoMatchedEdits.isEmpty()) {
            edits
        } else {
            autoMatchedEdits + edits
        }
        checkpoint(); val materializedGapFills = if (sameInputs) emptyList() else {
            materializeGapFillSegments(segments, displayEdits, tracks, gapFills, zone, regions)
        }
        checkpoint(); val fusedManualStays = if (sameInputs) FusedManualStayBundle() else {
            materializeFusedManualStays(segments, displayEdits, tracks, zone, regions)
        }
        val overlaySegments = if (sameInputs) {
            previous!!.overlaySegments
        } else if (materializedGapFills.isEmpty() && fusedManualStays.segments.isEmpty()) {
            segments
        } else {
            segments + materializedGapFills + fusedManualStays.segments
        }
        val overlayEdits = if (sameInputs) {
            previous!!.overlayEdits
        } else if (fusedManualStays.edits.isEmpty()) {
            displayEdits
        } else {
            displayEdits + fusedManualStays.edits
        }
        checkpoint(); val timeline = if (sameInputs) {
            previous!!.timeline
        } else {
            composedLifeTimeline(tracks, segments, displayEdits, zone, regions, gapFills, materializedGapFills, fusedManualStays)
        }
        checkpoint(); val revision = db.dataRevision()
        database.setTransactionSuccessful()
        return HomeUiSnapshot(
            destinations, qrs, tracks, places, profile, volume, timeout, settings, runtime,
            segments, regions, edits, timeline, revision, zone.id, gapFills, overlaySegments, overlayEdits, allPlaces,
        )
    } finally { database.endTransaction() }
}




/** A startup read may predate the first composed request: never publish it after a newer event. */
internal suspend fun awaitStartupHomeSnapshot(
    startup: Deferred<Result<HomeUiSnapshot>>, stillCurrent: () -> Boolean,
    checkpoint: () -> Unit, freshRead: () -> HomeUiSnapshot,
): HomeUiSnapshot {
    val result = startup.await()
    checkpoint()
    val failure = result.exceptionOrNull()
    if (failure != null && failure !is ObsoleteHomeLoad) throw failure
    return if (failure == null && stillCurrent()) result.getOrThrow() else freshRead()
}
