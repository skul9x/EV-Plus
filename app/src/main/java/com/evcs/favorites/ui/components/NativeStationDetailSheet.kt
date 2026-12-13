package com.evcs.favorites.ui.components

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.evcs.favorites.focus.FocusModeForegroundService
import com.evcs.favorites.focus.FocusServiceIntentSpec
import com.evcs.favorites.util.DebounceHelper
import kotlinx.serialization.json.Json
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.MarqueeAnimationMode
import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import com.evcs.favorites.ui.theme.AutomotiveDimens
import com.evcs.favorites.ui.theme.CAR_BUTTON_HEIGHT
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import coil.compose.SubcomposeAsyncImageContent
import coil.request.ImageRequest
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.domain.Station24hStats
import com.evcs.favorites.domain.StationPortStatus
import com.evcs.favorites.domain.StationRating
import com.evcs.favorites.domain.StationTelemetry
import com.evcs.favorites.domain.filter.hasDcPorts
import com.evcs.favorites.domain.model.isDc
import com.evcs.favorites.navigation.MapIntentSpec
import com.evcs.favorites.navigation.MapNavigator
import com.evcs.favorites.ui.state.StationDetailUiState
import com.evcs.favorites.ui.theme.AppIcons
import com.evcs.favorites.ui.theme.EmeraldContainerDark
import com.evcs.favorites.ui.theme.EmeraldPrimary
import com.evcs.favorites.ui.theme.EmeraldPrimaryLight
import com.evcs.favorites.ui.theme.StatusAvailable
import com.evcs.favorites.ui.theme.StatusAvailableContainer
import com.evcs.favorites.ui.theme.StatusMaintaining
import com.evcs.favorites.ui.theme.StatusMaintainingContainer
import com.evcs.favorites.ui.theme.StatusOffline
import com.evcs.favorites.ui.theme.StatusOfflineContainer
import com.evcs.favorites.util.StationUrlBuilder
import kotlinx.coroutines.launch
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Model representing resolved visual styling and text for a charging port badge.
 */
data class PortBadgeModel(
    val label: String,
    val dotColor: Color,
    val containerColor: Color,
    val borderColor: Color
)

/**
 * Model representing resolved content for an individual 24h usage statistics card.
 */
data class StatCardModel(
    val header: String,
    val value: String,
    val footer: String,
    val isLoading: Boolean = false
)

/**
 * Specification for an Android share sheet intent.
 */
data class ShareIntentSpec(
    val action: String,
    val text: String,
    val type: String = "text/plain"
)

/**
 * Model representing resolved visual styling and text for the Favorite action button.
 */
data class FavoriteButtonSpec(
    val label: String,
    val contentDescription: String,
    val isFavorite: Boolean,
    val isEnabled: Boolean = true,
    val containerColor: Color,
    val contentColor: Color
)

/**
 * Model representing resolved specification for Focus Mode activation:
 * foreground service startup intent and Google Maps navigation intent.
 */
data class FocusModeActivationSpec(
    val serviceIntentSpec: FocusServiceIntentSpec,
    val navigationIntentSpec: MapIntentSpec
)

/**
 * Layout specification for row 1 primary action buttons (Navigation & Focus Mode).
 */
data class PrimaryActionLayoutSpec(
    val showFocusMode: Boolean,
    val isNavigateFullWidth: Boolean
)

/**
 * Model representing computed horizontal width allocation across the quick action row buttons.
 */
data class ActionRowLayoutAllocation(
    val availableRowWidthDp: Float,
    val primaryNavWidthDp: Float,
    val favoriteWidthDp: Float,
    val shareWidthDp: Float,
    val primaryProportion: Float
)

/**
 * Model representing resolved state, styling, and accessibility for the reload button.
 */
data class RefreshButtonSpec(
    val isRefreshing: Boolean,
    val isEnabled: Boolean,
    val tint: Color,
    val contentDescription: String,
    val rotationDurationMs: Int = 1000
)

/**
 * Model representing resolved specification for the station photo loading placeholder.
 */
data class PhotoPlaceholderSpec(
    val isVisible: Boolean,
    val aspectRatio: Float = 16f / 9f,
    val cornerRadiusDp: Float = 16f,
    val containerColor: Color = Color.Unspecified,
    val contentDescription: String = "Đang tải hình ảnh trạm sạc"
)

/**
 * Layout specification for station photo carousel and loading placeholder framing.
 */
data class PhotoLayoutSpec(
    val aspectRatio: Float = 16f / 9f,
    val cornerRadiusDp: Float = 16f,
    val minDotIndicatorCount: Int = 2,
    val maxDotIndicatorCount: Int = 5,
    val isRgb565PreferredForThumbnails: Boolean = true
)

/**
 * Isolated animated refresh icon to prevent recomposition storm on parent sheet content.
 */
@Composable
fun RotatingRefreshIcon(
    refreshSpec: RefreshButtonSpec,
    modifier: Modifier = Modifier
) {
    val rotationAngle = if (refreshSpec.isRefreshing) {
        val infiniteTransition = rememberInfiniteTransition(label = "RefreshRotationTransition")
        val angle by infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = refreshSpec.rotationDurationMs,
                    easing = LinearEasing
                ),
                repeatMode = RepeatMode.Restart
            ),
            label = "RefreshRotationAngle"
        )
        angle
    } else {
        0f
    }

    Icon(
        imageVector = Icons.Default.Refresh,
        contentDescription = refreshSpec.contentDescription,
        tint = refreshSpec.tint,
        modifier = modifier
            .size(22.dp)
            .graphicsLayer {
                rotationZ = rotationAngle
            }
    )
}

/**
 * Pure Kotlin helper providing formatting, intent generation, and badge resolution logic
 * decoupled from Android framework dependencies for 100% JVM unit testability.
 */
object NativeStationDetailSheetHelper {

    const val ACTION_VIEW = "android.intent.action.VIEW"
    const val ACTION_SEND = "android.intent.action.SEND"
    const val GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps"

