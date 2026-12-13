package com.evcs.favorites.domain.photo

import com.evcs.favorites.data.model.Station
import com.evcs.favorites.focus.EvcsStationNameResolver
import kotlinx.coroutines.CancellationException

/**
 * Contract for resolving charging station photo CDN URLs asynchronously.
 *
 * Implementations can back this contract with Tier 1 EVCS search/HTML extraction,
 * Google Places BYOK media, or Firebase Storage community photos, and compose
 * cleanly via [CompositeStationPhotoProvider] without modifying [StationDetailCoordinator].
 */
interface StationPhotoProvider {
    suspend fun resolvePhotos(station: Station): List<String>
}

/**
 * Tier 1 EVCS photo provider delegating to [EvcsStationNameResolver].
 */
class Tier1EvcsStationPhotoProvider(
    private val resolver: EvcsStationNameResolver
) : StationPhotoProvider {
    override suspend fun resolvePhotos(station: Station): List<String> {
        return resolver.resolveStationPhotos(station)
    }
}

/**
 * Composable fallback chain executing [providers] sequentially until one yields
 * a non-empty list of photo URLs.
 */
class CompositeStationPhotoProvider(
    private val providers: List<StationPhotoProvider>
) : StationPhotoProvider {
    override suspend fun resolvePhotos(station: Station): List<String> {
        for (provider in providers) {
            try {
                val photos = provider.resolvePhotos(station)
                if (photos.isNotEmpty()) {
                    return photos
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Continue to next fallback provider
            }
        }
        return emptyList()
    }
}
