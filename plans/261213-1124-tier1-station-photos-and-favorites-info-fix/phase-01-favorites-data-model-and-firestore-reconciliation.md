# Phase 01: Favorites Data Normalization, Lazy Schema Migration & Field-Level Firestore Reconciliation

Status: ✅ Completed
Dependencies: None

## Objective
Normalize station timestamp units and operating metadata across HERE and Firestore layers, introduce lazy client-side schema migration for legacy persisted favorites documents, and replace all-or-nothing cloud conflict selection with field-level reconciliation while preserving Zero-Login / Local-First persistence.

## Scope
1. **HERE Domain Mapping Normalization** (`app/src/main/java/com/evcs/favorites/data/network/here/model/HereEvModels.kt` — `HereModelMapper`):
   - Align `addedAt` emission units with Unix seconds rather than milliseconds.
   - Decouple `summary` from volatile slot-availability strings so operating hours metadata remains coherent when persisted.
2. **Firestore Serialization & Lazy Migration** (`app/src/main/java/com/evcs/favorites/data/repository/FirestoreFavoritesDataSource.kt`):
   - Persist and deserialize `is_public` in `Station.toFirestoreMap` and `parseFirestoreFavoritesDocument`.
   - Normalize legacy millisecond timestamps and legacy volatile `summary` strings lazily upon read without failing or dropping records.
3. **Field-Level Conflict Reconciliation** (`app/src/main/java/com/evcs/favorites/data/repository/FirestoreFavoritesRepository.kt`):
   - Upgrade `syncOnLogin` (`MERGE` strategy) and enriched-station sync to reconcile station fields individually instead of selecting one side's `Station` wholesale, and trigger cloud write-back when merged or migrated metadata improves upon the cloud snapshot.
4. **Comprehensive Test Suite**:
   - Author exactly one comprehensive test file: `app/src/test/java/com/evcs/favorites/data/repository/FavoritesDataReconciliationAndMigrationTest.kt`.

## Requirements
### Functional
- **Timestamp Unit Normalization:** `HereModelMapper.mapStationToDomain` must emit `addedAt` in Unix seconds (matching `FirestoreFavoritesRepository`), never in milliseconds.
- **Lazy Client-Side Schema Migration:** `parseFirestoreFavoritesDocument` (and local-to-cloud reconciliation) must detect legacy millisecond `added_at` values (e.g., values exceeding `10_000_000_000L`) and normalize them to Unix seconds safely without data loss, while defaulting absent `is_public` fields to `true`.
- **Static Availability Summary Decoupling:** `HereModelMapper` must not write volatile availability text (e.g., `"Trống x/y cổng..."`) into `summary`, where downstream Firestore parsing and UI treat it as a working-time fallback; `summary` and `workingTimeDescription` must carry coherent operating-hours metadata (e.g., `"24/7"`). Legacy persisted documents whose `summary` contains volatile slot-count text must degrade cleanly to `"24/7"` when `working_time` is absent.
- **Complete Metadata Persistence:** `Station.toFirestoreMap` must include `"is_public" to isPublic` alongside all existing station fields, and `parseFirestoreFavoritesDocument` must restore `isPublic` accurately.
- **Field-Level Merge Reconciliation (`MERGE` Strategy):** When reconciling a station present in both local cache and Cloud Firestore during `syncOnLogin`, merge fields independently: retain the earliest normalized `addedAt`, prefer non-blank/non-ID `name`, non-blank `address`, non-zero GPS coordinates, non-empty `powers`, `images`, and `connectors`, non-`"Unknown"` `depotStatus`, and non-default operating metadata (`workingTimeDescription`, `isFreeParking`, `isPublic`, `evse`). Write the reconciled union back to Cloud Firestore whenever the merged result introduces richer metadata or normalized legacy fields compared to the remote document.
- **Zero-Login / Local-First Preservation:** Guest (unauthenticated or anonymous) users must continue reading, adding, updating, and removing full-fidelity favorites locally with instantaneous UI responsiveness and zero authentication requirements.

### Non-Functional
- **Backward Compatibility:** Preserve full compatibility with legacy scalar-timestamp Firestore entries (`stationId -> Number`) and existing cached JSON snapshots in `PlainSharedPrefsStorage`.
- **Non-Destructive Cloud Writes:** Partial updates to Firestore must continue using `SetOptions.merge()` / field-path updates rather than destructive document replacement.
- **Pure JVM Testability:** All mapping, migration, and reconciliation logic must execute deterministically on local JVM without Android framework instrumentation.

## Constraints
- Do not modify existing `Station` constructor parameter order or break default values for existing callers.
- Do not change the Firestore document path (`/users/{userId}/userdata/favorites`) or add new Gradle dependencies.
- Do not implement Phase 2 photo upload or storage features.

## Dependencies
- Existing `Station`, `PowerPort`, `HereModelMapper`, `FirestoreFavoritesDataSource`, `FakeFirestoreFavoritesDataSource`, and `FirestoreFavoritesRepository`.

## Acceptance Criteria
- [x] `HereModelMapper.mapStationToDomain` outputs `addedAt` in Unix seconds and non-volatile `summary` metadata.
- [x] `toFirestoreMap` and `parseFirestoreFavoritesDocument` preserve `is_public` accurately and lazily migrate legacy millisecond `added_at` values and stale slot-count `summary` strings without errors.
- [x] `FirestoreFavoritesRepository.syncOnLogin` (`MERGE`) combines partial local and cloud metadata at field granularity without losing `images`, `powers`, `address`, or `name`, and persists enriched/migrated results back to Firestore.
- [x] Legacy scalar-timestamp Firestore entries and unauthenticated Zero-Login local persistence continue functioning seamlessly.
- [x] Single test file `FavoritesDataReconciliationAndMigrationTest.kt` passes 100% on JVM alongside existing repository tests.

## Single Comprehensive Test File
- `app/src/test/java/com/evcs/favorites/data/repository/FavoritesDataReconciliationAndMigrationTest.kt`
  - Verifies: HERE seconds `addedAt` & clean `summary`, `is_public` round-trip serialization, lazy ms-to-seconds migration and stale `summary` cleanup, legacy scalar-timestamp fallback, field-level `MERGE` preserving local address + cloud images/powers without data loss, cloud write-back on enrichment/migration, and Zero-Login local-only persistence.