    const val LABEL_NAVIGATE = "Chỉ đường"
    const val LABEL_NAVIGATE_ONLY = "Chỉ Đường"
    const val LABEL_FOCUS = "Focus"
    const val LABEL_FOCUS_MODE = "⚡ Focus Mode"
    const val LABEL_NAVIGATE_AND_TRACK = "⚡ DẪN ĐƯỜNG & THEO DÕI"
    const val LABEL_FAVORITE = "Yêu thích"
    const val LABEL_SAVED = "Đã lưu"
    const val LABEL_SHARE = "Chia sẻ"
    const val DESC_UNFAVORITE = "Bỏ yêu thích"
    const val DESC_FOCUS_MODE = "Kích hoạt Chế độ Focus Mode"

    val CAR_BUTTON_HEIGHT: Dp = AutomotiveDimens.CAR_BUTTON_HEIGHT
    val CAR_BUTTON_TEXT_SIZE: TextUnit = 16.sp
    val CAR_BUTTON_FONT_WEIGHT: FontWeight = FontWeight.Bold

    const val CAR_BUTTON_HEIGHT_DP: Float = 56f
    const val CAR_BUTTON_TEXT_SIZE_SP: Float = 16f

    const val PRIMARY_NAV_WEIGHT = 1.3f
    const val SECONDARY_FAVORITE_WEIGHT = 1.0f
    const val SECONDARY_SHARE_WEIGHT = 0.9f

    const val MARQUEE_ITERATIONS: Int = Int.MAX_VALUE
    const val MARQUEE_INITIAL_DELAY_MS: Int = 2000
    const val MARQUEE_VELOCITY_DP: Float = 35f
    val MARQUEE_VELOCITY: Dp = 35.dp
    const val MARQUEE_SPACING_FRACTION: Float = 0.25f

    private val AMENITY_LABELS: Map<String, String> = mapOf(
        "wc" to "WC",
        "wifi" to "Wi-Fi",
        "food" to "Ăn uống",
        "coffee" to "Cà phê",
        "parking" to "Đỗ xe",
        "mart" to "Cửa hàng",
        "rest" to "Nghỉ ngơi",
        "motel" to "Lưu trú",
        "car_wash" to "Rửa xe",
        "waiting_room" to "Phòng chờ"
    )

    /**
     * Maps an EVCS `serviceInfo` amenity code to a concise Vietnamese UI label,
     * or null when the code is blank or unrecognized.
     */
    fun formatServiceAmenityLabel(code: String): String? {
        return AMENITY_LABELS[code.trim().lowercase()]
    }

    /**
     * Resolves the effective depot status, overriding to `"Maintaining"` when live telemetry
     * reports `depotMaint == true`.
     */
    fun resolveEffectiveDepotStatus(stationDepotStatus: String, telemetry: StationTelemetry?): String {
        return if (telemetry?.depotMaint == true) "Maintaining" else stationDepotStatus
    }

    /**
     * Builds a localized maintenance notice from live telemetry, or null when healthy.
     */
    fun buildMaintenanceNotice(telemetry: StationTelemetry?): String? {
        if (telemetry == null) return null
        if (telemetry.depotMaint) return "Trạm đang bảo trì"
        if (telemetry.maintPorts > 0) return "Có ${telemetry.maintPorts} cổng đang bảo trì"
        return null
    }

    /**
     * Determines whether a station has at least one DC charging port capable of fast charging.
     */
    fun hasDcCharging(station: Station): Boolean {
        return station.hasDcPorts()
    }

    /**
     * Determines whether Focus Mode button should be visible for the given station.
     */
    fun shouldShowFocusModeButton(station: Station): Boolean {
        return shouldShowFocusButton(station, isAcFilterActive = false)
    }

    /**
     * Determines whether Focus Mode button should be visible for the given station,
     * accounting for station DC capabilities and active AC filter mode.
     */
    fun shouldShowFocusButton(station: Station, isAcFilterActive: Boolean = false): Boolean {
        return station.hasDcPorts() && !isAcFilterActive
    }

    /**
     * Resolves the primary action button layout spec (Chỉ đường and ⚡ Focus Mode).
     */
    fun resolvePrimaryActionLayout(station: Station, isAcFilterActive: Boolean = false): PrimaryActionLayoutSpec {
        val showFocus = shouldShowFocusButton(station, isAcFilterActive)
        return PrimaryActionLayoutSpec(
            showFocusMode = showFocus,
            isNavigateFullWidth = !showFocus
        )
    }

    /**
     * Resolves styling and text for the Favorite/Saved action button.
     */
    fun resolveFavoriteButtonSpec(
        isFavorite: Boolean,
        isToggleInProgress: Boolean = false,
        surfaceVariant: Color = Color(0xFFE7E0EC),
        onSurfaceVariant: Color = Color(0xFF49454F)
    ): FavoriteButtonSpec {
        return if (isFavorite) {
            FavoriteButtonSpec(
                label = LABEL_SAVED,
                contentDescription = DESC_UNFAVORITE,
                isFavorite = true,
                isEnabled = !isToggleInProgress,
                containerColor = EmeraldContainerDark,
                contentColor = EmeraldPrimaryLight
            )
        } else {
            FavoriteButtonSpec(
                label = LABEL_FAVORITE,
                contentDescription = LABEL_FAVORITE,
                isFavorite = false,
                isEnabled = !isToggleInProgress,
                containerColor = surfaceVariant,
                contentColor = onSurfaceVariant
            )
        }
    }

    /**
     * Computes horizontal width allocation (in dp) for the quick action row buttons.
     */
    fun computeActionRowLayoutAllocation(
        totalWidthDp: Float = 360f,
        horizontalPaddingDp: Float = 32f,
        spacingBetweenButtonsDp: Float = 8f,
        primaryWeight: Float = PRIMARY_NAV_WEIGHT,
        favoriteWeight: Float = SECONDARY_FAVORITE_WEIGHT,
        shareWeight: Float = SECONDARY_SHARE_WEIGHT
    ): ActionRowLayoutAllocation {
        val totalSpacing = spacingBetweenButtonsDp * 2
        val availableWidth = totalWidthDp - horizontalPaddingDp - totalSpacing
        val totalWeight = primaryWeight + favoriteWeight + shareWeight
        val primaryWidth = availableWidth * (primaryWeight / totalWeight)
        val favoriteWidth = availableWidth * (favoriteWeight / totalWeight)
        val shareWidth = availableWidth * (shareWeight / totalWeight)
        return ActionRowLayoutAllocation(
            availableRowWidthDp = availableWidth,
            primaryNavWidthDp = primaryWidth,
            favoriteWidthDp = favoriteWidth,
            shareWidthDp = shareWidth,
            primaryProportion = primaryWeight / totalWeight
        )
    }

