package com.evcs.favorites.focus

import com.evcs.favorites.EvPlusApplication
import com.evcs.favorites.data.network.EvcsMediaRefererInterceptor
import com.evcs.favorites.util.VinFastCdnUrlDecoder
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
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
import java.io.File
import java.net.InetAddress

/**
 * Comprehensive JVM test suite for Phase 02:
 * Multi-CDN Photo Support (`media.evcs.vn` WebP) & Scoped Coil Referer.
 */
class EvcsMultiCdnPhotoAndRefererTest {

    private lateinit var mockWebServer: MockWebServer

    @Before
    fun setUp() {
        VinFastCdnUrlDecoder.clearCache()
        mockWebServer = MockWebServer()
        mockWebServer.start()
    }

    @After
    fun tearDown() {
        runCatching { mockWebServer.shutdown() }
        VinFastCdnUrlDecoder.clearCache()
    }

    @Test
    fun `decode fast-path handles media evcs vn and vinfast s3 without cache misses`() {
        val evcsWebp = "https://media.evcs.vn/c.bni13294/20261130113721-01.webp"
        val vinfastS3 = "https://cpo-prod-s3.vinfastauto.com/charging-station-car/depot/images/station_landmark_81.jpg"
        val uppercaseHost = "HTTPS://MEDIA.EVCS.VN/c.bni13294/20261130113721-02.webp"

        assertEquals(evcsWebp, VinFastCdnUrlDecoder.decode("  $evcsWebp  "))
        assertEquals(vinfastS3, VinFastCdnUrlDecoder.decode(vinfastS3))
        assertEquals(uppercaseHost, VinFastCdnUrlDecoder.decode(uppercaseHost))

        assertEquals(0L, VinFastCdnUrlDecoder.cacheMisses)
        assertEquals(0L, VinFastCdnUrlDecoder.cacheHits)
        assertEquals(0, VinFastCdnUrlDecoder.getCacheSize())
    }

    @Test
    fun `decodeList preserves order across mixed media evcs vn and C_BNI11059 double-Base64 token`() {
        val directWebp1 = "https://media.evcs.vn/c.bni13294/20261130113721-01.webp"
        // Real capture token from C.BNI11059 in Lastest-EVCS/20261213_141305_POST_search.txt
        val realCaptureToken =
            "media?file=YUhSMGNITWxNMEVsTWtZbE1rWmpjRzh0Y0hKdlpDMXpNeTUyYVc1bVlYTjBZWFYwYnk1amIyMGxNa1pqYUdGeVoybHVaeTF6ZEdGMGFXOXVMV05oY2lVeVJtUmxjRzkwSlRKR2FXMWhaMlZ6SlRKR2VYcE1XbXhvZEhvMmRGOHVhbkJu"
        val directWebp2 = "https://media.evcs.vn/c.bni13294/20261130113721-02.webp"

        val decoded = VinFastCdnUrlDecoder.decodeList(
            listOf(directWebp1, realCaptureToken, "invalid-corrupted-token", directWebp2)
        )

        assertEquals(3, decoded.size)
        assertEquals(directWebp1, decoded[0])
        assertTrue(
            "Expected decoded C.BNI11059 URL to point to cpo-prod-s3.vinfastauto.com, was: ${decoded[1]}",
            decoded[1].startsWith("https://cpo-prod-s3.vinfastauto.com/")
        )
        assertEquals(directWebp2, decoded[2])
    }

    @Test
    fun `decode rejects unsafe schemes, spoofed hosts, userinfo, and malformed inputs`() {
        assertNull(VinFastCdnUrlDecoder.decode("javascript:alert(1)"))
        assertNull(VinFastCdnUrlDecoder.decode("file:///etc/passwd"))
        assertNull(VinFastCdnUrlDecoder.decode("data:image/webp;base64,AAAA"))
        assertNull(VinFastCdnUrlDecoder.decode("ftp://media.evcs.vn/a.webp"))
        assertNull(VinFastCdnUrlDecoder.decode("https://media.evcs.vn@evil.com/a.webp"))
        assertNull(VinFastCdnUrlDecoder.decode("https://evil.com/media.evcs.vn/a.webp"))
        assertNull(VinFastCdnUrlDecoder.decode("https://media.evcs.vn.attacker.com/a.webp"))
        assertNull(VinFastCdnUrlDecoder.decode("https://evil-media.evcs.vn/a.webp"))
        assertNull(VinFastCdnUrlDecoder.decode("https://evcs.vn/media?other=123"))
        assertNull(VinFastCdnUrlDecoder.decode("https://not a valid uri"))
        assertNull(VinFastCdnUrlDecoder.decode("   "))
        assertNull(VinFastCdnUrlDecoder.decode(null))
    }

    @Test
    fun `extractPhotosFromHtmlBody captures media evcs vn and cpo-prod-s3 in order with deduplication`() {
        val html = """
            <html>
              <head><title>Trạm sạc VinFast Phú Quý</title></head>
              <body>
                <script>
                  window.__INITIAL_DATA__ = {
                    "media": [
                      "https://media.evcs.vn/c.bni13294/20261130113721-01.webp",
                      "https://media.evcs.vn/c.bni13294/20261130113721-02.webp"
                    ]
                  };
                </script>
                <div class="gallery">
                  <img src="https://media.evcs.vn/c.bni13294/20261130113721-01.webp" alt="dup" />
                  <img data-src="https://media.evcs.vn/c.bni13294/20261202154331-03.webp" alt="lazy" />
                  <img src="https://cpo-prod-s3.vinfastauto.com/charging-station-car/depot/images/photo_4.jpg" alt="s3" />
                </div>
              </body>
            </html>
        """.trimIndent()

        val extracted = EvcsStationNameResolver.extractPhotosFromHtmlBody(html)

        assertEquals(
            listOf(
                "https://media.evcs.vn/c.bni13294/20261130113721-01.webp",
                "https://media.evcs.vn/c.bni13294/20261130113721-02.webp",
                "https://media.evcs.vn/c.bni13294/20261202154331-03.webp",
                "https://cpo-prod-s3.vinfastauto.com/charging-station-car/depot/images/photo_4.jpg"
            ),
            extracted
        )
    }

