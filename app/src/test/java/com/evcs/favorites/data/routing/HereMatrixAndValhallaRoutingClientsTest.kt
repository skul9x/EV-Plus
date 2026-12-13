package com.evcs.favorites.data.routing

import com.evcs.favorites.data.network.here.HereCachedToken
import com.evcs.favorites.data.network.here.HereOAuthManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Single Comprehensive Verification Test for Phase 03:
 * HERE Matrix Routing v8 & Valhalla Routing Clients.
 */
class HereMatrixAndValhallaRoutingClientsTest {

    private lateinit var mockServer: MockWebServer
    private lateinit var okHttpClient: OkHttpClient
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        mockServer = MockWebServer()
        mockServer.start()
        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        mockServer.shutdown()
    }

    @Test
    fun testHereMatrix_happyPath_deduplication_and_payloadVerification() = runBlocking {
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "matrixId": "m-1",
                      "matrix": {
                        "numOrigins": 1,
                        "numDestinations": 2,
                        "travelTimes": [210, 480],
                        "distances": [1488, 3600],
                        "errorCodes": [0, 0]
                      }
                    }
                    """.trimIndent()
                )
        )

        val client = HereMatrixRoutingClient(
            oauthManager = null,
            apiKey = "test-here-key",
            okHttpClient = okHttpClient,
            baseUrl = mockServer.url("/v8/matrix").toString()
        )

        val destinations = listOf(
            RoutingDestination("C.BNI0311", 21.1580, 106.1610),
            RoutingDestination("C.BNI0311_DUP", 21.1580, 106.1610),
            RoutingDestination("C.BNI0312", 21.1650, 106.1700)
        )

        val result = client.computeMatrix(21.154042, 106.151743, destinations)
        assertTrue(result.isSuccess)
        val metricsMap = result.getOrThrow()
        assertEquals(3, metricsMap.size)

        val m1 = metricsMap["C.BNI0311"]!!
        val m1Dup = metricsMap["C.BNI0311_DUP"]!!
        val m2 = metricsMap["C.BNI0312"]!!

        assertEquals(1488L, m1.distanceMeters)
        assertEquals(210L, m1.durationSeconds)
        assertEquals(RoutingEngineType.HERE, m1.engineUsed)
        assertEquals(m1, m1Dup)

        assertEquals(3600L, m2.distanceMeters)
        assertEquals(480L, m2.durationSeconds)
        assertEquals(RoutingEngineType.HERE, m2.engineUsed)

        val recorded = mockServer.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v8/matrix", recorded.requestUrl?.encodedPath)
        assertEquals("false", recorded.requestUrl?.queryParameter("async"))
        assertEquals("test-here-key", recorded.requestUrl?.queryParameter("apiKey"))

        val bodyJson = json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals(1, bodyJson["origins"]!!.jsonArray.size)
        assertEquals(2, bodyJson["destinations"]!!.jsonArray.size)
        assertEquals(
            "autoCircle",
            bodyJson["regionDefinition"]!!.jsonObject["type"]!!.jsonPrimitive.content
        )
        val attrs = bodyJson["matrixAttributes"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("travelTimes", "distances"), attrs)
    }

    @Test
    fun testHereMatrix_errorCodesFiltering_and_httpFailures() = runBlocking {
        // Error codes: 0 (ok), 3 (soft violation -> accepted), 1 (no route -> skipped), 2 (map match fail -> skipped)
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "matrix": {
                        "numOrigins": 1,
                        "numDestinations": 4,
                        "travelTimes": [100, 200, 0, 0],
                        "distances": [1000, 2000, 0, 0],
                        "errorCodes": [0, 3, 1, 2]
                      }
                    }
                    """.trimIndent()
                )
        )

        val client = HereMatrixRoutingClient(
            oauthManager = null,
            apiKey = "test-here-key",
            okHttpClient = okHttpClient,
            baseUrl = mockServer.url("/v8/matrix").toString()
        )

        val destinations = listOf(
            RoutingDestination("s_ok", 21.15, 106.15),
            RoutingDestination("s_soft", 21.16, 106.16),
            RoutingDestination("s_no_route", 21.17, 106.17),
            RoutingDestination("s_bad_match", 21.18, 106.18)
        )

        val partialResult = client.computeMatrix(21.14, 106.14, destinations)
        assertTrue(partialResult.isSuccess)
        val map = partialResult.getOrThrow()
        assertEquals(2, map.size)
        assertNotNull(map["s_ok"])
        assertNotNull(map["s_soft"])
        assertNull(map["s_no_route"])
        assertNull(map["s_bad_match"])

        // All unreachable -> Result.failure(RoutingApiException)
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "matrix": {
                        "numOrigins": 1,
                        "numDestinations": 1,
                        "travelTimes": [0],
                        "distances": [0],
                        "errorCodes": [1]
                      }
                    }
                    """.trimIndent()
                )
        )
        val allUnreachable = client.computeMatrix(21.14, 106.14, listOf(RoutingDestination("s1", 21.15, 106.15)))
        assertTrue(allUnreachable.isFailure)
        assertTrue(allUnreachable.exceptionOrNull() is RoutingApiException)

        // HTTP 429 -> Result.failure(RoutingApiException(429, ...))
        mockServer.enqueue(MockResponse().setResponseCode(429).setBody("Too Many Requests"))
        val rateLimited = client.computeMatrix(21.14, 106.14, listOf(RoutingDestination("s1", 21.15, 106.15)))
        assertTrue(rateLimited.isFailure)
        val ex429 = rateLimited.exceptionOrNull() as RoutingApiException
        assertEquals(429, ex429.statusCode)

        // Malformed JSON -> Result.failure
        mockServer.enqueue(MockResponse().setResponseCode(200).setBody("{not-valid-json"))
        val malformed = client.computeMatrix(21.14, 106.14, listOf(RoutingDestination("s1", 21.15, 106.15)))
        assertTrue(malformed.isFailure)
    }

    @Test
    fun testHereMatrix_bearerAuth_and_401FallbackToApiKey() = runBlocking {
        val oauthManager = HereOAuthManager(
            accessKeyId = "test-key-id",
            accessKeySecret = "test-key-secret",
            tokenUrl = mockServer.url("/oauth2/token").toString(),
            client = okHttpClient,
            timeProvider = { 1_000_000L }
        )
        oauthManager.setCachedTokenForTesting(
            HereCachedToken(
                accessToken = "cached-bearer-jwt",
                expiresInSeconds = 86400L,
                acquiredAtEpochMs = 1_000_000L
            )
        )

        // First call with Bearer gets 401; automatic retry with apiKey gets 200
        mockServer.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "matrix": {
                        "numOrigins": 1,
                        "numDestinations": 1,
                        "travelTimes": [150],
                        "distances": [1200],
                        "errorCodes": [0]
                      }
                    }
                    """.trimIndent()
                )
        )

        val client = HereMatrixRoutingClient(
            oauthManager = oauthManager,
            apiKey = "fallback-api-key",
            okHttpClient = okHttpClient,
            baseUrl = mockServer.url("/v8/matrix").toString()
        )

        val result = client.computeMatrix(
            21.154,
            106.151,
            listOf(RoutingDestination("s1", 21.160, 106.160))
        )
        assertTrue(result.isSuccess)
        assertEquals(1200L, result.getOrThrow()["s1"]?.distanceMeters)

        val firstReq = mockServer.takeRequest()
        assertEquals("Bearer cached-bearer-jwt", firstReq.getHeader("Authorization"))
        assertNull(firstReq.requestUrl?.queryParameter("apiKey"))

        val secondReq = mockServer.takeRequest()
        assertNull(secondReq.getHeader("Authorization"))
        assertEquals("fallback-api-key", secondReq.requestUrl?.queryParameter("apiKey"))
    }

    @Test
    fun testValhalla_happyPath_kmAndMilesConversion_and_deduplication() = runBlocking {
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "sources_to_targets": [
                        [
                          {"from_index": 0, "to_index": 0, "distance": 1.648, "time": 240},
                          {"from_index": 0, "to_index": 1, "distance": 4.205, "time": 420}
                        ]
                      ],
                      "units": "kilometers"
                    }
                    """.trimIndent()
                )
        )

        val client = ValhallaRoutingClient(
            okHttpClient = okHttpClient,
            defaultBaseUrl = mockServer.url("/").toString()
        )

        val destinations = listOf(
            RoutingDestination("v1", 21.158, 106.161),
            RoutingDestination("v1_dup", 21.158, 106.161),
            RoutingDestination("v2", 21.170, 106.180)
        )

        val result = client.computeMatrix(21.154042, 106.151743, destinations)
        assertTrue(result.isSuccess)
        val map = result.getOrThrow()
        assertEquals(3, map.size)

        assertEquals(1648L, map["v1"]?.distanceMeters)
        assertEquals(240L, map["v1"]?.durationSeconds)
        assertEquals(RoutingEngineType.VALHALLA, map["v1"]?.engineUsed)
        assertEquals(map["v1"], map["v1_dup"])
        assertEquals(4205L, map["v2"]?.distanceMeters)

        val recorded = mockServer.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/sources_to_targets", recorded.requestUrl?.encodedPath)
        assertEquals(ValhallaRoutingClient.USER_AGENT_VALUE, recorded.getHeader(ValhallaRoutingClient.HEADER_USER_AGENT))

        val reqJson = json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("auto", reqJson["costing"]!!.jsonPrimitive.content)
        assertEquals("km", reqJson["units"]!!.jsonPrimitive.content)
        assertEquals(1, reqJson["sources"]!!.jsonArray.size)
        assertEquals(2, reqJson["targets"]!!.jsonArray.size)

        // Verify miles conversion when server returns units = "miles"
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "sources_to_targets": [
                        [
                          {"from_index": 0, "to_index": 0, "distance": 1.0, "time": 120}
                        ]
                      ],
                      "units": "miles"
                    }
                    """.trimIndent()
                )
        )
        val milesRes = client.computeMatrix(21.154, 106.151, listOf(RoutingDestination("m1", 21.16, 106.16)))
        assertTrue(milesRes.isSuccess)
        assertEquals(1609L, milesRes.getOrThrow()["m1"]?.distanceMeters)
    }

    @Test
    fun testValhalla_and_Here_unreachableCells_httpErrors_emptyInput_and_cancellation() = runBlocking {
        val hereClient = HereMatrixRoutingClient(
            oauthManager = null,
            apiKey = "test-key",
            okHttpClient = okHttpClient,
            baseUrl = mockServer.url("/v8/matrix").toString()
        )
        val valhallaClient = ValhallaRoutingClient(
            okHttpClient = okHttpClient,
            defaultBaseUrl = mockServer.url("/").toString()
        )

        // Empty destinations guard
        val hereEmpty = hereClient.computeMatrix(21.154, 106.151, emptyList())
        val valhallaEmpty = valhallaClient.computeMatrix(21.154, 106.151, emptyList())
        assertTrue(hereEmpty.isSuccess && hereEmpty.getOrThrow().isEmpty())
        assertTrue(valhallaEmpty.isSuccess && valhallaEmpty.getOrThrow().isEmpty())
        assertEquals(0, mockServer.requestCount)

        // Valhalla unreachable null cell skipping
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "sources_to_targets": [
                        [
                          {"from_index": 0, "to_index": 0, "distance": 2.0, "time": 180},
                          null,
                          {"from_index": 0, "to_index": 2, "distance": null, "time": null}
                        ]
                      ],
                      "units": "kilometers"
                    }
                    """.trimIndent()
                )
        )
        val partialValhalla = valhallaClient.computeMatrix(
            21.154,
            106.151,
            listOf(
                RoutingDestination("d0", 21.16, 106.16),
                RoutingDestination("d1", 21.17, 106.17),
                RoutingDestination("d2", 21.18, 106.18)
            )
        )
        assertTrue(partialValhalla.isSuccess)
        assertEquals(1, partialValhalla.getOrThrow().size)
        assertNotNull(partialValhalla.getOrThrow()["d0"])

        // Valhalla HTTP 503 failure
        mockServer.enqueue(MockResponse().setResponseCode(503).setBody("Service Unavailable"))
        val valhalla503 = valhallaClient.computeMatrix(21.154, 106.151, listOf(RoutingDestination("d0", 21.16, 106.16)))
        assertTrue(valhalla503.isFailure)
        assertEquals(503, (valhalla503.exceptionOrNull() as RoutingApiException).statusCode)

        // Coroutine cancellation propagation on slow server response
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(2, TimeUnit.SECONDS)
                .setBody("""{"sources_to_targets":[[{"from_index":0,"to_index":0,"distance":1.0,"time":60}]],"units":"km"}""")
        )
        val deferred = async {
            valhallaClient.computeMatrix(21.154, 106.151, listOf(RoutingDestination("d0", 21.16, 106.16)), timeoutMs = 5000L)
        }
        delay(50L)
        deferred.cancel()
        var caughtCancellation = false
        try {
            deferred.await()
        } catch (e: CancellationException) {
            caughtCancellation = true
        }
        assertTrue("CancellationException must propagate", caughtCancellation)
    }
}
