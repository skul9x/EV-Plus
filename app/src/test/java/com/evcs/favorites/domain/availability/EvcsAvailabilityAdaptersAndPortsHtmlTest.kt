package com.evcs.favorites.domain.availability

import com.evcs.favorites.data.model.EvsePowerRaw
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.SearchStationRaw
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.domain.StationTelemetryParser
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Comprehensive Phase 02 verification covering:
 * - Real redacted EVCS /search and /charging replays (C.BNI0311, C.BNI13294, C.BNI0324,
 *   C.BNI0033, C.BNI0127, C.BNI0018, C.BNI0320, C.BNI11059)
 * - portsHtml priority, exact wattage preservation (3500L -> "3.5kW"), maintenance & off pills
 * - notify.ts / u UTC timestamp extraction (redacted synthetic signatures only)
 * - Prohibition of total - chargingKw free-plug inference
 * - depotMaint / maintPorts non-destructive handling
 * - AvailabilityStationProjector invariants and AvailabilityUnit.EVSE_PORT tagging
 * - Legacy derivePortStatuses safety guarantees
 */
class EvcsAvailabilityAdaptersAndPortsHtmlTest {

    private val baseFetchMs = 1_797_750_000_000L

    private fun buildRedactedNotifyToken(tsSeconds: Long): String {
        val json = """{"ts":$tsSeconds,"sid":"redacted"}"""
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
        return "$payload.redacted-sig"
    }

    private fun chargingKwObj(entries: Map<String, Int>): JsonObject {
        return JsonObject(entries.mapValues { JsonPrimitive(it.value) })
    }

    private fun dummyStation(id: String, connectors: String = "", powers: List<PowerPort> = emptyList()): Station {
        return Station(
            id = id,
            name = "Test Station $id",
            address = "Bac Ninh",
            latitude = 21.15,
            longitude = 106.15,
            summary = "",
            connectors = connectors,
            depotStatus = "Normal",
            powers = powers
        )
    }

    @Test
    fun bni0311_portsHtmlPriorityOverridesIncompleteChargingKw() {
        val uSec = 1_797_145_985L
        val notifyToken = buildRedactedNotifyToken(1_797_146_010L)
        val chargingJson = """
            {
              "ports": "<span class=\"port-pill off\">✧ 120kW trống 0/4 cổng</span> <span class=\"port-pill off\">✧ 60kW trống 0/2 cổng</span> <span class=\"port-pill\">✧ 7kW trống 2/4 cổng</span>",
              "depotMaint": false,
              "charging": 6,
              "chargingKw": {"60": 2, "120": 4},
              "free": 0,
              "totalPorts": 6,
              "maintPorts": 0,
              "notify": "$notifyToken",
              "u": "$uSec.redacted-sig"
            }
        """.trimIndent()

        val telemetry = StationTelemetryParser.parseChargingResponse(chargingJson).getOrThrow()
        assertEquals(1_797_146_010_000L, telemetry.sourceTimestampMs)

        val snapshot = EvcsChargingAvailabilityAdapter.fromChargingTelemetry(
            stationId = "C.BNI0311",
            telemetry = telemetry,
            fetchedAtMs = baseFetchMs
        )

        assertEquals(AvailabilitySource.EVCS_CHARGING_PORTS_HTML, snapshot.source)
        assertEquals(AvailabilityValidity.VALID, snapshot.validity)
        assertFalse(snapshot.hasDcOnlyScope)
        assertEquals(2, snapshot.totalAvailablePlugs)
        assertEquals(10, snapshot.totalPlugs)
        assertEquals(0, snapshot.dcAvailablePlugs)
        assertEquals(6, snapshot.dcTotalPlugs)
        assertEquals(2, snapshot.acAvailablePlugs)
        assertEquals(4, snapshot.acTotalPlugs)
        assertEquals(1_797_146_010_000L, snapshot.serverTimestampMs)
        assertTrue(snapshot.tiers.all { it.unit == AvailabilityUnit.EVSE_PORT })
    }

