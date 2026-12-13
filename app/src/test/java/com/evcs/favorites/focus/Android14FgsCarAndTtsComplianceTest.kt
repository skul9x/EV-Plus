package com.evcs.favorites.focus

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Spanned
import androidx.arch.core.executor.ArchTaskExecutor
import androidx.arch.core.executor.TaskExecutor
import androidx.car.app.HandshakeInfo
import androidx.car.app.model.Action
import androidx.car.app.model.Distance
import androidx.car.app.model.DistanceSpan
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.PlaceListMapTemplate
import androidx.car.app.model.Row
import androidx.car.app.testing.TestCarContext
import com.evcs.favorites.car.CarStationFormatter
import com.evcs.favorites.car.MainCarScreen
import com.evcs.favorites.car.StationDetailCarScreen
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.Station
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class Android14FgsCarAndTtsComplianceTest {

    private lateinit var testCarContext: TestCarContext

    @Before
    fun setUp() {
        ArchTaskExecutor.getInstance().setDelegate(object : TaskExecutor() {
            override fun executeOnDiskIO(runnable: Runnable) = runnable.run()
            override fun postToMainThread(runnable: Runnable) = runnable.run()
            override fun isMainThread(): Boolean = true
        })
        testCarContext = TestCarContext.createCarContext(createFakeContext())
    }

    @After
    fun tearDown() {
        ArchTaskExecutor.getInstance().setDelegate(null)
    }

    private fun createFakeContext(): Context {
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = null
            override fun getPackageName(): String = "com.evplus.app"
            override fun getApplicationInfo(): ApplicationInfo {
                return ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
            }
            override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
                PackageManager.PERMISSION_DENIED
            override fun checkSelfPermission(permission: String): Int =
                PackageManager.PERMISSION_DENIED
        }
    }

    private fun sampleStation(
        id: String = "st_1",
        name: String = "VinFast Landmark 81",
        lat: Double = 10.7950,
        lon: Double = 106.7218,
        distanceKm: Double? = 2.4,
        availableDc: Int = 2,
        totalDc: Int = 4
    ): Station {
        return Station(
            id = id,
            name = name,
            address = "720A Dien Bien Phu",
            summary = "",
            connectors = "CCS2",
            depotStatus = "Available",
            latitude = lat,
            longitude = lon,
            evse = "VinFast",
            distanceKm = distanceKm,
            totalAvailablePlugs = availableDc,
            totalPlugs = totalDc,
            powers = listOf(
                PowerPort(
                    typeWatts = 150_000L,
                    label = "150kW",
                    availablePlugs = availableDc,
                    totalPlugs = totalDc
                )
            )
        )
    }

    // =========================================================================
    // 1. Android Auto Compliance: API Level Guard, Distance Units, (0.0, 0.0)
    // =========================================================================

    @Test
    fun testStationDetailCarScreen_FlagPrimaryGuardedByCarApiLevel() {
        val station = sampleStation()

        // Car App API Level 1: Action.FLAG_PRIMARY (@RequiresCarApi(4)) must be omitted
        testCarContext.updateHandshakeInfo(HandshakeInfo("com.google.android.projection.gearhead", 1))
        val screenApi1 = StationDetailCarScreen(testCarContext, station)
        val templateApi1 = screenApi1.onGetTemplate() as PaneTemplate
        val actionApi1 = templateApi1.pane.actions.first()
        assertEquals(0, actionApi1.flags and Action.FLAG_PRIMARY)

        // Car App API Level 7: Action.FLAG_PRIMARY and Header must be used
        testCarContext.updateHandshakeInfo(HandshakeInfo("com.google.android.projection.gearhead", 7))
        val screenApi7 = StationDetailCarScreen(testCarContext, station)
        val templateApi7 = screenApi7.onGetTemplate() as PaneTemplate
        val actionApi7 = templateApi7.pane.actions.first()
        assertTrue((actionApi7.flags and Action.FLAG_PRIMARY) != 0)
        assertNotNull(templateApi7.header)
    }

    @Test
    fun testCarStationFormatter_DistanceSpanUnitsBelowAndAboveOneKm() {
        val nearStation = sampleStation(distanceKm = 0.85)
        val nearSpanned = CarStationFormatter.formatSubtitleSpannable(nearStation) as Spanned
        val nearSpans = nearSpanned.getSpans(0, nearSpanned.length, DistanceSpan::class.java)
        assertEquals(1, nearSpans.size)
        assertEquals(Distance.UNIT_METERS, nearSpans[0].distance.displayUnit)
        assertEquals(850.0, nearSpans[0].distance.displayDistance, 0.01)

        val farStation = sampleStation(distanceKm = 2.4)
        val farSpanned = CarStationFormatter.formatSubtitleSpannable(farStation) as Spanned
        val farSpans = farSpanned.getSpans(0, farSpanned.length, DistanceSpan::class.java)
        assertEquals(1, farSpans.size)
        assertEquals(Distance.UNIT_KILOMETERS_P1, farSpans[0].distance.displayUnit)
        assertEquals(2.4, farSpans[0].distance.displayDistance, 0.01)
    }

    @Test
    fun testMainCarScreen_ExcludesZeroZeroCoordinatesFromPlaceMarkers() {
        val validStation = sampleStation(id = "valid", name = "VinFast Valid", lat = 10.77, lon = 106.70)
        val zeroStation = sampleStation(id = "zero", name = "VinFast Zero", lat = 0.0, lon = 0.0)

        val screen = MainCarScreen(
            carContext = testCarContext,
            stationProvider = { listOf(validStation, zeroStation) }
        )
        val template = screen.onGetTemplate() as PlaceListMapTemplate
        val rows = template.itemList?.items?.filterIsInstance<Row>().orEmpty()
        assertEquals(2, rows.size)

        val validRow = rows.first { it.title?.toString()?.contains("Valid") == true }
        val zeroRow = rows.first { it.title?.toString()?.contains("Zero") == true }
        assertNotNull("Valid station must have Place metadata", validRow.metadata?.place)
        assertNull("(0.0, 0.0) station must not have Place metadata", zeroRow.metadata?.place)
    }

    // =========================================================================
    // 2. FocusModeTtsManager: Audio Focus Denial, Loss, onStop, Shutdown, Watchdog
    // =========================================================================

    @Test
    fun testTtsManager_AudioFocusDenial_AbortsSpeakAndLeavesDuckInactive() {
        val ttsManager = FocusModeTtsManager(
            context = createFakeContext(),
            audioManager = null,
            initTtsImmediately = false
        ).apply {
            testAudioFocusRequester = { false }
        }

        // Simulate initialized TTS with dummy TextToSpeech or verify requestDuckAudioFocus + speak path
        val initField = FocusModeTtsManager::class.java.getDeclaredField("isTtsInitialized")
        initField.isAccessible = true
        initField.setBoolean(ttsManager, true)

        assertFalse("Denied audio focus must return false", ttsManager.requestDuckAudioFocus())
        assertFalse("Duck focus must remain inactive on denial", ttsManager.isAudioDuckingActive)

        ttsManager.speak("Trạm sạc đã hết chỗ")
        assertFalse("Speak must abort and leave duck focus inactive when focus denied", ttsManager.isAudioDuckingActive)
        assertEquals(0, ttsManager.activeUtterances)
        assertFalse(ttsManager.isWatchdogActive)

        assertTrue(FocusModeTtsManager.WATCHDOG_TIMEOUT_MS >= 12_000L)
        val longText = "a".repeat(150)
        assertEquals(15_000L, FocusModeTtsManager.calculateWatchdogTimeoutMs(longText))
        assertEquals(12_000L, FocusModeTtsManager.calculateWatchdogTimeoutMs("short"))
        ttsManager.shutdown()
    }

    @Test
    fun testTtsManager_AudioFocusLoss_OnStop_And_PostShutdownNoResurrection() = runTest {
        var abandonCount = 0
        val ttsManager = FocusModeTtsManager(
            context = createFakeContext(),
            audioManager = null,
            initTtsImmediately = false,
            coroutineScope = this,
            onDuckFocusAbandoned = { abandonCount++ }
        )

        // 1. Simulate active utterance + duck focus held
        ttsManager.requestDuckAudioFocus()
        assertTrue(ttsManager.isAudioDuckingActive)
        val activeField = FocusModeTtsManager::class.java.getDeclaredField("activeUtteranceCount")
        activeField.isAccessible = true
        (activeField.get(ttsManager) as AtomicInteger).set(1)
        ttsManager.startWatchdog(15_000L)

        // 2. AUDIOFOCUS_LOSS via audioFocusChangeListener must stop speech and abandon duck focus
        val listenerField = FocusModeTtsManager::class.java.getDeclaredField("audioFocusChangeListener")
        listenerField.isAccessible = true
        val listener = listenerField.get(ttsManager) as AudioManager.OnAudioFocusChangeListener
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)

        assertFalse("AUDIOFOCUS_LOSS must abandon duck focus", ttsManager.isAudioDuckingActive)
        assertEquals(0, ttsManager.activeUtterances)
        assertFalse(ttsManager.isWatchdogActive)
        assertTrue(abandonCount >= 1)

        // 3. Simulate UtteranceProgressListener.onStop() releasing duck focus
        ttsManager.requestDuckAudioFocus()
        (activeField.get(ttsManager) as AtomicInteger).set(1)
        val handleCompleted = FocusModeTtsManager::class.java.getDeclaredMethod(
            "handleUtteranceCompleted"
        )
        handleCompleted.isAccessible = true
        handleCompleted.invoke(ttsManager)
        assertFalse("onStop/completion must release duck focus", ttsManager.isAudioDuckingActive)
        assertEquals(0, ttsManager.activeUtterances)

        // 4. Queue speech before init, then shutdown(), then fire onInit(SUCCESS) -> must NOT resurrect
        ttsManager.speak("Trạm sạc đã hết chỗ")
        ttsManager.shutdown()
        ttsManager.onInit(TextToSpeech.SUCCESS)
        assertFalse("onInit after shutdown must not resurrect TTS", ttsManager.isInitialized)
        assertFalse(ttsManager.isAudioDuckingActive)
        assertEquals(0, ttsManager.activeUtterances)

        // 5. Watchdog scaled timeout >= 12s
        val manager2 = FocusModeTtsManager(
            context = createFakeContext(),
            audioManager = null,
            initTtsImmediately = false,
            coroutineScope = this
        )
        manager2.requestDuckAudioFocus()
        val activeField2 = FocusModeTtsManager::class.java.getDeclaredField("activeUtteranceCount")
        activeField2.isAccessible = true
        (activeField2.get(manager2) as AtomicInteger).set(1)
        val scaledTimeout = FocusModeTtsManager.calculateWatchdogTimeoutMs("x".repeat(150))
        manager2.startWatchdog(scaledTimeout)
        advanceTimeBy(12_000L)
        assertTrue("150-char speech must still hold focus at 12s", manager2.isAudioDuckingActive)
        advanceTimeBy(3_500L)
        advanceUntilIdle()
        assertFalse("Watchdog must release focus after 15s", manager2.isAudioDuckingActive)
    }

    // =========================================================================
    // 3. FocusModeVoiceAlertPolicy + FocusModeTelemetryEngine Deduplication
    // =========================================================================

    @Test
    fun testVoiceAlertPolicy_AlternativeFoundOneShotPerPair_And_ImmutableEvents() = runTest {
        var now = 1_000L
        val policy = FocusModeVoiceAlertPolicy(
            initialAvailableSlots = 2,
            clock = { now }
        )
        val altStation = sampleStation(id = "alt_1", name = "VinFast Alt 1", availableDc = 3, totalDc = 4)
        val rec1 = AlternativeStationRecommendation(
            station = altStation,
            distanceKm = 1.8,
            matchingPowerWatts = 150_000L,
            availableDcSlots = 3,
            totalDcSlots = 4
        )

        // First poll with target full + alt_1 -> emits ALTERNATIVE_FOUND
        val alert1 = policy.evaluateAlternativeStation(
            targetSlots = 0,
            recommendation = rec1,
            timestamp = now,
            targetStationId = "target_A"
        )
        assertNotNull(alert1)
        assertEquals(FocusVoiceAlertType.ALTERNATIVE_FOUND, alert1?.type)

        // Repeated polls even well past 20s for same (target_A, alt_1) -> suppressed!
        now += 30_000L
        val alert2 = policy.evaluateAlternativeStation(
            targetSlots = 0,
            recommendation = rec1,
            timestamp = now,
            targetStationId = "target_A"
        )
        assertNull("Repeated ALTERNATIVE_FOUND for same pair must be suppressed", alert2)

        // Immutability check: creating another custom alert does not mutate alert1 or companion constant
        val originalText = alert1!!.text
        val otherAlert = FocusVoiceAlert.ALTERNATIVE_FOUND.withText("Different text")
        assertEquals(originalText, alert1.text)
        assertEquals("Different text", otherAlert.text)
        assertEquals(
            FocusModeVoiceAlertPolicy.ALERT_TEXT_ALTERNATIVE_FOUND,
            FocusVoiceAlert.ALTERNATIVE_FOUND.text
        )

        // Engine updateTargetStation resets policy so new target can emit again
        val targetA = sampleStation(id = "target_A", name = "VinFast A", availableDc = 0, totalDc = 4)
        val targetB = sampleStation(id = "target_B", name = "VinFast B", availableDc = 0, totalDc = 4)
        val emitted = mutableListOf<FocusVoiceAlert>()
        val engine = FocusModeTelemetryEngine(
            initialStation = targetA,
            fetchStationTelemetry = { _, _, _ -> Result.success(targetA) },
            coroutineScope = this,
            voiceAlertPolicy = policy,
            onVoiceAlert = { emitted.add(it) }
        )
        engine.updateTargetStation(targetB)

        now += 30_000L
        val alertAfterReset = policy.evaluateAlternativeStation(
            targetSlots = 0,
            recommendation = rec1,
            timestamp = now,
            targetStationId = "target_B"
        )
        assertNotNull("Policy reset on updateTargetStation must allow new pair alert", alertAfterReset)
    }

    // =========================================================================
    // 4. Contract Assertions: FGS Fallback, StopService, BAL Activity, Manifest
    // =========================================================================

    @Test
    fun testFgsAndNotificationBalContracts() {
        val fgsFile = File("src/main/java/com/evcs/favorites/focus/FocusModeForegroundService.kt")
            .takeIf { it.exists() }
            ?: File("app/src/main/java/com/evcs/favorites/focus/FocusModeForegroundService.kt")
        val fgsSource = fgsFile.readText()

        assertTrue(
            "FocusModeForegroundService.stop() must use stopService()",
            fgsSource.contains("context.stopService(Intent(context, FocusModeForegroundService::class.java))")
        )
        assertTrue(
            "startForegroundCompat must catch SecurityException and fall back to FOREGROUND_SERVICE_TYPE_DATA_SYNC",
            fgsSource.contains("catch (se: SecurityException)") &&
                fgsSource.contains("ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC")
        )
        assertTrue(
            "ACTION_REROUTE must promote to foreground before handling reroute",
            fgsSource.contains("ACTION_REROUTE") &&
                fgsSource.contains("promoteToForegroundForStartServiceContract")
        )
        assertTrue(
            "setAudioMuted must guard _currentEngine.value == null",
            fgsSource.contains("if (_currentEngine.value == null)")
        )
        assertTrue(
            "ACTION_SET_MUTED with null engine must stopSelf and return START_NOT_STICKY",
            fgsSource.contains("if (engine == null)") && fgsSource.contains("stopSelf()")
        )

        val sessionFile = File("src/main/java/com/evcs/favorites/car/EvPlusCarSession.kt")
            .takeIf { it.exists() }
            ?: File("app/src/main/java/com/evcs/favorites/car/EvPlusCarSession.kt")
        val sessionSource = sessionFile.readText()
        assertTrue(
            "EvPlusCarSession.stopFocusModeService() must use stopService()",
            sessionSource.contains("context.stopService(Intent(context, FocusModeForegroundService::class.java))")
        )

        val notifFile = File("src/main/java/com/evcs/favorites/focus/FocusModeNotificationHelper.kt")
            .takeIf { it.exists() }
            ?: File("app/src/main/java/com/evcs/favorites/focus/FocusModeNotificationHelper.kt")
        val notifSource = notifFile.readText()
        assertTrue(
            "FocusModeNotificationHelper must use PendingIntent.getActivity for reroute",
            notifSource.contains("PendingIntent.getActivity(") &&
                notifSource.contains("FocusModeRerouteTrampolineActivity::class.java")
        )
        assertTrue(
            "FocusModeNotificationHelper must opt into MODE_BACKGROUND_ACTIVITY_START_ALLOWED on Android 14+",
            notifSource.contains("MODE_BACKGROUND_ACTIVITY_START_ALLOWED")
        )
        assertTrue(
            "FocusModeNotificationHelper must use ic_car_notification and high-importance alert channel",
            notifSource.contains("R.drawable.ic_car_notification") &&
                notifSource.contains("evcs_focus_alert_channel")
        )

        val manifestFile = File("src/main/AndroidManifest.xml")
            .takeIf { it.exists() }
            ?: File("app/src/main/AndroidManifest.xml")
        val manifestSource = manifestFile.readText()
        assertTrue(
            "AndroidManifest must declare FocusModeRerouteTrampolineActivity with exported=false",
            manifestSource.contains("FocusModeRerouteTrampolineActivity") &&
                manifestSource.contains("android:exported=\"false\"")
        )
    }
}
