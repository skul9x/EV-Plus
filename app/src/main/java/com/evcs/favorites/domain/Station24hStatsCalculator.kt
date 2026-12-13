package com.evcs.favorites.domain

import kotlin.math.roundToInt

/**
 * 24-hour historical usage statistics calculator matching EVCS production logic (detail.26082102.js).
 */
object Station24hStatsCalculator {

    private const val VIETNAM_OFFSET_MS = 25_200_000L // UTC+7 (+7 hours in ms)
    private const val HOUR_MS = 3_600_000L
    private const val DAY_MS = 86_400_000L

    private const val VIETNAM_OFFSET_HOURS = 7L

    private class HourAccumulator {
        var sum: Long = 0L
        var cnt: Int = 0
        var max: Int = 0
        var hasData: Boolean = false

        fun add(sumDelta: Long, countDelta: Int, maxValue: Int) {
            hasData = true
            sum += sumDelta
            cnt += countDelta
            if (maxValue > max) max = maxValue
        }

        val avg: Double
            get() = if (cnt > 0) sum.toDouble() / cnt else 0.0
    }

    /**
     * Calculates 24h usage statistics from either compact hourly buckets or legacy raw points.
     */
    fun calculate(history: Station24hHistoryData, totalPorts: Int): Station24hStats {
        return when (history) {
            is Station24hHistoryData.RawPoints -> calculate(history.points, totalPorts)
            is Station24hHistoryData.CompactBuckets -> calculateFromBuckets(history.buckets, totalPorts)
        }
    }

    /**
     * Calculates 24h usage statistics (Peak, Average, Peak Rush Hour, Fill Rate) from time-series points.
     *
     * @param points List of (timestamp, vehicleCount) pairs.
     * @param totalPorts Total available charging plugs for this station.
     */
    fun calculate(points: List<Pair<Long, Int>>, totalPorts: Int): Station24hStats {
        val peakUsage = points.maxOfOrNull { it.second } ?: 0
        val rawAvg = if (points.isNotEmpty()) points.map { it.second }.average() else 0.0
        val peakHour = calculatePeakHour(points)
        return buildStats(peakUsage, rawAvg, peakHour, totalPorts)
    }

    private fun calculateFromBuckets(buckets: List<HourlyHistoryBucket>, totalPorts: Int): Station24hStats {
        val activeBuckets = buckets.filter { it.count > 0 }
        if (activeBuckets.isEmpty()) {
            return Station24hStats(peakUsage = 0, avgUsage = 0, peakHour = "-", fillRate = 0)
        }

        val peakUsage = activeBuckets.maxOf { it.max }
        val totalSum = activeBuckets.sumOf { it.sum }
        val totalCount = activeBuckets.sumOf { it.count.toLong() }
        val rawAvg = totalSum.toDouble() / totalCount.toDouble()

        val acc = Array(24) { HourAccumulator() }
        for (bucket in activeBuckets) {
            val h = (((bucket.epochHour + VIETNAM_OFFSET_HOURS) % 24L + 24L) % 24L).toInt()
            acc[h].add(bucket.sum, bucket.count, bucket.max)
        }

        return buildStats(peakUsage, rawAvg, selectPeakHour(acc), totalPorts)
    }

    private fun buildStats(
        peakUsage: Int,
        rawAvg: Double,
        peakHour: String,
        totalPorts: Int
    ): Station24hStats {
        val avgUsage = if (rawAvg > 0.0 && rawAvg < 1.0) 1 else rawAvg.roundToInt()
        val fillRate = if (totalPorts > 0) {
            ((rawAvg / totalPorts.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        } else {
            0
        }

        return Station24hStats(
            peakUsage = peakUsage,
            avgUsage = avgUsage,
            peakHour = peakHour,
            fillRate = fillRate
        )
    }

    /**
     * Groups points by hour in Vietnam timezone (UTC+7, offset +25,200,000ms):
     * Hour h in 0..23, Day m = (timestamp + 25200000) / 86400000.
     * Each bucket (24 * m + h) tracks sum, cnt, max.
     * Aggregated across hours 0..23: finds hour h with highest peak vehicle count,
     * breaking ties by highest hourly average.
     * Formatted as "$h-${(h + 1) % 24}h" (e.g. "17-18h"), or "-" if sample is empty or all 0.
     */
    private fun calculatePeakHour(points: List<Pair<Long, Int>>): String {
        if (points.isEmpty() || points.all { it.second <= 0 }) {
            return "-"
        }

        class Bucket(var sum: Long = 0L, var cnt: Int = 0, var max: Int = 0)
        val buckets = mutableMapOf<Long, Bucket>()

        for ((rawTs, count) in points) {
            val tsMs = if (rawTs < 100_000_000_000L) rawTs * 1000L else rawTs
            val localMs = tsMs + VIETNAM_OFFSET_MS
            val m = localMs / DAY_MS
            val h = (((localMs / HOUR_MS) % 24 + 24) % 24).toInt()
            val bucketKey = 24L * m + h

            val b = buckets.getOrPut(bucketKey) { Bucket() }
            b.sum += count
            b.cnt += 1
            b.max = maxOf(b.max, count)
        }

        val acc = Array(24) { HourAccumulator() }
        for ((key, bucket) in buckets) {
            val h = (((key % 24L) + 24L) % 24L).toInt()
            acc[h].add(bucket.sum, bucket.cnt, bucket.max)
        }

        return selectPeakHour(acc)
    }

    private fun selectPeakHour(acc: Array<HourAccumulator>): String {
        var bestHour = -1
        var bestMax = -1
        var bestAvg = -1.0

        for (h in 0..23) {
            val a = acc[h]
            if (!a.hasData || a.max <= 0) continue
            if (a.max > bestMax || (a.max == bestMax && a.avg > bestAvg)) {
                bestHour = h
                bestMax = a.max
                bestAvg = a.avg
            }
        }

        if (bestHour == -1) {
            return "-"
        }

        val nextH = (bestHour + 1) % 24
        return "$bestHour-${nextH}h"
    }
}
