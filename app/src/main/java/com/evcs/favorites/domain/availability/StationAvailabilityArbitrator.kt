package com.evcs.favorites.domain.availability

/**
 * Pure-Kotlin arbitrator enforcing deterministic cross-source precedence, timestamp ordering,
 * per-tier mixed-timestamp preservation, validity/error protection, and non-destructive merging.
 */
class StationAvailabilityArbitrator {

    /**
     * Resolves [current] and [incoming] snapshots into the winning [StationAvailabilitySnapshot],
     * or `null` if [incoming] is `INVALID` and [current] is `null`.
     */
    fun resolve(
        current: StationAvailabilitySnapshot?,
        incoming: StationAvailabilitySnapshot,
        freshTieWindowMs: Long = DEFAULT_FRESH_TIE_WINDOW_MS
    ): StationAvailabilitySnapshot? {
        require(freshTieWindowMs >= 0L) { "freshTieWindowMs must be non-negative" }

        // 1. Always reject INVALID incoming payloads.
        if (incoming.validity == AvailabilityValidity.INVALID) {
            return current
        }

        val normalizedIncoming = incoming.normalized()

        // 2. Accept first valid/unverified/cache entry when current is absent.
        if (current == null) {
            return normalizedIncoming
        }

        val normalizedCurrent = current.normalized()

        val currentIsLive = isLiveUsable(normalizedCurrent)
        val incomingIsLive = isLiveUsable(normalizedIncoming)

        // 3. Never let LOCAL_CACHE or UNVERIFIED overwrite VALID or DEGRADED_PARTIAL live snapshots.
        if (!incomingIsLive && currentIsLive) {
            return normalizedCurrent
        }

        // 4. Always allow valid/degraded live snapshots to overwrite LOCAL_CACHE or UNVERIFIED.
        if (incomingIsLive && !currentIsLive) {
            return normalizedIncoming
        }

        // Neither is live-usable (both are LOCAL_CACHE and/or UNVERIFIED).
        if (!incomingIsLive && !currentIsLive) {
            return resolveNonLivePair(normalizedCurrent, normalizedIncoming, freshTieWindowMs)
        }

        // 5. Both are live-usable: perform per-tier arbitration keyed by exact powerWatts.
        val currentByWatts = LinkedHashMap<Long, PowerTierAvailability>(normalizedCurrent.tiers.size)
        for (tier in normalizedCurrent.tiers) {
            currentByWatts[tier.powerWatts] = tier
        }

        val incomingByWatts = LinkedHashMap<Long, PowerTierAvailability>(normalizedIncoming.tiers.size)
        for (tier in normalizedIncoming.tiers) {
            incomingByWatts[tier.powerWatts] = tier
        }

        val canDropOmittedTiers = isCompleteFullStationSource(normalizedIncoming) &&
            isSnapshotStrictlyNewer(normalizedCurrent, normalizedIncoming, freshTieWindowMs)

        val incomingBeatsCurrentSnapshot = compareSnapshotFreshnessAndPriority(
            current = normalizedCurrent,
            incoming = normalizedIncoming,
            freshTieWindowMs = freshTieWindowMs
        ) > 0

        val allWatts = LinkedHashSet<Long>().apply {
            addAll(currentByWatts.keys)
            addAll(incomingByWatts.keys)
        }

        val mergedTiers = ArrayList<PowerTierAvailability>(allWatts.size)
        for (watts in allWatts) {
            val curTier = currentByWatts[watts]
            val incTier = incomingByWatts[watts]
            when {
                curTier != null && incTier != null -> {
                    mergedTiers.add(arbitrateTier(curTier, incTier, freshTieWindowMs))
                }
                incTier != null -> {
                    mergedTiers.add(incTier)
                }
                curTier != null -> {
                    // Preserve omitted valid tiers unless incoming is a strictly newer complete full-station source.
                    if (!canDropOmittedTiers) {
                        mergedTiers.add(curTier)
                    }
                }
            }
        }

        mergedTiers.sortByDescending { it.powerWatts }

        // Edge case: neither snapshot carries tiers (e.g., station-level depot maintenance/out-of-service update).
        if (mergedTiers.isEmpty()) {
            return if (incomingBeatsCurrentSnapshot) normalizedIncoming else normalizedCurrent
        }

        val resolvedDepotStatus = resolveDepotStatus(
            current = normalizedCurrent,
            incoming = normalizedIncoming,
            mergedTiers = mergedTiers,
            incomingBeatsCurrentSnapshot = incomingBeatsCurrentSnapshot
        )

        val resolvedSource = resolveSnapshotSource(
            current = normalizedCurrent,
            incoming = normalizedIncoming,
            mergedTiers = mergedTiers,
            incomingBeatsCurrentSnapshot = incomingBeatsCurrentSnapshot
        )

        val resolvedValidity = resolveSnapshotValidity(
            current = normalizedCurrent,
            incoming = normalizedIncoming,
            mergedTiers = mergedTiers,
            canDropOmittedTiers = canDropOmittedTiers
        )

        val resolvedServerTimestampMs = mergedTiers
            .filter { it.hasVerifiedTelemetry && it.totalCount > 0 }
            .mapNotNull { it.sourceTimestampMs }
            .maxOrNull()
            ?: if (incomingBeatsCurrentSnapshot) {
                normalizedIncoming.serverTimestampMs ?: normalizedCurrent.serverTimestampMs
            } else {
                normalizedCurrent.serverTimestampMs ?: normalizedIncoming.serverTimestampMs
            }

        val resolvedFetchedAtMs = maxOf(
            mergedTiers.maxOfOrNull { it.fetchedAtMs } ?: 0L,
            maxOf(normalizedCurrent.fetchedAtMs, normalizedIncoming.fetchedAtMs)
        )

        val resolvedUnallocatedMaint = if (incomingBeatsCurrentSnapshot) {
            normalizedIncoming.unallocatedMaintenanceCount
        } else {
            normalizedCurrent.unallocatedMaintenanceCount
        }

        val resolvedHasDcOnlyScope = when {
            mergedTiers.any { it.powerClass == PowerClass.AC } -> false
            !normalizedCurrent.hasDcOnlyScope || !normalizedIncoming.hasDcOnlyScope -> false
            else -> true
        }

        val resolvedDisplayId = if (incomingBeatsCurrentSnapshot && normalizedIncoming.displayStationId.isNotBlank()) {
            normalizedIncoming.displayStationId
        } else {
            normalizedCurrent.displayStationId.ifBlank { normalizedIncoming.displayStationId }
        }

        val resolvedNotice = if (incomingBeatsCurrentSnapshot) {
            normalizedIncoming.rawNotice ?: normalizedCurrent.rawNotice
        } else {
            normalizedCurrent.rawNotice ?: normalizedIncoming.rawNotice
        }

        val result = StationAvailabilitySnapshot.create(
            canonicalId = normalizedCurrent.canonicalId,
            displayStationId = resolvedDisplayId,
            source = resolvedSource,
            validity = resolvedValidity,
            depotStatus = resolvedDepotStatus,
            tiers = mergedTiers,
            unallocatedMaintenanceCount = resolvedUnallocatedMaint,
            serverTimestampMs = resolvedServerTimestampMs,
            fetchedAtMs = resolvedFetchedAtMs,
            hasDcOnlyScope = resolvedHasDcOnlyScope,
            rawNotice = resolvedNotice
        )

        // Preserve exact reference when incoming did not change anything meaningful (avoids spurious emissions).
        return if (result == normalizedCurrent) normalizedCurrent else result
    }

