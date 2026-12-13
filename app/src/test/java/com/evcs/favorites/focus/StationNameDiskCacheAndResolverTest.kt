package com.evcs.favorites.focus

import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.model.Station
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class StationNameDiskCacheAndResolverTest {

    private lateinit var mockWebServer: MockWebServer
    private lateinit var okHttpClient: OkHttpClient

    @Before
    fun setUp() {
        mockWebServer = MockWebServer()
        mockWebServer.start()
        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        mockWebServer.shutdown()
    }

    private fun testStation(
        id: String,
        name: String,
        address: String = "",
        latitude: Double = 21.154042,
        longitude: Double = 106.151743
    ): Station {
        return Station(
            id = id,
            name = name,
            address = address,
            latitude = latitude,
            longitude = longitude,
            summary = "24/7",
            connectors = "CCS2",
            depotStatus = "Normal"
        )
    }

    // =========================================================================
    // 1. Disk Cache Persistence, Key Normalization & Generic Guard
    // =========================================================================

    @Test
    fun diskCache_persistsAcrossInstances_normalizesKeys_andRejectsGenericNames() {
        val storage = InMemorySessionStorage()
        val now = AtomicLong(1_700_000_000_000L)

        val cache1 = StationNameDiskCache(storage = storage, timeProvider = { now.get() })
        cache1.put("C.BNI13294", "Trạm sạc Phú Quý")
        cache1.put("C.GEN01", "Trạm sạc VinFast")
        cache1.put("C.GEN02", "VinFast")
        cache1.put("C.BLANK", "   ")
        cache1.put("   ", "Valid Station")

        // Cold-start second instance sharing the same storage
        val cache2 = StationNameDiskCache(storage = storage, timeProvider = { now.get() })
        assertEquals("Trạm sạc Phú Quý", cache2.get("C.BNI13294"))
        assertEquals("Trạm sạc Phú Quý", cache2.get("tram-sac-vinfast-c.bni13294.html"))
        assertEquals("Trạm sạc Phú Quý", cache2.get("  c.bni13294  "))

        assertNull(cache2.get("C.GEN01"))
        assertNull(cache2.get("C.GEN02"))
        assertNull(cache2.get("C.BLANK"))
    }

    // =========================================================================
    // 2. TTL Expiration, Bounded Eviction & Malformed JSON Recovery
    // =========================================================================

    @Test
    fun diskCache_enforcesTtl_evictsOldestBeyondMaxEntries_andRecoversFromMalformedJson() {
        val storage = InMemorySessionStorage()
        val now = AtomicLong(1_000_000L)
        val ttl = 14L * 24L * 60L * 60L * 1000L

        val cache = StationNameDiskCache(
            storage = storage,
            ttlMs = ttl,
            maxEntries = 3,
            timeProvider = { now.get() }
        )

        cache.put("C.S1", "Station One")
        now.addAndGet(100L)
        cache.put("C.S2", "Station Two")
        now.addAndGet(100L)
        cache.put("C.S3", "Station Three")
        now.addAndGet(100L)

        // Updating existing entry should not evict others; adding a 4th distinct key evicts oldest (C.S1)
        cache.put("C.S2", "Station Two Updated")
        now.addAndGet(100L)
        cache.put("C.S4", "Station Four")

        assertNull(cache.get("C.S1"))
        assertEquals("Station Two Updated", cache.get("C.S2"))
        assertEquals("Station Three", cache.get("C.S3"))
        assertEquals("Station Four", cache.get("C.S4"))

        // Advance past 14-day TTL
        now.addAndGet(ttl)
        assertNull(cache.get("C.S2"))
        assertNull(cache.get("C.S3"))
        assertNull(cache.get("C.S4"))

        // Malformed JSON recovery
        storage.putString(StationNameDiskCache.STORAGE_KEY, "{not-valid-json!!!")
        val recoveredCache = StationNameDiskCache(storage = storage, timeProvider = { now.get() })
        assertNull(recoveredCache.get("C.S2"))
        recoveredCache.put("C.NEW", "New Authentic Station")
        assertEquals("New Authentic Station", recoveredCache.get("C.NEW"))
    }

    // =========================================================================
    // 3. Fallback Detector & 0ms resolveStationSync Hydration
    // =========================================================================

    @Test
    fun needsEvcsNameEnrichment_andResolveStationSync_handleFallbackAndAuthenticNamesCorrectly() {
        val addr = "Phố Đỉnh, Huyện Quế Võ, VNM"
        assertTrue(
            EvcsStationNameResolver.needsEvcsNameEnrichment(
                testStation(id = "C.BNI0311", name = "Trạm sạc VinFast", address = addr)
            )
        )
        assertTrue(
            EvcsStationNameResolver.needsEvcsNameEnrichment(
                testStation(id = "C.BNI0311", name = "VinFast", address = addr)
            )
        )
        assertTrue(
            EvcsStationNameResolver.needsEvcsNameEnrichment(
                testStation(id = "C.BNI0311", name = "VinFast - $addr", address = addr)
            )
        )
        assertTrue(
            EvcsStationNameResolver.needsEvcsNameEnrichment(
                testStation(id = "C.BNI0311", name = addr, address = addr)
            )
        )
        assertFalse(
            EvcsStationNameResolver.needsEvcsNameEnrichment(
                testStation(id = "C.BNI0311", name = "Trạm sạc Phú Quý", address = addr)
            )
        )
        assertFalse(
            EvcsStationNameResolver.needsEvcsNameEnrichment(
                testStation(id = "   ", name = "VinFast - $addr", address = addr)
            )
        )
        assertFalse(
            EvcsStationNameResolver.needsEvcsNameEnrichment(
                testStation(id = "here_12345", name = "VinFast - $addr", address = addr)
            )
        )

        val storage = InMemorySessionStorage()
        val diskCache = StationNameDiskCache(storage = storage)
        val resolver = EvcsStationNameResolver(
            httpClient = okHttpClient,
            htmlBaseUrl = mockWebServer.url("/").toString(),
            diskCache = diskCache
        )

        // Fallback name must NOT be polluted into diskCache
        val fallbackStation = testStation(id = "C.BNI0311", name = "VinFast - $addr", address = addr)
        val uncachedResult = resolver.resolveStationSync(fallbackStation)
        assertEquals("VinFast - $addr", uncachedResult.name)
        assertNull(diskCache.get("C.BNI0311"))

        // Pre-populate diskCache and verify 0ms hydration
        diskCache.put("C.BNI0311", "Trạm sạc Phú Quý")
        val hydrated = resolver.resolveStationSync(fallbackStation)
        assertEquals("Trạm sạc Phú Quý", hydrated.name)
    }

    // =========================================================================
    // 4. resolveStationNameFromHtml Disk Cache Hit & bypassCache Refresh
    // =========================================================================

    @Test
    fun resolveStationNameFromHtml_usesDiskCacheAcrossInstances_andBypassCacheRefreshes() = runTest {
        val storage = InMemorySessionStorage()
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("<html><head><title>Trạm sạc VinFast - Phú Quý Center - Trạm Sạc EV</title></head><body></body></html>")
        )
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("<html><head><title>Trạm sạc VinFast - Phú Quý Updated - Trạm Sạc EV</title></head><body></body></html>")
        )

        val resolver1 = EvcsStationNameResolver(
            httpClient = okHttpClient,
            htmlBaseUrl = mockWebServer.url("/").toString(),
            diskCache = StationNameDiskCache(storage = storage)
        )
        val first = resolver1.resolveStationNameFromHtml("C.BNI0311", "Phố Đỉnh")
        assertEquals("Phú Quý Center", first)
        assertEquals(1, mockWebServer.requestCount)

        // Cold RAM in resolver2, warm disk cache
        val resolver2 = EvcsStationNameResolver(
            httpClient = okHttpClient,
            htmlBaseUrl = mockWebServer.url("/").toString(),
            diskCache = StationNameDiskCache(storage = storage)
        )
        val second = resolver2.resolveStationNameFromHtml("C.BNI0311", "Phố Đỉnh", bypassCache = false)
        assertEquals("Phú Quý Center", second)
        assertEquals(1, mockWebServer.requestCount)

        // bypassCache = true forces network fetch and updates disk cache
        val refreshed = resolver2.resolveStationNameFromHtml("C.BNI0311", "Phố Đỉnh", bypassCache = true)
        assertEquals("Phú Quý Updated", refreshed)
        assertEquals(2, mockWebServer.requestCount)

        val resolver3 = EvcsStationNameResolver(
            httpClient = okHttpClient,
            htmlBaseUrl = mockWebServer.url("/").toString(),
            diskCache = StationNameDiskCache(storage = storage)
        )
        assertEquals("Phú Quý Updated", resolver3.resolveStationNameFromHtml("C.BNI0311", "Phố Đỉnh"))
        assertEquals(2, mockWebServer.requestCount)
    }

    // =========================================================================
    // 5. resolveStationNamesBatch Bounded Concurrency, Isolation & Cancellation
    // =========================================================================

    @Test
    fun resolveStationNamesBatch_capsConcurrencyAt4_skipsCachedAndAuthentic_andIsolatesFailures() = runBlocking {
        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)
        val networkCalls = AtomicInteger(0)

        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val current = inFlight.incrementAndGet()
                peakInFlight.updateAndGet { prev -> maxOf(prev, current) }
                networkCalls.incrementAndGet()
                return try {
                    Thread.sleep(60L)
                    val path = request.path.orEmpty()
                    if (path.contains("c.fail500")) {
                        MockResponse().setResponseCode(500)
                    } else {
                        val id = path.substringAfter("tram-sac-vinfast-").substringBefore(".html").uppercase()
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("<html><head><title>Trạm sạc VinFast - Station $id - Trạm Sạc EV</title></head></html>")
                    }
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }

        val storage = InMemorySessionStorage()
        val diskCache = StationNameDiskCache(storage = storage)
        diskCache.put("C.CACHED", "Cached Station Name")

        val resolver = EvcsStationNameResolver(
            httpClient = okHttpClient,
            htmlBaseUrl = mockWebServer.url("/").toString(),
            diskCache = diskCache
        )

        val fallbackStations = (1..9).map { idx ->
            testStation(id = "C.ST$idx", name = "VinFast - Addr $idx", address = "Addr $idx")
        }
        val failStation = testStation(id = "C.FAIL500", name = "VinFast - Fail Addr", address = "Fail Addr")
        val authenticStation = testStation(
            id = "C.AUTH",
            name = "Authentic Hub",
            address = "Some Other Addr",
            latitude = 21.164042,
            longitude = 106.161743
        )
        val cachedStation = testStation(
            id = "C.CACHED",
            name = "VinFast - Cached Addr",
            address = "Cached Addr",
            latitude = 21.174042,
            longitude = 106.171743
        )

        val input = fallbackStations + listOf(failStation, authenticStation, cachedStation)
        val output = resolver.resolveStationNamesBatch(input)

        assertEquals(input.size, output.size)
        assertTrue("Expected peakInFlight <= 4, was ${peakInFlight.get()}", peakInFlight.get() in 1..4)
        assertEquals(10, networkCalls.get()) // 9 fallback + 1 fail500; authentic and cached skipped

        for (idx in 1..9) {
            assertEquals("Station C.ST$idx", output[idx - 1].name)
        }
        assertEquals("VinFast - Fail Addr", output[9].name)
        assertEquals("Authentic Hub", output[10].name)
        assertEquals("Cached Station Name", output[11].name)
    }

    @Test
    fun resolveStationNamesBatch_propagatesCancellationException() = runBlocking {
        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                Thread.sleep(600L)
                return MockResponse()
                    .setResponseCode(200)
                    .setBody("<html><head><title>Trạm sạc VinFast - Slow - Trạm Sạc EV</title></head></html>")
            }
        }

        val resolver = EvcsStationNameResolver(
            httpClient = okHttpClient,
            htmlBaseUrl = mockWebServer.url("/").toString(),
            diskCache = StationNameDiskCache(InMemorySessionStorage())
        )

        val stations = (1..6).map { idx ->
            testStation(id = "C.SLOW$idx", name = "VinFast - Slow Addr $idx", address = "Slow Addr $idx")
        }

        var caughtCancellation: CancellationException? = null
        val job = launch(Dispatchers.IO) {
            try {
                resolver.resolveStationNamesBatch(stations)
            } catch (e: CancellationException) {
                caughtCancellation = e
                throw e
            }
        }

        delay(80L)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertTrue(caughtCancellation != null)
    }
}
