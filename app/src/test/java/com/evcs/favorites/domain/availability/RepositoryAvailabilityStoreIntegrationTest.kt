package com.evcs.favorites.domain.availability

import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.api.RateLimitException
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.SessionManager
import com.evcs.favorites.data.model.EvsePowerRaw
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.SearchStationRaw
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.network.here.HereEvApiClient
import com.evcs.favorites.data.network.here.model.HereConnector
import com.evcs.favorites.data.network.here.model.HereConnectorStatus
import com.evcs.favorites.data.network.here.model.HereConnectorStatusesContainer
import com.evcs.favorites.data.network.here.model.HereConnectorType
import com.evcs.favorites.data.network.here.model.HereConnectorsContainer
import com.evcs.favorites.data.network.here.model.HereEvStation
import com.evcs.favorites.data.network.here.model.HereEvStationsList
import com.evcs.favorites.data.network.here.model.HereEvStationsResponse
import com.evcs.favorites.data.network.here.model.HerePosition
import com.evcs.favorites.data.repository.EvcsRepository
import com.evcs.favorites.data.repository.EvcsTelemetryRepository
import com.evcs.favorites.data.repository.FirestoreFavoritesDataSource
import com.evcs.favorites.data.repository.FirestoreFavoritesRepository
import com.evcs.favorites.data.telemetry.EvcsTelemetryDataSource
import com.evcs.favorites.di.DefaultAppContainer
import com.evcs.favorites.domain.StationAccessTokens
import com.evcs.favorites.domain.StationTelemetry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant

