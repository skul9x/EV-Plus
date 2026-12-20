package com.evcs.favorites.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.auth.SessionManager
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.repository.EvcsRepository
import com.evcs.favorites.data.preferences.NearbyFilterPreferences
import com.evcs.favorites.data.preferences.SmartFilterPreferences
import com.evcs.favorites.data.routing.MultiTierRoutingCoordinator
import com.evcs.favorites.data.routing.RoutingDestination
import com.evcs.favorites.data.routing.RoutingPreferencesManager
import com.evcs.favorites.data.logging.AppDebugLogger
import com.evcs.favorites.data.logging.DebugLogLevel
import com.evcs.favorites.data.logging.DebugLogTag
import com.evcs.favorites.data.routing.RoutingSettings
import com.evcs.favorites.data.network.here.HereEvApiClient
import com.evcs.favorites.domain.availability.StationAvailabilityAdapters
import com.evcs.favorites.domain.availability.StationAvailabilitySnapshot
import com.evcs.favorites.domain.availability.StationAvailabilityStore
import com.evcs.favorites.domain.availability.canonicalStationId
import com.evcs.favorites.domain.filter.NearbyStationFilter
import com.evcs.favorites.domain.location.DistanceCalculator
import com.evcs.favorites.domain.location.LocationService
import com.evcs.favorites.domain.photo.StationPhotoProvider
import com.evcs.favorites.domain.model.CustomFilterConfig
import com.evcs.favorites.domain.model.CustomFilterMode
import com.evcs.favorites.domain.model.DcWattageTier
import com.evcs.favorites.domain.model.QuickChipOption
import com.evcs.favorites.data.repository.EvcsTelemetryRepository
import com.evcs.favorites.data.telemetry.EvcsTelemetryDataSource
import com.evcs.favorites.focus.EvcsStationNameResolver
import com.evcs.favorites.ui.state.StationDetailUiState
import com.evcs.favorites.domain.model.SmartFilterMode
import com.evcs.favorites.domain.model.WattageOption
import com.evcs.favorites.ui.components.NearbyUiHelper
import com.evcs.favorites.ui.components.RefreshTriggerType
import com.evcs.favorites.ui.state.NearbyUiEvent
import com.evcs.favorites.ui.state.NearbyUiState
import com.evcs.favorites.util.DebounceHelper
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ViewModel orchestrating the Nearby Charging Stations feature.
 *
 * Responsibilities:
 * - On-demand GPS location acquisition via [LocationService.getFreshLocation] (no idle/driving GPS polling).
 * - Raw nearby station retrieval from [EvcsRepository.searchNearbyVinFast].
 * - Instant client-side wattage and port availability filtering via [NearbyStationFilter].
 * - Top 10 nearest stations extraction via Haversine calculation.
 * - Targeted driving metrics dispatch strictly for the Top 10 nearest stations via [MultiTierRoutingCoordinator].
 * - Cloud favorites toggle with authentication guard and two-way state synchronization.
 * - Zero-login live telemetry and authentic EVCS name resolution via HERE Maps EV API hybrid pipeline.
 */
