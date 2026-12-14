package com.evcs.favorites.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.evcs.favorites.data.routing.RoutingAttemptOutcome
import com.evcs.favorites.data.routing.RoutingEngineAttempt
import com.evcs.favorites.data.routing.RoutingEngineMetadata
import com.evcs.favorites.data.routing.RoutingEngineMode
import com.evcs.favorites.data.routing.RoutingEngineType
import com.evcs.favorites.data.routing.RoutingLiveStatus
import com.evcs.favorites.data.routing.RoutingSettings
import com.evcs.favorites.ui.theme.AppIcons
import com.evcs.favorites.ui.theme.DarkCardBackground
import com.evcs.favorites.ui.theme.ElectricCyan
import com.evcs.favorites.ui.theme.EmeraldContainerDark
import com.evcs.favorites.ui.theme.EmeraldPrimary
import com.evcs.favorites.ui.theme.EmeraldPrimaryLight
import com.evcs.favorites.ui.theme.StatusBusy
import com.evcs.favorites.ui.theme.StatusMaintaining
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Semantic traffic-light tone for [RoutingLiveStatusCard].
 */
enum class RoutingStatusTone {
    PRIMARY_OK,
    FALLBACK_ACTIVE,
    OFFLINE_OR_HAVERSINE,
    CALCULATING,
    IDLE,
    ERROR
}

/**
 * Immutable display model produced by [RoutingStatusDisplayHelper.buildStatusModel].
 */
@Immutable
data class RoutingStatusBadgeModel(
    val tone: RoutingStatusTone,
    val headline: String,
    val subtitle: String,
    val latencyLabel: String? = null,
    val freshnessLabel: String? = null,
    val diagnosticLines: List<String> = emptyList()
)

/**
 * Pure Kotlin display-formatting helper for routing status, modes, and relative timestamps.
 */
object RoutingStatusDisplayHelper {

    private val FIXED_MODES: List<RoutingEngineMode> = listOf(
        RoutingEngineMode.HERE_ONLY,
        RoutingEngineMode.VALHALLA_ONLY,
        RoutingEngineMode.OSRM_ONLY,
        RoutingEngineMode.GOOGLE_ONLY,
        RoutingEngineMode.HAVERSINE_ONLY
    )

    fun fixedEngineModes(): List<RoutingEngineMode> = FIXED_MODES

    fun modeDisplayLabel(mode: RoutingEngineMode): String = when (mode) {
        RoutingEngineMode.AUTO -> "Tự động (Fallback)"
        RoutingEngineMode.HERE_ONLY -> "HERE Matrix v8"
        RoutingEngineMode.VALHALLA_ONLY -> "Valhalla OSM"
        RoutingEngineMode.OSRM_ONLY -> "OSRM"
        RoutingEngineMode.GOOGLE_ONLY -> "Google Routes v2"
        RoutingEngineMode.HAVERSINE_ONLY -> "Haversine (Offline)"
    }

    fun modeDescription(mode: RoutingEngineMode): String = when (mode) {
        RoutingEngineMode.AUTO -> "Thử lần lượt theo thứ tự ưu tiên, tự chuyển nguồn nếu lỗi."
        RoutingEngineMode.HERE_ONLY -> "Chỉ dùng HERE Matrix v8 (đường bộ thực tế, ổn định)."
        RoutingEngineMode.VALHALLA_ONLY -> "Chỉ dùng Valhalla OSM (miễn phí, dữ liệu OpenStreetMap)."
        RoutingEngineMode.OSRM_ONLY -> "Chỉ dùng OSRM (hoặc Server OSRM riêng nếu đã cấu hình)."
        RoutingEngineMode.GOOGLE_ONLY -> "Chỉ dùng Google Routes v2 (cần Google API Key BYOK)."
        RoutingEngineMode.HAVERSINE_ONLY -> "Tính đường chim bay offline, không gọi mạng."
    }

    fun formatRelativeFreshness(
        updatedAtMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        if (updatedAtMs <= 0L) return ""
        val diffSeconds = ((nowMs - updatedAtMs).coerceAtLeast(0L)) / 1000L
        return when {
            diffSeconds < 10L -> "Vừa xong"
            diffSeconds < 60L -> "$diffSeconds giây trước"
            diffSeconds < 3600L -> "${diffSeconds / 60L} phút trước"
            else -> "${diffSeconds / 3600L} giờ trước"
        }
    }

