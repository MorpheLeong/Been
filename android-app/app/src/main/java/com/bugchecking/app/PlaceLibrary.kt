package com.bugchecking.app

import java.net.URI
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class SavedPlace(
    val id: String,
    val name: String,
    val favoriteTier: Int,
    val provider: PlaceProvider,
    val providerPlaceId: String? = null,
    val originalUrl: String? = null,
    val canonicalUrl: String? = null,
    val latitude: Double,
    val longitude: Double,
    val createdAt: Long,
    val updatedAt: Long,
    val visitCount: Int = 0,
    val lastVisitedAt: Long? = null,
) {
    init { require(favoriteTier in 0..3) }
}

enum class PlaceMatchConfidence { EXACT_IDENTIFIER, NAME_AND_DISTANCE }

data class SavedPlaceMatch(
    val place: SavedPlace,
    val confidence: PlaceMatchConfidence,
)

internal fun normalizePlaceName(value: String): String = value
    .trim()
    .lowercase(Locale.ROOT)
    .filter(Char::isLetterOrDigit)

internal fun normalizePlaceUrl(value: String?): String? {
    val raw = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return runCatching {
        val uri = URI(raw)
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return@runCatching raw
        val host = uri.host?.lowercase(Locale.ROOT) ?: return@runCatching raw
        val path = uri.rawPath.orEmpty().removeSuffix("/")
        URI(scheme, uri.userInfo, host, uri.port, path.ifEmpty { null }, uri.rawQuery, null).toASCIIString()
    }.getOrDefault(raw)
}

internal fun placeDistanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val latDelta = (lat2 - lat1) * PI / 180.0
    val lonDelta = (lon2 - lon1) * PI / 180.0
    val first = lat1 * PI / 180.0
    val second = lat2 * PI / 180.0
    val a = sin(latDelta / 2) * sin(latDelta / 2) +
        cos(first) * cos(second) * sin(lonDelta / 2) * sin(lonDelta / 2)
    return 6_371_000.0 * 2 * atan2(sqrt(a), sqrt(1 - a))
}

/**
 * Stable provider identifiers and canonical URLs win. Name matching is only accepted when the
 * normalized name is identical, the visit is close to the saved anchor, and exactly one place
 * qualifies. This deliberately refuses ambiguous same-building matches.
 */
internal fun findSavedPlaceMatch(track: TrackPoint, places: List<SavedPlace>): SavedPlaceMatch? {
    val providerPlaceId = track.placeId?.trim()?.takeIf(String::isNotEmpty)
    if (providerPlaceId != null) {
        places.firstOrNull {
            it.provider == track.provider && it.providerPlaceId == providerPlaceId
        }?.let { return SavedPlaceMatch(it, PlaceMatchConfidence.EXACT_IDENTIFIER) }
    }

    val urls = sequenceOf(track.canonicalUrl, track.originalUrl)
        .mapNotNull(::normalizePlaceUrl)
        .toSet()
    if (urls.isNotEmpty()) {
        places.firstOrNull { place ->
            sequenceOf(place.canonicalUrl, place.originalUrl)
                .mapNotNull(::normalizePlaceUrl)
                .any(urls::contains)
        }?.let { return SavedPlaceMatch(it, PlaceMatchConfidence.EXACT_IDENTIFIER) }
    }

    val normalizedName = normalizePlaceName(track.name)
    if (normalizedName.isEmpty()) return null
    val distanceLimit = (track.accuracy.toDouble() * 1.5).coerceIn(60.0, 150.0)
    val candidates = places.filter {
        normalizePlaceName(it.name) == normalizedName &&
            placeDistanceMeters(track.lat, track.lon, it.latitude, it.longitude) <= distanceLimit
    }
    return candidates.singleOrNull()?.let {
        SavedPlaceMatch(it, PlaceMatchConfidence.NAME_AND_DISTANCE)
    }
}

internal fun shouldApplyReconciledPlaceMatch(
    track: TrackPoint,
    match: SavedPlaceMatch,
): Boolean {
    if (match.place.favoriteTier !in 1..3) return false
    if (track.favoriteTier > 0 && match.place.favoriteTier == 0) return false
    return true
}

internal fun savedPlaceLinksForUnlinkedTracks(
    tracks: List<TrackPoint>,
    places: List<SavedPlace>,
): Map<Long, String> = tracks.asSequence()
    .filter { it.savedPlaceId == null }
    .mapNotNull { track ->
        findSavedPlaceMatch(track, places)?.place?.id?.let { placeId -> track.id to placeId }
    }
    .toMap()

