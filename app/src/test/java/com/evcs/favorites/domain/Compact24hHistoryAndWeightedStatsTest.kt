package com.evcs.favorites.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Single Comprehensive Verification Test for Phase 01:
 * Dual-Format 24h History Parsing & Weighted Bucket Stats Engine.
 */
class Compact24hHistoryAndWeightedStatsTest {

    // =========================================================================
    // 1. Real C.BNI13294 25-Bucket Capture Payload & End-to-End Stats
    // =========================================================================

    @Test
    fun testRealBni13294Capture_parsesCompactBucketsAndComputesExpectedStats() {
        val bni13294Json = """
            {
              "z": 1797146003909,
              "h": 499183,
              "b": [
                [504, 94, 7, 29],
                [1252, 185, 8, 59],
                [551, 144, 6, 8],
                [145, 103, 4, 21],
                [417, 129, 4, 60],
                [281, 113, 5, 19],
                [342, 99, 5, 6],
                [357, 114, 4, 48],
                [205, 81, 5, 12],
                [376, 101, 5, 19],
                [237, 46, 8, 13],
                [150, 37, 8, 1],
                [26, 17, 3, 2],
                [10, 8, 2, 2],
                [24, 8, 4, 3],
                [127, 38, 4, 14],
                [90, 30, 5, 7],
                [76, 33, 3, 12],
                [243, 62, 6, 3],
                [799, 122, 9, 6],
                [449, 136, 6, 10],
                [94, 68, 4, 1],
                [363, 74, 7, 17],
                [283, 70, 5, 34],
                [314, 48, 8, 12]
              ]
            }
        """.trimIndent()

        val parseResult = StationTelemetryParser.parse24hHistoryData(bni13294Json)
        assertTrue("Real C.BNI13294 payload must parse cleanly", parseResult.isSuccess)

        val history = parseResult.getOrThrow()
        assertTrue("Parsed format must be CompactBuckets", history is Station24hHistoryData.CompactBuckets)
        val compact = history as Station24hHistoryData.CompactBuckets

        assertFalse(compact.isEmpty)
        assertEquals(1797146003909L, compact.serverTimestampMs)
        assertEquals(499183L, compact.startEpochHour)
        assertEquals(25, compact.buckets.size)
        assertEquals(499183L, compact.buckets.first().epochHour)
        assertEquals(499207L, compact.buckets.last().epochHour)
        assertEquals(HourlyHistoryBucket(499183L, 504L, 94, 7, 29), compact.buckets[0])
        assertEquals(HourlyHistoryBucket(499202L, 799L, 122, 9, 6), compact.buckets[19])
        assertEquals(HourlyHistoryBucket(499207L, 314L, 48, 8, 12), compact.buckets[24])

        val stats = Station24hStatsCalculator.calculate(compact, totalPorts = 10)
        assertEquals(9, stats.peakUsage)
        assertEquals(4, stats.avgUsage)
        assertEquals("9-10h", stats.peakHour)
        assertEquals(39, stats.fillRate)
    }

    // =========================================================================
    // 2. Legacy 2D Array Parsing & Stats Parity
    // =========================================================================

    @Test
    fun testLegacy2dArrayParsing_handlesIrregularRowsNegativeClampingEmptyAndBlank() {
        val legacyJson = """
            [
              [1732440000000, 4],
              [1732441800000],
              [],
              [1732443600000, -3],
              [1732445400000, 6, 99]
            ]
        """.trimIndent()

        val result = StationTelemetryParser.parse24hHistoryData(legacyJson)
        assertTrue(result.isSuccess)
        val data = result.getOrThrow()
        assertTrue(data is Station24hHistoryData.RawPoints)
        val raw = data as Station24hHistoryData.RawPoints

        assertFalse(raw.isEmpty)
        assertEquals(
            listOf(
                Pair(1732440000000L, 4),
                Pair(1732443600000L, 0),
                Pair(1732445400000L, 6)
            ),
            raw.points
        )

        val statsFromData = Station24hStatsCalculator.calculate(raw, totalPorts = 10)
        val statsFromLegacy = Station24hStatsCalculator.calculate(raw.points, totalPorts = 10)
        assertEquals(statsFromLegacy, statsFromData)
        assertEquals(statsFromLegacy, Station24hStatsCalculator.calculate(StationTelemetryParser.parse24hHistory(legacyJson).getOrThrow(), 10))

        // Empty array
        val emptyResult = StationTelemetryParser.parse24hHistoryData("[]").getOrThrow()
        assertTrue(emptyResult is Station24hHistoryData.RawPoints)
        assertTrue(emptyResult.isEmpty)

        // Blank string
        val blankResult = StationTelemetryParser.parse24hHistoryData("   \n\t ").getOrThrow()
        assertTrue(blankResult is Station24hHistoryData.RawPoints)
        assertTrue(blankResult.isEmpty)
    }

