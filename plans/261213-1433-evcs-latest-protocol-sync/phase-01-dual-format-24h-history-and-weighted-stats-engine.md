# Phase 01: Dual-Format 24h History Parsing & Weighted Bucket Stats Engine
Status: ✅ Completed
Dependencies: None

## Objective
Support EVCS's compact hourly-bucketed 24h history payload (`{"z": epochMs, "h": startUtcEpochHour, "b": [[sum, cnt, max, meta], ...]}`) alongside legacy 2D time-series arrays (`[[timestamp, count], ...]`) using a sealed domain model, structural `JsonElement` dispatch (avoiding exception-driven format fallback), and sample-weighted statistical aggregation with UTC+7 25-bucket rollover merging.

## Scope
1. **Sealed History Domain Models (`StationTelemetryModels.kt`)**:
   - Define `HourlyHistoryBucket` representing a single hourly summary bucket (`epochHour`, `sum`, `count`, `max`, `activeMeta`).
   - Define `@Immutable sealed interface Station24hHistoryData` with `CompactBuckets` and `RawPoints` variants plus an `isEmpty` property.
2. **Dual-Format Structural Parser (`StationTelemetryParser.kt`)**:
   - Implement `parse24hHistoryData(jsonString: String): Result<Station24hHistoryData>` inspecting root `JsonElement` (`JsonObject` vs `JsonArray`) without exception-driven fallback.
   - Preserve `parse24hHistory(jsonString: String): Result<List<Pair<Long, Int>>>` with 100% backward compatibility for existing callers and tests.
