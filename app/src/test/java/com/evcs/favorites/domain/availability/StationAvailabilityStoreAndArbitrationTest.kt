package com.evcs.favorites.domain.availability

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.Base64

/**
 * Single comprehensive verification test for Phase 01:
 * SSOT Models, Timestamps, Arbitrator & StationAvailabilityStore.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StationAvailabilityStoreAndArbitrationTest {

    private val arbitrator = StationAvailabilityArbitrator()

    private fun tier(
        powerWatts: Long,
        powerClass: PowerClass = if (powerWatts >= 20_000L && powerWatts != 22_000L) PowerClass.DC else PowerClass.AC,
        unit: AvailabilityUnit = AvailabilityUnit.EVSE_PORT,
        source: AvailabilitySource = AvailabilitySource.EVCS_SEARCH,
        validity: AvailabilityValidity = AvailabilityValidity.VALID,
        available: Int = 0,
        charging: Int = 0,
        total: Int? = if (available + charging > 0) available + charging else 2,
        stateCounts: Map<ConnectorAvailabilityState, Int>? = null,
        hasVerifiedTelemetry: Boolean = total != null && total > 0,
        sourceTimestampMs: Long? = 1_797_146_000_000L,
        fetchedAtMs: Long = 1_797_146_005_000L
    ): PowerTierAvailability {
        val counts = stateCounts ?: buildMap {
            if (available > 0) put(ConnectorAvailabilityState.AVAILABLE, available)
            if (charging > 0) put(ConnectorAvailabilityState.CHARGING, charging)
        }
        return PowerTierAvailability(
            powerWatts = powerWatts,
            label = formatPowerWattsLabel(powerWatts),
            powerClass = powerClass,
            unit = unit,
            source = source,
            validity = validity,
            stateCounts = counts,
            reportedTotal = total,
            reportedAvailable = if (hasVerifiedTelemetry) available else null,
            hasVerifiedTelemetry = hasVerifiedTelemetry,
            sourceTimestampMs = sourceTimestampMs,
            fetchedAtMs = fetchedAtMs
        )
    }

    private fun snapshot(
        id: String = "C.BNI13294",
        source: AvailabilitySource = AvailabilitySource.EVCS_SEARCH,
        validity: AvailabilityValidity = AvailabilityValidity.VALID,
        depotStatus: DepotAvailabilityStatus = DepotAvailabilityStatus.AVAILABLE,
        tiers: List<PowerTierAvailability> = emptyList(),
        serverTimestampMs: Long? = 1_797_146_000_000L,
        fetchedAtMs: Long = 1_797_146_005_000L,
        hasDcOnlyScope: Boolean = false,
        unallocatedMaintenanceCount: Int = 0,
        rawNotice: String? = null
    ): StationAvailabilitySnapshot {
        return StationAvailabilitySnapshot.create(
            displayStationId = id,
            source = source,
            validity = validity,
            depotStatus = depotStatus,
            tiers = tiers,
            unallocatedMaintenanceCount = unallocatedMaintenanceCount,
            serverTimestampMs = serverTimestampMs,
            fetchedAtMs = fetchedAtMs,
            hasDcOnlyScope = hasDcOnlyScope,
            rawNotice = rawNotice
        )
    }

    // =========================================================================
    // 1. Canonical ID Normalization & Store Key Deduplication
    // =========================================================================

    @Test
    fun canonicalStationId_normalizesPrefixCaseAndWhitespace() {
        assertEquals("bni13294", canonicalStationId("C.BNI13294"))
        assertEquals("bni13294", canonicalStationId("c.bni13294"))
        assertEquals("bni13294", canonicalStationId("bni13294"))
        assertEquals("bni13294", canonicalStationId("  C.BnI13294  "))
        assertEquals("bni13294", canonicalStationId("\t bni13294 \n"))
        assertEquals("", canonicalStationId("   "))

        val store = StationAvailabilityStore(clockMs = { 10_000L })
        assertTrue(
            store.publish(
                snapshot(
                    id = "C.BNI13294",
                    tiers = listOf(tier(60_000L, available = 1, charging = 1, total = 2, sourceTimestampMs = 100_000L))
                )
            )
        )
        assertEquals(1, store.snapshots.value.size)
        assertNotNull(store.getSnapshot("c.bni13294"))
        assertNotNull(store.getSnapshot("bni13294"))
        assertNotNull(store.getSnapshot("  BNI13294 "))

        // Newer update under alternate casing/prefix updates the SAME single key
        assertTrue(
            store.publish(
                snapshot(
                    id = "  bni13294 ",
                    tiers = listOf(tier(60_000L, available = 2, charging = 0, total = 2, sourceTimestampMs = 200_000L)),
                    serverTimestampMs = 200_000L
                )
            )
        )
        assertEquals(1, store.snapshots.value.size)
        assertEquals(2, store.getSnapshot("C.BNI13294")?.totalAvailablePlugs)
    }

    // =========================================================================
    // 2. Exact Wattage Preservation & Label Formatting (No 3.5kW -> 4kW Collapse)
    // =========================================================================

    @Test
    fun formatPowerWattsLabel_andExactTierKeys_preserveDecimalWattages() {
        assertEquals("0kW", formatPowerWattsLabel(0L))
        assertEquals("3.5kW", formatPowerWattsLabel(3_500L))
        assertEquals("3.7kW", formatPowerWattsLabel(3_700L))
        assertEquals("6.9kW", formatPowerWattsLabel(6_900L))
        assertEquals("7kW", formatPowerWattsLabel(7_000L))
        assertEquals("7.4kW", formatPowerWattsLabel(7_400L))
        assertEquals("11kW", formatPowerWattsLabel(11_000L))
        assertEquals("20kW", formatPowerWattsLabel(20_000L))
        assertEquals("22kW", formatPowerWattsLabel(22_000L))
        assertEquals("30kW", formatPowerWattsLabel(30_000L))
        assertEquals("60kW", formatPowerWattsLabel(60_000L))
        assertEquals("80kW", formatPowerWattsLabel(80_000L))
        assertEquals("120kW", formatPowerWattsLabel(120_000L))
        assertEquals("150kW", formatPowerWattsLabel(150_000L))
        assertEquals("250kW", formatPowerWattsLabel(250_000L))
        assertEquals("360kW", formatPowerWattsLabel(360_000L))

        val snap = snapshot(
            tiers = listOf(
                tier(3_500L, powerClass = PowerClass.AC, available = 1, charging = 1, total = 2),
                tier(3_700L, powerClass = PowerClass.AC, available = 1, charging = 0, total = 1),
                tier(6_900L, powerClass = PowerClass.AC, available = 2, charging = 0, total = 2),
                tier(7_000L, powerClass = PowerClass.AC, available = 1, charging = 1, total = 2),
                tier(7_400L, powerClass = PowerClass.AC, available = 0, charging = 1, total = 1),
                tier(11_000L, powerClass = PowerClass.AC, available = 1, charging = 0, total = 1),
                tier(60_000L, powerClass = PowerClass.DC, available = 2, charging = 2, total = 4),
                tier(120_000L, powerClass = PowerClass.DC, available = 1, charging = 1, total = 2)
            )
        )

        // Sorted descending by exact powerWatts with zero collapsing
        assertEquals(
            listOf(120_000L, 60_000L, 11_000L, 7_400L, 7_000L, 6_900L, 3_700L, 3_500L),
            snap.tiers.map { it.powerWatts }
        )
        assertEquals(
            listOf("120kW", "60kW", "11kW", "7.4kW", "7kW", "6.9kW", "3.7kW", "3.5kW"),
            snap.tiers.map { it.label }
        )
        assertEquals(6, snap.dcTotalPlugs)
        assertEquals(3, snap.dcAvailablePlugs)
        assertEquals(9, snap.acTotalPlugs)
        assertEquals(6, snap.acAvailablePlugs)
        assertEquals(15, snap.totalPlugs)
        assertEquals(9, snap.totalAvailablePlugs)
    }

    // =========================================================================
    // 3. All 8 ConnectorAvailabilityState Values & Unverified / Maintenance Rules
    // =========================================================================

    @Test
    fun connectorAvailabilityStates_onlyAvailableCountsAsFree() {
        val nonFreeStates = ConnectorAvailabilityState.entries.filter { it != ConnectorAvailabilityState.AVAILABLE }
        assertEquals(7, nonFreeStates.size)
        for (state in nonFreeStates) {
            assertFalse("$state must not count as available", state.isCountableAsAvailable)
            val t = tier(
                powerWatts = 60_000L,
                total = 3,
                stateCounts = mapOf(state to 3),
                hasVerifiedTelemetry = true
            )
            assertEquals("Expected 0 available for state $state", 0, t.availableCount)
            assertEquals(3, t.totalCount)
        }

        assertTrue(ConnectorAvailabilityState.AVAILABLE.isCountableAsAvailable)

        val mixedTier = tier(
            powerWatts = 120_000L,
            total = 10,
            stateCounts = mapOf(
                ConnectorAvailabilityState.AVAILABLE to 2,
                ConnectorAvailabilityState.PREPARING to 1,
                ConnectorAvailabilityState.CHARGING to 2,
                ConnectorAvailabilityState.RESERVED to 1,
                ConnectorAvailabilityState.UNAVAILABLE to 1,
                ConnectorAvailabilityState.FAULTED to 1,
                ConnectorAvailabilityState.MAINTENANCE to 1,
                ConnectorAvailabilityState.UNKNOWN to 1
            ),
            hasVerifiedTelemetry = true
        )
        assertEquals(10, mixedTier.totalCount)
        assertEquals(2, mixedTier.availableCount)
        assertEquals(2, mixedTier.chargingCount)
        assertEquals(1, mixedTier.maintenanceCount)
        assertEquals(3, mixedTier.outOfServiceCount)
        assertEquals(4, mixedTier.busyOrPendingCount)

        // Coerced when stateCounts exceeds reportedTotal
        val overReported = tier(
            powerWatts = 60_000L,
            total = 2,
            stateCounts = mapOf(ConnectorAvailabilityState.AVAILABLE to 5),
            hasVerifiedTelemetry = true
        )
        assertEquals(2, overReported.availableCount)

        // Unverified tier (reportedTotal = null) never synthesizes 1/1 even if stateCounts has AVAILABLE
        val unverified = PowerTierAvailability(
            powerWatts = 60_000L,
            powerClass = PowerClass.DC,
            unit = AvailabilityUnit.UNKNOWN,
            source = AvailabilitySource.EVCS_SEARCH,
            validity = AvailabilityValidity.UNVERIFIED,
            stateCounts = mapOf(ConnectorAvailabilityState.AVAILABLE to 1),
            reportedTotal = null,
            reportedAvailable = 1,
            hasVerifiedTelemetry = false
        )
        assertEquals(0, unverified.totalCount)
        assertEquals(0, unverified.availableCount)

        val unverifiedSnap = snapshot(tiers = listOf(unverified), validity = AvailabilityValidity.UNVERIFIED)
        assertFalse(unverifiedSnap.hasVerifiedTelemetry)
        assertEquals(0, unverifiedSnap.totalPlugs)
        assertEquals(0, unverifiedSnap.totalAvailablePlugs)
        assertEquals(0, unverifiedSnap.dcAvailablePlugs)
        assertEquals(0, unverifiedSnap.acAvailablePlugs)
    }

    @Test
    fun depotAvailabilityStatus_legacyMappingAndBlockingInvariants() {
        assertEquals(DepotAvailabilityStatus.OUT_OF_SERVICE, DepotAvailabilityStatus.fromLegacyString("Out of Service"))
        assertEquals(DepotAvailabilityStatus.OUT_OF_SERVICE, DepotAvailabilityStatus.fromLegacyString("OutOfService"))
        assertEquals(DepotAvailabilityStatus.OUT_OF_SERVICE, DepotAvailabilityStatus.fromLegacyString("OUT_OF_SERVICE"))
        assertEquals(DepotAvailabilityStatus.OUT_OF_SERVICE, DepotAvailabilityStatus.fromLegacyString("offline"))
        assertEquals(DepotAvailabilityStatus.MAINTENANCE, DepotAvailabilityStatus.fromLegacyString("Maintaining"))
        assertEquals(DepotAvailabilityStatus.MAINTENANCE, DepotAvailabilityStatus.fromLegacyString("under maintenance"))
        assertEquals(DepotAvailabilityStatus.OCCUPIED, DepotAvailabilityStatus.fromLegacyString("Occupied"))
        assertEquals(DepotAvailabilityStatus.AVAILABLE, DepotAvailabilityStatus.fromLegacyString("Available"))
        assertEquals(DepotAvailabilityStatus.AVAILABLE, DepotAvailabilityStatus.fromLegacyString("Normal"))
        assertEquals(DepotAvailabilityStatus.UNKNOWN, DepotAvailabilityStatus.fromLegacyString(null))
        assertEquals(DepotAvailabilityStatus.UNKNOWN, DepotAvailabilityStatus.fromLegacyString("  "))
        assertEquals(DepotAvailabilityStatus.UNKNOWN, DepotAvailabilityStatus.fromLegacyString("Mystery"))

        assertEquals("Normal", DepotAvailabilityStatus.AVAILABLE.toLegacyStationStatus())
        assertEquals("Occupied", DepotAvailabilityStatus.OCCUPIED.toLegacyStationStatus())
        assertEquals("Maintaining", DepotAvailabilityStatus.MAINTENANCE.toLegacyStationStatus())
        assertEquals("OutOfService", DepotAvailabilityStatus.OUT_OF_SERVICE.toLegacyStationStatus())
        assertEquals("Unknown", DepotAvailabilityStatus.UNKNOWN.toLegacyStationStatus())

        val dcAndAcTiers = listOf(
            tier(60_000L, powerClass = PowerClass.DC, available = 2, charging = 1, total = 3),
            tier(7_000L, powerClass = PowerClass.AC, available = 1, charging = 1, total = 2)
        )

        val maintSnap = snapshot(depotStatus = DepotAvailabilityStatus.MAINTENANCE, tiers = dcAndAcTiers)
        assertEquals(5, maintSnap.totalPlugs)
        assertEquals(0, maintSnap.totalAvailablePlugs)
        assertEquals(0, maintSnap.dcAvailablePlugs)
        assertEquals(0, maintSnap.acAvailablePlugs)

        val oosSnap = snapshot(depotStatus = DepotAvailabilityStatus.OUT_OF_SERVICE, tiers = dcAndAcTiers)
        assertEquals(5, oosSnap.totalPlugs)
        assertEquals(0, oosSnap.totalAvailablePlugs)
        assertEquals(0, oosSnap.dcAvailablePlugs)
        assertEquals(0, oosSnap.acAvailablePlugs)
    }

    // =========================================================================
    // 4. Timestamp Parsing (EVCS u, EVCS notify.ts, HERE ISO-8601 UTC & Offsets)
    // =========================================================================

    @Test
    fun timestampParser_handlesEvcsU_notifyBase64Url_hereIso_andMalformedInputs() {
        // EVCS u token
        assertEquals(1_797_145_985_000L, AvailabilityTimestampParser.parseEvcsUTokenMs("1797145985.redacted"))
        assertEquals(1_797_146_003_000L, AvailabilityTimestampParser.parseEvcsUTokenMs(" 1797146003.abc123 "))
        assertEquals(1_797_146_003_456L, AvailabilityTimestampParser.parseEvcsUTokenMs("1797146003456.sig"))
        assertNull(AvailabilityTimestampParser.parseEvcsUTokenMs(null))
        assertNull(AvailabilityTimestampParser.parseEvcsUTokenMs(""))
        assertNull(AvailabilityTimestampParser.parseEvcsUTokenMs("abc.sig"))
        assertNull(AvailabilityTimestampParser.parseEvcsUTokenMs("-100.sig"))
        assertNull(AvailabilityTimestampParser.parseEvcsUTokenMs("0.sig"))

        // EVCS notify base64url JSON (unpadded & padded)
        val payloadJson = """{"id":"C.BNI13294","ts":1797146003,"free":3,"totalPorts":10,"maintPorts":0,"depotMaint":false,"src":"cc"}"""
        val unpadded = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadJson.toByteArray(Charsets.UTF_8))
        val padded = Base64.getUrlEncoder().encodeToString(payloadJson.toByteArray(Charsets.UTF_8))
        assertEquals(1_797_146_003_000L, AvailabilityTimestampParser.parseEvcsNotifyTimestampMs("$unpadded.signature"))
        assertEquals(1_797_146_003_000L, AvailabilityTimestampParser.parseEvcsNotifyTimestampMs("$padded.signature"))
        assertEquals(1_797_146_003_000L, AvailabilityTimestampParser.parseEvcsNotifyTimestampMs(unpadded))

        // Malformed notify tokens
        val missingTs = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"id":"C.BNI13294"}""".toByteArray())
        val notJson = Base64.getUrlEncoder().withoutPadding().encodeToString("plain-text".toByteArray())
        assertNull(AvailabilityTimestampParser.parseEvcsNotifyTimestampMs("$missingTs.sig"))
        assertNull(AvailabilityTimestampParser.parseEvcsNotifyTimestampMs("$notJson.sig"))
        assertNull(AvailabilityTimestampParser.parseEvcsNotifyTimestampMs("!!!invalid_base64!!!.sig"))
        assertNull(AvailabilityTimestampParser.parseEvcsNotifyTimestampMs(null))
        assertNull(AvailabilityTimestampParser.parseEvcsNotifyTimestampMs("   "))

        // HERE ISO-8601 UTC & numeric offsets
        val expectedMs = Instant.parse("2026-12-20T04:01:43.000Z").toEpochMilli()
        assertEquals(expectedMs, AvailabilityTimestampParser.parseIso8601UtcMs("2026-12-20T04:01:43.000Z"))
        assertEquals(expectedMs, AvailabilityTimestampParser.parseIso8601UtcMs("2026-12-20T04:01:43Z"))
        assertEquals(expectedMs, AvailabilityTimestampParser.parseIso8601UtcMs("2026-12-20T04:01:43+00:00"))
        assertEquals(expectedMs, AvailabilityTimestampParser.parseIso8601UtcMs("2026-12-20T11:01:43+07:00"))
        assertNull(AvailabilityTimestampParser.parseIso8601UtcMs(null))
        assertNull(AvailabilityTimestampParser.parseIso8601UtcMs(""))
        assertNull(AvailabilityTimestampParser.parseIso8601UtcMs("not-a-timestamp"))
    }

    // =========================================================================
    // 5. Arbitration Rules, Source Precedence, Protection & Per-Tier Mixed Timestamps
    // =========================================================================

    @Test
    fun arbitrator_enforcesValidityProtection_sourcePriority_andTimestampOrdering() {
        val validLive = snapshot(
            source = AvailabilitySource.EVCS_SEARCH,
            validity = AvailabilityValidity.VALID,
            tiers = listOf(tier(60_000L, available = 2, charging = 2, total = 4, sourceTimestampMs = 1_000_000L)),
            serverTimestampMs = 1_000_000L,
            fetchedAtMs = 1_005_000L
        )

        // INVALID rejected on empty and non-empty store
        val invalid = snapshot(validity = AvailabilityValidity.INVALID, serverTimestampMs = 9_000_000L, fetchedAtMs = 9_000_000L)
        assertNull(arbitrator.resolve(null, invalid))
        assertEquals(validLive, arbitrator.resolve(validLive, invalid))

        // LOCAL_CACHE and UNVERIFIED never overwrite valid live data
        val cacheSnap = snapshot(
            source = AvailabilitySource.LOCAL_CACHE,
            validity = AvailabilityValidity.VALID,
            tiers = listOf(tier(60_000L, source = AvailabilitySource.LOCAL_CACHE, available = 4, total = 4, sourceTimestampMs = 9_000_000L)),
            serverTimestampMs = 9_000_000L,
            fetchedAtMs = 9_000_000L
        )
        assertEquals(validLive, arbitrator.resolve(validLive, cacheSnap))

        val unverifiedSnap = snapshot(
            source = AvailabilitySource.EVCS_CHARGING_PORTS_HTML,
            validity = AvailabilityValidity.UNVERIFIED,
            tiers = emptyList(),
            serverTimestampMs = 9_000_000L,
            fetchedAtMs = 9_000_000L
        )
        assertEquals(validLive, arbitrator.resolve(validLive, unverifiedSnap))

        // Valid live data always overwrites LOCAL_CACHE and UNVERIFIED
        assertEquals(validLive, arbitrator.resolve(cacheSnap, validLive))
        assertEquals(validLive, arbitrator.resolve(unverifiedSnap, validLive))

        // Newer EVCS_SEARCH beats older EVCS_CHARGING_PORTS_HTML
        val olderPortsHtml = snapshot(
            source = AvailabilitySource.EVCS_CHARGING_PORTS_HTML,
            tiers = listOf(
                tier(60_000L, source = AvailabilitySource.EVCS_CHARGING_PORTS_HTML, available = 1, charging = 3, total = 4, sourceTimestampMs = 1_000_000L)
            ),
            serverTimestampMs = 1_000_000L,
            fetchedAtMs = 1_005_000L
        )
        val newerSearch = snapshot(
            source = AvailabilitySource.EVCS_SEARCH,
            tiers = listOf(
                tier(60_000L, source = AvailabilitySource.EVCS_SEARCH, available = 3, charging = 1, total = 4, sourceTimestampMs = 1_030_000L)
            ),
            serverTimestampMs = 1_030_000L,
            fetchedAtMs = 1_035_000L
        )
        val searchWon = arbitrator.resolve(olderPortsHtml, newerSearch)!!
        assertEquals(AvailabilitySource.EVCS_SEARCH, searchWon.source)
        assertEquals(3, searchWon.totalAvailablePlugs)

        // Equal timestamp breaks ties strictly by approved source order
        val ts = 2_000_000L
        val rankedChain = listOf(
            AvailabilitySource.LOCAL_CACHE,
            AvailabilitySource.EVCS_CHARGING_KW_FALLBACK,
            AvailabilitySource.HERE_EV_API,
            AvailabilitySource.EVCS_SEARCH,
            AvailabilitySource.EVCS_CHARGING_PORTS_HTML
        )
        var acc: StationAvailabilitySnapshot? = null
        for ((idx, src) in rankedChain.withIndex()) {
            val candidate = snapshot(
                source = src,
                validity = AvailabilityValidity.VALID,
                tiers = listOf(tier(60_000L, source = src, available = idx, charging = 4 - idx, total = 4, sourceTimestampMs = ts, fetchedAtMs = ts)),
                serverTimestampMs = ts,
                fetchedAtMs = ts
            )
            acc = arbitrator.resolve(acc, candidate)
            assertEquals("Expected $src to beat lower-ranked source at equal timestamp", src, acc?.source)
        }
        // Reverse order must NOT downgrade winner
        for (src in rankedChain.dropLast(1).reversed()) {
            val lower = snapshot(
                source = src,
                validity = AvailabilityValidity.VALID,
                tiers = listOf(tier(60_000L, source = src, available = 0, charging = 4, total = 4, sourceTimestampMs = ts, fetchedAtMs = ts + 1000L)),
                serverTimestampMs = ts,
                fetchedAtMs = ts + 1000L
            )
            val resolved = arbitrator.resolve(acc, lower)!!
            assertEquals(AvailabilitySource.EVCS_CHARGING_PORTS_HTML, resolved.source)
        }

        // EVCS_CHARGING_KW_FALLBACK (unverified free plugs) never clobbers verified free-plug tier
        val kwFallback = snapshot(
            source = AvailabilitySource.EVCS_CHARGING_KW_FALLBACK,
            validity = AvailabilityValidity.DEGRADED_PARTIAL,
            tiers = listOf(
                PowerTierAvailability(
                    powerWatts = 60_000L,
                    powerClass = PowerClass.DC,
                    unit = AvailabilityUnit.UNKNOWN,
                    source = AvailabilitySource.EVCS_CHARGING_KW_FALLBACK,
                    validity = AvailabilityValidity.DEGRADED_PARTIAL,
                    stateCounts = mapOf(ConnectorAvailabilityState.CHARGING to 3, ConnectorAvailabilityState.UNKNOWN to 1),
                    reportedTotal = 4,
                    reportedAvailable = null,
                    hasVerifiedTelemetry = false,
                    sourceTimestampMs = 5_000_000L,
                    fetchedAtMs = 5_000_000L
                )
            ),
            serverTimestampMs = 5_000_000L,
            fetchedAtMs = 5_000_000L,
            hasDcOnlyScope = true
        )
        val protected = arbitrator.resolve(searchWon, kwFallback)!!
        assertEquals(AvailabilitySource.EVCS_SEARCH, protected.source)
        assertEquals(3, protected.totalAvailablePlugs)
    }

    @Test
    fun arbitrator_partialMerge_preservesOmittedTiers_mixedTimestamps_andUnits() {
        val searchFull = snapshot(
            source = AvailabilitySource.EVCS_SEARCH,
            validity = AvailabilityValidity.VALID,
            tiers = listOf(
                tier(60_000L, powerClass = PowerClass.DC, unit = AvailabilityUnit.EVSE_PORT, source = AvailabilitySource.EVCS_SEARCH, available = 1, charging = 3, total = 4, sourceTimestampMs = 1_000_000L, fetchedAtMs = 1_001_000L),
                tier(3_500L, powerClass = PowerClass.AC, unit = AvailabilityUnit.EVSE_PORT, source = AvailabilitySource.EVCS_SEARCH, available = 2, charging = 0, total = 2, sourceTimestampMs = 1_000_000L, fetchedAtMs = 1_001_000L)
            ),
            serverTimestampMs = 1_000_000L,
            fetchedAtMs = 1_001_000L,
            hasDcOnlyScope = false
        )

        // Newer HERE DC-only update updates 60kW but omits 3.5kW AC
        val hereDcOnly = snapshot(
            source = AvailabilitySource.HERE_EV_API,
            validity = AvailabilityValidity.VALID,
            tiers = listOf(
                tier(60_000L, powerClass = PowerClass.DC, unit = AvailabilityUnit.CONNECTOR, source = AvailabilitySource.HERE_EV_API, available = 3, charging = 1, total = 4, sourceTimestampMs = 1_060_000L, fetchedAtMs = 1_061_000L)
            ),
            serverTimestampMs = 1_060_000L,
            fetchedAtMs = 1_061_000L,
            hasDcOnlyScope = true
        )

        val merged = arbitrator.resolve(searchFull, hereDcOnly)!!
        assertEquals(2, merged.tiers.size)
        assertTrue(merged.hasMixedTierTimestamps)
        assertEquals(1_000_000L, merged.oldestTierTimestampMs)
        assertEquals(1_060_000L, merged.newestTierTimestampMs)
        assertFalse(merged.hasDcOnlyScope)

        val dcTier = merged.tiers.first { it.powerWatts == 60_000L }
        val acTier = merged.tiers.first { it.powerWatts == 3_500L }
        assertEquals(AvailabilitySource.HERE_EV_API, dcTier.source)
        assertEquals(AvailabilityUnit.CONNECTOR, dcTier.unit)
        assertEquals(1_060_000L, dcTier.sourceTimestampMs)
        assertEquals(3, dcTier.availableCount)

        assertEquals(AvailabilitySource.EVCS_SEARCH, acTier.source)
        assertEquals(AvailabilityUnit.EVSE_PORT, acTier.unit)
        assertEquals(1_000_000L, acTier.sourceTimestampMs)
        assertEquals(2, acTier.availableCount)

        assertEquals(6, merged.totalPlugs)
        assertEquals(5, merged.totalAvailablePlugs)

        // Strictly newer complete full-station EVCS_CHARGING_PORTS_HTML can drop omitted tiers
        val completeNewerPortsHtml = snapshot(
            source = AvailabilitySource.EVCS_CHARGING_PORTS_HTML,
            validity = AvailabilityValidity.VALID,
            tiers = listOf(
                tier(120_000L, powerClass = PowerClass.DC, unit = AvailabilityUnit.EVSE_PORT, source = AvailabilitySource.EVCS_CHARGING_PORTS_HTML, available = 2, charging = 0, total = 2, sourceTimestampMs = 1_200_000L, fetchedAtMs = 1_201_000L)
            ),
            serverTimestampMs = 1_200_000L,
            fetchedAtMs = 1_201_000L,
            hasDcOnlyScope = false
        )
        val replaced = arbitrator.resolve(merged, completeNewerPortsHtml)!!
        assertEquals(listOf(120_000L), replaced.tiers.map { it.powerWatts })
        assertFalse(replaced.hasMixedTierTimestamps)
        assertEquals(1_200_000L, replaced.oldestTierTimestampMs)
        assertEquals(1_200_000L, replaced.newestTierTimestampMs)
    }

    @Test
    fun arbitrator_missingServerTimestamps_usesFreshTieWindow() {
        val current = snapshot(
            source = AvailabilitySource.EVCS_CHARGING_PORTS_HTML,
            tiers = listOf(
                tier(60_000L, source = AvailabilitySource.EVCS_CHARGING_PORTS_HTML, available = 1, total = 4, sourceTimestampMs = null, fetchedAtMs = 100_000L)
            ),
            serverTimestampMs = null,
            fetchedAtMs = 100_000L
        )

        // Within 15s window: lower-priority source does NOT beat higher-priority source
        val withinWindowSearch = snapshot(
            source = AvailabilitySource.EVCS_SEARCH,
            tiers = listOf(
                tier(60_000L, source = AvailabilitySource.EVCS_SEARCH, available = 4, total = 4, sourceTimestampMs = null, fetchedAtMs = 110_000L)
            ),
            serverTimestampMs = null,
            fetchedAtMs = 110_000L
        )
        assertEquals(AvailabilitySource.EVCS_CHARGING_PORTS_HTML, arbitrator.resolve(current, withinWindowSearch)?.source)

        // Beyond 15s window: newer fetch DOES win
        val beyondWindowSearch = snapshot(
            source = AvailabilitySource.EVCS_SEARCH,
            tiers = listOf(
                tier(60_000L, source = AvailabilitySource.EVCS_SEARCH, available = 4, total = 4, sourceTimestampMs = null, fetchedAtMs = 120_000L)
            ),
            serverTimestampMs = null,
            fetchedAtMs = 120_000L
        )
        val won = arbitrator.resolve(current, beyondWindowSearch)!!
        assertEquals(AvailabilitySource.EVCS_SEARCH, won.source)
        assertEquals(4, won.totalAvailablePlugs)
    }

    @Test
    fun snapshotModels_defensivelyCopyMutableCollections() {
        val mutableCounts = mutableMapOf(ConnectorAvailabilityState.AVAILABLE to 2)
        val mutableTiers = mutableListOf(
            PowerTierAvailability(
                powerWatts = 60_000L,
                powerClass = PowerClass.DC,
                unit = AvailabilityUnit.CONNECTOR,
                source = AvailabilitySource.HERE_EV_API,
                validity = AvailabilityValidity.VALID,
                stateCounts = mutableCounts,
                reportedTotal = 4,
                reportedAvailable = 2,
                hasVerifiedTelemetry = true
            )
        )
        val snap = snapshot(tiers = mutableTiers)

        mutableCounts[ConnectorAvailabilityState.AVAILABLE] = 0
        mutableTiers.clear()

        assertEquals(1, snap.tiers.size)
        assertEquals(2, snap.totalAvailablePlugs)
    }

    // =========================================================================
    // 6. Store Concurrency, Reactive Observation, Batch Publish & Pinned LRU Eviction
    // =========================================================================

    @Test
    fun store_concurrentPublishes_convergeToNewestValidSnapshot() = runTest {
        val store = StationAvailabilityStore(maxEntries = 100)
        val totalUpdates = 100
        val baseTs = 1_797_146_000_000L

        withContext(Dispatchers.Default) {
            (1..totalUpdates).shuffled().map { seq ->
                async {
                    store.publish(
                        snapshot(
                            id = if (seq % 2 == 0) "C.BNI13294" else "bni13294",
                            tiers = listOf(
                                tier(
                                    powerWatts = 60_000L,
                                    available = seq % 5,
                                    charging = 4 - (seq % 5),
                                    total = 4,
                                    sourceTimestampMs = baseTs + seq * 1_000L,
                                    fetchedAtMs = baseTs + seq * 1_000L
                                )
                            ),
                            serverTimestampMs = baseTs + seq * 1_000L,
                            fetchedAtMs = baseTs + seq * 1_000L
                        )
                    )
                }
            }.awaitAll()
        }

        val winner = store.getSnapshot("C.BNI13294")
        assertNotNull(winner)
        assertEquals(baseTs + totalUpdates * 1_000L, winner?.serverTimestampMs)
        assertEquals(totalUpdates % 5, winner?.totalAvailablePlugs)
        assertEquals(1, store.snapshots.value.size)
    }

    @Test
    fun store_observeStation_publishAll_andPinnedLruEviction() = runTest(UnconfinedTestDispatcher()) {
        val store = StationAvailabilityStore(maxEntries = 3, clockMs = { 50_000L })

        val emissions = mutableListOf<StationAvailabilitySnapshot?>()
        val collector = launch {
            store.observeStation("c.s1").take(3).toList(emissions)
        }

        // Batch publish s1, s2, s3
        val changed = store.publishAll(
            listOf(
                snapshot(id = "C.S1", tiers = listOf(tier(60_000L, available = 1, total = 2, sourceTimestampMs = 1_000L)), serverTimestampMs = 1_000L),
                snapshot(id = "C.S2", tiers = listOf(tier(60_000L, available = 2, total = 2, sourceTimestampMs = 1_000L)), serverTimestampMs = 1_000L),
                snapshot(id = "C.S3", tiers = listOf(tier(60_000L, available = 0, charging = 2, total = 2, sourceTimestampMs = 1_000L)), serverTimestampMs = 1_000L)
            )
        )
        assertEquals(3, changed)

        // Pin s1 via owner and s2 via direct pin
        store.setPinnedIds("detail", setOf("C.S1"))
        store.pinStationIds(setOf("s2"))

        // Publishing s4 must evict s3 (unpinned eldest), preserving pinned s1 & s2
        assertTrue(store.publish(snapshot(id = "C.S4", tiers = listOf(tier(60_000L, available = 1, total = 1, sourceTimestampMs = 2_000L)), serverTimestampMs = 2_000L)))
        assertEquals(3, store.snapshots.value.size)
        assertNotNull(store.getSnapshot("s1"))
        assertNotNull(store.getSnapshot("s2"))
        assertNull(store.getSnapshot("s3"))
        assertNotNull(store.getSnapshot("s4"))

        // Update s1 with stale timestamp -> ignored (no duplicate emission)
        assertFalse(store.publish(snapshot(id = "s1", tiers = listOf(tier(60_000L, available = 0, total = 2, sourceTimestampMs = 500L)), serverTimestampMs = 500L)))

        // Update s1 with newer timestamp -> emitted
        assertTrue(store.publish(snapshot(id = "S1", tiers = listOf(tier(60_000L, available = 2, total = 2, sourceTimestampMs = 3_000L)), serverTimestampMs = 3_000L)))

        collector.join()
        assertEquals(3, emissions.size)
        assertNull(emissions[0])
        assertEquals(1, emissions[1]?.totalAvailablePlugs)
        assertEquals(2, emissions[2]?.totalAvailablePlugs)

        // Clear removes entries cleanly
        store.clear()
        assertTrue(store.snapshots.value.isEmpty())
        assertNull(store.observeStation("s1").first())

        // Releasing owner pins allows s1 to be evicted when capacity exceeded
        store.setPinnedIds("detail", emptySet())
        store.pinStationIds(emptySet())
        store.publishAll(
            listOf("s1", "s2", "s3", "s4").mapIndexed { idx, id ->
                snapshot(id = id, tiers = listOf(tier(60_000L, available = 1, total = 1, sourceTimestampMs = 10_000L + idx)), serverTimestampMs = 10_000L + idx)
            }
        )
        assertEquals(3, store.snapshots.value.size)
        assertNull(store.getSnapshot("s1"))
    }
}