    @Test
    fun bni13294_notifyTimestampPreferredOverU_andFullPortsHtmlTotal14VsDcOnly10() {
        val uSec = 1_797_145_980L
        val notifySec = 1_797_146_003L
        val chargingJson = """
            {
              "ports": "<span class=\"port-pill off\">✧ 120kW trống 0/4 cổng</span> <span class=\"port-pill\">✧ 60kW trống 3/6 cổng</span> <span class=\"port-pill\">✧ 7kW trống 4/4 cổng</span>",
              "depotMaint": false,
              "charging": 7,
              "chargingKw": {"60": 3, "120": 4},
              "free": 3,
              "totalPorts": 10,
              "maintPorts": 0,
              "notify": "${buildRedactedNotifyToken(notifySec)}",
              "u": "$uSec.redacted-sig"
            }
        """.trimIndent()

        val telemetry = StationTelemetryParser.parseChargingResponse(chargingJson).getOrThrow()
        assertEquals(notifySec * 1000L, telemetry.sourceTimestampMs)

        val parsedPills = StationTelemetryParser.parsePortsHtmlTiers(telemetry.portsHtml)
        assertEquals(3, parsedPills.size)
        assertTrue(parsedPills.first { it.powerWatts == 120_000L }.isOffClass)
        assertFalse(parsedPills.first { it.powerWatts == 60_000L }.isOffClass)

        val snapshot = EvcsChargingAvailabilityAdapter.fromChargingTelemetry(
            stationId = "C.BNI13294",
            telemetry = telemetry,
            fetchedAtMs = baseFetchMs
        )
        assertEquals(AvailabilitySource.EVCS_CHARGING_PORTS_HTML, snapshot.source)
        assertEquals(7, snapshot.totalAvailablePlugs)
        assertEquals(14, snapshot.totalPlugs)
        assertEquals(3, snapshot.dcAvailablePlugs)
        assertEquals(10, snapshot.dcTotalPlugs)
        assertEquals(4, snapshot.acAvailablePlugs)
        assertEquals(4, snapshot.acTotalPlugs)

        // When notify is absent, falls back to u token timestamp.
        val uOnlyJson = """
            {
              "ports": "<span class=\"port-pill\">✧ 60kW trống 3/6 cổng</span>",
              "u": "$uSec.redacted-sig"
            }
        """.trimIndent()
        val uOnlyTel = StationTelemetryParser.parseChargingResponse(uOnlyJson).getOrThrow()
        assertEquals(uSec * 1000L, uOnlyTel.sourceTimestampMs)
    }

    @Test
    fun bni0324_bni0033_bni0127_searchAdapterReportsExactAvailableAndUnavailableCounts() {
        val uSec = 1_797_145_985L

        // C.BNI0324: 120kW 3/6, 60kW 1/2, 7kW 0/8 (chargingKw omits 7kW!) -> 4/16, never 12/16
        val bni0324 = EvcsSearchAvailabilityAdapter.fromSearchStation(
            raw = SearchStationRaw(
                locationId = "C.BNI0324",
                depotStatus = "Available",
                u = "$uSec.sig",
                chargingKw = chargingKwObj(mapOf("60" to 1, "120" to 3)),
                evsePowers = listOf(
                    EvsePowerRaw(type = 120_000L, numberOfAvailableEvse = 3, totalEvse = 6),
                    EvsePowerRaw(type = 60_000L, numberOfAvailableEvse = 1, totalEvse = 2),
                    EvsePowerRaw(type = 7_000L, numberOfAvailableEvse = 0, totalEvse = 8)
                )
            ),
            fetchedAtMs = baseFetchMs
        )
        assertEquals(4, bni0324.totalAvailablePlugs)
        assertEquals(16, bni0324.totalPlugs)
        assertEquals(AvailabilitySource.EVCS_SEARCH, bni0324.source)
        assertTrue(bni0324.tiers.all { it.unit == AvailabilityUnit.EVSE_PORT })
        val tier7k = bni0324.tiers.first { it.powerWatts == 7_000L }
        assertEquals(0, tier7k.availableCount)
        assertEquals(8, tier7k.stateCounts[ConnectorAvailabilityState.UNAVAILABLE])

        // C.BNI0033: 150kW 0/2, 80kW 0/6, chargingKw={80:4, 150:2} -> 0/8, never 2/8
        val bni0033 = EvcsSearchAvailabilityAdapter.fromSearchStation(
            raw = SearchStationRaw(
                locationId = "C.BNI0033",
                depotStatus = "Available",
                u = "$uSec.sig",
                chargingKw = chargingKwObj(mapOf("80" to 4, "150" to 2)),
                evsePowers = listOf(
                    EvsePowerRaw(type = 150_000L, numberOfAvailableEvse = 0, totalEvse = 2),
                    EvsePowerRaw(type = 80_000L, numberOfAvailableEvse = 0, totalEvse = 6)
                )
            ),
            fetchedAtMs = baseFetchMs
        )
        assertEquals(0, bni0033.totalAvailablePlugs)
        assertEquals(8, bni0033.totalPlugs)
        assertEquals(DepotAvailabilityStatus.OCCUPIED, bni0033.depotStatus)
        val tier80k = bni0033.tiers.first { it.powerWatts == 80_000L }
        assertEquals(4, tier80k.stateCounts[ConnectorAvailabilityState.CHARGING])
        assertEquals(2, tier80k.stateCounts[ConnectorAvailabilityState.UNAVAILABLE])

        // C.BNI0127: 60kW 1/4, chargingKw={60:2} -> 1/4 with 1 UNAVAILABLE, never 2/4
        val bni0127 = EvcsSearchAvailabilityAdapter.fromSearchStation(
            raw = SearchStationRaw(
                locationId = "C.BNI0127",
                depotStatus = "Available",
                u = "$uSec.sig",
                chargingKw = chargingKwObj(mapOf("60" to 2)),
                evsePowers = listOf(
                    EvsePowerRaw(type = 60_000L, numberOfAvailableEvse = 1, totalEvse = 4)
                )
            ),
            fetchedAtMs = baseFetchMs
        )
        assertEquals(1, bni0127.totalAvailablePlugs)
        assertEquals(4, bni0127.totalPlugs)
        val tier60k = bni0127.tiers.first { it.powerWatts == 60_000L }
        assertEquals(1, tier60k.stateCounts[ConnectorAvailabilityState.AVAILABLE])
        assertEquals(2, tier60k.stateCounts[ConnectorAvailabilityState.CHARGING])
        assertEquals(1, tier60k.stateCounts[ConnectorAvailabilityState.UNAVAILABLE])
    }

