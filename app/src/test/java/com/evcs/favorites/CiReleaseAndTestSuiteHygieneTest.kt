package com.evcs.favorites

import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.focus.FocusModeTelemetryEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Single Comprehensive File-Based Test for Phase 01:
 * CI/CD Release Hardening & Test Suite Stabilization.
 *
 * Verifies:
 * 1. `app/build.gradle.kts` removes debug signing on `release`, configures `signingConfigs.release`
 *    plus dynamic `versionCode`/`versionName`, and enforces fail-fast signing validation.
 * 2. `.github/workflows/android.yml` configures `concurrency:`, pins all `uses:` actions by
 *    40-char commit SHA, enforces `:app:testDebugUnitTest` + `:app:lintRelease` with timeout
 *    before `assembleRelease`, fails fast on missing keystore secrets, passes dynamic version
 *    properties, and verifies the APK signature via `apksigner` rejecting `CN=Android Debug`.
 * 3. `FocusModeTelemetryEngine` inside `runTest` with a failing intermediate assertion and
 *    `try/finally { engine.stop() }` exits immediately without hanging `TestCoroutineScheduler`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CiReleaseAndTestSuiteHygieneTest {

    private fun resolveProjectFile(relativePath: String): File {
        val userDir = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            File(userDir, relativePath),
            File(userDir.parentFile, relativePath),
            File(relativePath),
            File("../$relativePath")
        )
        return candidates.firstOrNull { it.exists() }
            ?: throw AssertionError("Could not locate $relativePath from ${userDir.absolutePath}")
    }

    @Test
    fun buildGradle_removesDebugSigningOnRelease_andConfiguresDynamicVersioningAndFailFastGuard() {
        val gradleFile = resolveProjectFile("app/build.gradle.kts")
        val content = gradleFile.readText()

        // 1. Release build type must never sign with debug key
        val buildTypesIdx = content.indexOf("buildTypes")
        assertTrue("app/build.gradle.kts must declare buildTypes", buildTypesIdx >= 0)
        val releaseIdx = content.indexOf("release", buildTypesIdx)
        assertTrue("app/build.gradle.kts must declare release buildType", releaseIdx > buildTypesIdx)
        assertFalse(
            "app/build.gradle.kts must never reference signingConfigs.getByName(\"debug\")",
            content.contains("signingConfigs.getByName(\"debug\")")
        )

        // 2. Release signingConfig created and wired to injected or env/local.properties credentials
        assertTrue(
            "signingConfigs must create release config",
            content.contains("create(\"release\")")
        )
        assertTrue(
            "release signing must support android.injected.signing.store.file",
            content.contains("android.injected.signing.store.file")
        )
        assertTrue(
            "release signing must support SIGNING_STORE_FILE",
            content.contains("SIGNING_STORE_FILE")
        )

        // 3. Dynamic versionCode and versionName
        assertTrue(
            "versionCode must support -PappVersionCode",
            content.contains("appVersionCode")
        )
        assertTrue(
            "versionCode must support GITHUB_RUN_NUMBER fallback",
            content.contains("GITHUB_RUN_NUMBER")
        )
        assertTrue(
            "versionName must support -PappVersionName",
            content.contains("appVersionName")
        )

        // 4. Fail-fast GradleException guard for release packaging tasks
        assertTrue(
            "assembleRelease and bundleRelease must fail fast via GradleException if signing is missing",
            content.contains("assembleRelease") &&
                content.contains("bundleRelease") &&
                content.contains("GradleException")
        )
    }

    @Test
    fun githubWorkflow_enforcesConcurrencyShaPinningTestLintGatesAndApksignerVerification() {
        val workflowFile = resolveProjectFile(".github/workflows/android.yml")
        val content = workflowFile.readText()
        val lines = workflowFile.readLines()

        // 1. Concurrency lock
        assertTrue("Workflow must define concurrency:", content.contains("concurrency:"))
        assertTrue("Workflow concurrency must set cancel-in-progress: false", content.contains("cancel-in-progress: false"))

        // 2. All uses: references must be pinned to immutable 40-char lowercase hex commit SHAs
        val usesLines = lines.map { it.trim() }.filter { it.startsWith("uses:") || it.startsWith("- uses:") }
        assertTrue("Workflow must contain action uses: steps", usesLines.size >= 3)
        val shaPinnedPattern = Regex("""^(?:-\s*)?uses:\s+[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+@[0-9a-f]{40}(?:\s+#.*)?$""")
        for (usesLine in usesLines) {
            assertTrue(
                "Action must be pinned to a 40-char commit SHA: $usesLine",
                shaPinnedPattern.matches(usesLine)
            )
        }

        // 3. Base-10 minor version arithmetic and dynamic version injection
        assertTrue(
            "Tag calculation must use base-10 arithmetic (10#)",
            content.contains("10#")
        )
        assertTrue(
            "Release build must pass -PappVersionCode",
            content.contains("-PappVersionCode=")
        )
        assertTrue(
            "Release build must pass -PappVersionName",
            content.contains("-PappVersionName=")
        )

        // 4. Mandatory test & lint gate with timeout before assembleRelease and release upload
        val testLintIdx = content.indexOf(":app:testDebugUnitTest")
        val lintReleaseIdx = content.indexOf(":app:lintRelease")
        val assembleReleaseIdx = content.indexOf(":app:assembleRelease")
        val apksignerIdx = content.indexOf("apksigner")
        val ghReleaseIdx = content.indexOf("softprops/action-gh-release@")

        assertTrue("Workflow must run :app:testDebugUnitTest", testLintIdx >= 0)
        assertTrue("Workflow must run :app:lintRelease", lintReleaseIdx >= 0)
        assertTrue("Workflow must specify timeout-minutes on test/lint step", content.contains("timeout-minutes:"))
        assertTrue("Workflow must run :app:assembleRelease", assembleReleaseIdx > 0)
        assertTrue("Tests & lint must run before assembleRelease", testLintIdx < assembleReleaseIdx && lintReleaseIdx < assembleReleaseIdx)
        assertTrue("Workflow must verify APK signature with apksigner before release upload", apksignerIdx in (assembleReleaseIdx + 1) until ghReleaseIdx)

        // 5. Fail-fast on missing keystore secrets & reject Android Debug cert
        assertFalse(
            "Workflow must not contain unsigned/default release fallback message",
            content.contains("building release with default configuration")
        )
        assertTrue(
            "Workflow must verify apksigner --print-certs and reject CN=Android Debug",
            content.contains("verify --print-certs") && content.contains("CN=Android Debug")
        )
    }

    @Test
    fun focusModeTelemetryEngine_tryFinallyStopPreventsInfiniteRunTestHangOnAssertionFailure() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var pollCount = 0

        val station = Station(
            id = "st_hygiene_01",
            name = "Landmark 81",
            address = "720A Dien Bien Phu",
            latitude = 10.7950,
            longitude = 106.7218,
            summary = "24/7",
            connectors = "150kW",
            depotStatus = "Normal",
            powers = listOf(
                PowerPort(typeWatts = 150_000L, label = "150kW", availablePlugs = 2, totalPlugs = 4)
            ),
            totalAvailablePlugs = 2,
            totalPlugs = 4,
            evse = "VinFast"
        )

        val engine = FocusModeTelemetryEngine(
            initialStation = station,
            fetchStationTelemetry = { _, _, _ ->
                pollCount++
                Result.success(station)
            },
            locationProvider = { Pair(10.7950, 106.7218) },
            defaultDispatcher = testDispatcher,
            coroutineScope = testScope
        )

        var caughtFailure: AssertionError? = null
        try {
            engine.start()
            try {
                assertTrue(engine.isRunning)
                testScheduler.advanceTimeBy(1L)
                assertEquals(1, pollCount)

                // Advance one polling interval (10s)
                testScheduler.advanceTimeBy(FocusModeTelemetryEngine.INTERVAL_FIXED_MS)
                testScheduler.runCurrent()
                assertEquals(2, pollCount)

                // Simulate a failing intermediate assertion while polling is active
                assertEquals(999, pollCount)
            } finally {
                engine.stop()
            }
        } catch (e: AssertionError) {
            caughtFailure = e
        }

        assertTrue("Intermediate assertion must have fired", caughtFailure != null)
        assertFalse("Engine must be stopped cleanly by finally block", engine.isRunning)

        // Advancing virtual time further must produce 0 additional polls and exit runTest immediately
        testScheduler.advanceTimeBy(60_000L)
        testScheduler.runCurrent()
        assertEquals(2, pollCount)
    }
}
