package com.evcs.favorites.data.repository

import com.evcs.favorites.data.auth.FakeAuthService
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.model.PowerPort
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.data.network.here.model.HereAddress
import com.evcs.favorites.data.network.here.model.HereConnector
import com.evcs.favorites.data.network.here.model.HereConnectorStatus
import com.evcs.favorites.data.network.here.model.HereConnectorStatusesContainer
import com.evcs.favorites.data.network.here.model.HereConnectorsContainer
import com.evcs.favorites.data.network.here.model.HereEvStation
import com.evcs.favorites.data.network.here.model.HereModelMapper
import com.evcs.favorites.data.network.here.model.HerePosition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FavoritesDataReconciliationAndMigrationTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var sessionStorage: InMemorySessionStorage
    private lateinit var fakeRemoteDataSource: FakeFirestoreFavoritesDataSource
    private lateinit var fakeAuthService: FakeAuthService
    private lateinit var repository: FirestoreFavoritesRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        sessionStorage = InMemorySessionStorage()
        fakeRemoteDataSource = FakeFirestoreFavoritesDataSource()
        fakeAuthService = FakeAuthService()
        repository = FirestoreFavoritesRepository(
            remoteDataSource = fakeRemoteDataSource,
            localStorage = sessionStorage,
            authService = fakeAuthService,
            ioDispatcher = testDispatcher
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `HereModelMapper emits addedAt in Unix seconds and non-volatile summary`() {
        val beforeSec = System.currentTimeMillis() / 1000L
        val hereStation = HereEvStation(
            id = "here-1",
            cpoId = "C.HNO0001",
            name = "VinFast Royal City",
            address = HereAddress(street = "72A Nguyen Trai", city = "Ha Noi", country = "Vietnam"),
            position = HerePosition(latitude = 21.0031, longitude = 105.8152),
            connectors = HereConnectorsContainer(
                connector = listOf(
                    HereConnector(
                        maxPowerLevel = 60.0,
                        powerType = "DC",
                        connectorStatuses = HereConnectorStatusesContainer(
                            connectorStatus = listOf(
                                HereConnectorStatus(state = "AVAILABLE"),
                                HereConnectorStatus(state = "OCCUPIED")
                            )
                        )
                    )
                )
            )
        )

        val mapped = HereModelMapper.mapStationToDomain(hereStation, dcOnly = true)
        val afterSec = System.currentTimeMillis() / 1000L

        assertTrue("addedAt must be in Unix seconds, got ${mapped.addedAt}", mapped.addedAt in beforeSec..afterSec)
        assertTrue("addedAt must be below millisecond threshold", mapped.addedAt < 10_000_000_000L)
        assertEquals("24/7", mapped.summary)
        assertEquals("24/7", mapped.workingTimeDescription)
        assertFalse("summary must not contain volatile slot text", mapped.summary.contains("Trống", ignoreCase = true))

        val emptyHereStation = HereEvStation(
            id = "here-empty",
            cpoId = "C.HNO0002",
            name = "VinFast Empty",
            position = HerePosition(latitude = 21.0, longitude = 105.8)
        )
        val mappedEmpty = HereModelMapper.mapStationToDomain(emptyHereStation, dcOnly = true)
        assertEquals("24/7", mappedEmpty.summary)
        assertEquals("24/7", mappedEmpty.workingTimeDescription)
    }

    @Test
    fun `toFirestoreMap and parseFirestoreFavoritesDocument round-trip is_public and migrate legacy fields`() {
        val station = Station(
            id = "C.SGN0100",
            name = "VinFast Landmark 81",
            address = "720A Dien Bien Phu",
            latitude = 10.795,
            longitude = 106.7218,
            summary = "06:00 - 22:00",
            connectors = "60kW",
            depotStatus = "Normal",
            powers = listOf(PowerPort(60_000L, "60kW", 1, 2, "60kW: trống 1/2 cổng")),
            totalAvailablePlugs = 1,
            totalPlugs = 2,
            images = listOf("https://cdn.example.com/1.jpg"),
            addedAt = 1788597858L,
            isPublic = false,
            isFreeParking = false,
            workingTimeDescription = "06:00 - 22:00",
            evse = "V-GREEN"
        )

        val map = station.toFirestoreMap()
        assertEquals(false, map["is_public"])
        assertEquals(1788597858L, map["added_at"])

        val doc = mapOf(
            "favorites" to mapOf(
                "C.SGN0100" to map,
                // Legacy document: ms added_at, missing is_public, volatile summary, no working_time
                "C.LEGACY1" to mapOf(
                    "added_at" to 1788597858000L,
                    "name" to "Legacy Station 1",
                    "address" to "123 Le Loi",
                    "lat" to 10.77,
                    "lon" to 106.70,
                    "summary" to "Trống 2/4 cổng sạc DC",
                    "connectors" to "60kW"
                ),
                // Legacy document: volatile summary WITH explicit working_time
                "C.LEGACY2" to mapOf(
                    "added_at" to 1788500000000L,
                    "name" to "Legacy Station 2",
                    "summary" to "Không có súng sạc DC",
                    "working_time" to "07:00 - 21:00"
                ),
                // Legacy document: valid custom summary preserved
                "C.CUSTOM1" to mapOf(
                    "added_at" to 1788500100L,
                    "name" to "Custom Summary Station",
                    "summary" to "24/7, có bảo vệ trông xe"
                )
            )
        )

        val parsed = parseFirestoreFavoritesDocument(doc).associateBy { it.id }

        val restored = parsed.getValue("C.SGN0100")
        assertFalse(restored.isPublic)
        assertFalse(restored.isFreeParking)
        assertEquals("06:00 - 22:00", restored.workingTimeDescription)
        assertEquals("V-GREEN", restored.evse)

        val legacy1 = parsed.getValue("C.LEGACY1")
        assertEquals(1788597858L, legacy1.addedAt)
        assertTrue("Absent is_public must default to true", legacy1.isPublic)
        assertEquals("24/7", legacy1.summary)
        assertEquals("24/7", legacy1.workingTimeDescription)

        val legacy2 = parsed.getValue("C.LEGACY2")
        assertEquals(1788500000L, legacy2.addedAt)
        assertEquals("07:00 - 21:00", legacy2.summary)
        assertEquals("07:00 - 21:00", legacy2.workingTimeDescription)

        val custom1 = parsed.getValue("C.CUSTOM1")
        assertEquals("24/7, có bảo vệ trông xe", custom1.summary)
        assertEquals("24/7, có bảo vệ trông xe", custom1.workingTimeDescription)
    }

    @Test
    fun `legacy scalar timestamp entries resolve with fallback and normalize ms`() {
        val cachedStation = Station(
            id = "C.SCALAR1",
            name = "VinFast Scalar Cached",
            address = "456 Tran Hung Dao",
            latitude = 21.02,
            longitude = 105.84,
            summary = "Trống 1/2 cổng sạc DC",
            connectors = "30kW",
            depotStatus = "Normal",
            addedAt = 1700000000L
        )
        val doc = mapOf(
            "favorites" to mapOf(
                "C.SCALAR1" to 1788597858000L,
                "C.SCALAR_NO_CACHE" to 1788500000L
            )
        )

        val parsed = parseFirestoreFavoritesDocument(doc, mapOf("C.SCALAR1" to cachedStation))
            .associateBy { it.id }

        val scalar1 = parsed.getValue("C.SCALAR1")
        assertEquals(1788597858L, scalar1.addedAt)
        assertEquals("VinFast Scalar Cached", scalar1.name)
        assertEquals("24/7", scalar1.summary)
        assertEquals("24/7", scalar1.workingTimeDescription)

        val scalarNoCache = parsed.getValue("C.SCALAR_NO_CACHE")
        assertEquals(1788500000L, scalarNoCache.addedAt)
        assertEquals("Unknown", scalarNoCache.depotStatus)
        assertEquals("C.SCALAR_NO_CACHE", scalarNoCache.name)
    }

    @Test
    fun `syncOnLogin MERGE reconciles fields individually and writes back enriched and migrated data`() = runTest(testDispatcher) {
        val userId = "user_merge_field_level"

        // Local has partial metadata: address, workingTime, isPublic=false, ms addedAt, local image1, but no name/powers/coords
        val localStation = Station(
            id = "C.MERGE01",
            name = "C.MERGE01",
            address = "101 Lang Ha, Ha Noi",
            latitude = 0.0,
            longitude = 0.0,
            summary = "Trống 1/2 cổng sạc DC",
            connectors = "",
            depotStatus = "Unknown",
            powers = emptyList(),
            images = listOf("https://cdn.example.com/local-1.jpg"),
            addedAt = 1788500000000L, // ms, earlier than cloud
            isPublic = false,
            isFreeParking = true,
            workingTimeDescription = "06:00 - 23:00",
            evse = "VinFast"
        )
        repository.saveCachedFavorites(listOf(localStation))

        // Cloud has complementary metadata: real name, coords, powers, cloud image2, isFreeParking=false, evse=V-GREEN, missing is_public
        val cloudStationMap = mapOf(
            "added_at" to 1788600000000L, // ms, later than local
            "name" to "VinFast Lang Ha",
            "address" to "",
            "lat" to 21.016,
            "lon" to 105.812,
            "summary" to "Trống 2/2 cổng sạc DC",
            "connectors" to "60kW",
            "images" to listOf("https://cdn.example.com/cloud-2.jpg"),
            "depot_status" to "Normal",
            "is_free_parking" to false,
            "evse" to "V-GREEN",
            "powers" to listOf(
                mapOf(
                    "type_watts" to 60_000L,
                    "label" to "60kW",
                    "available_plugs" to 2,
                    "total_plugs" to 2,
                    "display_string" to "60kW: trống 2/2 cổng"
                )
            )
        )
        fakeRemoteDataSource.saveAllFavorites(userId, mapOf("C.MERGE01" to cloudStationMap), 1788600000L)

        val freshRepo = FirestoreFavoritesRepository(
            remoteDataSource = fakeRemoteDataSource,
            localStorage = sessionStorage,
            authService = fakeAuthService,
            ioDispatcher = testDispatcher
        )
        testScheduler.runCurrent()

        val result = freshRepo.syncOnLogin(userId, ConflictResolutionStrategy.MERGE).getOrThrow()
        assertEquals(4, result.branch)
        assertEquals(1, result.stations.size)

        val merged = result.stations.first()
        assertEquals(1788500000L, merged.addedAt)
        assertEquals("VinFast Lang Ha", merged.name)
        assertEquals("101 Lang Ha, Ha Noi", merged.address)
        assertEquals(21.016, merged.latitude, 0.0001)
        assertEquals(105.812, merged.longitude, 0.0001)
        assertEquals(1, merged.powers.size)
        assertEquals(2, merged.totalPlugs)
        assertEquals(
            listOf("https://cdn.example.com/local-1.jpg", "https://cdn.example.com/cloud-2.jpg"),
            merged.images
        )
        assertEquals("60kW", merged.connectors)
        assertEquals("Normal", merged.depotStatus)
        assertFalse(merged.isPublic)
        assertFalse(merged.isFreeParking)
        assertEquals("06:00 - 23:00", merged.workingTimeDescription)
        assertEquals("06:00 - 23:00", merged.summary)
        assertEquals("V-GREEN", merged.evse)

        // Verify cloud write-back persisted migrated & reconciled fields
        val rawCloud = fakeRemoteDataSource.getRawDocument(userId)
        assertNotNull(rawCloud)
        @Suppress("UNCHECKED_CAST")
        val cloudFavs = rawCloud!!["favorites"] as Map<String, Map<String, Any>>
        val persisted = cloudFavs.getValue("C.MERGE01")
        assertEquals(1788500000L, persisted["added_at"])
        assertEquals(false, persisted["is_public"])
        assertEquals("06:00 - 23:00", persisted["summary"])
        assertEquals("101 Lang Ha, Ha Noi", persisted["address"])
        assertEquals("VinFast Lang Ha", persisted["name"])
    }

    @Test
    fun `zero-login local-first CRUD and updateEnrichedStations preserve metadata without auth`() = runTest(testDispatcher) {
        val guestRepo = FirestoreFavoritesRepository(
            remoteDataSource = fakeRemoteDataSource,
            localStorage = sessionStorage,
            authService = null,
            ioDispatcher = testDispatcher
        )

        val initial = Station(
            id = "C.GUEST01",
            name = "VinFast Guest Station",
            address = "10 Pham Hung",
            latitude = 21.01,
            longitude = 105.78,
            summary = "24/7",
            connectors = "60kW",
            depotStatus = "Normal",
            images = listOf("https://cdn.example.com/guest.jpg"),
            addedAt = 1788500000000L, // ms -> normalized to s
            isPublic = false
        )

        guestRepo.addFavoriteStation(initial, userId = null)
        assertEquals(1, guestRepo.favoritesState.value.size)
        assertEquals(1788500000L, guestRepo.favoritesState.value.first().addedAt)
        assertFalse(guestRepo.favoritesState.value.first().isPublic)

        // Enrich with live powers, but partial object lacks images/address
        val partialEnriched = Station(
            id = "C.GUEST01",
            name = "C.GUEST01",
            address = "",
            latitude = 0.0,
            longitude = 0.0,
            summary = "24/7",
            connectors = "60kW",
            depotStatus = "Occupied",
            powers = listOf(PowerPort(60_000L, "60kW", 0, 2, "60kW: trống 0/2 cổng")),
            totalAvailablePlugs = 0,
            totalPlugs = 2,
            images = emptyList()
        )
        guestRepo.updateEnrichedStations(listOf(partialEnriched), userId = null)

        val updated = guestRepo.favoritesState.value.first()
        assertEquals("VinFast Guest Station", updated.name)
        assertEquals("10 Pham Hung", updated.address)
        assertEquals(listOf("https://cdn.example.com/guest.jpg"), updated.images)
        assertEquals("Occupied", updated.depotStatus)
        assertEquals(2, updated.totalPlugs)
        assertEquals(1788500000L, updated.addedAt)
        assertFalse(updated.isPublic)

        // Verify local JSON cache survives reload and removes cleanly
        val cached = guestRepo.getCachedFavorites()
        assertEquals(1, cached.size)
        assertEquals(1788500000L, cached.first().addedAt)

        guestRepo.removeFavoriteStation("C.GUEST01", userId = null)
        assertTrue(guestRepo.favoritesState.value.isEmpty())
        assertTrue(guestRepo.getCachedFavorites().isEmpty())
    }
}