    @Test
    fun bni0018_bni0320_bni11059_preserveExact3500WAnd20kWDcClassification() {
        val uSec = 1_797_145_985L

        val bni0018 = EvcsSearchAvailabilityAdapter.fromSearchStation(
            raw = SearchStationRaw(
                locationId = "C.BNI0018",
                depotStatus = "Available",
                u = "$uSec.sig",
                chargingKw = chargingKwObj(mapOf("20" to 4, "60" to 8)),
                evsePowers = listOf(
                    EvsePowerRaw(type = 60_000L, numberOfAvailableEvse = 4, totalEvse = 14),
                    EvsePowerRaw(type = 20_000L, numberOfAvailableEvse = 2, totalEvse = 6),
                    EvsePowerRaw(type = 3_500L, numberOfAvailableEvse = 4, totalEvse = 6)
                )
            ),
            fetchedAtMs = baseFetchMs
        )
        val tier35 = bni0018.tiers.firstOrNull { it.powerWatts == 3_500L }
        assertNotNull("3500W tier must be preserved", tier35)
        assertEquals("3.5kW", tier35!!.label)
        assertEquals(PowerClass.AC, tier35.powerClass)
        assertEquals(4, tier35.availableCount)
        assertEquals(6, tier35.totalCount)
        assertEquals(PowerClass.DC, bni0018.tiers.first { it.powerWatts == 20_000L }.powerClass)
        assertEquals(10, bni0018.totalAvailablePlugs)
        assertEquals(26, bni0018.totalPlugs)
        assertNull("3500W must never be rounded to 4000W", bni0018.tiers.firstOrNull { it.powerWatts == 4_000L })

        val bni0320 = EvcsSearchAvailabilityAdapter.fromSearchStation(
            raw = SearchStationRaw(
                locationId = "C.BNI0320",
                depotStatus = "Available",
                u = "$uSec.sig",
                chargingKw = chargingKwObj(mapOf("20" to 1)),
                evsePowers = listOf(
                    EvsePowerRaw(type = 20_000L, numberOfAvailableEvse = 1, totalEvse = 2),
                    EvsePowerRaw(type = 3_500L, numberOfAvailableEvse = 0, totalEvse = 2)
                )
            ),
            fetchedAtMs = baseFetchMs
        )
        val bni0320Projected = AvailabilityStationProjector.projectToStation(dummyStation("C.BNI0320"), bni0320)
        assertEquals(1, bni0320Projected.totalAvailablePlugs)
        assertEquals(4, bni0320Projected.totalPlugs)
        assertEquals("3.5kW", bni0320Projected.powers.first { it.typeWatts == 3_500L }.label)

        // portsHtml decimal wattage parsing (3.5kW, 6.9kW, 7.4kW)
        val htmlTiers = StationTelemetryParser.parsePortsHtmlTiers(
            """<span class="port-pill">7.4kW trống 1/2</span> <span class="port-pill">6.9kW trống 2/2</span> <span class="port-pill">3.5kW trống 1/3</span>"""
        )
        assertEquals(listOf(7_400L, 6_900L, 3_500L), htmlTiers.map { it.powerWatts })
        assertEquals(listOf("7.4kW", "6.9kW", "3.5kW"), htmlTiers.map { it.label })
    }