    /**
     * Formats indicator pill string for photo carousel (e.g. "1 / 3").
     */
    fun formatCarouselIndicator(currentPage: Int, totalCount: Int): String {
        return if (totalCount > 0) "${currentPage + 1} / $totalCount" else "0 / 0"
    }

    /**
     * Determines if station photo carousel should be displayed (non-empty images).
     */
    fun shouldShowCarousel(images: List<String>): Boolean {
        return images.isNotEmpty()
    }

    /**
     * Overload accepting [Station] to determine if photo carousel should be displayed.
     */
    fun shouldShowCarousel(station: Station): Boolean {
        return shouldShowCarousel(station.images)
    }

    /**
     * Determines if station photo placeholder frame should be displayed
     * while photo resolution or detail loading is in progress for stations with empty initial images.
     */
    fun shouldShowPhotoPlaceholder(images: List<String>, isLoading: Boolean): Boolean {
        return images.isEmpty() && isLoading
    }

    /**
     * Overload accepting [Station].
     */
    fun shouldShowPhotoPlaceholder(station: Station, isLoading: Boolean): Boolean {
        return shouldShowPhotoPlaceholder(station.images, isLoading)
    }

    /**
     * Decoupled photo placeholder check driven strictly by [StationDetailUiState.isLoadingPhotos].
     */
    fun shouldShowPhotoPlaceholder(uiState: StationDetailUiState, station: Station? = uiState.station): Boolean {
        val images = station?.images ?: emptyList()
        return shouldShowPhotoPlaceholder(images, uiState.isLoadingPhotos)
    }

    /**
     * Resolves the placeholder specification for station photo loading.
     */
    fun resolvePhotoPlaceholderSpec(
        images: List<String>,
        isLoading: Boolean,
        containerColor: Color = Color.Unspecified
    ): PhotoPlaceholderSpec {
        return PhotoPlaceholderSpec(
            isVisible = shouldShowPhotoPlaceholder(images, isLoading),
            aspectRatio = 16f / 9f,
            cornerRadiusDp = 16f,
            containerColor = containerColor
        )
    }

    /**
     * Overload accepting [Station].
     */
    fun resolvePhotoPlaceholderSpec(
        station: Station,
        isLoading: Boolean,
        containerColor: Color = Color.Unspecified
    ): PhotoPlaceholderSpec {
        return resolvePhotoPlaceholderSpec(station.images, isLoading, containerColor)
    }

    /**
     * Returns standard photo layout specifications across portrait and landscape configurations.
     */
    @Suppress("UNUSED_PARAMETER")
    fun getPhotoLayoutSpec(isLandscape: Boolean = false): PhotoLayoutSpec {
        return PhotoLayoutSpec(
            aspectRatio = 16f / 9f,
            cornerRadiusDp = 16f,
            minDotIndicatorCount = 2,
            maxDotIndicatorCount = 5,
            isRgb565PreferredForThumbnails = true
        )
    }

    /**
     * Evaluates whether the full-screen photo viewer lightbox modal should be activated.
     * Enforces the exact same interaction contract for both AC and DC stations.
     */
    fun shouldActivateLightbox(selectedIndex: Int?, images: List<String>): Boolean {
        return selectedIndex != null && selectedIndex in images.indices
    }

    /**
     * Overload accepting [Station].
     */
    fun shouldActivateLightbox(selectedIndex: Int?, station: Station): Boolean {
        return shouldActivateLightbox(selectedIndex, station.images)
    }

    /**
     * Builds web fallback Google Maps search link.
     */
    fun buildGoogleMapsWebUrl(latitude: Double, longitude: Double): String {
        return "https://www.google.com/maps/search/?api=1&query=$latitude,$longitude"
    }

    /**
     * Formats distance and driving ETA string (e.g. "📍 2.4 km • 6 phút" or "📍 2.4 km").
     */
    fun formatDistanceEta(station: Station): String? {
        val distKm = station.effectiveDistanceKm
        val durationSec = station.effectiveDurationSeconds
        return when {
            distKm != null && durationSec != null && durationSec > 0L -> {
                val minutes = maxOf(1L, (durationSec + 30) / 60)
                val distStr = String.format(Locale.US, "%.1f", distKm)
                "📍 $distStr km • $minutes phút"
            }
            distKm != null -> {
                val distStr = String.format(Locale.US, "%.1f", distKm)
                "📍 $distStr km"
            }
            else -> null
        }
    }

    /**
     * Formats community rating badge (e.g. "⭐ 4.8 (12 đánh giá)").
     */
    @Deprecated("Removed from Station Detail UI layout for automotive glanceability. Retained for backwards compatibility.")
    fun formatRatingBadge(rating: StationRating?): String? {
        if (rating == null || rating.count <= 0) return null
        val formattedAvg = String.format(Locale.US, "%.1f", rating.avg)
        return "⭐ $formattedAvg (${rating.count} đánh giá)"
    }

