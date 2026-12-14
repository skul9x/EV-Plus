package com.evcs.favorites.data.routing

import androidx.compose.runtime.Immutable

/**
 * Outcome of attempting a single routing engine during cascade or strict execution.
 */
enum class RoutingAttemptOutcome {
    SUCCESS,
    FAILED,
    SKIPPED_NO_KEY,
    SKIPPED_UNAVAILABLE
}

/**
 * Diagnostic record for a single routing engine attempt.
 */
@Immutable
data class RoutingEngineAttempt(
    val engine: RoutingEngineType,
    val outcome: RoutingAttemptOutcome,
    val latencyMs: Long = 0L,
    val detail: String? = null,
    val usedCustomServer: Boolean = false
)

/**
 * Immutable reactive snapshot of the active routing engine, fallback state, and diagnostics.
 */
@Immutable
sealed interface RoutingLiveStatus {
    data object Idle : RoutingLiveStatus

    data class Calculating(
        val mode: RoutingEngineMode,
        val startedAtMs: Long
    ) : RoutingLiveStatus

    data class Active(
        val mode: RoutingEngineMode,
        val engineUsed: RoutingEngineType,
        val isFallback: Boolean,
        val primaryExpectedEngine: RoutingEngineType?,
        val attempts: List<RoutingEngineAttempt>,
        val latencyMs: Long,
        val updatedAtMs: Long,
        val stationCount: Int,
        val fromCache: Boolean = false,
        val usedCustomOsrm: Boolean = false
    ) : RoutingLiveStatus

    data class Failed(
        val mode: RoutingEngineMode,
        val attempts: List<RoutingEngineAttempt>,
        val latencyMs: Long,
        val updatedAtMs: Long,
        val reason: String
    ) : RoutingLiveStatus
}

/**
 * Result of an on-demand [MultiTierRoutingCoordinator.probeRoutingChain] diagnostic check.
 */
@Immutable
data class RoutingProbeResult(
    val liveStatus: RoutingLiveStatus,
    val attempts: List<RoutingEngineAttempt>,
    val totalLatencyMs: Long
)