    @Test
    fun missingOrMalformedPortsHtml_fallsBackWithoutFabricatingFreePlugs() {
        val searchSnapshot = EvcsSearchAvailabilityAdapter.fromSearchStation(
            raw = SearchStationRaw(
                locationId = "C.BNI0311",
                depotStatus = "Available",
                u = "1797145980.sig",
                chargingKw = chargingKwObj(mapOf("60" to 1, "120" to 2)),
                evsePowers = listOf(
                    EvsePowerRaw(type = 120_000L, numberOfAvailableEvse = 2, totalEvse = 4),
                    EvsePowerRaw(type = 60_000L, numberOfAvailableEvse = 1, totalEvse = 2),
                    EvsePowerRaw(type = 7_000L, numberOfAvailableEvse = 2, totalEvse = 4)
                )
            ),
            fetchedAtMs = baseFetchMs
        )

        val missingHtmlTel = StationTelemetryParser.parseChargingResponse(
            """{"chargingKw":{"60":2,"120":4},"totalPorts":6,"charging":6,"free":0,"u":"1797145999.sig"}"""
        ).getOrThrow()
        val fallbackSnapshot = EvcsChargingAvailabilityAdapter.fromChargingTelemetry(
            stationId = "C.BNI0311",
            telemetry = missingHtmlTel,
            baseTiers = searchSnapshot.tiers,
            fetchedAtMs = baseFetchMs + 5_000L
        )
        assertEquals(AvailabilitySource.EVCS_CHARGING_KW_FALLBACK, fallbackSnapshot.source)
        assertEquals(AvailabilityValidity.DEGRADED_PARTIAL, fallbackSnapshot.validity)
        assertTrue(fallbackSnapshot.hasDcOnlyScope)
        assertEquals("Fallback must never fabricate free plugs", 0, fallbackSnapshot.totalAvailablePlugs)
        assertEquals("Fallback must never report unverified free totalPlugs", 0, fallbackSnapshot.totalPlugs)
        assertTrue(fallbackSnapshot.tiers.all { it.reportedAvailable == null && !it.hasVerifiedTelemetry })

        // Malformed portsHtml also falls back cleanly.
        val malformedHtmlTel = StationTelemetryParser.parseChargingResponse(
            """{"ports":"<span>invalid html</span>","chargingKw":{"80":4,"150":2},"u":"1797146000.sig"}"""
        ).getOrThrow()
        val malformedFallback = EvcsChargingAvailabilityAdapter.fromChargingTelemetry(
            stationId = "C.BNI0033",
            telemetry = malformedHtmlTel,
            fetchedAtMs = baseFetchMs + 6_000L
        )
        assertEquals(AvailabilitySource.EVCS_CHARGING_KW_FALLBACK, malformedFallback.source)
        assertEquals(AvailabilityValidity.DEGRADED_PARTIAL, malformedFallback.validity)
        assertEquals(0, malformedFallback.totalAvailablePlugs)

        // Arbitrator must NOT allow unverified busy-only fallback to overwrite verified search counts.
        val arbitrator = StationAvailabilityArbitrator()
        val arbitrated = arbitrator.resolve(searchSnapshot, fallbackSnapshot)!!
        assertEquals(5, arbitrated.totalAvailablePlugs)
        assertEquals(10, arbitrated.totalPlugs)
        assertEquals(AvailabilitySource.EVCS_SEARCH, arbitrated.source)
    }

