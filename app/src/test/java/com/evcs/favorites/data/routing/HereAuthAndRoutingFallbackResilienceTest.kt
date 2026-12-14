package com.evcs.favorites.data.routing

import com.evcs.favorites.data.network.here.HereOAuthManager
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Verifies fail-fast credential checks, OAuth negative caching, circuit-breaker cooldowns,
 * and OSRM_ONLY custom-to-public fallback resilience.
 */
class HereAuthAndRoutingFallbackResilienceTest {

    private lateinit var mockServer: MockWebServer
    private lateinit var okHttpClient: OkHttpClient

    private val originLat = 21.0285
    private val originLng = 105.8542
    private val destStation = RoutingDestination(
        id = "C.HNO0001",
        latitude = 21.0245,
        longitude = 105.8412
    )

    private val hereSuccessJson = """
        {
          "matrixId": "here-ok",
          "matrix": {
            "numOrigins": 1,
            "numDestinations": 1,
            "travelTimes": [300],
            "distances": [2200],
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
                "distance": 2.3,
                "time": 320
              }
            ]
          ]
        }
    """.trimIndent()

    private val osrmSuccessJson = """
        {
          "code": "Ok",
          "durations": [[0.0, 340.0]],
          "distances": [[0.0, 2400.0]]
        }
    """.trimIndent()