    // =========================================================================
    // 3. Malformed Compact & Invalid Payloads
    // =========================================================================

    @Test
    fun testMalformedPayloads_returnFailureWithoutUnhandledExceptions() {
        val missingB = """{"z": 1797146003909, "h": 499183}"""
        val missingH = """{"z": 1797146003909, "b": [[10, 2, 5, 0]]}"""
        val nonArrayB = """{"z": 1797146003909, "h": 499183, "b": "invalid"}"""
        val nonArrayBucketItem = """{"z": 1797146003909, "h": 499183, "b": [123]}"""
        val shortBucketItem = """{"z": 1797146003909, "h": 499183, "b": [[10, 2]]}"""
        val nonNumericBucketItem = """{"z": 1797146003909, "h": 499183, "b": [["abc", 2, 3]]}"""
        val primitiveRoot = "42"
        val invalidSyntax = "{ not valid json"

        val invalidInputs = listOf(
            missingB,
            missingH,
            nonArrayB,
            nonArrayBucketItem,
            shortBucketItem,
            nonNumericBucketItem,
            primitiveRoot,
            invalidSyntax
        )

        for (payload in invalidInputs) {
            val res = StationTelemetryParser.parse24hHistoryData(payload)
            assertTrue("Expected Result.failure for payload: $payload", res.isFailure)
        }

        // Verify legacy parser still rejects malformed objects identically
        assertTrue(StationTelemetryParser.parse24hHistory("{ not an array }").isFailure)
    }

    // =========================================================================
    // 4. Optional activeMeta & Negative Clamping
    // =========================================================================

    @Test
    fun testCompactBuckets_3ElementDefaultMetaAndNegativeClamping() {
        val json = """
            {
              "h": 500000,
              "b": [
                [12, 4, 5],
                [-10, -2, -7, -3]
              ]
            }
        """.trimIndent()

        val compact = StationTelemetryParser.parse24hHistoryData(json).getOrThrow() as Station24hHistoryData.CompactBuckets
        assertEquals(0L, compact.serverTimestampMs)
        assertEquals(2, compact.buckets.size)
        assertEquals(HourlyHistoryBucket(500000L, 12L, 4, 5, 0), compact.buckets[0])
        assertEquals(HourlyHistoryBucket(500001L, 0L, 0, 0, 0), compact.buckets[1])
    }

    // =========================================================================
    // 5. Sample-Weighted Average Proof (Anti-Simpson's Paradox)
    // =========================================================================

    @Test
    fun testWeightedAverage_preventsSimpsonsParadoxOverUnweightedHourlyMeans() {
        // Bucket 0: [0, 1, 0, 0] -> hourly avg = 0.0 (only 1 sample)
        // Bucket 1: [400, 100, 5, 0] -> hourly avg = 4.0 (100 samples)
        // Unweighted mean-of-means would be (0 + 4) / 2 = 2.
        // Sample-weighted mean = 400 / 101 = 3.9603... -> roundToInt() = 4.
        val history = Station24hHistoryData.CompactBuckets(
            serverTimestampMs = 1797146000000L,
            startEpochHour = 499180L,
            buckets = listOf(
                HourlyHistoryBucket(epochHour = 499180L, sum = 0L, count = 1, max = 0, activeMeta = 0),
                HourlyHistoryBucket(epochHour = 499181L, sum = 400L, count = 100, max = 5, activeMeta = 0)
            )
        )

        val stats = Station24hStatsCalculator.calculate(history, totalPorts = 10)
        assertEquals(5, stats.peakUsage)
        assertEquals(4, stats.avgUsage)
        assertEquals(40, stats.fillRate)
    }

    // =========================================================================
    // 6. 25-Bucket Rollover Accumulation, Tie-Breaking & Midnight Wrap
    // =========================================================================

