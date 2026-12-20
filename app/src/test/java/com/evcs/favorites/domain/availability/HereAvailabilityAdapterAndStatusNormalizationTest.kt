package com.evcs.favorites.domain.availability

import com.evcs.favorites.data.network.here.model.HereConnector
import com.evcs.favorites.data.network.here.model.HereConnectorStatus
import com.evcs.favorites.data.network.here.model.HereConnectorStatusesContainer
import com.evcs.favorites.data.network.here.model.HereConnectorType
import com.evcs.favorites.data.network.here.model.HereConnectorsContainer
import com.evcs.favorites.data.network.here.model.HereEvStation
import com.evcs.favorites.data.network.here.model.HereEvStationsResponse
import com.evcs.favorites.data.network.here.model.HereModelMapper
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Comprehensive verification test for Phase 03:
 * HERE Mapper, Enum Statuses & AC Compatibility.
 */
class HereAvailabilityAdapterAndStatusNormalizationTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val fetchedAtMs = Instant.parse("2026-12-20T05:00:00.000Z").toEpochMilli()

    // =========================================================================
    // 1. Enum Status Mapping & Backward-Compatible JSON Deserialization
    // =========================================================================

    @Test
    fun testConnectorStatusEnumMapping_coversAllStatesAndUnknowns() {
        val cases = listOf(
            "AVAILABLE" to ConnectorAvailabilityState.AVAILABLE,
            "available" to ConnectorAvailabilityState.AVAILABLE,
            "PREPARING" to ConnectorAvailabilityState.PREPARING,
            "CHARGING_PENDING" to ConnectorAvailabilityState.PREPARING,
            "OCCUPIED" to ConnectorAvailabilityState.CHARGING,
            "CHARGING" to ConnectorAvailabilityState.CHARGING,
            "IN_USE" to ConnectorAvailabilityState.CHARGING,
            "RESERVED" to ConnectorAvailabilityState.RESERVED,
            "UNAVAILABLE" to ConnectorAvailabilityState.UNAVAILABLE,
            "BLOCKED" to ConnectorAvailabilityState.UNAVAILABLE,
            "OFFLINE" to ConnectorAvailabilityState.UNAVAILABLE,
            "OUT_OF_SERVICE" to ConnectorAvailabilityState.UNAVAILABLE,
            "FAULTED" to ConnectorAvailabilityState.FAULTED,
            "ERROR" to ConnectorAvailabilityState.FAULTED,
            "MAINTENANCE" to ConnectorAvailabilityState.MAINTENANCE,
            "UNDER_MAINTENANCE" to ConnectorAvailabilityState.MAINTENANCE,
            "" to ConnectorAvailabilityState.UNKNOWN,
            "   " to ConnectorAvailabilityState.UNKNOWN,
            "MYSTERY_PROVIDER_STATE" to ConnectorAvailabilityState.UNKNOWN
        )

        for ((rawState, expected) in cases) {
            val status = HereConnectorStatus(state = rawState)
            assertEquals("State '$rawState' should map to $expected", expected, status.toAvailabilityState())
            assertEquals(
                "Only AVAILABLE should be countable as available for '$rawState'",
                expected == ConnectorAvailabilityState.AVAILABLE,
                status.isAvailable
            )
        }
    }

    @Test
    fun testBackwardCompatibleJsonDeserialization_handlesMissingAndNewFields() {
        val legacyJson = """
            {
              "evStations": {
                "evStation": [
                  {
                    "id": "here-legacy-1",
                    "cpoId": "C.BNI0001",
                    "name": "VinFast Legacy Station",
                    "connectors": {
                      "connector": [
                        {
                          "maxPowerLevel": 60.0,
                          "powerType": "DC",
                          "connectorStatuses": {
                            "connectorStatus": [
                              { "state": "AVAILABLE" }
                            ]
                          }
                        }
                      ]
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        val legacyParsed = json.decodeFromString<HereEvStationsResponse>(legacyJson)
        val legacyStation = legacyParsed.allStations.single()
        assertNull(legacyStation.lastUpdateTimestamp)
        assertNull(legacyStation.totalNumberOfConnectors)
        assertNull(legacyStation.allConnectors().single().chargeCapacity)
        assertNull(legacyStation.allConnectors().single().lastUpdateTimestamp)
        assertNull(legacyStation.allConnectors().single().allStatuses().single().cpoConnectorId)
        assertNull(legacyStation.allConnectors().single().allStatuses().single().lastUpdateTimestamp)

        val enrichedJson = """
            {
              "evStations": {
                "evStation": [
                  {
                    "id": "here-new-1",
                    "cpoId": "C.BNI0504",
                    "name": "VinFast Enriched Station",
                    "lastUpdateTimestamp": "2026-12-20T04:00:00.000Z",
                    "totalNumberOfConnectors": 2,
                    "connectors": {
                      "connector": [
                        {
                          "maxPowerLevel": 60.0,
                          "chargeCapacity": "400-400VDC, at max 150A",
                          "lastUpdateTimestamp": "2026-12-20T04:01:43.000Z",
                          "connectorStatuses": {
                            "connectorStatus": [
                              {
                                "cpoConnectorId": "conn-1",
                                "state": "AVAILABLE",
                                "lastUpdateTimestamp": "2026-12-20T04:02:10.000Z"
                              },
                              {
                                "cpoConnectorId": "conn-2",
                                "state": "OCCUPIED"
                              }
                            ]
                          }
                        }
                      ]
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        val enrichedParsed = json.decodeFromString<HereEvStationsResponse>(enrichedJson)
        val enrichedStation = enrichedParsed.allStations.single()
        assertEquals("2026-12-20T04:00:00.000Z", enrichedStation.lastUpdateTimestamp)
        assertEquals(2, enrichedStation.totalNumberOfConnectors)
        val conn = enrichedStation.allConnectors().single()
        assertEquals("400-400VDC, at max 150A", conn.chargeCapacity)
        assertEquals("2026-12-20T04:01:43.000Z", conn.lastUpdateTimestamp)
        assertEquals("conn-1", conn.allStatuses().first().cpoConnectorId)
        assertEquals("2026-12-20T04:02:10.000Z", conn.allStatuses().first().lastUpdateTimestamp)
    }

    // =========================================================================
    // 2. Live-Captured Station Replays (C.BNI5132, C.BNI0504, C.BNI0127, C.BNI0012)
    // =========================================================================

    @Test
    fun testReplay_C_BNI5132_6_9kW_outOfService_fixesSpaceBug() {
        val ts = "2026-12-18T20:55:30.000Z"
        val station = HereEvStation(
            id = "here-5132",
            cpoId = "C.BNI5132",
            name = "VinFast BNI5132",
            lastUpdateTimestamp = ts,
            totalNumberOfConnectors = 1,
            connectors = HereConnectorsContainer(
                connector = listOf(
                    HereConnector(
                        maxPowerLevel = 6.9,
                        powerType = "AC_1_PHASE",
                        connectorStatuses = HereConnectorStatusesContainer(
                            connectorStatus = listOf(
                                HereConnectorStatus(state = "OUT_OF_SERVICE")
                            )
                        )
                    )
                )
            )
        )

        val snapshotCarOnly = StationAvailabilityAdapters.fromHereStation(
            hereStation = station,
            dcOnly = false,
            carOnly = true,
            fetchedAtMs = fetchedAtMs
        )
        assertEquals("C.BNI5132", snapshotCarOnly.displayStationId)
        assertEquals(AvailabilitySource.HERE_EV_API, snapshotCarOnly.source)
        assertEquals(AvailabilityValidity.VALID, snapshotCarOnly.validity)
        assertEquals(DepotAvailabilityStatus.OUT_OF_SERVICE, snapshotCarOnly.depotStatus)
        assertEquals("OutOfService", snapshotCarOnly.depotStatus.toLegacyStationStatus())
        assertEquals(1, snapshotCarOnly.totalPlugs)
        assertEquals(0, snapshotCarOnly.totalAvailablePlugs)
        assertEquals(Instant.parse(ts).toEpochMilli(), snapshotCarOnly.serverTimestampMs)
        assertFalse(snapshotCarOnly.hasDcOnlyScope)

        val tier = snapshotCarOnly.tiers.single()
        assertEquals(6900L, tier.powerWatts)
        assertEquals("6.9kW", tier.label)
        assertEquals(PowerClass.AC, tier.powerClass)
        assertEquals(AvailabilityUnit.CONNECTOR, tier.unit)

        // All mode must match identically
        val snapshotAll = StationAvailabilityAdapters.fromHereStation(
            hereStation = station,
            dcOnly = false,
            carOnly = false,
            fetchedAtMs = fetchedAtMs
        )
        assertEquals(1, snapshotAll.totalPlugs)
        assertEquals(0, snapshotAll.totalAvailablePlugs)
        assertEquals(6900L, snapshotAll.tiers.single().powerWatts)

        // Legacy domain mapper must emit "OutOfService" (NO spaces!)
        val domain = HereModelMapper.mapStationToDomain(station, dcOnly = false, carOnly = true)
        assertEquals("OutOfService", domain.depotStatus)
        assertNotEquals("Out of Service", domain.depotStatus)
        assertEquals(1, domain.totalPlugs)
        assertEquals(0, domain.totalAvailablePlugs)
        assertEquals(6900L, domain.powers.single().typeWatts)
        assertEquals("6.9kW", domain.powers.single().label)
    }

    @Test
    fun testReplay_C_BNI0504_nullPowerType_vdcChargeCapacity_26Connectors() {
        val ts = "2026-12-20T04:01:43.000Z"
        val statuses = buildList {
            repeat(11) { add(HereConnectorStatus(state = "AVAILABLE", cpoConnectorId = "a$it")) }
            repeat(3) { add(HereConnectorStatus(state = "OCCUPIED", cpoConnectorId = "o$it")) }
            repeat(12) { add(HereConnectorStatus(state = "OUT_OF_SERVICE", cpoConnectorId = "x$it")) }
        }
        val station = HereEvStation(
            id = "here-0504",
            cpoId = "C.BNI0504",
            name = "VinFast BNI0504",
            lastUpdateTimestamp = ts,
            totalNumberOfConnectors = 26,
            connectors = HereConnectorsContainer(
                connector = listOf(
                    HereConnector(
                        maxPowerLevel = 60.0,
                        powerType = null,
                        chargeCapacity = "400-400VDC, at max 150A",
                        connectorStatuses = HereConnectorStatusesContainer(connectorStatus = statuses)
                    )
                )
            )
        )

        val snapshot = StationAvailabilityAdapters.fromHereStation(
            hereStation = station,
            dcOnly = false,
            carOnly = true,
            fetchedAtMs = fetchedAtMs
        )

        assertEquals(AvailabilitySource.HERE_EV_API, snapshot.source)
        assertEquals(AvailabilityValidity.VALID, snapshot.validity)
        assertEquals(DepotAvailabilityStatus.AVAILABLE, snapshot.depotStatus)
        assertEquals(11, snapshot.totalAvailablePlugs)
        assertEquals(26, snapshot.totalPlugs)
        assertEquals(11, snapshot.dcAvailablePlugs)
        assertEquals(26, snapshot.dcTotalPlugs)
        assertEquals(Instant.parse(ts).toEpochMilli(), snapshot.serverTimestampMs)

        val tier = snapshot.tiers.single()
        assertEquals(60_000L, tier.powerWatts)
        assertEquals(PowerClass.DC, tier.powerClass)
        assertEquals(AvailabilityUnit.CONNECTOR, tier.unit)
        assertEquals(11, tier.stateCounts[ConnectorAvailabilityState.AVAILABLE])
        assertEquals(3, tier.stateCounts[ConnectorAvailabilityState.CHARGING])
        assertEquals(12, tier.stateCounts[ConnectorAvailabilityState.UNAVAILABLE])
    }

    @Test
    fun testReplay_C_BNI0127_distinctUnavailableState_1of4Available() {
        val station = HereEvStation(
            id = "here-0127",
            cpoId = "C.BNI0127",
            name = "VinFast BNI0127",
            totalNumberOfConnectors = 4,
            connectors = HereConnectorsContainer(
                connector = listOf(
                    HereConnector(
                        maxPowerLevel = 60.0,
                        powerType = "DC",
                        connectorStatuses = HereConnectorStatusesContainer(
                            connectorStatus = listOf(
                                HereConnectorStatus(state = "AVAILABLE"),
                                HereConnectorStatus(state = "OCCUPIED"),
                                HereConnectorStatus(state = "OCCUPIED"),
                                HereConnectorStatus(state = "UNAVAILABLE")
                            )
                        )
                    )
                )
            )
        )

        val snapshot = StationAvailabilityAdapters.fromHereStation(
            hereStation = station,
            dcOnly = true,
            carOnly = true,
            fetchedAtMs = fetchedAtMs
        )

        assertEquals(1, snapshot.totalAvailablePlugs)
        assertEquals(4, snapshot.totalPlugs)
        assertEquals(DepotAvailabilityStatus.AVAILABLE, snapshot.depotStatus)
        assertTrue(snapshot.hasDcOnlyScope)

        val tier = snapshot.tiers.single()
        assertEquals(1, tier.stateCounts[ConnectorAvailabilityState.AVAILABLE])
        assertEquals(2, tier.stateCounts[ConnectorAvailabilityState.CHARGING])
        assertEquals(1, tier.stateCounts[ConnectorAvailabilityState.UNAVAILABLE])
    }

    @Test
    fun testReplay_C_BNI0012_allOutOfService_carOnlyVsAll() {
        val station = HereEvStation(
            id = "here-0012",
            cpoId = "C.BNI0012",
            name = "VinFast BNI0012",
            totalNumberOfConnectors = 8,
            connectors = HereConnectorsContainer(
                connector = listOf(
                    HereConnector(
                        maxPowerLevel = 30.0,
                        powerType = "DC",
                        connectorStatuses = HereConnectorStatusesContainer(
                            connectorStatus = List(4) { HereConnectorStatus(state = "OUT_OF_SERVICE") }
                        )
                    ),
                    HereConnector(
                        maxPowerLevel = 20.0,
                        powerType = null,
                        chargeCapacity = "400VDC",
                        connectorStatuses = HereConnectorStatusesContainer(
                            connectorStatus = List(2) { HereConnectorStatus(state = "OUT_OF_SERVICE") }
                        )
                    ),
                    HereConnector(
                        maxPowerLevel = 3.7,
                        powerType = "AC_1_PHASE",
                        connectorType = HereConnectorType(id = "1", name = "Schuko"),
                        connectorStatuses = HereConnectorStatusesContainer(
                            connectorStatus = List(2) { HereConnectorStatus(state = "OUT_OF_SERVICE") }
                        )
                    )
                )
            )
        )

        val carOnly = StationAvailabilityAdapters.fromHereStation(
            hereStation = station,
            dcOnly = false,
            carOnly = true,
            fetchedAtMs = fetchedAtMs
        )
        assertEquals(DepotAvailabilityStatus.OUT_OF_SERVICE, carOnly.depotStatus)
        assertEquals("OutOfService", carOnly.depotStatus.toLegacyStationStatus())
        assertEquals(0, carOnly.totalAvailablePlugs)
        assertEquals(6, carOnly.totalPlugs)
        assertEquals(listOf(30_000L, 20_000L), carOnly.tiers.map { it.powerWatts })

        val all = StationAvailabilityAdapters.fromHereStation(
            hereStation = station,
            dcOnly = false,
            carOnly = false,
            fetchedAtMs = fetchedAtMs
        )
        assertEquals(DepotAvailabilityStatus.OUT_OF_SERVICE, all.depotStatus)
        assertEquals("OutOfService", all.depotStatus.toLegacyStationStatus())
        assertEquals(0, all.totalAvailablePlugs)
        assertEquals(8, all.totalPlugs)
        assertEquals(listOf(30_000L, 20_000L, 3_700L), all.tiers.map { it.powerWatts })
        assertEquals("3.7kW", all.tiers.last().label)

        val domain = HereModelMapper.mapStationToDomain(station, dcOnly = false, carOnly = true)
        assertEquals("OutOfService", domain.depotStatus)
        assertEquals(0, domain.totalAvailablePlugs)
        assertEquals(6, domain.totalPlugs)
    }

    // =========================================================================
    // 3. AC Compatibility, Exact Watts, DC-Only Scope & Unverified Safety
    // =========================================================================

    @Test
    fun testPowerCompatibility_preserves6_9And7_4_excludesScooter3_7InCarOnly_dcOnlyExcludesAc() {
        val station = HereEvStation(
            id = "here-mix",
            cpoId = "C.MIX01",
            name = "Mixed Power Hub",
            connectors = HereConnectorsContainer(
                connector = listOf(
                    HereConnector(
                        maxPowerLevel = 60.0,
                        powerType = "DC",
                        connectorStatuses = HereConnectorStatusesContainer(
                            listOf(HereConnectorStatus(state = "AVAILABLE"))
                        )
                    ),
                    HereConnector(
                        maxPowerLevel = 22.0,
                        powerType = null,
                        chargeCapacity = "400VAC",
                        connectorStatuses = HereConnectorStatusesContainer(
                            listOf(HereConnectorStatus(state = "AVAILABLE"))
                        )
                    ),
                    HereConnector(
                        maxPowerLevel = 11.0,
                        powerType = "AC_3_PHASE",
                        connectorStatuses = HereConnectorStatusesContainer(
                            listOf(HereConnectorStatus(state = "AVAILABLE"))
                        )
                    ),
                    HereConnector(
                        maxPowerLevel = 7.4,
                        powerType = "AC_1_PHASE",
                        connectorStatuses = HereConnectorStatusesContainer(
                            listOf(HereConnectorStatus(state = "AVAILABLE"))
                        )
                    ),
                    HereConnector(
                        maxPowerLevel = 6.9,
                        powerType = "AC_1_PHASE",
                        connectorStatuses = HereConnectorStatusesContainer(
                            listOf(HereConnectorStatus(state = "AVAILABLE"))
                        )
                    ),
                    HereConnector(
                        maxPowerLevel = 3.7,
                        powerType = "AC_1_PHASE",
                        connectorType = HereConnectorType(name = "Domestic Outlet"),
                        connectorStatuses = HereConnectorStatusesContainer(
                            listOf(HereConnectorStatus(state = "AVAILABLE"))
                        )
                    )
                )
            )
        )

        val carOnly = StationAvailabilityAdapters.fromHereStation(
            hereStation = station,
            dcOnly = false,
            carOnly = true,
            fetchedAtMs = fetchedAtMs
        )
        assertEquals(listOf(60_000L, 22_000L, 11_000L, 7_400L, 6_900L), carOnly.tiers.map { it.powerWatts })
        assertEquals(5, carOnly.totalPlugs)
        assertEquals(5, carOnly.totalAvailablePlugs)
        assertEquals(PowerClass.AC, carOnly.tiers.first { it.powerWatts == 22_000L }.powerClass)
        assertEquals("7.4kW", carOnly.tiers.first { it.powerWatts == 7_400L }.label)
        assertEquals("6.9kW", carOnly.tiers.first { it.powerWatts == 6_900L }.label)

        val all = StationAvailabilityAdapters.fromHereStation(
            hereStation = station,
            dcOnly = false,
            carOnly = false,
            fetchedAtMs = fetchedAtMs
        )
        assertEquals(listOf(60_000L, 22_000L, 11_000L, 7_400L, 6_900L, 3_700L), all.tiers.map { it.powerWatts })
        assertEquals("3.7kW", all.tiers.last().label)

        val dcOnly = StationAvailabilityAdapters.fromHereStation(
            hereStation = station,
            dcOnly = true,
            carOnly = true,
            fetchedAtMs = fetchedAtMs
        )
        assertTrue(dcOnly.hasDcOnlyScope)
        assertEquals(listOf(60_000L), dcOnly.tiers.map { it.powerWatts })
        assertEquals(1, dcOnly.totalPlugs)

        // Legacy SmartFilter AC helper stays strictly aligned to 11kW/22kW
        val ac74Only = HereEvStation(
            id = "ac74",
            connectors = HereConnectorsContainer(
                listOf(
                    HereConnector(
                        maxPowerLevel = 7.4,
                        powerType = "AC_1_PHASE",
                        connectorStatuses = HereConnectorStatusesContainer(
                            listOf(HereConnectorStatus(state = "AVAILABLE"))
                        )
                    )
                )
            )
        )
        assertFalse(ac74Only.hasAvailableAcConnector())
    }

    @Test
    fun testUnverifiedAndNoSyntheticTotalOne_andDegradedPartialCounts() {
        val unverifiedStation = HereEvStation(
            id = "here-unverified",
            cpoId = "C.UNV01",
            name = "Missing Counts Station",
            connectors = HereConnectorsContainer(
                listOf(
                    HereConnector(
                        maxPowerLevel = 60.0,
                        powerType = "DC",
                        connectorStatuses = null,
                        rawStatuses = null,
                        numberOfConnectors = null,
                        numberOfAvailable = null
                    )
                )
            )
        )

        val unverifiedSnapshot = StationAvailabilityAdapters.fromHereStation(
            hereStation = unverifiedStation,
            dcOnly = true,
            carOnly = true,
            fetchedAtMs = fetchedAtMs
        )
        assertEquals(AvailabilityValidity.UNVERIFIED, unverifiedSnapshot.validity)
        assertFalse(unverifiedSnapshot.hasVerifiedTelemetry)
        assertEquals(0, unverifiedSnapshot.totalPlugs)
        assertEquals(0, unverifiedSnapshot.totalAvailablePlugs)
        assertEquals(DepotAvailabilityStatus.UNKNOWN, unverifiedSnapshot.depotStatus)

        val unverifiedDomain = HereModelMapper.mapStationToDomain(unverifiedStation, dcOnly = true)
        assertEquals(0, unverifiedDomain.totalPlugs)
        assertEquals(0, unverifiedDomain.totalAvailablePlugs)
        assertEquals("Unknown", unverifiedDomain.depotStatus)

        // Empty statuses but explicit numberOfAvailable + numberOfConnectors -> DEGRADED_PARTIAL
        val partialStation = HereEvStation(
            id = "here-partial",
            cpoId = "C.PART01",
            name = "Partial Counts Station",
            connectors = HereConnectorsContainer(
                listOf(
                    HereConnector(
                        maxPowerLevel = 60.0,
                        powerType = "DC",
                        numberOfConnectors = 4,
                        numberOfAvailable = 2
                    )
                )
            )
        )

        val partialSnapshot = StationAvailabilityAdapters.fromHereStation(
            hereStation = partialStation,
            dcOnly = true,
            carOnly = true,
            fetchedAtMs = fetchedAtMs
        )
        assertEquals(AvailabilityValidity.DEGRADED_PARTIAL, partialSnapshot.validity)
        assertTrue(partialSnapshot.hasVerifiedTelemetry)
        assertEquals(4, partialSnapshot.totalPlugs)
        assertEquals(2, partialSnapshot.totalAvailablePlugs)
        assertEquals(2, partialSnapshot.tiers.single().stateCounts[ConnectorAvailabilityState.AVAILABLE])
        assertEquals(2, partialSnapshot.tiers.single().stateCounts[ConnectorAvailabilityState.UNKNOWN])
    }

    @Test
    fun testTimestampPrecedence_connectorOverridesOlderStation_andMaintenanceDepotStatus() {
        val olderStationTs = "2026-12-20T01:00:00.000Z"
        val newerConnectorTs = "2026-12-20T04:30:15.000Z"

        val station = HereEvStation(
            id = "here-ts",
            cpoId = "C.TS01",
            name = "Maintenance Timestamp Station",
            lastUpdateTimestamp = olderStationTs,
            connectors = HereConnectorsContainer(
                listOf(
                    HereConnector(
                        maxPowerLevel = 30.0,
                        powerType = "DC",
                        lastUpdateTimestamp = newerConnectorTs,
                        connectorStatuses = HereConnectorStatusesContainer(
                            listOf(
                                HereConnectorStatus(state = "MAINTENANCE"),
                                HereConnectorStatus(state = "UNDER_MAINTENANCE")
                            )
                        )
                    )
                )
            )
        )

        val snapshot = StationAvailabilityAdapters.fromHereStation(
            hereStation = station,
            dcOnly = false,
            carOnly = true,
            fetchedAtMs = fetchedAtMs
        )

        assertNotNull(snapshot.serverTimestampMs)
        assertEquals(Instant.parse(newerConnectorTs).toEpochMilli(), snapshot.serverTimestampMs)
        assertEquals(Instant.parse(newerConnectorTs).toEpochMilli(), snapshot.tiers.single().sourceTimestampMs)
        assertEquals(DepotAvailabilityStatus.MAINTENANCE, snapshot.depotStatus)
        assertEquals("Maintaining", snapshot.depotStatus.toLegacyStationStatus())
        assertEquals(0, snapshot.totalAvailablePlugs)
        assertEquals(2, snapshot.totalPlugs)
        assertEquals(AvailabilityUnit.CONNECTOR, snapshot.tiers.single().unit)
    }
}