    @Before
    fun setUp() {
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

    @Test
    fun `here matrix client fails fast with zero HTTP requests when apiKey and oauth are missing`() = runBlocking {
        val clientWithNullOauth = HereMatrixRoutingClient(
            oauthManager = null,
            apiKey = "",
            okHttpClient = okHttpClient,
            baseUrl = mockServer.url("/here/v8/matrix").toString()
        )
        val result1 = clientWithNullOauth.computeMatrix(originLat, originLng, listOf(destStation))
        assertTrue(result1.isFailure)
        val ex1 = result1.exceptionOrNull() as? RoutingApiException
        assertEquals(401, ex1?.statusCode)
        assertEquals(0, mockServer.requestCount)

        val blankOauth = HereOAuthManager(
            accessKeyId = "",
            accessKeySecret = "",
            tokenUrl = mockServer.url("/oauth2/token").toString(),
            client = okHttpClient
        )
        val clientWithBlankOauth = HereMatrixRoutingClient(
            oauthManager = blankOauth,
            apiKey = "   ",
            okHttpClient = okHttpClient,
            baseUrl = mockServer.url("/here/v8/matrix").toString()
        )
        val result2 = clientWithBlankOauth.computeMatrix(originLat, originLng, listOf(destStation))
        assertTrue(result2.isFailure)
        assertEquals(401, (result2.exceptionOrNull() as? RoutingApiException)?.statusCode)
        assertEquals(0, mockServer.requestCount)
    }

    @Test
    fun `oauth 401 negative caching prevents repeated token requests and lets matrix fall back to apiKey`() = runBlocking {
        val oauthCalls = AtomicInteger(0)
        val matrixCalls = AtomicInteger(0)
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/oauth2/token") -> {
                        oauthCalls.incrementAndGet()
                        MockResponse().setResponseCode(401).setBody("""{"error":"invalid_client"}""")
                    }
                    path.startsWith("/here/v8/matrix") -> {
                        matrixCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(hereSuccessJson)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        var fakeNow = 1_000_000L
        val oauthManager = HereOAuthManager(
            accessKeyId = "bad_id",
            accessKeySecret = "bad_secret",
            tokenUrl = mockServer.url("/oauth2/token").toString(),
            client = okHttpClient,
            timeProvider = { fakeNow },
            authFailureCooldownMs = 300_000L
        )
        val matrixClient = HereMatrixRoutingClient(
            oauthManager = oauthManager,
            apiKey = "valid-fallback-api-key",
            okHttpClient = okHttpClient,
            baseUrl = mockServer.url("/here/v8/matrix").toString()
        )

        // First call: hits OAuth once (401 -> cached), then falls back to apiKey (200)
        val first = matrixClient.computeMatrix(originLat, originLng, listOf(destStation))
        assertTrue(first.isSuccess)
        assertEquals(1, oauthCalls.get())
        assertEquals(1, oauthManager.networkRequestCount)
        assertEquals(1, matrixCalls.get())

        // Second call within cooldown: skips OAuth (0 new token requests), goes straight to apiKey
        fakeNow += 60_000L
        val second = matrixClient.computeMatrix(originLat, originLng, listOf(destStation))
        assertTrue(second.isSuccess)
        assertEquals(1, oauthCalls.get())
        assertEquals(1, oauthManager.networkRequestCount)
        assertEquals(2, matrixCalls.get())

        // Force refresh bypasses negative cache
        val forced = oauthManager.getAccessToken(forceRefresh = true)
        assertTrue(forced.isFailure)
        assertEquals(2, oauthCalls.get())

        // Advancing past cooldown allows OAuth attempt again
        fakeNow += 301_000L
        val afterCooldown = oauthManager.getAccessToken(forceRefresh = false)
        assertTrue(afterCooldown.isFailure)
        assertEquals(3, oauthCalls.get())
    }

    @Test
    fun `AUTO mode skips unconfigured HERE with SKIPPED_NO_KEY and marks Valhalla as primary`() = runBlocking {
        val hereCalls = AtomicInteger(0)
        val valhallaCalls = AtomicInteger(0)
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/here/") -> {
                        hereCalls.incrementAndGet()
                        MockResponse().setResponseCode(401).setBody("No credentials found")
                    }
                    path.startsWith("/valhalla/") -> {
                        valhallaCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(valhallaSuccessJson)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val coordinator = MultiTierRoutingCoordinator(
            googleClient = GoogleRoutesClient(okHttpClient = okHttpClient, baseUrl = mockServer.url("/google/").toString()),
            osrmClient = OsrmRoutingClient(okHttpClient = okHttpClient, defaultBaseUrl = mockServer.url("/osrm/").toString()),
            ioDispatcher = Dispatchers.IO,
            hereClient = HereMatrixRoutingClient(
                oauthManager = null,
                apiKey = "",
                okHttpClient = okHttpClient,
                baseUrl = mockServer.url("/here/v8/matrix").toString()
            ),
            valhallaClient = ValhallaRoutingClient(
                okHttpClient = okHttpClient,
                defaultBaseUrl = mockServer.url("/valhalla/").toString()
            )
        )

        val result = coordinator.calculateRoutes(
            originLat,
            originLng,
            listOf(destStation),
            RoutingSettings(preferredEngine = RoutingEngineMode.AUTO, autoFallbackEnabled = true)
        )

        assertEquals(RoutingEngineType.VALHALLA, result[destStation.id]?.engineUsed)
        assertEquals(0, hereCalls.get())
        assertEquals(1, valhallaCalls.get())

        val status = coordinator.liveStatus.value as RoutingLiveStatus.Active
        assertEquals(RoutingEngineType.VALHALLA, status.engineUsed)
        assertEquals(RoutingEngineType.VALHALLA, status.primaryExpectedEngine)
        assertFalse(status.isFallback)
        assertEquals(RoutingEngineType.HERE to RoutingAttemptOutcome.SKIPPED_NO_KEY, status.attempts[0].engine to status.attempts[0].outcome)
        assertEquals(RoutingEngineType.VALHALLA to RoutingAttemptOutcome.SUCCESS, status.attempts[1].engine to status.attempts[1].outcome)
    }

    @Test
    fun `AUTO circuit breaker opens on HERE 401, probeRoutingChain bypasses it, and clearRoutingCache resets it`() = runBlocking {
        val hereCalls = AtomicInteger(0)
        val valhallaCalls = AtomicInteger(0)
        var returnHereSuccess = false
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/here/") -> {
                        hereCalls.incrementAndGet()
                        if (returnHereSuccess) {
                            MockResponse().setResponseCode(200).setBody(hereSuccessJson)
                        } else {
                            MockResponse().setResponseCode(401).setBody("""{"error":"Unauthorized"}""")
                        }
                    }
                    path.startsWith("/valhalla/") -> {
                        valhallaCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(valhallaSuccessJson)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val coordinator = MultiTierRoutingCoordinator(
            googleClient = GoogleRoutesClient(okHttpClient = okHttpClient, baseUrl = mockServer.url("/google/").toString()),
            osrmClient = OsrmRoutingClient(okHttpClient = okHttpClient, defaultBaseUrl = mockServer.url("/osrm/").toString()),
            ioDispatcher = Dispatchers.IO,
            hereClient = HereMatrixRoutingClient(
                oauthManager = null,
                apiKey = "configured-key",
                okHttpClient = okHttpClient,
                baseUrl = mockServer.url("/here/v8/matrix").toString()
            ),
            valhallaClient = ValhallaRoutingClient(
                okHttpClient = okHttpClient,
                defaultBaseUrl = mockServer.url("/valhalla/").toString()
            )
        )
        var fakeNow = 5_000_000L
        coordinator.timeProvider = { fakeNow }

        val settings = RoutingSettings(preferredEngine = RoutingEngineMode.AUTO, autoFallbackEnabled = true)

        // Call 1: HERE returns 401 -> opens circuit breaker, falls back to Valhalla
        val first = coordinator.calculateRoutes(originLat, originLng, listOf(destStation), settings)
        assertEquals(RoutingEngineType.VALHALLA, first[destStation.id]?.engineUsed)
        assertEquals(1, hereCalls.get())
        assertEquals(1, valhallaCalls.get())

        // Call 2 (with moved origin > 50m so routing cache misses, within 120s CB cooldown): HERE skipped!
        fakeNow += 5_000L
        val second = coordinator.calculateRoutes(originLat + 0.01, originLng + 0.01, listOf(destStation), settings)
        assertEquals(RoutingEngineType.VALHALLA, second[destStation.id]?.engineUsed)
        assertEquals(1, hereCalls.get()) // Still 1: circuit breaker prevented HTTP call
        assertEquals(2, valhallaCalls.get())
        val secondStatus = coordinator.liveStatus.value as RoutingLiveStatus.Active
        assertTrue(secondStatus.isFallback)
        assertEquals(RoutingAttemptOutcome.SKIPPED_UNAVAILABLE, secondStatus.attempts[0].outcome)

        // Probe bypasses circuit breaker
        returnHereSuccess = true
        val probeResult = coordinator.probeRoutingChain(settings, originLat, originLng)
        assertTrue(probeResult.liveStatus is RoutingLiveStatus.Active)
        assertEquals(RoutingEngineType.HERE, (probeResult.liveStatus as RoutingLiveStatus.Active).engineUsed)
        assertEquals(2, hereCalls.get())

        // Also verify clearRoutingCache resets circuit breaker even after another 401
        returnHereSuccess = false
        coordinator.calculateRoutes(originLat + 0.02, originLng + 0.02, listOf(destStation), settings, forceRefresh = true)
        assertEquals(3, hereCalls.get())

        coordinator.clearRoutingCache()
        returnHereSuccess = true
        val afterClear = coordinator.calculateRoutes(originLat + 0.02, originLng + 0.02, listOf(destStation), settings)
        assertEquals(RoutingEngineType.HERE, afterClear[destStation.id]?.engineUsed)
        assertEquals(4, hereCalls.get())
    }

    @Test
    fun `OSRM_ONLY falls back from failing custom OSRM to public OSRM before Haversine`() = runBlocking {
        val customCalls = AtomicInteger(0)
        val publicCalls = AtomicInteger(0)
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/custom-osrm/") -> {
                        customCalls.incrementAndGet()
                        MockResponse().setResponseCode(503).setBody("Custom OSRM unavailable")
                    }
                    path.startsWith("/osrm/") -> {
                        publicCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(osrmSuccessJson)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val coordinator = MultiTierRoutingCoordinator(
            googleClient = GoogleRoutesClient(okHttpClient = okHttpClient, baseUrl = mockServer.url("/google/").toString()),
            osrmClient = OsrmRoutingClient(okHttpClient = okHttpClient, defaultBaseUrl = mockServer.url("/osrm/").toString()),
            ioDispatcher = Dispatchers.IO
        )

        val settings = RoutingSettings(
            preferredEngine = RoutingEngineMode.OSRM_ONLY,
            autoFallbackEnabled = true,
            customOsrmServerUrl = mockServer.url("/custom-osrm/").toString()
        )
        val result = coordinator.calculateRoutes(originLat, originLng, listOf(destStation), settings)

        assertEquals(RoutingEngineType.OSRM, result[destStation.id]?.engineUsed)
        assertEquals(2400L, result[destStation.id]?.distanceMeters)
        assertEquals(1, customCalls.get())
        assertEquals(1, publicCalls.get())

        val status = coordinator.liveStatus.value as RoutingLiveStatus.Active
        assertTrue(status.isFallback)
        assertFalse(status.usedCustomOsrm)
        assertEquals(2, status.attempts.size)
        assertTrue(status.attempts[0].usedCustomServer)
        assertEquals(RoutingAttemptOutcome.FAILED, status.attempts[0].outcome)
        assertFalse(status.attempts[1].usedCustomServer)
        assertEquals(RoutingAttemptOutcome.SUCCESS, status.attempts[1].outcome)
    }
}
