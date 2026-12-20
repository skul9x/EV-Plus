package com.evcs.favorites.ui.viewmodel

import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.repository.EvcsTelemetryRepository
import com.evcs.favorites.domain.StationPortStatus
import com.evcs.favorites.domain.StationTelemetryParser
import com.evcs.favorites.domain.availability.StationAvailabilityAdapters
import com.evcs.favorites.domain.availability.StationAvailabilitySnapshot
import com.evcs.favorites.domain.availability.StationAvailabilityStore
import com.evcs.favorites.domain.filter.hasDcPorts
import com.evcs.favorites.domain.photo.StationPhotoProvider
import com.evcs.favorites.domain.photo.Tier1EvcsStationPhotoProvider
import com.evcs.favorites.focus.EvcsStationNameResolver
import com.evcs.favorites.ui.state.StationDetailUiState
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinator orchestrating the on-demand EVCS station detail telemetry pipeline.
 *
 * Provides:
 * - Instant bottom sheet opening (0ms) with static ports.
 * - Fast HTTP Stage 1 (~150-200ms): Token handshake, live charging ports, ticker sanitization, community rating.
 * - Stage 2: 24h usage statistics calculation with bounded timeout.
 * - Stage 3: Fire-and-forget sync ping.
 * - Clean lifecycle cancellation upon sheet dismissal with zero background overhead.
 */
