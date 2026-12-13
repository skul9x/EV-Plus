# Phase 03: Multi-User Favorites Isolation, Firestore Sync & Security Rules

Status: ✅ Completed  
Dependencies: Phase 02

## Objective
Resolve `F-05`, `F-07`, and `F-09`: prevent cross-user favorite station leaks across account switches, ensure every Firestore write failure is surfaced/handled cleanly, eliminate offline deletion resurrection via deletion tombstones, fix cold-start cache wipes and N-write loops in `FirestoreFavoritesRepository`, tighten `firestore.rules` with schema/size/non-anonymous validation, and integrate Firebase App Check.

## Scope
1. **Multi-User Favorites Isolation (`F-05`)**:
   - Track local favorites cache ownership via `KEY_FAVORITES_OWNER_UID = "evcs_offline_favorites_owner_uid"` in `FirestoreFavoritesRepository`.
   - In `syncOnLogin(userId)`: if `cachedOwnerUid != null && cachedOwnerUid != userId`, wipe the previous user's local cache and tombstones before running the 4-branch sync matrix; only merge guest/unowned (`cachedOwnerUid == null`) local favorites into the newly signed-in user; record `cachedOwnerUid = userId`.
   - Add `clearForSignOut()` in `FirestoreFavoritesRepository` (synchronized under `stateMutex`) and invoke it from `FavoritesViewModel.logout()` + `EvcsRepository.clearOfflineCache()`.
   - Update `MainActivity.kt` Profile Header `onSignOutClick` (`L374-L380`) to call `viewModel.logout(act)` instead of calling `authService?.signOut(act)` directly.
2. **Firestore Sync Integrity, Tombstones & Batching (`F-07`)**:
   - Inspect `Result.isFailure` on all 7 `remoteDataSource.*` call sites in `FirestoreFavoritesRepository` (`syncOnLogin` branches 2/3/4, `addFavoriteStation`, `removeFavoriteStation`, `updateEnrichedStations`) — propagate failures when sync fails and track `hasPendingSync` / `pendingDeletes`.
   - Persist deletion tombstones (`KEY_DELETED_FAVORITE_TOMBSTONES`, `Map<String, Long>` mapping `stationId -> deletedAtEpochSec`) in `removeFavoriteStation()`, upload/reconcile `deleted` map in Firestore, and suppress resurrecting stations in `MERGE` when `tombstoneDeletedAt >= cloudStation.addedAt` (removing tombstones older than 30 days or once confirmed deleted in cloud).
   - In `addFavoriteStation()` and `removeFavoriteStation()`, hydrate `_favoritesState.value.ifEmpty { getCachedFavorites() }` inside `stateMutex` so immediate cold-start mutations never wipe prior cached stations.
   - Coalesce `updateEnrichedStations()` into a single `remoteDataSource.saveAllFavorites(...)` write instead of N sequential per-station `updateFavorite()` calls inside `stateMutex`.
   - Fix `mergeStationFields()` (`FirestoreFavoritesRepository.kt:512-513`) to prefer `pNorm.isPublic` / `pNorm.isFreeParking` instead of `pNorm && sNorm`.
   - Fix `EvcsRepository.updateFavoriteStationPhotos()` (`EvcsRepository.kt:1074-1095`) to read `favoritesState.value` and delegate persistence exclusively to `firestoreFavoritesRepository.updateEnrichedStations()` when Firestore repo is present.
3. **Firestore Security Rules & App Check (`F-09`)**:
   - Update `firestore.rules` to forbid anonymous writes (`request.auth.token.firebase.sign_in_provider != 'anonymous'`), enforce strict top-level keys (`favorites`, `updated_at`, optional `deleted`), bound `favorites.size() <= 200` and `deleted.size() <= 200`, and validate `updated_at is int`.
   - Add `com.google.firebase:firebase-appcheck-playintegrity` (and `firebase-appcheck-debug` for debug builds) to `app/build.gradle.kts` and initialize `FirebaseAppCheck` safely in `EvPlusApplication.onCreate()` (wrapped in `runCatching` so missing FirebaseApp in JVM/robolectric tests never crashes).
4. **Comprehensive Verification Test**:
   - Create `app/src/test/java/com/evcs/favorites/data/repository/FavoritesMultiUserIsolationAndSyncTest.kt`.

## Requirements
### Functional
- [x] Signing out User A and signing in as User B never leaks or merges User A's stations into User B's local cache or Cloud Firestore document.
- [x] Signing in from Guest mode (unowned local favorites `ownerUid == null`) still merges guest favorites into the authenticated account cleanly.
- [x] Deleting a favorite offline records a tombstone; reconnecting and running `syncOnLogin(MERGE)` deletes it from cloud rather than resurrecting it.
- [x] Calling `addFavoriteStation()` or `removeFavoriteStation()` before `init` finishes loading disk cache preserves all previously cached favorites.
- [x] `updateEnrichedStations()` performs at most **1** remote Firestore write (`saveAllFavorites`) regardless of how many stations were enriched.
- [x] `FirestoreFavoritesRepository` checks `Result` on every `remoteDataSource` write and propagates/records failures instead of silently ignoring them.
- [x] `firestore.rules` blocks anonymous writes, unauthenticated access, unknown top-level fields, and maps exceeding 200 entries.

