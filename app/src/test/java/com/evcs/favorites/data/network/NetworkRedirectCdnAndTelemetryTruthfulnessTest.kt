package com.evcs.favorites.data.network

import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.api.RateLimitException
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.SessionManager
import com.evcs.favorites.data.model.FavoriteStationRaw
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.network.here.model.HereConnector
import com.evcs.favorites.data.network.here.model.HereConnectorStatus
import com.evcs.favorites.data.network.here.model.HereConnectorStatusesContainer
import com.evcs.favorites.data.network.here.model.HereEvStation
import com.evcs.favorites.data.network.here.model.HereModelMapper
import com.evcs.favorites.data.repository.EvcsRepository
import com.evcs.favorites.data.telemetry.EvcsTelemetryDataSource
import com.evcs.favorites.domain.StationTelemetryParser
import com.evcs.favorites.domain.filter.NearbyStationFilter
import com.evcs.favorites.domain.model.CustomFilterConfig
import com.evcs.favorites.domain.model.CustomFilterMode
import com.evcs.favorites.domain.model.QuickChipOption
import com.evcs.favorites.domain.model.SmartFilterMode
import com.evcs.favorites.util.VinFastCdnUrlDecoder
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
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
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Single Comprehensive Verification Test for Phase 04:
 * Network Redirect Security, CDN Allowlist & Telemetry Truthfulness (F-08, F-11).
 */
class NetworkRedirectCdnAndTelemetryTruthfulnessTest {

    private lateinit var serverA: MockWebServer
    private lateinit var serverB: MockWebServer
    private lateinit var sessionManager: SessionManager

    @Before
    fun setUp() {
        serverA = MockWebServer()
        serverB = MockWebServer()
        serverA.start()
        serverB.start()
        sessionManager = SessionManager(InMemorySessionStorage()).apply {
            authCookie = "evcs_secret_auth"
            phpSessionId = "php_secret_sess"
            hostTpCookie = "host_tp_secret"
        }
        VinFastCdnUrlDecoder.clearCache()
    }

    @After
    fun tearDown() {
        runCatching { serverA.shutdown() }
        runCatching { serverB.shutdown() }
        VinFastCdnUrlDecoder.clearCache()
    }

    private fun base64(s: String): String =
        Base64.getEncoder().encodeToString(s.toByteArray(StandardCharsets.UTF_8))

    // =========================================================================
    // 1. Cross-Origin Redirect Security, Host-Scoped Cookies & Referer Guard
    // =========================================================================

