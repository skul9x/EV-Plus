package com.evcs.favorites.data.routing

import com.evcs.favorites.data.auth.InMemorySessionStorage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Single comprehensive verification test for Phase 01:
 * Routing Settings Model & Fallback Order Persistence.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoutingFallbackOrderPersistenceTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    // =========================================================================
    // 1. Default RoutingSettings, Backward Compatibility & Engine Metadata
    // =========================================================================

    @Test
    fun defaultRoutingSettings_andMetadata_matchSpecification() {
        val expectedDefaultOrder = listOf(
            RoutingEngineType.HERE,
            RoutingEngineType.VALHALLA,
            RoutingEngineType.OSRM,
            RoutingEngineType.GOOGLE
        )
        assertEquals(expectedDefaultOrder, RoutingSettings.DEFAULT_FALLBACK_ORDER)

        val defaults = RoutingSettings()
        assertEquals("", defaults.googleApiKey)
        assertEquals(RoutingEngineMode.AUTO, defaults.preferredEngine)
        assertTrue(defaults.autoFallbackEnabled)
        assertNull(defaults.customOsrmServerUrl)
        assertEquals(expectedDefaultOrder, defaults.fallbackOrder)

        // Backward-compatible 1/2/3/4-arg constructor calls still compile and default fallbackOrder
        val oneArg = RoutingSettings(googleApiKey = "AIzaTest")
        val twoArgs = RoutingSettings("AIzaTest", RoutingEngineMode.HERE_ONLY)
        val fourArgs = RoutingSettings("AIzaTest", RoutingEngineMode.OSRM_ONLY, false, "https://osrm.local")
        assertEquals(expectedDefaultOrder, oneArg.fallbackOrder)
        assertEquals(expectedDefaultOrder, twoArgs.fallbackOrder)
        assertEquals(expectedDefaultOrder, fourArgs.fallbackOrder)

        // Metadata mapping covers all 5 engines
        val hereMeta = RoutingEngineMetadata.getDisplayInfo(RoutingEngineType.HERE)
        assertEquals("HERE Matrix v8", hereMeta.title)
        assertTrue(hereMeta.subtitle.isNotBlank())

        val valhallaMeta = RoutingEngineMetadata.getDisplayInfo(RoutingEngineType.VALHALLA)
        assertEquals("Valhalla OSM", valhallaMeta.title)

        val osrmMeta = RoutingEngineMetadata.getDisplayInfo(RoutingEngineType.OSRM)
        assertEquals("OSRM", osrmMeta.title)

        val googleMeta = RoutingEngineMetadata.getDisplayInfo(RoutingEngineType.GOOGLE)
        assertEquals("Google Routes v2", googleMeta.title)

        val haversineMeta = RoutingEngineMetadata.getDisplayInfo(RoutingEngineType.HAVERSINE)
        assertEquals("Haversine", haversineMeta.title)
    }

    // =========================================================================
    // 2. normalizeFallbackOrder Edge Cases
    // =========================================================================

    @Test
    fun normalizeFallbackOrder_handlesNullEmptyPartialDuplicatesAndHaversine() {
        assertEquals(
            RoutingSettings.DEFAULT_FALLBACK_ORDER,
            RoutingSettings.normalizeFallbackOrder(null)
        )
        assertEquals(
            RoutingSettings.DEFAULT_FALLBACK_ORDER,
            RoutingSettings.normalizeFallbackOrder(emptyList())
        )
        assertEquals(
            listOf(
                RoutingEngineType.OSRM,
                RoutingEngineType.HERE,
                RoutingEngineType.VALHALLA,
                RoutingEngineType.GOOGLE
            ),
            RoutingSettings.normalizeFallbackOrder(listOf(RoutingEngineType.OSRM))
        )
        assertEquals(
            listOf(
                RoutingEngineType.GOOGLE,
                RoutingEngineType.VALHALLA,
                RoutingEngineType.HERE,
                RoutingEngineType.OSRM
            ),
            RoutingSettings.normalizeFallbackOrder(
                listOf(
                    RoutingEngineType.GOOGLE,
                    RoutingEngineType.GOOGLE,
                    RoutingEngineType.VALHALLA
                )
            )
        )
        assertEquals(
            listOf(
                RoutingEngineType.OSRM,
                RoutingEngineType.HERE,
                RoutingEngineType.VALHALLA,
                RoutingEngineType.GOOGLE
            ),
            RoutingSettings.normalizeFallbackOrder(
                listOf(RoutingEngineType.HAVERSINE, RoutingEngineType.OSRM, RoutingEngineType.HAVERSINE)
            )
        )
    }

    // =========================================================================
    // 3. moveEngine Boundary Tests & Manager moveFallbackEngine
    // =========================================================================

    @Test
    fun moveEngine_handlesBoundariesMiddleSwapsAndNoOps() {
        val initial = RoutingSettings.DEFAULT_FALLBACK_ORDER // [HERE, VALHALLA, OSRM, GOOGLE]

        // Index 0 up -> no-op
        assertEquals(initial, RoutingSettings.moveEngine(initial, RoutingEngineType.HERE, -1))
        // Last index down -> no-op
        assertEquals(initial, RoutingSettings.moveEngine(initial, RoutingEngineType.GOOGLE, +1))
        // Delta 0 -> no-op
        assertEquals(initial, RoutingSettings.moveEngine(initial, RoutingEngineType.VALHALLA, 0))
        // HAVERSINE (stripped/absent) -> unchanged normalized list
        assertEquals(initial, RoutingSettings.moveEngine(initial, RoutingEngineType.HAVERSINE, -1))

        // Swap middle element up: VALHALLA (-1) -> [VALHALLA, HERE, OSRM, GOOGLE]
        val movedUp = RoutingSettings.moveEngine(initial, RoutingEngineType.VALHALLA, -1)
        assertEquals(
            listOf(
                RoutingEngineType.VALHALLA,
                RoutingEngineType.HERE,
                RoutingEngineType.OSRM,
                RoutingEngineType.GOOGLE
            ),
            movedUp
        )

        // Swap middle element down: HERE (+1) -> [VALHALLA, OSRM, HERE, GOOGLE]
        val movedDown = RoutingSettings.moveEngine(movedUp, RoutingEngineType.HERE, +1)
        assertEquals(
            listOf(
                RoutingEngineType.VALHALLA,
                RoutingEngineType.OSRM,
                RoutingEngineType.HERE,
                RoutingEngineType.GOOGLE
            ),
            movedDown
        )
    }

    @Test
    fun manager_moveFallbackEngine_persistsAndEmitsReorderedList() = runTest(testDispatcher) {
        val plain = InMemorySessionStorage()
        val secure = InMemorySessionStorage()
        val manager = RoutingPreferencesManager(
            storage = plain,
            ioDispatcher = testDispatcher,
            secureStorage = secure
        )

        manager.moveFallbackEngine(RoutingEngineType.OSRM, -1)
        val afterUp = manager.settings.first().fallbackOrder
        assertEquals(
            listOf(
                RoutingEngineType.HERE,
                RoutingEngineType.OSRM,
                RoutingEngineType.VALHALLA,
                RoutingEngineType.GOOGLE
            ),
            afterUp
        )
        assertEquals("HERE,OSRM,VALHALLA,GOOGLE", plain.getString(RoutingPreferencesManager.KEY_FALLBACK_ORDER))

        // Boundary no-op does not corrupt persisted value
        manager.moveFallbackEngine(RoutingEngineType.HERE, -1)
        assertEquals(afterUp, manager.settings.first().fallbackOrder)
    }

    // =========================================================================
    // 4. validateCustomOsrmUrl Validation Tests
    // =========================================================================

    @Test
    fun validateCustomOsrmUrl_acceptsValidHttpAndBlank_rejectsInvalidSchemesAndHosts() {
        val nullResult = RoutingSettings.validateCustomOsrmUrl(null)
        assertTrue(nullResult.isValid)
        assertNull(nullResult.normalizedUrl)
        assertNull(nullResult.errorMessage)

        val blankResult = RoutingSettings.validateCustomOsrmUrl("   \t ")
        assertTrue(blankResult.isValid)
        assertNull(blankResult.normalizedUrl)

        val httpTrimmed = RoutingSettings.validateCustomOsrmUrl("  http://localhost:5000/table  ")
        assertTrue(httpTrimmed.isValid)
        assertEquals("http://localhost:5000/table", httpTrimmed.normalizedUrl)

        val httpsTrimmed = RoutingSettings.validateCustomOsrmUrl("https://osrm.evplus.vn")
        assertTrue(httpsTrimmed.isValid)
        assertEquals("https://osrm.evplus.vn", httpsTrimmed.normalizedUrl)

        val ftpRejected = RoutingSettings.validateCustomOsrmUrl("ftp://osrm.evplus.vn")
        assertFalse(ftpRejected.isValid)
        assertNotNull(ftpRejected.errorMessage)

        val missingScheme = RoutingSettings.validateCustomOsrmUrl("osrm.evplus.vn:5000")
        assertFalse(missingScheme.isValid)
        assertNotNull(missingScheme.errorMessage)

        val emptyHost = RoutingSettings.validateCustomOsrmUrl("http:///table")
        assertFalse(emptyHost.isValid)
        assertNotNull(emptyHost.errorMessage)

        val malformed = RoutingSettings.validateCustomOsrmUrl("https://my osrm host")
        assertFalse(malformed.isValid)
        assertNotNull(malformed.errorMessage)
    }

    // =========================================================================
    // 5. Round-Trip Persistence, Legacy Migration & Corrupt Recovery
    // =========================================================================

    @Test
    fun preferencesManager_roundTripCorruptRecoveryAndSecureIsolation() = runTest(testDispatcher) {
        val plain = InMemorySessionStorage()
        val secure = InMemorySessionStorage()

        // Legacy install without KEY_FALLBACK_ORDER migrates seamlessly to DEFAULT_FALLBACK_ORDER
        plain.putString(RoutingPreferencesManager.KEY_PREFERRED_ENGINE, "OSRM_ONLY")
        plain.putString(RoutingPreferencesManager.KEY_AUTO_FALLBACK, "false")
        val legacyManager = RoutingPreferencesManager(
            storage = plain,
            ioDispatcher = testDispatcher,
            secureStorage = secure
        )
        assertEquals(RoutingEngineMode.OSRM_ONLY, legacyManager.settings.value.preferredEngine)
        assertFalse(legacyManager.settings.value.autoFallbackEnabled)
        assertEquals(RoutingSettings.DEFAULT_FALLBACK_ORDER, legacyManager.settings.value.fallbackOrder)

        // Update fallback order & custom OSRM URL & Google API key
        val customOrder = listOf(
            RoutingEngineType.GOOGLE,
            RoutingEngineType.OSRM,
            RoutingEngineType.HERE,
            RoutingEngineType.VALHALLA
        )
        legacyManager.updateFallbackOrder(customOrder)
        legacyManager.updateCustomOsrmServerUrl("  https://custom.osrm.vn  ")
        legacyManager.updateGoogleApiKey("  AIzaSySecureKey123  ")

        assertEquals("GOOGLE,OSRM,HERE,VALHALLA", plain.getString(RoutingPreferencesManager.KEY_FALLBACK_ORDER))
        assertEquals("https://custom.osrm.vn", plain.getString(RoutingPreferencesManager.KEY_CUSTOM_OSRM_URL))
        assertEquals("AIzaSySecureKey123", secure.getString(RoutingPreferencesManager.KEY_GOOGLE_API_KEY))
        assertNull(plain.getString(RoutingPreferencesManager.KEY_GOOGLE_API_KEY))

        // Reload in fresh manager instance
        val reloadedManager = RoutingPreferencesManager(
            storage = plain,
            ioDispatcher = testDispatcher,
            secureStorage = secure
        )
        assertEquals(customOrder, reloadedManager.settings.value.fallbackOrder)
        assertEquals("https://custom.osrm.vn", reloadedManager.settings.value.customOsrmServerUrl)
        assertEquals("AIzaSySecureKey123", reloadedManager.settings.value.googleApiKey)

        // Blank custom OSRM URL clears storage key
        reloadedManager.updateCustomOsrmServerUrl("   ")
        assertNull(plain.getString(RoutingPreferencesManager.KEY_CUSTOM_OSRM_URL))
        assertNull(reloadedManager.settings.first().customOsrmServerUrl)

        // Corrupt KEY_FALLBACK_ORDER recovery
        plain.putString(RoutingPreferencesManager.KEY_FALLBACK_ORDER, "FOO,VALHALLA,HAVERSINE,BAR")
        val recoveredManager = RoutingPreferencesManager(
            storage = plain,
            ioDispatcher = testDispatcher,
            secureStorage = secure
        )
        assertEquals(
            listOf(
                RoutingEngineType.VALHALLA,
                RoutingEngineType.HERE,
                RoutingEngineType.OSRM,
                RoutingEngineType.GOOGLE
            ),
            recoveredManager.settings.value.fallbackOrder
        )
    }

    // =========================================================================
    // 6. resetToDefaults() Verification
    // =========================================================================

    @Test
    fun resetToDefaults_clearsAllOverridesAndSecretKeyAndEmitsDefaults() = runTest(testDispatcher) {
        val plain = InMemorySessionStorage()
        val secure = InMemorySessionStorage()
        val manager = RoutingPreferencesManager(
            storage = plain,
            ioDispatcher = testDispatcher,
            secureStorage = secure
        )

        manager.saveSettings(
            RoutingSettings(
                googleApiKey = "AIzaSyCustomKey",
                preferredEngine = RoutingEngineMode.GOOGLE_ONLY,
                autoFallbackEnabled = false,
                customOsrmServerUrl = "https://custom.osrm.vn",
                fallbackOrder = listOf(
                    RoutingEngineType.GOOGLE,
                    RoutingEngineType.OSRM,
                    RoutingEngineType.VALHALLA,
                    RoutingEngineType.HERE
                )
            )
        )

        manager.resetToDefaults()

        val reset = manager.settings.first()
        assertEquals("", reset.googleApiKey)
        assertEquals(RoutingEngineMode.AUTO, reset.preferredEngine)
        assertTrue(reset.autoFallbackEnabled)
        assertNull(reset.customOsrmServerUrl)
        assertEquals(RoutingSettings.DEFAULT_FALLBACK_ORDER, reset.fallbackOrder)

        assertNull(secure.getString(RoutingPreferencesManager.KEY_GOOGLE_API_KEY))
        assertNull(plain.getString(RoutingPreferencesManager.KEY_GOOGLE_API_KEY))
        assertNull(plain.getString(RoutingPreferencesManager.KEY_CUSTOM_OSRM_URL))
        assertEquals("AUTO", plain.getString(RoutingPreferencesManager.KEY_PREFERRED_ENGINE))
        assertEquals("true", plain.getString(RoutingPreferencesManager.KEY_AUTO_FALLBACK))
        assertEquals("HERE,VALHALLA,OSRM,GOOGLE", plain.getString(RoutingPreferencesManager.KEY_FALLBACK_ORDER))
    }
}
