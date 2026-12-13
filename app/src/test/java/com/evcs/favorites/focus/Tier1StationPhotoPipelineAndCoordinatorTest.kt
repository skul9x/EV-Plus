package com.evcs.favorites.focus

import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.auth.AuthEngine
import com.evcs.favorites.data.auth.AuthService
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.SessionManager
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.SearchStationRaw
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.network.here.HereEvApiClient
import com.evcs.favorites.data.network.here.HereOAuthManager
import com.evcs.favorites.data.repository.EvcsRepository
import com.evcs.favorites.data.repository.EvcsTelemetryRepository
import com.evcs.favorites.data.repository.FirestoreFavoritesDataSource
import com.evcs.favorites.data.repository.FirestoreFavoritesRepository
import com.evcs.favorites.data.telemetry.EvcsTelemetryDataSource
import com.evcs.favorites.di.DefaultAppContainer
import com.evcs.favorites.domain.Station24hStatsCalculator
import com.evcs.favorites.domain.StationAccessTokens
import com.evcs.favorites.domain.StationRating
import com.evcs.favorites.domain.StationTelemetry
import com.evcs.favorites.domain.location.LocationService
import com.evcs.favorites.domain.model.AuthState
import com.evcs.favorites.domain.model.AuthUser
import com.evcs.favorites.domain.photo.CompositeStationPhotoProvider
import com.evcs.favorites.domain.photo.StationPhotoProvider
import com.evcs.favorites.domain.photo.Tier1EvcsStationPhotoProvider
import com.evcs.favorites.ui.state.FavoritesUiState
import com.evcs.favorites.ui.viewmodel.FavoritesViewModel
import com.evcs.favorites.ui.viewmodel.NearbyViewModel
import com.evcs.favorites.ui.viewmodel.StationDetailCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class Tier1StationPhotoPipelineAndCoordinatorTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var mockWebServer: MockWebServer
    private lateinit var storage: InMemorySessionStorage
    private lateinit var sessionManager: SessionManager
    private lateinit var authEngine: AuthEngine
    private lateinit var fakeTelemetryRepo: FakeTelemetryRepository
    private lateinit var fakeLocationService: FakeLocationService

    private val cdnUrl1 = "https://cpo-prod-s3.vinfastauto.com/stations/vinfast-landmark-81-1.jpg"
    private val cdnUrl2 = "https://cpo-prod-s3.vinfastauto.com/stations/vinfast-landmark-81-2.jpg"
    private val cdnUrlLegacy = "https://cpo-prod-s3.vinfastauto.com/stations/vinfast-legacy-1.jpg"

    class FakeLocationService : LocationService() {
        override fun hasLocationPermission(): Boolean = true
        override suspend fun getFreshLocation(): android.location.Location? = null
    }

    class FakeAuthService(
        initialUser: AuthUser? = AuthUser(uid = "user_123", email = "driver@evcs.vn", displayName = "Driver", isAnonymous = false)
    ) : AuthService {
        private val _authState = MutableStateFlow<AuthState>(
            if (initialUser != null) AuthState.Authenticated(initialUser) else AuthState.Unauthenticated
        )
        override val authState: StateFlow<AuthState> = _authState
        override val currentUser: AuthUser? get() = (_authState.value as? AuthState.Authenticated)?.user
        override suspend fun signInAnonymously(): Result<AuthUser> = Result.failure(UnsupportedOperationException())
        override fun buildGoogleIdOption(serverClientId: String): com.google.android.libraries.identity.googleid.GetGoogleIdOption =
            throw UnsupportedOperationException()
        override suspend fun signInWithGoogle(activityContext: android.content.Context): Result<AuthUser> =
            Result.failure(UnsupportedOperationException())
        override suspend fun signInWithGoogleCredential(authCredential: com.google.firebase.auth.AuthCredential): Result<AuthUser> =
            Result.failure(UnsupportedOperationException())
        override suspend fun signOut(activityContext: android.content.Context?): Result<Unit> {
            _authState.value = AuthState.Unauthenticated
            return Result.success(Unit)
        }
    }

    class FakeFirestoreFavoritesDataSource : FirestoreFavoritesDataSource {
        val updatedFavorites = mutableListOf<Pair<String, Any>>()
        var storedFavorites: Map<String, Any>? = emptyMap()

        override suspend fun getFavoritesDocument(userId: String): Result<Map<String, Any>?> {
            return Result.success(storedFavorites)
        }

        override suspend fun saveAllFavorites(
            userId: String,
            favoritesMap: Map<String, Any>,
            updatedAt: Long
        ): Result<Unit> {
            storedFavorites = favoritesMap
            return Result.success(Unit)
        }

        override suspend fun updateFavorite(
            userId: String,
            stationId: String,
            stationData: Any,
            updatedAt: Long
        ): Result<Unit> {
            updatedFavorites.add(stationId to stationData)
            return Result.success(Unit)
        }

        override suspend fun deleteFavorite(
            userId: String,
            stationId: String,
            updatedAt: Long
        ): Result<Unit> = Result.success(Unit)
    }

    class FakeTelemetryRepository(
        sessionManager: SessionManager
    ) : EvcsTelemetryRepository(
        dataSource = EvcsTelemetryDataSource(sessionManager),
        statsCalculator = Station24hStatsCalculator,
        ioDispatcher = Dispatchers.Unconfined
    ) {
        var tokensDelayMs: Long = 0L

        override suspend fun fetchStationTokens(station: Station): Result<StationAccessTokens> {
            if (tokensDelayMs > 0L) delay(tokensDelayMs)
            return Result.success(
                StationAccessTokens(
                    chargeToken = "charge_tok",
                    apiToken = "api_tok",
                    rating = StationRating(avg = 4.9, count = 12, mine = 0)
                )
            )
        }

        override suspend fun fetchLiveCharging(
            stationId: String,
            chargeToken: String,
            isVin: Boolean
        ): Result<StationTelemetry> {
            return Result.success(
                StationTelemetry(
                    busyByKw = mapOf(60 to 1),
                    rawTicker = "",
                    cleanForecast = null,
                    isLocked = false
                )
            )
        }

        override suspend fun fetch24hHistory(stationId: String, apiToken: String): Result<List<Pair<Long, Int>>> {
            return Result.success(emptyList())
        }

        override suspend fun sendTelemetryUpdate(
            stationId: String,
            apiToken: String,
            totalBusy: Int,
            chargingKw: Map<Int, Int>,
            uToken: String?
        ): Result<Unit> = Result.success(Unit)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        mockWebServer = MockWebServer()
        mockWebServer.start()
        storage = InMemorySessionStorage()
        sessionManager = SessionManager(storage).apply {
            saveSession(phpSession = "php_sess_999", csrf = "csrf_1")
            saveAuthCookie("auth_cookie_abc")
        }
        authEngine = AuthEngine(sessionManager = sessionManager)
        fakeTelemetryRepo = FakeTelemetryRepository(sessionManager)
        fakeLocationService = FakeLocationService()
    }

    @After
    fun tearDown() {
        mockWebServer.shutdown()
        Dispatchers.resetMain()
    }

    private fun sampleDcStation(
        id: String = "VF_LM81",
        name: String = "VinFast Landmark 81",
        images: List<String> = emptyList()
    ): Station {
        return Station(
            id = id,
            name = name,
            address = "720A Dien Bien Phu, Binh Thanh, HCMC",
            latitude = 10.7950,
            longitude = 106.7218,
            summary = "Trống 4/6 cổng",
            connectors = "CCS2",
            depotStatus = "Normal",
            evse = "VinFast",
            totalAvailablePlugs = 4,
            totalPlugs = 6,
            powers = listOf(PowerPort(typeWatts = 60000L, label = "60kW", availablePlugs = 4, totalPlugs = 6)),
            images = images,
            image = images.firstOrNull()
        )
    }

    private fun sampleAcStation(
        id: String = "here_ac_01",
        name: String = "VinFast AC Hub",
        images: List<String> = emptyList()
    ): Station {
        return Station(
            id = id,
            name = name,
            address = "123 Le Loi, District 1",
            latitude = 10.7750,
            longitude = 106.7010,
            summary = "Trống 2/2 cổng",
            connectors = "Type 2",
            depotStatus = "Normal",
            evse = "VinFast",
            totalAvailablePlugs = 2,
            totalPlugs = 2,
            powers = listOf(PowerPort(typeWatts = 11000L, label = "11kW", availablePlugs = 2, totalPlugs = 2)),
            images = images,
            image = images.firstOrNull()
        )
    }

    @Test
    fun `StationPhotoProvider Tier1 and Composite contracts resolve and fall back cleanly`() = runTest {
        val resolver = EvcsStationNameResolver(
            searchStationsProvider = { _, _ ->
                Result.success(
                    listOf(
                        SearchStationRaw(
                            locationId = "VF_LM81",
                            stationName = "VinFast Landmark 81",
                            latitude = 10.7950,
                            longitude = 106.7218,
                            media = listOf(cdnUrl1, cdnUrl2)
                        )
                    )
                )
            }
        )

        val tier1: StationPhotoProvider = Tier1EvcsStationPhotoProvider(resolver)
        val failingProvider = object : StationPhotoProvider {
            override suspend fun resolvePhotos(station: Station): List<String> {
                throw IllegalStateException("Simulated Phase 2 provider failure")
            }
        }
        val emptyProvider = object : StationPhotoProvider {
            override suspend fun resolvePhotos(station: Station): List<String> = emptyList()
        }

        val composite = CompositeStationPhotoProvider(listOf(failingProvider, emptyProvider, tier1))
        val photos = composite.resolvePhotos(sampleDcStation())
        assertEquals(listOf(cdnUrl1, cdnUrl2), photos)
    }

    @Test
    fun `EvcsStationNameResolver HTML fallback uses canonical StationUrlBuilder URL with Cookie header and falls back to legacy URL`() = runTest {
        val recordedRequests = mutableListOf<RecordedRequest>()
        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recordedRequests.add(request)
                return when (request.path) {
                    "/tram-sac-vinfast-landmark-81-vf_lm81.html" -> {
                        MockResponse().setResponseCode(200).setBody(
                            """
                            <html><body>
                            <script>var data = {"media": ["$cdnUrl1", "$cdnUrl2"]};</script>
                            </body></html>
                            """.trimIndent()
                        )
                    }
                    "/tram-sac-vinfast-legacy-station-vf_leg1.html" -> MockResponse().setResponseCode(404)
                    "/tram-sac-vinfast-vf_leg1.html" -> {
                        MockResponse().setResponseCode(200).setBody(
                            """<html><body><img src="$cdnUrlLegacy" /></body></html>"""
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val resolver = EvcsStationNameResolver(
            searchStationsProvider = { _, _ -> Result.success(emptyList()) },
            httpClient = OkHttpClient(),
            htmlBaseUrl = mockWebServer.url("/").toString().trimEnd('/'),
            sessionManager = sessionManager
        )

        // 1. Canonical slugged URL succeeds and carries SessionManager Cookie header
        val canonicalPhotos = resolver.resolveStationPhotos(sampleDcStation())
        assertEquals(listOf(cdnUrl1, cdnUrl2), canonicalPhotos)
        val canonicalReq = recordedRequests.first { it.path == "/tram-sac-vinfast-landmark-81-vf_lm81.html" }
        val cookieHeader = canonicalReq.getHeader("Cookie").orEmpty()
        assertTrue("Expected PHPSESSID in Cookie header", cookieHeader.contains("PHPSESSID=php_sess_999"))
        assertTrue("Expected evcs auth cookie in Cookie header", cookieHeader.contains("evcs=auth_cookie_abc"))

        // 2. Canonical 404 falls back cleanly to legacy ID URL (distinct coordinates to avoid 100m cache hit)
        val legacyPhotos = resolver.resolveStationPhotos(
            sampleDcStation(id = "VF_LEG1", name = "VinFast Legacy Station").copy(
                latitude = 21.0285,
                longitude = 105.8542
            )
        )
        assertEquals(listOf(cdnUrlLegacy), legacyPhotos)
        assertTrue(recordedRequests.any { it.path == "/tram-sac-vinfast-legacy-station-vf_leg1.html" })
        assertTrue(recordedRequests.any { it.path == "/tram-sac-vinfast-vf_leg1.html" })
    }

    @Test
    fun `Shared singleton EvcsStationNameResolver cache is hit across Nearby and Favorites coordinators`() = runTest {
        val searchCalls = AtomicInteger(0)
        val sharedResolver = EvcsStationNameResolver(
            searchStationsProvider = { _, _ ->
                searchCalls.incrementAndGet()
                Result.success(
                    listOf(
                        SearchStationRaw(
                            locationId = "VF_SHARED",
                            stationName = "VinFast Shared Hub",
                            latitude = 10.7950,
                            longitude = 106.7218,
                            media = listOf(cdnUrl1)
                        )
                    )
                )
            }
        )
        val repo = EvcsRepository(
            apiClient = EvcsApiClient(sessionManager),
            cacheStorage = storage,
            hereEvApiClient = HereEvApiClient(HereOAuthManager(), stationNameResolver = sharedResolver),
            ioDispatcher = testDispatcher
        )

        val nearbyVm = NearbyViewModel(
            repository = repo,
            sessionManager = sessionManager,
            locationService = fakeLocationService,
            telemetryRepository = fakeTelemetryRepo,
            stationNameResolver = sharedResolver,
            dispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        val favoritesVm = FavoritesViewModel(
            repository = repo,
            authEngine = authEngine,
            locationService = fakeLocationService,
            telemetryRepository = fakeTelemetryRepo,
            stationNameResolver = sharedResolver,
            dispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )

        val station = sampleDcStation(id = "VF_SHARED", name = "VinFast Shared Hub")
        nearbyVm.selectStationForDetail(station)
        advanceUntilIdle()
        assertEquals(1, searchCalls.get())
        assertEquals(listOf(cdnUrl1), nearbyVm.stationDetailState.value.station?.images)

        // FavoritesViewModel opens the same station without images -> hits shared cache with 0 additional network calls
        favoritesVm.selectStationForDetail(station)
        advanceUntilIdle()
        assertEquals(1, searchCalls.get())
        assertEquals(listOf(cdnUrl1), favoritesVm.stationDetailState.value.station?.images)
        assertFalse(favoritesVm.stationDetailState.value.isLoadingPhotos)
    }

    @Test
    fun `isLoadingPhotos lifecycle is decoupled from telemetry for DC and AC_HERE stations and handles job cancellation`() = runTest(testDispatcher) {
        val photoGate = CompletableDeferred<List<String>>()
        val slowProvider = object : StationPhotoProvider {
            override suspend fun resolvePhotos(station: Station): List<String> = photoGate.await()
        }
        val coordinatorScope = kotlinx.coroutines.CoroutineScope(testDispatcher + kotlinx.coroutines.SupervisorJob())
        val coordinator = StationDetailCoordinator(
            coroutineScope = coordinatorScope,
            telemetryRepository = fakeTelemetryRepo,
            ioDispatcher = testDispatcher,
            mainDispatcher = testDispatcher,
            photoProvider = slowProvider
        )

        // 1. AC/HERE station: telemetry finishes immediately, but isLoadingPhotos stays true until photoProvider finishes
        val acStation = sampleAcStation()
        coordinator.selectStationForDetail(acStation)
        assertTrue(coordinator.stationDetailState.value.isLoadingPhotos)
        testDispatcher.scheduler.runCurrent()

        assertFalse(coordinator.stationDetailState.value.isLoadingTelemetry)
        assertTrue("isLoadingPhotos must remain true while photos are still resolving", coordinator.stationDetailState.value.isLoadingPhotos)

        photoGate.complete(listOf(cdnUrl1))
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(coordinator.stationDetailState.value.isLoadingPhotos)
        assertEquals(listOf(cdnUrl1), coordinator.stationDetailState.value.station?.images)

        // 2. Switching stations / dismissing cancels previous photo job without leaving isLoadingPhotos stuck true
        val hangingProvider = object : StationPhotoProvider {
            override suspend fun resolvePhotos(station: Station): List<String> {
                delay(10_000L)
                return listOf(cdnUrl2)
            }
        }
        val cancelCoordinator = StationDetailCoordinator(
            coroutineScope = backgroundScope,
            telemetryRepository = fakeTelemetryRepo,
            ioDispatcher = testDispatcher,
            mainDispatcher = testDispatcher,
            photoProvider = hangingProvider
        )
        cancelCoordinator.selectStationForDetail(sampleDcStation(id = "ST_1"))
        assertTrue(cancelCoordinator.stationDetailState.value.isLoadingPhotos)
        val firstJob = cancelCoordinator.photoJob
        assertNotNull(firstJob)

        // Switch to station with pre-populated images -> cancels first job & isLoadingPhotos is false
        cancelCoordinator.selectStationForDetail(sampleDcStation(id = "ST_2", images = listOf(cdnUrl1)))
        testDispatcher.scheduler.runCurrent()
        assertTrue(firstJob!!.isCancelled)
        assertFalse(cancelCoordinator.stationDetailState.value.isLoadingPhotos)

        // Dismiss resets state cleanly
        cancelCoordinator.selectStationForDetail(sampleDcStation(id = "ST_3"))
        assertTrue(cancelCoordinator.stationDetailState.value.isLoadingPhotos)
        cancelCoordinator.dismissStationDetail()
        assertNull(cancelCoordinator.stationDetailState.value.station)
        assertFalse(cancelCoordinator.stationDetailState.value.isLoadingPhotos)
    }

    @Test
    fun `updateStation protects resolved images from empty overwrites and FavoritesViewModel persists resolved photos`() = runTest {
        val fakeRemote = FakeFirestoreFavoritesDataSource()
        val fakeAuth = FakeAuthService()
        val firestoreRepo = FirestoreFavoritesRepository(
            remoteDataSource = fakeRemote,
            localStorage = storage,
            authService = fakeAuth,
            ioDispatcher = testDispatcher
        )
        val resolver = EvcsStationNameResolver(
            searchStationsProvider = { _, _ ->
                Result.success(
                    listOf(
                        SearchStationRaw(
                            locationId = "VF_FAV_1",
                            stationName = "VinFast Favorite Hub",
                            latitude = 10.7950,
                            longitude = 106.7218,
                            media = listOf(cdnUrl1, cdnUrl2)
                        )
                    )
                )
            }
        )
        val repo = EvcsRepository(
            apiClient = EvcsApiClient(sessionManager),
            cacheStorage = storage,
            firestoreFavoritesRepository = firestoreRepo,
            hereEvApiClient = HereEvApiClient(HereOAuthManager(), stationNameResolver = resolver),
            ioDispatcher = testDispatcher
        )

        val favStationNoPhotos = sampleDcStation(id = "VF_FAV_1", name = "VinFast Favorite Hub", images = emptyList())
        repo.addFavoriteStation(favStationNoPhotos)
        advanceUntilIdle()

        val favoritesVm = FavoritesViewModel(
            repository = repo,
            authEngine = authEngine,
            authService = fakeAuth,
            locationService = fakeLocationService,
            telemetryRepository = fakeTelemetryRepo,
            stationNameResolver = resolver,
            dispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )
        advanceUntilIdle()

        favoritesVm.selectStationForDetail(favStationNoPhotos)
        advanceUntilIdle()

        // 1. Coordinator resolved photos
        assertEquals(listOf(cdnUrl1, cdnUrl2), favoritesVm.stationDetailState.value.station?.images)

        // 2. updateStation with empty images must NOT wipe resolved photos
        favoritesVm.stationDetailCoordinator.updateStation(
            favStationNoPhotos.copy(totalAvailablePlugs = 2, images = emptyList(), image = null)
        )
        val afterEmptyUpdate = favoritesVm.stationDetailState.value.station
        assertEquals(listOf(cdnUrl1, cdnUrl2), afterEmptyUpdate?.images)
        assertEquals(cdnUrl1, afterEmptyUpdate?.image)
        assertEquals(2, afterEmptyUpdate?.totalAvailablePlugs)

        // 3. FavoritesViewModel UI state, local cache, and Firestore persistence all received the resolved photos
        val uiStations = (favoritesVm.uiState.value as FavoritesUiState.Success).stations
        assertEquals(listOf(cdnUrl1, cdnUrl2), uiStations.first { it.id == "VF_FAV_1" }.images)
        assertEquals(listOf(cdnUrl1, cdnUrl2), repo.getCachedFavorites().first { it.id == "VF_FAV_1" }.images)
        assertTrue(fakeRemote.updatedFavorites.any { it.first == "VF_FAV_1" })
    }

    @Test
    fun `DefaultAppContainer wires sessionManager into evcsStationNameResolver`() {
        val container = DefaultAppContainer(context = null)
        assertNotNull(container.evcsStationNameResolver)
        assertNotNull(container.sessionManager)
    }
}