### Non-Functional
- [x] **Local-First UX Preserved:** `addFavoriteStation` and `removeFavoriteStation` still update `_favoritesState` and local cache immediately (`0ms`) while tracking pending cloud sync if offline/remote fails.
- [x] **Backward Compatibility:** Existing Firestore documents without a `deleted` field continue to parse cleanly in `parseFirestoreFavoritesDocument()`.

## How to Implement
1. **Update `FirestoreFavoritesDataSource.kt`**:
   - Extend `saveAllFavorites(userId, favoritesMap, updatedAt, deletedMap = emptyMap())` (keeping default parameter for existing callers) to include `"deleted" to deletedMap` when non-empty (or always persist `"deleted"` cleanly).
   - Add `parseDeletedTombstones(documentData: Map<String, Any>?): Map<String, Long>` extracting `"deleted"` map timestamps normalized via `normalizeTimestampSeconds`.
2. **Update `FirestoreFavoritesRepository.kt`**:
   - Add constants `KEY_FAVORITES_OWNER_UID = "evcs_offline_favorites_owner_uid"` and `KEY_DELETED_FAVORITE_TOMBSTONES = "evcs_deleted_favorite_tombstones"`.
   - Add `suspend fun clearForSignOut()` acquiring `stateMutex.withLock` to clear `_favoritesState`, `_favoriteIdsState`, `KEY_OFFLINE_FAVORITES`, `KEY_FAVORITES_OWNER_UID`, and `KEY_DELETED_FAVORITE_TOMBSTONES`.
   - In `syncOnLogin(userId, strategy)`:
     - Check `val cachedOwner = localStorage?.getString(KEY_FAVORITES_OWNER_UID)`. If `!cachedOwner.isNullOrBlank() && cachedOwner != userId`, wipe local favorites + tombstones (`_favoritesState.value = emptyList()`, `localStorage.remove(...)`) so User A's data cannot cross into User B.
     - Load `val localTombstones = loadDeletedTombstones()`.
     - Merge local + cloud tombstones (`mergedTombstones`), filter out any `cloudFavorites` or `localFavorites` station whose `id` has a tombstone with `deletedAt >= station.addedAt`, and write `mergedTombstones` when pushing to cloud.
     - Check `val writeResult = remoteDataSource.saveAllFavorites(...)`; if `writeResult.isFailure`, return `Result.failure(writeResult.exceptionOrNull()!!)` and keep `_isSyncing.value = false`.
     - On successful sync, persist `localStorage?.putString(KEY_FAVORITES_OWNER_UID, userId)`.
   - In `addFavoriteStation()` & `removeFavoriteStation()`:
     - Always initialize `val current = _favoritesState.value.ifEmpty { getCachedFavorites() }.toMutableList()`.
     - On `addFavoriteStation`: remove `station.id` from `deletedTombstones`; on `removeFavoriteStation`: record `deletedTombstones[stationId] = now`.
     - Capture `val remoteResult = remoteDataSource.updateFavorite(...)` / `deleteFavorite(...)` and return `Result.success(Unit)` only when online write succeeds or track dirty flag + return `Result.success(Unit)` for offline local-first *or* surface error cleanly as designed (specifically: if `remoteResult.isFailure`, record `KEY_PENDING_CLOUD_SYNC = true` so next `syncOnLogin`/refresh reconciles it, and ensure `syncOnLogin` checks `writeResult.isFailure` and returns `Result.failure`).
   - In `updateEnrichedStations()`:
     - Replace the `for (st in current)` `updateFavorite()` loop with a single `remoteDataSource.saveAllFavorites(targetUserId, fullMap, now, loadDeletedTombstones())` call and inspect its `Result`.
   - In `mergeStationFields()`:
     - Change `isPublic = pNorm.isPublic` and `isFreeParking = pNorm.isFreeParking` (preferring latest primary state rather than irreversible `&&`).
3. **Wire Sign-Out Cleanup (`FavoritesViewModel.kt`, `EvcsRepository.kt`, `MainActivity.kt`)**:
   - In `EvcsRepository.updateFavoriteStationPhotos()`: read `favoritesState.value.ifEmpty { getCachedFavorites() }` and when `firestoreFavoritesRepository != null`, update via `firestoreFavoritesRepository.updateEnrichedStations(listOf(updatedStation))` without redundant out-of-mutex `saveCachedFavorites` overwrite.
   - In `FavoritesViewModel.logout(activityContext)`: call `repository.clearOfflineCache()` and `repository.firestoreFavoritesRepository?.clearForSignOut()` inside a `viewModelScope.launch` (cancelling active load/enrichment jobs first).
   - In `MainActivity.kt:374-380`: change `onSignOutClick` to invoke `viewModel.logout(act)`.
