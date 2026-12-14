package com.evcs.favorites.data.routing

import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.di.DefaultAppContainer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Comprehensive Phase 04 verification suite for the 5-Tier MultiTierRoutingCoordinator,
 * AUTO default preference migration, DI container wiring, and 50m/60s coordinate cache.
 */
class MultiTierHereValhallaRoutingIntegrationTest {

    private lateinit var mockServer: MockWebServer
    private lateinit var okHttpClient: OkHttpClient

    private val googleCalls = AtomicInteger(0)
    private val hereCalls = AtomicInteger(0)
    private val valhallaCalls = AtomicInteger(0)
    private val osrmCalls = AtomicInteger(0)
    private val customOsrmCalls = AtomicInteger(0)

    private val originLat = 21.154042
    private val originLng = 106.151743
    private val destStation = RoutingDestination(
        id = "C.BNI0311",
        latitude = 21.165000,
        longitude = 106.160000
    )

    private val hereSuccessJson = """
        {
          "matrixId": "here-matrix-1",
          "matrix": {
            "numOrigins": 1,
            "numDestinations": 1,
            "travelTimes": [264],
            "distances": [1488],
            "errorCodes": [0]
          }
        }
    """.trimIndent()

    private val valhallaSuccessJson = """
        {
          "units": "km",
          "sources_to_targets": [
            [
              {
                "from_index": 0,
                "to_index": 0,
                "distance": 1.65,
                "time": 290
              }
            ]
          ]
        }
    """.trimIndent()

    private val osrmSuccessJson = """
        {
          "code": "Ok",
          "durations": [[0.0, 310.0]],
          "distances": [[0.0, 2100.0]]
        }
    """.trimIndent()

    private val customOsrmSuccessJson = """
        {
          "code": "Ok",
          "durations": [[0.0, 195.0]],
          "distances": [[0.0, 1400.0]]
        }
    """.trimIndent()

    @Before
    fun setUp() {
        googleCalls.set(0)
        hereCalls.set(0)
        valhallaCalls.set(0)
        osrmCalls.set(0)
        customOsrmCalls.set(0)

        mockServer = MockWebServer()
        mockServer.start()

        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        mockServer.shutdown()
    }

    private fun buildCoordinator(): MultiTierRoutingCoordinator {
        val googleClient = GoogleRoutesClient(
            okHttpClient = okHttpClient,
            baseUrl = mockServer.url("/google/").toString()
        )
        val hereClient = HereMatrixRoutingClient(
            oauthManager = null,
            apiKey = "test-here-api-key",
            okHttpClient = okHttpClient,
            baseUrl = mockServer.url("/here/v8/matrix").toString()
        )
        val valhallaClient = ValhallaRoutingClient(
            okHttpClient = okHttpClient,
            defaultBaseUrl = mockServer.url("/valhalla/").toString()
        )
        val osrmClient = OsrmRoutingClient(
            okHttpClient = okHttpClient,
            defaultBaseUrl = mockServer.url("/osrm/").toString()
        )

        return MultiTierRoutingCoordinator(
            googleClient = googleClient,
            osrmClient = osrmClient,
            ioDispatcher = Dispatchers.IO,
            hereClient = hereClient,
            valhallaClient = valhallaClient
        )
    }

