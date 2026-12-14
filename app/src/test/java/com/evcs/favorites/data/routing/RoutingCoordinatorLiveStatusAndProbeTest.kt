package com.evcs.favorites.data.routing

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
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

/**
 * Comprehensive Phase 02 verification test for:
 * - Dynamic fallbackOrder execution in AUTO mode
 * - Live status StateFlow (Idle, Calculating, Active, Failed, fromCache, usedCustomOsrm)
 * - Custom OSRM -> Public OSRM fallback & strict autoFallbackEnabled = false halt
 * - Strict single-engine modes (HERE_ONLY, VALHALLA_ONLY, OSRM_ONLY, GOOGLE_ONLY, HAVERSINE_ONLY)
 * - probeRoutingChain(...) coordinate resolution, cache isolation, and CancellationException propagation
 * - Settings-aware 50m/60s cache invalidation
 */
class RoutingCoordinatorLiveStatusAndProbeTest {

    private lateinit var mockServer: MockWebServer
    private lateinit var okHttpClient: OkHttpClient

    private val callOrder = mutableListOf<String>()
    private val googleCalls = AtomicInteger(0)
    private val hereCalls = AtomicInteger(0)
    private val valhallaCalls = AtomicInteger(0)
    private val osrmCalls = AtomicInteger(0)
    private val customOsrmCalls = AtomicInteger(0)

    private val originLat = 21.0285
    private val originLng = 105.8542
    private val destStation = RoutingDestination(
        id = "C.HNO0001",
        latitude = 21.0350,
        longitude = 105.8600
    )

    private val googleSuccessJson = """
        [
          {
            "originIndex": 0,
            "destinationIndex": 0,
            "status": {},
            "condition": "ROUTE_EXISTS",
            "distanceMeters": 1200,
            "duration": "180s",
            "staticDuration": "150s"
          }
        ]
    """.trimIndent()

    private val hereSuccessJson = """
        {
          "matrixId": "here-1",
          "matrix": {
            "numOrigins": 1,
            "numDestinations": 1,
            "travelTimes": [210],
            "distances": [1450],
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
                "distance": 1.6,
                "time": 240
              }
            ]
          ]
        }
    """.trimIndent()

    private val osrmSuccessJson = """
        {
          "code": "Ok",
          "durations": [[0.0, 260.0]],
          "distances": [[0.0, 1700.0]]
        }
    """.trimIndent()

    private val customOsrmSuccessJson = """
        {
          "code": "Ok",
          "durations": [[0.0, 190.0]],
          "distances": [[0.0, 1300.0]]
        }
    """.trimIndent()

