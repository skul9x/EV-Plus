package com.evcs.favorites.data.repository

import com.evcs.favorites.data.auth.FakeAuthService
import com.evcs.favorites.data.auth.InMemorySessionStorage
import com.evcs.favorites.data.model.Station
import com.evcs.favorites.domain.model.AuthUser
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class FavoritesMultiUserIsolationAndSyncTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var sessionStorage: InMemorySessionStorage
    private lateinit var fakeAuthService: FakeAuthService

    /**
     * Spy/fault-injectable [FirestoreFavoritesDataSource] delegating to [FakeFirestoreFavoritesDataSource]
     * while tracking call counts and supporting deterministic write failure injection.
     */
    private class SpyFirestoreFavoritesDataSource(
        private val delegate: FakeFirestoreFavoritesDataSource = FakeFirestoreFavoritesDataSource()
    ) : FirestoreFavoritesDataSource {
        var saveAllCalls = 0
        var updateFavoriteCalls = 0
        var deleteFavoriteCalls = 0
        var failSaveAll: Boolean = false
        var failUpdateFavorite: Boolean = false
        var failDeleteFavorite: Boolean = false

        override suspend fun getFavoritesDocument(userId: String): Result<Map<String, Any>?> =
            delegate.getFavoritesDocument(userId)

        override suspend fun saveAllFavorites(
            userId: String,
            favoritesMap: Map<String, Any>,
            updatedAt: Long
        ): Result<Unit> = saveAllFavorites(userId, favoritesMap, updatedAt, emptyMap())

        override suspend fun saveAllFavorites(
            userId: String,
            favoritesMap: Map<String, Any>,
            updatedAt: Long,
            deletedMap: Map<String, Long>
        ): Result<Unit> {
            saveAllCalls++
            if (failSaveAll) {
                return Result.failure(IllegalStateException("Simulated saveAllFavorites failure"))
            }
            return delegate.saveAllFavorites(userId, favoritesMap, updatedAt, deletedMap)
        }

        override suspend fun updateFavorite(
            userId: String,
            stationId: String,
            stationData: Any,
            updatedAt: Long
        ): Result<Unit> {
            updateFavoriteCalls++
            if (failUpdateFavorite) {
                return Result.failure(IllegalStateException("Simulated updateFavorite failure"))
            }
            return delegate.updateFavorite(userId, stationId, stationData, updatedAt)
        }

        override suspend fun deleteFavorite(
            userId: String,
            stationId: String,
            updatedAt: Long
        ): Result<Unit> {
            deleteFavoriteCalls++
            if (failDeleteFavorite) {
                return Result.failure(IllegalStateException("Simulated deleteFavorite failure"))
            }
            return delegate.deleteFavorite(userId, stationId, updatedAt)
        }

        fun getRawDocument(userId: String): Map<String, Any>? = delegate.getRawDocument(userId)
    }

    private fun createStation(
        id: String,
        name: String = "Station $id",
        addedAt: Long = 1_788_600_000L,
        isPublic: Boolean = true,
        isFreeParking: Boolean = true
    ): Station {
        return Station(
            id = id,
            name = name,
            address = "100 Nguyen Trai",
            latitude = 21.0285,
            longitude = 105.8542,
            summary = "24/7",
            connectors = "60kW",
            depotStatus = "Normal",
            powers = EvcsRepository.parseConnectorsToPowers("60kW"),
            totalAvailablePlugs = 2,
            totalPlugs = 2,
            images = listOf("https://cpo-prod-s3.vinfastauto.com/$id.jpg"),
            image = "https://cpo-prod-s3.vinfastauto.com/$id.jpg",
            addedAt = addedAt,
            isPublic = isPublic,
            isFreeParking = isFreeParking,
            workingTimeDescription = "24/7"
        )
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        sessionStorage = InMemorySessionStorage()
        fakeAuthService = FakeAuthService()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `1 - switching from User A to User B isolates favorites via clearForSignOut and ownerUid check`() = runTest(testDispatcher) {
        val spyRemote = SpyFirestoreFavoritesDataSource()
        val userA = "uid_user_a"
        val userB = "uid_user_b"

        val stationA1 = createStation("C.USERA_1")
        val stationB1 = createStation("C.USERB_1")

        // Pre-seed User B's cloud document with only stationB1
        spyRemote.saveAllFavorites(userB, mapOf(stationB1.id to stationB1.toFirestoreMap()), 1_788_600_000L)

        val repo = FirestoreFavoritesRepository(
            remoteDataSource = spyRemote,
            localStorage = sessionStorage,
            authService = fakeAuthService,
            ioDispatcher = testDispatcher
        )
        testScheduler.runCurrent()

        // User A signs in and adds stationA1
        fakeAuthService.setAuthenticatedUser(AuthUser(uid = userA, isAnonymous = false))
        testScheduler.runCurrent()
        repo.addFavoriteStation(stationA1, userId = userA).getOrThrow()
        assertEquals(listOf("C.USERA_1"), repo.favoritesState.value.map { it.id })
        assertEquals(userA, sessionStorage.getString(FirestoreFavoritesRepository.KEY_FAVORITES_OWNER_UID))

        // Sign out User A cleanly
        repo.clearForSignOut()
        fakeAuthService.signOut()
        testScheduler.runCurrent()
        assertTrue(repo.favoritesState.value.isEmpty())
        assertNull(sessionStorage.getString(FirestoreFavoritesRepository.KEY_FAVORITES_OWNER_UID))

        // User B signs in -> only stationB1 exists locally and in cloud
        val syncB = repo.syncOnLogin(userB, ConflictResolutionStrategy.MERGE).getOrThrow()
        assertEquals(listOf("C.USERB_1"), syncB.stations.map { it.id })
        assertEquals(listOf("C.USERB_1"), repo.favoritesState.value.map { it.id })

        @Suppress("UNCHECKED_CAST")
        val cloudFavsB = spyRemote.getRawDocument(userB)!!["favorites"] as Map<String, Any>
        assertFalse("User A station must never leak into User B cloud doc", cloudFavsB.containsKey("C.USERA_1"))
        assertTrue(cloudFavsB.containsKey("C.USERB_1"))

        // Defense-in-depth: even if User B logs in WITHOUT clearForSignOut() while ownerUid == userA,
        // syncOnLogin detects owner mismatch and wipes User A's local cache before merging.
        val stationA2 = createStation("C.USERA_2")
        repo.syncOnLogin(userA, ConflictResolutionStrategy.MERGE).getOrThrow()
        repo.addFavoriteStation(stationA2, userId = userA).getOrThrow()
        assertEquals(userA, sessionStorage.getString(FirestoreFavoritesRepository.KEY_FAVORITES_OWNER_UID))

        val syncBDirectSwitch = repo.syncOnLogin(userB, ConflictResolutionStrategy.MERGE).getOrThrow()
        assertEquals(listOf("C.USERB_1"), syncBDirectSwitch.stations.map { it.id })
        @Suppress("UNCHECKED_CAST")
        val cloudFavsBAfterSwitch = spyRemote.getRawDocument(userB)!!["favorites"] as Map<String, Any>
        assertFalse(cloudFavsBAfterSwitch.containsKey("C.USERA_2"))
    }

    @Test
    fun `2 - guest unowned favorites merge into newly signed in User C`() = runTest(testDispatcher) {
        val spyRemote = SpyFirestoreFavoritesDataSource()
        val userC = "uid_user_c"

        val guestStation = createStation("C.GUEST_1")
        val cloudStation = createStation("C.CLOUD_C")
        spyRemote.saveAllFavorites(userC, mapOf(cloudStation.id to cloudStation.toFirestoreMap()), 1_788_600_000L)

        val repo = FirestoreFavoritesRepository(
            remoteDataSource = spyRemote,
            localStorage = sessionStorage,
            authService = fakeAuthService,
            ioDispatcher = testDispatcher
        )
        testScheduler.runCurrent()

        // Guest adds a station (ownerUid remains null)
        repo.addFavoriteStation(guestStation, userId = null).getOrThrow()
        assertNull(sessionStorage.getString(FirestoreFavoritesRepository.KEY_FAVORITES_OWNER_UID))

        // Sign in as User C -> guest station merges with cloudStation
        val result = repo.syncOnLogin(userC, ConflictResolutionStrategy.MERGE).getOrThrow()
        val mergedIds = result.stations.map { it.id }.toSet()
        assertEquals(setOf("C.GUEST_1", "C.CLOUD_C"), mergedIds)
        assertEquals(userC, sessionStorage.getString(FirestoreFavoritesRepository.KEY_FAVORITES_OWNER_UID))

        @Suppress("UNCHECKED_CAST")
        val cloudFavsC = spyRemote.getRawDocument(userC)!!["favorites"] as Map<String, Any>
        assertEquals(setOf("C.GUEST_1", "C.CLOUD_C"), cloudFavsC.keys)
    }

    @Test
    fun `3 - offline deletion records tombstone and suppresses resurrection on MERGE`() = runTest(testDispatcher) {
        val spyRemote = SpyFirestoreFavoritesDataSource()
        val userId = "uid_tombstone"
        val olderTs = 1_788_500_000L

        val s1 = createStation("C.KEEP_1", addedAt = olderTs)
        val s2 = createStation("C.DELETE_ME", addedAt = olderTs)
        spyRemote.saveAllFavorites(
            userId,
            mapOf(s1.id to s1.toFirestoreMap(), s2.id to s2.toFirestoreMap()),
            olderTs
        )

        val repo = FirestoreFavoritesRepository(
            remoteDataSource = spyRemote,
            localStorage = sessionStorage,
            authService = fakeAuthService,
            ioDispatcher = testDispatcher
        )
        testScheduler.runCurrent()

        // Initial login syncs both stations
        repo.syncOnLogin(userId, ConflictResolutionStrategy.MERGE).getOrThrow()
        assertEquals(setOf("C.KEEP_1", "C.DELETE_ME"), repo.favoriteIdsState.value)

        // Simulate offline: cloud delete fails, local tombstone is recorded
        spyRemote.failDeleteFavorite = true
        val removeResult = repo.removeFavoriteStation("C.DELETE_ME", userId = userId)
        assertTrue("Local-first remove must succeed immediately", removeResult.isSuccess)
        assertEquals(setOf("C.KEEP_1"), repo.favoriteIdsState.value)
        assertTrue(repo.hasPendingCloudSync())
        assertTrue(repo.loadDeletedTombstones().containsKey("C.DELETE_ME"))

        // Reconnect and sync with MERGE -> C.DELETE_ME must NOT resurrect and must be removed from cloud
        spyRemote.failDeleteFavorite = false
        val syncResult = repo.syncOnLogin(userId, ConflictResolutionStrategy.MERGE).getOrThrow()
        assertEquals(listOf("C.KEEP_1"), syncResult.stations.map { it.id })
        assertFalse(repo.hasPendingCloudSync())

        val rawCloud = spyRemote.getRawDocument(userId)!!
        @Suppress("UNCHECKED_CAST")
        val cloudFavs = rawCloud["favorites"] as Map<String, Any>
        assertFalse("Deleted station must be removed from cloud", cloudFavs.containsKey("C.DELETE_ME"))
        assertTrue(cloudFavs.containsKey("C.KEEP_1"))

        val parsedCloudTombstones = parseDeletedTombstones(rawCloud)
        assertTrue(parsedCloudTombstones.containsKey("C.DELETE_ME"))

        // Backward compatibility: document without 'deleted' field parses cleanly
        val legacyDocWithoutDeleted = mapOf(
            "favorites" to mapOf(s1.id to s1.toFirestoreMap()),
            "updated_at" to olderTs
        )
        assertTrue(parseDeletedTombstones(legacyDocWithoutDeleted).isEmpty())
        assertEquals(1, parseFirestoreFavoritesDocument(legacyDocWithoutDeleted).size)
    }

    @Test
    fun `4 - immediate addFavoriteStation on cold start preserves pre-existing disk cache`() = runTest(testDispatcher) {
        val spyRemote = SpyFirestoreFavoritesDataSource()
        val preExisting = createStation("C.PRE_EXISTING")

        // Seed disk cache before creating repository
        val seederRepo = FirestoreFavoritesRepository(
            remoteDataSource = spyRemote,
            localStorage = sessionStorage,
            authService = null,
            ioDispatcher = testDispatcher
        )
        seederRepo.saveCachedFavorites(listOf(preExisting))

        // Create cold-start repo and do NOT advance init coroutine before calling addFavoriteStation
        val coldRepo = FirestoreFavoritesRepository(
            remoteDataSource = spyRemote,
            localStorage = sessionStorage,
            authService = null,
            ioDispatcher = testDispatcher
        )
        val newStation = createStation("C.NEW_COLD")
        coldRepo.addFavoriteStation(newStation, userId = null).getOrThrow()
        testScheduler.runCurrent()

        val ids = coldRepo.favoritesState.value.map { it.id }.toSet()
        assertEquals(setOf("C.PRE_EXISTING", "C.NEW_COLD"), ids)
        assertEquals(setOf("C.PRE_EXISTING", "C.NEW_COLD"), coldRepo.getCachedFavorites().map { it.id }.toSet())
    }

    @Test
    fun `5 - updateEnrichedStations batches to 1 write, syncOnLogin propagates failure, mergeStationFields recovers booleans`() = runTest(testDispatcher) {
        val spyRemote = SpyFirestoreFavoritesDataSource()
        val userId = "uid_batch_and_errors"

        val stations = (1..5).map { idx ->
            createStation(
                id = "C.BATCH_$idx",
                isPublic = false,
                isFreeParking = false
            )
        }
        val repo = FirestoreFavoritesRepository(
            remoteDataSource = spyRemote,
            localStorage = sessionStorage,
            authService = null,
            ioDispatcher = testDispatcher
        )
        testScheduler.runCurrent()

        stations.forEach { repo.addFavoriteStation(it, userId = userId).getOrThrow() }
        spyRemote.saveAllCalls = 0
        spyRemote.updateFavoriteCalls = 0

        // Enrich all 5 stations (recovering isPublic = true and isFreeParking = true)
        val enriched = stations.map { it.copy(totalAvailablePlugs = 4, totalPlugs = 4, isPublic = true, isFreeParking = true) }
        val enrichResult = repo.updateEnrichedStations(enriched, userId = userId)
        assertTrue(enrichResult.isSuccess)
        assertEquals("updateEnrichedStations must coalesce into 1 saveAllFavorites call", 1, spyRemote.saveAllCalls)
        assertEquals("updateEnrichedStations must not call per-station updateFavorite", 0, spyRemote.updateFavoriteCalls)

        // Verify mergeStationFields recovered isPublic = true and isFreeParking = true from primary
        val updatedFirst = repo.favoritesState.value.first { it.id == "C.BATCH_1" }
        assertTrue(updatedFirst.isPublic)
        assertTrue(updatedFirst.isFreeParking)

        // Verify syncOnLogin propagates Result.failure when saveAllFavorites fails
        spyRemote.failSaveAll = true
        val newLocal = createStation("C.FAIL_TRIGGER")
        repo.addFavoriteStation(newLocal, userId = userId).getOrThrow()
        val failedSync = repo.syncOnLogin(userId, ConflictResolutionStrategy.PREFER_LOCAL)
        assertTrue("syncOnLogin must return Result.failure when saveAllFavorites fails", failedSync.isFailure)
        assertFalse(repo.isSyncing.value)
    }

    @Test
    fun `6 - firestore rules enforce non-anonymous writes, schema keys, 200-entry cap, and int updated_at`() {
        val candidates = listOf(
            File("firestore.rules"),
            File("../firestore.rules")
        )
        val rulesFile = candidates.firstOrNull { it.exists() }
        assertNotNull("firestore.rules must exist at repository root", rulesFile)

        val rulesText = rulesFile!!.readText()
        assertTrue(rulesText.contains("request.auth.token.firebase.sign_in_provider != 'anonymous'"))
        assertTrue(rulesText.contains("request.resource.data.keys().hasOnly(['favorites', 'updated_at', 'deleted'])"))
        assertTrue(rulesText.contains("request.resource.data.favorites.size() <= 200"))
        assertTrue(rulesText.contains("request.resource.data.updated_at is int"))
        assertTrue(rulesText.contains("request.resource.data.deleted.size() <= 200"))
    }
}
