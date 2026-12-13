package com.evcs.favorites.ui

import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.auth.AuthEngine
import com.evcs.favorites.data.auth.FakeAuthService
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.SessionManager
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.repository.EvcsRepository
import com.evcs.favorites.data.repository.FirestoreFavoritesDataSource
import com.evcs.favorites.data.repository.FirestoreFavoritesRepository
import com.evcs.favorites.domain.model.AuthUser
import com.evcs.favorites.ui.components.FavoritesProfileHeaderHelper
import com.evcs.favorites.ui.components.NativeStationDetailSheetHelper
import com.evcs.favorites.ui.components.StationPhotoUxHelper
import com.evcs.favorites.ui.screens.FavoritesScreenHelper
import com.evcs.favorites.ui.state.StationDetailUiState
import com.evcs.favorites.ui.viewmodel.FavoritesViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class FavoritesUiSyncAndStationPhotoUxContractTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun resolveSourceFile(relativeSubpath: String): File {
        val candidates = listOf(
            relativeSubpath,
            "app/$relativeSubpath",
            "../$relativeSubpath",
            "../app/$relativeSubpath"
        )
        for (cand in candidates) {
            val f = File(cand)
            if (f.exists()) return f
        }
        val userDir = System.getProperty("user.dir") ?: "."
        for (cand in candidates) {
            val f = File(userDir, cand)
            if (f.exists()) return f
        }
        throw AssertionError("Could not find file: $relativeSubpath from user.dir=$userDir")
    }

    private fun makeStation(
        id: String,
        name: String = "VinFast Test Station",
        isDc: Boolean = true,
        images: List<String> = emptyList()
    ): Station {
        return Station(
            id = id,
            name = name,
            address = "123 Nguyen Hue, Q1",
            summary = "Còn 2/4 trụ trống",
            connectors = if (isDc) "60kW" else "11kW",
            depotStatus = "Normal",
            latitude = 10.77,
            longitude = 106.70,
            totalAvailablePlugs = 2,
            totalPlugs = 4,
            powers = listOf(
                PowerPort(
                    typeWatts = if (isDc) 60000L else 11000L,
                    label = if (isDc) "60kW" else "11kW",
                    availablePlugs = 2,
                    totalPlugs = 4,
                    displayString = "trống 2/4"
                )
            ),
            images = images,
            image = images.firstOrNull()
        )
    }

    @Test
    fun testPlaceholderVisibility_decoupledFromTelemetryAndDrivenByIsLoadingPhotos() {
        val dcStation = makeStation(id = "c.dc01", isDc = true, images = emptyList())
        val acStation = makeStation(id = "c.ac01", isDc = false, images = emptyList())
        val hereStation = makeStation(id = "here_01", isDc = true, images = emptyList())

        // Telemetry or refresh loading alone must NOT trigger photo placeholder when isLoadingPhotos is false
        listOf(dcStation, acStation, hereStation).forEach { station ->
            val telemetryOnlyState = StationDetailUiState(
                station = station,
                isLoadingTelemetry = true,
                isRefreshing = true,
                isLoadingPhotos = false
            )
            assertFalse(
                "Placeholder must stay hidden when only telemetry/refresh is loading for ${station.id}",
                NativeStationDetailSheetHelper.shouldShowPhotoPlaceholder(telemetryOnlyState)
            )

            // Photo loading active with empty images MUST show placeholder
            val photoLoadingState = StationDetailUiState(
                station = station,
                isLoadingTelemetry = false,
                isRefreshing = false,
                isLoadingPhotos = true
            )
            assertTrue(
                "Placeholder must be visible when isLoadingPhotos=true and images empty for ${station.id}",
                NativeStationDetailSheetHelper.shouldShowPhotoPlaceholder(photoLoadingState)
            )
        }

        // Once images are resolved, carousel takes over and placeholder hides even if isLoadingPhotos is true
        val resolvedStation = dcStation.copy(images = listOf("https://cdn.example.com/1.jpg"))
        val resolvedState = StationDetailUiState(station = resolvedStation, isLoadingPhotos = true)
        assertTrue(NativeStationDetailSheetHelper.shouldShowCarousel(resolvedStation.images))
        assertFalse(NativeStationDetailSheetHelper.shouldShowPhotoPlaceholder(resolvedState))

        // Verify 16:9 aspect ratio spec
        val spec = NativeStationDetailSheetHelper.resolvePhotoPlaceholderSpec(
            images = emptyList(),
            isLoading = true
        )
        assertTrue(spec.isVisible)
        assertEquals(16f / 9f, spec.aspectRatio, 0.001f)
    }

    @Test
    fun testDeterministicSharedCacheKeys_andCoilComponentContracts() {
        val url1 = "https://cdn.vinfast.vn/stations/s1/photo1.jpg"
        val url2 = "https://cdn.vinfast.vn/stations/s1/photo2.jpg"

        val thumbKey1 = StationPhotoUxHelper.buildCarouselMemoryCacheKey("c.hno01", 0, url1)
        val thumbKey1Repeat = StationPhotoUxHelper.buildCarouselMemoryCacheKey("c.hno01", 0, url1)
        val lightKey1 = StationPhotoUxHelper.buildLightboxMemoryCacheKey("c.hno01", 0, url1)

        // Determinism
        assertEquals(thumbKey1, thumbKey1Repeat)
        // Distinct keys between thumbnail (RGB_565) and lightbox (ARGB_8888)
        assertNotEquals(thumbKey1, lightKey1)
        // Scoped by stationId, index, and URL
        assertNotEquals(thumbKey1, StationPhotoUxHelper.buildCarouselMemoryCacheKey("c.hno02", 0, url1))
        assertNotEquals(thumbKey1, StationPhotoUxHelper.buildCarouselMemoryCacheKey("c.hno01", 1, url1))
        assertNotEquals(thumbKey1, StationPhotoUxHelper.buildCarouselMemoryCacheKey("c.hno01", 0, url2))
        // Blank stationId fallback
        assertTrue(StationPhotoUxHelper.buildCarouselMemoryCacheKey("", 0, url1).contains("unknown"))

        // Verify source wiring in NativeStationDetailSheet.kt and StationPhotoViewerModal.kt
        val sheetCode = resolveSourceFile("src/main/java/com/evcs/favorites/ui/components/NativeStationDetailSheet.kt").readText()
        val modalCode = resolveSourceFile("src/main/java/com/evcs/favorites/ui/components/StationPhotoViewerModal.kt").readText()

        assertTrue(sheetCode.contains("isLoading = uiState.isLoadingPhotos"))
        assertTrue(sheetCode.contains("remember(images[page])"))
        assertTrue(sheetCode.contains("StationPhotoPlaceholder()"))
        assertTrue(sheetCode.contains("allowRgb565(true)"))
        assertTrue(sheetCode.contains("SubcomposeAsyncImage"))
        assertTrue(sheetCode.contains("ContentScale.Crop"))
        assertTrue(sheetCode.contains("buildCarouselMemoryCacheKey"))

        assertTrue(modalCode.contains("remember(imageUrl)"))
        assertTrue(modalCode.contains("placeholderMemoryCacheKey(carouselCacheKey)"))
        assertTrue(modalCode.contains("SubcomposeAsyncImage"))
        assertTrue(modalCode.contains("ContentScale.Fit"))
        assertFalse("Lightbox must NOT downsample with allowRgb565", modalCode.contains("allowRgb565"))
    }

    @Test
    fun testCoilErrorRetryAndAccessibilityContracts() {
        val errorSpec = StationPhotoUxHelper.resolveErrorUiSpec()
        assertTrue(errorSpec.message.isNotBlank())
        assertTrue(errorSpec.retryLabel.isNotBlank())
        assertTrue(
            "Retry touch target must meet 48dp automotive minimum",
            errorSpec.minTouchTargetDp >= 48f
        )

        val carouselDesc = StationPhotoUxHelper.buildCarouselContentDescription("VinFast Times City", 0, 3)
        val lightboxDesc = StationPhotoUxHelper.buildLightboxContentDescription("", 1, 3)
        assertTrue(carouselDesc.contains("VinFast Times City") && carouselDesc.contains("1/3"))
        assertTrue(lightboxDesc.contains("trạm sạc") && lightboxDesc.contains("2/3"))
    }

    @Test
    fun testPortraitAndLandscapeEnrichmentTriggerLogic_ignoresStaleHasLiveTelemetryFlag() {
        val cachedStaleStation = makeStation(id = "c.cached01")
        assertTrue(cachedStaleStation.hasLiveTelemetry)

        // Empty list must not trigger
        assertFalse(
            FavoritesScreenHelper.shouldTriggerEnrichmentOnTabActivation(
                stations = emptyList(),
                hasTriggeredForCurrentActivation = false
            )
        )

        // Non-empty list MUST trigger even if all cached stations have hasLiveTelemetry == true
        assertTrue(
            FavoritesScreenHelper.shouldTriggerEnrichmentOnTabActivation(
                stations = listOf(cachedStaleStation),
                hasTriggeredForCurrentActivation = false
            )
        )

        // Once triggered for the current tab activation, do not re-trigger on list updates
        assertFalse(
            FavoritesScreenHelper.shouldTriggerEnrichmentOnTabActivation(
                stations = listOf(cachedStaleStation),
                hasTriggeredForCurrentActivation = true
            )
        )

        // Verify both Portrait FavoritesScreen and Landscape FavoritesLandscapeScreen use this helper
        val portraitCode = resolveSourceFile("src/main/java/com/evcs/favorites/ui/screens/FavoritesScreen.kt").readText()
        val landscapeCode = resolveSourceFile("src/main/java/com/evcs/favorites/ui/screens/landscape/FavoritesLandscapeScreen.kt").readText()

        assertTrue(portraitCode.contains("FavoritesScreenHelper.shouldTriggerEnrichmentOnTabActivation"))
        assertTrue(landscapeCode.contains("FavoritesScreenHelper.shouldTriggerEnrichmentOnTabActivation"))
        assertFalse(
            "Landscape screen must not gate enrichment on !it.hasLiveTelemetry",
            landscapeCode.contains("stations.any { !it.hasLiveTelemetry }")
        )
    }

    @Test
    fun testIsSyncingStatePropagation_guestVsAuthenticatedAndViewModelWiring() = runTest {
        val guestAnon = AuthUser(uid = "anon-1", email = null, displayName = null, photoUrl = null, isAnonymous = true)
        val signedInUser = AuthUser(uid = "uid-1", email = "driver@evplus.vn", displayName = "Driver", photoUrl = null, isAnonymous = false)

        // Guest modes (null or anonymous) show guest banner and suppress cloud sync spinner
        assertTrue(FavoritesProfileHeaderHelper.shouldShowGuestSyncBanner(null))
        assertTrue(FavoritesProfileHeaderHelper.shouldShowGuestSyncBanner(guestAnon))
        assertFalse(FavoritesProfileHeaderHelper.shouldShowSyncIndicator(null, isSyncing = true))
        assertFalse(FavoritesProfileHeaderHelper.shouldShowSyncIndicator(guestAnon, isSyncing = true))
        assertFalse(FavoritesScreenHelper.shouldShowTopProgressBar(isRefreshing = false, isSyncing = true, authUser = guestAnon))

        // Authenticated mode reflects isSyncing accurately
        assertFalse(FavoritesProfileHeaderHelper.shouldShowGuestSyncBanner(signedInUser))
        assertTrue(FavoritesProfileHeaderHelper.shouldShowSyncIndicator(signedInUser, isSyncing = true))
        assertFalse(FavoritesProfileHeaderHelper.shouldShowSyncIndicator(signedInUser, isSyncing = false))
        assertTrue(FavoritesScreenHelper.shouldShowTopProgressBar(isRefreshing = false, isSyncing = true, authUser = signedInUser))

        // Verify real EvcsRepository -> FavoritesViewModel -> MainActivity wiring
        val sessionManager = SessionManager(InMemorySessionStorage())
        val fakeRemote = object : FirestoreFavoritesDataSource {
            override suspend fun getFavoritesDocument(userId: String): Result<Map<String, Any>?> =
                Result.success(null)

            override suspend fun saveAllFavorites(
                userId: String,
                favoritesMap: Map<String, Any>,
                updatedAt: Long
            ): Result<Unit> = Result.success(Unit)

            override suspend fun updateFavorite(
                userId: String,
                stationId: String,
                stationData: Any,
                updatedAt: Long
            ): Result<Unit> = Result.success(Unit)

            override suspend fun deleteFavorite(
                userId: String,
                stationId: String,
                updatedAt: Long
            ): Result<Unit> = Result.success(Unit)
        }
        val firestoreRepo = FirestoreFavoritesRepository(
            remoteDataSource = fakeRemote,
            localStorage = InMemorySessionStorage(),
            authService = FakeAuthService(),
            ioDispatcher = testDispatcher
        )
        val repository = EvcsRepository(
            apiClient = EvcsApiClient(sessionManager),
            firestoreFavoritesRepository = firestoreRepo,
            ioDispatcher = testDispatcher
        )
        val viewModel = FavoritesViewModel(
            repository = repository,
            authEngine = AuthEngine(sessionManager),
            dispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher
        )

        assertFalse(repository.isSyncing.value)
        assertFalse(viewModel.isSyncing.value)

        val mainActivityCode = resolveSourceFile("src/main/java/com/evcs/favorites/MainActivity.kt").readText()
        assertTrue(mainActivityCode.contains("viewModel.isSyncing.collectAsStateWithLifecycle()"))
        assertTrue(mainActivityCode.contains("isSyncing = isSyncing"))
    }
}
