package com.evcs.favorites.data.repository

import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.telemetry.EvcsTelemetryDataSource
import com.evcs.favorites.data.telemetry.TelemetryBatchItem
import com.evcs.favorites.domain.Station24hHistoryData
import com.evcs.favorites.domain.Station24hStats
import com.evcs.favorites.domain.Station24hStatsCalculator
import com.evcs.favorites.domain.StationAccessTokens
import com.evcs.favorites.domain.StationPortStatus
import com.evcs.favorites.domain.StationTelemetry
import com.evcs.favorites.domain.availability.StationAvailabilityAdapters
import com.evcs.favorites.domain.availability.StationAvailabilitySnapshot
import com.evcs.favorites.domain.availability.StationAvailabilityStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Composite telemetry snapshot containing tokens, live status, derived ports, and optional 24h statistics.
 */
data class StationDetailTelemetrySnapshot(
    val tokens: StationAccessTokens,
    val telemetry: StationTelemetry,
    val portStatuses: List<StationPortStatus>,
    val stats24h: Station24hStats?,
    val uToken: String? = telemetry.uToken,
    val availabilitySnapshot: StationAvailabilitySnapshot? = null
)

/**
 * Repository orchestrating on-demand EVCS station detail telemetry and usage statistics.
 */
open class EvcsTelemetryRepository(
    private val dataSource: EvcsTelemetryDataSource,
    private val statsCalculator: Station24hStatsCalculator = Station24hStatsCalculator,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val availabilityStore: StationAvailabilityStore? = null,
    private val clockMs: () -> Long = System::currentTimeMillis
) {

    /**
     * Step 1: Fetches ephemeral tokens (chargeToken, apiToken, rating).
     */
    open suspend fun fetchStationTokens(station: Station): Result<StationAccessTokens> {
        return dataSource.fetchStationTokens(station)
    }

    /**
     * Step 2: Fetches live charging telemetry and forecast ticker.
     */
    open suspend fun fetchLiveCharging(
        stationId: String,
        chargeToken: String,
        isVin: Boolean = true
    ): Result<StationTelemetry> {
        return dataSource.fetchLiveCharging(stationId, chargeToken, isVin)
            .map { telemetry -> telemetry.copy(fetchedAtMs = clockMs()) }
    }

    /**
     * Step 3: Retrieves 24-hour historical usage time-series points via HTTP GET.
     */
    open suspend fun fetch24hHistory(
        stationId: String,
        apiToken: String
    ): Result<List<Pair<Long, Int>>> {
        return dataSource.fetch24hHistory(stationId, apiToken)
    }

    /**
     * Step 3 (Modern): Retrieves 24-hour historical usage in compact bucketed or legacy raw format.
     * Subclasses overriding only [fetch24hHistory] automatically route through their override.
     */
    open suspend fun fetch24hHistoryData(
        stationId: String,
        apiToken: String
    ): Result<Station24hHistoryData> {
        return if (this::class == EvcsTelemetryRepository::class) {
            dataSource.fetch24hHistoryData(stationId, apiToken)
        } else {
            fetch24hHistory(stationId, apiToken).map { points ->
                Station24hHistoryData.RawPoints(points)
            }
        }
    }

    /**
     * Computes 24h usage metrics using deterministic formulas matching EVCS production.
     */
    open fun calculate24hStats(
        points: List<Pair<Long, Int>>,
        totalPorts: Int
    ): Station24hStats {
        return statsCalculator.calculate(points, totalPorts)
    }

    /**
     * Computes 24h usage metrics from unified [Station24hHistoryData] (compact buckets or raw points).
     */
    open fun calculate24hStats(
        history: Station24hHistoryData,
        totalPorts: Int
    ): Station24hStats {
        return statsCalculator.calculate(history, totalPorts)
    }

    /**
     * Deprecated stub for 24h stats calculation.
     * Retained for test suite compilation safety; always returns success with null.
     */
    @Deprecated("Removed Socket.io 24h history stats in favor of fast HTTP telemetry")
    open suspend fun fetch24hStats(
        stationId: String,
        apiToken: String,
        totalPorts: Int
    ): Result<Station24hStats?> = withContext(ioDispatcher) {
        Result.success(null)
    }

    /**
     * Step 4: Dispatches fire-and-forget sync ping.
     * Retained 3-parameter overload delegating to data source for backwards compatibility.
     */
    open suspend fun sendTelemetryUpdate(
        stationId: String,
        apiToken: String,
        totalBusy: Int
    ): Result<Unit> {
        return dataSource.sendTelemetryUpdate(stationId, apiToken, totalBusy)
    }

    /**
     * Step 4: Dispatches fire-and-forget sync ping with per-tier active power and integrity token.
     */
    open suspend fun sendTelemetryUpdate(
        stationId: String,
        apiToken: String,
        totalBusy: Int,
        chargingKw: Map<Int, Int> = emptyMap(),
        uToken: String? = null
    ): Result<Unit> {
        return dataSource.sendTelemetryUpdate(stationId, apiToken, totalBusy, chargingKw, uToken)
    }

    /**
     * Dispatches bulk telemetry sync ping for multiple stations.
     */
    open suspend fun sendBatchTelemetryUpdate(
        apiToken: String,
        items: List<TelemetryBatchItem>
    ): Result<Unit> {
        return dataSource.sendBatchTelemetryUpdate(apiToken, items)
    }

    /**
     * Orchestrates token retrieval, live charging telemetry, and port status derivation
     * into a unified snapshot with zero Socket.io overhead.
     */
    open suspend fun fetchStationTelemetrySnapshot(
        station: Station,
        totalPorts: Int = station.totalPlugs
    ): Result<StationDetailTelemetrySnapshot> = withContext(ioDispatcher) {
        try {
            val tokensResult = fetchStationTokens(station)
            if (tokensResult.isFailure) {
                return@withContext Result.failure(tokensResult.exceptionOrNull()!!)
            }
            val tokens = tokensResult.getOrThrow()

            val chargingResult = fetchLiveCharging(station.id, tokens.chargeToken)
            if (chargingResult.isFailure) {
                return@withContext Result.failure(chargingResult.exceptionOrNull()!!)
            }
            val rawTelemetry = chargingResult.getOrThrow()
            val telemetry = if (rawTelemetry.fetchedAtMs > 0L) {
                rawTelemetry
            } else {
                rawTelemetry.copy(fetchedAtMs = clockMs())
            }

            val baseTiers = availabilityStore?.getSnapshot(station.id)?.tiers?.takeIf { it.isNotEmpty() }
                ?: StationAvailabilityAdapters.fromCachedStation(station, telemetry.fetchedAtMs).tiers

            val candidateSnapshot = StationAvailabilityAdapters.fromChargingTelemetry(
                stationId = station.id,
                telemetry = telemetry,
                baseTiers = baseTiers,
                baseConnectors = station.connectors,
                fetchedAtMs = telemetry.fetchedAtMs
            )

            val effectiveSnapshot = if (availabilityStore != null) {
                availabilityStore.publish(candidateSnapshot)
                availabilityStore.getSnapshot(candidateSnapshot.canonicalId) ?: candidateSnapshot
            } else {
                candidateSnapshot
            }

            val portStatuses = StationAvailabilityAdapters.toPortStatuses(effectiveSnapshot)

            Result.success(
                StationDetailTelemetrySnapshot(
                    tokens = tokens,
                    telemetry = telemetry,
                    portStatuses = portStatuses,
                    stats24h = null,
                    uToken = telemetry.uToken,
                    availabilitySnapshot = effectiveSnapshot
                )
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }
    }
}