    @Test
    fun `resolveStationPhotos fetches HTML detail page from MockWebServer and extracts media evcs vn webp`() = runBlocking {
        val htmlResponse = """
            <html>
              <body>
                <img src="https://media.evcs.vn/c.bni13294/20261130113721-01.webp" />
                <img data-src="https://media.evcs.vn/c.bni13294/20261130113721-02.webp" />
              </body>
            </html>
        """.trimIndent()
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/html; charset=utf-8")
                .setBody(htmlResponse)
        )

        val resolver = EvcsStationNameResolver(
            searchStationsProvider = null,
            apiClient = null,
            httpClient = OkHttpClient(),
            htmlBaseUrl = mockWebServer.url("/").toString().trimEnd('/')
        )

        val photos = resolver.resolveStationPhotos(
            stationId = "C.BNI13294",
            latitude = 21.151361,
            longitude = 106.157933,
            stationName = "Trạm sạc Phú Quý"
        )

        assertEquals(
            listOf(
                "https://media.evcs.vn/c.bni13294/20261130113721-01.webp",
                "https://media.evcs.vn/c.bni13294/20261130113721-02.webp"
            ),
            photos
        )
        assertEquals(1, mockWebServer.requestCount)
    }

    @Test
    fun `EvcsMediaRefererInterceptor injects Referer only for media evcs vn and never leaks to other hosts`() {
        val interceptor = EvcsMediaRefererInterceptor()
        val dummyClient = OkHttpClient()
        fun intercept(request: Request): Request {
            lateinit var seenRequest: Request
            val chain = object : okhttp3.Interceptor.Chain {
                override fun request(): Request = request
                override fun proceed(req: Request): okhttp3.Response {
                    seenRequest = req
                    return okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .build()
                }
                override fun connection(): okhttp3.Connection? = null
                override fun call(): okhttp3.Call = dummyClient.newCall(request)
                override fun connectTimeoutMillis(): Int = 1000
                override fun withConnectTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
                override fun readTimeoutMillis(): Int = 1000
                override fun withReadTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
                override fun writeTimeoutMillis(): Int = 1000
                override fun withWriteTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
            }
            interceptor.intercept(chain)
            return seenRequest
        }

        // 1. Exact HTTPS host media.evcs.vn -> injects default Referer
        val req1 = intercept(Request.Builder().url("https://media.evcs.vn/c.bni13294/01.webp").build())
        assertEquals("https://evcs.vn/", req1.header("Referer"))

        // 2. Case-insensitive HTTPS host MEDIA.EVCS.VN -> injects default Referer
        val req2 = intercept(Request.Builder().url("https://MEDIA.EVCS.VN/c.bni13294/02.webp").build())
        assertEquals("https://evcs.vn/", req2.header("Referer"))

        // 3. Explicit custom Referer on HTTPS media.evcs.vn -> preserved
        val req3 = intercept(
            Request.Builder()
                .url("https://media.evcs.vn/c.bni13294/03.webp")
                .header("Referer", "https://evcs.vn/custom-station.html")
                .build()
        )
        assertEquals("https://evcs.vn/custom-station.html", req3.header("Referer"))

        // 4. Plaintext HTTP and non-matching hosts -> no Referer leaked
        val nonMatchingUrls = listOf(
            "http://media.evcs.vn/c.bni13294/01.webp",
            "https://cpo-prod-s3.vinfastauto.com/img.webp",
            "https://evil-media.evcs.vn/img.webp",
            "https://media.evcs.vn.attacker.com/img.webp",
            "https://evcs.vn/img.webp"
        )
        for (url in nonMatchingUrls) {
            val recorded = intercept(Request.Builder().url(url).build())
            assertNull("Expected no Referer header for $url", recorded.header("Referer"))
        }
    }

    @Test
    fun `EvPlusApplication newImageLoader registers EvcsMediaRefererInterceptor with null OkHttp cache`() {
        val app = EvPlusApplication()
        val imageLoader = app.newImageLoader()
        assertNotNull(imageLoader)
        assertNotNull(imageLoader.diskCache)

        val candidates = listOf(
            "src/main/java/com/evcs/favorites/EvPlusApplication.kt",
            "app/src/main/java/com/evcs/favorites/EvPlusApplication.kt",
            "../app/src/main/java/com/evcs/favorites/EvPlusApplication.kt"
        )
        val appFile = candidates.map(::File).firstOrNull { it.exists() }
            ?: throw AssertionError("EvPlusApplication.kt not found")
        val source = appFile.readText()
        assertTrue(source.contains(".cache(null)"))
        assertTrue(source.contains(".addNetworkInterceptor(EvcsMediaRefererInterceptor())"))
        assertFalse(source.contains("AppOkHttpClientProvider.getSharedClient().newBuilder().addInterceptor"))
    }
}