    fun buildStatusModel(
        liveStatus: RoutingLiveStatus,
        nowMs: Long = System.currentTimeMillis()
    ): RoutingStatusBadgeModel = when (liveStatus) {
        RoutingLiveStatus.Idle -> RoutingStatusBadgeModel(
            tone = RoutingStatusTone.IDLE,
            headline = "Chưa có dữ liệu định tuyến",
            subtitle = "Hệ thống sẽ tự động cập nhật khi có vị trí GPS hoặc khi bạn kiểm tra kết nối."
        )

        is RoutingLiveStatus.Calculating -> RoutingStatusBadgeModel(
            tone = RoutingStatusTone.CALCULATING,
            headline = "Đang tính toán quãng đường...",
            subtitle = "Chế độ: ${modeDisplayLabel(liveStatus.mode)}",
            freshnessLabel = formatRelativeFreshness(liveStatus.startedAtMs, nowMs)
        )

        is RoutingLiveStatus.Active -> {
            val engineInfo = RoutingEngineMetadata.getDisplayInfo(liveStatus.engineUsed)
            val tone = when {
                liveStatus.engineUsed == RoutingEngineType.HAVERSINE -> RoutingStatusTone.OFFLINE_OR_HAVERSINE
                liveStatus.isFallback -> RoutingStatusTone.FALLBACK_ACTIVE
                else -> RoutingStatusTone.PRIMARY_OK
            }
            val headline = when (tone) {
                RoutingStatusTone.OFFLINE_OR_HAVERSINE -> "Đang dùng: ${engineInfo.title} (Offline)"
                RoutingStatusTone.FALLBACK_ACTIVE -> "Đang dùng dự phòng: ${engineInfo.title}"
                else -> "Đang hoạt động: ${engineInfo.title}"
            }
            val subtitleParts = buildList {
                add("Chế độ: ${modeDisplayLabel(liveStatus.mode)}")
                if (liveStatus.stationCount > 0) {
                    add("${liveStatus.stationCount} trạm")
                }
                if (liveStatus.usedCustomOsrm) {
                    add("Server riêng")
                }
                if (liveStatus.fromCache) {
                    add("Từ bộ nhớ đệm")
                }
            }
            val latencyLabel = when {
                liveStatus.fromCache && liveStatus.latencyMs <= 0L -> "Cache"
                liveStatus.fromCache -> "Cache (${liveStatus.latencyMs}ms)"
                else -> "${liveStatus.latencyMs}ms"
            }
            RoutingStatusBadgeModel(
                tone = tone,
                headline = headline,
                subtitle = subtitleParts.joinToString(" • "),
                latencyLabel = latencyLabel,
                freshnessLabel = formatRelativeFreshness(liveStatus.updatedAtMs, nowMs).ifBlank { null },
                diagnosticLines = formatAttempts(liveStatus.attempts)
            )
        }

        is RoutingLiveStatus.Failed -> RoutingStatusBadgeModel(
            tone = RoutingStatusTone.ERROR,
            headline = "Định tuyến thất bại",
            subtitle = liveStatus.reason.ifBlank { "Không thể kết nối các nguồn định tuyến." },
            latencyLabel = if (liveStatus.latencyMs > 0L) "${liveStatus.latencyMs}ms" else null,
            freshnessLabel = formatRelativeFreshness(liveStatus.updatedAtMs, nowMs).ifBlank { null },
            diagnosticLines = formatAttempts(liveStatus.attempts)
        )
    }

    private fun formatAttempts(attempts: List<RoutingEngineAttempt>): List<String> {
        return attempts.map { attempt ->
            val engineTitle = RoutingEngineMetadata.getDisplayInfo(attempt.engine).title
            val serverTag = if (attempt.usedCustomServer) " (Server riêng)" else ""
            val outcomeLabel = when (attempt.outcome) {
                RoutingAttemptOutcome.SUCCESS -> "Thành công"
                RoutingAttemptOutcome.FAILED -> "Lỗi"
                RoutingAttemptOutcome.SKIPPED_NO_KEY -> "Bỏ qua (chưa có API Key)"
                RoutingAttemptOutcome.SKIPPED_UNAVAILABLE -> "Bỏ qua (không khả dụng)"
            }
            val timing = if (attempt.latencyMs > 0L) " • ${attempt.latencyMs}ms" else ""
            val detail = attempt.detail?.trim()?.takeIf { it.isNotEmpty() }?.let { " — $it" }.orEmpty()
            "$engineTitle$serverTag: $outcomeLabel$timing$detail"
        }
    }
}