internal const val AUTO_PLACE_MATCH_RADIUS_METERS = 100.0
internal const val AUTO_PLACE_AMBIGUITY_MARGIN_METERS = 20.0
internal const val AUTO_PLACE_MAX_REGION_RADIUS_METERS = 100.0
internal const val ANCHOR_REFINE_MAX_ACCURACY_METERS = 65.0f
internal const val ANCHOR_REFINE_MIN_MOVE_METERS = 5.0
internal const val ANCHOR_REFINE_MAX_STEP_METERS = 15.0

private val IGNORED_AUTO_MEMORY_PLACE_NAMES = setOf("停留", "未命名地点", "自动停留")

internal fun isValidRememberedPlaceName(name: String?): Boolean {
    val trimmed = name?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed in IGNORED_AUTO_MEMORY_PLACE_NAMES) return false
    return normalizePlaceName(trimmed).isNotEmpty()
}

internal fun isValidPlaceCoordinate(latitude: Double, longitude: Double): Boolean =
    latitude.isFinite() &&
        longitude.isFinite() &&
        latitude in -90.0..90.0 &&
        longitude in -180.0..180.0 &&
        (latitude != 0.0 || longitude != 0.0)

internal data class PlaceNameDistanceConflict(
    val existingPlace: SavedPlace,
    val distanceMeters: Double,
)

/**
 * Checks whether [name] matches an already-stored place (ignoring spaces, parentheses, hyphens,
 * dashes and other punctuation via [normalizePlaceName]) while sitting beyond the 100m match
 * radius of every stored anchor bearing that name.
 */
internal fun findSameNameDistanceConflict(
    name: String?,
    latitude: Double,
    longitude: Double,
    existingPlaces: List<SavedPlace>,
    ignorePlaceId: String? = null,
): PlaceNameDistanceConflict? {
    if (!isValidRememberedPlaceName(name) || !isValidPlaceCoordinate(latitude, longitude)) return null
    val normalizedName = normalizePlaceName(name!!)
    val sameNameWithDistance = existingPlaces.asSequence()
        .filter { it.id != ignorePlaceId && normalizePlaceName(it.name) == normalizedName && isValidPlaceCoordinate(it.latitude, it.longitude) }
        .map { it to placeDistanceMeters(latitude, longitude, it.latitude, it.longitude) }
        .toList()
    if (sameNameWithDistance.isEmpty()) return null
    if (sameNameWithDistance.any { it.second <= AUTO_PLACE_MATCH_RADIUS_METERS }) return null
    val nearest = sameNameWithDistance.minWith(
        compareBy<Pair<SavedPlace, Double>> { it.second }
            .thenByDescending { it.first.favoriteTier }
            .thenByDescending { it.first.updatedAt },
    )
    return PlaceNameDistanceConflict(existingPlace = nearest.first, distanceMeters = nearest.second)
}

/**
 * Conservative damped anchor coordinate refinement shared by both auto-remembered places
 * (`favorite_tier = 0`) and explicit favorites (`favorite_tier = 1..3`).
 * Rejects coarse samples (> 65m accuracy), ignores sub-5m jitter, and clamps any single update
 * step to at most 15m so occasional drift never drags the anchor away.
 */
internal fun refineAnchorCoordinate(
    currentLat: Double,
    currentLon: Double,
    sampleLat: Double,
    sampleLon: Double,
    sampleAccuracyMeters: Float,
): Pair<Double, Double> {
    if (!isValidPlaceCoordinate(currentLat, currentLon) || !isValidPlaceCoordinate(sampleLat, sampleLon)) {
        return currentLat to currentLon
    }
    val distance = placeDistanceMeters(currentLat, currentLon, sampleLat, sampleLon)
    if (!distance.isFinite() || distance <= ANCHOR_REFINE_MIN_MOVE_METERS || distance > AUTO_PLACE_MATCH_RADIUS_METERS) {
        return currentLat to currentLon
    }
    if (sampleAccuracyMeters.isFinite() && sampleAccuracyMeters > ANCHOR_REFINE_MAX_ACCURACY_METERS) {
        return currentLat to currentLon
    }
    val alpha = when {
        sampleAccuracyMeters.isFinite() && sampleAccuracyMeters > 0f && sampleAccuracyMeters <= 20.0f -> 0.20
        sampleAccuracyMeters.isFinite() && sampleAccuracyMeters > 20.0f && sampleAccuracyMeters <= 40.0f -> 0.12
        else -> 0.08
    }
    val step = minOf(distance * alpha, ANCHOR_REFINE_MAX_STEP_METERS)
    val ratio = (step / distance).coerceIn(0.0, 1.0)
    return (currentLat + (sampleLat - currentLat) * ratio) to (currentLon + (sampleLon - currentLon) * ratio)
}

