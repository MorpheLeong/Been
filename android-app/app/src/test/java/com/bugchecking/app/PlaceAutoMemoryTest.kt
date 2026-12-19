package com.bugchecking.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class PlaceAutoMemoryTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val baseLat = 31.2304
    private val baseLon = 121.4737

    private fun latOffsetMeters(meters: Double): Double = baseLat + meters / 111_320.0

    private fun savedPlace(
        id: String,
        name: String,
        tier: Int = 0,
        lat: Double = baseLat,
        lon: Double = baseLon,
        provider: PlaceProvider = PlaceProvider.MANUAL,
        providerPlaceId: String? = null,
        canonicalUrl: String? = null,
        updatedAt: Long = 1_000L,
    ) = SavedPlace(
        id = id,
        name = name,
        favoriteTier = tier,
        provider = provider,
        providerPlaceId = providerPlaceId,
        canonicalUrl = canonicalUrl,
        latitude = lat,
        longitude = lon,
        createdAt = 1_000L,
        updatedAt = updatedAt,
    )

    private fun staySegment(
        id: String,
        startMillis: Long,
        endMillis: Long,
        lat: Double = baseLat,
        lon: Double = baseLon,
        ongoing: Boolean = false,
    ) = JourneySegment(
        id = id,
        startUtcMillis = startMillis,
        endUtcMillis = endMillis,
        kind = SegmentKind.STAY,
        motionType = MotionType.STILL,
        confidence = 95,
        distanceMeters = 0.0,
        algorithmVersion = JOURNEY_ALGORITHM_VERSION,
        inferenceSource = SegmentInferenceSource.ALGORITHM,
        simplifiedRoute = listOf(GeoPoint(lat, lon)),
        isOngoing = ongoing,
        localDate = Instant.ofEpochMilli(startMillis).atZone(zone).toLocalDate(),
        zoneId = zone.id,
    )

    @Test
    fun `planPlaceMemoryWrite ignores blank default names and invalid coordinates`() {
        assertFalse(isValidRememberedPlaceName(null))
        assertFalse(isValidRememberedPlaceName("   "))
        assertFalse(isValidRememberedPlaceName("停留"))
        assertFalse(isValidRememberedPlaceName("未命名地点"))
        assertFalse(isValidRememberedPlaceName("自动停留"))
        assertFalse(isValidRememberedPlaceName("..."))
        assertTrue(isValidRememberedPlaceName("青禾咖啡"))

        assertEquals(
            PlaceMemoryAction.Ignore,
            planPlaceMemoryWrite("停留", baseLat, baseLon, PlaceProvider.MANUAL, null, null, null, emptyList()),
        )
        assertEquals(
            PlaceMemoryAction.Ignore,
            planPlaceMemoryWrite("青禾咖啡", 0.0, 0.0, PlaceProvider.MANUAL, null, null, null, emptyList()),
        )
        assertEquals(
            PlaceMemoryAction.Ignore,
            planPlaceMemoryWrite("青禾咖啡", Double.NaN, baseLon, PlaceProvider.MANUAL, null, null, null, emptyList()),
        )
    }

    @Test
    fun `planPlaceMemoryWrite inserts new memory for different name in same building without overwriting`() {
        val shopA = savedPlace(id = "mem-a", name = "一楼咖啡馆", tier = 0, lat = baseLat, lon = baseLon)
        val action = planPlaceMemoryWrite(
            name = "二楼书店",
            latitude = latOffsetMeters(12.0),
            longitude = baseLon,
            provider = PlaceProvider.MANUAL,
            providerPlaceId = null,
            originalUrl = null,
            canonicalUrl = null,
            existingPlaces = listOf(shopA),
        )
        assertEquals(PlaceMemoryAction.Insert("二楼书店"), action)
    }

    @Test
    fun `planPlaceMemoryWrite refines auto memory and favorites conservatively while protecting favorite tier and name`() {
        val autoMem = savedPlace(id = "mem-1", name = "公司", tier = 0, lat = baseLat, lon = baseLon)
        val sameNameAction = planPlaceMemoryWrite(
            name = "公司",
            latitude = latOffsetMeters(40.0),
            longitude = baseLon,
            provider = PlaceProvider.MANUAL,
            providerPlaceId = null,
            originalUrl = null,
            canonicalUrl = null,
            existingPlaces = listOf(autoMem),
            accuracyMeters = 15f,
        )
        assertTrue(sameNameAction is PlaceMemoryAction.RefineExisting)
        val refinedAuto = sameNameAction as PlaceMemoryAction.RefineExisting
        assertEquals(autoMem, refinedAuto.existing)
        assertTrue(refinedAuto.updateNameAndMetadata)
        val autoMoved = placeDistanceMeters(baseLat, baseLon, refinedAuto.newLatitude, refinedAuto.newLongitude)
        assertEquals(8.0, autoMoved, 0.2)

        val favorite = savedPlace(
            id = "fav-1",
            name = "常去书店",
            tier = 2,
            lat = baseLat,
            lon = baseLon,
            provider = PlaceProvider.AMAP,
            providerPlaceId = "amap-123",
        )
        val favoriteByIdAction = planPlaceMemoryWrite(
            name = "书店别名",
            latitude = latOffsetMeters(30.0),
            longitude = baseLon,
            provider = PlaceProvider.AMAP,
            providerPlaceId = "amap-123",
            originalUrl = null,
            canonicalUrl = null,
            existingPlaces = listOf(favorite),
            accuracyMeters = 15f,
        )
        assertTrue(favoriteByIdAction is PlaceMemoryAction.RefineExisting)
        val refinedFav = favoriteByIdAction as PlaceMemoryAction.RefineExisting
        assertEquals(favorite, refinedFav.existing)
        assertFalse(refinedFav.updateNameAndMetadata)
        val favMoved = placeDistanceMeters(baseLat, baseLon, refinedFav.newLatitude, refinedFav.newLongitude)
        assertEquals(6.0, favMoved, 0.2)
    }

    @Test
    fun `same name distance conflict ignores punctuation differences and allows independent anchor after confirmation`() {
        val existing = savedPlace(id = "mem-cafe", name = "栗Cafe（陆家嘴店）", tier = 0, lat = baseLat, lon = baseLon)

        // Punctuation/space/dash variants beyond 100m trigger confirmation conflict.
        val conflict = findSameNameDistanceConflict(
            name = "栗 Cafe - 陆家嘴店",
            latitude = latOffsetMeters(350.0),
            longitude = baseLon,
            existingPlaces = listOf(existing),
        )
        assertNotNull(conflict)
        assertEquals(existing.id, conflict?.existingPlace?.id)
        assertTrue((conflict?.distanceMeters ?: 0.0) > 300.0)

        // Different branch suffix does not conflict.
        assertNull(
            findSameNameDistanceConflict(
                name = "栗Cafe（静安店）",
                latitude = latOffsetMeters(350.0),
                longitude = baseLon,
                existingPlaces = listOf(existing),
            ),
        )

        // Unconfirmed write beyond threshold returns ConflictSameNameFar instead of silent duplicate.
        val blocked = planPlaceMemoryWrite(
            name = "栗 Cafe - 陆家嘴店",
            latitude = latOffsetMeters(350.0),
            longitude = baseLon,
            provider = PlaceProvider.MANUAL,
            providerPlaceId = null,
            originalUrl = null,
            canonicalUrl = null,
            existingPlaces = listOf(existing),
            allowSameNameBeyondThreshold = false,
        )
        assertTrue(blocked is PlaceMemoryAction.ConflictSameNameFar)

        // After user confirms, inserts an independent anchor so both places keep their own coordinates.
        val confirmed = planPlaceMemoryWrite(
            name = "栗 Cafe - 陆家嘴店",
            latitude = latOffsetMeters(350.0),
            longitude = baseLon,
            provider = PlaceProvider.MANUAL,
            providerPlaceId = null,
            originalUrl = null,
            canonicalUrl = null,
            existingPlaces = listOf(existing),
            allowSameNameBeyondThreshold = true,
        )
        assertEquals(PlaceMemoryAction.Insert("栗 Cafe - 陆家嘴店"), confirmed)

        // Once both anchors exist, a new stay within 100m of the second anchor refines it without conflict.
        val secondAnchor = savedPlace(id = "mem-cafe-2", name = "栗 Cafe - 陆家嘴店", tier = 0, lat = latOffsetMeters(350.0), lon = baseLon)
        assertNull(
            findSameNameDistanceConflict(
                name = "栗Cafe（陆家嘴店）",
                latitude = latOffsetMeters(375.0),
                longitude = baseLon,
                existingPlaces = listOf(existing, secondAnchor),
            ),
        )
    }

    @Test
    fun `refineAnchorCoordinate gates coarse accuracy ignores sub 5m jitter and clamps max step`() {
        // Coarse sample (> 65m accuracy) is rejected.
        val coarse = refineAnchorCoordinate(baseLat, baseLon, latOffsetMeters(50.0), baseLon, sampleAccuracyMeters = 80f)
        assertEquals(baseLat, coarse.first, 1e-9)
        assertEquals(baseLon, coarse.second, 1e-9)

        // Sub-5m jitter does not move anchor.
        val jitter = refineAnchorCoordinate(baseLat, baseLon, latOffsetMeters(4.0), baseLon, sampleAccuracyMeters = 10f)
        assertEquals(baseLat, jitter.first, 1e-9)

        // Large 90m offset with high accuracy is clamped to <= 15m single step.
        val clamped = refineAnchorCoordinate(baseLat, baseLon, latOffsetMeters(90.0), baseLon, sampleAccuracyMeters = 12f)
        val clampedMoved = placeDistanceMeters(baseLat, baseLon, clamped.first, clamped.second)
        assertEquals(ANCHOR_REFINE_MAX_STEP_METERS, clampedMoved, 0.2)

        // Repeated accurate stays converge smoothly toward true center without overshooting.
        var curLat = baseLat
        var curLon = baseLon
        val trueLat = latOffsetMeters(40.0)
        repeat(8) {
            val next = refineAnchorCoordinate(curLat, curLon, trueLat, baseLon, sampleAccuracyMeters = 15f)
            curLat = next.first
            curLon = next.second
        }
        val remainingError = placeDistanceMeters(curLat, curLon, trueLat, baseLon)
        assertTrue("Expected remaining error < 10m, got $remainingError", remainingError < 10.0)
    }

    @Test
    fun `findAutoCompletedPlaceForStay matches within 100m and rejects out of range or high error region`() {
        val home = savedPlace(id = "mem-home", name = "家", tier = 0, lat = baseLat, lon = baseLon)

        val matched = findAutoCompletedPlaceForStay(
            latitude = latOffsetMeters(65.0),
            longitude = baseLon,
            regionRadiusMeters = 30.0,
            places = listOf(home),
        )
        assertEquals("家", matched?.name)

        val tooFar = findAutoCompletedPlaceForStay(
            latitude = latOffsetMeters(120.0),
            longitude = baseLon,
            regionRadiusMeters = 20.0,
            places = listOf(home),
        )
        assertNull(tooFar)

        val highErrorRegion = findAutoCompletedPlaceForStay(
            latitude = latOffsetMeters(15.0),
            longitude = baseLon,
            regionRadiusMeters = 125.0,
            places = listOf(home),
        )
        assertNull(highErrorRegion)
    }

    @Test
    fun `findAutoCompletedPlaceForStay prioritizes favorite over auto memory`() {
        val autoNear = savedPlace(id = "mem-1", name = "临时标注", tier = 0, lat = latOffsetMeters(10.0), lon = baseLon)
        val favSlightlyFarther = savedPlace(id = "fav-1", name = "星标咖啡馆", tier = 1, lat = latOffsetMeters(45.0), lon = baseLon)

        val matched = findAutoCompletedPlaceForStay(
            latitude = baseLat,
            longitude = baseLon,
            regionRadiusMeters = 25.0,
            places = listOf(autoNear, favSlightlyFarther),
        )
        assertEquals("星标咖啡馆", matched?.name)
    }

    @Test
    fun `findAutoCompletedPlaceForStay stays conservative on ambiguous same building shops`() {
        val shopA = savedPlace(id = "mem-a", name = "A店", tier = 0, lat = latOffsetMeters(15.0), lon = baseLon)
        val shopB = savedPlace(id = "mem-b", name = "B店", tier = 0, lat = latOffsetMeters(28.0), lon = baseLon)
        val shopC = savedPlace(id = "mem-c", name = "C店", tier = 0, lat = latOffsetMeters(65.0), lon = baseLon)

        // Difference 13m (< 20m) between distinct names -> refuse auto-completion.
        assertNull(
            findAutoCompletedPlaceForStay(
                latitude = baseLat,
                longitude = baseLon,
                regionRadiusMeters = 20.0,
                places = listOf(shopA, shopB),
            ),
        )

        // Difference 50m (>= 20m) -> unambiguously choose nearer shopA.
        assertEquals(
            "A店",
            findAutoCompletedPlaceForStay(
                latitude = baseLat,
                longitude = baseLon,
                regionRadiusMeters = 20.0,
                places = listOf(shopA, shopC),
            )?.name,
        )
    }

    @Test
    fun `synthesizeAutoMatchedStayEdits populates unnamed stays only and keeps favorites library clean`() {
        val dayStart = LocalDate.of(2026, 12, 18).atStartOfDay(zone).toInstant().toEpochMilli()
        val unnamedStay = staySegment("stay-unnamed", dayStart + 8 * 3600_000L, dayStart + 9 * 3600_000L)
        val namedStay = staySegment("stay-named", dayStart + 10 * 3600_000L, dayStart + 11 * 3600_000L)
        val suppressedStay = staySegment("stay-suppressed", dayStart + 12 * 3600_000L, dayStart + 13 * 3600_000L)

        val regions = mapOf(
            unnamedStay.id to StayRegion(unnamedStay.id, latOffsetMeters(20.0), baseLon, 25.0),
            namedStay.id to StayRegion(namedStay.id, latOffsetMeters(20.0), baseLon, 25.0),
            suppressedStay.id to StayRegion(suppressedStay.id, latOffsetMeters(20.0), baseLon, 25.0),
        )
        val explicitEdits = mapOf(
            namedStay.id to StayUserEdit(
                segmentId = namedStay.id,
                name = "临时会议室",
                arrivalUtcMillis = namedStay.startUtcMillis,
                latitude = baseLat,
                longitude = baseLon,
                accuracyMeters = 20f,
            ),
            suppressedStay.id to StayUserEdit(
                segmentId = suppressedStay.id,
                name = "停留",
                arrivalUtcMillis = suppressedStay.startUtcMillis,
                latitude = baseLat,
                longitude = baseLon,
                accuracyMeters = 20f,
                suppressed = true,
            ),
        )
        val allPlaces = listOf(
            savedPlace(id = "mem-office", name = "工作室", tier = 0, lat = baseLat, lon = baseLon),
            savedPlace(id = "fav-cafe", name = "收藏咖啡", tier = 2, lat = latOffsetMeters(500.0), lon = baseLon),
        )

        val autoEdits = synthesizeAutoMatchedStayEdits(
            segments = listOf(unnamedStay, namedStay, suppressedStay),
            explicitEdits = explicitEdits,
            regions = regions,
            allPlaces = allPlaces,
        )

        assertEquals(setOf(unnamedStay.id), autoEdits.keys)
        val synthesized = autoEdits[unnamedStay.id]
        assertNotNull(synthesized)
        assertEquals("工作室", synthesized?.name)
        assertNull(synthesized?.stayDurationSeconds)

        // Presentation edits merge keeps explicit edits and suppression authoritative.
        val displayEdits = autoEdits + explicitEdits
        val timeline = composedLifeTimeline(
            tracks = emptyList(),
            segments = listOf(unnamedStay, namedStay, suppressedStay),
            edits = displayEdits,
            zone = zone,
            regions = regions,
        )
        val segmentEntries = timeline.single().entries.filterIsInstance<LifeTimelineEntry.Segment>()
        assertEquals(2, segmentEntries.size)
        assertEquals(setOf("工作室", "临时会议室"), segmentEntries.mapNotNull { it.display?.displayPlaceName }.toSet())

        // Tier 0 auto-remembered places never appear in the favorites place library (tiers 1..3).
        val visibleInLibrary = filterSavedPlaces(allPlaces, setOf(1, 2, 3), "")
        assertEquals(listOf("fav-cafe"), visibleInLibrary.map(SavedPlace::id))
    }

    @Test
    fun `shouldApplyReconciledPlaceMatch refuses tier 0 auto memory so renaming favorite track never drops star`() {
        val favoriteTrack = TrackPoint(
            id = 42L,
            requestId = "req-42",
            destinationId = null,
            name = "重命名后的咖啡店",
            lat = baseLat,
            lon = baseLon,
            time = 10_000L,
            accuracy = 15f,
            favoriteTier = 2,
            savedPlaceId = "fav-orig",
        )
        val autoMemory = savedPlace(id = "mem-new", name = "重命名后的咖啡店", tier = 0, lat = baseLat, lon = baseLon)
        val activeFavorite = savedPlace(id = "fav-2", name = "重命名后的咖啡店", tier = 3, lat = baseLat, lon = baseLon)

        assertFalse(
            shouldApplyReconciledPlaceMatch(
                favoriteTrack,
                SavedPlaceMatch(autoMemory, PlaceMatchConfidence.NAME_AND_DISTANCE),
            ),
        )
        assertTrue(
            shouldApplyReconciledPlaceMatch(
                favoriteTrack,
                SavedPlaceMatch(activeFavorite, PlaceMatchConfidence.NAME_AND_DISTANCE),
            ),
        )
    }

    @Test
    fun `resolveEpisodeSharedStayEdit shares place name across days without bleeding slice duration or creating fake gap`() {
        val day1Start = LocalDate.of(2026, 12, 13).atTime(20, 58, 42).atZone(zone).toInstant().toEpochMilli()
        val day2Start = LocalDate.of(2026, 12, 14).atStartOfDay(zone).toInstant().toEpochMilli()
        val day2StayEnd = LocalDate.of(2026, 12, 14).atTime(15, 50, 37).atZone(zone).toInstant().toEpochMilli()
        val day2MoveEnd = LocalDate.of(2026, 12, 14).atTime(16, 1, 54).atZone(zone).toInstant().toEpochMilli()

        val day1Slice = staySegment("stay-ep:2026-12-13", day1Start, day2Start).copy(episodeId = "stay-ep")
        val day2Slice = staySegment("stay-ep:2026-12-14", day2Start, day2StayEnd).copy(episodeId = "stay-ep")
        val day2Move = JourneySegment(
            id = "move-after-stay",
            startUtcMillis = day2StayEnd,
            endUtcMillis = day2MoveEnd,
            kind = SegmentKind.MOVEMENT,
            motionType = MotionType.WALKING,
            confidence = 90,
            distanceMeters = 520.0,
            algorithmVersion = JOURNEY_ALGORITHM_VERSION,
            inferenceSource = SegmentInferenceSource.ALGORITHM,
            simplifiedRoute = listOf(GeoPoint(baseLat, baseLon), GeoPoint(latOffsetMeters(500.0), baseLon)),
            localDate = LocalDate.of(2026, 12, 14),
            zoneId = zone.id,
        )

        // Simulate legacy polluted stay_episode_edit carrying day-1's 3h01m slice duration.
        val pollutedSharedEdit = StayUserEdit(
            segmentId = "stay-ep",
            name = "家",
            arrivalUtcMillis = day1Start,
            latitude = baseLat,
            longitude = baseLon,
            accuracyMeters = 15f,
            stayDurationSeconds = (day2Start - day1Start) / 1000L,
        )

        val resolvedDay2Edit = resolveEpisodeSharedStayEdit(
            segmentId = day2Slice.id,
            segmentStartUtcMillis = day2Slice.startUtcMillis,
            sharedEpisodeEdit = pollutedSharedEdit,
            directSliceEdit = null,
        )
        assertEquals("家", resolvedDay2Edit.name)
        assertEquals(day2Start, resolvedDay2Edit.arrivalUtcMillis)
        assertNull(resolvedDay2Edit.stayDurationSeconds)

        val edits = mapOf(
            day1Slice.id to pollutedSharedEdit.copy(segmentId = day1Slice.id),
            day2Slice.id to resolvedDay2Edit,
        )
        val timeline = composedLifeTimeline(
            tracks = emptyList(),
            segments = listOf(day1Slice, day2Slice, day2Move),
            edits = edits,
            zone = zone,
        )
        val day2Entries = timeline.first { it.date == LocalDate.of(2026, 12, 14) }.entries
        val day2Gaps = day2Entries.filterIsInstance<LifeTimelineEntry.SignalGap>()
        assertTrue("Expected no fake signal gap on day 2, got $day2Gaps", day2Gaps.isEmpty())

        val day2StayEntry = day2Entries.filterIsInstance<LifeTimelineEntry.Segment>()
            .single { it.segment.kind == SegmentKind.STAY }
        assertEquals("家", day2StayEntry.display?.displayPlaceName)
        assertEquals(
            day2StayEnd - day2Start,
            resolveStayDisplayDurationMillis(day2StayEntry.segment, day2StayEntry.stayEdit, day2StayEntry.display),
        )
    }
}