/**
 * Comprehensive verification test for Phase 04:
 * Repository Store Integration & Cache Hardening.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RepositoryAvailabilityStoreIntegrationTest {

    private class FakeEvcsApiClient(
        var searchHandler: suspend (Double, Double) -> Result<List<SearchStationRaw>> = { _, _ ->
            Result.success(emptyList())
        }
    ) : EvcsApiClient(sessionManager = SessionManager(InMemorySessionStorage())) {
        var searchCallCount = 0

        override suspend fun searchStations(
            latitude: Double,
            longitude: Double,
            token: String,
            wattageTypes: List<String>?
        ): Result<List<SearchStationRaw>> {
            searchCallCount++
            return searchHandler(latitude, longitude)
        }
    }

    private class FakeHereEvApiClient(
        var rawHandler: suspend (Double, Double, Int, Int) -> Result<HereEvStationsResponse> = { _, _, _, _ ->
            Result.success(HereEvStationsResponse())
        }
    ) : HereEvApiClient() {
        var fetchStationsRawCalls = 0
        var fetchNearbyStationsCalls = 0

        override suspend fun fetchStationsRaw(
            latitude: Double,
            longitude: Double,
            radiusMeters: Int,
            maxResults: Int
        ): Result<HereEvStationsResponse> {
            fetchStationsRawCalls++
            return rawHandler(latitude, longitude, radiusMeters, maxResults)
        }

        override suspend fun fetchNearbyStations(
            latitude: Double,
            longitude: Double,
            radiusMeters: Int,
            dcOnly: Boolean,
            maxResults: Int
        ): Result<List<Station>> {
            fetchNearbyStationsCalls++
            return Result.failure(AssertionError("Production SSOT path must call fetchStationsRaw once, not fetchNearbyStations"))
        }
    }

    private class FakeTelemetryDataSource(
        var tokensHandler: suspend (Station) -> Result<StationAccessTokens> = {
            Result.success(StationAccessTokens(chargeToken = "ctok", apiToken = "atok"))
        },
        var chargingHandler: suspend (String, String, Boolean) -> Result<StationTelemetry> = { _, _, _ ->
            Result.failure(IOException("unconfigured"))
        }
    ) : EvcsTelemetryDataSource(sessionManager = SessionManager(InMemorySessionStorage())) {
        override suspend fun fetchStationTokens(station: Station): Result<StationAccessTokens> =
            tokensHandler(station)

        override suspend fun fetchLiveCharging(
            stationId: String,
            chargeToken: String,
            isVin: Boolean
        ): Result<StationTelemetry> = chargingHandler(stationId, chargeToken, isVin)
    }

    private class FakeFirestoreDataSource : FirestoreFavoritesDataSource {
        val remoteDocs = mutableMapOf<String, Map<String, Any>>()

        override suspend fun getFavoritesDocument(userId: String): Result<Map<String, Any>?> {
            val userMap = remoteDocs[userId] ?: return Result.success(null)
            return Result.success(mapOf("favorites" to userMap, "updated_at" to 1_700_000_000L))
        }

        override suspend fun saveAllFavorites(
            userId: String,
            favoritesMap: Map<String, Any>,
            updatedAt: Long
        ): Result<Unit> {
            remoteDocs[userId] = favoritesMap
            return Result.success(Unit)
        }

        override suspend fun saveAllFavorites(
            userId: String,
            favoritesMap: Map<String, Any>,
            updatedAt: Long,
            deletedMap: Map<String, Long>
        ): Result<Unit> {
            remoteDocs[userId] = favoritesMap
            return Result.success(Unit)
        }

        override suspend fun updateFavorite(
            userId: String,
            stationId: String,
            stationData: Any,
            updatedAt: Long
        ): Result<Unit> = Result.success(Unit)

        override suspend fun deleteFavorite(
            userId: String,
            stationId: String,
            updatedAt: Long
        ): Result<Unit> = Result.success(Unit)
    }

    private fun makeUToken(epochMs: Long): String = "${epochMs / 1000L}.sig"

    private fun makeSearchStation(
        id: String,
        name: String,
        uToken: String,
        evsePowers: List<EvsePowerRaw>,
        lat: Double = 21.0285,
        lon: Double = 105.8542,
        depotStatus: String = "Normal"
    ): SearchStationRaw = SearchStationRaw(
        locationId = id,
        stationName = name,
        stationAddress = "Bac Ninh",
        latitude = lat,
        longitude = lon,
        evse = "VinFast",
        depotStatus = depotStatus,
        evsePowers = evsePowers,
        u = uToken
    )

    @Test
    fun defaultAppContainer_exposesSingletonStoreInjectedIntoEvcsRepository() {
        val container = DefaultAppContainer(context = null)
        val store1 = container.stationAvailabilityStore
        val store2 = container.stationAvailabilityStore
        assertSame(store1, store2)
        assertSame(store1, container.evcsRepository.availabilityStore)
    }

    @Test
    fun searchNearbyVinFast_publishesUTimestampAndKeepsFresherPortsHtmlSnapshot() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = StationAvailabilityStore(clockMs = { 1_766_200_000_000L })

        val olderSearchTs = 1_766_200_000_000L
        val fresherHtmlTs = 1_766_200_060_000L

        // Pre-populate store with fresher /charging portsHtml snapshot for C.BNI0311
        val fresherTelemetry = StationTelemetry(
            portsHtml = """<span class="port">60kW 1/2</span><span class="port">7kW 2/4</span>""",
            notify = "cap nhat",
            sourceTimestampMs = fresherHtmlTs,
            fetchedAtMs = fresherHtmlTs,
            hasLiveTelemetry = true
        )
        val fresherSnapshot = StationAvailabilityAdapters.fromChargingTelemetry(
            stationId = "C.BNI0311",
            telemetry = fresherTelemetry,
            fetchedAtMs = fresherHtmlTs
        )
        assertTrue(store.publish(fresherSnapshot))

        val apiClient = FakeEvcsApiClient { _, _ ->
            Result.success(
                listOf(
                    makeSearchStation(
                        id = "C.BNI0311",
                        name = "VinFast BNI0311",
                        uToken = makeUToken(olderSearchTs),
                        evsePowers = listOf(
                            EvsePowerRaw(type = 60_000L, numberOfAvailableEvse = 0, totalEvse = 2),
                            EvsePowerRaw(type = 7_000L, numberOfAvailableEvse = 0, totalEvse = 4)
                        )
                    ),
                    makeSearchStation(
                        id = "C.BNI0999",
                        name = "VinFast BNI0999",
                        uToken = makeUToken(olderSearchTs),
                        evsePowers = listOf(
                            EvsePowerRaw(type = 120_000L, numberOfAvailableEvse = 2, totalEvse = 2),
                            EvsePowerRaw(type = 3_500L, numberOfAvailableEvse = 1, totalEvse = 2)
                        )
                    )
                )
            )
        }

        val repo = EvcsRepository(
            apiClient = apiClient,
            ioDispatcher = dispatcher,
            availabilityStore = store,
            clockMs = { 1_766_200_090_000L }
        )

        val result = repo.searchNearbyVinFast(21.0285, 105.8542)
        assertTrue(result.isSuccess)
        val stations = result.getOrThrow()
        assertEquals(2, stations.size)

        // C.BNI0311 must retain the fresher portsHtml snapshot (60kW 1/2, 7kW 2/4 -> 3/6)
        val bni0311 = stations.first { it.id == "C.BNI0311" }
        assertEquals(3, bni0311.totalAvailablePlugs)
        assertEquals(6, bni0311.totalPlugs)
        val bni0311Snapshot = store.getSnapshot("C.BNI0311")
        assertNotNull(bni0311Snapshot)
        assertEquals(AvailabilitySource.EVCS_CHARGING_PORTS_HTML, bni0311Snapshot!!.source)
        assertEquals(fresherHtmlTs, bni0311Snapshot.serverTimestampMs)

        // C.BNI0999 must be published from /search with exact u timestamp and exact 3.5kW tier
        val bni0999 = stations.first { it.id == "C.BNI0999" }
        assertEquals(3, bni0999.totalAvailablePlugs)
        assertEquals(4, bni0999.totalPlugs)
        assertTrue(bni0999.powers.any { it.typeWatts == 3_500L && it.label == "3.5kW" })
        val bni0999Snapshot = store.getSnapshot("C.BNI0999")
        assertNotNull(bni0999Snapshot)
        assertEquals(AvailabilitySource.EVCS_SEARCH, bni0999Snapshot!!.source)
        assertEquals(olderSearchTs, bni0999Snapshot.serverTimestampMs)
    }

    @Test
    fun hereFallbackOn403_callsFetchStationsRawOnceAndNormalizesOutOfServiceAnd6_9kW() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = StationAvailabilityStore(clockMs = { 1_766_200_100_000L })

        val hereTimestamp = "2026-12-20T06:00:00Z"
        val expectedHereMs = Instant.parse(hereTimestamp).toEpochMilli()

        val apiClient = FakeEvcsApiClient { _, _ ->
            Result.failure(IOException("HTTP 403 Forbidden: WAF challenge"))
        }

        val hereClient = FakeHereEvApiClient { _, _, _, _ ->
            Result.success(
                HereEvStationsResponse(
                    evStations = HereEvStationsList(
                        evStation = listOf(
                            HereEvStation(
                                id = "here-oos-1",
                                cpoId = "C.OOS001",
                                name = "VinFast OOS Station",
                                position = HerePosition(21.0285, 105.8542),
                                lastUpdateTimestamp = hereTimestamp,
                                connectors = HereConnectorsContainer(
                                    connector = listOf(
                                        HereConnector(
                                            maxPowerLevel = 60.0,
                                            powerType = "DC",
                                            connectorStatuses = HereConnectorStatusesContainer(
                                                connectorStatus = listOf(
                                                    HereConnectorStatus(state = "OUT_OF_SERVICE", lastUpdateTimestamp = hereTimestamp)
                                                )
                                            )
                                        )
                                    )
                                )
                            ),
                            HereEvStation(
                                id = "here-ac-69",
                                cpoId = "C.AC069",
                                name = "VinFast 6.9kW Station",
                                position = HerePosition(21.0290, 105.8550),
                                lastUpdateTimestamp = hereTimestamp,
                                connectors = HereConnectorsContainer(
                                    connector = listOf(
                                        HereConnector(
                                            maxPowerLevel = 6.9,
                                            powerType = "AC",
                                            connectorType = HereConnectorType(name = "IEC 62196-2 Type 2"),
                                            connectorStatuses = HereConnectorStatusesContainer(
                                                connectorStatus = listOf(
                                                    HereConnectorStatus(state = "AVAILABLE", lastUpdateTimestamp = hereTimestamp)
                                                )
                                            )
                                        )
                                    )
                                )
                            )
                        )
                    )
                )
            )
        }

        val repo = EvcsRepository(
            apiClient = apiClient,
            ioDispatcher = dispatcher,
            hereEvApiClient = hereClient,
            availabilityStore = store,
            clockMs = { 1_766_200_120_000L }
        )

        val result = repo.searchNearbyVinFast(21.0285, 105.8542)
        assertTrue(result.isSuccess)
        assertEquals(1, hereClient.fetchStationsRawCalls)
        assertEquals(0, hereClient.fetchNearbyStationsCalls)

        val stations = result.getOrThrow()
        val oos = stations.first { it.id == "C.OOS001" }
        assertEquals("OutOfService", oos.depotStatus)
        assertEquals(0, oos.totalAvailablePlugs)
        assertEquals(1, oos.totalPlugs)
        assertEquals(DepotAvailabilityStatus.OUT_OF_SERVICE, store.getSnapshot("C.OOS001")?.depotStatus)

        val ac69 = stations.first { it.id == "C.AC069" }
        assertEquals(1, ac69.totalAvailablePlugs)
        assertEquals(1, ac69.totalPlugs)
        assertTrue(ac69.powers.any { it.typeWatts == 6_900L && it.label == "6.9kW" })
        val acSnapshot = store.getSnapshot("C.AC069")
        assertNotNull(acSnapshot)
        assertEquals(AvailabilitySource.HERE_EV_API, acSnapshot!!.source)
        assertEquals(expectedHereMs, acSnapshot.serverTimestampMs)
    }

    @Test
    fun searchErrorTimeoutAnd429_preserveExistingValidSnapshotsInStore() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = StationAvailabilityStore(clockMs = { 1_766_200_000_000L })

        val validSnapshot = StationAvailabilityAdapters.fromSearchStation(
            makeSearchStation(
                id = "C.KEEP01",
                name = "VinFast Keep",
                uToken = makeUToken(1_766_200_000_000L),
                evsePowers = listOf(EvsePowerRaw(type = 60_000L, numberOfAvailableEvse = 2, totalEvse = 2))
            ),
            fetchedAtMs = 1_766_200_000_000L
        )
        assertTrue(store.publish(validSnapshot))

        val errors = listOf<Throwable>(
            SocketTimeoutException("Read timed out"),
            RateLimitException(retryAfterSeconds = 30L, message = "HTTP 429 Too Many Requests"),
            IOException("HTTP 403 Forbidden")
        )

        for (error in errors) {
            val apiClient = FakeEvcsApiClient { _, _ -> Result.failure(error) }
            val repo = EvcsRepository(
                apiClient = apiClient,
                ioDispatcher = dispatcher,
                availabilityStore = store,
                clockMs = { 1_766_200_050_000L }
            )

            val result = repo.searchNearbyVinFast(21.0285, 105.8542)
            assertTrue("Expected failure for $error", result.isFailure)

            val preserved = store.getSnapshot("C.KEEP01")
            assertNotNull(preserved)
            assertEquals(2, preserved!!.totalAvailablePlugs)
            assertEquals(2, preserved.totalPlugs)
            assertEquals(AvailabilityValidity.VALID, preserved.validity)
        }
    }

    @Test
    fun telemetryRepository_prioritizesPortsHtmlRespectsDepotMaintAndMaintPorts() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = StationAvailabilityStore(clockMs = { 1_766_200_200_000L })
        val station = Station(
            id = "C.BNI0311",
            name = "VinFast BNI0311",
            address = "Bac Ninh",
            latitude = 21.1861,
            longitude = 106.0763,
            summary = "24/7",
            connectors = "60kW x 2, 7kW x 4",
            depotStatus = "Normal",
            powers = listOf(
                PowerPort(60_000L, "60kW", 0, 2, "60kW: 0/2"),
                PowerPort(7_000L, "7kW", 0, 4, "7kW: 0/4")
            ),
            totalAvailablePlugs = 0,
            totalPlugs = 6
        )

        val nowMs = 1_766_200_300_000L
        val dataSource = FakeTelemetryDataSource(
            chargingHandler = { _, _, _ ->
                Result.success(
                    StationTelemetry(
                        busyByKw = mapOf(60 to 1),
                        portsHtml = """<span class="port">60kW 1/2</span><span class="port">7kW 2/4</span>""",
                        maintPorts = 1,
                        depotMaint = false,
                        hasLiveTelemetry = true,
                        sourceTimestampMs = nowMs
                    )
                )
            }
        )

        val telemetryRepo = EvcsTelemetryRepository(
            dataSource = dataSource,
            ioDispatcher = dispatcher,
            availabilityStore = store,
            clockMs = { nowMs }
        )

        val snapResult = telemetryRepo.fetchStationTelemetrySnapshot(station)
        assertTrue(snapResult.isSuccess)
        val detailSnap = snapResult.getOrThrow()

        // portsHtml keeps 7kW: 2/4 and 60kW: 1/2
        val port7 = detailSnap.portStatuses.first { it.powerWatts == 7_000L }
        assertEquals(2, port7.availablePorts)
        assertEquals(4, port7.totalPorts)
        val port60 = detailSnap.portStatuses.first { it.powerWatts == 60_000L }
        assertEquals(1, port60.availablePorts)
        assertEquals(2, port60.totalPorts)

        // maintPorts tracked separately in unallocatedMaintenanceCount and published to store
        val stored = store.getSnapshot("C.BNI0311")
        assertNotNull(stored)
        assertEquals(AvailabilitySource.EVCS_CHARGING_PORTS_HTML, stored!!.source)
        assertEquals(1, stored.unallocatedMaintenanceCount)
        assertEquals(3, stored.totalAvailablePlugs)
        assertEquals(6, stored.totalPlugs)

        // Now simulate depotMaint = true -> forces 0 free plugs
        val maintTs = nowMs + 10_000L
        dataSource.chargingHandler = { _, _, _ ->
            Result.success(
                StationTelemetry(
                    busyByKw = mapOf(60 to 0),
                    portsHtml = """<span class="port">60kW 2/2</span><span class="port">7kW 4/4</span>""",
                    depotMaint = true,
                    maintPorts = 6,
                    hasLiveTelemetry = true,
                    sourceTimestampMs = maintTs
                )
            )
        }
        val maintResult = telemetryRepo.fetchStationTelemetrySnapshot(station)
        assertTrue(maintResult.isSuccess)
        val maintDetail = maintResult.getOrThrow()
        assertEquals(0, maintDetail.portStatuses.sumOf { it.availablePorts })
        assertEquals(DepotAvailabilityStatus.MAINTENANCE, store.getSnapshot("C.BNI0311")?.depotStatus)
    }

    @Test
    fun firestoreReconciliation_removesMaxOfInflationAndNormalizesOutOfService() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val storage = InMemorySessionStorage()
        val existingStale = Station(
            id = "C.CACHE1",
            name = "Stale Station",
            address = "Hanoi",
            latitude = 21.0285,
            longitude = 105.8542,
            summary = "24/7",
            connectors = "",
            powers = emptyList(),
            totalAvailablePlugs = 5,
            totalPlugs = 8,
            depotStatus = "Out of Service",
            addedAt = 1_700_000_000L
        )
        storage.putString(
            FirestoreFavoritesRepository.KEY_OFFLINE_FAVORITES,
            EvcsApiClient.json.encodeToString(listOf(existingStale))
        )

        val repo = FirestoreFavoritesRepository(
            remoteDataSource = FakeFirestoreDataSource(),
            localStorage = storage,
            ioDispatcher = dispatcher,
            coroutineScope = scope
        )
        advanceUntilIdle()

        val incomingWithoutPowers = existingStale.copy(
            powers = emptyList(),
            totalAvailablePlugs = 0,
            totalPlugs = 0,
            depotStatus = "Out of Service"
        )
        val updateResult = repo.updateEnrichedStations(listOf(incomingWithoutPowers), userId = null)
        assertTrue(updateResult.isSuccess)

        val reconciled = repo.favoritesState.value.first { it.id == "C.CACHE1" }
        assertEquals(0, reconciled.totalAvailablePlugs)
        assertEquals(0, reconciled.totalPlugs)
        assertEquals("OutOfService", reconciled.depotStatus)
    }

    @Test
    fun localCacheLoadedAtStartup_isImmediatelySupersededByLiveSearchData() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = StationAvailabilityStore(clockMs = { 1_766_200_000_000L })
        val storage = InMemorySessionStorage()
        val cachedStation = Station(
            id = "C.FAV01",
            name = "Cached Favorite",
            address = "Hanoi",
            latitude = 21.0285,
            longitude = 105.8542,
            summary = "24/7",
            connectors = "60kW x 2",
            powers = listOf(PowerPort(60_000L, "60kW", 2, 2, "60kW: 2/2")),
            totalAvailablePlugs = 2,
            totalPlugs = 2,
            depotStatus = "Normal"
        )
        storage.putString(
            EvcsRepository.KEY_OFFLINE_FAVORITES,
            EvcsApiClient.json.encodeToString(listOf(cachedStation))
        )

        val apiClient = FakeEvcsApiClient { _, _ ->
            Result.success(
                listOf(
                    makeSearchStation(
                        id = "C.FAV01",
                        name = "Live Favorite",
                        uToken = makeUToken(1_766_199_900_000L),
                        evsePowers = listOf(
                            EvsePowerRaw(type = 60_000L, numberOfAvailableEvse = 0, totalEvse = 2)
                        )
                    )
                )
            )
        }

        val repo = EvcsRepository(
            apiClient = apiClient,
            cacheStorage = storage,
            ioDispatcher = dispatcher,
            availabilityStore = store,
            eagerLoadCache = true,
            clockMs = { 1_766_200_000_000L }
        )

        val fromCache = store.getSnapshot("C.FAV01")
        assertNotNull(fromCache)
        assertEquals(AvailabilitySource.LOCAL_CACHE, fromCache!!.source)
        assertEquals(2, fromCache.totalAvailablePlugs)

        val liveResult = repo.searchNearbyVinFast(21.0285, 105.8542)
        assertTrue(liveResult.isSuccess)

        val afterLive = store.getSnapshot("C.FAV01")
        assertNotNull(afterLive)
        assertEquals(AvailabilitySource.EVCS_SEARCH, afterLive!!.source)
        assertEquals(0, afterLive.totalAvailablePlugs)
        assertEquals(0, liveResult.getOrThrow().first().totalAvailablePlugs)
    }
}