class NearbyViewModel(
    private val repository: EvcsRepository,
    private val sessionManager: SessionManager,
    private val locationService: LocationService,
    private val routingPreferencesManager: RoutingPreferencesManager? = null,
    private val routingCoordinator: MultiTierRoutingCoordinator = MultiTierRoutingCoordinator(),
    private val filterPreferences: NearbyFilterPreferences? = null,
    private val smartFilterPreferences: SmartFilterPreferences? = null,
    telemetryRepository: EvcsTelemetryRepository? = null,
    private val hereEvApiClient: HereEvApiClient? = null,
    private val stationNameResolver: EvcsStationNameResolver? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = if (ioDispatcher === Dispatchers.IO) Dispatchers.Default else ioDispatcher,
    private val routingDebounceMs: Long = 600L,
    private val photoProvider: StationPhotoProvider? = null,
    private val availabilityStore: StationAvailabilityStore? = null
) : ViewModel() {

    private val hereClient: HereEvApiClient = hereEvApiClient ?: HereEvApiClient(
        stationNameResolver = stationNameResolver
    )
    private val nameResolver: EvcsStationNameResolver? = stationNameResolver

    private val telemetryRepo: EvcsTelemetryRepository = telemetryRepository ?: EvcsTelemetryRepository(
        dataSource = EvcsTelemetryDataSource(sessionManager = sessionManager, ioDispatcher = ioDispatcher),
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
            viewModelScope.launch(ioDispatcher) {
                repository.updateFavoriteStationPhotos(station.id, images)
            }
        },
        availabilityStore = availabilityStore
    )

    val stationDetailState: StateFlow<StationDetailUiState> = stationDetailCoordinator.stationDetailState

    private val prefsManager: RoutingPreferencesManager =
        routingPreferencesManager ?: RoutingPreferencesManager(storage = InMemorySessionStorage())

    val routingSettings: StateFlow<RoutingSettings> = prefsManager.settings

    private var previousRoutingSettings: RoutingSettings = prefsManager.settings.value

    private val filterPrefs: NearbyFilterPreferences =
        filterPreferences ?: NearbyFilterPreferences(storage = InMemorySessionStorage())

    private val smartFilterPrefs: SmartFilterPreferences =
        smartFilterPreferences ?: SmartFilterPreferences(storage = InMemorySessionStorage())

    private val rawInitialSmartMode: SmartFilterMode = smartFilterPrefs.getActiveFilterMode()
    private val initialDcTier: DcWattageTier? = smartFilterPrefs.getSelectedDcTier()
    private val initialCustomConfig: CustomFilterConfig? = smartFilterPrefs.getCustomConfig()

    private val initialSmartMode: SmartFilterMode = when {
        rawInitialSmartMode == SmartFilterMode.DC && initialDcTier == null -> {
            smartFilterPrefs.saveActiveFilterMode(SmartFilterMode.NONE)
            smartFilterPrefs.saveSelectedDcTier(null)
            SmartFilterMode.NONE
        }
        rawInitialSmartMode == SmartFilterMode.CUSTOM && (initialCustomConfig == null || !initialCustomConfig.isValid()) -> {
            smartFilterPrefs.saveActiveFilterMode(SmartFilterMode.NONE)
            SmartFilterMode.NONE
        }
        else -> rawInitialSmartMode
    }
    private val initialDcVisible: Boolean = initialSmartMode == SmartFilterMode.DC && initialDcTier != null

    private val initialSelectedWattages: Set<WattageOption> = if (initialSmartMode != SmartFilterMode.NONE) {
        filterPrefs.clear()
        emptySet()
    } else {
        filterPrefs.getSelectedWattages()
    }

    private val _uiState = MutableStateFlow(
        NearbyUiState(
            favoriteStationIds = repository.favoriteIdsState.value,
            selectedWattages = initialSelectedWattages,
            activeFilterMode = initialSmartMode,
            selectedDcTier = if (initialSmartMode == SmartFilterMode.DC) initialDcTier else null,
            isDcSubFilterVisible = initialDcVisible,
            savedCustomConfig = initialCustomConfig
        )
    )
    val uiState: StateFlow<NearbyUiState> = _uiState.asStateFlow()

    private val _togglingStationIds = MutableStateFlow<Set<String>>(emptySet())
    val togglingStationIds: StateFlow<Set<String>> = _togglingStationIds.asStateFlow()

    private val toggleJobs = ConcurrentHashMap<String, Job>()

    internal var toastDebounceHelper: DebounceHelper = DebounceHelper(intervalMs = 300L)
    private var lastToastMessage: String? = null
    private var lastToastTimestamp: Long = 0L

    private suspend fun emitToastDebounced(message: String) {
        val now = System.currentTimeMillis()
        if (message == lastToastMessage && (now - lastToastTimestamp) < 500L) {
            return
        }
        if (toastDebounceHelper.runIfAllowed { }) {
            lastToastMessage = message
            lastToastTimestamp = now
            _events.send(NearbyUiEvent.ShowToast(message))
        }
    }

    fun resetToastDebounceForTesting() {
        lastToastMessage = null
        lastToastTimestamp = 0L
        toastDebounceHelper.reset()
    }

    private val _events = Channel<NearbyUiEvent>(Channel.BUFFERED)
    val events: Flow<NearbyUiEvent> = _events.receiveAsFlow()

    var scanJob: Job? = null
        private set

    var routingJob: Job? = null
        private set

    var routingDebounceJob: Job? = null
        private set

    var acDiscoveryJob: Job? = null
        private set

    var acEnrichmentJob: Job? = null
        private set

    private var dcNameEnrichmentJob: Job? = null

    /**
     * Checks if the active filter represents AC charging mode:
     * either SmartFilterMode.AC or QuickChipOption.AC in CustomFilterMode.QUICK_CHIP.
     */
    fun isAcModeActive(
        mode: SmartFilterMode = _uiState.value.activeFilterMode,
        config: CustomFilterConfig? = _uiState.value.savedCustomConfig ?: smartFilterPrefs.getCustomConfig()
    ): Boolean {
        return mode == SmartFilterMode.AC ||
                (mode == SmartFilterMode.CUSTOM &&
                 config?.mode == CustomFilterMode.QUICK_CHIP &&
                 config.quickChip == QuickChipOption.AC)
    }

    init {
        // Observe repository favorite IDs to keep UI state automatically in sync
        viewModelScope.launch(dispatcher) {
            repository.favoriteIdsState.collect { ids ->
                _uiState.update { it.copy(favoriteStationIds = ids) }
            }
        }

        // Observe canonical SSOT availability store and project atomically onto rawStations & top10DisplayStations
        if (availabilityStore != null) {
            viewModelScope.launch(dispatcher) {
                try {
                    availabilityStore.snapshots.collect { snapshotMap ->
                        if (snapshotMap.isEmpty()) return@collect
                        _uiState.update { state ->
                            if (state.rawStations.isEmpty() && state.top10DisplayStations.isEmpty()) {
                                return@update state
                            }
                            var rawChanged = false
                            val projectedRaw = state.rawStations.map { station ->
                                val snap = snapshotMap[canonicalStationId(station.id)]
                                if (snap != null && isVerifiedSnapshot(snap)) {
                                    val projected = projectStationPreservingMeta(station, snap)
                                    if (projected != station) {
                                        rawChanged = true
                                        projected
                                    } else {
                                        station
                                    }
                                } else {
                                    station
                                }
                            }
                            var top10Changed = false
                            val projectedTop10 = state.top10DisplayStations.map { station ->
                                val snap = snapshotMap[canonicalStationId(station.id)]
                                if (snap != null && isVerifiedSnapshot(snap)) {
                                    val projected = projectStationPreservingMeta(station, snap)
                                    if (projected != station) {
                                        top10Changed = true
                                        projected
                                    } else {
                                        station
                                    }
                                } else {
                                    station
                                }
                            }
                            if (!rawChanged && !top10Changed) {
                                state
                            } else {
                                state.copy(
                                    rawStations = if (rawChanged) projectedRaw else state.rawStations,
                                    top10DisplayStations = if (top10Changed) projectedTop10 else state.top10DisplayStations
                                )
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }

        // Observe routing preferences changes
        viewModelScope.launch(dispatcher) {
            prefsManager.settings.collect { newSettings ->
                val engineChanged = newSettings.preferredEngine != previousRoutingSettings.preferredEngine
                val keyChanged = newSettings.googleApiKey != previousRoutingSettings.googleApiKey
                val osrmUrlChanged = newSettings.customOsrmServerUrl != previousRoutingSettings.customOsrmServerUrl
                val fallbackChanged = newSettings.autoFallbackEnabled != previousRoutingSettings.autoFallbackEnabled
                val fallbackOrderChanged = newSettings.fallbackOrder != previousRoutingSettings.fallbackOrder

                if (engineChanged || keyChanged || osrmUrlChanged || fallbackChanged || fallbackOrderChanged) {
                    previousRoutingSettings = newSettings
                    routingCoordinator.clearRoutingCache()
                    if (_uiState.value.top10DisplayStations.isNotEmpty() &&
                        _uiState.value.userLatitude != null &&
                        _uiState.value.userLongitude != null
                    ) {
                        recalculateRouting(newSettings)
                    }
                }
            }
        }
    }

    /**
     * Initiates manual on-demand GPS scanning for nearby VinFast stations.
     *
     * 1. Checks location permission; emits [NearbyUiEvent.RequestLocationPermission] if not granted.
     * 2. Sets [NearbyUiState.isLocating] to true and acquires fresh GPS fix.
     * 3. Sets [NearbyUiState.isSearching] to true and queries [EvcsRepository.searchNearbyVinFast].
     * 4. Updates raw stations and dispatches filter and Top 10 routing pipeline.
     */
    fun scanNearbyStations(): Job {
        scanJob?.let { activeJob ->
            if (activeJob.isActive && (_uiState.value.isLocating || _uiState.value.isSearching || _uiState.value.isLoading)) {
                return activeJob
            }
        }
        scanJob?.cancel()
        routingJob?.cancel()
        routingDebounceJob?.cancel()
        acDiscoveryJob?.cancel()
        acEnrichmentJob?.cancel()
        dcNameEnrichmentJob?.cancel()

        val job = viewModelScope.launch(dispatcher) {
            try {
                if (!locationService.hasLocationPermission()) {
                    _events.send(NearbyUiEvent.RequestLocationPermission)
                    return@launch
                }

                _uiState.update { it.copy(isLocating = true, errorMessage = null) }

                val location = locationService.getFreshLocation()
                if (location == null) {
                    _uiState.update {
                        it.copy(
                            isLocating = false,
                            isSearching = false,
                            isLoading = false,
                            errorMessage = "Không thể lấy vị trí hiện tại. Vui lòng kiểm tra GPS và thử lại."
                        )
                    }
                    return@launch
                }

                val lat = location.latitude
                val lon = location.longitude

                if (isAcModeActive()) {
                    _uiState.update {
                        it.copy(
                            isLocating = false,
                            isSearching = false,
                            userLatitude = lat,
                            userLongitude = lon,
                            hasSearched = true,
                            isLoading = true,
                            errorMessage = null
                        )
                    }
                    executeAcHybridPipeline(lat, lon, triggerType = RefreshTriggerType.USER_REFRESH)
                } else {
                    _uiState.update {
                        it.copy(
                            isLocating = false,
                            isSearching = true,
                            isLoading = false,
                            userLatitude = lat,
                            userLongitude = lon,
                            errorMessage = null
                        )
                    }

                    val searchResult = repository.searchNearbyVinFast(lat, lon)
                    if (searchResult.isFailure) {
                        _uiState.update {
                            it.copy(
                                isSearching = false,
                                errorMessage = searchResult.exceptionOrNull()?.message ?: "Lỗi tải trạm sạc quanh đây"
                            )
                        }
                        return@launch
                    }

                    val raw = projectStationsFromStore(searchResult.getOrThrow())
                    _uiState.update {
                        it.copy(
                            rawStations = raw,
                            hasSearched = true,
                            isSearching = false
                        )
                    }

                    executeFilterAndRoutingPipeline(
                        rawStations = raw,
                        userLat = lat,
                        userLon = lon,
                        selectedWattages = _uiState.value.selectedWattages,
                        debounce = false
                    )
                }
            } finally {
                _uiState.update {
                    it.copy(
                        isLocating = false,
                        isSearching = false,
                        isLoading = false
                    )
                }
            }
        }
        scanJob = job
        return job
    }

    /**
     * Toggles a wattage rating filter chip (e.g. 250kW, 60kW, etc.).
     * Adds or removes [option] from [NearbyUiState.selectedWattages], then re-executes
     * the filtering pipeline to extract a fresh Top 10 and re-calculates driving routes.
     */
    fun toggleWattageFilter(option: WattageOption): Job? {
        val currentSelected = _uiState.value.selectedWattages.toMutableSet()
        if (currentSelected.contains(option)) {
            currentSelected.remove(option)
        } else {
            currentSelected.add(option)
        }
        val newSelected = currentSelected.toSet()
        _uiState.update { it.copy(selectedWattages = newSelected) }
        viewModelScope.launch(ioDispatcher) {
            filterPrefs.saveSelectedWattages(newSelected)
        }

        val lat = _uiState.value.userLatitude
        val lon = _uiState.value.userLongitude
        val raw = _uiState.value.rawStations

        if (lat != null && lon != null && _uiState.value.hasSearched) {
            routingJob?.cancel()
            val job = viewModelScope.launch(dispatcher) {
                executeFilterAndRoutingPipeline(
                    rawStations = raw,
                    userLat = lat,
                    userLon = lon,
                    selectedWattages = newSelected,
                    triggerType = RefreshTriggerType.FILTER_CHANGE
                )
            }
            routingJob = job
            return job
        }
        return null
    }

    /**
     * Clears all selected wattage filters and re-executes the filtering/routing pipeline.
     */
    fun clearWattageFilters(): Job? {
        if (_uiState.value.selectedWattages.isEmpty()) return null
        _uiState.update { it.copy(selectedWattages = emptySet()) }
        viewModelScope.launch(ioDispatcher) {
            filterPrefs.clear()
        }

        val lat = _uiState.value.userLatitude
        val lon = _uiState.value.userLongitude
        val raw = _uiState.value.rawStations

        if (lat != null && lon != null && _uiState.value.hasSearched) {
            routingJob?.cancel()
            val job = viewModelScope.launch(dispatcher) {
                executeFilterAndRoutingPipeline(
                    rawStations = raw,
                    userLat = lat,
                    userLon = lon,
                    selectedWattages = emptySet(),
                    triggerType = RefreshTriggerType.FILTER_CHANGE
                )
            }
            routingJob = job
            return job
        }
        return null
    }

    /**
     * Toggles AC filter mode.
     * If AC active, resets to NONE; if not active, sets to AC and triggers pipeline.
     */
    fun toggleAcFilter(): Job? {
        val isAcActive = _uiState.value.activeFilterMode == SmartFilterMode.AC
        val newMode = if (isAcActive) SmartFilterMode.NONE else SmartFilterMode.AC
        _uiState.update {
            it.copy(
                activeFilterMode = newMode,
                isDcSubFilterVisible = false,
                selectedDcTier = null,
                selectedWattages = emptySet()
            )
        }
        viewModelScope.launch(ioDispatcher) {
            filterPrefs.clear()
            smartFilterPrefs.saveActiveFilterMode(newMode)
            smartFilterPrefs.saveSelectedDcTier(null)
        }
        return triggerFilterPipeline(RefreshTriggerType.FILTER_CHANGE)
    }

    /**
     * Enters DC mode: sets isDcSubFilterVisible = true, activeFilterMode = DC,
     * without filtering until a tier is selected.
     */
    fun enterDcMode() {
        _uiState.update {
            it.copy(
                isDcSubFilterVisible = true,
                activeFilterMode = SmartFilterMode.DC,
                selectedDcTier = null,
                selectedWattages = emptySet()
            )
        }
        viewModelScope.launch(ioDispatcher) {
            filterPrefs.clear()
            smartFilterPrefs.saveActiveFilterMode(SmartFilterMode.DC)
            smartFilterPrefs.saveSelectedDcTier(null)
        }
        if (_uiState.value.rawStations.isNotEmpty()) {
            triggerFilterPipeline(RefreshTriggerType.FILTER_CHANGE)
        }
    }

    /**
     * Exits DC mode: sets isDcSubFilterVisible = false, resets selectedDcTier = null,
     * sets activeFilterMode = NONE, and triggers pipeline with unfiltered stations.
     */
    fun exitDcMode(): Job? {
        _uiState.update {
            it.copy(
                isDcSubFilterVisible = false,
                selectedDcTier = null,
                activeFilterMode = SmartFilterMode.NONE,
                selectedWattages = emptySet()
            )
        }
        viewModelScope.launch(ioDispatcher) {
            filterPrefs.clear()
            smartFilterPrefs.saveActiveFilterMode(SmartFilterMode.NONE)
            smartFilterPrefs.saveSelectedDcTier(null)
        }
        return triggerFilterPipeline(RefreshTriggerType.FILTER_CHANGE)
    }

    /**
     * Selects DC wattage tier, updates preferences, and triggers filter pipeline.
     */
    fun selectDcTier(tier: DcWattageTier): Job? {
        _uiState.update {
            it.copy(
                selectedDcTier = tier,
                activeFilterMode = SmartFilterMode.DC,
                isDcSubFilterVisible = true,
                selectedWattages = emptySet()
            )
        }
        viewModelScope.launch(ioDispatcher) {
            filterPrefs.clear()
            smartFilterPrefs.saveActiveFilterMode(SmartFilterMode.DC)
            smartFilterPrefs.saveSelectedDcTier(tier)
        }
        return triggerFilterPipeline(RefreshTriggerType.FILTER_CHANGE)
    }

    /**
     * Applies custom filter if configured. If not configured, prompts user to configure.
     */
    fun applyCustomFilter(): Job? {
        if (smartFilterPrefs.hasCustomConfig()) {
            val config = smartFilterPrefs.getCustomConfig()
            filterPrefs.clear()
            _uiState.update {
                it.copy(
                    activeFilterMode = SmartFilterMode.CUSTOM,
                    isDcSubFilterVisible = false,
                    selectedDcTier = null,
                    savedCustomConfig = config,
                    showCustomConfigPrompt = false,
                    selectedWattages = emptySet()
                )
            }
            smartFilterPrefs.saveActiveFilterMode(SmartFilterMode.CUSTOM)
            smartFilterPrefs.saveSelectedDcTier(null)
            return triggerFilterPipeline(RefreshTriggerType.FILTER_CHANGE)
        } else {
            _uiState.update {
                it.copy(showCustomConfigPrompt = true)
            }
            return null
        }
    }

    /**
     * Persists new custom configuration and directly applies CUSTOM mode.
     */
    fun saveAndApplyCustomFilter(config: CustomFilterConfig): Job? {
        _uiState.update {
            it.copy(
                savedCustomConfig = config,
                activeFilterMode = SmartFilterMode.CUSTOM,
                isDcSubFilterVisible = false,
                selectedDcTier = null,
                showCustomConfigPrompt = false,
                selectedWattages = emptySet()
            )
        }
        viewModelScope.launch(ioDispatcher) {
            filterPrefs.clear()
            smartFilterPrefs.saveCustomConfig(config)
            smartFilterPrefs.saveActiveFilterMode(SmartFilterMode.CUSTOM)
            smartFilterPrefs.saveSelectedDcTier(null)
        }
        return triggerFilterPipeline(RefreshTriggerType.FILTER_CHANGE)
    }

    /**
     * Dismisses the custom config prompt dialog.
     */
    fun dismissCustomPrompt() {
        _uiState.update { it.copy(showCustomConfigPrompt = false) }
    }

    /**
     * Resets smart filter to NONE and refreshes pipeline.
     */
    fun clearSmartFilter(): Job? {
        _uiState.update {
            it.copy(
                activeFilterMode = SmartFilterMode.NONE,
                selectedDcTier = null,
                isDcSubFilterVisible = false,
                selectedWattages = emptySet()
            )
        }
        viewModelScope.launch(ioDispatcher) {
            filterPrefs.clear()
            smartFilterPrefs.saveActiveFilterMode(SmartFilterMode.NONE)
            smartFilterPrefs.saveSelectedDcTier(null)
        }
        return triggerFilterPipeline(RefreshTriggerType.FILTER_CHANGE)
    }

    /**
     * Clears all active filters (smart filter or wattage filters).
     */
    fun clearFilters(): Job? = clearSmartFilter()


    /**
     * Toggles favorite status for a station.
     *
     * Guards:
     * - If user is unauthenticated ([SessionManager.hasAuthCookie] is false), emits [NearbyUiEvent.ShowLoginRequired].
     * - If authenticated, toggles favorite via [EvcsRepository] and emits [NearbyUiEvent.ShowToast].
     */
    fun toggleFavorite(station: Station): Job {
        if (_togglingStationIds.value.contains(station.id)) {
            return toggleJobs[station.id] ?: Job().apply { complete() }
        }

        if (repository.firestoreFavoritesRepository == null && !sessionManager.hasAuthCookie()) {
            return viewModelScope.launch(dispatcher) {
                _events.send(NearbyUiEvent.ShowLoginRequired(station.name))
            }
        }

        _togglingStationIds.update { it + station.id }
        _uiState.update { it.copy(togglingStationIds = _togglingStationIds.value) }

        val job = viewModelScope.launch(dispatcher) {
            try {
                val isFavorite = _uiState.value.favoriteStationIds.contains(station.id)
                val result = if (isFavorite) {
                    repository.removeFavoriteStation(station.id)
                } else {
                    repository.addFavoriteStation(station)
                }

                if (result.isSuccess) {
                    val msg = if (isFavorite) {
                        "Đã xóa khỏi danh sách yêu thích"
                    } else {
                        "Đã thêm vào danh sách yêu thích"
                    }
                    emitToastDebounced(msg)
                } else {
                    val errorMsg = result.exceptionOrNull()?.message ?: "Thao tác không thành công"
                    emitToastDebounced(errorMsg)
                }
            } finally {
                _togglingStationIds.update { it - station.id }
                _uiState.update { it.copy(togglingStationIds = _togglingStationIds.value) }
                toggleJobs.remove(station.id)
            }
        }
        toggleJobs[station.id] = job
        return job
    }

    /**
     * Selects a station to display its native detail bottom sheet.
     */
    fun selectStationForDetail(station: Station): Job {
        return stationDetailCoordinator.selectStationForDetail(station)
    }

    /**
     * Manually refreshes live charging telemetry and 24h usage statistics for the selected station.
     */
    fun refreshStationDetail(): Job? {
        return stationDetailCoordinator.refreshStationDetail()
    }

    /**
     * Dismisses the active station detail modal sheet.
     */
    fun dismissStationDetail() {
        stationDetailCoordinator.dismissStationDetail()
    }

    /**
     * Refreshes nearby stations with explicit user or passive trigger flag.
     */
    fun refreshNearbyStations(isUserRefresh: Boolean = true): Job {
        val trigger = if (isUserRefresh) RefreshTriggerType.USER_REFRESH else RefreshTriggerType.PASSIVE_BACKGROUND
        return refresh(trigger)
    }

    /**
     * Handles real-time automotive GPS location updates (e.g. driving movements or hardware GPS callbacks).
     * Updates user coordinates, triggers fresh discovery via repository (which degrades gracefully to fallback
     * when EVCS is in cooldown), and updates the station list and driving routes.
     */
    fun onLocationUpdated(latitude: Double, longitude: Double): Job {
        val prevLat = _uiState.value.userLatitude
        val prevLon = _uiState.value.userLongitude
        scanJob?.let { activeJob ->
            if (activeJob.isActive && prevLat != null && prevLon != null) {
                val movedMeters = DistanceCalculator.calculateDistanceMeters(prevLat, prevLon, latitude, longitude)
                if (movedMeters < 20.0) {
                    return activeJob
                }
            }
        }
        scanJob?.cancel()
        routingJob?.cancel()
        routingDebounceJob?.cancel()
        acDiscoveryJob?.cancel()
        acEnrichmentJob?.cancel()
        dcNameEnrichmentJob?.cancel()

        val job = viewModelScope.launch(dispatcher) {
            try {
                if (isAcModeActive()) {
                    _uiState.update {
                        it.copy(
                            userLatitude = latitude,
                            userLongitude = longitude,
                            isLocating = false,
                            isSearching = false,
                            hasSearched = true,
                            isLoading = true,
                            errorMessage = null
                        )
                    }
                    executeAcHybridPipeline(latitude, longitude, triggerType = RefreshTriggerType.PASSIVE_BACKGROUND)
                } else {
                    _uiState.update {
                        it.copy(
                            userLatitude = latitude,
                            userLongitude = longitude,
                            isLocating = false,
                            isSearching = true,
                            isLoading = false,
                            errorMessage = null
                        )
                    }

                    val searchResult = repository.searchNearbyVinFast(latitude, longitude)
                    if (searchResult.isFailure) {
                        _uiState.update {
                            it.copy(
                                isSearching = false,
                                errorMessage = searchResult.exceptionOrNull()?.message ?: "Lỗi tải trạm sạc quanh đây"
                            )
                        }
                        return@launch
                    }

                    val raw = projectStationsFromStore(searchResult.getOrThrow())
                    _uiState.update {
                        it.copy(
                            rawStations = raw,
                            hasSearched = true,
                            isSearching = false
                        )
                    }

                    executeFilterAndRoutingPipeline(
                        rawStations = raw,
                        userLat = latitude,
                        userLon = longitude,
                        selectedWattages = _uiState.value.selectedWattages,
                        debounce = false,
                        triggerType = RefreshTriggerType.PASSIVE_BACKGROUND
                    )
                }
            } finally {
                _uiState.update {
                    it.copy(
                        isLocating = false,
                        isSearching = false,
                        isLoading = false
                    )
                }
            }
        }
        scanJob = job
        return job
    }

    /**
     * Refreshes nearby stations.
     * Always re-acquires fresh real-time GPS coordinates via [locationService.getFreshLocation]
     * rather than reusing stale in-memory coordinates. If location cannot be determined,
     * updates error message requesting GPS check and retry.
     *
     * @param triggerType Indicates if this refresh was explicitly requested by user or by passive background/polling.
     */
    fun refresh(triggerType: RefreshTriggerType = RefreshTriggerType.USER_REFRESH): Job {
        scanJob?.let { activeJob ->
            if (activeJob.isActive && (_uiState.value.isLocating || _uiState.value.isSearching || _uiState.value.isLoading)) {
                return activeJob
            }
        }
        scanJob?.cancel()
        routingJob?.cancel()
        routingDebounceJob?.cancel()
        acDiscoveryJob?.cancel()
        acEnrichmentJob?.cancel()
        dcNameEnrichmentJob?.cancel()

        val job = viewModelScope.launch(dispatcher) {
            try {
                if (!locationService.hasLocationPermission()) {
                    _events.send(NearbyUiEvent.RequestLocationPermission)
                    return@launch
                }

                _uiState.update { it.copy(isLocating = true, errorMessage = null) }

                val location = locationService.getFreshLocation()
                if (location == null) {
                    _uiState.update {
                        it.copy(
                            isLocating = false,
                            isSearching = false,
                            isLoading = false,
                            errorMessage = "Không thể lấy vị trí hiện tại. Vui lòng kiểm tra GPS và thử lại."
                        )
                    }
                    return@launch
                }

                val newLat = location.latitude
                val newLon = location.longitude

                if (isAcModeActive()) {
                    _uiState.update {
                        it.copy(
                            userLatitude = newLat,
                            userLongitude = newLon,
                            isLocating = false,
                            isSearching = false,
                            hasSearched = true,
                            isLoading = true,
                            errorMessage = null
                        )
                    }
                    executeAcHybridPipeline(newLat, newLon, triggerType = triggerType)
                } else {
                    _uiState.update {
                        it.copy(
                            userLatitude = newLat,
                            userLongitude = newLon,
                            isLocating = false,
                            isSearching = true,
                            isLoading = false,
                            errorMessage = null
                        )
                    }

                    val searchResult = repository.searchNearbyVinFast(newLat, newLon)
                    if (searchResult.isFailure) {
                        _uiState.update {
                            it.copy(
                                isSearching = false,
                                errorMessage = searchResult.exceptionOrNull()?.message ?: "Lỗi tải trạm sạc quanh đây"
                            )
                        }
                        return@launch
                    }

                    val raw = projectStationsFromStore(searchResult.getOrThrow())
                    _uiState.update {
                        it.copy(
                            rawStations = raw,
                            hasSearched = true,
                            isSearching = false
                        )
                    }

                    executeFilterAndRoutingPipeline(
                        rawStations = raw,
                        userLat = newLat,
                        userLon = newLon,
                        selectedWattages = _uiState.value.selectedWattages,
                        debounce = false,
                        triggerType = triggerType
                    )
                }
            } finally {
                _uiState.update {
                    it.copy(
                        isLocating = false,
                        isSearching = false,
                        isLoading = false
                    )
                }
            }
        }
        scanJob = job
        return job
    }

    /**
     * Updates routing preferences, saves them to [prefsManager], and triggers immediate
     * re-calculation of driving metrics for visible top 10 stations.
     */
    fun updateRoutingSettings(settings: RoutingSettings): Job {
        previousRoutingSettings = settings
        prefsManager.saveSettings(settings)
        routingCoordinator.clearRoutingCache()
        return recalculateRouting(settings)
    }

    /**
     * Proactively validates a Google Cloud Routes API key via [prefsManager].
     */
    suspend fun validateGoogleApiKey(key: String): Result<Boolean> {
        return prefsManager.validateGoogleApiKey(key)
    }

    /**
     * Recalculates driving metrics for the currently visible top 10 stations with the specified [settings].
     * Avoids GPS hardware re-acquisition and preserves existing station data (e.g. connectors).
     */
    fun recalculateRouting(settings: RoutingSettings = prefsManager.settings.value): Job {
        val lat = _uiState.value.userLatitude
        val lon = _uiState.value.userLongitude
        val top10 = _uiState.value.top10DisplayStations

        if (lat == null || lon == null || top10.isEmpty()) {
            return Job().apply { complete() }
        }

        routingJob?.cancel()
        routingDebounceJob?.cancel()
        val job = viewModelScope.launch(dispatcher) {
            _uiState.update { it.copy(isRoutingLoading = true) }
            try {
                val destinations = top10.take(10).map { station ->
                    RoutingDestination(
                        id = station.id,
                        latitude = station.latitude,
                        longitude = station.longitude
                    )
                }

                val metrics = withContext(ioDispatcher) {
                    routingCoordinator.calculateRoutes(
                        originLat = lat,
                        originLng = lon,
                        destinations = destinations,
                        settings = settings,
                        forceRefresh = true
                    )
                }

                _uiState.update { state ->
                    val routedTop10 = state.top10DisplayStations.map { station ->
                        val m = metrics[station.id]
                        if (m != null) station.copy(drivingMetrics = m) else station
                    }
                    val sortedRoutedTop10 = NearbyStationFilter.sortByDrivingDistance(routedTop10)
                    state.copy(
                        top10DisplayStations = sortedRoutedTop10,
                        routingMetrics = metrics,
                        isRoutingLoading = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppDebugLogger.log(
                    tag = DebugLogTag.ROUTING,
                    level = DebugLogLevel.WARN,
                    message = "Routing recalculation error: ${e.message}"
                )
            } finally {
                _uiState.update { it.copy(isRoutingLoading = false) }
            }
        }
        routingJob = job
        return job
    }

    /**
     * Clears any active error message.
     */
    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    /**
     * Re-runs the filtering and routing pipeline using current state.
     */
    private fun triggerFilterPipeline(triggerType: RefreshTriggerType = RefreshTriggerType.FILTER_CHANGE): Job? {
        routingJob?.cancel()
        routingDebounceJob?.cancel()
        _uiState.update { it.copy(isRoutingLoading = false) }

        val lat = _uiState.value.userLatitude
        val lon = _uiState.value.userLongitude
        val raw = _uiState.value.rawStations

        if (isAcModeActive()) {
            if (lat != null && lon != null) {
                acDiscoveryJob?.cancel()
                acEnrichmentJob?.cancel()
                dcNameEnrichmentJob?.cancel()

                _uiState.update { it.copy(isLoading = true, isRoutingLoading = false, errorMessage = null) }

                val job = viewModelScope.launch(dispatcher) {
                    executeAcHybridPipeline(lat, lon, triggerType = triggerType)
                }
                acDiscoveryJob = job
                return job
            }
            return null
        }

        // Non-AC mode: cancel any pending AC hybrid jobs
        acDiscoveryJob?.cancel()
        acEnrichmentJob?.cancel()
        dcNameEnrichmentJob?.cancel()
        _uiState.update { it.copy(isLoading = false) }

        if (raw.isNotEmpty()) {
            val job = viewModelScope.launch(dispatcher) {
                executeFilterAndRoutingPipeline(
                    rawStations = raw,
                    userLat = lat ?: 0.0,
                    userLon = lon ?: 0.0,
                    selectedWattages = _uiState.value.selectedWattages,
                    triggerType = triggerType
                )
            }
            routingJob = job
            return job
        } else if (lat != null && lon != null && _uiState.value.hasSearched) {
            // In case initial scan was performed in AC mode and rawStations is empty, fetch from repository
            val job = viewModelScope.launch(dispatcher) {
                try {
                    _uiState.update { it.copy(isSearching = true, errorMessage = null) }
                    val searchResult = repository.searchNearbyVinFast(lat, lon)
                    if (searchResult.isFailure) {
                        _uiState.update {
                            it.copy(
                                isSearching = false,
                                errorMessage = searchResult.exceptionOrNull()?.message ?: "Lỗi tải trạm sạc quanh đây"
                            )
                        }
                        return@launch
                    }
                    val fetchedRaw = projectStationsFromStore(searchResult.getOrThrow())
                    _uiState.update {
                        it.copy(
                            rawStations = fetchedRaw,
                            isSearching = false
                        )
                    }
                    executeFilterAndRoutingPipeline(
                        rawStations = fetchedRaw,
                        userLat = lat,
                        userLon = lon,
                        selectedWattages = _uiState.value.selectedWattages,
                        triggerType = triggerType
                    )
                } finally {
                    _uiState.update { it.copy(isSearching = false) }
                }
            }
            routingJob = job
            return job
        }
        return null
    }

    /**
     * Executes the progressive 2-stage hybrid pipeline for AC charging stations:
     * Stage 1 (Instant Discovery Emit):
     *   - Queries HERE EV API for stations with available AC ports (10km radius, expanding to 20km if empty)
     *     with nameResolver = null to defer blocking HTML scraping latency.
     *   - Immediately emits candidate stations to top10DisplayStations with fallback address names.
     *   - Clears loading indicators (isLoading = false, isSearching = false, isLocating = false) and dispatches ScrollToTop on user refresh.
     * Stage 2 (Asynchronous Enrichment):
     *   - Concurrently resolves canonical station names in the background via nameResolver.
     *   - Smoothly updates matching station names in top10DisplayStations without resetting loading flags.
     *   - Initiates debounced driving route calculation via routingCoordinator.calculateRoutes.
     */
    private suspend fun executeAcHybridPipeline(
        lat: Double,
        lon: Double,
        triggerType: RefreshTriggerType = RefreshTriggerType.PASSIVE_BACKGROUND
    ) {
        try {
            acEnrichmentJob?.cancel()
            dcNameEnrichmentJob?.cancel()
            routingDebounceJob?.cancel()

            val result = withContext(ioDispatcher) {
                var acResult = hereClient.fetchNearbyAvailableAcStations(
                    latitude = lat,
                    longitude = lon,
                    radiusMeters = 10_000,
                    maxLimit = 10,
                    nameResolver = null
                )
                if (acResult.isSuccess && acResult.getOrThrow().isEmpty()) {
                    acResult = hereClient.fetchNearbyAvailableAcStations(
                        latitude = lat,
                        longitude = lon,
                        radiusMeters = 20_000,
                        maxLimit = 10,
                        nameResolver = null
                    )
                }
                acResult
            }

            if (result.isFailure) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isSearching = false,
                        isLocating = false,
                        errorMessage = result.exceptionOrNull()?.message ?: "Lỗi tải trạm sạc AC"
                    )
                }
                return
            }

            val candidateStations = result.getOrThrow()
            val isUserRefresh = triggerType == RefreshTriggerType.USER_REFRESH
            val isScrollTrigger = triggerType == RefreshTriggerType.USER_REFRESH || triggerType == RefreshTriggerType.FILTER_CHANGE
            val refreshTimestamp = if (isScrollTrigger) System.currentTimeMillis() else _uiState.value.lastRefreshTimestamp

            _uiState.update {
                it.copy(
                    top10DisplayStations = candidateStations,
                    isLoading = false,
                    isSearching = false,
                    isLocating = false,
                    isRoutingLoading = false,
                    lastRefreshTimestamp = refreshTimestamp,
                    errorMessage = null
                )
            }

            if (isUserRefresh) {
                _events.send(NearbyUiEvent.ScrollToTop(refreshTimestamp))
            }

            if (candidateStations.isEmpty()) {
                return
            }

            // Stage 2: Asynchronous Enrichment & Routing
            acEnrichmentJob = viewModelScope.launch(dispatcher) {
                val resolver = nameResolver
                if (resolver != null) {
                    try {
                        val resolvedStations = withContext(ioDispatcher) {
                            resolver.resolveStationNamesBatch(candidateStations)
                        }
                        val resolvedNameMap = resolvedStations.associate { it.id to it.name }
                        _uiState.update { state ->
                            val updatedStations = state.top10DisplayStations.map { st ->
                                val resolvedName = resolvedNameMap[st.id]
                                if (resolvedName != null && resolvedName != st.name) {
                                    st.copy(name = resolvedName)
                                } else {
                                    st
                                }
                            }
                            state.copy(top10DisplayStations = updatedStations)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppDebugLogger.log(
                            tag = DebugLogTag.FOCUS_MODE,
                            level = DebugLogLevel.WARN,
                            message = "Asynchronous name enrichment error: ${e.message}"
                        )
                    }
                }

                val currentDisplayStations = _uiState.value.top10DisplayStations
                if (currentDisplayStations.isNotEmpty()) {
                    routingDebounceJob?.cancel()

                    val destinations = currentDisplayStations.take(10).map { station ->
                        RoutingDestination(
                            id = station.id,
                            latitude = station.latitude,
                            longitude = station.longitude
                        )
                    }

                    suspend fun calculateAndApplyRoutes() {
                        try {
                            val metrics = withContext(ioDispatcher) {
                                routingCoordinator.calculateRoutes(
                                    originLat = lat,
                                    originLng = lon,
                                    destinations = destinations,
                                    settings = prefsManager.settings.value,
                                    forceRefresh = isUserRefresh
                                )
                            }
                            _uiState.update { state ->
                                val routedTop10 = state.top10DisplayStations.map { station ->
                                    val m = metrics[station.id]
                                    if (m != null) station.copy(drivingMetrics = m) else station
                                }
                                val sorted = NearbyStationFilter.sortByDrivingDistance(routedTop10)
                                state.copy(
                                    top10DisplayStations = sorted,
                                    routingMetrics = metrics,
                                    isRoutingLoading = false
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            AppDebugLogger.log(
                                tag = DebugLogTag.ROUTING,
                                level = DebugLogLevel.WARN,
                                message = "Routing calculation error in AC flow: ${e.message}"
                            )
                        } finally {
                            _uiState.update { it.copy(isRoutingLoading = false) }
                        }
                    }

                    if (routingDebounceMs <= 0L) {
                        calculateAndApplyRoutes()
                    } else {
                        routingDebounceJob = viewModelScope.launch(dispatcher) {
                            delay(routingDebounceMs)
                            calculateAndApplyRoutes()
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            acEnrichmentJob?.cancel()
            dcNameEnrichmentJob?.cancel()
            routingDebounceJob?.cancel()
            throw e
        } catch (e: Exception) {
            _uiState.update {
                it.copy(
                    isLoading = false,
                    isSearching = false,
                    isLocating = false,
                    errorMessage = e.message ?: "Lỗi tải trạm sạc AC"
                )
            }
        }
    }

    /**
     * Internal filtering and multi-tier routing pipeline.
     * Strictly enforces <= 10 destinations sent to [MultiTierRoutingCoordinator].
     */
    private suspend fun executeFilterAndRoutingPipeline(
        rawStations: List<Station>,
        userLat: Double,
        userLon: Double,
        selectedWattages: Set<WattageOption>,
        debounce: Boolean = true,
        triggerType: RefreshTriggerType = RefreshTriggerType.PASSIVE_BACKGROUND
    ) {
        dcNameEnrichmentJob?.cancel()

        val currentMode = _uiState.value.activeFilterMode
        val currentDcTier = _uiState.value.selectedDcTier
        val currentCustomConfig = _uiState.value.savedCustomConfig ?: smartFilterPrefs.getCustomConfig()

        // 1. Client-side smart/wattage and port availability filtering & 2. Haversine distance computation and Top 10 extraction
        val top10 = withContext(defaultDispatcher) {
            val f = if (currentMode != SmartFilterMode.NONE) {
                NearbyStationFilter.filterSmartStations(
                    stations = rawStations,
                    mode = currentMode,
                    dcTier = currentDcTier,
                    customConfig = currentCustomConfig,
                    includeFullStations = true
                )
            } else if (selectedWattages.isNotEmpty()) {
                NearbyStationFilter.filterStations(rawStations, selectedWattages, includeFullStations = true)
            } else {
                NearbyStationFilter.filterSmartStations(
                    stations = rawStations,
                    mode = SmartFilterMode.NONE,
                    includeFullStations = true
                )
            }
            NearbyStationFilter.extractTopNearest(userLat, userLon, f, limit = 10)
        }

        if (top10.isEmpty()) {
            dcNameEnrichmentJob?.cancel()
            routingDebounceJob?.cancel()
            _uiState.update {
                it.copy(
                    top10DisplayStations = emptyList(),
                    routingMetrics = emptyMap(),
                    isRoutingLoading = false
                )
            }
            return
        }

        val isUserRefresh = triggerType == RefreshTriggerType.USER_REFRESH
        val isScrollTrigger = triggerType == RefreshTriggerType.USER_REFRESH || triggerType == RefreshTriggerType.FILTER_CHANGE
        val refreshTimestamp = if (isScrollTrigger) System.currentTimeMillis() else _uiState.value.lastRefreshTimestamp

        // 3. Stage 1: Zero-latency disk/memory cache hydration and immediate Top 10 emit
        val hydratedTop10 = top10.map { station ->
            nameResolver?.resolveStationSync(station) ?: station
        }
        val hydratedNamesById = hydratedTop10
            .filter { !EvcsStationNameResolver.needsEvcsNameEnrichment(it) }
            .associate { it.id.trim().lowercase() to it.name }

        _uiState.update { state ->
            val updatedRaw = if (hydratedNamesById.isNotEmpty()) {
                state.rawStations.map { st ->
                    val newName = hydratedNamesById[st.id.trim().lowercase()]
                    if (newName != null && newName != st.name) st.copy(name = newName) else st
                }
            } else {
                state.rawStations
            }
            state.copy(
                top10DisplayStations = hydratedTop10,
                rawStations = updatedRaw,
                isRoutingLoading = true,
                lastRefreshTimestamp = refreshTimestamp
            )
        }

        if (isUserRefresh) {
            _events.send(NearbyUiEvent.ScrollToTop(refreshTimestamp))
        }

        // Stage 2: Progressive background HTML name enrichment for HERE address-fallback stations
        val stationsNeedingNames = hydratedTop10.filter { EvcsStationNameResolver.needsEvcsNameEnrichment(it) }
        val resolver = nameResolver
        if (resolver != null && stationsNeedingNames.isNotEmpty()) {
            dcNameEnrichmentJob = viewModelScope.launch(dispatcher) {
                try {
                    val resolvedStations = withContext(ioDispatcher) {
                        resolver.resolveStationNamesBatch(stationsNeedingNames)
                    }
                    val resolvedNameMap = resolvedStations
                        .filter { !EvcsStationNameResolver.needsEvcsNameEnrichment(it) && it.name.isNotBlank() }
                        .associate { it.id.trim().lowercase() to it.name }
                    if (resolvedNameMap.isNotEmpty()) {
                        _uiState.update { state ->
                            state.copy(
                                top10DisplayStations = state.top10DisplayStations.map { st ->
                                    val newName = resolvedNameMap[st.id.trim().lowercase()]
                                    if (newName != null && newName != st.name) st.copy(name = newName) else st
                                },
                                rawStations = state.rawStations.map { st ->
                                    val newName = resolvedNameMap[st.id.trim().lowercase()]
                                    if (newName != null && newName != st.name) st.copy(name = newName) else st
                                }
                            )
                        }
                        val activeDetail = stationDetailCoordinator.stationDetailState.value.station
                        if (activeDetail != null) {
                            val updatedName = resolvedNameMap[activeDetail.id.trim().lowercase()]
                            if (updatedName != null && updatedName != activeDetail.name) {
                                stationDetailCoordinator.updateStation(activeDetail.copy(name = updatedName))
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppDebugLogger.log(
                        tag = DebugLogTag.FOCUS_MODE,
                        level = DebugLogLevel.WARN,
                        message = "DC progressive name enrichment error: ${e.message}"
                    )
                }
            }
        }

        // 4. Debounced Remote Route Calculation
        routingDebounceJob?.cancel()

        val destinations = hydratedTop10.take(10).map { station ->
            RoutingDestination(
                id = station.id,
                latitude = station.latitude,
                longitude = station.longitude
            )
        }

        suspend fun calculateAndApplyRoutes() {
            try {
                val metrics = withContext(ioDispatcher) {
                    routingCoordinator.calculateRoutes(
                        originLat = userLat,
                        originLng = userLon,
                        destinations = destinations,
                        settings = prefsManager.settings.value,
                        forceRefresh = isUserRefresh
                    )
                }
                _uiState.update { state ->
                    val routedTop10 = state.top10DisplayStations.map { station ->
                        val m = metrics[station.id]
                        if (m != null) station.copy(drivingMetrics = m) else station
                    }
                    val sorted = NearbyStationFilter.sortByDrivingDistance(routedTop10)
                    state.copy(
                        top10DisplayStations = sorted,
                        routingMetrics = metrics,
                        isRoutingLoading = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppDebugLogger.log(
                    tag = DebugLogTag.ROUTING,
                    level = DebugLogLevel.WARN,
                    message = "Routing calculation error in DC flow: ${e.message}"
                )
            } finally {
                _uiState.update { it.copy(isRoutingLoading = false) }
            }
        }

        if (!debounce || routingDebounceMs <= 0L) {
            calculateAndApplyRoutes()
        } else {
            routingDebounceJob = viewModelScope.launch(dispatcher) {
                delay(routingDebounceMs)
                calculateAndApplyRoutes()
            }
        }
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
        scanJob?.cancel()
        routingJob?.cancel()
        routingDebounceJob?.cancel()
        acDiscoveryJob?.cancel()
        acEnrichmentJob?.cancel()
        dcNameEnrichmentJob?.cancel()
        toggleJobs.clear()
        stationDetailCoordinator.dismissStationDetail()
    }

    companion object {
        fun provideFactory(
            repository: EvcsRepository,
            sessionManager: SessionManager,
            locationService: LocationService,
            routingCoordinator: MultiTierRoutingCoordinator = MultiTierRoutingCoordinator(),
            routingPreferencesManager: RoutingPreferencesManager? = null,
            filterPreferences: NearbyFilterPreferences? = null,
            smartFilterPreferences: SmartFilterPreferences? = null,
            telemetryRepository: EvcsTelemetryRepository? = null,
            hereEvApiClient: HereEvApiClient? = null,
            stationNameResolver: EvcsStationNameResolver? = null,
            dispatcher: CoroutineDispatcher = Dispatchers.Main,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            defaultDispatcher: CoroutineDispatcher = if (ioDispatcher === Dispatchers.IO) Dispatchers.Default else ioDispatcher,
            routingDebounceMs: Long = 600L,
            photoProvider: StationPhotoProvider? = null,
            availabilityStore: StationAvailabilityStore? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return NearbyViewModel(
                    repository = repository,
                    sessionManager = sessionManager,
                    locationService = locationService,
                    routingPreferencesManager = routingPreferencesManager,
                    routingCoordinator = routingCoordinator,
                    filterPreferences = filterPreferences,
                    smartFilterPreferences = smartFilterPreferences,
                    telemetryRepository = telemetryRepository,
                    hereEvApiClient = hereEvApiClient,
                    stationNameResolver = stationNameResolver,
                    dispatcher = dispatcher,
                    ioDispatcher = ioDispatcher,
                    defaultDispatcher = defaultDispatcher,
                    routingDebounceMs = routingDebounceMs,
                    photoProvider = photoProvider,
                    availabilityStore = availabilityStore
                ) as T
            }
        }
    }
}