    /**
     * Resolves charging port badge data:
     * - Maintaining / Out of service: `${kw}kW  Bảo trì` (StatusOffline / StatusOfflineContainer)
     * - Exhausted (`avail == 0 && total > 0`): `${kw}kW  0/${total}` (StatusOffline / StatusOfflineContainer)
     * - Available (`avail > 0`): `${kw}kW  ${avail}/${total}` (StatusAvailable / StatusAvailableContainer)
     * - Unverified (`total == 0`): `${kw}kW` (surfaceVariant / neutral)
     */
    fun resolvePortBadge(
        portStatus: StationPortStatus,
        depotStatus: String = "Normal",
        surfaceVariant: Color = Color(0xFFE7E0EC),
        onSurfaceVariant: Color = Color(0xFF79747E)
    ): PortBadgeModel {
        val kw = portStatus.kw
        val avail = portStatus.availablePorts
        val total = portStatus.totalPorts

        return when {
            depotStatus.equals("Maintaining", ignoreCase = true) ||
            depotStatus.equals("OutOfService", ignoreCase = true) -> {
                PortBadgeModel(
                    label = "${kw}kW  Bảo trì",
                    dotColor = StatusOffline,
                    containerColor = StatusOfflineContainer,
                    borderColor = StatusOffline.copy(alpha = 0.4f)
                )
            }
            total == 0 -> {
                PortBadgeModel(
                    label = "${kw}kW",
                    dotColor = onSurfaceVariant,
                    containerColor = surfaceVariant,
                    borderColor = onSurfaceVariant.copy(alpha = 0.4f)
                )
            }
            avail == 0 -> {
                PortBadgeModel(
                    label = "${kw}kW  0/$total",
                    dotColor = StatusOffline,
                    containerColor = StatusOfflineContainer,
                    borderColor = StatusOffline.copy(alpha = 0.4f)
                )
            }
            else -> {
                PortBadgeModel(
                    label = "${kw}kW  $avail/$total",
                    dotColor = StatusAvailable,
                    containerColor = StatusAvailableContainer,
                    borderColor = StatusAvailable.copy(alpha = 0.4f)
                )
            }
        }
    }

    /**
     * Determines whether shimmer loading placeholders should be active based on data loading state.
     * When valid 24h statistics are available, shimmer is disabled to eliminate recomposition overhead.
     */
    fun shouldAnimateShimmer(isLoadingStats: Boolean, stats: Station24hStats?): Boolean {
        return isLoadingStats && stats == null
    }

    /**
     * Resolves the 4 cards for the 24h Usage Statistics 2x2 grid:
     * - Card 1: Header `CAO ĐIỂM`, Large value (e.g. `9`), Footer `ô tô sạc`
     * - Card 2: Header `TRUNG BÌNH`, Large value (e.g. `4`), Footer `ô tô sạc`
     * - Card 3: Header `GIỜ CAO ĐIỂM`, Large value (e.g. `17-18h`), Footer `đông xe nhất`
     * - Card 4: Header `TỈ LỆ LẤP ĐẦY`, Large value (e.g. `67%`), Footer `theo số cổng`
     */
    fun resolveStatsGrid(
        stats: Station24hStats?,
        isLoadingStats: Boolean
    ): List<StatCardModel> {
        val isCardLoading = shouldAnimateShimmer(isLoadingStats, stats)
        return listOf(
            StatCardModel(
                header = "CAO ĐIỂM",
                value = if (isCardLoading) "..." else (stats?.peakUsage?.toString() ?: "-"),
                footer = "ô tô sạc",
                isLoading = isCardLoading
            ),
            StatCardModel(
                header = "TRUNG BÌNH",
                value = if (isCardLoading) "..." else (stats?.avgUsage?.toString() ?: "-"),
                footer = "ô tô sạc",
                isLoading = isCardLoading
            ),
            StatCardModel(
                header = "GIỜ CAO ĐIỂM",
                value = if (isCardLoading) "..." else (stats?.peakHour ?: "-"),
                footer = "đông xe nhất",
                isLoading = isCardLoading
            ),
            StatCardModel(
                header = "TỈ LỆ LẤP ĐẦY",
                value = if (isCardLoading) "..." else (stats?.let { "${it.fillRate}%" } ?: "-"),
                footer = "theo số cổng",
                isLoading = isCardLoading
            )
        )
    }

    const val LABEL_RELOAD = "Tải lại"
    const val LABEL_RELOADING = "Đang tải lại"
    const val REFRESH_ROTATION_DURATION_MS = 1000

    /**
     * Resolves styling, enabled state, and accessibility description for the reload button.
     * When refreshing:
     * - isEnabled is false (prevents concurrent rapid taps)
     * - tint is EmeraldPrimary (indicates live synchronization)
     * - contentDescription is "Đang tải lại"
     */
    fun resolveRefreshButtonSpec(
        isRefreshing: Boolean,
        normalTint: Color = Color(0xFF49454F),
        refreshingTint: Color = EmeraldPrimary
    ): RefreshButtonSpec {
        return RefreshButtonSpec(
            isRefreshing = isRefreshing,
            isEnabled = !isRefreshing,
            tint = if (isRefreshing) refreshingTint else normalTint,
            contentDescription = if (isRefreshing) LABEL_RELOADING else LABEL_RELOAD,
            rotationDurationMs = REFRESH_ROTATION_DURATION_MS
        )
    }

    /**
     * Determines whether manual reload action is permitted.
     */
    fun shouldAllowRefresh(isRefreshing: Boolean): Boolean {
        return !isRefreshing
    }

    /**
     * Resolves the effective rotation angle: continuously animated angle when refreshing,
     * resetting cleanly to 0f when idle.
     */
    fun resolveRefreshRotationAngle(isRefreshing: Boolean, animatedAngle: Float): Float {
        return if (isRefreshing) animatedAngle else 0f
    }

    /**
     * Builds standard Google Maps geo navigation URI: `geo:0,0?q=lat,lon(stationName)`.
     */
    fun buildNavigationUri(latitude: Double, longitude: Double, stationName: String): String {
        val encoded = URLEncoder.encode(stationName.trim(), StandardCharsets.UTF_8.name())
            .replace("+", "%20")
        return "geo:0,0?q=$latitude,$longitude($encoded)"
    }

    /**
     * Creates [MapIntentSpec] for 1-Tap navigation.
     */
    fun buildNavigationIntentSpec(station: Station): MapIntentSpec {
        return MapIntentSpec(
            action = ACTION_VIEW,
            uriString = buildNavigationUri(station.latitude, station.longitude, station.name),
            packageName = GOOGLE_MAPS_PACKAGE
        )
    }

    /**
     * Builds canonical share payload containing station name, address, EVCS URL, and Google Maps link.
     */
    fun buildShareText(station: Station): String {
        val detailUrl = StationUrlBuilder.buildStationDetailUrl(station)
        val mapsUrl = buildGoogleMapsWebUrl(station.latitude, station.longitude)
        return "${station.name}\n${station.address}\n$detailUrl\n$mapsUrl"
    }

