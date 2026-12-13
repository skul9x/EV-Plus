package com.evcs.favorites.ui.viewmodel

import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.auth.AuthEngine
import com.evcs.favorites.data.auth.FakeAuthService
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.SessionManager
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.SearchStationRaw
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.network.here.HereEvApiClient
import com.evcs.favorites.data.repository.EvcsRepository
import com.evcs.favorites.data.repository.EvcsTelemetryRepository
import com.evcs.favorites.data.repository.FirestoreFavoritesDataSource
import com.evcs.favorites.data.repository.FirestoreFavoritesRepository
import com.evcs.favorites.data.repository.StationDetailTelemetrySnapshot
import com.evcs.favorites.data.routing.DrivingMetrics
import com.evcs.favorites.data.routing.MultiTierRoutingCoordinator
import com.evcs.favorites.data.routing.RoutingDestination
import com.evcs.favorites.data.routing.RoutingSettings
import com.evcs.favorites.data.telemetry.EvcsTelemetryDataSource
import com.evcs.favorites.domain.StationAccessTokens
import com.evcs.favorites.domain.StationPortStatus
import com.evcs.favorites.domain.StationTelemetry
import com.evcs.favorites.ui.state.FavoritesUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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

@OptIn(ExperimentalCoroutinesApi::class)
class FavoritesHereFallbackAndConcurrencyResilienceTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var sessionStorage: InMemorySessionStorage
    private lateinit var sessionManager: SessionManager
    private lateinit var fakeEvcsApiClient: FakeEvcsApiClient
    private lateinit var fakeHereEvApiClient: FakeHereEvApiClient
    private lateinit var fakeTelemetryRepo: FakeTelemetryRepository
    private lateinit var fakeRoutingCoordinator: FakeRoutingCoordinator
    private lateinit var fakeFirestoreRemote: FakeFirestoreFavoritesDataSource
    private lateinit var firestoreRepo: FirestoreFavoritesRepository
    private lateinit var authEngine: AuthEngine

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        sessionStorage = InMemorySessionStorage()
        sessionManager = SessionManager(sessionStorage)
        fakeEvcsApiClient = FakeEvcsApiClient(sessionManager)
        fakeHereEvApiClient = FakeHereEvApiClient()
        fakeTelemetryRepo = FakeTelemetryRepository(sessionManager, testDispatcher)
        fakeRoutingCoordinator = FakeRoutingCoordinator()
        fakeFirestoreRemote = FakeFirestoreFavoritesDataSource()
        firestoreRepo = FirestoreFavoritesRepository(
            remoteDataSource = fakeFirestoreRemote,
            localStorage = InMemorySessionStorage(),
            authService = FakeAuthService(),
            ioDispatcher = testDispatcher
        )
        authEngine = AuthEngine(sessionManager = sessionManager)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ---------------------------------------------------------------------------------------------
    // Fakes
    // ---------------------------------------------------------------------------------------------

    class FakeEvcsApiClient(sessionManager: SessionManager) : EvcsApiClient(sessionManager = sessionManager) {
        var searchCallCount = 0
        var searchResultProvider: suspend (Double, Double) -> Result<List<SearchStationRaw>> = { _, _ ->
            Result.success(emptyList())
        }

        override suspend fun searchStations(
            latitude: Double,
            longitude: Double,
            token: String,
            wattageTypes: List<String>?
        ): Result<List<SearchStationRaw>> {
            searchCallCount++
            return searchResultProvider(latitude, longitude)
        }
    }

    class FakeHereEvApiClient : HereEvApiClient() {
        var fetchNearbyCount = 0
        var fetchByIdCalls = mutableListOf<String>()
        var nearbyResultProvider: suspend (Double, Double) -> Result<List<Station>> = { _, _ ->
            Result.success(emptyList())
        }
        var byIdResultProvider: suspend (String, Double, Double) -> Result<Station?> = { _, _, _ ->
            Result.success(null)
        }

        override suspend fun fetchNearbyStations(
            latitude: Double,
            longitude: Double,
            radiusMeters: Int,
            dcOnly: Boolean,
            maxResults: Int
        ): Result<List<Station>> {
            fetchNearbyCount++
            return nearbyResultProvider(latitude, longitude)
        }

        override suspend fun fetchStationById(
            stationId: String,
            latitude: Double,
            longitude: Double,
            radiusMeters: Int,
            dcOnly: Boolean
        ): Result<Station?> {
            fetchByIdCalls.add(stationId)
            return byIdResultProvider(stationId, latitude, longitude)
        }
    }

    class FakeTelemetryRepository(
        sessionManager: SessionManager,
        ioDispatcher: kotlinx.coroutines.CoroutineDispatcher
    ) : EvcsTelemetryRepository(
        dataSource = EvcsTelemetryDataSource(sessionManager = sessionManager, ioDispatcher = ioDispatcher),
        ioDispatcher = ioDispatcher
    ) {
        val snapshotCalls = mutableListOf<String>()
        var snapshotProvider: suspend (Station) -> Result<StationDetailTelemetrySnapshot> = {
            Result.failure(IOException("Not configured"))
        }

        override suspend fun fetchStationTelemetrySnapshot(
            station: Station,
            totalPorts: Int
        ): Result<StationDetailTelemetrySnapshot> {
            snapshotCalls.add(station.id)
            return snapshotProvider(station)
        }
    }

    class FakeRoutingCoordinator : MultiTierRoutingCoordinator() {
        var calculateCalls = 0
        var metricsProvider: suspend (List<RoutingDestination>) -> Map<String, DrivingMetrics> = { destinations ->
            destinations.associate { dest ->
                dest.id to DrivingMetrics(distanceMeters = 2500L, durationSeconds = 300L)
            }
        }

        override suspend fun calculateRoutes(
            originLat: Double,
            originLng: Double,
            destinations: List<RoutingDestination>,
            settings: RoutingSettings,
            forceRefresh: Boolean
        ): Map<String, DrivingMetrics> {
            calculateCalls++
            return metricsProvider(destinations)
        }
    }

    class FakeFirestoreFavoritesDataSource : FirestoreFavoritesDataSource {
        override suspend fun getFavoritesDocument(userId: String): Result<Map<String, Any>?> =
            Result.success(null)

        override suspend fun saveAllFavorites(
            userId: String,
            favoritesMap: Map<String, Any>,
            updatedAt: Long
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

    private fun createRepository(scope: TestScope): EvcsRepository {
        return EvcsRepository(
            apiClient = fakeEvcsApiClient,
            ioDispatcher = testDispatcher,
            firestoreFavoritesRepository = firestoreRepo,
            coroutineScope = scope,
            hereEvApiClient = fakeHereEvApiClient
        )
    }

    private fun createViewModel(repository: EvcsRepository): FavoritesViewModel {
        return FavoritesViewModel(
            repository = repository,
            authEngine = authEngine,
            dispatcher = testDispatcher,
            routingCoordinator = fakeRoutingCoordinator,
            telemetryRepository = fakeTelemetryRepo,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
    }

    private fun sampleStation(
        id: String = "C.HNI0001",
        name: String = "VinFast Royal City",
        address: String = "72A Nguyen Trai",
        lat: Double = 21.0031,
        lon: Double = 105.8154,
        depotStatus: String = "Normal",
        powers: List<PowerPort> = listOf(
            PowerPort(60_000L, "60kW", availablePlugs = 2, totalPlugs = 4)
        ),
        images: List<String> = listOf("https://cdn.evcs.vn/royal.jpg")
    ): Station {
        return Station(
            id = id,
            name = name,
            address = address,
            latitude = lat,
            longitude = lon,
            summary = "24/7",
            connectors = powers.joinToString(", ") { it.label },
            depotStatus = depotStatus,
            powers = powers,
            totalAvailablePlugs = powers.sumOf { it.availablePlugs },
            totalPlugs = powers.sumOf { it.totalPlugs },
            images = images,
            image = images.firstOrNull()
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Repository: Cluster Fallback & Awaited Refresh
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `enrichFavoritesFromClusterSearch falls back to HereEvApiClient on EVCS 403 and open breaker preserving authentic names and photos`() = runTest(testDispatcher) {
        val repo = createRepository(this)
        val fav = sampleStation(
            id = "C.HNI0001",
            name = "VinFast Royal City Authentic",
            address = "",
            depotStatus = "Unknown",
            powers = emptyList(),
            images = listOf("https://cdn.evcs.vn/authentic.jpg")
        )

        fakeEvcsApiClient.searchResultProvider = { _, _ ->
            Result.failure(IOException("HTTP 403 Forbidden: Cloudflare challenge"))
        }
        fakeHereEvApiClient.nearbyResultProvider = { _, _ ->
            Result.success(
                listOf(
                    sampleStation(
                        id = "C.HNI0001",
                        name = "VinFast - 72A Nguyen Trai", // generic HERE name
                        address = "72A Nguyen Trai, Thanh Xuan",
                        depotStatus = "Normal",
                        powers = listOf(
                            PowerPort(120_000L, "120kW", availablePlugs = 3, totalPlugs = 4)
                        ),
                        images = emptyList()
                    )
                )
            )
        }

        val enriched = repo.enrichFavoritesFromClusterSearch(listOf(fav), 21.0031, 105.8154)

        assertEquals(1, enriched.size)
        val result = enriched.first()
        assertTrue("Circuit breaker should trip on 403", repo.isCircuitBreakerOpen())
        assertEquals(1, fakeEvcsApiClient.searchCallCount)
        assertEquals(1, fakeHereEvApiClient.fetchNearbyCount)
        // Authentic name & existing photo must be preserved
        assertEquals("VinFast Royal City Authentic", result.name)
        assertEquals(listOf("https://cdn.evcs.vn/authentic.jpg"), result.images)
        // Address, powers, depotStatus enriched from HERE fallback
        assertEquals("72A Nguyen Trai, Thanh Xuan", result.address)
        assertEquals("Normal", result.depotStatus)
        assertEquals(3, result.totalAvailablePlugs)
        assertEquals(4, result.totalPlugs)

        // Second call while circuit breaker is open must bypass EVCS completely
        repo.enrichFavoritesFromClusterSearch(listOf(fav), 21.0031, 105.8154)
        assertEquals(1, fakeEvcsApiClient.searchCallCount)
        assertEquals(2, fakeHereEvApiClient.fetchNearbyCount)
    }

    @Test
    fun `refreshFavorites awaits bounded cluster enrichment before returning updated stations`() = runTest(testDispatcher) {
        val repo = createRepository(this)
        val incompleteStation = sampleStation(
            id = "C.BNI0012",
            name = "C.BNI0012", // ID-only name triggers needsEnrichment
            address = "",
            depotStatus = "Unknown",
            powers = emptyList(),
            images = emptyList()
        )
        firestoreRepo.saveCachedFavorites(listOf(incompleteStation))
        // Populate in-memory state via getFavorites first or directly
        val gate = CompletableDeferred<Unit>()
        fakeEvcsApiClient.searchResultProvider = { _, _ ->
            gate.await()
            Result.success(emptyList())
        }
        fakeEvcsApiClient.searchResultProvider = { _, _ ->
            delay(50)
            Result.failure(IOException("HTTP 403 Forbidden"))
        }
        fakeHereEvApiClient.nearbyResultProvider = { _, _ ->
            delay(50)
            Result.success(
                listOf(
                    sampleStation(
                        id = "C.BNI0012",
                        name = "VinFast Dabaco Que Vo",
                        address = "Pho Moi, Bac Ninh",
                        depotStatus = "Normal",
                        powers = listOf(PowerPort(60_000L, "60kW", availablePlugs = 2, totalPlugs = 2)),
                        images = emptyList()
                    )
                )
            )
        }

        val result = repo.refreshFavorites(userLat = 21.1452, userLon = 106.1522)
        assertTrue(result.isSuccess)
        val stations = result.getOrThrow()
        assertEquals(1, stations.size)
        // Returned result must already contain enriched data (awaited before returning)
        assertEquals("Dabaco Que Vo", stations.first().name)
        assertEquals("Pho Moi, Bac Ninh", stations.first().address)
        assertEquals(2, stations.first().totalPlugs)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. ViewModel: Routing vs. Telemetry Concurrency Race Safety
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `concurrent executeRoutingPipeline and enrichFavoritesWithTelemetry preserve both drivingMetrics and live port counts`() = runTest(testDispatcher) {
        val repo = createRepository(this)
        val initialStation = sampleStation(
            id = "C.HNI0001",
            powers = listOf(PowerPort(60_000L, "60kW", availablePlugs = 1, totalPlugs = 4)),
            depotStatus = "Normal"
        )
        firestoreRepo.saveCachedFavorites(listOf(initialStation))

        val routingGate = CompletableDeferred<Unit>()
        fakeRoutingCoordinator.metricsProvider = { destinations ->
            routingGate.await() // Hold routing until telemetry finishes!
            destinations.associate {
                it.id to DrivingMetrics(distanceMeters = 3200L, durationSeconds = 420L)
            }
        }
        fakeTelemetryRepo.snapshotProvider = { st ->
            Result.success(
                StationDetailTelemetrySnapshot(
                    tokens = StationAccessTokens("ct", "at", null),
                    telemetry = StationTelemetry(busyByKw = mapOf(60 to 0)),
                    portStatuses = listOf(StationPortStatus(kw = 60, availablePorts = 4, totalPorts = 4, busyCount = 0)),
                    stats24h = null
                )
            )
        }

        val vm = createViewModel(repo)
        advanceUntilIdle()

        // Launch telemetry + delayed routing concurrently
        val telemetryJob = vm.enrichFavoritesWithTelemetry(listOf(initialStation), forceRefresh = true)
        val routingJob = vm.executeRoutingPipeline(listOf(initialStation), 21.0, 105.8, forceRefresh = true)

        telemetryJob.join()
        // Telemetry has updated live plugs to 4/4 before routing finishes
        val midState = vm.uiState.value as FavoritesUiState.Success
        assertEquals(4, midState.stations.first().totalAvailablePlugs)

        // Now let delayed routing finish; CAS patch must NOT wipe out the 4/4 live telemetry!
        routingGate.complete(Unit)
        routingJob.join()
        advanceUntilIdle()

        val finalState = vm.uiState.value as FavoritesUiState.Success
        val finalStation = finalState.stations.first()
        assertEquals(4, finalStation.totalAvailablePlugs)
        assertEquals(4, finalStation.totalPlugs)
        assertNotNull(finalStation.drivingMetrics)
        assertEquals(3200L, finalStation.drivingMetrics?.distanceMeters)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. ViewModel: Complete Power-Tier & depotStatus Synchronization
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `updateStationWithTelemetry reconciles newly discovered kW tiers descending and updates depotStatus coherently`() = runTest(testDispatcher) {
        val repo = createRepository(this)
        val station = sampleStation(
            id = "C.HNI0001",
            depotStatus = "Unknown",
            powers = listOf(PowerPort(60_000L, "60kW", availablePlugs = 0, totalPlugs = 2))
        )
        firestoreRepo.saveCachedFavorites(listOf(station))
        val vm = createViewModel(repo)
        advanceUntilIdle()

        // Report 60kW (0/2) + newly discovered 120kW (2/2) -> Normal, 120kW first
        vm.updateStationWithTelemetry(
            "C.HNI0001",
            listOf(
                StationPortStatus(kw = 60, availablePorts = 0, totalPorts = 2, busyCount = 2),
                StationPortStatus(kw = 120, availablePorts = 2, totalPorts = 2, busyCount = 0)
            )
        )
        var updated = (vm.uiState.value as FavoritesUiState.Success).stations.first()
        assertEquals("Normal", updated.depotStatus)
        assertEquals(2, updated.totalAvailablePlugs)
        assertEquals(4, updated.totalPlugs)
        assertEquals(listOf(120_000L, 60_000L), updated.powers.map { it.typeWatts })

        // Report all occupied -> Occupied
        vm.updateStationWithTelemetry(
            "C.HNI0001",
            listOf(
                StationPortStatus(kw = 120, availablePorts = 0, totalPorts = 2, busyCount = 2),
                StationPortStatus(kw = 60, availablePorts = 0, totalPorts = 2, busyCount = 2)
            )
        )
        updated = (vm.uiState.value as FavoritesUiState.Success).stations.first()
        assertEquals("Occupied", updated.depotStatus)
        assertEquals(0, updated.totalAvailablePlugs)
        assertEquals(4, updated.totalPlugs)

        // Maintaining status must be preserved even when ports are 0 available
        val maintainingStation = station.copy(id = "C.MAINT", depotStatus = "Maintaining")
        firestoreRepo.addFavoriteStation(maintainingStation, userId = null)
        advanceUntilIdle()
        vm.updateStationWithTelemetry(
            "C.MAINT",
            listOf(StationPortStatus(kw = 60, availablePorts = 0, totalPorts = 2, busyCount = 2))
        )
        val maintUpdated = (vm.uiState.value as FavoritesUiState.Success).stations.first { it.id == "C.MAINT" }
        assertEquals("Maintaining", maintUpdated.depotStatus)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. ViewModel: Per-Station HERE Fallback & TTL Freshness Gating
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `enrichFavoritesWithTelemetry falls back to HERE fetchStationById for 403, here_, and AC stations with TTL throttling and forceRefresh bypass`() = runTest(testDispatcher) {
        val repo = createRepository(this)
        val evcsBlockedStation = sampleStation(id = "C.HNI0010", lat = 21.01, lon = 105.81)
        val herePrefixedStation = sampleStation(id = "here_vf_001", lat = 21.02, lon = 105.82)
        val acOnlyStation = sampleStation(
            id = "C.AC001",
            lat = 21.03,
            lon = 105.83,
            powers = listOf(PowerPort(11_000L, "11kW", availablePlugs = 1, totalPlugs = 2))
        )
        val allStations = listOf(evcsBlockedStation, herePrefixedStation, acOnlyStation)
        firestoreRepo.saveCachedFavorites(allStations)

        fakeTelemetryRepo.snapshotProvider = {
            Result.failure(IOException("HTTP 403 Forbidden"))
        }
        fakeHereEvApiClient.byIdResultProvider = { stationId, _, _ ->
            Result.success(
                sampleStation(
                    id = stationId,
                    powers = listOf(PowerPort(60_000L, "60kW", availablePlugs = 3, totalPlugs = 4))
                )
            )
        }

        val vm = createViewModel(repo)
        var currentNow = 100_000L
        vm.timeProvider = { currentNow }
        advanceUntilIdle()

        // Initial enrichment during init ran at t = 100_000L
        // EVCS should only be called for C.HNI0010 (not here_ or AC-only)
        assertTrue(fakeTelemetryRepo.snapshotCalls.contains("C.HNI0010"))
        assertTrue(!fakeTelemetryRepo.snapshotCalls.contains("here_vf_001"))
        assertTrue(!fakeTelemetryRepo.snapshotCalls.contains("C.AC001"))
        // All 3 should fall back to HERE fetchStationById
        assertEquals(3, fakeHereEvApiClient.fetchByIdCalls.size)

        // Tab activation within TTL (t + 30s < 60s) should be throttled (no new calls)
        currentNow += 30_000L
        vm.onFavoritesTabActivated().join()
        assertEquals(3, fakeHereEvApiClient.fetchByIdCalls.size)

        // Explicit refresh bypasses TTL even within 30s
        vm.refresh().join()
        advanceUntilIdle()
        assertEquals(6, fakeHereEvApiClient.fetchByIdCalls.size)

        // After TTL expires (+61s), tab activation enriches again
        currentNow += 61_000L
        vm.onFavoritesTabActivated().join()
        assertEquals(9, fakeHereEvApiClient.fetchByIdCalls.size)
    }

    // ---------------------------------------------------------------------------------------------
    // 5. ViewModel: Resilient repository.favoritesState Collector
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `favoritesState collector handles emissions during Loading, preserves fresher in-memory metrics, and enriches new stations`() = runTest(testDispatcher) {
        val repo = createRepository(this)
        val s1 = sampleStation(
            id = "C.HNI0001",
            powers = listOf(PowerPort(60_000L, "60kW", availablePlugs = 4, totalPlugs = 4)),
            images = listOf("https://cdn.evcs.vn/s1.jpg")
        )
        val s2New = sampleStation(
            id = "C.HNI0002",
            lat = 21.05,
            lon = 105.85,
            powers = emptyList(),
            images = emptyList()
        )

        // Delay initial getFavorites so ViewModel stays in Loading when favoritesState emits
        val initialFetchGate = CompletableDeferred<Unit>()
        val customRepo = object : EvcsRepository(
            apiClient = fakeEvcsApiClient,
            ioDispatcher = testDispatcher,
            firestoreFavoritesRepository = firestoreRepo,
            coroutineScope = this@runTest,
            hereEvApiClient = fakeHereEvApiClient
        ) {
            override suspend fun getFavorites(
                userLat: Double?,
                userLon: Double?,
                autoResolveUnknownCoordinates: Boolean,
                forceRefresh: Boolean
            ): Result<List<Station>> {
                initialFetchGate.await()
                return Result.success(listOf(s1))
            }
        }

        val vm = createViewModel(customRepo)
        // Advance just enough for init collector to start while getFavorites is suspended in Loading
        testDispatcher.scheduler.runCurrent()
        assertTrue(vm.uiState.value is FavoritesUiState.Loading)

        // Emit s1 into repository.favoritesState while VM is still Loading
        firestoreRepo.addFavoriteStation(s1, userId = null)
        testDispatcher.scheduler.runCurrent()

        // Collector must NOT drop the emission during Loading
        val afterLoadingState = vm.uiState.value as FavoritesUiState.Success
        assertEquals(1, afterLoadingState.stations.size)
        assertEquals(4, afterLoadingState.stations.first().totalAvailablePlugs)

        // Complete initial fetch and verify fresher in-memory powers & images are preserved
        // when repo emits stale s1 (totalPlugs = 0, images = empty) alongside newly added s2New
        initialFetchGate.complete(Unit)
        advanceUntilIdle()

        fakeTelemetryRepo.snapshotCalls.clear()
        fakeTelemetryRepo.snapshotProvider = { st ->
            Result.success(
                StationDetailTelemetrySnapshot(
                    tokens = StationAccessTokens("ct", "at", null),
                    telemetry = StationTelemetry(busyByKw = mapOf(60 to 1)),
                    portStatuses = listOf(StationPortStatus(kw = 60, availablePorts = 3, totalPorts = 4, busyCount = 1)),
                    stats24h = null
                )
            )
        }

        val staleS1 = s1.copy(powers = emptyList(), totalAvailablePlugs = 0, totalPlugs = 0, depotStatus = "Unknown", images = emptyList(), image = null)
        val fsStateField = FirestoreFavoritesRepository::class.java.getDeclaredField("_favoritesState")
        fsStateField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val fsFlow = fsStateField.get(firestoreRepo) as MutableStateFlow<List<Station>>
        fsFlow.value = listOf(staleS1, s2New)
        advanceUntilIdle()

        val mergedState = vm.uiState.value as FavoritesUiState.Success
        assertEquals(2, mergedState.stations.size)
        val mergedS1 = mergedState.stations.first { it.id == "C.HNI0001" }
        assertEquals(listOf("https://cdn.evcs.vn/s1.jpg"), mergedS1.images)
        assertTrue(mergedS1.totalPlugs > 0)
        // Newly added station must trigger telemetry enrichment
        assertTrue(fakeTelemetryRepo.snapshotCalls.contains("C.HNI0002"))
    }
}