    private fun installDispatcher(
        googleResponse: () -> MockResponse = { MockResponse().setResponseCode(403).setBody("{}") },
        hereResponse: () -> MockResponse = { MockResponse().setResponseCode(200).setBody(hereSuccessJson) },
        valhallaResponse: () -> MockResponse = { MockResponse().setResponseCode(200).setBody(valhallaSuccessJson) },
        osrmResponse: () -> MockResponse = { MockResponse().setResponseCode(200).setBody(osrmSuccessJson) },
        customOsrmResponse: () -> MockResponse = { MockResponse().setResponseCode(200).setBody(customOsrmSuccessJson) }
    ) {
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/google/") -> {
                        googleCalls.incrementAndGet()
                        googleResponse()
                    }
                    path.startsWith("/here/") -> {
                        hereCalls.incrementAndGet()
                        hereResponse()
                    }
                    path.startsWith("/valhalla/") -> {
                        valhallaCalls.incrementAndGet()
                        valhallaResponse()
                    }
                    path.startsWith("/custom-osrm/") -> {
                        customOsrmCalls.incrementAndGet()
                        customOsrmResponse()
                    }
                    path.startsWith("/osrm/") -> {
                        osrmCalls.incrementAndGet()
                        osrmResponse()
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    @Test
    fun `test 1 - AUTO mode with blank Google key calls HERE Matrix v8 and skips Valhalla and OSRM`() = runBlocking {
        installDispatcher()
        val coordinator = buildCoordinator()
        val settings = RoutingSettings(
            googleApiKey = "",
            preferredEngine = RoutingEngineMode.AUTO,
            autoFallbackEnabled = true
        )

        val result = coordinator.calculateRoutes(originLat, originLng, listOf(destStation), settings)

        assertEquals(1, result.size)
        val metrics = result["C.BNI0311"]
        assertNotNull(metrics)
        assertEquals(1488L, metrics!!.distanceMeters)
        assertEquals(264L, metrics.durationSeconds)
        assertEquals(RoutingEngineType.HERE, metrics.engineUsed)

        assertEquals(0, googleCalls.get())
        assertEquals(1, hereCalls.get())
        assertEquals(0, valhallaCalls.get())
        assertEquals(0, osrmCalls.get())
    }

    @Test
    fun `test 2 - AUTO cascade Google 403 to HERE 429 to Valhalla 200 without calling OSRM`() = runBlocking {
        installDispatcher(
            googleResponse = { MockResponse().setResponseCode(403).setBody("{\"error\":\"forbidden\"}") },
            hereResponse = { MockResponse().setResponseCode(429).setBody("{\"error\":\"rate_limited\"}") },
            valhallaResponse = { MockResponse().setResponseCode(200).setBody(valhallaSuccessJson) }
        )
        val coordinator = buildCoordinator()
        val settings = RoutingSettings(
            googleApiKey = "AIzaSyByokKey123",
            preferredEngine = RoutingEngineMode.AUTO,
            autoFallbackEnabled = true,
            fallbackOrder = listOf(
                RoutingEngineType.GOOGLE,
                RoutingEngineType.HERE,
                RoutingEngineType.VALHALLA,
                RoutingEngineType.OSRM
            )
        )

        val result = coordinator.calculateRoutes(originLat, originLng, listOf(destStation), settings)

        val metrics = result["C.BNI0311"]
        assertNotNull(metrics)
        assertEquals(1650L, metrics!!.distanceMeters)
        assertEquals(290L, metrics.durationSeconds)
        assertEquals(RoutingEngineType.VALHALLA, metrics.engineUsed)

        assertEquals(1, googleCalls.get())
        assertEquals(1, hereCalls.get())
        assertEquals(1, valhallaCalls.get())
        assertEquals(0, osrmCalls.get())
    }

    @Test
    fun `test 3 - AUTO secondary cascade HERE 500 to Valhalla 503 to OSRM 200`() = runBlocking {
        installDispatcher(
            hereResponse = { MockResponse().setResponseCode(500).setBody("Internal Server Error") },
            valhallaResponse = { MockResponse().setResponseCode(503).setBody("Service Unavailable") },
            osrmResponse = { MockResponse().setResponseCode(200).setBody(osrmSuccessJson) }
        )
        val coordinator = buildCoordinator()
        val settings = RoutingSettings(
            googleApiKey = "",
            preferredEngine = RoutingEngineMode.AUTO,
            autoFallbackEnabled = true
        )

        val result = coordinator.calculateRoutes(originLat, originLng, listOf(destStation), settings)

        val metrics = result["C.BNI0311"]
        assertNotNull(metrics)
        assertEquals(2100L, metrics!!.distanceMeters)
        assertEquals(310L, metrics.durationSeconds)
        assertEquals(RoutingEngineType.OSRM, metrics.engineUsed)

        assertEquals(0, googleCalls.get())
        assertEquals(1, hereCalls.get())
        assertEquals(1, valhallaCalls.get())
        assertEquals(1, osrmCalls.get())
    }

    @Test
    fun `test 4 - AUTO offline fallback returns Haversine when enabled and emptyMap when disabled`() = runBlocking {
        installDispatcher(
            hereResponse = { MockResponse().setResponseCode(500) },
            valhallaResponse = { MockResponse().setResponseCode(500) },
            osrmResponse = { MockResponse().setResponseCode(500) }
        )
        val coordinator = buildCoordinator()

        val fallbackEnabledResult = coordinator.calculateRoutes(
            originLat,
            originLng,
            listOf(destStation),
            RoutingSettings(preferredEngine = RoutingEngineMode.AUTO, autoFallbackEnabled = true),
            forceRefresh = true
        )
        assertEquals(1, fallbackEnabledResult.size)
        assertEquals(RoutingEngineType.HAVERSINE, fallbackEnabledResult["C.BNI0311"]?.engineUsed)
        assertTrue((fallbackEnabledResult["C.BNI0311"]?.distanceMeters ?: 0L) > 0L)
        assertEquals(1, hereCalls.get())
        assertEquals(1, valhallaCalls.get())
        assertEquals(1, osrmCalls.get())

        // Reset counters and test autoFallbackEnabled = false (stops at first failing tier)
        hereCalls.set(0)
        valhallaCalls.set(0)
        osrmCalls.set(0)

        val strictDisabledResult = coordinator.calculateRoutes(
            originLat,
            originLng,
            listOf(destStation),
            RoutingSettings(preferredEngine = RoutingEngineMode.AUTO, autoFallbackEnabled = false),
            forceRefresh = true
        )
        assertTrue(strictDisabledResult.isEmpty())
        assertEquals(1, hereCalls.get())
        assertEquals(0, valhallaCalls.get())
        assertEquals(0, osrmCalls.get())
    }

    @Test
    fun `test 5 - strict modes, customOsrmServerUrl priority, AUTO preference migration, DI wiring, and 50m 60s cache`() = runBlocking {
        installDispatcher()
        val coordinator = buildCoordinator()

        // A. HERE_ONLY
        val hereOnly = coordinator.calculateRoutes(
            originLat,
            originLng,
            listOf(destStation),
            RoutingSettings(preferredEngine = RoutingEngineMode.HERE_ONLY, autoFallbackEnabled = false),
            forceRefresh = true
        )
        assertEquals(RoutingEngineType.HERE, hereOnly["C.BNI0311"]?.engineUsed)
        assertEquals(1, hereCalls.get())
        assertEquals(0, valhallaCalls.get())

        // B. 50m / 60s cache hit on repeated call within displacement & TTL
        var fakeNow = 1_000_000L
        coordinator.clearRoutingCache()
        coordinator.timeProvider = { fakeNow }

        val firstCall = coordinator.calculateRoutes(
            originLat,
            originLng,
            listOf(destStation),
            RoutingSettings(preferredEngine = RoutingEngineMode.HERE_ONLY)
        )
        assertEquals(RoutingEngineType.HERE, firstCall["C.BNI0311"]?.engineUsed)
        assertEquals(2, hereCalls.get())

        fakeNow += 15_000L // within 60_000ms and 0m displacement
        val cachedCall = coordinator.calculateRoutes(
            originLat + 0.00005, // ~5.5m < 50m
            originLng,
            listOf(destStation),
            RoutingSettings(preferredEngine = RoutingEngineMode.HERE_ONLY)
        )
        assertEquals(RoutingEngineType.HERE, cachedCall["C.BNI0311"]?.engineUsed)
        assertEquals(1488L, cachedCall["C.BNI0311"]?.distanceMeters)
        assertEquals(2, hereCalls.get()) // 0 additional HTTP calls

        // C. VALHALLA_ONLY
        val valhallaOnly = coordinator.calculateRoutes(
            originLat,
            originLng,
            listOf(destStation),
            RoutingSettings(preferredEngine = RoutingEngineMode.VALHALLA_ONLY, autoFallbackEnabled = false),
            forceRefresh = true
        )
        assertEquals(RoutingEngineType.VALHALLA, valhallaOnly["C.BNI0311"]?.engineUsed)
        assertEquals(1, valhallaCalls.get())

        // D. customOsrmServerUrl priority in AUTO
        val customOsrmUrl = mockServer.url("/custom-osrm/").toString()
        val customAuto = coordinator.calculateRoutes(
            originLat,
            originLng,
            listOf(destStation),
            RoutingSettings(
                preferredEngine = RoutingEngineMode.AUTO,
                customOsrmServerUrl = customOsrmUrl,
                fallbackOrder = listOf(
                    RoutingEngineType.OSRM,
                    RoutingEngineType.HERE,
                    RoutingEngineType.VALHALLA,
                    RoutingEngineType.GOOGLE
                )
            ),
            forceRefresh = true
        )
        assertEquals(RoutingEngineType.OSRM, customAuto["C.BNI0311"]?.engineUsed)
        assertEquals(1400L, customAuto["C.BNI0311"]?.distanceMeters)
        assertEquals(1, customOsrmCalls.get())
        assertEquals(2, hereCalls.get()) // HERE was not called

        // E. RoutingPreferencesManager AUTO default & migration
        val storage = InMemorySessionStorage()
        val prefsManager = RoutingPreferencesManager(storage = storage)
        assertEquals(RoutingEngineMode.AUTO, prefsManager.loadSettings().preferredEngine)
        storage.putString(RoutingPreferencesManager.KEY_PREFERRED_ENGINE, "AUTO")
        assertEquals(RoutingEngineMode.AUTO, prefsManager.loadSettings().preferredEngine)
        storage.putString(RoutingPreferencesManager.KEY_PREFERRED_ENGINE, "INVALID_VALUE")
        assertEquals(RoutingEngineMode.AUTO, prefsManager.loadSettings().preferredEngine)

        // F. DefaultAppContainer singleton DI wiring
        val container = DefaultAppContainer(context = null)
        assertNotNull(container.hereMatrixRoutingClient)
        assertNotNull(container.valhallaRoutingClient)
        assertSame(container.multiTierRoutingCoordinator, container.multiTierRoutingCoordinator)
    }
}
