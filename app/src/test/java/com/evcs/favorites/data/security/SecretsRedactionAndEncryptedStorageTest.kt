package com.evcs.favorites.data.security

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.KeystoreAesGcmStorage
import com.evcs.favorites.data.auth.SecretCipher
import com.evcs.favorites.data.logging.AppDebugLogger
import com.evcs.favorites.data.logging.DebugLoggingInterceptor
import com.evcs.favorites.data.network.here.HereOAuthManager
import com.evcs.favorites.data.routing.RoutingPreferencesManager
import com.evcs.favorites.data.routing.RoutingSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.BufferedSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.crypto.AEADBadTagException

/**
 * Phase 02 Comprehensive Verification Test:
 * 1. Source hygiene: no hardcoded third-party secret literals or deprecated security-crypto dependency.
 * 2. HereOAuthManager short-circuits with 0 HTTP requests when credentials are blank.
 * 3. DebugLoggingInterceptor redacts query params, headers, and JSON fields, caps body reads, and skips isOneShot() bodies.
 * 4. KeystoreAesGcmStorage encrypts on disk and enforces fail-closed wipe on AEADBadTagException.
 * 5. RoutingPreferencesManager stores googleApiKey in secureStorage, migrates legacy plaintext, and deletes plaintext copy.
 */
class SecretsRedactionAndEncryptedStorageTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("evplus_sec_test").toFile()
        AppDebugLogger.isEnabled = true
        AppDebugLogger.clear()
    }

    @After
    fun tearDown() {
        AppDebugLogger.clear()
        tempDir.deleteRecursively()
    }

    private fun resolveProjectFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath)
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate project file: $relativePath from ${File(".").absolutePath}")
    }

    // =========================================================================
    // 1. Source Hygiene: Zero Hardcoded Secrets & No Deprecated security-crypto
    // =========================================================================

    @Test
    fun sourceFiles_containNoHardcodedThirdPartySecretsOrDeprecatedSecurityCrypto() {
        val forbiddenLiterals = listOf(
            "I3mrBi6aytR0q3P1o01O3HJIUU0P3YYdFzA9n1psJoht5ZOvn5FYE49pOalRGpk2vaplKyOM57LDwBkjtjts0X",
            "q26XVMcERlPYt5JghvY04zwUxpS0Pef0xwnB_c7DE-I",
            "jE5xt50qC7oIh1f32qMzA6hGznIU5mgH",
            "vinfast-here-secret",
            "eepe5dp9zpipl102"
        )

        val secretConsumerPaths = listOf(
            "app/src/main/java/com/evcs/favorites/data/crypto/EvcsHmacSigner.kt",
            "app/src/main/java/com/evcs/favorites/data/network/here/HereEvApiClient.kt",
            "app/src/main/java/com/evcs/favorites/data/network/here/HereOAuthManager.kt",
            "app/src/main/java/com/evcs/favorites/data/api/EvcsApiClient.kt",
            "app/src/main/java/com/evcs/favorites/data/routing/HereMatrixRoutingClient.kt"
        )

        for (path in secretConsumerPaths) {
            val content = resolveProjectFile(path).readText()
            for (literal in forbiddenLiterals) {
                assertFalse("Hardcoded secret literal found in $path", content.contains(literal))
            }
            assertTrue("$path must reference BuildConfig", content.contains("BuildConfig."))
        }

        val buildGradle = resolveProjectFile("app/build.gradle.kts").readText()
        assertFalse(
            "androidx.security:security-crypto must be removed from app/build.gradle.kts",
            buildGradle.contains("androidx.security:security-crypto")
        )
        assertTrue(buildGradle.contains("EVCS_HMAC_SECRET"))
        assertTrue(buildGradle.contains("HERE_EXTRACTED_API_KEY"))
        assertTrue(buildGradle.contains("EVCS_SEARCH_TOKEN"))
        assertTrue(buildGradle.contains("HERE_OAUTH_KEY_ID"))
        assertTrue(buildGradle.contains("HERE_OAUTH_KEY_SECRET"))

        val sessionManagerText = resolveProjectFile(
            "app/src/main/java/com/evcs/favorites/data/auth/SessionManager.kt"
        ).readText()
        assertFalse(
            "SessionManager must not import androidx.security.crypto",
            sessionManagerText.contains("androidx.security.crypto")
        )
        assertFalse(
            "SessionManager must not fall back to plaintext evcs_session_prefs",
            sessionManagerText.contains("evcs_session_prefs")
        )

        val routingModalText = resolveProjectFile(
            "app/src/main/java/com/evcs/favorites/ui/components/RoutingSettingsModal.kt"
        ).readText()
        assertTrue(
            "DebugLogViewerCard must be guarded by BuildConfig.DEBUG",
            routingModalText.contains("if (BuildConfig.DEBUG)")
        )
    }

    // =========================================================================
    // 2. HereOAuthManager Blank Credentials Short-Circuit
    // =========================================================================

    @Test
    fun hereOAuthManager_withBlankCredentials_returnsFailureWithZeroHttpRequests() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val manager = HereOAuthManager(
                accessKeyId = "",
                accessKeySecret = "   ",
                tokenUrl = server.url("/oauth2/token").toString()
            )

            val result = manager.getAccessToken()
            assertTrue("Expected failure when OAuth credentials are blank", result.isFailure)
            assertEquals(0, manager.networkRequestCount)
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    // =========================================================================
    // 3. DebugLoggingInterceptor Redaction & isOneShot() Guard
    // =========================================================================

    @Test
    fun debugLoggingInterceptor_redactsSecretsAndSkipsOneShotBody() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"uToken":"secret-utoken-999","status":"ok"}""")
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))

            val interceptor = DebugLoggingInterceptor(enabled = true)
            val client = OkHttpClient.Builder()
                .addInterceptor(interceptor)
                .build()

            val sensitiveBody = """{"csrf":"csrf-abc-123","otp":"654321","email":"driver@example.com","password":"pw","googleApiKey":"AIzaSySecretKey"}"""
                .toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url(server.url("/ev/stations.json?apiKey=my-here-key&t=my-evcs-token&ok=1"))
                .addHeader("Cookie", "evcs=secret_cookie; PHPSESSID=php123")
                .addHeader("Authorization", "Bearer top-secret-bearer")
                .addHeader("x-t", "xt-secret-val")
                .addHeader("X-Goog-Api-Key", "AIzaSyHeaderKey")
                .post(sensitiveBody)
                .build()

            client.newCall(request).execute().use { resp ->
                assertEquals(200, resp.code)
            }

            val logs = AppDebugLogger.getLogs()
            assertEquals(1, logs.size)
            val entry = logs.first()
            val combinedLog = listOfNotNull(
                entry.message,
                entry.endpointUrl,
                entry.requestSnippet,
                entry.responseSnippet
            ).joinToString("\n")

            assertTrue("apiKey must be redacted", combinedLog.contains("apiKey=[REDACTED]"))
            assertTrue("t param must be redacted", combinedLog.contains("t=[REDACTED]"))
            assertTrue("Cookie header must be redacted", combinedLog.contains("Cookie: [REDACTED]"))
            assertTrue("Authorization header must be redacted", combinedLog.contains("Authorization: [REDACTED]"))
            assertTrue("x-t header must be redacted", combinedLog.contains("x-t: [REDACTED]"))
            assertTrue("X-Goog-Api-Key header must be redacted", combinedLog.contains("X-Goog-Api-Key: [REDACTED]"))
            assertTrue("JSON fields must be redacted", combinedLog.contains("\"[REDACTED]\""))

            val leakedValues = listOf(
                "my-here-key",
                "my-evcs-token",
                "secret_cookie",
                "php123",
                "top-secret-bearer",
                "xt-secret-val",
                "AIzaSyHeaderKey",
                "csrf-abc-123",
                "654321",
                "driver@example.com",
                "AIzaSySecretKey",
                "secret-utoken-999"
            )
            for (secret in leakedValues) {
                assertFalse("Secret value '$secret' must NOT appear in logs", combinedLog.contains(secret))
            }

            // Verify isOneShot() body is skipped and transmitted intact to server
            var writeCount = 0
            val oneShotBody = object : RequestBody() {
                override fun contentType() = "text/plain".toMediaType()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) {
                    writeCount++
                    sink.writeUtf8("one-shot-payload")
                }
            }
            val oneShotRequest = Request.Builder()
                .url(server.url("/update"))
                .post(oneShotBody)
                .build()

            client.newCall(oneShotRequest).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            assertEquals("isOneShot() body must be written only once (for network)", 1, writeCount)
            server.takeRequest() // consume first
            val secondServerReq = server.takeRequest()
            assertEquals("one-shot-payload", secondServerReq.body.readUtf8())
            val oneShotLog = AppDebugLogger.getLogs().last()
            assertTrue(
                "One-shot body should be marked omitted",
                oneShotLog.requestSnippet?.contains("[one-shot body omitted]") == true
            )
        } finally {
            server.shutdown()
        }
    }

    // =========================================================================
    // 4. KeystoreAesGcmStorage Round-Trip & Fail-Closed AEADBadTagException
    // =========================================================================

    private class DeterministicXorCipher(private val xorMask: Byte = 0x5A) : SecretCipher {
        var throwBadTagOnDecrypt = false
        var keyDeletedCount = 0

        override fun encrypt(plaintext: ByteArray): ByteArray {
            return ByteArray(plaintext.size) { i -> (plaintext[i].toInt() xor xorMask.toInt()).toByte() }
        }

        override fun decrypt(ciphertextWithIv: ByteArray): ByteArray {
            if (throwBadTagOnDecrypt) {
                throw AEADBadTagException("Simulated tag mismatch")
            }
            return ByteArray(ciphertextWithIv.size) { i -> (ciphertextWithIv[i].toInt() xor xorMask.toInt()).toByte() }
        }

        override fun deleteKey() {
            keyDeletedCount++
        }
    }

    @Test
    fun keystoreAesGcmStorage_roundTripsEncryptedAndFailsClosedOnBadTag(): Unit = runBlocking {
        val dsFile = File(tempDir, "test_secure.preferences_pb")
        val cipher = DeterministicXorCipher()

        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore1 = PreferenceDataStoreFactory.create(
            scope = scope1,
            produceFile = { dsFile }
        )
        val storage1 = KeystoreAesGcmStorage(
            dataStore = dataStore1,
            cipher = cipher,
            ioScope = scope1
        )
        storage1.warmUp()
        storage1.putString("evcs", "cookie-secret-xyz")
        storage1.putString("csrf_token", "csrf-secret-987")
        storage1.awaitPendingWrites()
        scope1.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        scope1.coroutineContext[kotlinx.coroutines.Job]?.join()

        // Verify raw file on disk does not contain plaintext secret
        val diskBytes = dsFile.readBytes().decodeToString()
        assertFalse("Plaintext cookie must NOT be stored on disk", diskBytes.contains("cookie-secret-xyz"))
        assertFalse("Plaintext csrf must NOT be stored on disk", diskBytes.contains("csrf-secret-987"))

        // Verify second storage instance hydrates decrypted values on warmUp()
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore2 = PreferenceDataStoreFactory.create(
            scope = scope2,
            produceFile = { dsFile }
        )
        val storage2 = KeystoreAesGcmStorage(
            dataStore = dataStore2,
            cipher = cipher,
            ioScope = scope2
        )
        storage2.warmUp()
        assertEquals("cookie-secret-xyz", storage2.getString("evcs"))
        assertEquals("csrf-secret-987", storage2.getString("csrf_token"))
        scope2.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        scope2.coroutineContext[kotlinx.coroutines.Job]?.join()

        // Simulate AEADBadTagException on third instance -> strict fail-closed wipe
        cipher.throwBadTagOnDecrypt = true
        var corruptionResetCalled = false
        val scope3 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore3 = PreferenceDataStoreFactory.create(
            scope = scope3,
            produceFile = { dsFile }
        )
        val storage3 = KeystoreAesGcmStorage(
            dataStore = dataStore3,
            cipher = cipher,
            ioScope = scope3,
            onCorruptionReset = { corruptionResetCalled = true }
        )
        storage3.warmUp()

        assertTrue("onCorruptionReset must be invoked on AEADBadTagException", corruptionResetCalled)
        assertTrue("Cipher deleteKey must be called on corruption", cipher.keyDeletedCount >= 1)
        assertNull("Session cache must be wiped (fail-closed)", storage3.getString("evcs"))
        assertNull("Session cache must be wiped (fail-closed)", storage3.getString("csrf_token"))
        scope3.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        scope3.coroutineContext[kotlinx.coroutines.Job]?.join()
    }

    // =========================================================================
    // 5. RoutingPreferencesManager Google API Key Migration & Secure Isolation
    // =========================================================================

    @Test
    fun routingPreferencesManager_migratesPlaintextKeyAndStoresOnlyInSecureStorage() {
        val plainStorage = InMemorySessionStorage()
        val secureStorage = InMemorySessionStorage()

        // Seed legacy plaintext key in plainStorage
        plainStorage.putString(RoutingPreferencesManager.KEY_GOOGLE_API_KEY, "AIzaSyLegacyPlainKey")

        val manager = RoutingPreferencesManager(
            storage = plainStorage,
            secureStorage = secureStorage
        )

        // Migration should have moved key into secureStorage and removed from plainStorage
        assertEquals("AIzaSyLegacyPlainKey", manager.settings.value.googleApiKey)
        assertEquals("AIzaSyLegacyPlainKey", secureStorage.getString(RoutingPreferencesManager.KEY_GOOGLE_API_KEY))
        assertNull(
            "Legacy plaintext googleApiKey must be deleted after migration",
            plainStorage.getString(RoutingPreferencesManager.KEY_GOOGLE_API_KEY)
        )

        // Saving a new key must persist only to secureStorage
        manager.saveSettings(
            RoutingSettings(googleApiKey = "AIzaSyNewEncryptedKey")
        )
        assertEquals("AIzaSyNewEncryptedKey", secureStorage.getString(RoutingPreferencesManager.KEY_GOOGLE_API_KEY))
        assertNull(
            "Plaintext storage must never hold googleApiKey after saveSettings",
            plainStorage.getString(RoutingPreferencesManager.KEY_GOOGLE_API_KEY)
        )
    }
}