3. **Sample-Weighted Stats Engine (`Station24hStatsCalculator.kt`)**:
   - Add `calculate(history: Station24hHistoryData, totalPorts: Int): Station24hStats` dispatching exhaustively via `when (history)`.
   - Compute `rawAvg = totalSum.toDouble() / totalCount.toDouble()` (preventing Simpson's paradox from unweighted hourly averages), merge rolling 25 buckets across UTC+7 local hours (`b[0]` and `b[24]` sharing the same hour of day), break peak-hour ties by weighted hourly average, and clamp `fillRate` to `[0, 100]`.
4. **Comprehensive Test Suite**:
   - Create exactly one comprehensive file-based JVM test: `app/src/test/java/com/evcs/favorites/domain/Compact24hHistoryAndWeightedStatsTest.kt`.

## Requirements
### Functional
- [ ] **Compact Bucket Parsing (`{z, h, b}`):** `parse24hHistoryData` decodes valid compact objects with `z` (server timestamp ms), `h` (start UTC epoch hour), and `b` (`List` of 3+ element arrays `[sum, cnt, max, meta?]`), computing `epochHour = startEpochHour + index` for each bucket and defaulting `activeMeta = 0` when the 4th element is omitted.
- [ ] **Legacy 2D Array Parsing (`[[ts, count]]`):** `parse24hHistoryData` decodes legacy 2D arrays into `Station24hHistoryData.RawPoints`, preserving `point.size >= 2` filtering and negative clamping (`maxOf(0, count)`).
- [ ] **Empty & Malformed Input Resilience:** Blank strings return `Result.success(Station24hHistoryData.RawPoints(emptyList()))` (`isEmpty == true`). Malformed JSON, non-object/non-array primitives, objects missing `"b"` or `"h"`, or non-array `"b"` entries return `Result.failure(...)` cleanly without crashing.
- [ ] **Negative Value Clamping:** Negative `sum`, `count`, `max`, or `activeMeta` values in compact buckets are clamped to `0`.
- [ ] **Sample-Weighted Average (Anti-Simpson's Paradox):** `calculate(CompactBuckets, totalPorts)` computes overall `rawAvg` across all buckets with `count > 0` as `sumOf(bucket.sum) / sumOf(bucket.count)`, rounding `0 < rawAvg < 1` up to `1` and otherwise `rawAvg.roundToInt()`, matching legacy raw-point semantics.
- [ ] **25-Bucket UTC+7 Rollover Merging:** When `b` spans 25 hourly buckets, `b[0]` and `b[24]` map to the same Vietnam local hour (`(((epochHour + 7L) % 24L + 24L) % 24L).toInt()`), accumulating `sum += bucket.sum`, `cnt += bucket.count`, and `max = maxOf(max, bucket.max)` before selecting peak rush hour.
- [ ] **Tie-Breaking & Edge Cases:** Peak rush hour selects the hour `0..23` with highest `max`, breaking ties by highest weighted hourly average (`sum.toDouble() / cnt`), formatted as `"$h-${(h + 1) % 24}h"`, or `"-"` when empty or all `max <= 0`. `fillRate` returns `0` when `totalPorts <= 0` and is clamped to `0..100`.
- [ ] **Backward Compatibility:** Existing `parse24hHistory(jsonString)` and `Station24hStatsCalculator.calculate(points, totalPorts)` signatures and behaviors (including rejecting malformed objects like `"{ not an array }"`) remain 100% intact.

### Non-Functional
- [ ] **Pure JVM Execution:** Zero Android framework imports (`android.*`); executes deterministically on local JVM.
- [ ] **No Exception-Driven Control Flow:** `parse24hHistoryData` parses the JSON tree once via `json.parseToJsonElement` and branches on `JsonObject` vs `JsonArray` rather than catching `SerializationException` to switch formats.
- [ ] **Immutability:** All new domain models are annotated `@Immutable` and `@Serializable`.

## How to Implement
1. **Update `app/src/main/java/com/evcs/favorites/domain/StationTelemetryModels.kt`**:
   - Add `HourlyHistoryBucket` and `sealed interface Station24hHistoryData`:
     ```kotlin
     /**
      * Single hourly aggregated telemetry bucket from EVCS compact history (`?f=c`).
      */
     @Immutable
     @Serializable
     data class HourlyHistoryBucket(
         val epochHour: Long,
         val sum: Long,
         val count: Int,
         val max: Int,
         val activeMeta: Int = 0
     )

     /**
      * Unified dual-format representation for EVCS 24-hour station occupancy history.
      */
     @Immutable
     sealed interface Station24hHistoryData {
         val isEmpty: Boolean

         @Immutable
         data class CompactBuckets(
             val serverTimestampMs: Long,
             val startEpochHour: Long,
             val buckets: List<HourlyHistoryBucket>
         ) : Station24hHistoryData {
             override val isEmpty: Boolean
                 get() = buckets.none { it.count > 0 }
         }

         @Immutable
         data class RawPoints(
             val points: List<Pair<Long, Int>>
         ) : Station24hHistoryData {
             override val isEmpty: Boolean
                 get() = points.isEmpty()
         }
     }
     ```

2. **Update `app/src/main/java/com/evcs/favorites/domain/StationTelemetryParser.kt`**:
   - Import `kotlinx.serialization.json.JsonArray`, `kotlinx.serialization.json.JsonObject`, `kotlinx.serialization.json.jsonArray`, `kotlinx.serialization.json.jsonPrimitive`, `kotlinx.serialization.json.longOrNull`.
   - Implement `parse24hHistoryData(jsonString: String): Result<Station24hHistoryData> = runCatching { ... }`:
     - If `jsonString.isBlank()`, return `Station24hHistoryData.RawPoints(emptyList())`.
     - Parse `val root = json.parseToJsonElement(jsonString)`.
     - `is JsonObject`:
       - Require `"h"` primitive `longOrNull` (throw `IllegalArgumentException("Missing start epoch hour 'h'")` if missing).
       - Read `"z"` primitive `longOrNull ?: 0L`.
       - Require `"b"` as `JsonArray` (throw `IllegalArgumentException("Missing bucket array 'b'")` if missing or not an array).
       - Map each element at `index` (`JsonArray` with `size >= 3`, skipping malformed sub-arrays or requiring numeric primitives via `longOrNull` / `intOrNull`):
         - `sum = maxOf(0L, row[0].jsonPrimitive.longOrNull ?: throw IllegalArgumentException(...))`
         - `count = maxOf(0, row[1].jsonPrimitive.longOrNull?.toInt() ?: throw IllegalArgumentException(...))`
         - `max = maxOf(0, row[2].jsonPrimitive.longOrNull?.toInt() ?: throw IllegalArgumentException(...))`
         - `activeMeta = maxOf(0, row.getOrNull(3)?.jsonPrimitive?.longOrNull?.toInt() ?: 0)`
         - Construct `HourlyHistoryBucket(epochHour = startHour + index, sum = sum, count = count, max = max, activeMeta = activeMeta)`.
       - Return `Station24hHistoryData.CompactBuckets(serverTs, startHour, buckets)`.
     - `is JsonArray`:
       - Parse each `JsonArray` item with `size >= 2` into `Pair(ts, maxOf(0, count.toInt()))` and return `Station24hHistoryData.RawPoints(points)`.
     - `else`: throw `IllegalArgumentException("Unsupported 24h history JSON format")`.
   - Keep `fun parse24hHistory(jsonString: String): Result<List<Pair<Long, Int>>>` unchanged in contract so legacy callers and `StationTelemetryParserAndCookieSessionTest` continue passing identically.

3. **Update `app/src/main/java/com/evcs/favorites/domain/Station24hStatsCalculator.kt`**:
   - Add overload `fun calculate(history: Station24hHistoryData, totalPorts: Int): Station24hStats`:
     ```kotlin
     fun calculate(history: Station24hHistoryData, totalPorts: Int): Station24hStats {
         return when (history) {
             is Station24hHistoryData.RawPoints -> calculate(history.points, totalPorts)
             is Station24hHistoryData.CompactBuckets -> calculateFromBuckets(history.buckets, totalPorts)
         }
     }
     ```
   - Implement private `calculateFromBuckets(buckets: List<HourlyHistoryBucket>, totalPorts: Int): Station24hStats`:
     - Filter `val activeBuckets = buckets.filter { it.count > 0 }`.
     - If `activeBuckets.isEmpty()`, return `Station24hStats(peakUsage = 0, avgUsage = 0, peakHour = "-", fillRate = 0)`.
     - Compute `peakUsage = activeBuckets.maxOf { it.max }`.
     - Compute `totalSum = activeBuckets.sumOf { it.sum }` and `totalCount = activeBuckets.sumOf { it.count.toLong() }`.
     - Compute `rawAvg = totalSum.toDouble() / totalCount.toDouble()`.
     - Compute `avgUsage = if (rawAvg > 0.0 && rawAvg < 1.0) 1 else rawAvg.roundToInt()`.
     - Compute `fillRate = if (totalPorts > 0) ((rawAvg / totalPorts.toDouble()) * 100.0).roundToInt().coerceIn(0, 100) else 0`.
     - Allocate `HourAccumulator` array of size 24 (can reuse a shared `HourAccumulator` helper class with `calculatePeakHour` to eliminate duplication!).
     - For each bucket in `activeBuckets`:
       - `val h = (((bucket.epochHour + 7L) % 24L + 24L) % 24L).toInt()`
       - Accumulate `sum += bucket.sum`, `cnt += bucket.count`, `max = maxOf(max, bucket.max)`, `hasData = true`.
     - Select `bestHour` with maximum `max`, breaking ties by highest `avg` (`sum.toDouble() / cnt`), and format `"$bestHour-${(bestHour + 1) % 24}h"` (or `"-"` if `bestMax <= 0`).

## Files to Create/Modify
- `app/src/main/java/com/evcs/favorites/domain/StationTelemetryModels.kt` - Add `HourlyHistoryBucket` and `Station24hHistoryData` sealed hierarchy.
- `app/src/main/java/com/evcs/favorites/domain/StationTelemetryParser.kt` - Add structural `parse24hHistoryData` supporting compact `{z, h, b}` and legacy `[[ts, count]]`.
- `app/src/main/java/com/evcs/favorites/domain/Station24hStatsCalculator.kt` - Add `calculate(Station24hHistoryData, Int)` with sample-weighted averaging and UTC+7 25-bucket merging.
- `app/src/test/java/com/evcs/favorites/domain/Compact24hHistoryAndWeightedStatsTest.kt` - New single comprehensive JVM test suite for Phase 01.

## Dependencies
- None (foundation phase).

## Constraints
- Do not modify existing `parse24hHistory` or `calculate(List<Pair<Long, Int>>, Int)` signatures or observable error/return behavior on invalid inputs.
- Do not share `HourAccumulator` across files; keep it scoped cleanly inside `Station24hStatsCalculator` without duplicating tie-breaking logic between `calculatePeakHour` and `calculateFromBuckets`.
- Do not add Android dependencies or external math/JSON libraries.

## Acceptance Criteria
- [ ] `parse24hHistoryData` successfully parses the captured `C.BNI13294` 25-bucket JSON (`z=1797146003909`, `h=499183`, `b.size=25`), producing `CompactBuckets` with accurate `epochHour` progression (`499183..499207`).
- [ ] `Station24hStatsCalculator.calculate(compactBuckets, totalPorts = 10)` on the `C.BNI13294` capture yields `peakUsage == 9`, `avgUsage == 4` (`rawAvg ≈ 3.94`), `peakHour == "9-10h"`, and `fillRate == 39`.
- [ ] Weighted averaging demonstrably differs from unweighted mean-of-means when sample counts vary wildly across buckets (Simpson's paradox guard).
- [ ] A 25-bucket fixture where `b[0]` and `b[24]` share the same UTC+7 local hour correctly merges their `sum`, `count`, and `max` before picking `peakHour`.
- [ ] Legacy `[[ts, count], ...]` JSON arrays decode into `RawPoints` and compute identical statistics to `calculate(points, totalPorts)`.
- [ ] Existing `StationTelemetryParserAndCookieSessionTest` and `EvcsTelemetryRepositoryAndStatsEngineTest` remain unaffected and compile cleanly.

## Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/domain/Compact24hHistoryAndWeightedStatsTest.kt`
Test cases to include:
1. Real `C.BNI13294` 25-bucket capture payload parsing (`parse24hHistoryData` -> `CompactBuckets`) and end-to-end stats calculation (`peak=9`, `avg=4`, `peakHour="9-10h"`, `fillRate=39` for `totalPorts=10`).
2. Legacy 2D array parsing (`parse24hHistoryData` -> `RawPoints`) including irregular rows (`size < 2`), negative clamping, empty array `[]`, and blank string handling.
3. Malformed compact payloads (missing `"b"`, missing `"h"`, non-array `"b"`, invalid JSON syntax) returning `Result.failure` without unhandled exceptions.
4. Bucket elements with 3 values vs 4 values (`activeMeta` default `0`) and negative values clamped to `0`.
5. Sample-weighted average proof (e.g., low-count night bucket `[0, 1, 0, 0]` vs high-count day bucket `[400, 100, 5, 0]` -> `rawAvg = 400/101 ≈ 3.96 -> 4`, not unweighted `(0 + 4)/2 = 2`).
6. 25-bucket same-hour rollover accumulation (`b[0]` and `b[24]` falling on the same UTC+7 hour, verifying tie-breaking by weighted hourly average and midnight `23-0h` wrap formatting).
7. Boundary cases: all-zero `count` buckets (`isEmpty == true`, `peakHour == "-"`, `fillRate == 0`), `0 < rawAvg < 1` clamping to `1`, `totalPorts == 0` returning `fillRate == 0`, and `fillRate` capped at `100` when `rawAvg > totalPorts`.

---
Next Phase: [phase-02-multi-cdn-photo-support-and-coil-referer-scoping.md](./phase-02-multi-cdn-photo-support-and-coil-referer-scoping.md)