    @Test
    fun partialFlagOrMissingKnownTierInPortsHtml_marksDegradedPartial() {
        val searchSnapshot = EvcsSearchAvailabilityAdapter.fromSearchStation(
            raw = SearchStationRaw(
                locationId = "C.BNI0311",
                depotStatus = "Available",
                u = "1797145980.sig",
                evsePowers = listOf(
                    EvsePowerRaw(type = 120_000L, numberOfAvailableEvse = 0, totalEvse = 4),
                    EvsePowerRaw(type = 7_000L, numberOfAvailableEvse = 2, totalEvse = 4)
                )
            ),
            fetchedAtMs = baseFetchMs
        )

        // Missing 7kW tier in portsHtml -> DEGRADED_PARTIAL
        val partialHtmlTel = StationTelemetryParser.parseChargingResponse(
            """{"ports":"<span class=\"port-pill off\">120kW trống 0/4</span>","partial":false,"u":"1797145990.sig"}"""
        ).getOrThrow()
        val missingTierSnapshot = EvcsChargingAvailabilityAdapter.fromChargingTelemetry(
            stationId = "C.BNI0311",
            telemetry = partialHtmlTel,
            baseTiers = searchSnapshot.tiers,
            fetchedAtMs = baseFetchMs
        )
        assertEquals(AvailabilitySource.EVCS_CHARGING_PORTS_HTML, missingTierSnapshot.source)
        assertEquals(AvailabilityValidity.DEGRADED_PARTIAL, missingTierSnapshot.validity)

        // Explicit partial=true -> DEGRADED_PARTIAL
        val explicitPartialTel = StationTelemetryParser.parseChargingResponse(
            """{"ports":"<span class=\"port-pill\">120kW trống 1/4</span> <span class=\"port-pill\">7kW trống 2/4</span>","partial":true}"""
        ).getOrThrow()
        val explicitPartialSnapshot = EvcsChargingAvailabilityAdapter.fromChargingTelemetry(
            stationId = "C.BNI0311",
            telemetry = explicitPartialTel,
            baseTiers = searchSnapshot.tiers,
            fetchedAtMs = baseFetchMs
        )
        assertEquals(AvailabilityValidity.DEGRADED_PARTIAL, explicitPartialSnapshot.validity)
    }

    @Test
    fun depotMaintAndMaintPorts_neverDoubleDeductOrCorruptHighKwDcTiers() {
        // 1. depotMaint=true forces MAINTENANCE and 0 free across all tiers.
        val depotMaintTel = StationTelemetryParser.parseChargingResponse(
            """{"ports":"<span class=\"port-pill\">120kW trống 2/4</span> <span class=\"port-pill\">7kW trống 4/4</span>","depotMaint":true,"maintPorts":8}"""
        ).getOrThrow()
        val depotMaintSnapshot = EvcsChargingAvailabilityAdapter.fromChargingTelemetry(
            stationId = "C.MAINT1",
            telemetry = depotMaintTel,
            fetchedAtMs = baseFetchMs
        )
        assertEquals(DepotAvailabilityStatus.MAINTENANCE, depotMaintSnapshot.depotStatus)
        assertEquals(0, depotMaintSnapshot.totalAvailablePlugs)
        assertEquals(8, depotMaintSnapshot.totalPlugs)
        assertEquals(8, depotMaintSnapshot.unallocatedMaintenanceCount)
        assertTrue(depotMaintSnapshot.tiers.all { it.availableCount == 0 && it.maintenanceCount == it.totalCount })

        // 2. maintPorts > 0 with portsHtml does NOT double-deduct from 120kW tier.
        val partialMaintTel = StationTelemetryParser.parseChargingResponse(
            """{"ports":"<span class=\"port-pill\">120kW trống 2/4</span> <span class=\"port-pill\">60kW trống 1/2</span>","depotMaint":false,"maintPorts":1}"""
        ).getOrThrow()
        val partialMaintSnapshot = EvcsChargingAvailabilityAdapter.fromChargingTelemetry(
            stationId = "C.MAINT2",
            telemetry = partialMaintTel,
            fetchedAtMs = baseFetchMs
        )
        assertEquals(1, partialMaintSnapshot.unallocatedMaintenanceCount)
        assertEquals(2, partialMaintSnapshot.tiers.first { it.powerWatts == 120_000L }.availableCount)
        assertEquals(1, partialMaintSnapshot.tiers.first { it.powerWatts == 60_000L }.availableCount)
        assertEquals(3, partialMaintSnapshot.totalAvailablePlugs)

        // 3. Per-pill Vietnamese maintenance keyword ("bảo trì") forces only that tier to 0 free MAINTENANCE.
        val pillMaintTel = StationTelemetryParser.parseChargingResponse(
            """{"ports":"<span class=\"port-pill\">120kW 2/4 bảo trì</span> <span class=\"port-pill\">60kW trống 2/2</span>"}"""
        ).getOrThrow()
        val pillMaintSnapshot = EvcsChargingAvailabilityAdapter.fromChargingTelemetry(
            stationId = "C.MAINT3",
            telemetry = pillMaintTel,
            fetchedAtMs = baseFetchMs
        )
        val tier120 = pillMaintSnapshot.tiers.first { it.powerWatts == 120_000L }
        val tier60 = pillMaintSnapshot.tiers.first { it.powerWatts == 60_000L }
        assertEquals(0, tier120.availableCount)
        assertEquals(4, tier120.maintenanceCount)
        assertEquals(2, tier60.availableCount)
        assertEquals(2, pillMaintSnapshot.totalAvailablePlugs)
    }

