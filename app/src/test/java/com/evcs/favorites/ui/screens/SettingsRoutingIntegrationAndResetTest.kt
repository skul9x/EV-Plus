package com.evcs.favorites.ui.screens

import android.location.Location
import androidx.compose.ui.unit.dp
import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.auth.AuthEngine
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.SessionManager
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.preferences.FocusModePreferences
import com.evcs.favorites.data.preferences.OrientationPreferences
import com.evcs.favorites.data.preferences.StartupOrientation
import com.evcs.favorites.data.repository.EvcsRepository
import com.evcs.favorites.data.repository.EvcsTelemetryRepository
import com.evcs.favorites.data.routing.GoogleRoutesClient
import com.evcs.favorites.data.routing.HereMatrixRoutingClient
import com.evcs.favorites.data.routing.MultiTierRoutingCoordinator
import com.evcs.favorites.data.routing.OsrmRoutingClient
import com.evcs.favorites.data.routing.RoutingEngineMode
import com.evcs.favorites.data.routing.RoutingEngineType
import com.evcs.favorites.data.routing.RoutingLiveStatus
import com.evcs.favorites.data.routing.RoutingPreferencesManager
import com.evcs.favorites.data.routing.RoutingSettings
import com.evcs.favorites.data.routing.ValhallaRoutingClient
import com.evcs.favorites.data.telemetry.EvcsTelemetryDataSource
import com.evcs.favorites.domain.location.LocationService
import com.evcs.favorites.domain.model.CustomFilterConfig
import com.evcs.favorites.domain.model.CustomFilterMode
import com.evcs.favorites.domain.model.QuickChipOption
import com.evcs.favorites.ui.components.SettingsDefaultsHelper
import com.evcs.favorites.ui.state.FavoritesUiState
import com.evcs.favorites.ui.viewmodel.FavoritesViewModel
import com.evcs.favorites.ui.viewmodel.NearbyViewModel
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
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

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsRoutingIntegrationAndResetTest {

    private val testDispatcher = Dispatchers.Unconfined
    private lateinit var mockServer: MockWebServer
    private lateinit var okHttpClient: OkHttpClient

    private val hereCalls = AtomicInteger(0)
    private val valhallaCalls = AtomicInteger(0)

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
          "sources_to_targets": [
            [
              { "distance": 1.85, "time": 240, "to_index": 0, "from_index": 0 }
            ]
          ]
        }
    """.trimIndent()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        hereCalls.set(0)
        valhallaCalls.set(0)
        mockServer = MockWebServer()
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/here") -> {
                        hereCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(hereSuccessJson)
                    }
                    path.startsWith("/valhalla") -> {
                        valhallaCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(valhallaSuccessJson)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        mockServer.start()
        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        mockServer.shutdown()
        Dispatchers.resetMain()
    }

    private suspend fun awaitUntil(timeoutMs: Long = 3000L, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) {
                delay(15L)
            }
        }
    }

    private fun createCoordinator(): MultiTierRoutingCoordinator {
        return MultiTierRoutingCoordinator(
            googleClient = GoogleRoutesClient(
                okHttpClient = okHttpClient,
                baseUrl = mockServer.url("/google/").toString()
            ),
            osrmClient = OsrmRoutingClient(
                okHttpClient = okHttpClient,
                defaultBaseUrl = mockServer.url("/osrm/").toString()
            ),
            hereClient = HereMatrixRoutingClient(
                oauthManager = null,
                apiKey = "test-here-key",
                okHttpClient = okHttpClient,
                baseUrl = mockServer.url("/here/v8/matrix").toString()
            ),
            valhallaClient = ValhallaRoutingClient(
                okHttpClient = okHttpClient,
                defaultBaseUrl = mockServer.url("/valhalla/").toString()
            ),
            ioDispatcher = testDispatcher
        )
    }

    private fun sampleStation(id: String = "C.HNI0001"): Station {
        return Station(
            id = id,
            name = "VinFast Royal City",
            address = "72A Nguyen Trai",
            latitude = 21.0031,
            longitude = 105.8154,
            summary = "24/7",
            connectors = "60kW",
            evse = "VinFast",
            depotStatus = "Normal",
            powers = listOf(PowerPort(60_000L, "60kW", availablePlugs = 2, totalPlugs = 4)),
            totalPlugs = 4,
            isPublic = true
        )
    }

    private class FakeLocationService(private val lat: Double, private val lon: Double) : LocationService() {
        override fun hasLocationPermission(): Boolean = true
        override suspend fun getFreshLocation(): Location {
            return object : Location("gps") {
                override fun getLatitude(): Double = lat
                override fun getLongitude(): Double = lon
            }
        }
    }

    private class FakeEvcsRepository(
        sessionManager: SessionManager,
        storage: InMemorySessionStorage,
        private val stationsToReturn: List<Station>
    ) : EvcsRepository(
        apiClient = EvcsApiClient(sessionManager),
        cacheStorage = storage,
        ioDispatcher = Dispatchers.Unconfined
    ) {
        override suspend fun searchNearbyVinFast(lat: Double, lon: Double): Result<List<Station>> =
            Result.success(stationsToReturn)

        override suspend fun getFavorites(
            userLat: Double?,
            userLon: Double?,
            autoResolveUnknownCoordinates: Boolean,
            forceRefresh: Boolean
        ): Result<List<Station>> = Result.success(stationsToReturn)
    }

    // 1. SettingsCategory.entries 5-item order, titles, subtitles, and 56.dp automotive touch target contract
    @Test
    fun testSettingsCategoryFiveItemOrderAndAutomotiveContract() {
        val categories = SettingsCategory.entries
        assertEquals(5, categories.size)
        assertEquals(
            listOf(
                SettingsCategory.DISPLAY,
                SettingsCategory.VOICE,
                SettingsCategory.FILTER,
                SettingsCategory.ROUTING,
                SettingsCategory.ABOUT
            ),
            categories
        )
        assertEquals("Quãng đường & Dẫn đường", SettingsCategory.ROUTING.title)
        assertEquals("Nguồn định tuyến & thứ tự dự phòng", SettingsCategory.ROUTING.subtitle)
        assertEquals(260.dp, SettingsScreenDefaults.SIDEBAR_WIDTH_DP)
        assertEquals(56.dp, SettingsScreenDefaults.MIN_TOUCH_TARGET_DP)
    }

    // 2. End-to-end NearbyViewModel + Coordinator cache invalidation & fallbackOrder change
    @Test
    fun testNearbyViewModelRoutingOrderChangeInvalidatesCacheAndUpdatesLiveStatus() = runBlocking {
        val storage = InMemorySessionStorage()
        val sessionManager = SessionManager(storage)
        val prefsManager = RoutingPreferencesManager(storage = storage, ioDispatcher = Dispatchers.IO)
        val coordinator = createCoordinator()
        val station = sampleStation()
        val repo = FakeEvcsRepository(sessionManager, storage, listOf(station))
        val locationService = FakeLocationService(21.0285, 105.8542)

        val viewModel = NearbyViewModel(
            repository = repo,
            locationService = locationService,
            routingCoordinator = coordinator,
            routingPreferencesManager = prefsManager,
            sessionManager = sessionManager,
            dispatcher = Dispatchers.Default,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default
        )

        viewModel.scanNearbyStations().join()
        awaitUntil {
            val st = coordinator.liveStatus.value
            st is RoutingLiveStatus.Active && viewModel.uiState.value.top10DisplayStations.firstOrNull()?.drivingMetrics != null
        }

        val initialLive = coordinator.liveStatus.value
        assertTrue("Initial liveStatus must be Active, was $initialLive", initialLive is RoutingLiveStatus.Active)
        assertEquals(RoutingEngineType.HERE, (initialLive as RoutingLiveStatus.Active).engineUsed)
        assertEquals(1, hereCalls.get())
        assertEquals(0, valhallaCalls.get())

        // Update fallbackOrder to VALHALLA -> HERE -> OSRM -> GOOGLE via RoutingPreferencesManager
        prefsManager.saveSettings(
            prefsManager.settings.value.copy(
                fallbackOrder = listOf(
                    RoutingEngineType.VALHALLA,
                    RoutingEngineType.HERE,
                    RoutingEngineType.OSRM,
                    RoutingEngineType.GOOGLE
                )
            )
        )
        awaitUntil {
            viewModel.uiState.value.top10DisplayStations.firstOrNull()?.drivingMetrics?.engineUsed == RoutingEngineType.VALHALLA
        }

        val updatedLive = coordinator.liveStatus.value
        assertTrue("Updated liveStatus must be Active, was $updatedLive", updatedLive is RoutingLiveStatus.Active)
        assertEquals(RoutingEngineType.VALHALLA, (updatedLive as RoutingLiveStatus.Active).engineUsed)
        assertFalse(updatedLive.fromCache)
        assertEquals(1, valhallaCalls.get())
        assertEquals(
            RoutingEngineType.VALHALLA,
            viewModel.uiState.value.top10DisplayStations.first().drivingMetrics?.engineUsed
        )
    }

    // 3. FavoritesViewModel settings change reaction test without self-cancellation
    @Test
    fun testFavoritesViewModelReactsToRoutingPreferencesChangesWithoutSelfCancellation() = runBlocking {
        val storage = InMemorySessionStorage()
        val sessionManager = SessionManager(storage)
        sessionManager.saveAuthCookie("auth-cookie-1")
        sessionManager.saveSession("php-sess-1", "csrf-1")
        val prefsManager = RoutingPreferencesManager(storage = storage, ioDispatcher = Dispatchers.IO)
        val coordinator = createCoordinator()
        val station = sampleStation()
        val repo = FakeEvcsRepository(sessionManager, storage, listOf(station))
        val authEngine = AuthEngine(sessionManager = sessionManager)
        val telemetryRepo = EvcsTelemetryRepository(
            dataSource = EvcsTelemetryDataSource(sessionManager = sessionManager, client = okHttpClient),
            ioDispatcher = Dispatchers.IO
        )

        val viewModel = FavoritesViewModel(
            repository = repo,
            authEngine = authEngine,
            dispatcher = Dispatchers.Default,
            routingCoordinator = coordinator,
            telemetryRepository = telemetryRepo,
            routingPreferencesManager = prefsManager,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default
        )

        awaitUntil { viewModel.uiState.value is FavoritesUiState.Success }
        viewModel.updateUserLocation(21.0285, 105.8542).join()
        awaitUntil {
            val state = viewModel.uiState.value as? FavoritesUiState.Success
            state?.stations?.firstOrNull()?.drivingMetrics?.engineUsed == RoutingEngineType.HERE
        }

        val firstMetrics = (viewModel.uiState.value as FavoritesUiState.Success).stations.first().drivingMetrics
        assertEquals(RoutingEngineType.HERE, firstMetrics?.engineUsed)
        assertEquals(1, hereCalls.get())

        // Mutate preferences directly (as SettingsScreen does)
        prefsManager.saveSettings(
            prefsManager.settings.value.copy(
                fallbackOrder = listOf(
                    RoutingEngineType.VALHALLA,
                    RoutingEngineType.HERE,
                    RoutingEngineType.OSRM,
                    RoutingEngineType.GOOGLE
                )
            )
        )
        awaitUntil {
            val state = viewModel.uiState.value as? FavoritesUiState.Success
            state?.stations?.firstOrNull()?.drivingMetrics?.engineUsed == RoutingEngineType.VALHALLA
        }

        val secondMetrics = (viewModel.uiState.value as FavoritesUiState.Success).stations.first().drivingMetrics
        assertEquals(RoutingEngineType.VALHALLA, secondMetrics?.engineUsed)
        assertEquals(1, valhallaCalls.get())

        // Mutate a second time to verify the collector coroutine did NOT self-cancel
        prefsManager.saveSettings(
            prefsManager.settings.value.copy(preferredEngine = RoutingEngineMode.HERE_ONLY)
        )
        awaitUntil {
            val state = viewModel.uiState.value as? FavoritesUiState.Success
            state?.stations?.firstOrNull()?.drivingMetrics?.engineUsed == RoutingEngineType.HERE &&
                hereCalls.get() >= 2
        }

        val thirdMetrics = (viewModel.uiState.value as FavoritesUiState.Success).stations.first().drivingMetrics
        assertEquals(RoutingEngineType.HERE, thirdMetrics?.engineUsed)
        assertEquals(2, hereCalls.get())
    }

    // 4. SettingsDefaultsHelper.resetToDefaults resets all categories including routing
    @Test
    fun testSettingsDefaultsHelperResetRestoresRoutingAndAllCategories() {
        val storage = InMemorySessionStorage()
        val orientationPrefs = OrientationPreferences(storage)
        val focusPrefs = FocusModePreferences(storage)
        val routingPrefs = RoutingPreferencesManager(storage = storage, ioDispatcher = testDispatcher)

        orientationPrefs.setStartupOrientation(StartupOrientation.LANDSCAPE)
        focusPrefs.setVoiceAlertEnabled(false)
        routingPrefs.saveSettings(
            RoutingSettings(
                preferredEngine = RoutingEngineMode.GOOGLE_ONLY,
                fallbackOrder = listOf(
                    RoutingEngineType.GOOGLE,
                    RoutingEngineType.OSRM,
                    RoutingEngineType.VALHALLA,
                    RoutingEngineType.HERE
                ),
                autoFallbackEnabled = false,
                googleApiKey = "AIzaTestKey1234567890",
                customOsrmServerUrl = "https://osrm.custom.vn"
            )
        )

        var savedFilter: CustomFilterConfig? = CustomFilterConfig(
            mode = CustomFilterMode.CUSTOM_RANGE,
            minKw = 60,
            maxKw = 250
        )
        var resetRoutingInvoked = false
        var autoSaveInvoked = false

        SettingsDefaultsHelper.resetToDefaults(
            orientationPrefs = orientationPrefs,
            focusPrefs = focusPrefs,
            onSaveCustomFilter = { savedFilter = it },
            onAutoSaveTriggered = { autoSaveInvoked = true },
            routingPrefs = routingPrefs,
            onResetRouting = { resetRoutingInvoked = true }
        )

        assertEquals(StartupOrientation.SYSTEM, orientationPrefs.getStartupOrientation())
        assertTrue(focusPrefs.isVoiceAlertEnabled())
        assertEquals(CustomFilterMode.QUICK_CHIP, savedFilter?.mode)
        assertEquals(QuickChipOption.ALL, savedFilter?.quickChip)
        assertEquals(RoutingEngineMode.AUTO, routingPrefs.settings.value.preferredEngine)
        assertEquals(RoutingSettings.DEFAULT_FALLBACK_ORDER, routingPrefs.settings.value.fallbackOrder)
        assertTrue(routingPrefs.settings.value.autoFallbackEnabled)
        assertEquals("", routingPrefs.settings.value.googleApiKey)
        assertNull(routingPrefs.settings.value.customOsrmServerUrl)
        assertTrue(resetRoutingInvoked)
        assertTrue(autoSaveInvoked)
    }

    // 5. Source-level integration assertions on SettingsScreen.kt and MainActivity.kt
    @Test
    fun testSourceLevelIntegrationAnchorsAndDiWiring() {
        val rootDir = File(".").canonicalFile
        val baseDir = if (File(rootDir, "app").exists()) File(rootDir, "app") else rootDir

        val settingsCode = File(baseDir, "src/main/java/com/evcs/favorites/ui/screens/SettingsScreen.kt").readText()
        assertTrue(settingsCode.contains("collectAsStateWithLifecycle()"))
        assertTrue(settingsCode.contains("DisposableEffect(Unit)"))
        assertTrue(settingsCode.contains("probeJob?.cancel()"))
        assertTrue(settingsCode.contains("SettingsCategory.ROUTING ->"))
        assertTrue(settingsCode.contains("RoutingLiveStatusCard("))
        assertTrue(settingsCode.contains("RoutingModeAndFallbackCard("))
        assertTrue(settingsCode.contains("RoutingAdvancedConfigCard("))
        assertFalse(settingsCode.contains("ModalBottomSheet("))
        assertFalse(settingsCode.contains("0.54f"))
        assertFalse(settingsCode.contains("DebugLogViewerCard"))

        val mainActivityCode = File(baseDir, "src/main/java/com/evcs/favorites/MainActivity.kt").readText()
        assertTrue(mainActivityCode.contains("routingCoordinator: MultiTierRoutingCoordinator? = null"))
        assertTrue(mainActivityCode.contains("routingCoordinator = appContainer.multiTierRoutingCoordinator"))
        assertTrue(mainActivityCode.contains("routingPreferencesManager = effectiveRoutingPrefs"))
        assertTrue(mainActivityCode.contains("routingCoordinator = routingCoordinator"))
        assertTrue(mainActivityCode.contains("onRoutingSettingsChanged = { updated ->"))
        assertTrue(mainActivityCode.contains("effectiveRoutingPrefs.saveSettings(updated)"))
        assertTrue(mainActivityCode.contains("routingCoordinator?.clearRoutingCache()"))
        assertTrue(mainActivityCode.contains("onValidateGoogleApiKey ="))
        assertTrue(mainActivityCode.contains("probeOriginProvider ="))
    }
}