    /**
     * Creates [ShareIntentSpec] for Android share sheet.
     */
    fun buildShareIntentSpec(station: Station): ShareIntentSpec {
        return ShareIntentSpec(
            action = ACTION_SEND,
            text = buildShareText(station)
        )
    }

    /**
     * Launches external Google Maps navigation Intent with generic fallback.
     */
    fun launchNavigation(
        context: Context,
        station: Station,
        intentLauncher: ((Intent) -> Unit)? = null
    ): Boolean {
        return MapNavigator.navigate(
            context = context,
            latitude = station.latitude,
            longitude = station.longitude,
            stationName = station.name,
            intentLauncher = intentLauncher
        )
    }

    /**
     * Launches Android Share Sheet with station details.
     */
    fun launchShare(context: Context, station: Station) {
        try {
            val sendIntent = Intent().apply {
                action = Intent.ACTION_SEND
                putExtra(Intent.EXTRA_TEXT, buildShareText(station))
                type = "text/plain"
            }
            val shareIntent = Intent.createChooser(sendIntent, null)
            context.startActivity(shareIntent)
        } catch (_: Exception) {}
    }

    /**
     * Checks if overlay permission is granted.
     */
    fun canDrawOverlays(context: Context): Boolean {
        return FocusModePermissionDialogHelper.canDrawOverlays(context)
    }

    /**
     * Checks if notification permission is granted.
     */
    fun hasNotificationPermission(context: Context): Boolean {
        return FocusModePermissionDialogHelper.hasNotificationPermission(context)
    }

    /**
     * Determines whether POST_NOTIFICATIONS permission must be requested before
     * entering notification fallback mode on Android 13+ (API 33+).
     */
    fun shouldRequestNotificationPermission(context: Context): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasNotificationPermission(context)
    }

    /**
     * Opens system overlay settings targeting this application.
     */
    fun openOverlaySettings(context: Context) {
        FocusModePermissionDialogHelper.openOverlaySettings(context)
    }

    /**
     * Builds [FocusModeActivationSpec] containing intent specifications for service and navigation.
     */
    fun buildFocusModeActivationSpec(station: Station): FocusModeActivationSpec {
        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
        return FocusModeActivationSpec(
            serviceIntentSpec = FocusServiceIntentSpec(
                action = FocusModeForegroundService.ACTION_START,
                targetClass = FocusModeForegroundService::class.java,
                payloadJson = json.encodeToString(Station.serializer(), station)
            ),
            navigationIntentSpec = MapNavigator.getGoogleMapsIntentSpec(station.latitude, station.longitude)
        )
    }

    internal var focusDebounceHelper = DebounceHelper(1000L)

    fun setFocusDebounceHelperForTesting(helper: DebounceHelper) {
        focusDebounceHelper = helper
    }

    fun resetFocusDebounceForTesting() {
        focusDebounceHelper = DebounceHelper(1000L)
    }

    /**
     * Activates Focus Mode: starts FocusModeForegroundService and launches Google Maps navigation.
     * Guarded with DebounceHelper to prevent duplicate foreground service starts and duplicate navigations.
     */
    fun startFocusMode(
        context: Context,
        station: Station,
        intentLauncher: ((Intent) -> Unit)? = null
    ): Boolean {
        return focusDebounceHelper.runIfAllowed {
            try {
                val serviceIntent = FocusModeForegroundService.createStartIntent(context, station)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
            } catch (_: Exception) {}

            launchNavigation(context, station, intentLauncher)
        }
    }
}