    private fun resolveNonLivePair(
        current: StationAvailabilitySnapshot,
        incoming: StationAvailabilitySnapshot,
        freshTieWindowMs: Long
    ): StationAvailabilitySnapshot {
        // Prefer non-cache UNVERIFIED over LOCAL_CACHE.
        if (current.source.isLiveSource && !incoming.source.isLiveSource) return current
        if (incoming.source.isLiveSource && !current.source.isLiveSource) return incoming

        if (incoming.validity.rank != current.validity.rank) {
            return if (incoming.validity.rank > current.validity.rank) incoming else current
        }

        val comparison = compareSnapshotFreshnessAndPriority(current, incoming, freshTieWindowMs)
        return if (comparison > 0) incoming else current
    }

    private fun arbitrateTier(
        current: PowerTierAvailability,
        incoming: PowerTierAvailability,
        freshTieWindowMs: Long
    ): PowerTierAvailability {
        // Validity guards
        if (incoming.validity == AvailabilityValidity.INVALID) return current
        if (incoming.validity == AvailabilityValidity.UNVERIFIED && current.validity != AvailabilityValidity.UNVERIFIED) {
            return current
        }
        if (current.validity == AvailabilityValidity.UNVERIFIED && incoming.validity != AvailabilityValidity.UNVERIFIED) {
            return incoming
        }

        // Never let unverified busy-only fallback overwrite verified free-plug telemetry.
        if (incoming.source == AvailabilitySource.EVCS_CHARGING_KW_FALLBACK &&
            !incoming.hasVerifiedTelemetry &&
            current.hasVerifiedTelemetry &&
            current.source != AvailabilitySource.EVCS_CHARGING_KW_FALLBACK
        ) {
            return current
        }
        if (current.source == AvailabilitySource.EVCS_CHARGING_KW_FALLBACK &&
            !current.hasVerifiedTelemetry &&
            incoming.hasVerifiedTelemetry &&
            incoming.source != AvailabilitySource.EVCS_CHARGING_KW_FALLBACK
        ) {
            return incoming
        }

        // When both tiers carry server timestamps: strictly newer wins; ties break by validity -> sourceRank.
        val curTs = current.sourceTimestampMs
        val incTs = incoming.sourceTimestampMs
        if (curTs != null && incTs != null) {
            return when {
                incTs > curTs -> incoming
                incTs < curTs -> current
                incoming.validity.rank != current.validity.rank -> {
                    if (incoming.validity.rank > current.validity.rank) incoming else current
                }
                incoming.source.priorityRank != current.source.priorityRank -> {
                    if (incoming.source.priorityRank > current.source.priorityRank) incoming else current
                }
                incoming.fetchedAtMs > current.fetchedAtMs -> incoming
                else -> current
            }
        }

        // When one or both lack sourceTimestampMs: compare fetchedAtMs only outside freshTieWindowMs.
        val fetchDiff = incoming.fetchedAtMs - current.fetchedAtMs
        return when {
            fetchDiff > freshTieWindowMs -> incoming
            fetchDiff < -freshTieWindowMs -> current
            incoming.validity.rank != current.validity.rank -> {
                if (incoming.validity.rank > current.validity.rank) incoming else current
            }
            incoming.source.priorityRank != current.source.priorityRank -> {
                if (incoming.source.priorityRank > current.source.priorityRank) incoming else current
            }
            incoming.fetchedAtMs > current.fetchedAtMs -> incoming
            else -> current
        }
    }

