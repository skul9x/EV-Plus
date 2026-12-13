package com.evcs.favorites.ui.viewmodel

import android.location.Location
import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.SessionManager
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.preferences.NearbyFilterPreferences
import com.evcs.favorites.data.preferences.SmartFilterPreferences
import com.evcs.favorites.data.repository.EvcsRepository
import com.evcs.favorites.data.routing.DrivingMetrics
import com.evcs.favorites.data.routing.MultiTierRoutingCoordinator
import com.evcs.favorites.data.routing.RoutingDestination
import com.evcs.favorites.data.routing.RoutingEngineType
import com.evcs.favorites.data.routing.RoutingPreferencesManager
import com.evcs.favorites.data.routing.RoutingSettings
import com.evcs.favorites.data.routing.TrafficCondition
import com.evcs.favorites.domain.location.LocationService
import com.evcs.favorites.domain.model.WattageOption
import com.evcs.favorites.focus.EvcsStationNameResolver
import com.evcs.favorites.focus.StationNameDiskCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Single comprehensive test suite for Phase 02:
 * Progressive HTML Name Enrichment for Nearby DC & Atomic CAS Merge.
 *
 * Verifies:
 * 1. HERE fallback stations emit immediately, then dcNameEnrichmentJob fetches HTML <title>
 *    from MockWebServer and patches top10DisplayStations, rawStations, and active StationDetailCoordinator.
 * 2. Zero-latency disk cache hydration: pre-seeded StationNameDiskCache hydrates authentic names
 *    synchronously on the first emission with 0 MockWebServer requests.
 * 3. Happy path skip: primary search stations with authentic EVCS names issue 0 HTML enrichment requests.
 * 4. Concurrent CAS merge verification: both orderings (routing finishes BEFORE enrichment, and
 *    routing finishes AFTER slow enrichment) preserve both drivingMetrics and authentic EVCS names,
 *    properly sorted by driving distance.
 * 5. Cancellation & error resilience: switching filter / triggering new search cancels previous
 *    dcNameEnrichmentJob; HTTP 500 HTML failure preserves fallback names, routing metrics, and errorMessage == null.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NearbyProgressiveNameEnrichmentTest {

    private lateinit var mockWebServer: MockWebServer
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var storage: InMemorySessionStorage
    private lateinit var sessionManager: SessionManager
    private lateinit var prefsManager: RoutingPreferencesManager
    private lateinit var filterPrefs: NearbyFilterPreferences
    private lateinit var smartFilterPrefs: SmartFilterPreferences
    private lateinit var fakeLocationService: FakeLocationService
    private lateinit var fakeRepository: FakeEvcsRepository
    private lateinit var mainExecutor: java.util.concurrent.ExecutorService
    private lateinit var mainDispatcher: CoroutineDispatcher

    class FakeLocationService : LocationService() {
        var locationToReturn: Location? = object : Location("gps") {
            override fun getLatitude(): Double = 21.1500
            override fun getLongitude(): Double = 106.1500
        }

        override fun hasLocationPermission(): Boolean = true
        override suspend fun getFreshLocation(): Location? = locationToReturn
    }

    class FakeEvcsRepository(
        sessionStorage: InMemorySessionStorage
    ) : EvcsRepository(
        apiClient = EvcsApiClient(SessionManager(sessionStorage)),
        cacheStorage = sessionStorage
    ) {
        var stationsToReturn: List<Station> = emptyList()

        override suspend fun searchNearbyVinFast(lat: Double, lon: Double): Result<List<Station>> {
            return Result.success(stationsToReturn)
        }
    }

    class ControllableRoutingCoordinator : MultiTierRoutingCoordinator() {
        var metricsProvider: suspend (List<RoutingDestination>) -> Map<String, DrivingMetrics> = { dests ->
            dests.mapIndexed { idx, d ->
                d.id to DrivingMetrics(
                    distanceMeters = (idx + 1) * 1000L,
                    durationSeconds = (idx + 1) * 120L,
                    trafficCondition = TrafficCondition.FREE_FLOW,
                    engineUsed = RoutingEngineType.OSRM
                )
            }.toMap()
        }

        override suspend fun calculateRoutes(
            originLat: Double,
            originLng: Double,
            destinations: List<RoutingDestination>,
            settings: RoutingSettings,
            forceRefresh: Boolean
        ): Map<String, DrivingMetrics> {
            return metricsProvider(destinations)
        }
    }

    @Before
    fun setUp() {
        mockWebServer = MockWebServer()
        mockWebServer.start()
        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        storage = InMemorySessionStorage()
        sessionManager = SessionManager(storage).apply {
            authCookie = "valid_cookie"
            phpSessionId = "sess_123"
        }
        prefsManager = RoutingPreferencesManager(storage = storage)
        filterPrefs = NearbyFilterPreferences(storage = storage)
        smartFilterPrefs = SmartFilterPreferences(storage = storage)
        fakeLocationService = FakeLocationService()
        fakeRepository = FakeEvcsRepository(storage)
        mainExecutor = Executors.newSingleThreadExecutor()
        mainDispatcher = mainExecutor.asCoroutineDispatcher()
    }

    @After
    fun tearDown() {
        mockWebServer.shutdown()
        mainExecutor.shutdownNow()
    }

    private fun dcStation(
        id: String,
        name: String,
        address: String,
        lat: Double,
        lon: Double,
        images: List<String> = emptyList(),
        powers: List<PowerPort> = listOf(PowerPort(typeWatts = 60_000L, label = "60kW", availablePlugs = 2, totalPlugs = 4))
    ): Station {
        return Station(
            id = id,
            name = name,
            address = address,
            latitude = lat,
            longitude = lon,
            summary = "24/7",
            connectors = "CCS2",
            depotStatus = "Normal",
            evse = "VinFast",
            powers = powers,
            totalAvailablePlugs = powers.sumOf { it.availablePlugs },
            totalPlugs = powers.sumOf { it.totalPlugs },
            images = images,
            image = images.firstOrNull()
        )
    }

    private suspend fun awaitCondition(timeoutMs: Long = 3000L, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) {
                delay(15L)
            }
        }
    }

    // =========================================================================
    // 1. Progressive DC HTML Enrichment & Active Detail Sheet Sync
    // =========================================================================

    @Test
    fun hereFallbackStations_emitImmediately_thenEnrichFromHtml_andSyncActiveDetailSheet() = runBlocking {
        val htmlGate = CompletableDeferred<Unit>()
        val htmlRequestCount = AtomicInteger(0)

        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                htmlRequestCount.incrementAndGet()
                // Hold HTML response briefly until we assert Stage 1 immediate emit
                runBlocking { htmlGate.await() }
                return MockResponse()
                    .setResponseCode(200)
                    .setBody("<html><head><title>Trạm sạc Phú Quý - Trạm Sạc EV</title></head><body></body></html>")
            }
        }

        val diskCache = StationNameDiskCache(storage = storage)
        val resolver = EvcsStationNameResolver(
            httpClient = okHttpClient,
            htmlBaseUrl = mockWebServer.url("/").toString(),
            diskCache = diskCache
        )
        val routingCoordinator = ControllableRoutingCoordinator()

        val fallbackStation = dcStation(
            id = "C.BNI13294",
            name = "VinFast - Phố Đỉnh, Huyện Quế Võ, VNM",
            address = "Phố Đỉnh, Huyện Quế Võ, VNM",
            lat = 21.1540,
            lon = 106.1517,
            images = listOf("https://media.evcs.vn/test.webp")
        )
        fakeRepository.stationsToReturn = listOf(fallbackStation)

        val viewModel = NearbyViewModel(
            repository = fakeRepository,
            sessionManager = sessionManager,
            locationService = fakeLocationService,
            routingPreferencesManager = prefsManager,
            routingCoordinator = routingCoordinator,
            filterPreferences = filterPrefs,
            smartFilterPreferences = smartFilterPrefs,
            stationNameResolver = resolver,
            dispatcher = mainDispatcher,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
            routingDebounceMs = 0L
        )

        // Open active detail sheet on the fallback station to verify active detail sync
        viewModel.selectStationForDetail(fallbackStation)
        assertEquals("VinFast - Phố Đỉnh, Huyện Quế Võ, VNM", viewModel.stationDetailState.value.station?.name)

        // Trigger scan: Stage 1 must emit immediately without waiting for HTML gate
        viewModel.scanNearbyStations().join()

        val stage1Stations = viewModel.uiState.value.top10DisplayStations
        assertEquals(1, stage1Stations.size)
        assertEquals("VinFast - Phố Đỉnh, Huyện Quế Võ, VNM", stage1Stations[0].name)

        // Release HTML response and await Stage 2 progressive enrichment
        htmlGate.complete(Unit)

        awaitCondition {
            viewModel.uiState.value.top10DisplayStations.firstOrNull()?.name == "Phú Quý"
        }

        assertEquals(1, htmlRequestCount.get())
        assertEquals("Phú Quý", viewModel.uiState.value.top10DisplayStations[0].name)
        assertEquals("Phú Quý", viewModel.uiState.value.rawStations[0].name)
        assertNull(viewModel.uiState.value.errorMessage)

        // Active detail sheet must also be updated while preserving images and portStatuses
        val detailState = viewModel.stationDetailState.value
        assertEquals("Phú Quý", detailState.station?.name)
        assertEquals(listOf("https://media.evcs.vn/test.webp"), detailState.station?.images)
        assertTrue(detailState.portStatuses.isNotEmpty())
    }

    // =========================================================================
    // 2. Zero-Latency Disk Cache Hydration (0 HTML Network Calls)
    // =========================================================================

    @Test
    fun preSeededDiskCache_hydratesSynchronouslyOnStage1_withZeroHtmlRequests() = runBlocking {
        val htmlRequestCount = AtomicInteger(0)
        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                htmlRequestCount.incrementAndGet()
                return MockResponse().setResponseCode(200)
            }
        }

        val diskCache = StationNameDiskCache(storage = storage).apply {
            put("C.BNI13294", "Trạm sạc Phú Quý")
        }
        val resolver = EvcsStationNameResolver(
            httpClient = okHttpClient,
            htmlBaseUrl = mockWebServer.url("/").toString(),
            diskCache = diskCache
        )
        val routingCoordinator = ControllableRoutingCoordinator()

        val fallbackStation = dcStation(
            id = "C.BNI13294",
            name = "VinFast - Phố Đỉnh, Huyện Quế Võ, VNM",
            address = "Phố Đỉnh, Huyện Quế Võ, VNM",
            lat = 21.1540,
            lon = 106.1517
        )
        fakeRepository.stationsToReturn = listOf(fallbackStation)

        val viewModel = NearbyViewModel(
            repository = fakeRepository,
            sessionManager = sessionManager,
            locationService = fakeLocationService,
            routingPreferencesManager = prefsManager,
            routingCoordinator = routingCoordinator,
            filterPreferences = filterPrefs,
            smartFilterPreferences = smartFilterPrefs,
            stationNameResolver = resolver,
            dispatcher = mainDispatcher,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
            routingDebounceMs = 0L
        )

        viewModel.scanNearbyStations().join()

        assertEquals("Trạm sạc Phú Quý", viewModel.uiState.value.top10DisplayStations[0].name)
        assertEquals("Trạm sạc Phú Quý", viewModel.uiState.value.rawStations[0].name)
        assertEquals(0, htmlRequestCount.get())
    }

    // =========================================================================
    // 3. Happy Path Skip: Authentic EVCS Names Issue 0 HTML Requests
    // =========================================================================

    @Test
    fun authenticEvcsNames_skipBackgroundHtmlEnrichment_withZeroHtmlRequests() = runBlocking {
        val htmlRequestCount = AtomicInteger(0)
        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                htmlRequestCount.incrementAndGet()
                return MockResponse().setResponseCode(200)
            }
        }

        val diskCache = StationNameDiskCache(storage = storage)
        val resolver = EvcsStationNameResolver(
            httpClient = okHttpClient,
            htmlBaseUrl = mockWebServer.url("/").toString(),
            diskCache = diskCache
        )
        val routingCoordinator = ControllableRoutingCoordinator()

        fakeRepository.stationsToReturn = listOf(
            dcStation(
                id = "C.HCM001",
                name = "Landmark 81",
                address = "720A Điện Biên Phủ, Bình Thạnh",
                lat = 21.1510,
                lon = 106.1510
            ),
            dcStation(
                id = "C.HCM002",
                name = "Aeon Mall Long Biên",
                address = "27 Cổ Linh, Long Biên",
                lat = 21.1610,
                lon = 106.1610
            )
        )

        val viewModel = NearbyViewModel(
            repository = fakeRepository,
            sessionManager = sessionManager,
            locationService = fakeLocationService,
            routingPreferencesManager = prefsManager,
            routingCoordinator = routingCoordinator,
            filterPreferences = filterPrefs,
            smartFilterPreferences = smartFilterPrefs,
            stationNameResolver = resolver,
            dispatcher = mainDispatcher,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
            routingDebounceMs = 0L
        )

        viewModel.scanNearbyStations().join()
        delay(50L)

        assertEquals(0, htmlRequestCount.get())
        assertEquals("Landmark 81", viewModel.uiState.value.top10DisplayStations[0].name)
        assertEquals("Aeon Mall Long Biên", viewModel.uiState.value.top10DisplayStations[1].name)
    }

    // =========================================================================
    // 4. Concurrent Atomic CAS Merge (Both Completion Orderings)
    // =========================================================================

    @Test
    fun concurrentCasMerge_preservesBothDrivingMetricsAndEnrichedNames_regardlessOfCompletionOrder() = runBlocking {
        // --- Ordering A: Routing finishes BEFORE slow HTML enrichment ---
        val htmlGateA = CompletableDeferred<Unit>()
        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                runBlocking { htmlGateA.await() }
                val path = request.path.orEmpty()
                val title = if (path.contains("c.bni0001")) {
                    "Trạm sạc Phú Quý - Trạm Sạc EV"
                } else {
                    "Trạm sạc Bắc Ninh Center - Trạm Sạc EV"
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setBody("<html><head><title>$title</title></head><body></body></html>")
            }
        }

        val resolverA = EvcsStationNameResolver(
            httpClient = okHttpClient,
            htmlBaseUrl = mockWebServer.url("/").toString(),
            diskCache = StationNameDiskCache(storage = InMemorySessionStorage())
        )
        val routingA = ControllableRoutingCoordinator().apply {
            metricsProvider = { _ ->
                // Reverse order by driving distance: C.BNI0002 is closer by road (800m) than C.BNI0001 (2500m)
                mapOf(
                    "C.BNI0001" to DrivingMetrics(distanceMeters = 2500L, durationSeconds = 240L, trafficCondition = TrafficCondition.FREE_FLOW, engineUsed = RoutingEngineType.OSRM),
                    "C.BNI0002" to DrivingMetrics(distanceMeters = 800L, durationSeconds = 90L, trafficCondition = TrafficCondition.FREE_FLOW, engineUsed = RoutingEngineType.OSRM)
                )
            }
        }

        val st1 = dcStation("C.BNI0001", "VinFast - Phố Đỉnh, Quế Võ", "Phố Đỉnh, Quế Võ", 21.1505, 106.1505)
        val st2 = dcStation("C.BNI0002", "VinFast - Trần Hưng Đạo, Bắc Ninh", "Trần Hưng Đạo, Bắc Ninh", 21.1800, 106.1800)
        fakeRepository.stationsToReturn = listOf(st1, st2)

        val vmA = NearbyViewModel(
            repository = fakeRepository,
            sessionManager = sessionManager,
            locationService = fakeLocationService,
            routingPreferencesManager = prefsManager,
            routingCoordinator = routingA,
            filterPreferences = filterPrefs,
            smartFilterPreferences = smartFilterPrefs,
            stationNameResolver = resolverA,
            dispatcher = mainDispatcher,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
            routingDebounceMs = 0L
        )

        vmA.scanNearbyStations().join()
        // Routing finished first; verify drivingMetrics & sort order already applied
        awaitCondition { !vmA.uiState.value.isRoutingLoading }
        assertEquals("C.BNI0002", vmA.uiState.value.top10DisplayStations[0].id)
        assertEquals(800L, vmA.uiState.value.top10DisplayStations[0].drivingMetrics?.distanceMeters)

        // Now complete HTML enrichment after routing
        htmlGateA.complete(Unit)
        awaitCondition {
            vmA.uiState.value.top10DisplayStations.all { !EvcsStationNameResolver.needsEvcsNameEnrichment(it) }
        }

        val finalA = vmA.uiState.value.top10DisplayStations
        assertEquals("C.BNI0002", finalA[0].id)
        assertEquals("Bắc Ninh Center", finalA[0].name)
        assertEquals(800L, finalA[0].drivingMetrics?.distanceMeters)
        assertEquals("C.BNI0001", finalA[1].id)
        assertEquals("Phú Quý", finalA[1].name)
        assertEquals(2500L, finalA[1].drivingMetrics?.distanceMeters)

        // --- Ordering B: HTML enrichment finishes BEFORE slow routing ---
        val routingGateB = CompletableDeferred<Unit>()
        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val title = if (path.contains("c.bni0003")) {
                    "Trạm sạc Từ Sơn - Trạm Sạc EV"
                } else {
                    "Trạm sạc Tiên Du - Trạm Sạc EV"
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setBody("<html><head><title>$title</title></head><body></body></html>")
            }
        }

        val resolverB = EvcsStationNameResolver(
            httpClient = okHttpClient,
            htmlBaseUrl = mockWebServer.url("/").toString(),
            diskCache = StationNameDiskCache(storage = InMemorySessionStorage())
        )
        val routingB = ControllableRoutingCoordinator().apply {
            metricsProvider = { _ ->
                routingGateB.await()
                mapOf(
                    "C.BNI0003" to DrivingMetrics(distanceMeters = 3200L, durationSeconds = 300L, trafficCondition = TrafficCondition.FREE_FLOW, engineUsed = RoutingEngineType.OSRM),
                    "C.BNI0004" to DrivingMetrics(distanceMeters = 950L, durationSeconds = 100L, trafficCondition = TrafficCondition.FREE_FLOW, engineUsed = RoutingEngineType.OSRM)
                )
            }
        }

        val st3 = dcStation("C.BNI0003", "VinFast - Đồng Nguyên, Từ Sơn", "Đồng Nguyên, Từ Sơn", 21.2100, 106.2100)
        val st4 = dcStation("C.BNI0004", "VinFast - Lim, Tiên Du", "Lim, Tiên Du", 21.2500, 106.2500)
        fakeRepository.stationsToReturn = listOf(st3, st4)

        val vmB = NearbyViewModel(
            repository = fakeRepository,
            sessionManager = sessionManager,
            locationService = fakeLocationService,
            routingPreferencesManager = prefsManager,
            routingCoordinator = routingB,
            filterPreferences = filterPrefs,
            smartFilterPreferences = smartFilterPrefs,
            stationNameResolver = resolverB,
            dispatcher = mainDispatcher,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
            routingDebounceMs = 50L
        )

        val scanJobB = vmB.scanNearbyStations()
        // Wait for HTML enrichment to finish while routing is still blocked on routingGateB
        awaitCondition {
            vmB.uiState.value.top10DisplayStations.isNotEmpty() &&
                vmB.uiState.value.top10DisplayStations.all { !EvcsStationNameResolver.needsEvcsNameEnrichment(it) }
        }
        assertEquals("Từ Sơn", vmB.uiState.value.top10DisplayStations.first { it.id == "C.BNI0003" }.name)

        // Release slow routing and verify it does NOT overwrite enriched EVCS names
        routingGateB.complete(Unit)
        scanJobB.join()
        awaitCondition {
            !vmB.uiState.value.isRoutingLoading &&
                vmB.uiState.value.top10DisplayStations.all { it.drivingMetrics != null }
        }

        val finalB = vmB.uiState.value.top10DisplayStations
        assertEquals("C.BNI0004", finalB[0].id)
        assertEquals("Tiên Du", finalB[0].name)
        assertEquals(950L, finalB[0].drivingMetrics?.distanceMeters)
        assertEquals("C.BNI0003", finalB[1].id)
        assertEquals("Từ Sơn", finalB[1].name)
        assertEquals(3200L, finalB[1].drivingMetrics?.distanceMeters)
    }

    // =========================================================================
    // 5. Cancellation & HTTP 500 Error Resilience
    // =========================================================================

    @Test
    fun cancellationOnFilterSwitch_andHttp500Error_degradeGracefullyWithoutErrorBanner() = runBlocking {
        // Part A: Cancellation on filter switch
        val slowHtmlGate = CompletableDeferred<Unit>()
        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                runBlocking { slowHtmlGate.await() }
                return MockResponse()
                    .setResponseCode(200)
                    .setBody("<html><head><title>Trạm sạc Bị Hủy - Trạm Sạc EV</title></head><body></body></html>")
            }
        }

        val resolver = EvcsStationNameResolver(
            httpClient = okHttpClient,
            htmlBaseUrl = mockWebServer.url("/").toString(),
            diskCache = StationNameDiskCache(storage = InMemorySessionStorage())
        )
        val routingCoordinator = ControllableRoutingCoordinator()

        val oldStation = dcStation(
            id = "C.OLD001",
            name = "VinFast - Phố Cũ, Hà Nội",
            address = "Phố Cũ, Hà Nội",
            lat = 21.1520,
            lon = 106.1520,
            powers = listOf(PowerPort(typeWatts = 60_000L, label = "60kW", availablePlugs = 1, totalPlugs = 2))
        )
        val newStation = dcStation(
            id = "C.NEW002",
            name = "Trạm sạc Mới 250kW",
            address = "Phố Mới, Hà Nội",
            lat = 21.1620,
            lon = 106.1620,
            powers = listOf(PowerPort(typeWatts = 250_000L, label = "250kW", availablePlugs = 2, totalPlugs = 2))
        )
        fakeRepository.stationsToReturn = listOf(oldStation, newStation)

        val vmCancel = NearbyViewModel(
            repository = fakeRepository,
            sessionManager = sessionManager,
            locationService = fakeLocationService,
            routingPreferencesManager = prefsManager,
            routingCoordinator = routingCoordinator,
            filterPreferences = filterPrefs,
            smartFilterPreferences = smartFilterPrefs,
            stationNameResolver = resolver,
            dispatcher = mainDispatcher,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
            routingDebounceMs = 0L
        )

        vmCancel.scanNearbyStations().join()
        // Switch filter to 250kW while oldStation's HTML enrichment is still pending
        vmCancel.toggleWattageFilter(WattageOption.KW_250)?.join()
        // Release gate; cancelled job must not overwrite or throw
        slowHtmlGate.complete(Unit)
        delay(50L)
        assertNull(vmCancel.uiState.value.errorMessage)

        // Part B: HTTP 500 error resilience
        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setResponseCode(500).setBody("Internal Server Error")
            }
        }

        val errStation = dcStation(
            id = "C.ERR500",
            name = "VinFast - Đường Láng, Đống Đa",
            address = "Đường Láng, Đống Đa",
            lat = 21.1720,
            lon = 106.1720
        )
        fakeRepository.stationsToReturn = listOf(errStation)

        val errStorage = InMemorySessionStorage()
        val vmError = NearbyViewModel(
            repository = fakeRepository,
            sessionManager = sessionManager,
            locationService = fakeLocationService,
            routingPreferencesManager = prefsManager,
            routingCoordinator = routingCoordinator,
            filterPreferences = NearbyFilterPreferences(storage = errStorage),
            smartFilterPreferences = SmartFilterPreferences(storage = errStorage),
            stationNameResolver = EvcsStationNameResolver(
                httpClient = okHttpClient,
                htmlBaseUrl = mockWebServer.url("/").toString(),
                diskCache = StationNameDiskCache(storage = InMemorySessionStorage())
            ),
            dispatcher = mainDispatcher,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
            routingDebounceMs = 0L
        )

        vmError.scanNearbyStations().join()
        awaitCondition {
            !vmError.uiState.value.isRoutingLoading &&
                vmError.uiState.value.top10DisplayStations.firstOrNull()?.drivingMetrics != null
        }
        delay(50L)

        val displayed = vmError.uiState.value.top10DisplayStations.single()
        assertEquals("VinFast - Đường Láng, Đống Đa", displayed.name)
        assertNotNull(displayed.drivingMetrics)
        assertNull(vmError.uiState.value.errorMessage)
    }

}