internal sealed interface PlaceMemoryAction {
    data class Insert(val name: String) : PlaceMemoryAction
    data class RefineExisting(
        val existing: SavedPlace,
        val updateNameAndMetadata: Boolean,
        val newLatitude: Double,
        val newLongitude: Double,
    ) : PlaceMemoryAction
    data class ConflictSameNameFar(
        val existing: SavedPlace,
        val distanceMeters: Double,
    ) : PlaceMemoryAction
    data object Ignore : PlaceMemoryAction
}

internal fun planPlaceMemoryWrite(
    name: String?,
    latitude: Double,
    longitude: Double,
    provider: PlaceProvider,
    providerPlaceId: String?,
    originalUrl: String?,
    canonicalUrl: String?,
    existingPlaces: List<SavedPlace>,
    accuracyMeters: Float = 0f,
    allowSameNameBeyondThreshold: Boolean = false,
): PlaceMemoryAction {
    if (!isValidRememberedPlaceName(name) || !isValidPlaceCoordinate(latitude, longitude)) {
        return PlaceMemoryAction.Ignore
    }
    val cleanName = name!!.trim()
    val cleanProviderPlaceId = providerPlaceId?.trim()?.takeIf(String::isNotEmpty)
    if (cleanProviderPlaceId != null) {
        existingPlaces.firstOrNull {
            it.provider == provider && it.providerPlaceId == cleanProviderPlaceId
        }?.let { existing ->
            val (refinedLat, refinedLon) = refineAnchorCoordinate(
                existing.latitude, existing.longitude, latitude, longitude, accuracyMeters,
            )
            return PlaceMemoryAction.RefineExisting(
                existing = existing,
                updateNameAndMetadata = existing.favoriteTier == 0,
                newLatitude = refinedLat,
                newLongitude = refinedLon,
            )
        }
    }

    val urls = sequenceOf(canonicalUrl, originalUrl)
        .mapNotNull(::normalizePlaceUrl)
        .toSet()
    if (urls.isNotEmpty()) {
        existingPlaces.firstOrNull { place ->
            sequenceOf(place.canonicalUrl, place.originalUrl)
                .mapNotNull(::normalizePlaceUrl)
                .any(urls::contains)
        }?.let { existing ->
            val (refinedLat, refinedLon) = refineAnchorCoordinate(
                existing.latitude, existing.longitude, latitude, longitude, accuracyMeters,
            )
            return PlaceMemoryAction.RefineExisting(
                existing = existing,
                updateNameAndMetadata = existing.favoriteTier == 0,
                newLatitude = refinedLat,
                newLongitude = refinedLon,
            )
        }
    }

    val normalizedName = normalizePlaceName(cleanName)
    val sameNameWithDistance = existingPlaces.asSequence()
        .filter { normalizePlaceName(it.name) == normalizedName && isValidPlaceCoordinate(it.latitude, it.longitude) }
        .map { it to placeDistanceMeters(latitude, longitude, it.latitude, it.longitude) }
        .toList()

    val sameNameNearby = sameNameWithDistance.asSequence()
        .filter { it.second <= AUTO_PLACE_MATCH_RADIUS_METERS }
        .sortedWith(
            compareByDescending<Pair<SavedPlace, Double>> { it.first.favoriteTier > 0 }
                .thenBy { it.second }
                .thenByDescending { it.first.updatedAt },
        )
        .firstOrNull()
        ?.first
    if (sameNameNearby != null) {
        val (refinedLat, refinedLon) = refineAnchorCoordinate(
            sameNameNearby.latitude, sameNameNearby.longitude, latitude, longitude, accuracyMeters,
        )
        return PlaceMemoryAction.RefineExisting(
            existing = sameNameNearby,
            updateNameAndMetadata = sameNameNearby.favoriteTier == 0,
            newLatitude = refinedLat,
            newLongitude = refinedLon,
        )
    }

    if (sameNameWithDistance.isNotEmpty() && !allowSameNameBeyondThreshold) {
        val nearestFar = sameNameWithDistance.minWith(
            compareBy<Pair<SavedPlace, Double>> { it.second }
                .thenByDescending { it.first.favoriteTier }
                .thenByDescending { it.first.updatedAt },
        )
        return PlaceMemoryAction.ConflictSameNameFar(
            existing = nearestFar.first,
            distanceMeters = nearestFar.second,
        )
    }

    return PlaceMemoryAction.Insert(cleanName)
}