    private fun isLiveUsable(snapshot: StationAvailabilitySnapshot): Boolean {
        return snapshot.source.isLiveSource && snapshot.validity.isLiveUsable
    }

    private fun isCompleteFullStationSource(snapshot: StationAvailabilitySnapshot): Boolean {
        return (snapshot.source == AvailabilitySource.EVCS_CHARGING_PORTS_HTML ||
            snapshot.source == AvailabilitySource.EVCS_SEARCH) &&
            !snapshot.hasDcOnlyScope &&
            snapshot.validity == AvailabilityValidity.VALID
    }

    private fun isSnapshotStrictlyNewer(
        current: StationAvailabilitySnapshot,
        incoming: StationAvailabilitySnapshot,
        freshTieWindowMs: Long
    ): Boolean {
        val curTs = current.serverTimestampMs
        val incTs = incoming.serverTimestampMs
        return if (curTs != null && incTs != null) {
            incTs > curTs
        } else {
            (incoming.fetchedAtMs - current.fetchedAtMs) > freshTieWindowMs
        }
    }

    /**
     * Returns > 0 if [incoming] wins, < 0 if [current] wins, or 0 on exact tie.
     */
    private fun compareSnapshotFreshnessAndPriority(
        current: StationAvailabilitySnapshot,
        incoming: StationAvailabilitySnapshot,
        freshTieWindowMs: Long
    ): Int {
        val curTs = current.serverTimestampMs
        val incTs = incoming.serverTimestampMs
        if (curTs != null && incTs != null) {
            if (incTs != curTs) return incTs.compareTo(curTs)
        } else {
            val fetchDiff = incoming.fetchedAtMs - current.fetchedAtMs
            if (fetchDiff > freshTieWindowMs) return 1
            if (fetchDiff < -freshTieWindowMs) return -1
        }
        if (incoming.validity.rank != current.validity.rank) {
            return incoming.validity.rank.compareTo(current.validity.rank)
        }
        if (incoming.source.priorityRank != current.source.priorityRank) {
            return incoming.source.priorityRank.compareTo(current.source.priorityRank)
        }
        return incoming.fetchedAtMs.compareTo(current.fetchedAtMs)
    }