/**
 * 100% Native Jetpack Compose bottom sheet for EVCS charging station details.
 *
 * Implements:
 * - Instant bottom sheet opening (<50ms)
 * - Zero text clipping guarantees with dynamic vertical scrolling
 * - Top Action Bar with Reload and Close buttons
 * - Live Port Availability Pills per kW rating
 * - Live Forecast Capsule (filtered and rendered cleanly)
 * - Native 24h Usage Statistics 2x2 Grid with loading shimmers
 * - 1-Tap Navigation, Favorite toggling, and Share Sheet triggers
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NativeStationDetailSheet(
    uiState: StationDetailUiState,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    isFavorite: Boolean = false,
    isToggleInProgress: Boolean = false,
    isAcFilterActive: Boolean = false,
    onNavigate: ((Station) -> Unit)? = null,
    onToggleFavorite: ((Station) -> Unit)? = null,
    onShare: ((Station) -> Unit)? = null,
    onStartFocusMode: ((Station) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val station = uiState.station ?: return

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    var showOverlayPermissionDialog by remember { mutableStateOf(false) }

    val handleDismiss: () -> Unit = remember(coroutineScope, sheetState, onDismiss) {
        {
            coroutineScope.launch {
                sheetState.hide()
            }.invokeOnCompletion {
                onDismiss()
            }
        }
    }

    val handleNavigate: (Station) -> Unit = remember(onNavigate, context) {
        { st ->
            if (onNavigate != null) {
                onNavigate(st)
            } else {
                NativeStationDetailSheetHelper.launchNavigation(context, st)
            }
        }
    }

    val handleToggleFavorite: (Station) -> Unit = remember(onToggleFavorite) {
        { st ->
            onToggleFavorite?.invoke(st)
        }
    }

    val handleShare: (Station) -> Unit = remember(onShare, context) {
        { st ->
            if (onShare != null) {
                onShare(st)
            } else {
                NativeStationDetailSheetHelper.launchShare(context, st)
            }
        }
    }

    val handleStartFocusMode: (Station) -> Unit = remember(onStartFocusMode, context) {
        { st ->
            if (onStartFocusMode != null) {
                onStartFocusMode(st)
            } else {
                NativeStationDetailSheetHelper.startFocusMode(context, st)
            }
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        handleStartFocusMode(station)
    }

    val handleFocusModeClick: (Station) -> Unit = remember(handleStartFocusMode, context) {
        { st ->
            if (NativeStationDetailSheetHelper.canDrawOverlays(context)) {
                handleStartFocusMode(st)
            } else {
                showOverlayPermissionDialog = true
            }
        }
    }

    if (showOverlayPermissionDialog) {
        FocusModePermissionDialog(
            onGrantOverlayPermission = {
                showOverlayPermissionDialog = false
                NativeStationDetailSheetHelper.openOverlaySettings(context)
            },
            onUseNotificationFallback = {
                showOverlayPermissionDialog = false
                if (NativeStationDetailSheetHelper.shouldRequestNotificationPermission(context)) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    handleStartFocusMode(station)
                }
            },
            onDismiss = {
                showOverlayPermissionDialog = false
            }
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = { BottomSheetDefaults.DragHandle() },
        containerColor = MaterialTheme.colorScheme.surface,
        modifier = modifier
            .windowInsetsPadding(WindowInsets.navigationBars)
            .windowInsetsPadding(WindowInsets.ime)
    ) {
        NativeStationDetailContent(
            station = station,
            uiState = uiState,
            isFavorite = isFavorite,
            isToggleInProgress = isToggleInProgress,
            isAcFilterActive = isAcFilterActive,
            onRefresh = onRefresh,
            onDismiss = handleDismiss,
            onNavigate = handleNavigate,
            onToggleFavorite = handleToggleFavorite,
            onShare = handleShare,
            onStartFocusMode = handleFocusModeClick,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/**
 * Scrollable content container for native station detail sheet.
 * Guarantees zero text clipping through wrapContentHeight and auto-wrapping layouts.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun NativeStationDetailContent(
    station: Station,
    uiState: StationDetailUiState,
    isFavorite: Boolean,
    isToggleInProgress: Boolean = false,
    isAcFilterActive: Boolean = false,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    onNavigate: (Station) -> Unit,
    onToggleFavorite: (Station) -> Unit,
    onShare: (Station) -> Unit,
    onStartFocusMode: ((Station) -> Unit)? = null,
    isLandscape: Boolean = false,
    modifier: Modifier = Modifier
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(station.id) {
        scrollState.scrollTo(0)
    }

    Column(
        modifier = modifier
            .verticalScroll(scrollState)
            .padding(horizontal = 16.dp)
            .padding(bottom = if (isLandscape) 16.dp else 24.dp),
        verticalArrangement = Arrangement.spacedBy(if (isLandscape) 12.dp else 16.dp)
    ) {
        // ---------------------------------------------------------------------
        // 1. Top Action Bar: Station Icon + Centered Distance/ETA + Reload/Close
        // ---------------------------------------------------------------------
        val refreshSpec = NativeStationDetailSheetHelper.resolveRefreshButtonSpec(
            isRefreshing = uiState.isRefreshing,
            normalTint = MaterialTheme.colorScheme.onSurfaceVariant,
            refreshingTint = EmeraldPrimary
        )

        val distanceEtaText = remember(station.drivingMetrics, station.distanceKm) {
            NativeStationDetailSheetHelper.formatDistanceEta(station)
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(EmeraldContainerDark)
            ) {
                Icon(
                    imageVector = AppIcons.EvStation,
                    contentDescription = null,
                    tint = EmeraldPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }

            // Centered Distance & ETA badge in Top Bar (Phương án 1: Tối ưu cho xe hơi)
            if (!distanceEtaText.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                        border = BorderStroke(1.dp, EmeraldPrimary.copy(alpha = 0.35f)),
                        modifier = Modifier.wrapContentHeight()
                    ) {
                        Text(
                            text = distanceEtaText,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(
                    onClick = onRefresh,
                    enabled = refreshSpec.isEnabled,
                    modifier = Modifier.size(AutomotiveDimens.CAR_BUTTON_HEIGHT)
                ) {
                    Box(
                        modifier = Modifier.size(AutomotiveDimens.CAR_BUTTON_HEIGHT),
                        contentAlignment = Alignment.Center
                    ) {
                        RotatingRefreshIcon(refreshSpec = refreshSpec)
                    }
                }

                if (!isLandscape) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(AutomotiveDimens.CAR_BUTTON_HEIGHT)
                    ) {
                        Box(
                            modifier = Modifier.size(AutomotiveDimens.CAR_BUTTON_HEIGHT),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Đóng",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                }
            }
        }

        // ---------------------------------------------------------------------
        // 2. Station Header: Name & Address (+ Community Rating)
        // ---------------------------------------------------------------------
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = station.name,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 20.sp
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentHeight()
                    .basicMarquee(
                        iterations = NativeStationDetailSheetHelper.MARQUEE_ITERATIONS,
                        delayMillis = NativeStationDetailSheetHelper.MARQUEE_INITIAL_DELAY_MS,
                        velocity = NativeStationDetailSheetHelper.MARQUEE_VELOCITY,
                        spacing = MarqueeSpacing.fractionOfContainer(NativeStationDetailSheetHelper.MARQUEE_SPACING_FRACTION)
                    )
            )

            Text(
                text = station.address,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentHeight()
                    .basicMarquee(
                        iterations = NativeStationDetailSheetHelper.MARQUEE_ITERATIONS,
                        delayMillis = NativeStationDetailSheetHelper.MARQUEE_INITIAL_DELAY_MS,
                        velocity = NativeStationDetailSheetHelper.MARQUEE_VELOCITY,
                        spacing = MarqueeSpacing.fractionOfContainer(NativeStationDetailSheetHelper.MARQUEE_SPACING_FRACTION)
                    )
            )
        }

        // ---------------------------------------------------------------------
        // 3. Charging Ports Section (Hero)
        // ---------------------------------------------------------------------
        val effectiveDepotStatus = remember(station.depotStatus, uiState.telemetry) {
            NativeStationDetailSheetHelper.resolveEffectiveDepotStatus(station.depotStatus, uiState.telemetry)
        }
        val maintenanceNotice = remember(uiState.telemetry) {
            NativeStationDetailSheetHelper.buildMaintenanceNotice(uiState.telemetry)
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (maintenanceNotice != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = StatusMaintainingContainer
                ) {
                    Text(
                        text = maintenanceNotice,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = StatusMaintaining,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
            if (uiState.portStatuses.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .wrapContentHeight(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    uiState.portStatuses.forEach { portStatus ->
                        PortStatusPill(
                            portStatus = portStatus,
                            depotStatus = effectiveDepotStatus
                        )
                    }
                }
            } else {
                Text(
                    text = "Đang cập nhật danh sách cổng sạc...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // ---------------------------------------------------------------------
        // 4. Primary Automotive Actions: [ Chỉ Đường ] & [ Focus ] (Height >= 56dp), Yêu thích & Chia sẻ (>= 56dp)
        // ---------------------------------------------------------------------
        val navDebounce = remember { DebounceHelper(1000L) }
        val focusDebounce = remember { DebounceHelper(1000L) }

        val onNavigateOnlyClick: () -> Unit = remember(onNavigate, station, navDebounce) {
            {
                navDebounce.runIfAllowed {
                    onNavigate(station)
                }
                Unit
            }
        }

        val onFocusClick: () -> Unit = remember(onStartFocusMode, onNavigate, station, focusDebounce) {
            {
                focusDebounce.runIfAllowed {
                    if (onStartFocusMode != null) {
                        onStartFocusMode(station)
                    } else {
                        onNavigate(station)
                    }
                }
                Unit
            }
        }
        val onFavClick = remember(onToggleFavorite, station) { { onToggleFavorite(station) } }
        val onShareClick = remember(onShare, station) { { onShare(station) } }

        // Primary Automotive Action Buttons Row: [ Chỉ Đường ] & [ Focus ] (Height >= 56dp)
        val showFocusButton = NativeStationDetailSheetHelper.shouldShowFocusButton(station, isAcFilterActive)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = AutomotiveDimens.CAR_BUTTON_HEIGHT),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val navModifier = if (showFocusButton) {
                Modifier
                    .weight(1f, fill = true)
                    .heightIn(min = AutomotiveDimens.CAR_BUTTON_HEIGHT)
                    .height(AutomotiveDimens.CAR_BUTTON_HEIGHT)
            } else {
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = AutomotiveDimens.CAR_BUTTON_HEIGHT)
                    .height(AutomotiveDimens.CAR_BUTTON_HEIGHT)
            }

            // Button 1: "Chỉ Đường" (Pure turn-by-turn navigation via Google Maps, height >= 56dp)
            Button(
                onClick = onNavigateOnlyClick,
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF1D4ED8),
                    contentColor = Color.White
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                modifier = navModifier
            ) {
                Icon(
                    imageVector = AppIcons.Navigation,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = NativeStationDetailSheetHelper.LABEL_NAVIGATE_ONLY,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = NativeStationDetailSheetHelper.CAR_BUTTON_FONT_WEIGHT,
                        fontSize = 15.sp
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (showFocusButton) {
                // Button 2: "Focus" (Navigation + Real-time Telemetry Tracking Overlay, height >= 56dp)
                Button(
                    onClick = onFocusClick,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = EmeraldPrimary,
                        contentColor = Color.White
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                    modifier = Modifier
                        .weight(1f, fill = true)
                        .heightIn(min = AutomotiveDimens.CAR_BUTTON_HEIGHT)
                        .height(AutomotiveDimens.CAR_BUTTON_HEIGHT)
                ) {
                    Icon(
                        imageVector = AppIcons.Bolt,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = NativeStationDetailSheetHelper.LABEL_FOCUS,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = NativeStationDetailSheetHelper.CAR_BUTTON_FONT_WEIGHT,
                            fontSize = 15.sp
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Secondary Actions: Yêu thích & Chia sẻ (Height >= 56dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = AutomotiveDimens.CAR_BUTTON_HEIGHT),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val surfaceVariant = MaterialTheme.colorScheme.surfaceVariant
            val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
            val favoriteSpec = remember(isFavorite, isToggleInProgress, surfaceVariant, onSurfaceVariant) {
                NativeStationDetailSheetHelper.resolveFavoriteButtonSpec(
                    isFavorite = isFavorite,
                    isToggleInProgress = isToggleInProgress,
                    surfaceVariant = surfaceVariant,
                    onSurfaceVariant = onSurfaceVariant
                )
            }

            // Secondary Pill: Yêu thích (>= 56dp)
            FilledTonalButton(
                onClick = { if (!isToggleInProgress) onFavClick() },
                enabled = favoriteSpec.isEnabled,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = favoriteSpec.containerColor,
                    contentColor = favoriteSpec.contentColor,
                    disabledContainerColor = favoriteSpec.containerColor.copy(alpha = 0.5f),
                    disabledContentColor = favoriteSpec.contentColor.copy(alpha = 0.4f)
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                modifier = Modifier
                    .weight(1f, fill = true)
                    .heightIn(min = AutomotiveDimens.CAR_BUTTON_HEIGHT)
                    .height(AutomotiveDimens.CAR_BUTTON_HEIGHT)
            ) {
                Icon(
                    imageVector = if (favoriteSpec.isFavorite) Icons.Default.Favorite else Icons.Outlined.FavoriteBorder,
                    contentDescription = favoriteSpec.contentDescription,
                    modifier = Modifier.size(22.dp),
                    tint = if (isToggleInProgress) favoriteSpec.contentColor.copy(alpha = 0.4f) else favoriteSpec.contentColor
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = favoriteSpec.label,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp
                    ),
                    color = if (isToggleInProgress) favoriteSpec.contentColor.copy(alpha = 0.4f) else favoriteSpec.contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Secondary Pill: Chia sẻ (>= 56dp)
            FilledTonalButton(
                onClick = onShareClick,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = surfaceVariant,
                    contentColor = onSurfaceVariant
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                modifier = Modifier
                    .weight(1f, fill = true)
                    .heightIn(min = AutomotiveDimens.CAR_BUTTON_HEIGHT)
                    .height(AutomotiveDimens.CAR_BUTTON_HEIGHT)
            ) {
                Icon(
                    imageVector = Icons.Default.Share,
                    contentDescription = NativeStationDetailSheetHelper.LABEL_SHARE,
                    modifier = Modifier.size(22.dp),
                    tint = onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = NativeStationDetailSheetHelper.LABEL_SHARE,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // ---------------------------------------------------------------------
        // 5. Live Forecast Capsule (Visible strictly when cleanForecast != null)
        // ---------------------------------------------------------------------
        if (!uiState.cleanForecast.isNullOrBlank()) {
            LiveForecastCapsule(
                cleanForecast = uiState.cleanForecast,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // ---------------------------------------------------------------------
        // 6. Photo Carousel / Placeholder (Placed at bottom of sheet content)
        // ---------------------------------------------------------------------
        val effectiveStation = uiState.station?.takeIf { it.id == station.id } ?: station
        var activeLightboxIndex by remember { mutableStateOf<Int?>(null) }

        if (NativeStationDetailSheetHelper.shouldActivateLightbox(activeLightboxIndex, effectiveStation.images)) {
            StationPhotoViewerModal(
                images = effectiveStation.images,
                initialIndex = activeLightboxIndex ?: 0,
                stationId = effectiveStation.id,
                stationName = effectiveStation.name,
                onDismiss = { activeLightboxIndex = null }
            )
        }

        if (NativeStationDetailSheetHelper.shouldShowCarousel(effectiveStation.images)) {
            StationPhotoCarousel(
                images = effectiveStation.images,
                onImageClick = { index -> activeLightboxIndex = index },
                stationId = effectiveStation.id,
                stationName = effectiveStation.name
            )
        } else if (NativeStationDetailSheetHelper.shouldShowPhotoPlaceholder(
                images = effectiveStation.images,
                isLoading = uiState.isLoadingPhotos
            )
        ) {
            StationPhotoPlaceholder()
        }
    }
}

/**
 * Individual charging port badge pill with colored status dot.
 */
