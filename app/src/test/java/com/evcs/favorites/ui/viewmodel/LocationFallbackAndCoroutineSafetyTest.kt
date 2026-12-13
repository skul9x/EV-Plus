package com.evcs.favorites.ui.viewmodel

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.location.Location
import androidx.arch.core.executor.ArchTaskExecutor
import androidx.arch.core.executor.TaskExecutor
import androidx.car.app.testing.TestCarContext
import com.evcs.favorites.car.MainCarScreen
import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.auth.AuthEngine
import com.evcs.favorites.data.auth.FirebaseAuthManager
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.SessionManager
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.network.here.HereEvApiClient
import com.evcs.favorites.data.network.here.HereOAuthManager
import com.evcs.favorites.data.repository.EvcsRepository
import com.evcs.favorites.data.repository.EvcsTelemetryRepository
import com.evcs.favorites.data.routing.DrivingMetrics
import com.evcs.favorites.data.routing.MultiTierRoutingCoordinator
import com.evcs.favorites.data.routing.RoutingDestination
import com.evcs.favorites.data.routing.RoutingEngineType
import com.evcs.favorites.data.routing.RoutingSettings
import com.evcs.favorites.data.telemetry.EvcsTelemetryDataSource
import com.evcs.favorites.domain.StationAccessTokens
import com.evcs.favorites.domain.StationRating
import com.evcs.favorites.domain.StationTelemetry
import com.evcs.favorites.domain.location.LocationService
import com.evcs.favorites.domain.model.AuthState
import com.evcs.favorites.domain.model.DcWattageTier
import com.evcs.favorites.domain.photo.StationPhotoProvider
import com.evcs.favorites.ui.components.AutoSaveFeedbackState
import com.evcs.favorites.ui.state.FavoritesUiState
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.tasks.CancellationToken
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.firebase.auth.GoogleAuthProvider
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher as MockDispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocationFallbackAndCoroutineSafetyTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        ArchTaskExecutor.getInstance().setDelegate(object : TaskExecutor() {
            override fun executeOnDiskIO(runnable: Runnable) = runnable.run()
            override fun postToMainThread(runnable: Runnable) = runnable.run()
            override fun isMainThread(): Boolean = true
        })
    }

    @After
    fun tearDown() {
        ArchTaskExecutor.getInstance().setDelegate(null)
        Dispatchers.resetMain()
    }

    private fun createLocation(
        lat: Double,
        lon: Double,
        provider: String = "gps",
        elapsedNanos: Long = 10_000_000_000L,
        wallTimeMs: Long = 1_700_000_000_000L,
        accuracyMeters: Float? = 10f
    ): Location {
        return object : Location(provider) {
            override fun getLatitude(): Double = lat
            override fun getLongitude(): Double = lon
            override fun getProvider(): String = provider
            override fun getElapsedRealtimeNanos(): Long = elapsedNanos
            override fun getTime(): Long = wallTimeMs
            override fun hasAccuracy(): Boolean = accuracyMeters != null
            override fun getAccuracy(): Float = accuracyMeters ?: 0f
        }
    }

    private fun createProxyFusedClient(
        onGetCurrentLocation: () -> Task<Location>,
        onLastLocation: () -> Task<Location> = { TaskCompletionSource<Location>().apply { setResult(null) }.task },
        onRequestUpdates: () -> Task<Void> = { TaskCompletionSource<Void>().apply { setResult(null) }.task }
    ): FusedLocationProviderClient {
        return Proxy.newProxyInstance(
            FusedLocationProviderClient::class.java.classLoader,
            arrayOf(FusedLocationProviderClient::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getCurrentLocation" -> onGetCurrentLocation()
                "getLastLocation" -> onLastLocation()
                "requestLocationUpdates" -> onRequestUpdates()
                "removeLocationUpdates" -> TaskCompletionSource<Void>().apply { setResult(null) }.task
                else -> null
            }
        } as FusedLocationProviderClient
    }

    private fun createStation(
        id: String,
        lat: Double = 21.0285,
        lon: Double = 105.8542,
        powers: List<PowerPort> = listOf(PowerPort(60_000L, "60kW", 2, 2))
    ): Station {
        return Station(
            id = id,
            name = "Trạm $id",
            address = "Hà Nội",
            latitude = lat,
            longitude = lon,
            summary = "2/2 cổng",
            connectors = "CCS2",
            evse = "VinFast",
            powers = powers,
            totalAvailablePlugs = powers.sumOf { it.availablePlugs },
            totalPlugs = powers.sumOf { it.totalPlugs },
            depotStatus = "Normal"
        )
    }

    // -------------------------------------------------------------------------
    // 1. LocationService Three-Tier Fallback, Freshness & Concurrency
    // -------------------------------------------------------------------------

    @Test
    fun `LocationService Tier 1 timeout falls back to Tier 2 lastLocation and Tier 3 LocationManager`() = runBlocking {
        val nowNanos = 1_000_000_000_000L
        val tier2Loc = createLocation(21.0300, 105.8500, provider = "fused", elapsedNanos = nowNanos - 5_000_000_000L)
        val tier3Loc = createLocation(21.0400, 105.8600, provider = "network", elapsedNanos = nowNanos - 5_000_000_000L)

        // Case A: Tier 1 hangs past timeout -> falls back to Tier 2 lastLocation
        val hangingTier1Client = createProxyFusedClient(
            onGetCurrentLocation = { TaskCompletionSource<Location>().task }, // never completes
            onLastLocation = { TaskCompletionSource<Location>().apply { setResult(tier2Loc) }.task }
        )
        val serviceTier2 = object : LocationService(
            context = null,
            fusedLocationClient = hangingTier1Client,
            elapsedNanosProvider = { nowNanos }
        ) {
            override fun hasLocationPermission(): Boolean = true
            override fun isLocationEnabled(): Boolean = true
        }
        val resolvedTier2 = serviceTier2.getFreshLocation(timeoutMs = 50L)
        assertNotNull(resolvedTier2)
        assertEquals(21.0300, resolvedTier2!!.latitude, 0.0001)

        // Case B: Tier 1 hangs AND Tier 2 returns null -> falls back to Tier 3 LocationManager
        val hangingBothClient = createProxyFusedClient(
            onGetCurrentLocation = { TaskCompletionSource<Location>().task },
            onLastLocation = { TaskCompletionSource<Location>().apply { setResult(null) }.task }
        )
        val serviceTier3 = object : LocationService(
            context = null,
            fusedLocationClient = hangingBothClient,
            elapsedNanosProvider = { nowNanos }
        ) {
            override fun hasLocationPermission(): Boolean = true
            override fun isLocationEnabled(): Boolean = true
        }.apply {
            frameworkProvidersFetcher = { listOf("network") }
            frameworkLocationFetcher = { tier3Loc }
        }
        val resolvedTier3 = serviceTier3.getFreshLocation(timeoutMs = 50L)
        assertNotNull(resolvedTier3)
        assertEquals(21.0400, resolvedTier3!!.latitude, 0.0001)
    }

    @Test
    fun `LocationService framework fallback skips gps SecurityException, rejects stale and zero locations`() {
        val nowNanos = 1_000_000_000_000L
        val elevenMinNanos = 11L * 60L * 1_000_000_000L

        val staleNetwork = createLocation(21.01, 105.81, provider = "network", elapsedNanos = nowNanos - elevenMinNanos)
        val zeroPassive = createLocation(0.0, 0.0, provider = "passive", elapsedNanos = nowNanos - 1_000_000_000L)
        val freshNetwork = createLocation(21.0555, 105.8777, provider = "network", elapsedNanos = nowNanos - 5_000_000_000L)

        // 1) gps throws SecurityException -> network succeeds
        val serviceSecEx = object : LocationService(
            context = null,
            fusedLocationClient = null,
            elapsedNanosProvider = { nowNanos }
        ) {
            override fun hasLocationPermission(): Boolean = true
        }.apply {
            frameworkProvidersFetcher = { listOf("gps", "passive", "network") }
            frameworkLocationFetcher = { provider ->
                when (provider) {
                    "gps" -> throw SecurityException("Coarse-only permission")
                    "passive" -> zeroPassive
                    "network" -> freshNetwork
                    else -> null
                }
            }
        }
        val resolved = serviceSecEx.getLastKnownLocationFromFramework()
        assertNotNull(resolved)
        assertEquals(21.0555, resolved!!.latitude, 0.0001)

        // 2) Stale (> 10 min) and (0.0, 0.0) are both rejected
        val serviceStale = object : LocationService(
            context = null,
            fusedLocationClient = null,
            elapsedNanosProvider = { nowNanos }
        ) {
            override fun hasLocationPermission(): Boolean = true
        }.apply {
            frameworkProvidersFetcher = { listOf("passive", "network") }
            frameworkLocationFetcher = { provider ->
                if (provider == "passive") zeroPassive else staleNetwork
            }
        }
        assertNull(serviceStale.getLastKnownLocationFromFramework())
    }

    @Test
    fun `LocationService concurrent startLocationUpdates invokes underlying request once`() {
        val requestCalls = AtomicInteger(0)
        val client = createProxyFusedClient(
            onGetCurrentLocation = { TaskCompletionSource<Location>().task },
            onRequestUpdates = {
                requestCalls.incrementAndGet()
                TaskCompletionSource<Void>().apply { setResult(null) }.task
            }
        )
        val service = object : LocationService(context = null, fusedLocationClient = client) {
            override fun hasLocationPermission(): Boolean = true
        }

        val pool = Executors.newFixedThreadPool(4)
        val startGate = CountDownLatch(1)
        val doneLatch = CountDownLatch(4)
        repeat(4) {
            pool.submit {
                startGate.await()
                service.startLocationUpdates()
                doneLatch.countDown()
            }
        }
        startGate.countDown()
        assertTrue(doneLatch.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()

        assertEquals(1, requestCalls.get())
    }

    // -------------------------------------------------------------------------
    // 2. CancellationException Propagation Without Error UI States
    // -------------------------------------------------------------------------

    @Test
    fun `CancellationException propagates cleanly in FavoritesViewModel, FirebaseAuthManager, EvcsApiClient, HereOAuthManager, and MainCarScreen`() = runBlocking {
        // A. FavoritesViewModel.refresh()
        val sessionManager = SessionManager(InMemorySessionStorage())
        val apiClient = EvcsApiClient(sessionManager = sessionManager)
        val slowRepo = object : EvcsRepository(apiClient = apiClient) {
            override suspend fun getFavorites(
                userLat: Double?,
                userLon: Double?,
                autoResolveUnknownCoordinates: Boolean,
                forceRefresh: Boolean
            ): Result<List<Station>> {
                return Result.success(listOf(createStation("fav_1")))
            }

            override suspend fun refreshFavorites(
                userLat: Double?,
                userLon: Double?,
                autoResolveUnknownCoordinates: Boolean
            ): Result<List<Station>> {
                delay(5_000L)
                return Result.success(emptyList())
            }
        }
        val authEngine = AuthEngine(sessionManager = sessionManager)
        val favVm = FavoritesViewModel(
            repository = slowRepo,
            authEngine = authEngine,
            dispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default
        )
        val refreshJob = favVm.refresh()
        delay(30L)
        refreshJob.cancel()
        refreshJob.join()
        assertFalse(
            "Cancelled refresh must not emit FavoritesUiState.Error",
            favVm.uiState.value is FavoritesUiState.Error
        )

        // B. FirebaseAuthManager.signInWithGoogleCredential()
        val cancellingAuthManager = FirebaseAuthManager(
            authProvider = { throw CancellationException("User cancelled coroutine") },
            dispatcher = Dispatchers.Unconfined
        )
        val fakeCredential = GoogleAuthProvider.getCredential("fake_id_token", null)
        var caughtAuthCancel = false
        try {
            cancellingAuthManager.signInWithGoogleCredential(fakeCredential)
        } catch (_: CancellationException) {
            caughtAuthCancel = true
        }
        assertTrue("FirebaseAuthManager must rethrow CancellationException", caughtAuthCancel)
        assertFalse(
            "AuthState must not become AuthState.Error on cancellation",
            cancellingAuthManager.authState.value is AuthState.Error
        )

        // C. EvcsApiClient.searchStations() & D. HereOAuthManager.getAccessToken()
        val server = MockWebServer()
        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                Thread.sleep(1_000L)
                return MockResponse().setResponseCode(200).setBody("{}")
            }
        }
        server.start()
        try {
            val evcsClient = EvcsApiClient(
                sessionManager = sessionManager,
                baseUrl = server.url("/").toString().trimEnd('/')
            )
            val searchDeferred = async(Dispatchers.IO) {
                evcsClient.searchStations(21.0285, 105.8542)
            }
            delay(40L)
            searchDeferred.cancel()
            var searchCancelled = false
            try {
                searchDeferred.await()
            } catch (_: CancellationException) {
                searchCancelled = true
            }
            assertTrue("EvcsApiClient.searchStations must propagate CancellationException", searchCancelled)

            val oauthManager = HereOAuthManager(
                accessKeyId = "test_key_id",
                accessKeySecret = "test_key_secret",
                tokenUrl = server.url("/oauth2/token").toString(),
                client = OkHttpClient()
            )
            val tokenDeferred = async(Dispatchers.IO) {
                oauthManager.getAccessToken()
            }
            delay(40L)
            tokenDeferred.cancel()
            var tokenCancelled = false
            try {
                tokenDeferred.await()
            } catch (_: CancellationException) {
                tokenCancelled = true
            }
            assertTrue("HereOAuthManager.getAccessToken must propagate CancellationException", tokenCancelled)
        } finally {
            server.shutdown()
        }

        // E. MainCarScreen.refreshStations()
        val fakeCtx = object : ContextWrapper(null) {
            override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo().apply {
                flags = ApplicationInfo.FLAG_DEBUGGABLE
            }
            override fun getPackageName(): String = "com.evplus.app"
        }
        val testCarContext = TestCarContext.createCarContext(fakeCtx)
        val cachedStation = createStation("car_cached")
        val carRepo = object : EvcsRepository(apiClient = apiClient) {
            override fun getCachedFavorites(): List<Station> = listOf(cachedStation)
            override suspend fun getFavorites(
                userLat: Double?,
                userLon: Double?,
                autoResolveUnknownCoordinates: Boolean,
                forceRefresh: Boolean
            ): Result<List<Station>> {
                delay(2_000L)
                return Result.success(listOf(createStation("car_fresh")))
            }
        }
        val carScreen = MainCarScreen(
            carContext = testCarContext,
            repository = carRepo,
            locationResolver = { null },
            coroutineScope = this,
            ioDispatcher = Dispatchers.IO
        )
        delay(50L)
        val carJob = carScreen.getRefreshJob()
        assertNotNull(carJob)
        carJob!!.cancel()
        carJob.join()
        assertTrue(carJob.isCancelled)
        assertFalse(carScreen.isLoading())
    }

    // -------------------------------------------------------------------------
    // 3. NearbyViewModel Mode Switch & Routing Exception Flag Safety
    // -------------------------------------------------------------------------

    @Test
    fun `NearbyViewModel resets isRoutingLoading on DC to AC mode switch and on routing exception`() = runTest(testDispatcher) {
        val sessionManager = SessionManager(InMemorySessionStorage())
        val dcStation = createStation("dc_1", powers = listOf(PowerPort(60_000L, "60kW", 2, 2)))
        val repo = object : EvcsRepository(apiClient = EvcsApiClient(sessionManager = sessionManager)) {
            override suspend fun searchNearbyVinFast(latitude: Double, longitude: Double): Result<List<Station>> {
                return Result.success(listOf(dcStation))
            }
        }
        val emptyAcHereClient = object : HereEvApiClient() {
            override suspend fun fetchNearbyAvailableAcStations(
                latitude: Double,
                longitude: Double,
                radiusMeters: Int,
                maxLimit: Int,
                nameResolver: com.evcs.favorites.focus.EvcsStationNameResolver?
            ): Result<List<Station>> = Result.success(emptyList())
        }
        var shouldThrowRouting = false
        val routingCoordinator = object : MultiTierRoutingCoordinator() {
            override suspend fun calculateRoutes(
                originLat: Double,
                originLng: Double,
                destinations: List<RoutingDestination>,
                settings: RoutingSettings,
                forceRefresh: Boolean
            ): Map<String, DrivingMetrics> {
                if (shouldThrowRouting) {
                    throw RuntimeException("Simulated routing failure")
                }
                return destinations.associate {
                    it.id to DrivingMetrics(
                        distanceMeters = 1200L,
                        durationSeconds = 120L,
                        engineUsed = RoutingEngineType.OSRM
                    )
                }
            }
        }
        val locService = object : LocationService() {
            override fun hasLocationPermission(): Boolean = true
            override suspend fun getFreshLocation(timeoutMs: Long): Location {
                return createLocation(21.0285, 105.8542)
            }
        }
        val vm = NearbyViewModel(
            repository = repo,
            sessionManager = sessionManager,
            locationService = locService,
            routingCoordinator = routingCoordinator,
            hereEvApiClient = emptyAcHereClient,
            dispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            routingDebounceMs = 600L
        )
        advanceUntilIdle()

        // 1) Scan in DC mode, then switch to AC mid-debounce with empty AC response
        vm.scanNearbyStations()
        advanceUntilIdle()
        vm.selectDcTier(DcWattageTier.GE_60KW)
        // Advance partially so routingDebounceJob is still pending and isRoutingLoading is true
        advanceTimeBy(100L)
        assertTrue(vm.uiState.value.isRoutingLoading)

        vm.toggleAcFilter()
        advanceUntilIdle()
        assertFalse(
            "isRoutingLoading must be reset to false after switching DC -> AC with 0 AC stations",
            vm.uiState.value.isRoutingLoading
        )

        // 2) Switch back to DC and simulate routing exception
        vm.toggleAcFilter()
        shouldThrowRouting = true
        vm.recalculateRouting()
        advanceUntilIdle()
        assertFalse(
            "isRoutingLoading must be reset to false even when routing throws",
            vm.uiState.value.isRoutingLoading
        )
    }

    // -------------------------------------------------------------------------
    // 4. StationDetailCoordinator Generation Guard (Rapid A -> B)
    // -------------------------------------------------------------------------

    @Test
    fun `StationDetailCoordinator rapid A to B selection never leaks A telemetry or clears B isRefreshing`() = runTest(testDispatcher) {
        val stationA = createStation("station_A")
        val stationB = createStation("station_B")
        val aTokensGate = CompletableDeferred<Unit>()
        val bTokensGate = CompletableDeferred<Unit>()

        val fakeTelemetryRepo = object : EvcsTelemetryRepository(
            dataSource = EvcsTelemetryDataSource(sessionManager = SessionManager(InMemorySessionStorage()))
        ) {
            override suspend fun fetchStationTokens(station: Station): Result<StationAccessTokens> {
                if (station.id == "station_A") {
                    aTokensGate.await()
                    return Result.success(StationAccessTokens("tokA", "apiA", rating = StationRating(avg = 1.5, count = 1)))
                }
                bTokensGate.await()
                return Result.success(StationAccessTokens("tokB", "apiB", rating = StationRating(avg = 4.9, count = 10)))
            }

            override suspend fun fetchLiveCharging(
                stationId: String,
                chargeToken: String,
                isVin: Boolean
            ): Result<StationTelemetry> {
                return Result.success(
                    StationTelemetry(
                        cleanForecast = "Forecast-$stationId",
                        busyByKw = mapOf(60 to 1),
                        hasLiveTelemetry = true
                    )
                )
            }

            override suspend fun fetch24hHistoryData(
                stationId: String,
                apiToken: String
            ): Result<com.evcs.favorites.domain.Station24hHistoryData> {
                return Result.success(com.evcs.favorites.domain.Station24hHistoryData.RawPoints(emptyList()))
            }

            override suspend fun sendTelemetryUpdate(
                stationId: String,
                apiToken: String,
                totalBusy: Int,
                chargingKw: Map<Int, Int>,
                uToken: String?
            ): Result<Unit> = Result.success(Unit)
        }

        val noOpPhotoProvider = object : StationPhotoProvider {
            override suspend fun resolvePhotos(station: Station): List<String> = emptyList()
        }

        val coordinator = StationDetailCoordinator(
            coroutineScope = this,
            telemetryRepository = fakeTelemetryRepo,
            ioDispatcher = testDispatcher,
            mainDispatcher = testDispatcher,
            photoProvider = noOpPhotoProvider
        )

        coordinator.selectStationForDetail(stationA)
        advanceTimeBy(10L)

        // Rapidly switch to B and trigger refresh on B
        coordinator.selectStationForDetail(stationB)
        coordinator.refreshStationDetail()
        advanceTimeBy(10L)
        assertTrue(coordinator.stationDetailState.value.isRefreshing)

        // Unblock A first (even though A was cancelled, verify no state leak)
        aTokensGate.complete(Unit)
        advanceTimeBy(10L)
        assertEquals("station_B", coordinator.stationDetailState.value.station?.id)
        assertTrue("A completing must not clear B isRefreshing", coordinator.stationDetailState.value.isRefreshing)
        assertNull("A rating must not leak to B", coordinator.stationDetailState.value.rating)

        // Now unblock B
        bTokensGate.complete(Unit)
        advanceUntilIdle()
        assertEquals("station_B", coordinator.stationDetailState.value.station?.id)
        assertEquals(4.9, coordinator.stationDetailState.value.rating?.avg ?: 0.0, 0.01)
        assertEquals("Forecast-station_B", coordinator.stationDetailState.value.cleanForecast)
        assertFalse(coordinator.stationDetailState.value.isRefreshing)
    }

    // -------------------------------------------------------------------------
    // 5. AutoSaveFeedbackState Rapid Trigger Job Cancellation
    // -------------------------------------------------------------------------

    @Test
    fun `AutoSaveFeedbackState rapid consecutive trigger calls cancel prior job`() = runTest(testDispatcher) {
        val state = AutoSaveFeedbackState()
        state.trigger(this, durationMs = 1_800L)
        advanceTimeBy(1_000L)
        assertTrue(state.isVisible)

        // Second trigger at t=1000ms must cancel the first 1800ms timer
        state.trigger(this, durationMs = 1_800L)
        advanceTimeBy(1_000L) // t=2000ms (> 1800ms from first trigger, only 1000ms from second)
        assertTrue("Badge must remain visible after first timer would have expired", state.isVisible)

        advanceTimeBy(900L) // t=2900ms (> 1800ms from second trigger)
        assertFalse("Badge must hide after second timer completes", state.isVisible)
    }
}