    @Test
    fun test25BucketRollover_mergesSameLocalHourBreaksTiesAndWrapsMidnight() {
        // Choose startEpochHour such that (startEpochHour + 7) % 24 == 23 (23-0h in UTC+7).
        // 499200 % 24 == 0, so startEpochHour = 499192 -> (499192 + 7) = 499199 -> % 24 == 23.
        // b[0] (499192) -> local hour 23
        // b[1] (499193) -> local hour 0
        // b[24] (499216) -> local hour 23 (same local hour as b[0]!)
        val startHour = 499192L
        val buckets = MutableList(25) { idx ->
            HourlyHistoryBucket(epochHour = startHour + idx, sum = 10L, count = 10, max = 1)
        }
        // Hour 0 (b[1]): max = 8, avg = 300 / 100 = 3.0
        buckets[1] = HourlyHistoryBucket(epochHour = startHour + 1, sum = 300L, count = 100, max = 8)
        // Hour 23 split across b[0] and b[24]:
        // b[0]: sum = 20, cnt = 10, max = 5
        // b[24]: sum = 380, cnt = 90, max = 8
        // Merged hour 23: sum = 400, cnt = 100 -> avg = 4.0 > 3.0, max = 8 (ties with hour 0 on max=8!)
        buckets[0] = HourlyHistoryBucket(epochHour = startHour, sum = 20L, count = 10, max = 5)
        buckets[24] = HourlyHistoryBucket(epochHour = startHour + 24, sum = 380L, count = 90, max = 8)

        val history = Station24hHistoryData.CompactBuckets(
            serverTimestampMs = 1797146000000L,
            startEpochHour = startHour,
            buckets = buckets
        )

        val stats = Station24hStatsCalculator.calculate(history, totalPorts = 10)
        assertEquals(8, stats.peakUsage)
        assertEquals("23-0h", stats.peakHour)
    }

    // =========================================================================
    // 7. Boundary Cases: Zero Counts, Sub-1 Average, Zero Ports, FillRate Cap
    // =========================================================================

    @Test
    fun testBoundaryCases_zeroCountsSubOneAvgZeroPortsAndFillRateCap() {
        // Case A: All-zero count buckets -> isEmpty == true, peakHour == "-", fillRate == 0
        val allZeroCount = Station24hHistoryData.CompactBuckets(
            serverTimestampMs = 1000L,
            startEpochHour = 499180L,
            buckets = listOf(
                HourlyHistoryBucket(499180L, sum = 5L, count = 0, max = 3),
                HourlyHistoryBucket(499181L, sum = 0L, count = 0, max = 0)
            )
        )
        assertTrue(allZeroCount.isEmpty)
        val zeroStats = Station24hStatsCalculator.calculate(allZeroCount, totalPorts = 10)
        assertEquals(Station24hStats(peakUsage = 0, avgUsage = 0, peakHour = "-", fillRate = 0), zeroStats)

        // Case B: 0 < rawAvg < 1 clamps avgUsage up to 1
        val subOneHistory = Station24hHistoryData.CompactBuckets(
            serverTimestampMs = 1000L,
            startEpochHour = 499200L,
            buckets = listOf(
                HourlyHistoryBucket(499200L, sum = 1L, count = 10, max = 1)
            )
        )
        val subOneStats = Station24hStatsCalculator.calculate(subOneHistory, totalPorts = 10)
        assertEquals(1, subOneStats.avgUsage)
        assertEquals(1, subOneStats.fillRate) // 0.1 / 10 * 100 = 1.0 -> 1

        // Case C: totalPorts == 0 -> fillRate == 0
        val zeroPortsStats = Station24hStatsCalculator.calculate(subOneHistory, totalPorts = 0)
        assertEquals(0, zeroPortsStats.fillRate)

        // Case D: rawAvg > totalPorts -> fillRate capped at 100
        val overflowHistory = Station24hHistoryData.CompactBuckets(
            serverTimestampMs = 1000L,
            startEpochHour = 499200L,
            buckets = listOf(
                HourlyHistoryBucket(499200L, sum = 500L, count = 50, max = 12)
            )
        )
        val overflowStats = Station24hStatsCalculator.calculate(overflowHistory, totalPorts = 6)
        assertEquals(10, overflowStats.avgUsage)
        assertEquals(100, overflowStats.fillRate)
    }
}