    private fun resolveDepotStatus(
        current: StationAvailabilitySnapshot,
        incoming: StationAvailabilitySnapshot,
        mergedTiers: List<PowerTierAvailability>,
        incomingBeatsCurrentSnapshot: Boolean
    ): DepotAvailabilityStatus {
        val winner = if (incomingBeatsCurrentSnapshot) incoming else current
        val loser = if (incomingBeatsCurrentSnapshot) current else incoming

        if (winner.depotStatus.blocksAvailability) {
            return winner.depotStatus
        }

        val verified = mergedTiers.filter { it.hasVerifiedTelemetry && it.totalCount > 0 }
        if (verified.isEmpty()) {
            return when {
                loser.depotStatus.blocksAvailability -> loser.depotStatus
                else -> winner.depotStatus
            }
        }

        val anyAvailable = verified.any { it.availableCount > 0 }
        if (anyAvailable) {
            return DepotAvailabilityStatus.AVAILABLE
        }

        val allMaintenance = verified.all { it.maintenanceCount >= it.totalCount }
        if (allMaintenance) {
            return DepotAvailabilityStatus.MAINTENANCE
        }

        val allOutOfService = verified.all { it.outOfServiceCount >= it.totalCount }
        if (allOutOfService) {
            return DepotAvailabilityStatus.OUT_OF_SERVICE
        }

        val anyBusyOrPending = verified.any { it.busyOrPendingCount > 0 }
        if (anyBusyOrPending) {
            return DepotAvailabilityStatus.OCCUPIED
        }

        return if (winner.depotStatus == DepotAvailabilityStatus.AVAILABLE) {
            DepotAvailabilityStatus.OCCUPIED
        } else {
            winner.depotStatus
        }
    }

    private fun resolveSnapshotSource(
        current: StationAvailabilitySnapshot,
        incoming: StationAvailabilitySnapshot,
        mergedTiers: List<PowerTierAvailability>,
        incomingBeatsCurrentSnapshot: Boolean
    ): AvailabilitySource {
        val verified = mergedTiers.filter { it.hasVerifiedTelemetry && it.totalCount > 0 }
        val pool = if (verified.isNotEmpty()) verified else mergedTiers
        if (pool.isEmpty()) {
            return if (incomingBeatsCurrentSnapshot) incoming.source else current.source
        }
        val bestTier = pool.maxWithOrNull(
            compareBy<PowerTierAvailability>(
                { it.validity.rank },
                { it.source.priorityRank },
                { it.sourceTimestampMs ?: Long.MIN_VALUE },
                { it.fetchedAtMs }
            )
        )
        return bestTier?.source ?: if (incomingBeatsCurrentSnapshot) incoming.source else current.source
    }

    private fun resolveSnapshotValidity(
        current: StationAvailabilitySnapshot,
        incoming: StationAvailabilitySnapshot,
        mergedTiers: List<PowerTierAvailability>,
        canDropOmittedTiers: Boolean
    ): AvailabilityValidity {
        if (mergedTiers.isEmpty()) {
            return if (canDropOmittedTiers) incoming.validity else current.validity
        }
        val hasValid = mergedTiers.any { it.validity == AvailabilityValidity.VALID }
        val hasDegraded = mergedTiers.any { it.validity == AvailabilityValidity.DEGRADED_PARTIAL }
        val hasUnverified = mergedTiers.any { it.validity == AvailabilityValidity.UNVERIFIED }
        return when {
            hasValid && !hasDegraded && !hasUnverified -> AvailabilityValidity.VALID
            hasValid || hasDegraded -> AvailabilityValidity.DEGRADED_PARTIAL
            else -> AvailabilityValidity.UNVERIFIED
        }
    }

    companion object {
        const val DEFAULT_FRESH_TIE_WINDOW_MS = 15_000L
    }
}