    @Test
    fun testCrossOriginRedirectDoesNotLeakCookiesXTOrReferer() = runBlocking {
        val baseUrlA = serverA.url("/").toString().trimEnd('/')
        val targetOnB = serverB.url("/leak-check").toString()

        // 1a. Verify EvcsHostScopedCookieJar scopes cookies strictly to allowed host & HTTPS for __Host-tp
        val jar = EvcsHostScopedCookieJar(sessionManager) { "evcs.vn" }
        val httpsAllowed = jar.loadForRequest("https://evcs.vn/favorite.html".toHttpUrl())
        assertTrue(httpsAllowed.any { it.name == "evcs" && it.value == "evcs_secret_auth" })
        assertTrue(httpsAllowed.any { it.name == "PHPSESSID" && it.value == "php_secret_sess" })
        assertTrue(httpsAllowed.any { it.name == "__Host-tp" && it.value == "host_tp_secret" })
        assertTrue(httpsAllowed.any { it.name == "evcs_did" })

        val httpAllowed = jar.loadForRequest("http://evcs.vn/favorite.html".toHttpUrl())
        assertFalse("__Host-tp must NEVER be sent over HTTP", httpAllowed.any { it.name == "__Host-tp" })

        val otherHostCookies = jar.loadForRequest("https://evil.example.com/steal".toHttpUrl())
        assertTrue("Non-EVCS host must receive zero cookies", otherHostCookies.isEmpty())

        // 1b. EvcsApiClient must NOT follow cross-origin 302 redirects or leak cookies
        serverA.enqueue(MockResponse().setResponseCode(302).addHeader("Location", targetOnB))
        serverB.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))

        val apiClient = EvcsApiClient(sessionManager = sessionManager, baseUrl = baseUrlA)
        val favResult = apiClient.fetchFavorites()
        assertTrue("302 redirect must fail", favResult.isFailure)
        assertEquals("Server B must never be contacted on 302 redirect", 0, serverB.requestCount)
        serverA.takeRequest()

        // 1c. EvcsTelemetryDataSource must NOT follow cross-origin 302 redirects on /charging (x-t & Cookie)
        serverA.enqueue(MockResponse().setResponseCode(302).addHeader("Location", targetOnB))
        val dataSource = EvcsTelemetryDataSource(sessionManager = sessionManager, baseUrl = baseUrlA)
        val chargingResult = dataSource.fetchLiveCharging("c.hno001", "secret-charge-token", isVin = true)
        assertTrue("302 redirect on /charging must fail", chargingResult.isFailure)
        assertEquals("Server B must never receive x-t or Cookie via 302 redirect", 0, serverB.requestCount)
        serverA.takeRequest()

        // 1d. EvcsMediaRefererInterceptor as network interceptor must NOT attach Referer on HTTP or non-target host
        serverA.enqueue(MockResponse().setResponseCode(302).addHeader("Location", targetOnB))
        serverB.enqueue(MockResponse().setResponseCode(200).setBody("ok"))

        val mediaClient = OkHttpClient.Builder()
            .addNetworkInterceptor(EvcsMediaRefererInterceptor())
            .build()
        val mediaReq = Request.Builder().url(serverA.url("/img.webp")).build()
        mediaClient.newCall(mediaReq).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        val reqOnA = serverA.takeRequest()
        val reqOnB = serverB.takeRequest()
        assertNull("HTTP/non-media.evcs.vn must not receive Referer", reqOnA.getHeader("Referer"))
        assertNull("Redirected host must not receive Referer", reqOnB.getHeader("Referer"))
    }

    // =========================================================================
    // 2. EvcsApiClient.saveFavorites() & 429 Rate Limit Validation
    // =========================================================================

    @Test
    fun testSaveFavoritesRejectsHtml302And429AndEnforcesCooldown() = runBlocking {
        val baseUrl = serverA.url("/").toString().trimEnd('/')
        val apiClient = EvcsApiClient(sessionManager = sessionManager, baseUrl = baseUrl)
        val sampleStations = listOf(FavoriteStationRaw(locationId = "c.hno001", name = "VinFast Test", address = "Hanoi"))

        // 2a. HTTP 200 HTML login page must fail
        serverA.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/html; charset=utf-8")
                .setBody("<!DOCTYPE html><html><body><form action='/login'>Login</form></body></html>")
        )
        val htmlResult = apiClient.saveFavorites(sampleStations, csrf = "csrf123")
        assertTrue("HTML login page must return Result.failure", htmlResult.isFailure)

        // 2b. HTTP 302 redirect must fail
        serverA.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "$baseUrl/login.html"))
        val redirectResult = apiClient.saveFavorites(sampleStations, csrf = "csrf123")
        assertTrue("302 redirect must return Result.failure", redirectResult.isFailure)

        // 2c. JSON {"ok":false} must fail
        serverA.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"ok":false,"error":"Invalid CSRF"}""")
        )
        val okFalseResult = apiClient.saveFavorites(sampleStations, csrf = "csrf123")
        assertTrue("ok=false JSON must return Result.failure", okFalseResult.isFailure)

        // 2d. Valid JSON {"ok":true} succeeds
        serverA.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"ok":true}""")
        )
        val okResult = apiClient.saveFavorites(sampleStations, csrf = "csrf123")
        assertTrue("Valid JSON ok=true must succeed", okResult.isSuccess)
        assertEquals(true, okResult.getOrNull())

        // 2e. HTTP 429 triggers RateLimitException & global cooldown
        serverA.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "45"))
        val rateLimitResult = apiClient.saveFavorites(sampleStations, csrf = "csrf123")
        assertTrue("HTTP 429 must fail", rateLimitResult.isFailure)
        assertTrue(rateLimitResult.exceptionOrNull() is RateLimitException)
        assertTrue("Global rate limit cooldown must be active", apiClient.isGlobalRateLimited())

        // Subsequent call during cooldown fails immediately without hitting network
        val countBefore = serverA.requestCount
        val cooldownResult = apiClient.saveFavorites(sampleStations, csrf = "csrf123")
        assertTrue(cooldownResult.isFailure)
        assertTrue(cooldownResult.exceptionOrNull() is RateLimitException)
        assertEquals(countBefore, serverA.requestCount)

        // 2f. EvcsTelemetryDataSource also surfaces HTTP 429 as RateLimitException
        serverA.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "12"))
        val dataSource = EvcsTelemetryDataSource(sessionManager = sessionManager, baseUrl = baseUrl)
        val telemetry429 = dataSource.fetchLiveCharging("c.hno001", "tok")
        assertTrue(telemetry429.isFailure)
        assertTrue(telemetry429.exceptionOrNull() is RateLimitException)
    }

    // =========================================================================
    // 3. VinFastCdnUrlDecoder Allowlist & '+' Preservation
    // =========================================================================

    @Test
    fun testVinFastCdnUrlDecoderPreservesPlusAndEnforcesAllowlist() {
        val s3WithPlus = "https://cpo-prod-s3.vinfastauto.com/charging-station-car/depot+images/photo+1.jpg?X-Amz-Signature=abc+def"

        // Direct URL preserves '+'
        assertEquals(s3WithPlus, VinFastCdnUrlDecoder.decode(s3WithPlus))

        // Single-encoded Base64 preserves '+'
        val singleToken = base64(s3WithPlus)
        assertEquals(s3WithPlus, VinFastCdnUrlDecoder.decode("https://evcs.vn/media?file=$singleToken"))

        // Double-encoded Base64 (raw S3 URL) preserves '+'
        val doubleToken = base64(base64(s3WithPlus))
        assertEquals(s3WithPlus, VinFastCdnUrlDecoder.decode("https://evcs.vn/media?file=$doubleToken"))

        // Percent-encoded ?file= parameter (%2B / %2F / %3D) decodes cleanly
        val percentEncodedParam = URLEncoder.encode(doubleToken, StandardCharsets.UTF_8.name())
        assertEquals(s3WithPlus, VinFastCdnUrlDecoder.decode("https://evcs.vn/media?file=$percentEncodedParam"))

        // Non-allowlisted hosts in Base64 payloads must be rejected
        assertNull(VinFastCdnUrlDecoder.decode("https://evcs.vn/media?file=${base64("http://127.0.0.1/admin")}"))
        assertNull(VinFastCdnUrlDecoder.decode("https://evcs.vn/media?file=${base64(base64("https://evil.com/phish.jpg"))}"))
        assertNull(VinFastCdnUrlDecoder.decode("https://evcs.vn/media?file=${base64("https://user:pass@cpo-prod-s3.vinfastauto.com/a.jpg")}"))

        // AtomicLong metrics track hits & misses
        assertTrue(VinFastCdnUrlDecoder.cacheMisses >= 2L)
        assertTrue(VinFastCdnUrlDecoder.cacheHits >= 1L)
    }

    // =========================================================================
    // 4. StationTelemetryParser Truthfulness & HTML/Ticker/Entity Fixes
    // =========================================================================

    @Test
    fun testStationTelemetryParserTruthfulnessAndHtmlFixes() {
        // 4a. Empty {} / error / null busyKw -> hasLiveTelemetry == false
        val emptyTel = StationTelemetryParser.parseChargingResponse("{}").getOrThrow()
        assertFalse(emptyTel.hasLiveTelemetry)

        val errTel = StationTelemetryParser.parseChargingResponse("""{"error":"unauthorized"}""").getOrThrow()
        assertFalse(errTel.hasLiveTelemetry)

        val nullBusyTel = StationTelemetryParser.parseChargingResponse("""{"busyKw":null}""").getOrThrow()
        assertFalse(nullBusyTel.hasLiveTelemetry)

        // 4b. partial:true & negative busyKw clamping
        val partialTel = StationTelemetryParser.parseChargingResponse(
            """{"partial":true,"busyKw":{"60":-3,"120":2},"maintPorts":1}"""
        ).getOrThrow()
        assertTrue(partialTel.hasLiveTelemetry)
        assertTrue(partialTel.isPartial)
        assertEquals(0, partialTel.busyByKw[60])
        assertEquals(2, partialTel.busyByKw[120])
        assertEquals(1, partialTel.maintPorts)

        // 4c. derivePortStatuses: hasLiveTelemetry=false & depotMaint=true -> 0 available
        val ports = listOf(
            PowerPort(typeWatts = 60_000L, label = "60kW", availablePlugs = 2, totalPlugs = 2, displayString = "60kW x 2"),
            PowerPort(typeWatts = 60_000L, label = "60kW", availablePlugs = 2, totalPlugs = 2, displayString = "60kW x 2"),
            PowerPort(typeWatts = 7_400L, label = "7.4kW", availablePlugs = 1, totalPlugs = 1, displayString = "7.4kW x 1")
        )
        val noLiveDerived = StationTelemetryParser.derivePortStatuses(
            powers = ports,
            busyByKw = emptyMap(),
            hasLiveTelemetry = false
        )
        assertTrue(noLiveDerived.all { it.availablePorts == 0 })

        val maintDerived = StationTelemetryParser.derivePortStatuses(
            powers = ports,
            busyByKw = mapOf(60 to 1),
            depotMaint = true
        )
        assertTrue(maintDerived.all { it.availablePorts == 0 })

        // Duplicate 60kW PowerPorts aggregate (2 + 2 = 4) and 7400W rounds to 7kW;
        // maintPorts is NOT blindly subtracted from the highest kW tier
        val aggregatedDerived = StationTelemetryParser.derivePortStatuses(
            powers = ports,
            busyByKw = mapOf(60 to 1),
            hasLiveTelemetry = true,
            depotMaint = false,
            maintPorts = 1
        )
        val status60 = aggregatedDerived.first { it.kw == 60 }
        val status7 = aggregatedDerived.first { it.kw == 7 }
        assertEquals(4, status60.totalPorts)
        assertEquals(3, status60.availablePorts) // 4 - 1 busy = 3 (maintPorts not subtracted)
        assertEquals(1, status7.totalPorts)
        assertEquals(1, status7.availablePorts)

        // 4d. parsePortsHtml: nested tags + duplicate kW aggregation
        val nestedPortsHtml = """
            <div class="pill"><span class="kw">60kW</span> <span class="cnt"><b>1</b> / 2</span></div>
            <div class="pill"><span class="kw">60kW</span> <span class="cnt"><b>2</b> / 2</span></div>
            <div class="pill"><span>120kW</span><span>0 / 4</span></div>
        """.trimIndent()
        val parsedHtmlPorts = StationTelemetryParser.parsePortsHtml(nestedPortsHtml)
        assertEquals(2, parsedHtmlPorts.size)
        assertEquals(120, parsedHtmlPorts[0].kw)
        assertEquals(0, parsedHtmlPorts[0].availablePorts)
        assertEquals(4, parsedHtmlPorts[0].totalPorts)
        assertEquals(60, parsedHtmlPorts[1].kw)
        assertEquals(3, parsedHtmlPorts[1].availablePorts)
        assertEquals(4, parsedHtmlPorts[1].totalPorts)

        // 4e. unescapeHtml does NOT double-unescape &amp;lt;
        val forecast = StationTelemetryParser.sanitizeForecast("""<div class="amd-ticker">Dự báo &amp;lt;script&amp;gt;</div>""")
        assertEquals("Dự báo &lt;script&gt;", forecast)

        // 4f. isLockedTicker finds amd-locked inside nested wrapper <div>
        val wrappedLocked = """<div class="wrapper"><div class="amd-ticker   amd-locked">Locked</div></div>"""
        assertTrue(StationTelemetryParser.isLockedTicker(wrappedLocked))
        assertNull(StationTelemetryParser.sanitizeForecast(wrappedLocked))
    }

    // =========================================================================
    // 5. EvcsRepository, HereModelMapper, Search Error & NearbyStationFilter
    // =========================================================================

    @Test
    fun testOfflineConnectorsHereMappingSearchErrorAndAcIncludeFull() = runBlocking {
        // 5a. EvcsRepository.parseConnectorsToPowers("60kW x 4") -> availablePlugs == 0, totalPlugs == 4
        val parsedPowers = EvcsRepository.parseConnectorsToPowers("60kW x 4")
        assertEquals(1, parsedPowers.size)
        assertEquals(0, parsedPowers[0].availablePlugs)
        assertEquals(4, parsedPowers[0].totalPlugs)

        // 5b. HereModelMapper: 1000W -> 1kW, connectorStatuses.numberOfAvailable, all OUT_OF_SERVICE -> "Out of Service"
        val conn1000W = HereConnector(maxPowerLevel = 1000.0, powerType = "AC_1_PHASE")
        assertEquals(1.0, conn1000W.powerKw, 0.001)

        val hereStationNestedAvail = HereEvStation(
            id = "h1",
            cpoId = "c.hno100",
            name = "VinFast Test",
            connectors = com.evcs.favorites.data.network.here.model.HereConnectorsContainer(
                listOf(
                    HereConnector(
                        maxPowerLevel = 60.0,
                        powerType = "DC",
                        numberOfConnectors = 4,
                        connectorStatuses = HereConnectorStatusesContainer(numberOfAvailable = 3)
                    )
                )
            )
        )
        val mappedAvail = HereModelMapper.mapStationToDomain(hereStationNestedAvail)
        assertEquals(3, mappedAvail.totalAvailablePlugs)
        assertEquals("Normal", mappedAvail.depotStatus)

        val hereStationOutOfService = HereEvStation(
            id = "h2",
            cpoId = "c.hno101",
            name = "VinFast Broken",
            rawConnectors = listOf(
                HereConnector(
                    maxPowerLevel = 60.0,
                    powerType = "DC",
                    connectorStatuses = HereConnectorStatusesContainer(
                        connectorStatus = listOf(
                            HereConnectorStatus(state = "OUT_OF_SERVICE"),
                            HereConnectorStatus(state = "OUT_OF_SERVICE")
                        )
                    )
                )
            )
        )
        val mappedOos = HereModelMapper.mapStationToDomain(hereStationOutOfService)
        assertEquals(0, mappedOos.totalAvailablePlugs)
        assertEquals("OutOfService", mappedOos.depotStatus)

        // 5c. EvcsApiClient.searchStations fails on {"error":"invalid signature"} without "code"
        val baseUrl = serverA.url("/").toString().trimEnd('/')
        val apiClient = EvcsApiClient(sessionManager = sessionManager, baseUrl = baseUrl)
        serverA.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"error":"invalid signature"}""")
        )
        val searchResult = apiClient.searchStations(21.0, 105.8)
        assertTrue("Search error without code must fail", searchResult.isFailure)

        // 5d. NearbyStationFilter honors includeFullStations in AC modes and excludes "Out of Service"
        val fullAcStation = Station(
            id = "ac_full",
            name = "AC Full",
            address = "Hanoi",
            latitude = 21.0,
            longitude = 105.8,
            summary = "24/7",
            connectors = "11kW x 2",
            depotStatus = "Normal",
            powers = listOf(PowerPort(11_000L, "11kW", availablePlugs = 0, totalPlugs = 2, "11kW: 0/2")),
            totalAvailablePlugs = 0,
            totalPlugs = 2,
            evse = "VinFast"
        )
        val oosStation = fullAcStation.copy(
            id = "ac_oos",
            depotStatus = "Out of Service",
            powers = listOf(PowerPort(11_000L, "11kW", availablePlugs = 2, totalPlugs = 2, "11kW: 2/2")),
            totalAvailablePlugs = 2
        )

        val acExcluded = NearbyStationFilter.filterSmartStations(
            stations = listOf(fullAcStation, oosStation),
            mode = SmartFilterMode.AC,
            includeFullStations = false
        )
        assertTrue(acExcluded.isEmpty())

        val acIncluded = NearbyStationFilter.filterSmartStations(
            stations = listOf(fullAcStation, oosStation),
            mode = SmartFilterMode.AC,
            includeFullStations = true
        )
        assertEquals(1, acIncluded.size)
        assertEquals("ac_full", acIncluded[0].id)

        val quickChipAcIncluded = NearbyStationFilter.filterSmartStations(
            stations = listOf(fullAcStation, oosStation),
            mode = SmartFilterMode.CUSTOM,
            customConfig = CustomFilterConfig(mode = CustomFilterMode.QUICK_CHIP, quickChip = QuickChipOption.AC),
            includeFullStations = true
        )
        assertEquals(1, quickChipAcIncluded.size)
        assertEquals("ac_full", quickChipAcIncluded[0].id)
    }
}
