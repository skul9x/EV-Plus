package com.evcs.favorites.ui.components

import androidx.compose.ui.unit.dp
import com.evcs.favorites.data.routing.RoutingAttemptOutcome
import com.evcs.favorites.data.routing.RoutingEngineAttempt
import com.evcs.favorites.data.routing.RoutingEngineMode
import com.evcs.favorites.data.routing.RoutingEngineType
import com.evcs.favorites.data.routing.RoutingLiveStatus
import com.evcs.favorites.data.routing.RoutingSettings
import com.evcs.favorites.ui.theme.AppIcons
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Comprehensive verification test for Phase 03:
 * Routing Settings UI Components & Automotive UX.
 */
class RoutingSettingsComponentsContractTest {

    private fun resolveSourceFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app/$relativePath"),
            File("../app/$relativePath")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate source file: $relativePath (cwd=${File(".").absolutePath})")
    }

    @Test
    fun buildStatusModel_coversAllSixRoutingLiveStatusStates() {
        val nowMs = 1_700_000_000_000L

        // 1. Idle
        val idleModel = RoutingStatusDisplayHelper.buildStatusModel(RoutingLiveStatus.Idle, nowMs)
        assertEquals(RoutingStatusTone.IDLE, idleModel.tone)
        assertTrue(idleModel.headline.isNotBlank())
        assertTrue(idleModel.diagnosticLines.isEmpty())

        // 2. Calculating
        val calcModel = RoutingStatusDisplayHelper.buildStatusModel(
            RoutingLiveStatus.Calculating(
                mode = RoutingEngineMode.AUTO,
                startedAtMs = nowMs - 2_000L
            ),
            nowMs
        )
        assertEquals(RoutingStatusTone.CALCULATING, calcModel.tone)
        assertTrue(calcModel.subtitle.contains("Tự động"))
        assertEquals("Vừa xong", calcModel.freshnessLabel)

        // 3. Active primary (HERE, isFallback = false -> PRIMARY_OK)
        val primaryModel = RoutingStatusDisplayHelper.buildStatusModel(
            RoutingLiveStatus.Active(
                mode = RoutingEngineMode.AUTO,
                engineUsed = RoutingEngineType.HERE,
                isFallback = false,
                primaryExpectedEngine = RoutingEngineType.HERE,
                attempts = listOf(
                    RoutingEngineAttempt(
                        engine = RoutingEngineType.HERE,
                        outcome = RoutingAttemptOutcome.SUCCESS,
                        latencyMs = 240L
                    )
                ),
                latencyMs = 240L,
                updatedAtMs = nowMs - 3_000L,
                stationCount = 10
            ),
            nowMs
        )
        assertEquals(RoutingStatusTone.PRIMARY_OK, primaryModel.tone)
        assertTrue(primaryModel.headline.contains("HERE Matrix v8"))
        assertEquals("240ms", primaryModel.latencyLabel)
        assertEquals("Vừa xong", primaryModel.freshnessLabel)
        assertTrue(primaryModel.subtitle.contains("10 trạm"))
        assertEquals(1, primaryModel.diagnosticLines.size)
        assertTrue(primaryModel.diagnosticLines.first().contains("Thành công"))

        // 4. Active fallback (HERE FAILED -> VALHALLA SUCCESS, isFallback = true -> FALLBACK_ACTIVE)
        val fallbackModel = RoutingStatusDisplayHelper.buildStatusModel(
            RoutingLiveStatus.Active(
                mode = RoutingEngineMode.AUTO,
                engineUsed = RoutingEngineType.VALHALLA,
                isFallback = true,
                primaryExpectedEngine = RoutingEngineType.HERE,
                attempts = listOf(
                    RoutingEngineAttempt(
                        engine = RoutingEngineType.HERE,
                        outcome = RoutingAttemptOutcome.FAILED,
                        latencyMs = 510L,
                        detail = "HTTP 503"
                    ),
                    RoutingEngineAttempt(
                        engine = RoutingEngineType.VALHALLA,
                        outcome = RoutingAttemptOutcome.SUCCESS,
                        latencyMs = 320L
                    )
                ),
                latencyMs = 830L,
                updatedAtMs = nowMs - 35_000L,
                stationCount = 8
            ),
            nowMs
        )
        assertEquals(RoutingStatusTone.FALLBACK_ACTIVE, fallbackModel.tone)
        assertTrue(fallbackModel.headline.contains("dự phòng"))
        assertTrue(fallbackModel.headline.contains("Valhalla OSM"))
        assertEquals("830ms", fallbackModel.latencyLabel)
        assertEquals("35 giây trước", fallbackModel.freshnessLabel)
        assertEquals(2, fallbackModel.diagnosticLines.size)
        assertTrue(fallbackModel.diagnosticLines[0].contains("HTTP 503"))
        assertTrue(fallbackModel.diagnosticLines[1].contains("Valhalla OSM"))

        // 5. Active Haversine (OFFLINE_OR_HAVERSINE)
        val haversineModel = RoutingStatusDisplayHelper.buildStatusModel(
            RoutingLiveStatus.Active(
                mode = RoutingEngineMode.AUTO,
                engineUsed = RoutingEngineType.HAVERSINE,
                isFallback = true,
                primaryExpectedEngine = RoutingEngineType.HERE,
                attempts = listOf(
                    RoutingEngineAttempt(
                        engine = RoutingEngineType.GOOGLE,
                        outcome = RoutingAttemptOutcome.SKIPPED_NO_KEY
                    )
                ),
                latencyMs = 2L,
                updatedAtMs = nowMs - 125_000L,
                stationCount = 5
            ),
            nowMs
        )
        assertEquals(RoutingStatusTone.OFFLINE_OR_HAVERSINE, haversineModel.tone)
        assertTrue(haversineModel.headline.contains("Haversine"))
        assertTrue(haversineModel.headline.contains("Offline"))
        assertEquals("2 phút trước", haversineModel.freshnessLabel)
        assertTrue(haversineModel.diagnosticLines.first().contains("chưa có API Key"))

        // 6. Failed (ERROR)
        val failedModel = RoutingStatusDisplayHelper.buildStatusModel(
            RoutingLiveStatus.Failed(
                mode = RoutingEngineMode.HERE_ONLY,
                attempts = listOf(
                    RoutingEngineAttempt(
                        engine = RoutingEngineType.HERE,
                        outcome = RoutingAttemptOutcome.FAILED,
                        latencyMs = 1_200L,
                        detail = "Timeout"
                    )
                ),
                latencyMs = 1_200L,
                updatedAtMs = nowMs - 5_000L,
                reason = "Mất kết nối mạng"
            ),
            nowMs
        )
        assertEquals(RoutingStatusTone.ERROR, failedModel.tone)
        assertEquals("Mất kết nối mạng", failedModel.subtitle)
        assertEquals("1200ms", failedModel.latencyLabel)
        assertEquals(1, failedModel.diagnosticLines.size)
    }

    @Test
    fun formatRelativeFreshness_boundaryChecks() {
        val nowMs = 1_700_000_000_000L

        assertEquals("", RoutingStatusDisplayHelper.formatRelativeFreshness(0L, nowMs))
        assertEquals("Vừa xong", RoutingStatusDisplayHelper.formatRelativeFreshness(nowMs, nowMs))
        assertEquals("Vừa xong", RoutingStatusDisplayHelper.formatRelativeFreshness(nowMs - 4_000L, nowMs))
        assertEquals("35 giây trước", RoutingStatusDisplayHelper.formatRelativeFreshness(nowMs - 35_000L, nowMs))
        assertEquals("2 phút trước", RoutingStatusDisplayHelper.formatRelativeFreshness(nowMs - 125_000L, nowMs))
        assertEquals("1 giờ trước", RoutingStatusDisplayHelper.formatRelativeFreshness(nowMs - 3_600_000L, nowMs))
        // Future clock skew clamps safely to 0s -> "Vừa xong"
        assertEquals("Vừa xong", RoutingStatusDisplayHelper.formatRelativeFreshness(nowMs + 5_000L, nowMs))
    }

    @Test
    fun routingModeAndFallbackSimulation_verifiesOrderingAndBadges() {
        val defaultOrder = RoutingSettings.DEFAULT_FALLBACK_ORDER
        assertEquals(
            listOf(
                RoutingEngineType.HERE,
                RoutingEngineType.VALHALLA,
                RoutingEngineType.OSRM,
                RoutingEngineType.GOOGLE
            ),
            defaultOrder
        )

        // Boundary no-ops: moving first up or last down preserves order
        assertEquals(defaultOrder, RoutingSettings.moveEngine(defaultOrder, RoutingEngineType.HERE, -1))
        assertEquals(defaultOrder, RoutingSettings.moveEngine(defaultOrder, RoutingEngineType.GOOGLE, +1))

        // Valid moves
        val movedUp = RoutingSettings.moveEngine(defaultOrder, RoutingEngineType.VALHALLA, -1)
        assertEquals(RoutingEngineType.VALHALLA, movedUp.first())
        assertEquals(RoutingEngineType.HERE, movedUp[1])

        val movedDown = RoutingSettings.moveEngine(movedUp, RoutingEngineType.VALHALLA, +1)
        assertEquals(defaultOrder, movedDown)

        // Mode labels & fixed modes list
        val fixedModes = RoutingStatusDisplayHelper.fixedEngineModes()
        assertEquals(5, fixedModes.size)
        assertFalse(fixedModes.contains(RoutingEngineMode.AUTO))
        RoutingEngineMode.entries.forEach { mode ->
            assertTrue(RoutingStatusDisplayHelper.modeDisplayLabel(mode).isNotBlank())
            assertTrue(RoutingStatusDisplayHelper.modeDescription(mode).isNotBlank())
        }

        // Custom OSRM validation rejects malformed URLs cleanly without saving
        val invalidUrlResult = RoutingSettings.validateCustomOsrmUrl("ftp://invalid-scheme")
        assertFalse(invalidUrlResult.isValid)
        assertNotNull(invalidUrlResult.errorMessage)
        assertNull(invalidUrlResult.normalizedUrl)

        val validUrlResult = RoutingSettings.validateCustomOsrmUrl(" https://osrm.evplus.vn ")
        assertTrue(validUrlResult.isValid)
        assertEquals("https://osrm.evplus.vn", validUrlResult.normalizedUrl)

        val blankUrlResult = RoutingSettings.validateCustomOsrmUrl("   ")
        assertTrue(blankUrlResult.isValid)
        assertNull(blankUrlResult.normalizedUrl)
    }

    @Test
    fun sourceContract_enforcesAutomotiveTouchTargetsA11yAndNoNestedScroll() {
        val sourceFile = resolveSourceFile("src/main/java/com/evcs/favorites/ui/components/RoutingSettingsComponents.kt")
        val source = sourceFile.readText()

        // Touch targets & automotive ergonomics
        assertTrue("Expected 48.dp touch targets for Up/Down and action buttons", source.contains("48.dp"))
        assertTrue("Expected 56.dp row touch targets", source.contains("56.dp"))
        assertTrue("Expected explicit Vietnamese contentDescription", source.contains("contentDescription = \"Đưa \${info.title} lên\""))
        assertTrue("Expected explicit Vietnamese contentDescription", source.contains("contentDescription = \"Đưa \${info.title} xuống\""))
        assertTrue("Expected explicit visibility toggle contentDescription", source.contains("Ẩn khóa API"))

        // Required Material 3 & Compose primitives
        assertTrue("Expected SingleChoiceSegmentedButtonRow", source.contains("SingleChoiceSegmentedButtonRow"))
        assertTrue("Expected AnimatedVisibility", source.contains("AnimatedVisibility"))
        assertTrue("Expected PasswordVisualTransformation", source.contains("PasswordVisualTransformation"))

        // Forbidden nested scrollables & debug card
        assertFalse("RoutingSettingsComponents.kt must NOT contain LazyColumn", source.contains("LazyColumn"))
        assertFalse("RoutingSettingsComponents.kt must NOT contain verticalScroll", source.contains("verticalScroll"))
        assertFalse("RoutingSettingsComponents.kt must NOT reference DebugLogViewerCard", source.contains("DebugLogViewerCard"))
    }

    @Test
    fun appIcons_instantiatesAllSixNewRoutingVectorsCleanly() {
        val icons = listOf(
            "Route" to AppIcons.Route,
            "KeyboardArrowUp" to AppIcons.KeyboardArrowUp,
            "KeyboardArrowDown" to AppIcons.KeyboardArrowDown,
            "Visibility" to AppIcons.Visibility,
            "VisibilityOff" to AppIcons.VisibilityOff,
            "Speed" to AppIcons.Speed
        )

        icons.forEach { (expectedName, vector) ->
            assertEquals(expectedName, vector.name)
            assertEquals(24.dp, vector.defaultWidth)
            assertEquals(24.dp, vector.defaultHeight)
            assertEquals(24f, vector.viewportWidth)
            assertEquals(24f, vector.viewportHeight)
            assertTrue("Expected non-empty path nodes in $expectedName", vector.root.size > 0)
        }
    }
}