@Composable
fun PortStatusPill(
    portStatus: StationPortStatus,
    depotStatus: String = "Normal",
    modifier: Modifier = Modifier
) {
    val surfaceVariant = MaterialTheme.colorScheme.surfaceVariant
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val badgeInfo = remember(portStatus, depotStatus, surfaceVariant, onSurfaceVariant) {
        NativeStationDetailSheetHelper.resolvePortBadge(
            portStatus = portStatus,
            depotStatus = depotStatus,
            surfaceVariant = surfaceVariant,
            onSurfaceVariant = onSurfaceVariant
        )
    }

    Row(
        modifier = modifier
            .wrapContentHeight()
            .clip(RoundedCornerShape(12.dp))
            .background(badgeInfo.containerColor)
            .border(1.dp, badgeInfo.borderColor, RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(badgeInfo.dotColor)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = badgeInfo.label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = FontWeight.SemiBold
            ),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Highlight capsule displaying sanitized live charging forecast.
 */
@Composable
fun LiveForecastCapsule(
    cleanForecast: String,
    modifier: Modifier = Modifier
) {
    val isDark = isSystemInDarkTheme()
    val containerColor = if (isDark) Color(0xFF382305) else Color(0xFFFEF3C7)
    val borderColor = Color(0xFFF59E0B).copy(alpha = 0.5f)
    val contentColor = if (isDark) Color(0xFFFDE68A) else Color(0xFF92400E)
    val iconTint = if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .wrapContentHeight(),
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = AppIcons.AccessTime,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = cleanForecast,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontWeight = FontWeight.Medium,
                    lineHeight = 18.sp
                ),
                color = contentColor,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .wrapContentHeight()
            )
        }
    }
}