internal fun findAutoCompletedPlaceForStay(
    latitude: Double,
    longitude: Double,
    regionRadiusMeters: Double?,
    places: List<SavedPlace>,
): SavedPlace? {
    if (!isValidPlaceCoordinate(latitude, longitude)) return null
    if (regionRadiusMeters != null && (!regionRadiusMeters.isFinite() || regionRadiusMeters > AUTO_PLACE_MAX_REGION_RADIUS_METERS)) {
        return null
    }
    val nearby = places.asSequence()
        .filter { isValidRememberedPlaceName(it.name) && isValidPlaceCoordinate(it.latitude, it.longitude) }
        .map { it to placeDistanceMeters(latitude, longitude, it.latitude, it.longitude) }
        .filter { it.second <= AUTO_PLACE_MATCH_RADIUS_METERS }
        .toList()
    if (nearby.isEmpty()) return null

    val favorites = nearby.filter { it.first.favoriteTier in 1..3 }
    val pool = if (favorites.isNotEmpty()) favorites else nearby
    val sorted = pool.sortedWith(
        compareBy<Pair<SavedPlace, Double>> { it.second }
            .thenByDescending { it.first.updatedAt }
            .thenBy { it.first.id },
    )
    val best = sorted.first()
    val bestNormalizedName = normalizePlaceName(best.first.name)
    val nearestConflict = sorted.firstOrNull { normalizePlaceName(it.first.name) != bestNormalizedName }
    if (nearestConflict != null && (nearestConflict.second - best.second) < AUTO_PLACE_AMBIGUITY_MARGIN_METERS) {
        return null
    }
    return best.first
}

internal fun synthesizeAutoMatchedStayEdits(
    segments: List<JourneySegment>,
    explicitEdits: Map<String, StayUserEdit>,
    regions: Map<String, StayRegion>,
    allPlaces: List<SavedPlace>,
): Map<String, StayUserEdit> {
    if (segments.isEmpty() || allPlaces.isEmpty()) return emptyMap()
    return buildMap {
        for (segment in segments) {
            if (segment.kind != SegmentKind.STAY) continue
            val explicit = explicitEdits[segment.id]
            if (explicit != null && (explicit.suppressed || isValidRememberedPlaceName(explicit.name))) {
                continue
            }
            val region = regions[segment.id]
            val latitude = region?.centerLatitude
                ?: segment.simplifiedRoute.firstOrNull()?.latitude
                ?: continue
            val longitude = region?.centerLongitude
                ?: segment.simplifiedRoute.firstOrNull()?.longitude
                ?: continue
            val matched = findAutoCompletedPlaceForStay(
                latitude = latitude,
                longitude = longitude,
                regionRadiusMeters = region?.radiusMeters,
                places = allPlaces,
            ) ?: continue
            put(
                segment.id,
                StayUserEdit(
                    segmentId = segment.id,
                    name = matched.name,
                    arrivalUtcMillis = segment.startUtcMillis,
                    latitude = latitude,
                    longitude = longitude,
                    accuracyMeters = region?.radiusMeters?.toFloat() ?: 0f,
                    provider = matched.provider,
                    address = null,
                    placeId = matched.providerPlaceId,
                    originalUrl = matched.originalUrl,
                    canonicalUrl = matched.canonicalUrl,
                    resolutionState = PlaceResolutionState.MANUAL_CONFIRMATION,
                    stayDurationSeconds = null,
                    suppressed = false,
                    updatedAtUtcMillis = matched.updatedAt,
                ),
            )
        }
    }
}

internal fun filterSavedPlaces(
    places: List<SavedPlace>,
    selectedTiers: Set<Int>,
    query: String,
): List<SavedPlace> {
    if (selectedTiers.isEmpty()) return emptyList()
    val needle = query.trim()
    return places.asSequence()
        .filter { it.favoriteTier in selectedTiers }
        .filter { place ->
            needle.isEmpty() || listOf(place.name, place.originalUrl, place.canonicalUrl, place.providerPlaceId)
                .filterNotNull()
                .any { it.contains(needle, ignoreCase = true) }
        }
        .sortedWith(compareByDescending<SavedPlace> { it.lastVisitedAt ?: Long.MIN_VALUE }.thenBy { it.name })
        .toList()
}
