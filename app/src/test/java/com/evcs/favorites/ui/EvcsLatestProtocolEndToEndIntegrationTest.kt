package com.evcs.favorites.ui

import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.SessionManager
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.SearchResponse
import com.evcs.favorites.data.model.SearchStationRaw
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.repository.EvcsTelemetryRepository
import com.evcs.favorites.data.repository.toDomainStation
import com.evcs.favorites.data.telemetry.EvcsTelemetryDataSource
import com.evcs.favorites.domain.Station24hStatsCalculator
import com.evcs.favorites.domain.StationTelemetry
import com.evcs.favorites.ui.components.NativeStationDetailSheetHelper
import com.evcs.favorites.ui.viewmodel.StationDetailCoordinator
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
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
 * Comprehensive Phase 04 end-to-end integration test suite verifying:
 * 1. Compact 24h history + DC-accurate `totalPorts` (10 DC vs 14 mixed AC+DC plugs) in `StationDetailCoordinator`,
 *    producing `fillRate == 39`, `peakUsage == 9`, `avgUsage == 4`, `peakHour == "9-10h"`, and dispatching
 *    `totalBusy == telemetry.charging` (`7`) to `POST /update`.
 * 2. `parsePortsHtml` fallback in `StationDetailCoordinator` when `station.powers` is empty and `station.connectors` is blank.
 * 3. Graceful degradation on empty `CompactBuckets` (`count == 0`) and bounded history timeout (`stats24h == null`,
 *    `isLoadingStats == false`, `isLoadingTelemetry == false`).
 * 4. `SearchStationRaw` deserialization (`u`, `serviceInfo`, `order`), `toDomainStation()` normalization/deduplication,
 *    `Station.dcTotalPlugsOrFallback()`, and legacy `Station` JSON deserialization without `serviceInfo`.
 * 5. `NativeStationDetailSheetHelper` pure helper logic for `resolveEffectiveDepotStatus`, `buildMaintenanceNotice`,
 *    and `formatServiceAmenityLabel` across all 10 EVCS amenity codes plus unknown/blank inputs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EvcsLatestProtocolEndToEndIntegrationTest {

    private lateinit var mockWebServer: MockWebServer
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var sessionManager: SessionManager
    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private lateinit var dataSource: EvcsTelemetryDataSource
    private lateinit var repository: EvcsTelemetryRepository
    private lateinit var coordinator: StationDetailCoordinator

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val cBni13294Station = Station(
        id = "C.BNI13294",
        name = "Trạm sạc Phú Quý",
        address = "TDP Đỉnh, Phường Quế Võ, Tỉnh Bắc Ninh",
        latitude = 21.151361,
        longitude = 106.157933,
        summary = "24/7",
        connectors = "120kW, 60kW, 7kW",
        depotStatus = "Available",
        powers = listOf(
            PowerPort(
                typeWatts = 120000L,
                label = "120kW",
                availablePlugs = 0,
                totalPlugs = 4,
                displayString = "120kW: trống 0/4 cổng"
            ),
            PowerPort(
                typeWatts = 60000L,
                label = "60kW",
                availablePlugs = 3,
                totalPlugs = 6,
                displayString = "60kW: trống 3/6 cổng"
            ),
            PowerPort(
                typeWatts = 7000L,
                label = "7kW",
                availablePlugs = 4,
                totalPlugs = 4,
                displayString = "7kW: trống 4/4 cổng"
            )
        ),
        totalAvailablePlugs = 7,
        totalPlugs = 14,
        evse = "VinFast"
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        mockWebServer = MockWebServer()
        mockWebServer.start()

        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        val storage = InMemorySessionStorage().apply {
            putString(SessionManager.KEY_DEVICE_ID, "uuid-phase4-e2e")
        }
        sessionManager = SessionManager(storage).apply {
            phpSessionId = "phpsess_phase4"
            authCookie = "auth_phase4"
            hostTpCookie = "host_tp_phase4"
        }

        val baseUrl = mockWebServer.url("/").toString().removeSuffix("/")
        dataSource = EvcsTelemetryDataSource(
            sessionManager = sessionManager,
            client = okHttpClient,
            baseUrl = baseUrl,
            socketBaseUrl = baseUrl,
            ioDispatcher = testDispatcher
        )
        repository = EvcsTelemetryRepository(
            dataSource = dataSource,
            statsCalculator = Station24hStatsCalculator,
            ioDispatcher = testDispatcher
        )
        coordinator = StationDetailCoordinator(
            coroutineScope = testScope,
            telemetryRepository = repository,
            ioDispatcher = testDispatcher,
            mainDispatcher = testDispatcher,
            statsTimeoutMs = 3000L
        )
    }

    @After
    fun tearDown() {
        testScope.cancel()
        mockWebServer.shutdown()
        okHttpClient.dispatcher.executorService.shutdown()
        okHttpClient.connectionPool.evictAll()
        Dispatchers.resetMain()
    }

    @Test
    fun `test 1 - C_BNI13294 compact 24h history uses DC totalPorts=10 for fillRate=39 and dispatches charging=7 to update`() = runTest(testDispatcher) {
        val capturedUpdateBodies = mutableListOf<String>()

        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.endsWith(".html") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "apiToken": "1797146303.06EfbwGPP1dyF2umRD805dDfi0CMBByBfUBD0lyxJpk",
                          "chargeToken": "1797146603.none.uHmQymUDnluGWFw8-4U5u__sY23L9dVZA_qz1bwJAl0",
                          "rating": {"avg": 4.9, "count": 42, "mine": 0}
                        }
                        """.trimIndent()
                    )
                    path == "/charging" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "ticker": "<div class=\"amd-ticker\">Sắp trống 1 cổng 60kW</div>",
                          "ports": "<span class=\"port-pill off\">✧ 120kW trống 0/4 cổng</span> <span class=\"port-pill\">✧ 60kW trống 3/6 cổng</span> <span class=\"port-pill\">✧ 7kW trống 4/4 cổng</span>",
                          "depotMaint": false,
                          "charging": 7,
                          "chargingKw": {"60": 3, "120": 4},
                          "free": 3,
                          "totalPorts": 10,
                          "maintPorts": 0,
                          "u": "1797146003.IlLzZW5uXxIiZ7N1dZMP46ZhghMuP3TxaTL3-XHQCPM"
                        }
                        """.trimIndent()
                    )
                    path.startsWith("/history?f=c&") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "z": 1797146003909,
                          "h": 499183,
                          "b": [
                            [504, 94, 7, 29],
                            [1252, 185, 8, 59],
                            [551, 144, 6, 8],
                            [145, 103, 4, 21],
                            [417, 129, 4, 60],
                            [281, 113, 5, 19],
                            [342, 99, 5, 6],
                            [357, 114, 4, 48],
                            [205, 81, 5, 12],
                            [376, 101, 5, 19],
                            [237, 46, 8, 13],
                            [150, 37, 8, 1],
                            [26, 17, 3, 2],
                            [10, 8, 2, 2],
                            [24, 8, 4, 3],
                            [127, 38, 4, 14],
                            [90, 30, 5, 7],
                            [76, 33, 3, 12],
                            [243, 62, 6, 3],
                            [799, 122, 9, 6],
                            [449, 136, 6, 10],
                            [94, 68, 4, 1],
                            [363, 74, 7, 17],
                            [283, 70, 5, 34],
                            [314, 48, 8, 12]
                          ]
                        }
                        """.trimIndent()
                    )
                    path == "/update" -> {
                        capturedUpdateBodies.add(request.body.readUtf8())
                        MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        coordinator.selectStationForDetail(cBni13294Station)
        testScope.advanceUntilIdle()

        val state = coordinator.stationDetailState.value
        assertFalse(state.isLoadingTelemetry)
        assertFalse(state.isLoadingStats)
        assertNull(state.error)

        val stats = state.stats24h
        assertNotNull("Expected 24h stats from compact history", stats)
        assertEquals(39, stats!!.fillRate)
        assertEquals(9, stats.peakUsage)
        assertEquals(4, stats.avgUsage)
        assertEquals("9-10h", stats.peakHour)

        assertTrue("Expected /update ping to be dispatched", capturedUpdateBodies.isNotEmpty())
        val updateJson = capturedUpdateBodies.first()
        assertTrue("Expected /update payload to contain \"b\":7, was $updateJson", updateJson.contains("\"b\":7"))
        assertTrue(
            "Expected /update payload to contain u token, was $updateJson",
            updateJson.contains("1797146003.IlLzZW5uXxIiZ7N1dZMP46ZhghMuP3TxaTL3-XHQCPM")
        )
    }

    @Test
    fun `test 2 - parsePortsHtml fallback populates portStatuses when station powers is empty and connectors is blank`() = runTest(testDispatcher) {
        val minimalStation = Station(
            id = "C.BNI99999",
            name = "Trạm sạc Minimal",
            address = "Bắc Ninh",
            latitude = 21.15,
            longitude = 106.15,
            summary = "24/7",
            connectors = "",
            depotStatus = "Available",
            powers = emptyList(),
            totalAvailablePlugs = 0,
            totalPlugs = 0,
            evse = "VinFast"
        )

        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.endsWith(".html") -> MockResponse().setResponseCode(200).setBody(
                        """{"apiToken":"api.tok","chargeToken":"chg.tok"}"""
                    )
                    path == "/charging" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "ticker": "",
                          "ports": "<span class=\"port-pill off\">✧ 120kW trống 0/4 cổng</span> <span class=\"port-pill\">✧ 60kW trống 3/6 cổng</span>",
                          "depotMaint": false,
                          "charging": 7,
                          "chargingKw": {},
                          "free": 3,
                          "totalPorts": 10,
                          "maintPorts": 0
                        }
                        """.trimIndent()
                    )
                    path.startsWith("/history?f=c&") -> MockResponse().setResponseCode(200).setBody(
                        """{"z":1797146003909,"h":499183,"b":[]}"""
                    )
                    path == "/update" -> MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        coordinator.selectStationForDetail(minimalStation)
        testScope.advanceUntilIdle()

        val state = coordinator.stationDetailState.value
        assertFalse(state.isLoadingTelemetry)
        assertEquals(2, state.portStatuses.size)
        assertEquals(120, state.portStatuses[0].kw)
        assertEquals(0, state.portStatuses[0].availablePorts)
        assertEquals(4, state.portStatuses[0].totalPorts)
        assertEquals(4, state.portStatuses[0].busyCount)
        assertEquals(60, state.portStatuses[1].kw)
        assertEquals(3, state.portStatuses[1].availablePorts)
        assertEquals(6, state.portStatuses[1].totalPorts)
        assertEquals(3, state.portStatuses[1].busyCount)
    }

    @Test
    fun `test 3 - graceful degradation on empty CompactBuckets and history timeout`() = runTest(testDispatcher) {
        // Case A: Empty CompactBuckets (count == 0)
        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.endsWith(".html") -> MockResponse().setResponseCode(200).setBody(
                        """{"apiToken":"api.tok","chargeToken":"chg.tok"}"""
                    )
                    path == "/charging" -> MockResponse().setResponseCode(200).setBody(
                        """{"ticker":"","charging":2,"chargingKw":{"60":2},"totalPorts":6,"free":4}"""
                    )
                    path.startsWith("/history?f=c&") -> MockResponse().setResponseCode(200).setBody(
                        """{"z":1797146003909,"h":499183,"b":[[0,0,0,0],[0,0,0,0]]}"""
                    )
                    path == "/update" -> MockResponse().setResponseCode(200).setBody("{}")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        coordinator.selectStationForDetail(cBni13294Station)
        testScope.advanceUntilIdle()

        var state = coordinator.stationDetailState.value
        assertFalse(state.isLoadingTelemetry)
        assertFalse(state.isLoadingStats)
        assertNull("Empty CompactBuckets should degrade to stats24h = null", state.stats24h)

        // Case B: History timeout (> 3000ms)
        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.endsWith(".html") -> MockResponse().setResponseCode(200).setBody(
                        """{"apiToken":"api.tok","chargeToken":"chg.tok"}"""
                    )
                    path == "/charging" -> MockResponse().setResponseCode(200).setBody(
                        """{"ticker":"","charging":1,"chargingKw":{"60":1},"totalPorts":6,"free":5}"""
                    )
                    path.startsWith("/history?f=c&") -> MockResponse()
                        .setResponseCode(200)
                        .setBodyDelay(5, TimeUnit.SECONDS)
                        .setBody("""{"z":1797146003909,"h":499183,"b":[[10,10,1,1]]}""")
                    path == "/update" -> MockResponse().setResponseCode(200).setBody("{}")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        coordinator.selectStationForDetail(cBni13294Station)
        testScope.advanceTimeBy(3500L)
        testScope.advanceUntilIdle()

        state = coordinator.stationDetailState.value
        assertFalse(state.isLoadingTelemetry)
        assertFalse(state.isLoadingStats)
        assertNull("Timed-out history should degrade to stats24h = null", state.stats24h)
    }

    @Test
    fun `test 4 - SearchStationRaw schema extension, normalization, dcTotalPlugsOrFallback, and legacy Station JSON compatibility`() {
        val searchPayload = """
            {
              "code": 200000,
              "data": [
                {
                  "stationName": "Trạm sạc Phú Quý",
                  "stationAddress": "TDP Đỉnh, Quế Võ, Bắc Ninh",
                  "workingTimeDescription": "24/7",
                  "evse": "VinFast",
                  "media": ["https://media.evcs.vn/c.bni13294/20261130113721-01.webp"],
                  "locationId": "C.BNI13294",
                  "depotStatus": "Available",
                  "evsePowers": [
                    {"type": 60000, "numberOfAvailableEvse": 3, "totalEvse": 6},
                    {"type": 7000, "numberOfAvailableEvse": 4, "totalEvse": 4},
                    {"type": 120000, "numberOfAvailableEvse": 0, "totalEvse": 4}
                  ],
                  "isPublic": true,
                  "isFreeParking": true,
                  "latitude": 21.151361,
                  "longitude": 106.157933,
                  "totalCharging": 7,
                  "chargingKw": {"60": 3, "120": 4},
                  "verified": true,
                  "serviceInfo": [" WC ", "wifi", "wc", "", "Car_Wash", "waiting_room"],
                  "order": 1.6,
                  "distance": 1.3,
                  "u": "1797145985.e7uJ8oa9DEPMlsed9ZDsPe6s3X-I3v3LXgJGk0HOD2c"
                }
              ]
            }
        """.trimIndent()

        val searchResp = json.decodeFromString<SearchResponse>(searchPayload)
        val raw: SearchStationRaw = searchResp.data!!.single()
        assertEquals("1797145985.e7uJ8oa9DEPMlsed9ZDsPe6s3X-I3v3LXgJGk0HOD2c", raw.u)
        assertEquals(1.6, raw.order!!, 0.001)
        assertEquals(6, raw.serviceInfo?.size)

        val domainStation = raw.toDomainStation()
        assertEquals(listOf("wc", "wifi", "car_wash", "waiting_room"), domainStation.serviceInfo)
        assertEquals(14, domainStation.totalPlugs)
        assertEquals(10, domainStation.dcTotalPlugsOrFallback())

        // AC-only station falls back to totalPlugs
        val acOnlyStation = domainStation.copy(
            powers = listOf(PowerPort(typeWatts = 7000L, label = "7kW", availablePlugs = 4, totalPlugs = 4)),
            totalPlugs = 4
        )
        assertEquals(4, acOnlyStation.dcTotalPlugsOrFallback())

        // Legacy Station JSON without serviceInfo field
        val legacyJson = """
            {
              "id": "C.OLD001",
              "name": "Trạm cũ",
              "address": "Hà Nội",
              "latitude": 21.0,
              "longitude": 105.8,
              "summary": "24/7",
              "connectors": "60kW",
              "depotStatus": "Normal"
            }
        """.trimIndent()
        val legacyStation = json.decodeFromString<Station>(legacyJson)
        assertEquals(emptyList<String>(), legacyStation.serviceInfo)
    }

    @Test
    fun `test 5 - NativeStationDetailSheetHelper maintenance status, notices, and amenity labels`() {
        // resolveEffectiveDepotStatus
        assertEquals(
            "Available",
            NativeStationDetailSheetHelper.resolveEffectiveDepotStatus("Available", null)
        )
        assertEquals(
            "Available",
            NativeStationDetailSheetHelper.resolveEffectiveDepotStatus(
                "Available",
                StationTelemetry(depotMaint = false, maintPorts = 2)
            )
        )
        assertEquals(
            "Maintaining",
            NativeStationDetailSheetHelper.resolveEffectiveDepotStatus(
                "Available",
                StationTelemetry(depotMaint = true, maintPorts = 0)
            )
        )

        // buildMaintenanceNotice
        assertNull(NativeStationDetailSheetHelper.buildMaintenanceNotice(null))
        assertNull(NativeStationDetailSheetHelper.buildMaintenanceNotice(StationTelemetry(depotMaint = false, maintPorts = 0)))
        assertEquals(
            "Trạm đang bảo trì",
            NativeStationDetailSheetHelper.buildMaintenanceNotice(StationTelemetry(depotMaint = true, maintPorts = 3))
        )
        assertEquals(
            "Có 2 cổng đang bảo trì",
            NativeStationDetailSheetHelper.buildMaintenanceNotice(StationTelemetry(depotMaint = false, maintPorts = 2))
        )

        // formatServiceAmenityLabel for all 10 EVCS codes + unknown/blank
        val expectedAmenities = mapOf(
            "wc" to "WC",
            "wifi" to "Wi-Fi",
            "food" to "Ăn uống",
            "coffee" to "Cà phê",
            "parking" to "Đỗ xe",
            "mart" to "Cửa hàng",
            "rest" to "Nghỉ ngơi",
            "motel" to "Lưu trú",
            "car_wash" to "Rửa xe",
            "waiting_room" to "Phòng chờ"
        )
        expectedAmenities.forEach { (code, expected) ->
            assertEquals(expected, NativeStationDetailSheetHelper.formatServiceAmenityLabel(code))
            assertEquals(expected, NativeStationDetailSheetHelper.formatServiceAmenityLabel("  ${code.uppercase()} "))
        }
        assertNull(NativeStationDetailSheetHelper.formatServiceAmenityLabel(""))
        assertNull(NativeStationDetailSheetHelper.formatServiceAmenityLabel("   "))
        assertNull(NativeStationDetailSheetHelper.formatServiceAmenityLabel("unknown_amenity"))
    }
}