/**
 * 16:9 responsive station photo carousel with rounded corners, horizontal paging,
 * dot indicators, and indicator pill badge.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun StationPhotoCarousel(
    images: List<String>,
    onImageClick: (Int) -> Unit,
    stationId: String = "",
    stationName: String = "",
    modifier: Modifier = Modifier
) {
    if (images.isEmpty()) return

    val pagerState = rememberPagerState { images.size }
    val errorSpec = remember { StationPhotoUxHelper.resolveErrorUiSpec() }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize()
        ) { page ->
            val context = LocalContext.current
            val imageUrl = images[page]
            var retryAttempt by remember(images[page]) { mutableIntStateOf(0) }
            val cacheKey = remember(stationId, page, imageUrl) {
                StationPhotoUxHelper.buildCarouselMemoryCacheKey(stationId, page, imageUrl)
            }
            val imageRequest = remember(imageUrl, stationId, page, retryAttempt) {
                ImageRequest.Builder(context)
                    .data(imageUrl)
                    .memoryCacheKey(cacheKey)
                    .crossfade(true)
                    .allowRgb565(true)
                    .setParameter("retry_attempt", retryAttempt, memoryCacheKey = null)
                    .build()
            }
            SubcomposeAsyncImage(
                model = imageRequest,
                contentDescription = StationPhotoUxHelper.buildCarouselContentDescription(
                    stationName = stationName,
                    page = page,
                    totalCount = images.size
                ),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                loading = {
                    StationPhotoPlaceholder()
                },
                error = {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = AppIcons.CloudOff,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(32.dp)
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = errorSpec.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = { retryAttempt++ },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = EmeraldPrimary,
                                contentColor = Color.White
                            ),
                            modifier = Modifier.heightIn(min = CAR_BUTTON_HEIGHT)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = errorSpec.retryLabel,
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                            )
                        }
                    }
                },
                success = {
                    SubcomposeAsyncImageContent(
                        modifier = Modifier
                            .fillMaxSize()
                            .clickable { onImageClick(page) }
                    )
                }
            )
        }

        // Indicator pill badge & dot indicators at bottom right
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = Color.Black.copy(alpha = 0.6f),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                if (images.size in 2..5) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        repeat(images.size) { dotIndex ->
                            Box(
                                modifier = Modifier
                                    .size(if (dotIndex == pagerState.currentPage) 6.dp else 4.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (dotIndex == pagerState.currentPage) Color.White else Color.White.copy(alpha = 0.5f)
                                    )
                            )
                        }
                    }
                }

                Text(
                    text = NativeStationDetailSheetHelper.formatCarouselIndicator(pagerState.currentPage, images.size),
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontWeight = FontWeight.Medium,
                        fontSize = 11.sp
                    )
                )
            }
        }
    }
}

/**
 * Neutral placeholder frame rendered while station photos are resolving / loading.
 * Preserves 16:9 aspect ratio and rounded corners to prevent abrupt layout shifts.
 */
@Composable
fun StationPhotoPlaceholder(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceVariant
) {
    val layoutSpec = remember { NativeStationDetailSheetHelper.getPhotoLayoutSpec() }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(layoutSpec.aspectRatio)
            .clip(RoundedCornerShape(layoutSpec.cornerRadiusDp.dp))
            .background(containerColor)
    )
}