    @Before
    fun setUp() {
        callOrder.clear()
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

    private fun buildCoordinator(
        includeHere: Boolean = true,
        includeValhalla: Boolean = true
    ): MultiTierRoutingCoordinator {
        val googleClient = GoogleRoutesClient(
            okHttpClient = okHttpClient,
            baseUrl = mockServer.url("/google/").toString()
        )
        val hereClient = if (includeHere) {
            HereMatrixRoutingClient(
                oauthManager = null,
                apiKey = "test-here-key",
                okHttpClient = okHttpClient,
                baseUrl = mockServer.url("/here/v8/matrix").toString()
            )
        } else {
            null
        }
        val valhallaClient = if (includeValhalla) {
            ValhallaRoutingClient(
                okHttpClient = okHttpClient,
                defaultBaseUrl = mockServer.url("/valhalla/").toString()
            )
        } else {
            null
        }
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
        googleResponse: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(200).setBody(googleSuccessJson) },
        hereResponse: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(200).setBody(hereSuccessJson) },
        valhallaResponse: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(200).setBody(valhallaSuccessJson) },
        osrmResponse: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(200).setBody(osrmSuccessJson) },
        customOsrmResponse: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(200).setBody(customOsrmSuccessJson) }
    ) {
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/google/") -> {
                        synchronized(callOrder) { callOrder.add("GOOGLE") }
                        googleCalls.incrementAndGet()
                        googleResponse(request)
                    }
                    path.startsWith("/here/") -> {
                        synchronized(callOrder) { callOrder.add("HERE") }
                        hereCalls.incrementAndGet()
                        hereResponse(request)
                    }
                    path.startsWith("/valhalla/") -> {
                        synchronized(callOrder) { callOrder.add("VALHALLA") }
                        valhallaCalls.incrementAndGet()
                        valhallaResponse(request)
                    }
                    path.startsWith("/custom-osrm/") -> {
                        synchronized(callOrder) { callOrder.add("CUSTOM_OSRM") }
                        customOsrmCalls.incrementAndGet()
                        customOsrmResponse(request)
                    }
                    path.startsWith("/osrm/") -> {
                        synchronized(callOrder) { callOrder.add("OSRM") }
                        osrmCalls.incrementAndGet()
                        osrmResponse(request)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    @Test
    fun `scenario 1 - default AUTO cascade calls HERE first with isFallback false and Idle initial status`() = runBlocking {
        installDispatcher()
        val coordinator = buildCoordinator()
        assertEquals(RoutingLiveStatus.Idle, coordinator.liveStatus.value)

        val settings = RoutingSettings(
            preferredEngine = RoutingEngineMode.AUTO,
            autoFallbackEnabled = true
        )
        val result = coordinator.calculateRoutes(originLat, originLng, listOf(destStation), settings)

        assertEquals(1, result.size)
        assertEquals(RoutingEngineType.HERE, result[destStation.id]?.engineUsed)
        assertEquals(listOf("HERE"), callOrder)

        val status = coordinator.liveStatus.value as RoutingLiveStatus.Active
        assertEquals(RoutingEngineMode.AUTO, status.mode)
        assertEquals(RoutingEngineType.HERE, status.engineUsed)
        assertFalse(status.isFallback)
        assertEquals(RoutingEngineType.HERE, status.primaryExpectedEngine)
        assertEquals(1, status.stationCount)
        assertFalse(status.fromCache)
        assertEquals(1, status.attempts.size)
        assertEquals(RoutingAttemptOutcome.SUCCESS, status.attempts[0].outcome)
        assertEquals(RoutingEngineType.HERE, status.attempts[0].engine)
    }

    @Test
    fun `scenario 2 - reordered fallbackOrder VALHALLA GOOGLE HERE OSRM skips blank Google key and falls back to HERE`() = runBlocking {
        installDispatcher(
            valhallaResponse = { MockResponse().setResponseCode(500).setBody("Valhalla down") },
            hereResponse = { MockResponse().setResponseCode(200).setBody(hereSuccessJson) }
        )
        val coordinator = buildCoordinator()
        val settings = RoutingSettings(
            googleApiKey = "",
            preferredEngine = RoutingEngineMode.AUTO,
            autoFallbackEnabled = true,
            fallbackOrder = listOf(
                RoutingEngineType.VALHALLA,
                RoutingEngineType.GOOGLE,
                RoutingEngineType.HERE,
                RoutingEngineType.OSRM
            )
        )

        val result = coordinator.calculateRoutes(originLat, originLng, listOf(destStation), settings)

        assertEquals(RoutingEngineType.HERE, result[destStation.id]?.engineUsed)
        assertEquals(listOf("VALHALLA", "HERE"), callOrder)

        val status = coordinator.liveStatus.value as RoutingLiveStatus.Active
        assertEquals(RoutingEngineType.HERE, status.engineUsed)
        assertTrue(status.isFallback)
        assertEquals(RoutingEngineType.VALHALLA, status.primaryExpectedEngine)
        assertEquals(3, status.attempts.size)
        assertEquals(RoutingEngineType.VALHALLA to RoutingAttemptOutcome.FAILED, status.attempts[0].engine to status.attempts[0].outcome)
        assertEquals(RoutingEngineType.GOOGLE to RoutingAttemptOutcome.SKIPPED_NO_KEY, status.attempts[1].engine to status.attempts[1].outcome)
        assertEquals(RoutingEngineType.HERE to RoutingAttemptOutcome.SUCCESS, status.attempts[2].engine to status.attempts[2].outcome)
    }

    @Test
    fun `scenario 3 - custom OSRM succeeds with usedCustomOsrm true, falls back to public OSRM when enabled, and halts when disabled`() = runBlocking {
        installDispatcher()
        val coordinator = buildCoordinator()
        val customUrl = mockServer.url("/custom-osrm/").toString()
        val osrmFirstOrder = listOf(
            RoutingEngineType.OSRM,
            RoutingEngineType.HERE,
            RoutingEngineType.VALHALLA,
            RoutingEngineType.GOOGLE
        )

        // 3A: Custom OSRM succeeds
        val customSuccess = coordinator.calculateRoutes(
            originLat,
            originLng,
            listOf(destStation),
            RoutingSettings(
                preferredEngine = RoutingEngineMode.AUTO,
                autoFallbackEnabled = true,
                customOsrmServerUrl = customUrl,
                fallbackOrder = osrmFirstOrder
            ),
            forceRefresh = true
        )
        assertEquals(1300L, customSuccess[destStation.id]?.distanceMeters)
        val activeCustom = coordinator.liveStatus.value as RoutingLiveStatus.Active
        assertTrue(activeCustom.usedCustomOsrm)
        assertFalse(activeCustom.isFallback)
        assertEquals(1, customOsrmCalls.get())
        assertEquals(0, osrmCalls.get())

        // 3B: Custom OSRM 503 -> falls back to public OSRM when autoFallbackEnabled = true
        callOrder.clear()
        installDispatcher(
            customOsrmResponse = { MockResponse().setResponseCode(503).setBody("Custom OSRM down") },
            osrmResponse = { MockResponse().setResponseCode(200).setBody(osrmSuccessJson) }
        )
        val publicFallback = coordinator.calculateRoutes(
            originLat,
            originLng,
            listOf(destStation),
            RoutingSettings(
                preferredEngine = RoutingEngineMode.AUTO,
                autoFallbackEnabled = true,
                customOsrmServerUrl = customUrl,
                fallbackOrder = osrmFirstOrder
            ),
            forceRefresh = true
        )
        assertEquals(1700L, publicFallback[destStation.id]?.distanceMeters)
        assertEquals(listOf("CUSTOM_OSRM", "OSRM"), callOrder)
        val activePublicFallback = coordinator.liveStatus.value as RoutingLiveStatus.Active
        assertFalse(activePublicFallback.usedCustomOsrm)
        assertTrue(activePublicFallback.isFallback)
        assertTrue(activePublicFallback.attempts[0].usedCustomServer)
        assertEquals(RoutingAttemptOutcome.FAILED, activePublicFallback.attempts[0].outcome)
        assertFalse(activePublicFallback.attempts[1].usedCustomServer)
        assertEquals(RoutingAttemptOutcome.SUCCESS, activePublicFallback.attempts[1].outcome)

        // 3C: Custom OSRM 503 with autoFallbackEnabled = false halts immediately
        callOrder.clear()
        val strictFail = coordinator.calculateRoutes(
            originLat,
            originLng,
            listOf(destStation),
            RoutingSettings(
                preferredEngine = RoutingEngineMode.AUTO,
                autoFallbackEnabled = false,
                customOsrmServerUrl = customUrl,
                fallbackOrder = osrmFirstOrder
            ),
            forceRefresh = true
        )
        assertTrue(strictFail.isEmpty())
        assertEquals(listOf("CUSTOM_OSRM"), callOrder)
        val failedStatus = coordinator.liveStatus.value as RoutingLiveStatus.Failed
        assertEquals(RoutingEngineMode.AUTO, failedStatus.mode)
        assertEquals(1, failedStatus.attempts.size)
        assertTrue(failedStatus.attempts[0].usedCustomServer)
    }

    @Test
    fun `scenario 4 - strict single-engine modes emit accurate Active and Failed liveStatus and redact secret keys`() = runBlocking {
        installDispatcher(
            googleResponse = { MockResponse().setResponseCode(403).setBody("Forbidden for secret_key_xyz") }
        )
        val coordinator = buildCoordinator()

        // HERE_ONLY
        coordinator.calculateRoutes(
            originLat, originLng, listOf(destStation),
            RoutingSettings(preferredEngine = RoutingEngineMode.HERE_ONLY, autoFallbackEnabled = false),
            forceRefresh = true
        )
        assertEquals(RoutingEngineType.HERE, (coordinator.liveStatus.value as RoutingLiveStatus.Active).engineUsed)

        // VALHALLA_ONLY
        coordinator.calculateRoutes(
            originLat, originLng, listOf(destStation),
            RoutingSettings(preferredEngine = RoutingEngineMode.VALHALLA_ONLY, autoFallbackEnabled = false),
            forceRefresh = true
        )
        assertEquals(RoutingEngineType.VALHALLA, (coordinator.liveStatus.value as RoutingLiveStatus.Active).engineUsed)

        // OSRM_ONLY
        coordinator.calculateRoutes(
            originLat, originLng, listOf(destStation),
            RoutingSettings(preferredEngine = RoutingEngineMode.OSRM_ONLY, autoFallbackEnabled = false),
            forceRefresh = true
        )
        assertEquals(RoutingEngineType.OSRM, (coordinator.liveStatus.value as RoutingLiveStatus.Active).engineUsed)

        // HAVERSINE_ONLY
        coordinator.calculateRoutes(
            originLat, originLng, listOf(destStation),
            RoutingSettings(preferredEngine = RoutingEngineMode.HAVERSINE_ONLY),
            forceRefresh = true
        )
        assertEquals(RoutingEngineType.HAVERSINE, (coordinator.liveStatus.value as RoutingLiveStatus.Active).engineUsed)

        // GOOGLE_ONLY failure redacts secret
        val secretKey = "AIzaSecretTestKey999"
        val googleFail = coordinator.calculateRoutes(
            originLat, originLng, listOf(destStation),
            RoutingSettings(googleApiKey = secretKey, preferredEngine = RoutingEngineMode.GOOGLE_ONLY),
            forceRefresh = true
        )
        assertTrue(googleFail.isEmpty())
        val failed = coordinator.liveStatus.value as RoutingLiveStatus.Failed
        assertEquals(RoutingEngineMode.GOOGLE_ONLY, failed.mode)
        assertFalse(failed.reason.contains(secretKey))
        assertFalse(failed.attempts.first().detail.orEmpty().contains(secretKey))
    }

    @Test
    fun `scenario 5 - probeRoutingChain uses Vietnam fallback coordinates, isolates cachedMetrics, updates liveStatus, and propagates CancellationException`() = runBlocking {
        var capturedHereBody = ""
        installDispatcher(
            hereResponse = { req ->
                capturedHereBody = req.body.readUtf8()
                MockResponse().setResponseCode(200).setBody(hereSuccessJson)
            }
        )
        val coordinator = buildCoordinator()

        // Probe with null GPS -> uses PROBE_FALLBACK_ORIGIN_LAT / LNG and does not mutate cachedMetrics
        val probeResult = coordinator.probeRoutingChain(
            settings = RoutingSettings(preferredEngine = RoutingEngineMode.AUTO),
            originLat = null,
            originLng = null
        )
        assertTrue(probeResult.liveStatus is RoutingLiveStatus.Active)
        assertEquals(probeResult.liveStatus, coordinator.liveStatus.value)
        assertTrue(capturedHereBody.contains("21.0285"))
        assertTrue(capturedHereBody.contains("105.8542"))
        assertTrue(coordinator.cachedMetrics.isEmpty())
        assertNull(coordinator.cachedOriginLat)

        // CancellationException propagation during slow probe
        installDispatcher(
            hereResponse = {
                Thread.sleep(1500)
                MockResponse().setResponseCode(200).setBody(hereSuccessJson)
            }
        )
        val job = async {
            coordinator.probeRoutingChain(
                settings = RoutingSettings(preferredEngine = RoutingEngineMode.HERE_ONLY, autoFallbackEnabled = false),
                originLat = originLat,
                originLng = originLng
            )
        }
        delay(50)
        job.cancel(CancellationException("Cancelled by user"))
        var caughtCancellation = false
        try {
            job.await()
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue("CancellationException must propagate", caughtCancellation)
    }

    @Test
    fun `scenario 6 - settings-aware cache hits when unchanged and invalidates automatically when fallbackOrder changes`() = runBlocking {
        installDispatcher()
        val coordinator = buildCoordinator()
        var fakeNow = 5_000_000L
        coordinator.timeProvider = { fakeNow }

        val hereFirstSettings = RoutingSettings(
            preferredEngine = RoutingEngineMode.AUTO,
            fallbackOrder = listOf(
                RoutingEngineType.HERE,
                RoutingEngineType.VALHALLA,
                RoutingEngineType.OSRM,
                RoutingEngineType.GOOGLE
            )
        )

        // First call -> network HERE
        coordinator.calculateRoutes(originLat, originLng, listOf(destStation), hereFirstSettings)
        assertEquals(1, hereCalls.get())
        assertEquals(0, valhallaCalls.get())
        val firstStatus = coordinator.liveStatus.value as RoutingLiveStatus.Active
        assertFalse(firstStatus.fromCache)

        // Second call within 60s & 50m with identical settings -> cache hit (fromCache = true)
        fakeNow += 10_000L
        coordinator.calculateRoutes(originLat, originLng, listOf(destStation), hereFirstSettings)
        assertEquals(1, hereCalls.get())
        assertEquals(0, valhallaCalls.get())
        val cachedStatus = coordinator.liveStatus.value as RoutingLiveStatus.Active
        assertTrue(cachedStatus.fromCache)
        assertEquals(RoutingEngineType.HERE, cachedStatus.engineUsed)
        assertEquals(fakeNow, cachedStatus.updatedAtMs)

        // Third call within 60s & 50m, but fallbackOrder changed to VALHALLA first -> cache miss!
        val valhallaFirstSettings = hereFirstSettings.copy(
            fallbackOrder = listOf(
                RoutingEngineType.VALHALLA,
                RoutingEngineType.HERE,
                RoutingEngineType.OSRM,
                RoutingEngineType.GOOGLE
            )
        )
        val reorderedResult = coordinator.calculateRoutes(originLat, originLng, listOf(destStation), valhallaFirstSettings)
        assertEquals(RoutingEngineType.VALHALLA, reorderedResult[destStation.id]?.engineUsed)
        assertEquals(1, hereCalls.get())
        assertEquals(1, valhallaCalls.get())
        val refreshedStatus = coordinator.liveStatus.value as RoutingLiveStatus.Active
        assertFalse(refreshedStatus.fromCache)
        assertEquals(RoutingEngineType.VALHALLA, refreshedStatus.engineUsed)
    }
}