/**
 * Displays live routing engine status, latency, freshness, fallback diagnostics, and an
 * on-demand connection probe button.
 */
@Composable
fun RoutingLiveStatusCard(
    liveStatus: RoutingLiveStatus,
    isProbing: Boolean,
    onProbeClick: () -> Unit,
    modifier: Modifier = Modifier,
    nowMs: Long? = null
) {
    var currentTimeMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(liveStatus, nowMs) {
        if (nowMs == null) {
            currentTimeMs = System.currentTimeMillis()
            while (liveStatus is RoutingLiveStatus.Active) {
                delay(15_000L)
                currentTimeMs = System.currentTimeMillis()
            }
        }
    }

    val effectiveNowMs = nowMs ?: currentTimeMs
    val model = remember(liveStatus, effectiveNowMs) {
        RoutingStatusDisplayHelper.buildStatusModel(liveStatus, effectiveNowMs)
    }
    val toneColor = remember(model.tone) {
        when (model.tone) {
            RoutingStatusTone.PRIMARY_OK -> EmeraldPrimary
            RoutingStatusTone.FALLBACK_ACTIVE -> StatusMaintaining
            RoutingStatusTone.OFFLINE_OR_HAVERSINE -> Color(0xFF94A3B8)
            RoutingStatusTone.CALCULATING -> ElectricCyan
            RoutingStatusTone.IDLE -> Color(0xFF94A3B8)
            RoutingStatusTone.ERROR -> StatusBusy
        }
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = DarkCardBackground),
        border = BorderStroke(1.dp, EmeraldPrimary.copy(alpha = 0.25f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            RoutingCardHeader(
                icon = AppIcons.Speed,
                title = "Trạng thái định tuyến trực tiếp",
                subtitle = "Nguồn đang chạy, độ trễ & lịch sử dự phòng"
            )

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.45f),
                border = BorderStroke(1.dp, toneColor.copy(alpha = 0.4f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(toneColor)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = model.headline,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        model.latencyLabel?.let { latency ->
                            Spacer(modifier = Modifier.width(8.dp))
                            RoutingStatusPill(
                                text = latency,
                                accentColor = toneColor
                            )
                        }
                    }

                    Text(
                        text = model.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    model.freshnessLabel?.let { freshness ->
                        Text(
                            text = "Cập nhật: $freshness",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (model.diagnosticLines.isNotEmpty()) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            model.diagnosticLines.forEach { line ->
                                Text(
                                    text = "• $line",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = onProbeClick,
                enabled = !isProbing,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, EmeraldPrimary.copy(alpha = 0.6f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = EmeraldPrimaryLight),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
            ) {
                if (isProbing) {
                    CircularProgressIndicator(
                        color = EmeraldPrimary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "Đang kiểm tra kết nối...",
                        fontWeight = FontWeight.SemiBold
                    )
                } else {
                    Icon(
                        imageVector = AppIcons.Speed,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Kiểm tra kết nối ngay",
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

/**
 * Allows switching between custom-ordered automatic fallback (`AUTO`) and strict single-engine
 * mode, reordering the 4 remote engines with automotive-safe `48.dp` Up/Down buttons, and
 * toggling `autoFallbackEnabled`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoutingModeAndFallbackCard(
    settings: RoutingSettings,
    onSelectMode: (RoutingEngineMode) -> Unit,
    onMoveEngine: (RoutingEngineType, Int) -> Unit,
    onAutoFallbackChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    var lastFixedMode by rememberSaveable {
        mutableStateOf(
            if (settings.preferredEngine != RoutingEngineMode.AUTO) {
                settings.preferredEngine
            } else {
                RoutingEngineMode.HERE_ONLY
            }
        )
    }

    LaunchedEffect(settings.preferredEngine) {
        if (settings.preferredEngine != RoutingEngineMode.AUTO) {
            lastFixedMode = settings.preferredEngine
        }
    }

    val isAutoMode = settings.preferredEngine == RoutingEngineMode.AUTO
    val normalizedOrder = remember(settings.fallbackOrder) {
        RoutingSettings.normalizeFallbackOrder(settings.fallbackOrder)
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = DarkCardBackground),
        border = BorderStroke(1.dp, EmeraldPrimary.copy(alpha = 0.25f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            RoutingCardHeader(
                icon = AppIcons.Route,
                title = "Chế độ & Thứ tự tính quãng đường",
                subtitle = "Chọn tự động dự phòng hoặc cố định một nguồn duy nhất"
            )

            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                val options = listOf("Tự động", "Cố định 1 nguồn")
                options.forEachIndexed { index, label ->
                    val selected = if (index == 0) isAutoMode else !isAutoMode
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                        selected = selected,
                        onClick = {
                            if (index == 0) {
                                onSelectMode(RoutingEngineMode.AUTO)
                            } else {
                                onSelectMode(lastFixedMode)
                            }
                        },
                        colors = SegmentedButtonDefaults.colors(
                            activeContainerColor = EmeraldContainerDark,
                            activeContentColor = EmeraldPrimaryLight,
                            activeBorderColor = EmeraldPrimary,
                            inactiveContainerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.4f),
                            inactiveContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                        ),
                        label = {
                            Text(
                                text = label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                            )
                        },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }

            if (isAutoMode) {
                Text(
                    text = "Thứ tự ưu tiên (dùng mũi tên lên/xuống để sắp xếp):",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    normalizedOrder.forEachIndexed { index, engine ->
                        RoutingPriorityRow(
                            rank = index + 1,
                            engine = engine,
                            canMoveUp = index > 0,
                            canMoveDown = index < normalizedOrder.lastIndex,
                            hasGoogleApiKey = settings.googleApiKey.isNotBlank(),
                            hasCustomOsrmUrl = !settings.customOsrmServerUrl.isNullOrBlank(),
                            onMoveUp = { onMoveEngine(engine, -1) },
                            onMoveDown = { onMoveEngine(engine, +1) }
                        )
                    }

                    PinnedHaversineTerminalRow()
                }
            } else {
                Text(
                    text = "Chọn nguồn định tuyến cố định:",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    RoutingStatusDisplayHelper.fixedEngineModes().forEach { mode ->
                        FixedRoutingModeRow(
                            mode = mode,
                            isSelected = settings.preferredEngine == mode,
                            hasGoogleApiKey = settings.googleApiKey.isNotBlank(),
                            onClick = { onSelectMode(mode) }
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Tự động chuyển nguồn dự phòng khi lỗi / timeout",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Nếu tắt, hệ thống chỉ thử nguồn ưu tiên đầu tiên.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Switch(
                    checked = settings.autoFallbackEnabled,
                    onCheckedChange = onAutoFallbackChanged,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = EmeraldPrimary,
                        checkedTrackColor = EmeraldContainerDark,
                        checkedBorderColor = EmeraldPrimary,
                        uncheckedThumbColor = MaterialTheme.colorScheme.outline,
                        uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                )
            }
        }
    }
}

/**
 * Collapsible advanced configuration card for Google Routes API Key (BYOK) and Custom OSRM Server URL.
 */
@Composable
fun RoutingAdvancedConfigCard(
    settings: RoutingSettings,
    onSaveGoogleApiKey: (String) -> Unit,
    onValidateGoogleApiKey: (suspend (String) -> Result<Boolean>)?,
    onSaveCustomOsrmUrl: (String?) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var googleKeyInput by rememberSaveable { mutableStateOf(settings.googleApiKey) }
    var isKeyVisible by rememberSaveable { mutableStateOf(false) }
    var isValidating by remember { mutableStateOf(false) }
    var validationMessage by remember { mutableStateOf<String?>(null) }
    var validationSuccess by remember { mutableStateOf<Boolean?>(null) }

    var customOsrmInput by rememberSaveable { mutableStateOf(settings.customOsrmServerUrl.orEmpty()) }
    var osrmValidationError by remember { mutableStateOf<String?>(null) }

    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(settings.googleApiKey) {
        googleKeyInput = settings.googleApiKey
    }

    LaunchedEffect(settings.customOsrmServerUrl) {
        customOsrmInput = settings.customOsrmServerUrl.orEmpty()
        osrmValidationError = null
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = DarkCardBackground),
        border = BorderStroke(1.dp, EmeraldPrimary.copy(alpha = 0.25f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Surface(
                onClick = { expanded = !expanded },
                color = Color.Transparent,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(EmeraldContainerDark)
                    ) {
                        Icon(
                            imageVector = AppIcons.Key,
                            contentDescription = null,
                            tint = EmeraldPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Cấu hình nâng cao",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Google API Key (BYOK) & Server OSRM riêng",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Icon(
                        imageVector = if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore,
                        contentDescription = if (expanded) "Thu gọn cấu hình nâng cao" else "Mở rộng cấu hình nâng cao",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))

                    // Google Routes API Key (BYOK)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Google Routes API Key (BYOK)",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        OutlinedTextField(
                            value = googleKeyInput,
                            onValueChange = {
                                googleKeyInput = it
                                validationMessage = null
                                validationSuccess = null
                            },
                            label = { Text("API Key") },
                            placeholder = { Text("AIza...") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = if (isKeyVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = {
                                IconButton(
                                    onClick = { isKeyVisible = !isKeyVisible },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(
                                        imageVector = if (isKeyVisible) AppIcons.VisibilityOff else AppIcons.Visibility,
                                        contentDescription = if (isKeyVisible) "Ẩn khóa API" else "Hiện khóa API",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = EmeraldPrimary,
                                focusedLabelColor = EmeraldPrimary,
                                cursorColor = EmeraldPrimary
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Button(
                                onClick = {
                                    val sanitized = RoutingSettingsHelper.sanitizeApiKey(googleKeyInput)
                                    googleKeyInput = sanitized
                                    onSaveGoogleApiKey(sanitized)
                                    validationMessage = if (sanitized.isEmpty()) {
                                        "Đã xóa khóa Google API."
                                    } else {
                                        "Đã lưu khóa Google API."
                                    }
                                    validationSuccess = true
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = EmeraldPrimary,
                                    contentColor = Color.Black
                                ),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                            ) {
                                Text("Lưu", fontWeight = FontWeight.Bold)
                            }

                            if (onValidateGoogleApiKey != null) {
                                OutlinedButton(
                                    onClick = {
                                        val sanitized = RoutingSettingsHelper.sanitizeApiKey(googleKeyInput)
                                        if (sanitized.isEmpty()) {
                                            validationMessage = "Vui lòng nhập API Key trước khi kiểm tra."
                                            validationSuccess = false
                                            return@OutlinedButton
                                        }
                                        if (!isValidating) {
                                            isValidating = true
                                            validationMessage = null
                                            coroutineScope.launch {
                                                try {
                                                    val result = onValidateGoogleApiKey(sanitized)
                                                    result.onSuccess { valid ->
                                                        validationSuccess = valid
                                                        validationMessage = if (valid) {
                                                            "Khóa Google Routes API hợp lệ."
                                                        } else {
                                                            "Khóa Google Routes API không hợp lệ."
                                                        }
                                                    }.onFailure { error ->
                                                        validationSuccess = false
                                                        validationMessage = error.message
                                                            ?.takeIf { it.isNotBlank() }
                                                            ?: "Kiểm tra khóa thất bại."
                                                    }
                                                } finally {
                                                    isValidating = false
                                                }
                                            }
                                        }
                                    },
                                    enabled = !isValidating,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                ) {
                                    if (isValidating) {
                                        CircularProgressIndicator(
                                            color = EmeraldPrimary,
                                            strokeWidth = 2.dp,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    } else {
                                        Text("Kiểm tra khóa", maxLines = 1)
                                    }
                                }
                            }

                            if (googleKeyInput.isNotBlank() || settings.googleApiKey.isNotBlank()) {
                                OutlinedButton(
                                    onClick = {
                                        googleKeyInput = ""
                                        validationMessage = null
                                        validationSuccess = null
                                        onSaveGoogleApiKey("")
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Text("Xóa")
                                }
                            }
                        }

                        validationMessage?.let { message ->
                            val bannerColor = if (validationSuccess == true) EmeraldPrimary else StatusBusy
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = bannerColor.copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, bannerColor.copy(alpha = 0.45f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (validationSuccess == true) EmeraldPrimaryLight else StatusBusy,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))

                    // Custom OSRM Server URL
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Server OSRM riêng (tùy chọn)",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        OutlinedTextField(
                            value = customOsrmInput,
                            onValueChange = {
                                customOsrmInput = it
                                osrmValidationError = null
                            },
                            label = { Text("URL Server OSRM") },
                            placeholder = { Text("https://osrm.example.com") },
                            singleLine = true,
                            isError = osrmValidationError != null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = EmeraldPrimary,
                                focusedLabelColor = EmeraldPrimary,
                                cursorColor = EmeraldPrimary
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )

                        osrmValidationError?.let { errorText ->
                            Text(
                                text = errorText,
                                style = MaterialTheme.typography.bodySmall,
                                color = StatusBusy
                            )
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Button(
                                onClick = {
                                    val result = RoutingSettings.validateCustomOsrmUrl(customOsrmInput)
                                    if (result.isValid) {
                                        osrmValidationError = null
                                        customOsrmInput = result.normalizedUrl.orEmpty()
                                        onSaveCustomOsrmUrl(result.normalizedUrl)
                                    } else {
                                        osrmValidationError = result.errorMessage
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = EmeraldPrimary,
                                    contentColor = Color.Black
                                ),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                            ) {
                                Text("Áp dụng URL", fontWeight = FontWeight.Bold)
                            }

                            OutlinedButton(
                                onClick = {
                                    customOsrmInput = ""
                                    osrmValidationError = null
                                    onSaveCustomOsrmUrl(null)
                                },
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                            ) {
                                Text("Dùng mặc định")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RoutingCardHeader(
    icon: ImageVector,
    title: String,
    subtitle: String
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(EmeraldContainerDark)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = EmeraldPrimary,
                modifier = Modifier.size(20.dp)
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun RoutingStatusPill(
    text: String,
    accentColor: Color
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(accentColor.copy(alpha = 0.14f))
            .border(1.dp, accentColor.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            color = accentColor
        )
    }
}

@Composable
private fun RoutingPriorityRow(
    rank: Int,
    engine: RoutingEngineType,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    hasGoogleApiKey: Boolean,
    hasCustomOsrmUrl: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit
) {
    val info = remember(engine) { RoutingEngineMetadata.getDisplayInfo(engine) }
    val badgeText = when {
        engine == RoutingEngineType.GOOGLE && !hasGoogleApiKey -> "Chưa nhập API Key"
        engine == RoutingEngineType.OSRM && hasCustomOsrmUrl -> "Server riêng"
        else -> null
    }
    val badgeColor = if (engine == RoutingEngineType.GOOGLE && !hasGoogleApiKey) {
        StatusMaintaining
    } else {
        EmeraldPrimaryLight
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.4f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(EmeraldContainerDark)
            ) {
                Text(
                    text = rank.toString(),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    color = EmeraldPrimaryLight
                )
            }

            Spacer(modifier = Modifier.width(10.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = info.title,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    badgeText?.let { label ->
                        RoutingStatusPill(text = label, accentColor = badgeColor)
                    }
                }
                Text(
                    text = info.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            IconButton(
                onClick = onMoveUp,
                enabled = canMoveUp,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = AppIcons.KeyboardArrowUp,
                    contentDescription = "Đưa ${info.title} lên",
                    tint = if (canMoveUp) EmeraldPrimary else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                )
            }

            IconButton(
                onClick = onMoveDown,
                enabled = canMoveDown,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = AppIcons.KeyboardArrowDown,
                    contentDescription = "Đưa ${info.title} xuống",
                    tint = if (canMoveDown) EmeraldPrimary else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                )
            }
        }
    }
}

@Composable
private fun PinnedHaversineTerminalRow() {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.25f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f)),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
            ) {
                Text(
                    text = "5",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.width(10.dp))

            Text(
                text = "5. Haversine — Đường chim bay offline (chốt cuối)",
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun FixedRoutingModeRow(
    mode: RoutingEngineMode,
    isSelected: Boolean,
    hasGoogleApiKey: Boolean,
    onClick: () -> Unit
) {
    val missingGoogleKey = mode == RoutingEngineMode.GOOGLE_ONLY && !hasGoogleApiKey

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (isSelected) {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        } else {
            MaterialTheme.colorScheme.surface.copy(alpha = 0.4f)
        },
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 1.dp,
            color = if (isSelected) {
                EmeraldPrimary
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = RoutingStatusDisplayHelper.modeDisplayLabel(mode),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                        ),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (missingGoogleKey) {
                        RoutingStatusPill(
                            text = "Chưa nhập API Key",
                            accentColor = StatusMaintaining
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = RoutingStatusDisplayHelper.modeDescription(mode),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            RadioButton(
                selected = isSelected,
                onClick = onClick,
                colors = RadioButtonDefaults.colors(
                    selectedColor = EmeraldPrimary,
                    unselectedColor = MaterialTheme.colorScheme.outline
                )
            )
        }
    }
}