4. **Tighten `firestore.rules` & Add App Check (`EvPlusApplication.kt`, `app/build.gradle.kts`)**:
   - Update `firestore.rules`:
     ```javascript
     rules_version = '2';
     service cloud.firestore {
       match /databases/{database}/documents {
         match /users/{userId}/userdata/favorites {
           allow read: if request.auth != null && request.auth.uid == userId;
           allow write: if request.auth != null
             && request.auth.uid == userId
             && request.auth.token.firebase.sign_in_provider != 'anonymous'
             && request.resource.data.keys().hasOnly(['favorites', 'updated_at', 'deleted'])
             && request.resource.data.favorites is map
             && request.resource.data.favorites.size() <= 200
             && request.resource.data.updated_at is int
             && (!('deleted' in request.resource.data) || (request.resource.data.deleted is map && request.resource.data.deleted.size() <= 200));
         }
       }
     }
     ```
   - Add `firebase-appcheck-playintegrity` (and `debugImplementation("com.google.firebase:firebase-appcheck-debug")`) under `firebase-bom:33.10.0` and initialize `FirebaseAppCheck` safely inside `EvPlusApplication.onCreate()` using `runCatching`.

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/data/repository/FirestoreFavoritesDataSource.kt` — Support optional `deleted` tombstones map in `saveAllFavorites` and `parseDeletedTombstones()`.
- `app/src/main/java/com/evcs/favorites/data/repository/FirestoreFavoritesRepository.kt` — Owner UID tracking, `clearForSignOut()`, tombstones, cold-start hydration, batched `updateEnrichedStations()`, `Result.isFailure` checks, boolean merge fix.
- `app/src/main/java/com/evcs/favorites/data/repository/EvcsRepository.kt` — Fix `updateFavoriteStationPhotos()` to read `favoritesState.value` and avoid out-of-mutex cache writes.
- `app/src/main/java/com/evcs/favorites/ui/viewmodel/FavoritesViewModel.kt` — Clear local favorites/tombstones in `logout()`.
- `app/src/main/java/com/evcs/favorites/MainActivity.kt` — Route `onSignOutClick` through `viewModel.logout(act)`.
- `firestore.rules` — Block anonymous writes, enforce schema keys and `size() <= 200`.
- `app/build.gradle.kts` & `app/src/main/java/com/evcs/favorites/EvPlusApplication.kt` — Add and safely initialize Firebase App Check.
- `app/src/test/java/com/evcs/favorites/data/repository/FavoritesMultiUserIsolationAndSyncTest.kt` — Single comprehensive test file.

## Dependencies
- Phase 02 (depends on clean storage abstraction).

## Constraints
- Preserve Zero-Login Local-First behavior: Guest users (not signed in or anonymous) must still be able to add/remove/view favorites locally on-device; only Cloud Firestore sync is restricted for non-anonymous authenticated accounts.
- `EvPlusApplication.onCreate()` App Check initialization must never crash if `google-services.json` is missing or in unit test runners.

## Acceptance Criteria
- [x] User A -> logout -> User B login leaves 0 stations from User A in User B's Firestore document or local state.
- [x] Guest -> Google login still merges guest stations (`ownerUid == null`) into the signed-in account.
- [x] Offline delete + online `syncOnLogin(MERGE)` does not resurrect the deleted station.
- [x] Immediate `addFavoriteStation()` on cold start preserves prior disk-cached stations.
- [x] `updateEnrichedStations()` triggers only 1 remote write (`saveAllFavorites`), and `syncOnLogin` propagates `Result.failure` when `saveAllFavorites` fails.
- [x] `FavoritesMultiUserIsolationAndSyncTest` passes 100%.

## Single Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/data/repository/FavoritesMultiUserIsolationAndSyncTest.kt`  
**Verification Scenarios:**
1. User A logs in and caches stations -> `clearForSignOut()` / `FavoritesViewModel.logout()` -> User B logs in -> asserts User B's Firestore document and local state contain zero User A stations.
2. Unauthenticated guest adds station (`ownerUid == null`) -> logs in as User C -> asserts guest station is merged into User C's cloud favorites.
3. User removes a station offline (cloud delete fails or offline) -> tombstone persisted -> reconnects and runs `syncOnLogin(MERGE)` -> asserts deleted station is NOT resurrected and is removed from cloud.
4. Immediate `addFavoriteStation` called before `init` coroutine completes preserves pre-existing disk cache entries.
5. `updateEnrichedStations` on 5 enriched stations invokes `saveAllFavorites` exactly once (0 `updateFavorite` calls); `syncOnLogin` returns `Result.failure` when `saveAllFavorites` fails; `mergeStationFields` recovers `isPublic = true` / `isFreeParking = true`.
6. Parses `firestore.rules` and verifies presence of `sign_in_provider != 'anonymous'`, `keys().hasOnly(...)`, `size() <= 200`, and `updated_at is int`.
7. **Command:** `./gradlew :app:testDebugUnitTest --tests "com.evcs.favorites.data.repository.FavoritesMultiUserIsolationAndSyncTest"`