    @Test
    fun projectorInvariants_cacheAdapter_emptySearch_andLegacyDeriveSafety() {
        val searchSnapshot = EvcsSearchAvailabilityAdapter.fromSearchStation(
            raw = SearchStationRaw(
                locationId = "C.BNI11059",
                depotStatus = "Available",
                u = "1797145985.sig",
                chargingKw = chargingKwObj(mapOf("20" to 0)),
                evsePowers = listOf(
                    EvsePowerRaw(type = 20_000L, numberOfAvailableEvse = 1, totalEvse = 2),
                    EvsePowerRaw(type = 3_500L, numberOfAvailableEvse = 1, totalEvse = 2)
                )
            ),
            fetchedAtMs = baseFetchMs
        )

        val projected = AvailabilityStationProjector.projectToStation(dummyStation("C.BNI11059"), searchSnapshot)
        assertEquals(projected.powers.sumOf { it.availablePlugs }, projected.totalAvailablePlugs)
        assertEquals(projected.powers.sumOf { it.totalPlugs }, projected.totalPlugs)
        assertEquals(2, projected.totalAvailablePlugs)
        assertEquals(4, projected.totalPlugs)
        assertEquals("3.5kW", projected.powers.first { it.typeWatts == 3_500L }.label)

        val portStatuses = AvailabilityStationProjector.toPortStatuses(searchSnapshot)
        assertEquals(listOf(20_000L, 3_500L), portStatuses.map { it.powerWatts })
        assertEquals(listOf(1, 1), portStatuses.map { it.availablePorts })

        // Cache adapter emits LOCAL_CACHE with null serverTimestampMs and never overwrites live data.
        val cachedSnapshot = CachedStationAvailabilityAdapter.fromCachedStation(projected, fetchedAtMs = baseFetchMs + 99_999L)
        assertEquals(AvailabilitySource.LOCAL_CACHE, cachedSnapshot.source)
        assertNull(cachedSnapshot.serverTimestampMs)
        val arbitrator = StationAvailabilityArbitrator()
        assertEquals(searchSnapshot, arbitrator.resolve(searchSnapshot, cachedSnapshot))

        // Empty evsePowers -> UNVERIFIED, totalPlugs == 0 (never synthesizes 1/1).
        val emptySearch = EvcsSearchAvailabilityAdapter.fromSearchStation(
            raw = SearchStationRaw(locationId = "C.EMPTY", evsePowers = emptyList()),
            fetchedAtMs = baseFetchMs
        )
        assertEquals(AvailabilityValidity.UNVERIFIED, emptySearch.validity)
        assertEquals(0, emptySearch.totalPlugs)
        assertEquals(0, emptySearch.totalAvailablePlugs)

        // Legacy derivePortStatuses: no synthetic total=1 when total=0 and busy=0; preserves exact 3500L.
        val legacyDerived = StationTelemetryParser.derivePortStatuses(
            powers = listOf(PowerPort(typeWatts = 3_500L, label = "3.5kW", totalPlugs = 0)),
            busyByKw = emptyMap()
        )
        assertEquals(1, legacyDerived.size)
        assertEquals(3_500L, legacyDerived[0].powerWatts)
        assertEquals(0, legacyDerived[0].totalPorts)
        assertEquals(0, legacyDerived[0].availablePorts)
    }
}
