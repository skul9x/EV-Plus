package com.evcs.favorites.domain.availability

import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.auth.AuthEngine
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
import com.evcs.favorites.data.routing.DrivingMetrics
import com.evcs.favorites.data.routing.MultiTierRoutingCoordinator
import com.evcs.favorites.data.routing.RoutingDestination
import com.evcs.favorites.data.routing.RoutingSettings
import com.evcs.favorites.data.telemetry.EvcsTelemetryDataSource
import com.evcs.favorites.domain.Station24hHistoryData
import com.evcs.favorites.domain.StationAccessTokens
import com.evcs.favorites.domain.StationPortStatus
import com.evcs.favorites.domain.StationTelemetry
import com.evcs.favorites.domain.location.LocationService
import com.evcs.favorites.domain.photo.StationPhotoProvider
import com.evcs.favorites.ui.state.FavoritesUiState
import com.evcs.favorites.ui.viewmodel.FavoritesViewModel
import com.evcs.favorites.ui.viewmodel.NearbyViewModel
import com.evcs.favorites.ui.viewmodel.StationDetailCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant

/**
 * Comprehensive verification test for Phase 05:
 * Cross-screen SSOT sync across NearbyViewModel, FavoritesViewModel, and StationDetailCoordinator.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CrossScreenAvailabilitySsotSyncTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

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

        override suspend fun fetchStationsRaw(
            latitude: Double,
            longitude: Double,
            radiusMeters: Int,
            maxResults: Int
        ): Result<HereEvStationsResponse> {
            fetchStationsRawCalls++
            return rawHandler(latitude, longitude, radiusMeters, maxResults)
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
        var fetchChargingCalls = 0

        override suspend fun fetchStationTokens(station: Station): Result<StationAccessTokens> =
            tokensHandler(station)

        override suspend fun fetchLiveCharging(
            stationId: String,
            chargeToken: String,
            isVin: Boolean
        ): Result<StationTelemetry> {
            fetchChargingCalls++
            return chargingHandler(stationId, chargeToken, isVin)
        }

        override suspend fun fetch24hHistoryData(
            stationId: String,
            apiToken: String
        ): Result<Station24hHistoryData> = Result.success(Station24hHistoryData.RawPoints(emptyList()))

        override suspend fun sendTelemetryUpdate(
            stationId: String,
            apiToken: String,
            totalBusy: Int,
            chargingKw: Map<Int, Int>,
            uToken: String?
        ): Result<Unit> = Result.success(Unit)
    }

    private class FakeFirestoreDataSource : FirestoreFavoritesDataSource {
        override suspend fun getFavoritesDocument(userId: String): Result<Map<String, Any>?> =
            Result.success(null)

        override suspend fun saveAllFavorites(
            userId: String,
            favoritesMap: Map<String, Any>,
            updatedAt: Long
        ): Result<Unit> = Result.success(Unit)

        override suspend fun saveAllFavorites(
            userId: String,
            favoritesMap: Map<String, Any>,
            updatedAt: Long,
            deletedMap: Map<String, Long>
        ): Result<Unit> = Result.success(Unit)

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

    private class FakeLocationService(
        private val coords: Pair<Double, Double>? = 21.18 to 106.07
    ) : LocationService(context = null) {
        override fun hasLocationPermission(): Boolean = true
        override suspend fun getFreshLocation(timeoutMs: Long): android.location.Location? = null
        override val latestCoordinates: Pair<Double, Double>? get() = coords
    }

    private class NoOpPhotoProvider : StationPhotoProvider {
        override suspend fun resolvePhotos(station: Station): List<String> = emptyList()
    }

    private class FakeRoutingCoordinator : MultiTierRoutingCoordinator() {
        override suspend fun calculateRoutes(
            originLat: Double,
            originLng: Double,
            destinations: List<RoutingDestination>,
            settings: RoutingSettings,
            forceRefresh: Boolean
        ): Map<String, DrivingMetrics> = emptyMap()
    }

    private fun buildSearchStation(
        id: String,
        name: String,
        epochSec: Long,
        depotStatus: String = "Normal",
        evsePowers: List<EvsePowerRaw>,
        lat: Double = 21.18,
        lon: Double = 106.07
    ) = SearchStationRaw(
        locationId = id,
        stationName = name,
        stationAddress = "Bac Ninh",
        latitude = lat,
        longitude = lon,
        evse = "VinFast",
        depotStatus = depotStatus,
        evsePowers = evsePowers,
        u = "${epochSec}.sig"
    )

    private fun makeStation(
        id: String,
        name: String,
        latitude: Double = 21.18,
        longitude: Double = 106.07,
        depotStatus: String = "Normal",
        powers: List<PowerPort> = emptyList(),
        totalAvailablePlugs: Int = powers.sumOf { it.availablePlugs },
        totalPlugs: Int = powers.sumOf { it.totalPlugs },
        connectors: String = ""
    ) = Station(
        id = id,
        name = name,
        address = "Bac Ninh",
        summary = "",
        connectors = connectors,
        latitude = latitude,
        longitude = longitude,
        evse = "VinFast",
        depotStatus = depotStatus,
        powers = powers,
        totalAvailablePlugs = totalAvailablePlugs,
        totalPlugs = totalPlugs
    )

    private fun assertSumInvariant(screenLabel: String, station: Station) {
        val sumAvail = station.powers.sumOf { it.availablePlugs }
        val sumTotal = station.powers.sumOf { it.totalPlugs }
        assertEquals(
            "$screenLabel totalAvailablePlugs must equal powers.sumOf",
            sumAvail,
            station.totalAvailablePlugs
        )
        assertEquals(
            "$screenLabel totalPlugs must equal powers.sumOf",
            sumTotal,
            station.totalPlugs
        )
    }

    private fun buildEnvironment(
        initialFavorites: List<Station> = emptyList(),
        searchHandler: suspend (Double, Double) -> Result<List<SearchStationRaw>> = { _, _ ->
            Result.success(emptyList())
        },
        hereRawHandler: suspend (Double, Double, Int, Int) -> Result<HereEvStationsResponse> = { _, _, _, _ ->
            Result.success(HereEvStationsResponse())
        },
        chargingHandler: suspend (String, String, Boolean) -> Result<StationTelemetry> = { _, _, _ ->
            Result.failure(IOException("unconfigured"))
        },
        clockMs: () -> Long = { 1_766_000_000_000L }
    ): Env {
        val sessionManager = SessionManager(InMemorySessionStorage())
        val authEngine = AuthEngine(sessionManager)
        val store = StationAvailabilityStore(clockMs = clockMs)
        val apiClient = FakeEvcsApiClient(searchHandler)
        val hereClient = FakeHereEvApiClient(hereRawHandler)
        val firestoreRepo = FirestoreFavoritesRepository(
            remoteDataSource = FakeFirestoreDataSource(),
            localStorage = InMemorySessionStorage(),
            authService = null
        )
        if (initialFavorites.isNotEmpty()) {
            firestoreRepo.saveCachedFavorites(initialFavorites)
        }
        val evcsRepo = EvcsRepository(
            apiClient = apiClient,
            cacheStorage = InMemorySessionStorage(),
            autoResolveCoordinates = false,
            firestoreFavoritesRepository = firestoreRepo,
            hereEvApiClient = hereClient,
            availabilityStore = store,
            clockMs = clockMs
        )
        val telemetryDs = FakeTelemetryDataSource(chargingHandler = chargingHandler)
        val telemetryRepo = EvcsTelemetryRepository(
            dataSource = telemetryDs,
            ioDispatcher = testDispatcher,
            availabilityStore = store,
            clockMs = clockMs
        )
        val locationService = FakeLocationService(null)
        val nearbyVm = NearbyViewModel(
            repository = evcsRepo,
            sessionManager = sessionManager,
            locationService = locationService,
            routingCoordinator = FakeRoutingCoordinator(),
            telemetryRepository = telemetryRepo,
            hereEvApiClient = hereClient,
            dispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            routingDebounceMs = 0L,
            photoProvider = NoOpPhotoProvider(),
            availabilityStore = store
        )
        val favoritesVm = FavoritesViewModel(
            repository = evcsRepo,
            authEngine = authEngine,
            locationService = locationService,
            dispatcher = testDispatcher,
            routingCoordinator = FakeRoutingCoordinator(),
            telemetryRepository = telemetryRepo,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            photoProvider = NoOpPhotoProvider(),
            availabilityStore = store
        )
        return Env(
            store = store,
            apiClient = apiClient,
            hereClient = hereClient,
            evcsRepo = evcsRepo,
            telemetryDs = telemetryDs,
            telemetryRepo = telemetryRepo,
            nearbyVm = nearbyVm,
            favoritesVm = favoritesVm
        )
    }

    private data class Env(
        val store: StationAvailabilityStore,
        val apiClient: FakeEvcsApiClient,
        val hereClient: FakeHereEvApiClient,
        val evcsRepo: EvcsRepository,
        val telemetryDs: FakeTelemetryDataSource,
        val telemetryRepo: EvcsTelemetryRepository,
        val nearbyVm: NearbyViewModel,
        val favoritesVm: FavoritesViewModel
    )

    @Test
    fun `C_BNI0311 search 5_10 then detail charging portsHtml 2_10 syncs Nearby Favorites and Detail with zero extra search calls`() = runTest(testDispatcher) {
        val baseTimeSec = 1_766_000_000L
        val chargingGate = CompletableDeferred<Unit>()
        val favStation = makeStation(
            id = "C.BNI0311",
            name = "VinFast BNI0311",
            powers = listOf(
                PowerPort(120_000L, "120kW", availablePlugs = 2, totalPlugs = 4),
                PowerPort(60_000L, "60kW", availablePlugs = 1, totalPlugs = 2),
                PowerPort(7_000L, "7kW", availablePlugs = 2, totalPlugs = 4)
            )
        )

        val env = buildEnvironment(
            initialFavorites = listOf(favStation),
            searchHandler = { _, _ ->
                Result.success(
                    listOf(
                        buildSearchStation(
                            id = "C.BNI0311",
                            name = "VinFast BNI0311",
                            epochSec = baseTimeSec,
                            evsePowers = listOf(
                                EvsePowerRaw(type = 120_000L, numberOfAvailableEvse = 2, totalEvse = 4),
                                EvsePowerRaw(type = 60_000L, numberOfAvailableEvse = 1, totalEvse = 2),
                                EvsePowerRaw(type = 7_000L, numberOfAvailableEvse = 2, totalEvse = 4)
                            )
                        )
                    )
                )
            },
            chargingHandler = { _, _, _ ->
                chargingGate.await()
                Result.success(
                    StationTelemetry(
                        portsHtml = """
                            <span class="pill">120kW 0/4</span>
                            <span class="pill">60kW 0/2</span>
                            <span class="pill">7kW 2/4</span>
                        """.trimIndent(),
                        sourceTimestampMs = (baseTimeSec + 60L) * 1000L,
                        fetchedAtMs = (baseTimeSec + 61L) * 1000L,
                        hasLiveTelemetry = true
                    )
                )
            },
            clockMs = { (baseTimeSec + 62L) * 1000L }
        )

        // 1. Nearby loads initial /search (5/10) while /charging is still gated
        env.nearbyVm.onLocationUpdated(21.18, 106.07).join()
        testDispatcher.scheduler.runCurrent()
        val searchCallsBeforeDetail = env.apiClient.searchCallCount

        val initialNearby = env.nearbyVm.uiState.value.top10DisplayStations.first { it.id == "C.BNI0311" }
        assertEquals(5, initialNearby.totalAvailablePlugs)
        assertEquals(10, initialNearby.totalPlugs)

        // 2. Open C.BNI0311 from Nearby -> release newer /charging portsHtml (2/10)
        val detailJob = env.nearbyVm.selectStationForDetail(initialNearby)
        chargingGate.complete(Unit)
        detailJob.join()
        advanceUntilIdle()

        // Zero extra /search calls!
        assertEquals(searchCallsBeforeDetail, env.apiClient.searchCallCount)

        val detailState = env.nearbyVm.stationDetailState.value
        val detailStation = detailState.station!!
        val nearbyStation = env.nearbyVm.uiState.value.top10DisplayStations.first { it.id == "C.BNI0311" }
        val nearbyRawStation = env.nearbyVm.uiState.value.rawStations.first { it.id == "C.BNI0311" }
        val favSuccess = env.favoritesVm.uiState.value as FavoritesUiState.Success
        val favoriteStation = favSuccess.stations.first { it.id == "C.BNI0311" }

        // All three screens simultaneously report 2/10 (DC 0/6, AC 2/4)
        for ((label, st) in listOf(
            "Detail" to detailStation,
            "Nearby top10" to nearbyStation,
            "Nearby raw" to nearbyRawStation,
            "Favorites" to favoriteStation
        )) {
            assertEquals("$label available", 2, st.totalAvailablePlugs)
            assertEquals("$label total", 10, st.totalPlugs)
            val byWatts = st.powers.associateBy { it.typeWatts }
            assertEquals("$label 120kW avail", 0, byWatts[120_000L]?.availablePlugs)
            assertEquals("$label 120kW total", 4, byWatts[120_000L]?.totalPlugs)
            assertEquals("$label 60kW avail", 0, byWatts[60_000L]?.availablePlugs)
            assertEquals("$label 60kW total", 2, byWatts[60_000L]?.totalPlugs)
            assertEquals("$label 7kW avail", 2, byWatts[7_000L]?.availablePlugs)
            assertEquals("$label 7kW total", 4, byWatts[7_000L]?.totalPlugs)
            assertSumInvariant(label, st)
        }
        assertEquals(3, detailState.portStatuses.size)
        assertEquals(2, detailState.portStatuses.sumOf { it.availablePorts })
        assertEquals(10, detailState.portStatuses.sumOf { it.totalPorts })
    }

    @Test
    fun `stale search response after newer charging portsHtml never overwrites Nearby Favorites or Detail`() = runTest(testDispatcher) {
        val baseTimeSec = 1_766_010_000L
        val favStation = makeStation(
            id = "C.BNI0311",
            name = "VinFast BNI0311"
        )
        val env = buildEnvironment(
            initialFavorites = listOf(favStation),
            searchHandler = { _, _ ->
                // Stale /search timestamp (older by 120s)
                Result.success(
                    listOf(
                        buildSearchStation(
                            id = "C.BNI0311",
                            name = "VinFast BNI0311",
                            epochSec = baseTimeSec - 120L,
                            evsePowers = listOf(
                                EvsePowerRaw(type = 120_000L, numberOfAvailableEvse = 4, totalEvse = 4),
                                EvsePowerRaw(type = 60_000L, numberOfAvailableEvse = 2, totalEvse = 2),
                                EvsePowerRaw(type = 7_000L, numberOfAvailableEvse = 4, totalEvse = 4)
                            )
                        )
                    )
                )
            },
            chargingHandler = { _, _, _ ->
                Result.success(
                    StationTelemetry(
                        portsHtml = """
                            <span class="pill">120kW 0/4</span>
                            <span class="pill">60kW 0/2</span>
                            <span class="pill">7kW 2/4</span>
                        """.trimIndent(),
                        sourceTimestampMs = baseTimeSec * 1000L,
                        fetchedAtMs = (baseTimeSec + 1L) * 1000L,
                        hasLiveTelemetry = true
                    )
                )
            },
            clockMs = { (baseTimeSec + 2L) * 1000L }
        )

        advanceUntilIdle()
        // Open Detail first -> publishes newer 2/10 snapshot at baseTimeSec
        env.nearbyVm.selectStationForDetail(favStation).join()
        advanceUntilIdle()
        assertEquals(2, env.nearbyVm.stationDetailState.value.station?.totalAvailablePlugs)

        // Now stale /search arrives with 10/10 at baseTimeSec - 120s
        env.nearbyVm.onLocationUpdated(21.18, 106.07).join()
        advanceUntilIdle()

        assertEquals(2, env.nearbyVm.stationDetailState.value.station?.totalAvailablePlugs)
        assertEquals(2, env.nearbyVm.uiState.value.top10DisplayStations.first().totalAvailablePlugs)
        assertEquals(2, (env.favoritesVm.uiState.value as FavoritesUiState.Success).stations.first().totalAvailablePlugs)
        assertSumInvariant("Detail", env.nearbyVm.stationDetailState.value.station!!)
        assertSumInvariant("Nearby", env.nearbyVm.uiState.value.top10DisplayStations.first())
        assertSumInvariant("Favorites", (env.favoritesVm.uiState.value as FavoritesUiState.Success).stations.first())
    }

    @Test
    fun `unverified station while isLoadingTelemetry is true never fabricates 1_1 or corrupts Favorites or Nearby`() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Result<StationTelemetry>>()
        val unverified = makeStation(
            id = "C.UNVER01",
            name = "Unverified Station",
            depotStatus = "Unknown",
            powers = listOf(PowerPort(typeWatts = 60_000L, label = "60kW", availablePlugs = 0, totalPlugs = 0)),
            totalAvailablePlugs = 0,
            totalPlugs = 0,
            connectors = "DC 60kW"
        )

        val env = buildEnvironment(
            initialFavorites = listOf(unverified),
            chargingHandler = { _, _, _ -> gate.await() }
        )
        advanceUntilIdle()

        // Open Detail Sheet while /charging is still suspended (isLoadingTelemetry == true)
        env.favoritesVm.selectStationForDetail(unverified)
        val midState = env.favoritesVm.stationDetailState.value
        assertTrue("Expected isLoadingTelemetry == true", midState.isLoadingTelemetry)
        // Must NEVER fabricate synthetic 1/1
        assertTrue(
            "Initial portStatuses must never contain synthetic 1/1",
            midState.portStatuses.none { it.totalPorts == 1 && it.availablePorts == 1 }
        )
        assertEquals(0, midState.portStatuses.sumOf { it.totalPorts })
        assertEquals(0, midState.portStatuses.sumOf { it.availablePorts })

        // Favorites list must remain uncorrupted (0/0)
        val favMid = (env.favoritesVm.uiState.value as FavoritesUiState.Success).stations.first()
        assertEquals(0, favMid.totalPlugs)
        assertEquals(0, favMid.totalAvailablePlugs)
        assertEquals(null, env.store.getSnapshot("C.UNVER01"))

        gate.complete(Result.failure(SocketTimeoutException("timeout")))
        advanceUntilIdle()
        assertEquals(0, env.favoritesVm.stationDetailState.value.portStatuses.sumOf { it.totalPorts })
    }

    @Test
    fun `charging failure and timeout preserve existing valid snapshot across Nearby Favorites and Detail`() = runTest(testDispatcher) {
        val baseTimeSec = 1_766_020_000L
        val favStation = makeStation(
            id = "C.KEEP01",
            name = "Keep Station"
        )
        val env = buildEnvironment(
            initialFavorites = listOf(favStation),
            searchHandler = { _, _ ->
                Result.success(
                    listOf(
                        buildSearchStation(
                            id = "C.KEEP01",
                            name = "Keep Station",
                            epochSec = baseTimeSec,
                            evsePowers = listOf(
                                EvsePowerRaw(type = 120_000L, numberOfAvailableEvse = 3, totalEvse = 4)
                            )
                        )
                    )
                )
            },
            chargingHandler = { _, _, _ -> Result.failure(SocketTimeoutException("Read timed out")) },
            clockMs = { (baseTimeSec + 5L) * 1000L }
        )

        env.nearbyVm.onLocationUpdated(21.18, 106.07).join()
        advanceUntilIdle()

        val nearbyBefore = env.nearbyVm.uiState.value.top10DisplayStations.first()
        assertEquals(3, nearbyBefore.totalAvailablePlugs)
        assertEquals(4, nearbyBefore.totalPlugs)

        env.nearbyVm.selectStationForDetail(nearbyBefore).join()
        advanceUntilIdle()

        assertEquals(3, env.nearbyVm.stationDetailState.value.station?.totalAvailablePlugs)
        assertEquals(4, env.nearbyVm.stationDetailState.value.station?.totalPlugs)
        assertEquals(3, env.nearbyVm.stationDetailState.value.portStatuses.sumOf { it.availablePorts })
        assertEquals(3, env.nearbyVm.uiState.value.top10DisplayStations.first().totalAvailablePlugs)
        assertEquals(3, (env.favoritesVm.uiState.value as FavoritesUiState.Success).stations.first().totalAvailablePlugs)
    }

    @Test
    fun `C_BNI0018 3_5kW and C_BNI0324 7kW 0_8 render identical exact wattage totals across all three screens`() = runTest(testDispatcher) {
        val baseTimeSec = 1_766_030_000L
        val st18 = makeStation(
            id = "C.BNI0018",
            name = "BNI0018"
        )
        val st324 = makeStation(
            id = "C.BNI0324",
            name = "BNI0324",
            latitude = 21.181,
            longitude = 106.071
        )

        val env = buildEnvironment(
            initialFavorites = listOf(st18, st324),
            searchHandler = { _, _ ->
                Result.success(
                    listOf(
                        buildSearchStation(
                            id = "C.BNI0018",
                            name = "BNI0018",
                            epochSec = baseTimeSec,
                            evsePowers = listOf(
                                EvsePowerRaw(type = 3_500L, numberOfAvailableEvse = 2, totalEvse = 2)
                            )
                        ),
                        buildSearchStation(
                            id = "C.BNI0324",
                            name = "BNI0324",
                            epochSec = baseTimeSec,
                            evsePowers = listOf(
                                EvsePowerRaw(
                                    type = 7_000L,
                                    numberOfAvailableEvse = 0,
                                    totalEvse = 8,
                                    totalCharging = 8
                                )
                            ),
                            lat = 21.181,
                            lon = 106.071
                        )
                    )
                )
            },
            clockMs = { (baseTimeSec + 5L) * 1000L }
        )

        env.nearbyVm.onLocationUpdated(21.18, 106.07).join()
        advanceUntilIdle()

        // Inspect C.BNI0018 across all 3 screens (AC-only station lives in rawStations under default DC filter)
        val n18 = env.nearbyVm.uiState.value.rawStations.first { it.id == "C.BNI0018" }
        env.nearbyVm.selectStationForDetail(n18).join()
        advanceUntilIdle()
        val d18 = env.nearbyVm.stationDetailState.value.station!!
        val f18 = (env.favoritesVm.uiState.value as FavoritesUiState.Success).stations.first { it.id == "C.BNI0018" }

        for ((label, st) in listOf("Nearby" to n18, "Detail" to d18, "Favorites" to f18)) {
            assertEquals("$label BNI0018 avail", 2, st.totalAvailablePlugs)
            assertEquals("$label BNI0018 total", 2, st.totalPlugs)
            assertEquals("$label BNI0018 watts", listOf(3_500L), st.powers.map { it.typeWatts })
            assertEquals("$label BNI0018 label", listOf("3.5kW"), st.powers.map { it.label })
            assertSumInvariant("$label BNI0018", st)
        }
        assertEquals(listOf(3_500L), env.nearbyVm.stationDetailState.value.portStatuses.map { it.powerWatts })

        // Inspect C.BNI0324 across all 3 screens
        val n324 = env.nearbyVm.uiState.value.rawStations.first { it.id == "C.BNI0324" }
        env.nearbyVm.selectStationForDetail(n324).join()
        advanceUntilIdle()
        val d324 = env.nearbyVm.stationDetailState.value.station!!
        val f324 = (env.favoritesVm.uiState.value as FavoritesUiState.Success).stations.first { it.id == "C.BNI0324" }

        for ((label, st) in listOf("Nearby" to n324, "Detail" to d324, "Favorites" to f324)) {
            assertEquals("$label BNI0324 avail", 0, st.totalAvailablePlugs)
            assertEquals("$label BNI0324 total", 8, st.totalPlugs)
            assertEquals("$label BNI0324 status", "Occupied", st.depotStatus)
            assertEquals("$label BNI0324 watts", listOf(7_000L), st.powers.map { it.typeWatts })
            assertSumInvariant("$label BNI0324", st)
        }
    }

    @Test
    fun `HERE OutOfService fallback station projects identically as OutOfService with 0 free across all three screens`() = runTest(testDispatcher) {
        val ts = Instant.parse("2026-12-20T07:00:00Z")
        val favHere = makeStation(
            id = "C.OOS01",
            name = "OOS Station",
            powers = listOf(PowerPort(60_000L, "60kW", availablePlugs = 2, totalPlugs = 2))
        )

        val hereStation = HereEvStation(
            id = "here_oos_1",
            cpoId = "C.OOS01",
            name = "OOS Station",
            position = HerePosition(21.18, 106.07),
            lastUpdateTimestamp = ts.toString(),
            connectors = HereConnectorsContainer(
                connector = listOf(
                    HereConnector(
                        maxPowerLevel = 60.0,
                        powerType = "DC",
                        connectorType = HereConnectorType(id = "CCS2", name = "CCS2"),
                        connectorStatuses = HereConnectorStatusesContainer(
                            connectorStatus = listOf(
                                HereConnectorStatus(state = "OUT_OF_SERVICE", lastUpdateTimestamp = ts.toString()),
                                HereConnectorStatus(state = "OUT_OF_SERVICE", lastUpdateTimestamp = ts.toString())
                            )
                        )
                    )
                )
            )
        )

        val env = buildEnvironment(
            initialFavorites = listOf(favHere),
            searchHandler = { _, _ -> Result.failure(IOException("EVCS 403 Forbidden")) },
            hereRawHandler = { _, _, _, _ ->
                Result.success(HereEvStationsResponse(evStations = HereEvStationsList(evStation = listOf(hereStation))))
            },
            clockMs = { ts.toEpochMilli() + 5_000L }
        )

        env.nearbyVm.onLocationUpdated(21.18, 106.07).join()
        advanceUntilIdle()
        val hereCallsBeforeDetail = env.hereClient.fetchStationsRawCalls
        assertTrue("Expected at least 1 HERE fetchStationsRaw fallback call", hereCallsBeforeDetail >= 1)

        val nearbyOos = env.nearbyVm.uiState.value.rawStations.first {
            canonicalStationId(it.id) == canonicalStationId("C.OOS01")
        }
        env.nearbyVm.selectStationForDetail(nearbyOos).join()
        advanceUntilIdle()
        assertEquals(hereCallsBeforeDetail, env.hereClient.fetchStationsRawCalls)

        val detailOos = env.nearbyVm.stationDetailState.value.station!!
        val favOos = (env.favoritesVm.uiState.value as FavoritesUiState.Success).stations.first {
            canonicalStationId(it.id) == canonicalStationId("C.OOS01")
        }

        for ((label, st) in listOf("Nearby" to nearbyOos, "Detail" to detailOos, "Favorites" to favOos)) {
            assertEquals("$label status", "OutOfService", st.depotStatus)
            assertEquals("$label available", 0, st.totalAvailablePlugs)
            assertEquals("$label total", 2, st.totalPlugs)
            assertSumInvariant("$label OOS", st)
        }
    }

    @Test
    fun `legacy updateStationWithTelemetry preserves sum invariant and external store update syncs open detail sheet`() = runTest(testDispatcher) {
        val baseTimeSec = 1_766_040_000L
        val station = makeStation(
            id = "C.SYNC99",
            name = "Sync Station",
            powers = listOf(
                PowerPort(120_000L, "120kW", availablePlugs = 2, totalPlugs = 2),
                PowerPort(60_000L, "60kW", availablePlugs = 1, totalPlugs = 2)
            )
        )
        val env = buildEnvironment(
            initialFavorites = listOf(station),
            clockMs = { baseTimeSec * 1000L }
        )
        advanceUntilIdle()

        // Partial update via legacy helper: 120kW stays 2/2, 60kW updates to 0/2 -> total must be 2/4 (sumOf)
        env.favoritesVm.updateStationWithTelemetry(
            "C.SYNC99",
            listOf(StationPortStatus(kw = 60, availablePorts = 0, totalPorts = 2, busyCount = 2, powerWatts = 60_000L))
        )
        val legacyUpdated = (env.favoritesVm.uiState.value as FavoritesUiState.Success).stations.first()
        assertEquals(2, legacyUpdated.totalAvailablePlugs)
        assertEquals(4, legacyUpdated.totalPlugs)
        assertSumInvariant("Favorites legacy update", legacyUpdated)

        // Open Detail Sheet on C.SYNC99
        env.favoritesVm.selectStationForDetail(legacyUpdated)
        advanceUntilIdle()
        assertNotNull(env.favoritesVm.stationDetailCoordinator.storeObserverJob)

        // External update published directly into store (e.g. from Nearby refresh) syncs open Detail Sheet
        val externalSnapshot = StationAvailabilityAdapters.fromSearchStation(
            buildSearchStation(
                id = "C.SYNC99",
                name = "Sync Station",
                epochSec = baseTimeSec + 30L,
                evsePowers = listOf(
                    EvsePowerRaw(type = 120_000L, numberOfAvailableEvse = 0, totalEvse = 2),
                    EvsePowerRaw(type = 60_000L, numberOfAvailableEvse = 1, totalEvse = 2)
                )
            ),
            fetchedAtMs = (baseTimeSec + 31L) * 1000L
        )
        env.store.publish(externalSnapshot)
        advanceUntilIdle()

        assertEquals(1, env.favoritesVm.stationDetailState.value.station?.totalAvailablePlugs)
        assertEquals(4, env.favoritesVm.stationDetailState.value.station?.totalPlugs)
        assertEquals(1, (env.favoritesVm.uiState.value as FavoritesUiState.Success).stations.first().totalAvailablePlugs)

        // Dismiss cancels store observer cleanly
        env.favoritesVm.dismissStationDetail()
        assertEquals(null, env.favoritesVm.stationDetailCoordinator.storeObserverJob)
    }
}
