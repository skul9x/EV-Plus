package com.evcs.favorites.data.telemetry

import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.SessionManager
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.repository.EvcsTelemetryRepository
import com.evcs.favorites.domain.HourlyHistoryBucket
import com.evcs.favorites.domain.Station24hHistoryData
import com.evcs.favorites.domain.StationPortStatus
import com.evcs.favorites.domain.StationTelemetry
import com.evcs.favorites.domain.StationTelemetryParser
import com.evcs.favorites.util.StationUrlBuilder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Comprehensive Phase 03 JVM test suite verifying:
 * 1. Enriched `/charging` payload parsing (`totalPorts`, `charging`, `free`, `maintPorts`, `depotMaint`, `portsHtml`)
 *    and positional backward compatibility of `StationTelemetry`.
 * 2. `StationTelemetryParser.parsePortsHtml` extraction, sorting, clamping, deduplication, and edge cases.
 * 3. Canonical station detail `Referer` caching & override on `POST /charging` via `MockWebServer`.
 * 4. Compact 24h history endpoint (`GET /history?f=c&sid=...&t=...`), RFC 6265bis cookie isolation,
 *    dual-format decoding (`CompactBuckets` & `RawPoints`), and HTTP/JSON error handling.
 * 5. `EvcsTelemetryRepository.fetch24hHistoryData` & `calculate24hStats(Station24hHistoryData, Int)`
 *    alongside 100% test-fake subclass compatibility.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EvcsLatestTelemetryProtocolMigrationTest {

    private lateinit var mockWebServer: MockWebServer
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var sessionManager: SessionManager
    private val testDispatcher = StandardTestDispatcher()

    private lateinit var dataSource: EvcsTelemetryDataSource
    private lateinit var repository: EvcsTelemetryRepository
    private lateinit var baseUrl: String
    private lateinit var socketBaseUrl: String

    @Before
    fun setUp() {
        mockWebServer = MockWebServer()
        mockWebServer.start()

        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        val storage = InMemorySessionStorage().apply {
            putString(SessionManager.KEY_DEVICE_ID, "uuid-test-device")
        }
        sessionManager = SessionManager(storage).apply {
            phpSessionId = "phpsess_abc"
            authCookie = "auth_xyz"
            hostTpCookie = "secret_host_tp_cookie"
        }

        baseUrl = mockWebServer.url("/").toString().removeSuffix("/")
        socketBaseUrl = baseUrl

        dataSource = EvcsTelemetryDataSource(
            sessionManager = sessionManager,
            client = okHttpClient,
            baseUrl = baseUrl,
            socketBaseUrl = socketBaseUrl,
            ioDispatcher = testDispatcher
        )

        repository = EvcsTelemetryRepository(
            dataSource = dataSource,
            ioDispatcher = testDispatcher
        )
    }

    @After
    fun tearDown() {
        mockWebServer.shutdown()
    }

    private fun sampleStation(
        id: String = "C.BNI13294",
        name: String = "Trạm sạc VinFast Chung cư Cát Tường Eco"
    ) = Station(
        id = id,
        name = name,
        address = "Bắc Ninh",
        latitude = 21.178,
        longitude = 106.065,
        summary = "Đang hoạt động",
        connectors = "120kW x 4, 60kW x 6",
        depotStatus = "Normal",
        totalPlugs = 14
    )

    // =========================================================================
    // 1. Enriched /charging Parsing & Positional Backward Compatibility
    // =========================================================================

    @Test
    fun parseChargingResponse_realCapture_populatesAllEnrichedFields() {
        val captureJson = """
            {
              "totalPorts": 10,
              "charging": 7,
              "free": 3,
              "maintPorts": 0,
              "depotMaint": false,
              "ports": "<span class=\"port-pill off\">✧ 120kW trống 0/4 cổng</span> <span class=\"port-pill\">✧ 60kW trống 3/6 cổng</span>",
              "chargingKw": {"60": 3, "120": 4},
              "u": "1797146003.abcXYZ",
              "ticker": "<div class=\"amd-ticker\">Cao điểm 17h: 8 xe</div>",
              "partial": false
            }
        """.trimIndent()

        val result = StationTelemetryParser.parseChargingResponse(captureJson)
        assertTrue("Expected parseChargingResponse success", result.isSuccess)
        val telemetry = result.getOrThrow()

        assertEquals(10, telemetry.totalPorts)
        assertEquals(7, telemetry.charging)
        assertEquals(3, telemetry.free)
        assertEquals(0, telemetry.maintPorts)
        assertFalse(telemetry.depotMaint)
        assertEquals(mapOf(60 to 3, 120 to 4), telemetry.busyByKw)
        assertEquals("1797146003.abcXYZ", telemetry.uToken)
        assertNotNull(telemetry.portsHtml)
        assertTrue(telemetry.portsHtml!!.contains("120kW"))
        assertEquals("Cao điểm 17h: 8 xe", telemetry.cleanForecast)
    }

    @Test
    fun parseChargingResponse_depotMaintAndNegativeOrNullCounts_clampsAndDefaultsSafely() {
        val jsonPayload = """
            {
              "totalPorts": -5,
              "charging": null,
              "free": -1,
              "maintPorts": 4,
              "depotMaint": true,
              "ports": "   ",
              "busyKw": {"60": 2}
            }
        """.trimIndent()

        val result = StationTelemetryParser.parseChargingResponse(jsonPayload)
        assertTrue(result.isSuccess)
        val telemetry = result.getOrThrow()

        assertEquals(0, telemetry.totalPorts)
        assertEquals(0, telemetry.charging)
        assertEquals(0, telemetry.free)
        assertEquals(4, telemetry.maintPorts)
        assertTrue(telemetry.depotMaint)
        assertNull("Blank ports HTML should normalize to null", telemetry.portsHtml)
        assertEquals(mapOf(60 to 2), telemetry.busyByKw)
    }

    @Test
    fun stationTelemetry_positionalConstructors_remainBackwardCompatible() {
        val legacy1 = StationTelemetry(mapOf(60 to 1))
        assertEquals(mapOf(60 to 1), legacy1.busyByKw)
        assertEquals(0, legacy1.totalPorts)
        assertFalse(legacy1.depotMaint)
        assertNull(legacy1.portsHtml)

        val legacy4 = StationTelemetry(mapOf(120 to 2), "Live", "Live", false)
        assertEquals(mapOf(120 to 2), legacy4.busyByKw)
        assertEquals("Live", legacy4.rawTicker)
        assertEquals("Live", legacy4.cleanForecast)
        assertFalse(legacy4.isLocked)
        assertNull(legacy4.uToken)
        assertEquals(0, legacy4.totalPorts)
    }

    // =========================================================================
    // 2. parsePortsHtml Fallback Parser
    // =========================================================================

    @Test
    fun parsePortsHtml_realCaptureAndEdgeCases_parsesClampsDeduplicatesAndSorts() {
        val realHtml = """
            <span class="port-pill off">✧ 120kW trống 0/4 cổng</span>
            <span class="port-pill">✧ 60kW trống 3/6 cổng</span>
            <span class="port-pill">✧ 7kW trống 4/4 cổng</span>
        """.trimIndent()

        val parsed = StationTelemetryParser.parsePortsHtml(realHtml)
        assertEquals(
            listOf(
                StationPortStatus(kw = 120, availablePorts = 0, totalPorts = 4, busyCount = 4),
                StationPortStatus(kw = 60, availablePorts = 3, totalPorts = 6, busyCount = 3),
                StationPortStatus(kw = 7, availablePorts = 4, totalPorts = 4, busyCount = 0)
            ),
            parsed
        )

        // Decimal kW, out-of-range clamping (5/4 -> 4/4), duplicate kW (first wins), zero total ignored
        val edgeHtml = """
            <span class="port-pill">✧ 7.4kW trống 5/4 cổng</span>
            <span class="port-pill">✧ 60kW trống 2/4 cổng</span>
            <span class="port-pill">✧ 60kW trống 0/4 cổng</span>
            <span class="port-pill">✧ 0kW trống 1/2 cổng</span>
            <span class="port-pill">✧ 22kW trống 0/0 cổng</span>
        """.trimIndent()

        val edgeParsed = StationTelemetryParser.parsePortsHtml(edgeHtml)
        assertEquals(
            listOf(
                StationPortStatus(kw = 60, availablePorts = 2, totalPorts = 8, busyCount = 6, powerWatts = 60_000L),
                StationPortStatus(kw = 7, availablePorts = 4, totalPorts = 4, busyCount = 0, powerWatts = 7_400L)
            ),
            edgeParsed
        )

        assertTrue(StationTelemetryParser.parsePortsHtml(null).isEmpty())
        assertTrue(StationTelemetryParser.parsePortsHtml("   ").isEmpty())
        assertTrue(StationTelemetryParser.parsePortsHtml("<div>No port info</div>").isEmpty())
    }

    // =========================================================================
    // 3. Canonical Referer on POST /charging (Cache, Override, Fallback)
    // =========================================================================

    @Test
    fun fetchLiveCharging_sendsCanonicalCachedReferer_supportsOverrideAndUncachedFallback() = runTest(testDispatcher) {
        val station = sampleStation()
        val expectedCanonicalUrl = StationUrlBuilder.buildStationDetailUrl(station, baseUrl)

        // 1) Uncached station falls back to "$baseUrl/"
        mockWebServer.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"busyKw":{"60":1},"totalPorts":4,"charging":1,"free":3}""")
        )
        val uncachedResult = dataSource.fetchLiveCharging(station.id, "tok_1")
        assertTrue(uncachedResult.isSuccess)
        val req1 = mockWebServer.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("$baseUrl/", req1.getHeader("Referer"))

        // 2) fetchStationTokens populates stationRefererCache
        mockWebServer.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"chargeToken":"chg_2","apiToken":"api_2"}""")
        )
        val tokensResult = dataSource.fetchStationTokens(station)
        assertTrue(tokensResult.isSuccess)
        val tokenReq = mockWebServer.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals(expectedCanonicalUrl, tokenReq.getHeader("Referer"))

        // 3) Subsequent fetchLiveCharging uses cached canonical station detail URL
        mockWebServer.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"chargingKw":{"120":2},"totalPorts":10,"charging":2,"free":8}""")
        )
        val cachedResult = dataSource.fetchLiveCharging(station.id.lowercase(), "chg_2")
        assertTrue(cachedResult.isSuccess)
        val req2 = mockWebServer.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals(expectedCanonicalUrl, req2.getHeader("Referer"))
        assertTrue(req2.getHeader("Referer")!!.endsWith(".html"))

        // 4) Explicit refererUrl overrides cached value
        val explicitReferer = "$baseUrl/custom-override.html"
        mockWebServer.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"chargingKw":{"60":1}}""")
        )
        val overrideResult = dataSource.fetchLiveCharging(
            stationId = station.id,
            chargeToken = "chg_2",
            isVin = true,
            refererUrl = explicitReferer
        )
        assertTrue(overrideResult.isSuccess)
        val req3 = mockWebServer.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals(explicitReferer, req3.getHeader("Referer"))
    }

    // =========================================================================
    // 4. Compact History Endpoint (?f=c), Headers, Cookie Isolation & Errors
    // =========================================================================

    @Test
    fun fetch24hHistoryData_compactAndLegacy_sendsFcParamNoCookieAndHandlesErrors() = runTest(testDispatcher) {
        // 4a) Compact {z, h, b} response
        val compactJson = """
            {
              "z": 1797146003909,
              "h": 499183,
              "b": [
                [504, 94, 7, 29],
                [1252, 185, 8, 59]
              ]
            }
        """.trimIndent()
        mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(compactJson))

        val compactResult = dataSource.fetch24hHistoryData("C.BNI13294", "api_tok_123")
        assertTrue("Expected CompactBuckets success", compactResult.isSuccess)
        val compactData = compactResult.getOrThrow() as Station24hHistoryData.CompactBuckets
        assertEquals(1797146003909L, compactData.serverTimestampMs)
        assertEquals(499183L, compactData.startEpochHour)
        assertEquals(2, compactData.buckets.size)
        assertEquals(
            HourlyHistoryBucket(epochHour = 499183L, sum = 504L, count = 94, max = 7, activeMeta = 29),
            compactData.buckets[0]
        )

        val recorded = mockWebServer.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("GET", recorded.method)
        assertEquals("c", recorded.requestUrl?.queryParameter("f"))
        assertEquals("C.BNI13294", recorded.requestUrl?.queryParameter("sid"))
        assertEquals("api_tok_123", recorded.requestUrl?.queryParameter("t"))
        assertEquals(EvcsApiClient.USER_AGENT_BROWSER, recorded.getHeader("User-Agent"))
        assertEquals(baseUrl, recorded.getHeader("Origin"))
        assertEquals("$baseUrl/", recorded.getHeader("Referer"))
        assertNull("RFC 6265bis: Cookie header must not be sent to history endpoint", recorded.getHeader("Cookie"))

        // 4b) Legacy [[ts, count]] fallback response
        mockWebServer.enqueue(
            MockResponse().setResponseCode(200).setBody("[[1732440000000, 4], [1732443600000, 6]]")
        )
        val legacyResult = dataSource.fetch24hHistoryData("C.BNI13294", "api_tok_123")
        assertTrue(legacyResult.isSuccess)
        val rawData = legacyResult.getOrThrow() as Station24hHistoryData.RawPoints
        assertEquals(listOf(1732440000000L to 4, 1732443600000L to 6), rawData.points)
        mockWebServer.takeRequest(2, TimeUnit.SECONDS)

        // 4c) HTTP 403 / 500 & malformed JSON failures
        mockWebServer.enqueue(MockResponse().setResponseCode(403))
        assertTrue(dataSource.fetch24hHistoryData("C.BNI13294", "expired").isFailure)
        mockWebServer.takeRequest(2, TimeUnit.SECONDS)

        mockWebServer.enqueue(MockResponse().setResponseCode(500))
        assertTrue(dataSource.fetch24hHistoryData("C.BNI13294", "err").isFailure)
        mockWebServer.takeRequest(2, TimeUnit.SECONDS)

        mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody("{not-valid-json"))
        assertTrue(dataSource.fetch24hHistoryData("C.BNI13294", "bad_json").isFailure)
        mockWebServer.takeRequest(2, TimeUnit.SECONDS)
    }

    // =========================================================================
    // 5. Repository Orchestration & Test-Fake Subclass Compatibility
    // =========================================================================

    @Test
    fun repository_fetch24hHistoryDataAndCalculateStats_realAndLegacySubclassCompatibility() = runTest(testDispatcher) {
        // 5a) Real EvcsTelemetryRepository routes to dataSource.fetch24hHistoryData (?f=c)
        val compactJson = """
            {
              "z": 1797146003909,
              "h": 499180,
              "b": [
                [400, 100, 6, 0],
                [800, 100, 9, 0]
              ]
            }
        """.trimIndent()
        mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(compactJson))

        val realHistory = repository.fetch24hHistoryData("C.BNI13294", "api_tok")
        assertTrue(realHistory.isSuccess)
        val compactBuckets = realHistory.getOrThrow() as Station24hHistoryData.CompactBuckets
        val stats = repository.calculate24hStats(compactBuckets, totalPorts = 10)
        assertEquals(9, stats.peakUsage)
        assertEquals(6, stats.avgUsage) // (400 + 800) / (100 + 100) = 6.0
        assertEquals(60, stats.fillRate) // 6 / 10 = 60%

        // 5b) Subclass overriding only fetch24hHistory & 3-param fetchLiveCharging
        var legacyHistoryCalled = false
        var legacyLiveCalled = false
        val legacyFakeRepo = object : EvcsTelemetryRepository(
            dataSource = dataSource,
            ioDispatcher = testDispatcher
        ) {
            override suspend fun fetchLiveCharging(
                stationId: String,
                chargeToken: String,
                isVin: Boolean
            ): Result<StationTelemetry> {
                legacyLiveCalled = true
                return Result.success(StationTelemetry(busyByKw = mapOf(120 to 3), totalPorts = 4, charging = 3, free = 1))
            }

            override suspend fun fetch24hHistory(
                stationId: String,
                apiToken: String
            ): Result<List<Pair<Long, Int>>> {
                legacyHistoryCalled = true
                return Result.success(listOf(1732440000000L to 2, 1732443600000L to 6))
            }
        }

        val fakeHistoryResult = legacyFakeRepo.fetch24hHistoryData("C.FAKE", "tok")
        assertTrue("Subclass fetch24hHistoryData should succeed via fetch24hHistory", fakeHistoryResult.isSuccess)
        assertTrue("Expected overridden fetch24hHistory to be invoked", legacyHistoryCalled)
        val wrapped = fakeHistoryResult.getOrThrow() as Station24hHistoryData.RawPoints
        assertEquals(listOf(1732440000000L to 2, 1732443600000L to 6), wrapped.points)

        val fakeStats = legacyFakeRepo.calculate24hStats(wrapped, totalPorts = 8)
        assertEquals(6, fakeStats.peakUsage)
        assertEquals(4, fakeStats.avgUsage)
        assertEquals(50, fakeStats.fillRate)

        val fakeLive = legacyFakeRepo.fetchLiveCharging("C.FAKE", "chg_tok")
        assertTrue(fakeLive.isSuccess)
        assertTrue("Expected 3-param fetchLiveCharging override to be invoked", legacyLiveCalled)
    }
}
