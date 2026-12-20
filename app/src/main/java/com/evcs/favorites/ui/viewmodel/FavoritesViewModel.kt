package com.evcs.favorites.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.evcs.favorites.data.auth.AuthEngine
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.AuthService
import com.evcs.favorites.domain.model.AuthState
import com.evcs.favorites.domain.model.AuthUser
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.repository.EvcsRepository
import com.evcs.favorites.data.routing.DrivingMetrics
import com.evcs.favorites.data.routing.MultiTierRoutingCoordinator
import com.evcs.favorites.data.routing.RoutingDestination
import com.evcs.favorites.data.routing.RoutingPreferencesManager
import com.evcs.favorites.data.repository.EvcsTelemetryRepository
import com.evcs.favorites.data.telemetry.EvcsTelemetryDataSource
import com.evcs.favorites.ui.state.StationDetailUiState
import com.evcs.favorites.data.routing.RoutingSettings
import com.evcs.favorites.domain.location.DistanceCalculator
import com.evcs.favorites.domain.location.LocationService
import com.evcs.favorites.domain.photo.StationPhotoProvider
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.domain.StationPortStatus
import com.evcs.favorites.domain.availability.StationAvailabilityAdapters
import com.evcs.favorites.domain.availability.StationAvailabilitySnapshot
import com.evcs.favorites.domain.availability.StationAvailabilityStore
import com.evcs.favorites.domain.availability.canonicalStationId
import com.evcs.favorites.domain.filter.hasDcPorts
import com.evcs.favorites.focus.EvcsStationNameResolver
import com.evcs.favorites.ui.state.FavoritesUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong

/**
 * ViewModel managing the state of EVCS Favorites, Email OTP authentication flow,
 * and the 2-step hybrid multi-tier routing pipeline with shortest-ETA sorting.
 *
 * Exposes a reactive [FavoritesUiState] via [uiState] StateFlow to drive Compose UI.
 */
