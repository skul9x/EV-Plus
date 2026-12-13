package com.evcs.favorites.ui.viewmodel

import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.repository.EvcsTelemetryRepository
import com.evcs.favorites.domain.StationPortStatus
import com.evcs.favorites.domain.StationTelemetryParser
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
    private val onPhotosResolved: (suspend (Station, List<String>) -> Unit)? = null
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

    /**
     * Derives initial port statuses from station's static powers or connector definitions.
     */
    fun deriveInitialPortStatuses(station: Station): List<StationPortStatus> {
        if (station.powers.isNotEmpty()) {
            val hasPlugs = station.powers.any { it.totalPlugs > 0 }
            if (hasPlugs) {
                return station.powers.filter { it.typeWatts > 0 }.map { power ->
                    val kw = (power.typeWatts / 1000).toInt()
                    val total = if (power.totalPlugs > 0) power.totalPlugs else 1
                    val avail = if (power.totalPlugs > 0) power.availablePlugs else total
                    StationPortStatus(
                        kw = kw,
                        availablePorts = avail,
                        totalPorts = total,
                        busyCount = maxOf(0, total - avail)
                    )
                }.sortedByDescending { it.kw }
            } else {
                return StationTelemetryParser.derivePortStatuses(station.powers, emptyMap())
            }
        }
        return StationTelemetryParser.derivePortStatuses(station.connectors, emptyMap())
    }

    /**
     * Selects a station for detail inspection, triggering synchronous state emission (0ms)
     * and launching asynchronous enrichment stages.
     */
    fun selectStationForDetail(station: Station): Job {
        activeJob?.cancel()
        photoJob?.cancel()
        telemetryPingJob?.cancel()
        telemetryPingJob = null

        // Instant Opening (0ms) synchronously
        val initialPorts = deriveInitialPortStatuses(station)
        _stationDetailState.value = StationDetailUiState(
            station = station,
            isLoadingTelemetry = true,
            isLoadingStats = true,
            isLoadingPhotos = station.images.isEmpty(),
            isRefreshing = false,
            portStatuses = initialPorts
        )

        launchPhotoResolution(station)

        val job = coroutineScope.launch(mainDispatcher) {
            loadStationDetails(station)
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
                    val telemetry = chargingResult.getOrThrow()
                    val derivedPorts = if (station.powers.isNotEmpty()) {
                        StationTelemetryParser.derivePortStatuses(
                            powers = station.powers,
                            busyByKw = telemetry.busyByKw,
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
                    val livePorts = if (derivedPorts.isEmpty() && !telemetry.portsHtml.isNullOrBlank()) {
                        StationTelemetryParser.parsePortsHtml(telemetry.portsHtml)
                    } else {
                        derivedPorts
                    }
                    updateStateIfCurrent(generation, station.id) {
                        it.copy(
                            isLoadingTelemetry = false,
                            telemetry = telemetry,
                            cleanForecast = telemetry.cleanForecast,
                            portStatuses = livePorts
                        )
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

    companion object {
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