class StationDetailCoordinator(
    private val coroutineScope: CoroutineScope,
    private val telemetryRepository: EvcsTelemetryRepository,
    private val photoResolver: EvcsStationNameResolver? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val statsTimeoutMs: Long = 3000L,
    private val photoProvider: StationPhotoProvider? = null,
    private val onPhotosResolved: (suspend (Station, List<String>) -> Unit)? = null,
    private val availabilityStore: StationAvailabilityStore? = null
) {
    private val resolver: EvcsStationNameResolver = photoResolver ?: EvcsStationNameResolver()
    private val effectivePhotoProvider: StationPhotoProvider =
        photoProvider ?: Tier1EvcsStationPhotoProvider(resolver)
    private val photoResolutionGeneration = AtomicLong(0L)
    private val detailLoadGeneration = AtomicLong(0L)

    private val _stationDetailState = MutableStateFlow(StationDetailUiState())
    val stationDetailState: StateFlow<StationDetailUiState> = _stationDetailState.asStateFlow()

    var activeJob: Job? = null
        private set

    var photoJob: Job? = null
        private set

    var telemetryPingJob: Job? = null
        private set

    var storeObserverJob: Job? = null
        private set

    /**
     * Derives initial port statuses from station's static powers or connector definitions.
     * Never fabricates synthetic 1/1 ports when plug totals are unverified.
     */
    fun deriveInitialPortStatuses(station: Station): List<StationPortStatus> {
        if (station.powers.isNotEmpty()) {
            val verifiedPowers = station.powers.filter { it.typeWatts > 0L && it.totalPlugs > 0 }
            if (verifiedPowers.isNotEmpty()) {
                return verifiedPowers.map { power ->
                    val kw = (power.typeWatts / 1000L).toInt()
                    val total = power.totalPlugs
                    val avail = power.availablePlugs.coerceIn(0, total)
                    StationPortStatus(
                        kw = kw,
                        availablePorts = avail,
                        totalPorts = total,
                        busyCount = maxOf(0, total - avail),
                        powerWatts = power.typeWatts
                    )
                }.sortedByDescending { it.powerWatts }
            }
            // Do not fabricate synthetic 1/1 or infer total=1 from unverified connector strings
            return emptyList()
        }
        return emptyList()
    }

    /**
     * Selects a station for detail inspection, triggering synchronous state emission (0ms)
     * from [availabilityStore] when available and launching asynchronous enrichment stages.
     */
    fun selectStationForDetail(station: Station): Job {
        activeJob?.cancel()
        photoJob?.cancel()
        telemetryPingJob?.cancel()
        telemetryPingJob = null
        storeObserverJob?.cancel()
        storeObserverJob = null

        availabilityStore?.setPinnedIds(DETAIL_PIN_OWNER, setOf(station.id))

        val cachedSnapshot = availabilityStore?.getSnapshot(station.id)
        val hasVerifiedSnapshot = cachedSnapshot != null && isSnapshotVerified(cachedSnapshot)
        val initialStation = if (hasVerifiedSnapshot) {
            projectStationPreservingMeta(station, cachedSnapshot!!)
        } else {
            station
        }
        val initialPorts = if (hasVerifiedSnapshot) {
            StationAvailabilityAdapters.toPortStatuses(cachedSnapshot!!)
        } else {
            deriveInitialPortStatuses(station)
        }

        // Instant Opening (0ms) synchronously without publishing initialPorts to store
        _stationDetailState.value = StationDetailUiState(
            station = initialStation,
            isLoadingTelemetry = true,
            isLoadingStats = true,
            isLoadingPhotos = initialStation.images.isEmpty(),
            isRefreshing = false,
            portStatuses = initialPorts
        )

        if (availabilityStore != null) {
            storeObserverJob = coroutineScope.launch(mainDispatcher) {
                try {
                    availabilityStore.observeStation(initialStation.id).collect { snapshot ->
                        if (snapshot == null || !isSnapshotVerified(snapshot)) return@collect
                        _stationDetailState.update { current ->
                            val curStation = current.station ?: return@update current
                            if (!curStation.id.equals(initialStation.id, ignoreCase = true)) {
                                return@update current
                            }
                            val projected = projectStationPreservingMeta(curStation, snapshot)
                            val projectedPorts = StationAvailabilityAdapters.toPortStatuses(snapshot)
                            if (projected == curStation && projectedPorts == current.portStatuses) {
                                current
                            } else {
                                current.copy(
                                    station = projected,
                                    portStatuses = projectedPorts
                                )
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }

        launchPhotoResolution(initialStation)

        val job = coroutineScope.launch(mainDispatcher) {
            loadStationDetails(initialStation)
        }
        activeJob = job
        return job
    }

    /**
     * Manually triggers refresh of live charging telemetry.
     */
    fun refreshStationDetail(): Job? {
        val currentStation = _stationDetailState.value.station ?: return null
        if (_stationDetailState.value.isRefreshing) {
            return null
        }
        activeJob?.cancel()
        photoJob?.cancel()
        telemetryPingJob?.cancel()
        telemetryPingJob = null

        _stationDetailState.update {
            it.copy(
                isRefreshing = true,
                isLoadingTelemetry = true,
                isLoadingStats = true,
                isLoadingPhotos = currentStation.images.isEmpty(),
                error = null
            )
        }

        launchPhotoResolution(currentStation)

        val job = coroutineScope.launch(mainDispatcher) {
            loadStationDetails(currentStation)
        }
        activeJob = job
        return job
    }

    /**
     * Dismisses the detail sheet, cancelling any active network jobs and resetting state.
     */
    fun dismissStationDetail() {
        photoResolutionGeneration.incrementAndGet()
        detailLoadGeneration.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        photoJob?.cancel()
        photoJob = null
        telemetryPingJob?.cancel()
        telemetryPingJob = null
        storeObserverJob?.cancel()
        storeObserverJob = null
        availabilityStore?.setPinnedIds(DETAIL_PIN_OWNER, emptySet())
        _stationDetailState.value = StationDetailUiState()
    }

    /**
     * Updates the currently displayed station in the detail state while preserving
     * active telemetry, port statuses, rating, and previously resolved photos.
     */
    fun updateStation(updatedStation: Station) {
        _stationDetailState.update { current ->
            val cur = current.station ?: return@update current
            if (cur.id.equals(updatedStation.id, ignoreCase = true)) {
                val preservedImages = if (updatedStation.images.isNotEmpty()) {
                    updatedStation.images
                } else {
                    cur.images
                }
                val preservedImage = updatedStation.image ?: cur.image ?: preservedImages.firstOrNull()
                val mergedStation = updatedStation.copy(
                    images = preservedImages,
                    image = preservedImage
                )
                current.copy(
                    station = mergedStation,
                    portStatuses = if (current.portStatuses.isNotEmpty()) {
                        current.portStatuses
                    } else {
                        deriveInitialPortStatuses(mergedStation)
                    }
                )
            } else {
                current
            }
        }
    }

    private fun launchPhotoResolution(station: Station) {
        if (station.images.isNotEmpty()) {
            _stationDetailState.update { current ->
                if (current.station?.id?.equals(station.id, ignoreCase = true) == true) {
                    current.copy(isLoadingPhotos = false)
                } else {
                    current
                }
            }
            return
        }

        val generation = photoResolutionGeneration.incrementAndGet()
        _stationDetailState.update { current ->
            if (current.station?.id?.equals(station.id, ignoreCase = true) == true) {
                current.copy(isLoadingPhotos = true)
            } else {
                current
            }
        }

        photoJob = coroutineScope.launch(ioDispatcher) {
            try {
                val resolvedPhotos = effectivePhotoProvider.resolvePhotos(station)
                if (resolvedPhotos.isNotEmpty()) {
                    _stationDetailState.update { current ->
                        val curStation = current.station
                        if (curStation != null && curStation.id.equals(station.id, ignoreCase = true)) {
                            current.copy(
                                isLoadingPhotos = false,
                                station = curStation.copy(
                                    images = resolvedPhotos,
                                    image = resolvedPhotos.firstOrNull()
                                )
                            )
                        } else {
                            current
                        }
                    }
                    try {
                        onPhotosResolved?.invoke(station, resolvedPhotos)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Graceful resilience: do not fail detail state if write-back fails
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Graceful resilience: retain existing station state without crashing
            } finally {
                _stationDetailState.update { current ->
                    if (photoResolutionGeneration.get() == generation &&
                        current.station?.id?.equals(station.id, ignoreCase = true) == true
                    ) {
                        current.copy(isLoadingPhotos = false)
                    } else {
                        current
                    }
                }
            }
        }
    }

    private inline fun updateStateIfCurrent(
        generation: Long,
        stationId: String,
        crossinline transform: (StationDetailUiState) -> StationDetailUiState
    ) {
        _stationDetailState.update { current ->
            if (detailLoadGeneration.get() == generation &&
                current.station?.id?.equals(stationId, ignoreCase = true) == true
            ) {
                transform(current)
            } else {
                current
            }
        }
    }

    private suspend fun loadStationDetails(station: Station) {
        val generation = detailLoadGeneration.incrementAndGet()

        if (photoJob == null && station.images.isEmpty()) {
            launchPhotoResolution(station)
        }

        // AC / Partner Station Safety: bypass token fetching for third-party or pure AC stations
        if (isNonVinFastOrAc(station)) {
            updateStateIfCurrent(generation, station.id) {
                it.copy(
                    isLoadingTelemetry = false,
                    isLoadingStats = false,
                    isRefreshing = false,
                    error = null
                )
            }
            return
        }

        try {
            // Stage 1a: Ephemeral tokens and rating handshake
            val tokensResult = withContext(ioDispatcher) {
                telemetryRepository.fetchStationTokens(station)
            }
            if (tokensResult.isFailure) {
                val ex = tokensResult.exceptionOrNull()
                if (ex is CancellationException) throw ex
                val msg = ex?.message.orEmpty()
                val is404OrMissing = msg.contains("404") || msg.contains("Not Found", ignoreCase = true)
                updateStateIfCurrent(generation, station.id) {
                    it.copy(
                        isLoadingTelemetry = false,
                        isLoadingStats = false,
                        isRefreshing = false,
                        error = if (is404OrMissing) null else (ex?.message ?: "Failed to load station telemetry")
                    )
                }
                return
            }

            val tokens = tokensResult.getOrThrow()
            updateStateIfCurrent(generation, station.id) {
                it.copy(rating = tokens.rating)
            }

            // Stage 1b: Live Charging Telemetry (~150-200ms)
            try {
                val chargingResult = withContext(ioDispatcher) {
                    telemetryRepository.fetchLiveCharging(station.id, tokens.chargeToken)
                }
                if (chargingResult.isSuccess) {
                    val rawTelemetry = chargingResult.getOrThrow()
                    val telemetry = if (rawTelemetry.fetchedAtMs > 0L) {
                        rawTelemetry
                    } else {
                        rawTelemetry.copy(fetchedAtMs = System.currentTimeMillis())
                    }

                    val livePorts: List<StationPortStatus>
                    val winningSnapshot: StationAvailabilitySnapshot?
                    if (availabilityStore != null) {
                        val baseTiers = availabilityStore.getSnapshot(station.id)?.tiers?.takeIf { it.isNotEmpty() }
                            ?: StationAvailabilityAdapters.fromCachedStation(station, telemetry.fetchedAtMs).tiers
                        val candidateSnapshot = StationAvailabilityAdapters.fromChargingTelemetry(
                            stationId = station.id,
                            telemetry = telemetry,
                            baseTiers = baseTiers,
                            baseConnectors = station.connectors,
                            fetchedAtMs = telemetry.fetchedAtMs
                        )
                        availabilityStore.publish(candidateSnapshot)
                        winningSnapshot = availabilityStore.getSnapshot(candidateSnapshot.canonicalId) ?: candidateSnapshot
                        livePorts = if (isSnapshotVerified(winningSnapshot)) {
                            StationAvailabilityAdapters.toPortStatuses(winningSnapshot)
                        } else {
                            emptyList()
                        }
                    } else {
                        winningSnapshot = null
                        val derivedPorts = if (station.powers.isNotEmpty()) {
                            StationTelemetryParser.derivePortStatuses(
                                powers = station.powers,
                                busyByKw = telemetry.busyByKw,
                                connectors = station.connectors,
                                hasLiveTelemetry = telemetry.hasLiveTelemetry,
                                depotMaint = telemetry.depotMaint,
                                maintPorts = telemetry.maintPorts
                            )
                        } else {
                            StationTelemetryParser.derivePortStatuses(
                                connectors = station.connectors,
                                busyByKw = telemetry.busyByKw,
                                hasLiveTelemetry = telemetry.hasLiveTelemetry,
                                depotMaint = telemetry.depotMaint,
                                maintPorts = telemetry.maintPorts
                            )
                        }
                        livePorts = if (derivedPorts.isEmpty() && !telemetry.portsHtml.isNullOrBlank()) {
                            StationTelemetryParser.parsePortsHtml(telemetry.portsHtml)
                        } else {
                            derivedPorts
                        }
                    }

                    updateStateIfCurrent(generation, station.id) { current ->
                        val curStation = current.station
                        if (winningSnapshot != null && isSnapshotVerified(winningSnapshot) && curStation != null) {
                            current.copy(
                                isLoadingTelemetry = false,
                                telemetry = telemetry,
                                cleanForecast = telemetry.cleanForecast,
                                station = projectStationPreservingMeta(curStation, winningSnapshot),
                                portStatuses = livePorts
                            )
                        } else {
                            current.copy(
                                isLoadingTelemetry = false,
                                telemetry = telemetry,
                                cleanForecast = telemetry.cleanForecast,
                                portStatuses = if (livePorts.isNotEmpty()) livePorts else current.portStatuses
                            )
                        }
                    }

                    // Stage 3: Telemetry Ping fire-and-forget (tracked for cancellation)
                    if (detailLoadGeneration.get() == generation) {
                        val totalBusy = if (telemetry.totalPorts > 0 || telemetry.charging > 0) {
                            telemetry.charging
                        } else {
                            livePorts.sumOf { it.busyCount }
                        }
                        telemetryPingJob?.cancel()
                        telemetryPingJob = coroutineScope.launch(ioDispatcher) {
                            try {
                                telemetryRepository.sendTelemetryUpdate(
                                    stationId = station.id,
                                    apiToken = tokens.apiToken,
                                    totalBusy = totalBusy,
                                    chargingKw = telemetry.busyByKw,
                                    uToken = telemetry.uToken
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // Ignored: fire-and-forget
                            }
                        }
                    }

                    // Stage 2: 24h usage statistics calculation with bounded timeout
                    try {
                        withTimeoutOrNull(statsTimeoutMs) {
                            val historyResult = withContext(ioDispatcher) {
                                telemetryRepository.fetch24hHistoryData(station.id, tokens.apiToken)
                            }
                            if (historyResult.isSuccess) {
                                val history = historyResult.getOrThrow()
                                if (!history.isEmpty) {
                                    val effectiveTotalPorts = telemetry.totalPorts.takeIf { it > 0 }
                                        ?: station.dcTotalPlugsOrFallback()
                                    val stats = telemetryRepository.calculate24hStats(history, effectiveTotalPorts)
                                    updateStateIfCurrent(generation, station.id) {
                                        it.copy(
                                            isLoadingStats = false,
                                            stats24h = stats
                                        )
                                    }
                                } else {
                                    updateStateIfCurrent(generation, station.id) {
                                        it.copy(isLoadingStats = false, stats24h = null)
                                    }
                                }
                            } else {
                                updateStateIfCurrent(generation, station.id) {
                                    it.copy(isLoadingStats = false, stats24h = null)
                                }
                            }
                        } ?: run {
                            updateStateIfCurrent(generation, station.id) {
                                it.copy(isLoadingStats = false, stats24h = null)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        updateStateIfCurrent(generation, station.id) {
                            it.copy(isLoadingStats = false, stats24h = null)
                        }
                    }
                } else {
                    updateStateIfCurrent(generation, station.id) {
                        it.copy(
                            isLoadingTelemetry = false,
                            isLoadingStats = false
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                updateStateIfCurrent(generation, station.id) {
                    it.copy(
                        isLoadingTelemetry = false,
                        isLoadingStats = false
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            updateStateIfCurrent(generation, station.id) {
                it.copy(
                    isLoadingTelemetry = false,
                    isLoadingStats = false,
                    isRefreshing = false,
                    error = e.message
                )
            }
        } finally {
            updateStateIfCurrent(generation, station.id) {
                it.copy(isRefreshing = false)
            }
        }
    }

    private fun isSnapshotVerified(snapshot: StationAvailabilitySnapshot): Boolean {
        return snapshot.validity.isLiveUsable && (
            snapshot.tiers.any { it.hasVerifiedTelemetry && it.totalCount > 0 } ||
                snapshot.depotStatus.blocksAvailability
            )
    }

    private fun projectStationPreservingMeta(
        station: Station,
        snapshot: StationAvailabilitySnapshot
    ): Station {
        val projected = StationAvailabilityAdapters.projectToStation(station, snapshot)
        return projected.copy(
            images = station.images,
            image = station.image,
            drivingMetrics = station.drivingMetrics,
            distanceKm = station.distanceKm,
            name = station.name,
            address = station.address
        )
    }

    companion object {
        const val DETAIL_PIN_OWNER = "detail"

        /**
         * Detects when a station is a non-VinFast or pure AC station without standard EVCS web scraping endpoints.
         */
        fun isNonVinFastOrAc(station: Station): Boolean {
            val isPureAc = station.powers.isNotEmpty() && station.powers.all { it.typeWatts <= 22000L }
            val isHereStation = station.id.startsWith("here_", ignoreCase = true)
            val isNotVinFast = !station.evse.equals("VinFast", ignoreCase = true)
            val hasNoDc = (station.powers.isNotEmpty() || station.connectors.isNotBlank()) && !station.hasDcPorts()
            return isPureAc || isHereStation || isNotVinFast || hasNoDc
        }
    }
}