class FavoritesViewModel(
    private val repository: EvcsRepository,
    private val authEngine: AuthEngine,
    val authService: AuthService? = null,
    private val locationService: LocationService? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val routingPreferencesManager: RoutingPreferencesManager? = null,
    private val routingCoordinator: MultiTierRoutingCoordinator = MultiTierRoutingCoordinator(),
    telemetryRepository: EvcsTelemetryRepository? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val stationNameResolver: EvcsStationNameResolver? = null,
    private val photoProvider: StationPhotoProvider? = null,
    private val availabilityStore: StationAvailabilityStore? = null
) : ViewModel() {

    val authState: StateFlow<AuthState> = authService?.authState ?: MutableStateFlow(AuthState.Unauthenticated)
    val currentUser: AuthUser? get() = authService?.currentUser

    private val telemetryRepo: EvcsTelemetryRepository = telemetryRepository ?: EvcsTelemetryRepository(
        dataSource = EvcsTelemetryDataSource(sessionManager = authEngine.sessionManager, ioDispatcher = ioDispatcher),
        ioDispatcher = ioDispatcher
    )

    val stationDetailCoordinator: StationDetailCoordinator = StationDetailCoordinator(
        coroutineScope = viewModelScope,
        telemetryRepository = telemetryRepo,
        photoResolver = stationNameResolver,
        ioDispatcher = ioDispatcher,
        mainDispatcher = dispatcher,
        photoProvider = photoProvider,
        onPhotosResolved = { station, images ->
            persistResolvedFavoritePhotos(station.id, images)
        },
        availabilityStore = availabilityStore
    )

    val stationDetailState: StateFlow<StationDetailUiState> = stationDetailCoordinator.stationDetailState

    private val _uiState = MutableStateFlow<FavoritesUiState>(FavoritesUiState.Loading)
    val uiState: StateFlow<FavoritesUiState> = _uiState.asStateFlow()
    val isLoggedIn: StateFlow<Boolean> = authEngine.isLoggedIn
    val isSyncing: StateFlow<Boolean> = repository.isSyncing

    private val _selectedStationForDetail = MutableStateFlow<Station?>(null)
    val selectedStationForDetail: StateFlow<Station?> = _selectedStationForDetail.asStateFlow()

    private var pendingEmail: String = ""

    /**
     * Routing Preferences Manager instance for BYOK settings and engine arbitration.
     */
    private val prefsManager: RoutingPreferencesManager =
        routingPreferencesManager ?: RoutingPreferencesManager(storage = InMemorySessionStorage())

    /**
     * Observes real-time routing preferences.
     */
    val routingSettings: StateFlow<RoutingSettings> = prefsManager.settings
    private var previousRoutingSettings: RoutingSettings = prefsManager.settings.value

    @Volatile
    private var currentCoordinates: Pair<Double, Double>? = null
    @Volatile
    private var lastProcessedCoordinates: Pair<Double, Double>? = null

    /**
     * Time provider hook to facilitate deterministic time-advance unit tests.
     */
    internal var timeProvider: () -> Long = { System.currentTimeMillis() }
        set(value) {
            field = value
            routingCoordinator.timeProvider = value
        }

    /**
     * Active background routing job.
     */
    var routingJob: Job? = null
        private set

    /**
     * Managed background favorites loading job (consolidating initial load and refresh).
     */
    var favoritesLoadJob: Job? = null
        private set

    /**
     * Backward-compatible alias for initialLoadJob pointing to favoritesLoadJob.
     */
    var initialLoadJob: Job?
        get() = favoritesLoadJob
        private set(value) {
            favoritesLoadJob = value
        }

    /**
     * The active or pending email associated with the login session.
     */
    val email: String
        get() = pendingEmail.ifBlank { authEngine.sessionManager.userEmail.orEmpty() }

    private val isVerifyingOtp = AtomicBoolean(false)

    val isOtpVerificationInFlight: Boolean
        get() = isVerifyingOtp.get()

    private val toggleLock = Any()
    private val _togglingStationIds = MutableStateFlow<Set<String>>(emptySet())
    val togglingStationIds: StateFlow<Set<String>> = _togglingStationIds.asStateFlow()

    private val removeJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    private val telemetrySemaphore = Semaphore(3)
    private val telemetryLastEnrichedAt = ConcurrentHashMap<String, Long>()
    var telemetryEnrichmentJob: Job? = null
        private set

    init {
        favoritesLoadJob = viewModelScope.launch(ioDispatcher) {
            if (repository.firestoreFavoritesRepository != null) {
                doFetchFavorites()
            } else {
                val loggedIn = authEngine.checkLoggedInAsync(ioDispatcher)
                if (loggedIn) {
                    doFetchFavorites()
                } else {
                    _uiState.update { FavoritesUiState.LoggedOut }
                }
            }
        }
        if (locationService != null) {
            viewModelScope.launch(dispatcher) {
                locationService.locationState.collect { location ->
                    if (location != null) {
                        updateUserLocation(location.latitude, location.longitude)
                    }
                }
            }
        }

        // Observe shared repository favorites state for two-way synchronization
        viewModelScope.launch(dispatcher) {
            var isFirstRepoEmission = true
            repository.favoritesState.collect { repoStations ->
                val wasFirstEmission = isFirstRepoEmission
                isFirstRepoEmission = false
                if (wasFirstEmission && repoStations.isEmpty()) {
                    return@collect
                }
                val coords = locationService?.latestCoordinates ?: currentCoordinates
                val userLat = coords?.first
                val userLon = coords?.second
                if (coords != null) {
                    currentCoordinates = coords
                }

                var hasNewStations = false
                var stationsToEnrich: List<Station>? = null

                _uiState.update { currentState ->
                    hasNewStations = false
                    stationsToEnrich = null
                    when (currentState) {
                        is FavoritesUiState.Loading -> {
                            if (repoStations.isEmpty()) {
                                return@update currentState
                            }
                            hasNewStations = true
                            val stationsWithDistances = if (userLat != null && userLon != null) {
                                DistanceCalculator.attachDistances(repoStations, userLat, userLon)
                            } else {
                                repoStations
                            }
                            val sortedStations = sortStations(stationsWithDistances)
                            stationsToEnrich = sortedStations
                            FavoritesUiState.Success(
                                stations = sortedStations,
                                selectedStationForDetail = sortedStations.find { it.id == _selectedStationForDetail.value?.id }
                                    ?: _selectedStationForDetail.value
                            )
                        }
                        is FavoritesUiState.Success -> {
                            val existingMap = currentState.stations.associateBy { it.id }
                            val currentIds = existingMap.keys
                            val repoIds = repoStations.map { it.id }.toSet()

                            if ((repoIds - currentIds).isNotEmpty()) {
                                hasNewStations = true
                            }

                            val mergedStations = repoStations.map { repoStation ->
                                val existing = existingMap[repoStation.id]
                                if (existing != null) {
                                    mergeRepoStationWithInMemory(repoStation, existing)
                                } else {
                                    repoStation
                                }
                            }

                            val stationsWithDistances = if (userLat != null && userLon != null) {
                                DistanceCalculator.attachDistances(mergedStations, userLat, userLon)
                            } else {
                                mergedStations
                            }

                            val sortedStations = sortStations(stationsWithDistances)
                            stationsToEnrich = sortedStations

                            currentState.copy(
                                stations = sortedStations,
                                selectedStationForDetail = sortedStations.find { it.id == currentState.selectedStationForDetail?.id }
                            )
                        }
                        else -> return@update currentState
                    }
                }

                val currentDetail = _selectedStationForDetail.value
                if (currentDetail != null) {
                    val updatedDetailStation = stationsToEnrich?.find { it.id == currentDetail.id }
                    if (updatedDetailStation != null) {
                        _selectedStationForDetail.value = updatedDetailStation
                        stationDetailCoordinator.updateStation(updatedDetailStation)
                    } else if (stationsToEnrich != null && stationsToEnrich?.none { it.id == currentDetail.id } == true) {
                        _selectedStationForDetail.value = null
                    }
                }

                if (hasNewStations && stationsToEnrich != null) {
                    availabilityStore?.setPinnedIds(
                        FAVORITES_PIN_OWNER,
                        stationsToEnrich!!.map { it.id }.toSet()
                    )
                    enrichFavoritesWithTelemetry(stationsToEnrich)
                    if (userLat != null && userLon != null) {
                        executeRoutingPipeline(
                            stations = stationsToEnrich!!,
                            userLat = userLat,
                            userLon = userLon,
                            forceRefresh = false
                        )
                    }
                } else if (stationsToEnrich != null) {
                    availabilityStore?.setPinnedIds(
                        FAVORITES_PIN_OWNER,
                        stationsToEnrich!!.map { it.id }.toSet()
                    )
                }
            }
        }

        // Observe canonical SSOT availability store for atomic projection onto Favorites & Detail selection
        if (availabilityStore != null) {
            viewModelScope.launch(dispatcher) {
                try {
                    availabilityStore.snapshots.collect { snapshotMap ->
                        if (snapshotMap.isEmpty()) return@collect
                        var updatedSelectedStation: Station? = null
                        _uiState.update { currentState ->
                            if (currentState !is FavoritesUiState.Success) return@update currentState
                            var anyChanged = false
                            val projectedStations = currentState.stations.map { station ->
                                val snap = snapshotMap[canonicalStationId(station.id)]
                                if (snap != null && isVerifiedSnapshot(snap)) {
                                    val projected = projectStationPreservingMeta(station, snap)
                                    if (projected != station) {
                                        anyChanged = true
                                        projected
                                    } else {
                                        station
                                    }
                                } else {
                                    station
                                }
                            }
                            if (!anyChanged) {
                                currentState
                            } else {
                                val nextSelected = currentState.selectedStationForDetail?.let { sel ->
                                    projectedStations.find { it.id.equals(sel.id, ignoreCase = true) } ?: sel
                                }
                                updatedSelectedStation = nextSelected
                                currentState.copy(
                                    stations = projectedStations,
                                    selectedStationForDetail = nextSelected
                                )
                            }
                        }
                        val nextSelected = updatedSelectedStation
                        if (nextSelected != null) {
                            _selectedStationForDetail.update { cur ->
                                if (cur != null && cur.id.equals(nextSelected.id, ignoreCase = true)) {
                                    nextSelected
                                } else {
                                    cur
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }

        // Observe routing preferences changes from SettingsScreen
        viewModelScope.launch(dispatcher) {
            prefsManager.settings
                .drop(1)
                .distinctUntilChanged()
                .collect { newSettings ->
                    if (newSettings != previousRoutingSettings) {
                        previousRoutingSettings = newSettings
                        invalidateRoutingCache()
                        val state = _uiState.value
                        if (currentCoordinates != null && state is FavoritesUiState.Success && state.stations.isNotEmpty()) {
                            refreshRouting()
                        }
                    }
                }
        }
    }

    /**
     * Initiates Email OTP request.
     * Transitions state to [FavoritesUiState.RequestingOtp].
     */
    fun requestOtp(emailAddress: String): Job {
        val trimmedEmail = emailAddress.trim()
        pendingEmail = trimmedEmail
        _uiState.update { FavoritesUiState.RequestingOtp }

        return viewModelScope.launch(dispatcher) {
            val result = authEngine.sendOtp(trimmedEmail)
            if (result.isSuccess) {
                _uiState.update { FavoritesUiState.RequestingOtp }
            } else {
                val errorMsg = result.exceptionOrNull()?.message ?: "Gửi mã OTP thất bại"
                _uiState.update { FavoritesUiState.Error(errorMsg) }
            }
        }
    }

    /**
     * Verifies the entered OTP numeric code.
     * Transitions state to [FavoritesUiState.VerifyingOtp] and, upon success, loads favorites.
     * Guards against duplicate concurrent verification invocations.
     */
    fun verifyOtp(otpCode: String, explicitEmail: String? = null): Job {
        if (!isVerifyingOtp.compareAndSet(false, true)) {
            return Job().apply { complete() }
        }

        val trimmedOtp = otpCode.trim()
        val targetEmail = explicitEmail?.trim()?.ifBlank { null }
            ?: pendingEmail.ifBlank { authEngine.sessionManager.userEmail.orEmpty() }

        _uiState.update { FavoritesUiState.VerifyingOtp }

        return viewModelScope.launch(dispatcher) {
            try {
                val result = authEngine.verifyOtp(targetEmail, trimmedOtp)
                if (result.isSuccess) {
                    fetchFavorites().join()
                } else {
                    val errorMsg = result.exceptionOrNull()?.message ?: "Xác thực mã OTP không thành công"
                    _uiState.update { FavoritesUiState.Error(errorMsg) }
                }
            } finally {
                isVerifyingOtp.set(false)
            }
        }
    }

    /**
     * Core favorites fetching and station distance sorting logic.
     */
    suspend fun doFetchFavorites() {
        _uiState.update { FavoritesUiState.Loading }
        try {
            val coords = locationService?.latestCoordinates ?: currentCoordinates
            val userLat = coords?.first
            val userLon = coords?.second
            if (coords != null) {
                currentCoordinates = coords
            }

            val result = repository.getFavorites(userLat, userLon)
            if (result.isSuccess) {
                val stations = projectStationsFromStore(result.getOrThrow())

                // Step 1: Immediate 0ms Haversine sort
                val step1Stations = if (userLat != null && userLon != null) {
                    withContext(defaultDispatcher) {
                        DistanceCalculator.sortByDistance(stations, userLat, userLon)
                    }
                } else {
                    stations
                }

                _uiState.update {
                    FavoritesUiState.Success(
                        stations = step1Stations,
                        selectedStationForDetail = _selectedStationForDetail.value
                    )
                }

                availabilityStore?.setPinnedIds(
                    FAVORITES_PIN_OWNER,
                    step1Stations.map { it.id }.toSet()
                )

                // Trigger on-demand live telemetry enrichment
                enrichFavoritesWithTelemetry(step1Stations)

                // Step 2: Trigger async coordinator routing if GPS coordinates exist
                if (userLat != null && userLon != null) {
                    executeRoutingPipeline(
                        stations = step1Stations,
                        userLat = userLat,
                        userLon = userLon,
                        forceRefresh = false
                    )
                }
            } else {
                val errorMsg = result.exceptionOrNull()?.message ?: "Không thể tải danh sách trạm sạc yêu thích"
                _uiState.update { FavoritesUiState.Error(errorMsg) }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            _uiState.update { FavoritesUiState.Error(e.message ?: "Đã xảy ra lỗi không mong muốn") }
        }
    }

    /**
     * Loads user's favorite stations from the EVCS repository.
     *
     * Implements 2-step hybrid pipeline:
     * - Step 1: Immediate 0ms Haversine calculation and sort.
     * - Step 2: Asynchronous candidate batch routing via MultiTierRoutingCoordinator.
     */
    fun fetchFavorites(): Job {
        favoritesLoadJob?.cancel()
        routingJob?.cancel()
        _uiState.update { FavoritesUiState.Loading }
        val job = viewModelScope.launch(dispatcher) {
            doFetchFavorites()
        }
        favoritesLoadJob = job
        return job
    }

    /**
     * Refreshes favorite stations in the background (pull-to-refresh).
     * Invalidates in-memory routing cache and re-queries coordinator.
     */
    fun refresh(): Job {
        _uiState.update { currentState ->
            if (currentState is FavoritesUiState.Success) {
                currentState.copy(isRefreshing = true)
            } else {
                FavoritesUiState.Loading
            }
        }

        invalidateRoutingCache()
        favoritesLoadJob?.cancel()
        routingJob?.cancel()
        telemetryEnrichmentJob?.cancel()

        val job = viewModelScope.launch(dispatcher) {
            try {
                locationService?.getFreshLocation()
                val coords = locationService?.latestCoordinates ?: currentCoordinates
                val userLat = coords?.first
                val userLon = coords?.second
                if (coords != null) {
                    currentCoordinates = coords
                }

                val result = repository.refreshFavorites(userLat, userLon)
                if (result.isSuccess) {
                    val stations = projectStationsFromStore(result.getOrThrow())
                    val step1Stations = if (userLat != null && userLon != null) {
                        withContext(defaultDispatcher) {
                            DistanceCalculator.sortByDistance(stations, userLat, userLon)
                        }
                    } else {
                        stations
                    }

                    _uiState.update {
                        FavoritesUiState.Success(
                            stations = step1Stations,
                            isRefreshing = false,
                            selectedStationForDetail = _selectedStationForDetail.value
                        )
                    }

                    availabilityStore?.setPinnedIds(
                        FAVORITES_PIN_OWNER,
                        step1Stations.map { it.id }.toSet()
                    )

                    // Trigger on-demand live telemetry enrichment bypassing TTL on explicit refresh
                    enrichFavoritesWithTelemetry(step1Stations, forceRefresh = true)

                    if (userLat != null && userLon != null) {
                        executeRoutingPipeline(
                            stations = step1Stations,
                            userLat = userLat,
                            userLon = userLon,
                            forceRefresh = true
                        )
                    }
                } else {
                    val errorMsg = result.exceptionOrNull()?.message ?: "Không thể làm mới danh sách trạm"
                    _uiState.update { FavoritesUiState.Error(errorMsg) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _uiState.update { FavoritesUiState.Error(e.message ?: "Lỗi làm mới dữ liệu") }
            }
        }
        favoritesLoadJob = job
        return job
    }

    /**
     * Alias for [refresh] matching workflow conventions.
     */
    fun refreshFavorites(): Job = refresh()

    /**
     * Step 2: Asynchronous candidate batch routing and ETA sorting pipeline.
     *
     * Extracts candidates (up to 10 nearest valid stations), queries coordinator or cache,
     * enriches candidate stations with DrivingMetrics, and sorts with dual comparator:
     * Shortest ETA arrival time first, followed by Haversine straight-line distance.
     */
    fun executeRoutingPipeline(
        stations: List<Station>,
        userLat: Double,
        userLon: Double,
        forceRefresh: Boolean = false,
        cancelExisting: Boolean = true
    ): Job {
        if (cancelExisting) {
            routingJob?.cancel()
        }

        val job = viewModelScope.launch(ioDispatcher) {
            val validStations = stations.filterNot { it.latitude == 0.0 && it.longitude == 0.0 }
            if (validStations.isEmpty()) return@launch

            val candidateCount = minOf(validStations.size, MAX_CANDIDATE_STATIONS)
            val sortedByHaversine = withContext(defaultDispatcher) {
                DistanceCalculator.sortByDistance(validStations, userLat, userLon)
            }
            val candidates = sortedByHaversine.take(candidateCount)

            val candidateDestinations = candidates.map {
                RoutingDestination(
                    id = it.id,
                    latitude = it.latitude,
                    longitude = it.longitude
                )
            }

            val metricsMap = routingCoordinator.calculateRoutes(
                originLat = userLat,
                originLng = userLon,
                destinations = candidateDestinations,
                settings = prefsManager.settings.value,
                forceRefresh = forceRefresh
            )

            _uiState.update { currentState ->
                if (currentState is FavoritesUiState.Success) {
                    val patchedStations = currentState.stations.map { station ->
                        val metrics = metricsMap[station.id]
                        if (metrics != null) {
                            station.copy(drivingMetrics = metrics)
                        } else {
                            station
                        }
                    }
                    val sortedStations = sortStations(patchedStations)
                    currentState.copy(
                        stations = sortedStations,
                        selectedStationForDetail = sortedStations.find { it.id == currentState.selectedStationForDetail?.id }
                            ?: currentState.selectedStationForDetail
                    )
                } else {
                    currentState
                }
            }

            // Two-Way Station Synchronization: propagate routing metrics to active detail sheet if open
            val latestStations = (_uiState.value as? FavoritesUiState.Success)?.stations
            val currentDetailStation = stationDetailCoordinator.stationDetailState.value.station
            if (currentDetailStation != null && latestStations != null) {
                latestStations.find { it.id.equals(currentDetailStation.id, ignoreCase = true) }?.let { enriched ->
                    stationDetailCoordinator.updateStation(enriched)
                }
            }
            val currentSelected = _selectedStationForDetail.value
            if (currentSelected != null && latestStations != null) {
                latestStations.find { it.id == currentSelected.id }?.let { updated ->
                    _selectedStationForDetail.value = updated
                }
            }
        }

        routingJob = job
        return job
    }

    /**
     * Executes routing pipeline, synchronizing driving metrics with stationDetailCoordinator.
     */
    fun calculateDrivingRoutes(
        stations: List<Station>,
        userLat: Double,
        userLon: Double,
        forceRefresh: Boolean = false
    ): Job = executeRoutingPipeline(stations, userLat, userLon, forceRefresh)

    /**
     * Refreshes routing calculations for current stations using active coordinates.
     */
    fun refreshRouting(): Job {
        val currentState = _uiState.value
        if (currentState is FavoritesUiState.Success) {
            val coords = locationService?.latestCoordinates ?: currentCoordinates
            val userLat = coords?.first
            val userLon = coords?.second
            if (userLat != null && userLon != null) {
                return executeRoutingPipeline(
                    stations = currentState.stations,
                    userLat = userLat,
                    userLon = userLon,
                    forceRefresh = true
                )
            }
        }
        return Job().apply { complete() }
    }

    /**
     * Updates routing preferences, invalidates routing cache, and triggers a fresh routing calculation.
     */
    fun updateRoutingSettings(settings: RoutingSettings): Job {
        previousRoutingSettings = settings
        prefsManager.saveSettings(settings)
        invalidateRoutingCache()
        return refreshRouting()
    }

    /**
     * Proactively validates a Google Cloud Routes API key.
     */
    suspend fun validateGoogleApiKey(key: String): Result<Boolean> {
        return prefsManager.validateGoogleApiKey(key)
    }

    /**
     * Updates user location, handling GPS displacement invalidation (> 200m).
     */
    fun updateUserLocation(latitude: Double, longitude: Double): Job {
        if (lastProcessedCoordinates != null) {
            val displacement = DistanceCalculator.calculateDistanceMeters(
                lastProcessedCoordinates!!.first,
                lastProcessedCoordinates!!.second,
                latitude,
                longitude
            )
            if (displacement <= MIN_DISPLACEMENT_METERS) {
                return Job().apply { complete() }
            }
        }

        val previousCoords = currentCoordinates
        lastProcessedCoordinates = Pair(latitude, longitude)
        currentCoordinates = Pair(latitude, longitude)

        val currentState = _uiState.value
        if (currentState is FavoritesUiState.Success) {
            if (currentState.isRefreshing) {
                return Job().apply { complete() }
            }

            val displaced = previousCoords == null || DistanceCalculator.calculateDistanceMeters(
                previousCoords.first, previousCoords.second, latitude, longitude
            ) > MAX_DISPLACEMENT_METERS

            if (displaced) {
                routingJob?.cancel()
                val job = viewModelScope.launch(dispatcher) {
                    val step1Stations = withContext(defaultDispatcher) {
                        DistanceCalculator.sortByDistance(currentState.stations, latitude, longitude)
                    }
                    _uiState.update { state ->
                        if (state is FavoritesUiState.Success) {
                            state.copy(stations = step1Stations)
                        } else {
                            state
                        }
                    }
                    executeRoutingPipeline(
                        stations = step1Stations,
                        userLat = latitude,
                        userLon = longitude,
                        forceRefresh = true,
                        cancelExisting = false
                    ).join()
                }
                routingJob = job
                return job
            } else {
                return executeRoutingPipeline(
                    stations = currentState.stations,
                    userLat = latitude,
                    userLon = longitude,
                    forceRefresh = false
                )
            }
        }
        return Job().apply { complete() }
    }

    /**
     * Clears in-memory routing cache.
     */
    fun invalidateRoutingCache() {
        routingCoordinator.clearRoutingCache()
    }

    /**
     * Selects a station to display its detail modal sheet.
     */
    fun selectStationForDetail(station: Station) {
        _selectedStationForDetail.value = station
        _uiState.update { current ->
            if (current is FavoritesUiState.Success) {
                current.copy(selectedStationForDetail = station)
            } else {
                current
            }
        }
        stationDetailCoordinator.selectStationForDetail(station)
    }

    /**
     * Manually triggers refresh of live charging telemetry and 24h usage statistics.
     */
    fun refreshStationDetail(): Job? {
        return stationDetailCoordinator.refreshStationDetail()
    }

    /**
     * Dismisses the active station detail modal sheet.
     */
    fun dismissStationDetail() {
        _selectedStationForDetail.value = null
        _uiState.update { current ->
            if (current is FavoritesUiState.Success) {
                current.copy(selectedStationForDetail = null)
            } else {
                current
            }
        }
        stationDetailCoordinator.dismissStationDetail()
    }

    /**
     * Returns formatted Cookie header string for WebView session injection.
     */
    fun getCookieHeader(): String = authEngine.sessionManager.getCookieHeader()

    /**
     * Removes a station from the UI favorites list and routing cache.
     * Restores the station and detail selection if the repository operation fails and rolls back.
     */
    fun removeFavorite(stationId: String): Job {
        synchronized(toggleLock) {
            if (_togglingStationIds.value.contains(stationId)) {
                return removeJobs[stationId] ?: Job().apply { complete() }
            }
            _togglingStationIds.update { it + stationId }
        }

        val removedStation = (_uiState.value as? FavoritesUiState.Success)?.stations?.find { it.id == stationId }
        val removedSelected = _selectedStationForDetail.value?.takeIf { it.id == stationId }

        if (_selectedStationForDetail.value?.id == stationId) {
            _selectedStationForDetail.value = null
        }
        _uiState.update { currentState ->
            if (currentState is FavoritesUiState.Success) {
                val updated = currentState.stations.filter { it.id != stationId }
                val selected = if (currentState.selectedStationForDetail?.id == stationId) null else currentState.selectedStationForDetail
                currentState.copy(stations = updated, selectedStationForDetail = selected)
            } else {
                currentState
            }
        }
        val job = viewModelScope.launch(dispatcher, start = CoroutineStart.LAZY) {
            try {
                val result = repository.removeFavoriteStation(stationId)
                if (result.isFailure && removedStation != null) {
                    _uiState.update { currentState ->
                        if (currentState is FavoritesUiState.Success && currentState.stations.none { it.id == stationId }) {
                            val restoredStations = sortStations(currentState.stations + removedStation)
                            currentState.copy(
                                stations = restoredStations,
                                selectedStationForDetail = currentState.selectedStationForDetail ?: removedSelected
                            )
                        } else {
                            currentState
                        }
                    }
                    if (removedSelected != null && _selectedStationForDetail.value == null) {
                        _selectedStationForDetail.value = removedSelected
                    }
                }
            } finally {
                synchronized(toggleLock) {
                    _togglingStationIds.update { it - stationId }
                    removeJobs.remove(stationId)
                }
            }
        }
        removeJobs[stationId] = job
        job.start()
        return job
    }

    /**
     * Resets state back to [FavoritesUiState.LoggedOut] (e.g. to re-enter email).
     */
    fun backToEmailInput() {
        _uiState.update { FavoritesUiState.LoggedOut }
    }

    /**
     * Logs out user, clears session credentials, cancels background routing, and resets UI state.
     */
    fun logout(activityContext: android.content.Context? = null) {
        favoritesLoadJob?.cancel()
        routingJob?.cancel()
        telemetryEnrichmentJob?.cancel()
        invalidateRoutingCache()
        authEngine.logout()
        repository.clearOfflineCache()
        viewModelScope.launch {
            repository.firestoreFavoritesRepository?.clearForSignOut()
            authService?.signOut(activityContext)
        }
        pendingEmail = ""
        _selectedStationForDetail.value = null
        availabilityStore?.setPinnedIds(FAVORITES_PIN_OWNER, emptySet())
        stationDetailCoordinator.dismissStationDetail()
        currentCoordinates = null
        lastProcessedCoordinates = null
        if (repository.firestoreFavoritesRepository == null) {
            _uiState.update { FavoritesUiState.LoggedOut }
        }
    }

    private fun sortStations(stations: List<Station>): List<Station> {
        return stations.sortedWith(
            compareBy<Station> { station ->
                val metrics = station.drivingMetrics
                when {
                    metrics == null -> Long.MAX_VALUE
                    metrics.durationSeconds > 0L -> metrics.durationSeconds
                    metrics.distanceMeters > 0L -> {
                        (metrics.distanceMeters / (30.0 * 1000.0 / 3600.0)).roundToLong().coerceAtLeast(60L)
                    }
                    (station.distanceKm ?: 0.0) > 0.0 -> {
                        ((station.distanceKm!! * 1000.0) / (30.0 * 1000.0 / 3600.0)).roundToLong().coerceAtLeast(60L)
                    }
                    else -> 0L
                }
            }.thenBy(nullsLast()) { it.distanceKm }
        )
    }

    /**
     * Enriches favorite stations with live charging telemetry (powers, totalAvailablePlugs, totalPlugs)
     * using a Semaphore(3) throttler to protect cellular bandwidth, TTL freshness gating,
     * and per-station HERE EV API fallback.
     */
    fun enrichFavoritesWithTelemetry(
        stations: List<Station>? = null,
        forceRefresh: Boolean = false
    ): Job {
        telemetryEnrichmentJob?.cancel()
        val job = viewModelScope.launch(ioDispatcher) {
            val currentSuccess = _uiState.value as? FavoritesUiState.Success
            val targetStations = stations ?: currentSuccess?.stations ?: return@launch
            if (targetStations.isEmpty()) return@launch

            val now = timeProvider()
            val stationsToQuery = if (forceRefresh) {
                targetStations
            } else {
                targetStations.filter { st ->
                    val lastAt = telemetryLastEnrichedAt[st.id]
                    lastAt == null || (now - lastAt) >= TELEMETRY_TTL_MS
                }
            }
            if (stationsToQuery.isEmpty()) return@launch

            supervisorScope {
                val enrichmentJobs = stationsToQuery.map { station ->
                    launch {
                        telemetrySemaphore.withPermit {
                            try {
                                val isHereStation = station.id.startsWith("here_", ignoreCase = true)
                                val isAcOnly = station.powers.isNotEmpty() && !station.hasDcPorts()

                                var resolvedPorts: List<StationPortStatus>? = null

                                if (!isHereStation && !isAcOnly) {
                                    val snapshotResult = telemetryRepo.fetchStationTelemetrySnapshot(station)
                                    if (snapshotResult.isSuccess) {
                                        val portStatuses = snapshotResult.getOrThrow().portStatuses
                                        if (portStatuses.isNotEmpty()) {
                                            resolvedPorts = portStatuses
                                        }
                                    }
                                }

                                if (resolvedPorts.isNullOrEmpty()) {
                                    val hereClient = repository.hereEvApiClient
                                    if (hereClient != null && (station.latitude != 0.0 || station.longitude != 0.0)) {
                                        if (availabilityStore != null) {
                                            val rawHereResult = hereClient.fetchStationsRaw(
                                                latitude = station.latitude,
                                                longitude = station.longitude,
                                                radiusMeters = 1000,
                                                maxResults = 10
                                            )
                                            if (rawHereResult.isSuccess) {
                                                val candidates = rawHereResult.getOrThrow().allStations
                                                val cleanTarget = station.id.trim().lowercase()
                                                val targetNoPrefix = cleanTarget.removePrefix("c.")
                                                val matchedHere = candidates.firstOrNull { st ->
                                                    val cid = st.id.trim().lowercase()
                                                    val ccpo = st.cpoId?.trim()?.lowercase()
                                                    cid == cleanTarget ||
                                                        cid.removePrefix("c.") == targetNoPrefix ||
                                                        ccpo == cleanTarget ||
                                                        ccpo?.removePrefix("c.") == targetNoPrefix
                                                }
                                                if (matchedHere != null) {
                                                    val candidateSnap = StationAvailabilityAdapters.fromHereStation(
                                                        hereStation = matchedHere,
                                                        dcOnly = false,
                                                        carOnly = true,
                                                        fetchedAtMs = timeProvider()
                                                    )
                                                    availabilityStore.publish(candidateSnap)
                                                    val winning = availabilityStore.getSnapshot(candidateSnap.canonicalId)
                                                        ?: candidateSnap
                                                    if (isVerifiedSnapshot(winning)) {
                                                        resolvedPorts = StationAvailabilityAdapters.toPortStatuses(winning)
                                                    }
                                                }
                                            }
                                        } else {
                                            val hereResult = hereClient.fetchStationById(
                                                stationId = station.id,
                                                latitude = station.latitude,
                                                longitude = station.longitude,
                                                radiusMeters = 1000,
                                                dcOnly = false
                                            )
                                            if (hereResult.isSuccess) {
                                                val hereStation = hereResult.getOrNull()
                                                val herePorts = hereStation?.powers?.mapNotNull { power ->
                                                    val kw = (power.typeWatts / 1000).toInt()
                                                    if (kw > 0 && power.totalPlugs > 0) {
                                                        StationPortStatus(
                                                            kw = kw,
                                                            availablePorts = power.availablePlugs,
                                                            totalPorts = power.totalPlugs,
                                                            busyCount = maxOf(0, power.totalPlugs - power.availablePlugs),
                                                            powerWatts = power.typeWatts
                                                        )
                                                    } else {
                                                        null
                                                    }
                                                }.orEmpty()
                                                if (herePorts.isNotEmpty()) {
                                                    resolvedPorts = herePorts
                                                }
                                            }
                                        }
                                    }
                                }

                                if (!resolvedPorts.isNullOrEmpty()) {
                                    if (availabilityStore == null) {
                                        withContext(dispatcher) {
                                            updateStationWithTelemetry(station.id, resolvedPorts)
                                        }
                                    }
                                    telemetryLastEnrichedAt[station.id] = timeProvider()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // Non-blocking for resilient local display
                            }
                        }
                    }
                }
                enrichmentJobs.joinAll()
            }
        }
        telemetryEnrichmentJob = job
        return job
    }

    /**
     * Triggers live enrichment upon favorites tab activation.
     */
    fun onFavoritesTabActivated(): Job = enrichFavoritesWithTelemetry(forceRefresh = false)

    /**
     * Atomically updates a station in UI state with live telemetry port statuses.
     * Reconciles all reported kW tiers (updating existing tiers and inserting new tiers sorted descending)
     * and updates depotStatus coherently.
     */
    fun updateStationWithTelemetry(stationId: String, portStatuses: List<StationPortStatus>) {
        _uiState.update { currentState ->
            if (currentState !is FavoritesUiState.Success) return@update currentState
            val updatedStations = currentState.stations.map { station ->
                if (station.id == stationId) {
                    val updatedPowers = if (station.powers.isNotEmpty()) {
                        val portMap = portStatuses.associateBy { it.powerWatts.takeIf { w -> w > 0L } ?: (it.kw * 1000L) }
                        val existingWatts = mutableSetOf<Long>()
                        val mergedExisting = station.powers.map { power ->
                            val watts = power.typeWatts
                            val kw = (watts / 1000L).toInt()
                            existingWatts.add(watts)
                            val matchingStatus = portMap[watts]
                            if (matchingStatus != null) {
                                val label = power.label.ifBlank { "${kw}kW" }
                                power.copy(
                                    availablePlugs = matchingStatus.availablePorts.coerceIn(0, maxOf(0, matchingStatus.totalPorts)),
                                    totalPlugs = maxOf(0, matchingStatus.totalPorts),
                                    displayString = "$label: trống ${matchingStatus.availablePorts}/${matchingStatus.totalPorts} cổng"
                                )
                            } else {
                                power
                            }
                        }
                        val newlyDiscovered = portStatuses
                            .filter { status ->
                                val watts = status.powerWatts.takeIf { it > 0L } ?: (status.kw * 1000L)
                                watts > 0L && watts !in existingWatts
                            }
                            .map { status ->
                                val watts = status.powerWatts.takeIf { it > 0L } ?: (status.kw * 1000L)
                                val label = com.evcs.favorites.domain.availability.formatPowerWattsLabel(watts)
                                PowerPort(
                                    typeWatts = watts,
                                    label = label,
                                    availablePlugs = status.availablePorts.coerceIn(0, maxOf(0, status.totalPorts)),
                                    totalPlugs = maxOf(0, status.totalPorts),
                                    displayString = "$label: trống ${status.availablePorts}/${status.totalPorts} cổng"
                                )
                            }
                        (mergedExisting + newlyDiscovered).sortedByDescending { it.typeWatts }
                    } else {
                        portStatuses
                            .mapNotNull { status ->
                                val watts = status.powerWatts.takeIf { it > 0L } ?: (status.kw * 1000L)
                                if (watts <= 0L) null else watts to status
                            }
                            .sortedByDescending { it.first }
                            .map { (watts, status) ->
                                val label = com.evcs.favorites.domain.availability.formatPowerWattsLabel(watts)
                                PowerPort(
                                    typeWatts = watts,
                                    label = label,
                                    availablePlugs = status.availablePorts.coerceIn(0, maxOf(0, status.totalPorts)),
                                    totalPlugs = maxOf(0, status.totalPorts),
                                    displayString = "$label: trống ${status.availablePorts}/${status.totalPorts} cổng"
                                )
                            }
                    }

                    val totalAvailable = updatedPowers.sumOf { maxOf(0, it.availablePlugs) }
                    val totalPlugs = updatedPowers.sumOf { maxOf(0, it.totalPlugs) }

                    val updatedDepotStatus = when {
                        station.depotStatus.equals("Maintaining", ignoreCase = true) ||
                            station.depotStatus.equals("OutOfService", ignoreCase = true) -> station.depotStatus
                        totalAvailable > 0 -> "Normal"
                        totalPlugs > 0 -> "Occupied"
                        else -> station.depotStatus
                    }

                    station.copy(
                        powers = updatedPowers,
                        totalAvailablePlugs = totalAvailable,
                        totalPlugs = totalPlugs,
                        depotStatus = updatedDepotStatus
                    )
                } else {
                    station
                }
            }
            val updatedSelected = updatedStations.find { it.id == currentState.selectedStationForDetail?.id }
                ?: currentState.selectedStationForDetail

            currentState.copy(
                stations = updatedStations,
                selectedStationForDetail = updatedSelected
            )
        }

        val newlyUpdatedStation = (_uiState.value as? FavoritesUiState.Success)?.stations?.find { it.id == stationId }
            ?: _selectedStationForDetail.value?.takeIf { it.id == stationId }
            ?: stationDetailCoordinator.stationDetailState.value.station?.takeIf { it.id == stationId }

        val detailStation = stationDetailCoordinator.stationDetailState.value.station
        if (newlyUpdatedStation != null &&
            detailStation != null &&
            detailStation.id.equals(stationId, ignoreCase = true) &&
            (detailStation.powers != newlyUpdatedStation.powers ||
                detailStation.totalAvailablePlugs != newlyUpdatedStation.totalAvailablePlugs ||
                detailStation.totalPlugs != newlyUpdatedStation.totalPlugs ||
                detailStation.depotStatus != newlyUpdatedStation.depotStatus)
        ) {
            stationDetailCoordinator.updateStation(newlyUpdatedStation)
        }

        _selectedStationForDetail.update { currentSelected ->
            if (currentSelected?.id == stationId) {
                (_uiState.value as? FavoritesUiState.Success)?.stations?.find { it.id == stationId } ?: currentSelected
            } else {
                currentSelected
            }
        }
    }

    private fun persistResolvedFavoritePhotos(stationId: String, images: List<String>) {
        if (images.isEmpty()) return

        _uiState.update { currentState ->
            if (currentState !is FavoritesUiState.Success) return@update currentState
            val updatedStations = currentState.stations.map { station ->
                if (station.id.equals(stationId, ignoreCase = true) && station.images.isEmpty()) {
                    station.copy(
                        images = images,
                        image = station.image ?: images.firstOrNull()
                    )
                } else {
                    station
                }
            }
            val updatedSelected = currentState.selectedStationForDetail?.let { selected ->
                updatedStations.find { it.id.equals(selected.id, ignoreCase = true) } ?: selected
            }
            currentState.copy(
                stations = updatedStations,
                selectedStationForDetail = updatedSelected
            )
        }

        _selectedStationForDetail.update { currentSelected ->
            if (currentSelected != null && currentSelected.id.equals(stationId, ignoreCase = true) && currentSelected.images.isEmpty()) {
                currentSelected.copy(
                    images = images,
                    image = currentSelected.image ?: images.firstOrNull()
                )
            } else {
                currentSelected
            }
        }

        viewModelScope.launch(ioDispatcher) {
            repository.updateFavoriteStationPhotos(stationId, images)
        }
    }

    private fun mergeRepoStationWithInMemory(repoStation: Station, existing: Station): Station {
        val keepExistingTelemetry = existing.hasLiveTelemetry && !repoStation.hasLiveTelemetry
        val mergedPowers = when {
            keepExistingTelemetry -> existing.powers
            repoStation.powers.isNotEmpty() -> repoStation.powers
            else -> existing.powers
        }
        val mergedAvailable = when {
            keepExistingTelemetry -> existing.totalAvailablePlugs
            repoStation.hasLiveTelemetry -> repoStation.totalAvailablePlugs
            else -> existing.totalAvailablePlugs
        }
        val mergedTotal = when {
            keepExistingTelemetry -> existing.totalPlugs
            repoStation.hasLiveTelemetry -> repoStation.totalPlugs
            else -> existing.totalPlugs
        }
        val mergedDepotStatus = when {
            keepExistingTelemetry -> existing.depotStatus
            !repoStation.depotStatus.equals("Unknown", ignoreCase = true) -> repoStation.depotStatus
            else -> existing.depotStatus
        }
        val mergedImages = repoStation.images.ifEmpty { existing.images }
        val mergedImage = repoStation.image ?: existing.image ?: mergedImages.firstOrNull()
        val mergedName = if (
            EvcsStationNameResolver.isGenericStationName(repoStation.name) &&
            !EvcsStationNameResolver.isGenericStationName(existing.name)
        ) {
            existing.name
        } else {
            repoStation.name.ifBlank { existing.name }
        }
        return repoStation.copy(
            name = mergedName,
            address = repoStation.address.ifBlank { existing.address },
            powers = mergedPowers,
            totalAvailablePlugs = mergedAvailable,
            totalPlugs = mergedTotal,
            depotStatus = mergedDepotStatus,
            images = mergedImages,
            image = mergedImage,
            drivingMetrics = existing.drivingMetrics ?: repoStation.drivingMetrics,
            distanceKm = existing.distanceKm ?: repoStation.distanceKm
        )
    }

    private fun projectStationsFromStore(stations: List<Station>): List<Station> {
        val store = availabilityStore ?: return stations
        val snapshotMap = store.snapshots.value
        if (snapshotMap.isEmpty() || stations.isEmpty()) return stations
        return stations.map { station ->
            val snap = snapshotMap[canonicalStationId(station.id)]
            if (snap != null && isVerifiedSnapshot(snap)) {
                projectStationPreservingMeta(station, snap)
            } else {
                station
            }
        }
    }

    private fun isVerifiedSnapshot(snapshot: StationAvailabilitySnapshot): Boolean {
        return snapshot.validity.isLiveUsable && (
            snapshot.tiers.any { it.hasVerifiedTelemetry && it.totalCount > 0 } ||
                snapshot.depotStatus.blocksAvailability
            )
    }

    private fun projectStationPreservingMeta(
        station: Station,
        snapshot: StationAvailabilitySnapshot
    ): Station {
        val projected = StationAvailabilityAdapters.projectToStation(station, snapshot)
        return projected.copy(
            images = station.images,
            image = station.image,
            drivingMetrics = station.drivingMetrics,
            distanceKm = station.distanceKm,
            name = station.name,
            address = station.address
        )
    }

    override fun onCleared() {
        super.onCleared()
        favoritesLoadJob?.cancel()
        routingJob?.cancel()
        telemetryEnrichmentJob?.cancel()
        removeJobs.clear()
        availabilityStore?.setPinnedIds(FAVORITES_PIN_OWNER, emptySet())
        stationDetailCoordinator.dismissStationDetail()
    }

    companion object {
        const val FAVORITES_PIN_OWNER = "favorites"
        const val CACHE_TTL_MS = 180_000L // 3 minutes
        const val TELEMETRY_TTL_MS = 60_000L // 60 seconds
        const val MIN_DISPLACEMENT_METERS = 20.0
        const val MAX_DISPLACEMENT_METERS = 200.0
        const val MAX_CANDIDATE_STATIONS = 10

        fun provideFactory(
            repository: EvcsRepository,
            authEngine: AuthEngine,
            authService: AuthService? = null,
            locationService: LocationService? = null,
            routingPreferencesManager: RoutingPreferencesManager? = null,
            routingCoordinator: MultiTierRoutingCoordinator = MultiTierRoutingCoordinator(),
            telemetryRepository: EvcsTelemetryRepository? = null,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
            stationNameResolver: EvcsStationNameResolver? = null,
            photoProvider: StationPhotoProvider? = null,
            availabilityStore: StationAvailabilityStore? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return FavoritesViewModel(
                    repository = repository,
                    authEngine = authEngine,
                    authService = authService,
                    locationService = locationService,
                    dispatcher = Dispatchers.Main,
                    routingPreferencesManager = routingPreferencesManager,
                    routingCoordinator = routingCoordinator,
                    telemetryRepository = telemetryRepository,
                    ioDispatcher = ioDispatcher,
                    defaultDispatcher = defaultDispatcher,
                    stationNameResolver = stationNameResolver,
                    photoProvider = photoProvider,
                    availabilityStore = availabilityStore
                ) as T
            }
        }
    }
}
