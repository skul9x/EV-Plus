package com.evcs.favorites

import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.SessionManager
import com.evcs.favorites.data.api.EvcsApiClient
import com.evcs.favorites.data.network.here.HereEvApiClient
import com.evcs.favorites.data.network.here.HereOAuthManager
import com.evcs.favorites.data.repository.EvcsRepository
import com.evcs.favorites.domain.location.LocationService
import com.evcs.favorites.focus.EvcsStationNameResolver
import com.evcs.favorites.ui.viewmodel.NearbyViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Live diagnostic test executing the exact app flow around 21.154042, 106.151743
 * across EvcsApiClient, HereEvApiClient, EvcsRepository, and NearbyViewModel.
 */
@org.junit.Ignore("Manual live diagnostic test hitting external EVCS/HERE endpoints")
@OptIn(ExperimentalCoroutinesApi::class)
class LiveStationNameFlowDiagnosticTest {

    private val testLat = 21.154042
    private val testLon = 106.151743
    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `trace real app flow around 21_154042 106_151743`() = runBlocking {
        val sessionManager = SessionManager(InMemorySessionStorage())
        val evcsApiClient = EvcsApiClient(sessionManager = sessionManager)
        val hereOAuthManager = HereOAuthManager()
        val nameResolver = EvcsStationNameResolver(
            apiClient = evcsApiClient,
            sessionManager = sessionManager
        )
        val hereEvApiClient = HereEvApiClient(
            oauthManager = hereOAuthManager,
            stationNameResolver = nameResolver
        )
        val repository = EvcsRepository(
            apiClient = evcsApiClient,
            cacheStorage = null,
            legacyStorage = null,
            autoResolveCoordinates = false,
            firestoreFavoritesRepository = null,
            hereEvApiClient = hereEvApiClient
        )

        println("=== STEP 1: Direct EvcsApiClient.searchStations($testLat, $testLon) ===")
        val evcsResult = evcsApiClient.searchStations(latitude = testLat, longitude = testLon)
        if (evcsResult.isSuccess) {
            val list = evcsResult.getOrThrow()
            println("EVCS SUCCESS: count=${list.size}")
            list.take(10).forEachIndexed { idx, s ->
                println("  [$idx] id=${s.effectiveLocationId} | evse=${s.evse} | name='${s.stationName}' | addr='${s.stationAddress}' | (${s.latitude}, ${s.longitude})")
            }
        } else {
            val err = evcsResult.exceptionOrNull()
            println("EVCS FAILURE: ${err?.javaClass?.simpleName}: ${err?.message}")
        }

        println("=== STEP 2: Direct HereEvApiClient.fetchNearbyStations($testLat, $testLon) ===")
        val hereResult = hereEvApiClient.fetchNearbyStations(
            latitude = testLat,
            longitude = testLon,
            radiusMeters = 10_000,
            dcOnly = false,
            maxResults = 20
        )
        if (hereResult.isSuccess) {
            val list = hereResult.getOrThrow()
            println("HERE SUCCESS: count=${list.size}")
            list.take(10).forEachIndexed { idx, s ->
                println("  [$idx] id=${s.id} | evse=${s.evse} | name='${s.name}' | addr='${s.address}' | plugs=${s.totalAvailablePlugs}/${s.totalPlugs}")
            }
        } else {
            val err = hereResult.exceptionOrNull()
            println("HERE FAILURE: ${err?.javaClass?.simpleName}: ${err?.message}")
        }

        println("=== STEP 3: EvcsRepository.searchNearbyVinFast($testLat, $testLon) ===")
        val repoResult = repository.searchNearbyVinFast(testLat, testLon)
        if (repoResult.isSuccess) {
            val list = repoResult.getOrThrow()
            println("REPO SUCCESS: count=${list.size}")
            list.take(10).forEachIndexed { idx, s ->
                println("  [$idx] id=${s.id} | evse=${s.evse} | name='${s.name}' | addr='${s.address}' | distKm=${s.distanceKm}")
            }
        } else {
            val err = repoResult.exceptionOrNull()
            println("REPO FAILURE: ${err?.javaClass?.simpleName}: ${err?.message}")
        }

        println("=== STEP 4: NearbyViewModel.onLocationUpdated($testLat, $testLon) ===")
        val viewModel = NearbyViewModel(
            repository = repository,
            sessionManager = sessionManager,
            locationService = LocationService(),
            hereEvApiClient = hereEvApiClient,
            stationNameResolver = nameResolver,
            dispatcher = mainDispatcher,
            ioDispatcher = Dispatchers.IO
        )
        viewModel.onLocationUpdated(testLat, testLon)
        kotlinx.coroutines.delay(4000)
        val uiState = viewModel.uiState.value
        println("VIEWMODEL STATE: isSearching=${uiState.isSearching} | error=${uiState.errorMessage} | stations=${uiState.stations.size}")
        uiState.stations.take(10).forEachIndexed { idx, s ->
            println("  [$idx] id=${s.id} | name='${s.name}' | addr='${s.address}' | dist=${s.effectiveDistanceKm} | plugs=${s.totalAvailablePlugs}/${s.totalPlugs}")
        }
    }
}
