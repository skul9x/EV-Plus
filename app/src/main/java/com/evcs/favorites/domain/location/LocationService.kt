package com.evcs.favorites.domain.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Service managing user GPS location via Google Play Services [FusedLocationProviderClient]
 * with seamless fallback to Android framework [LocationManager] for automotive/car head units.
 *
 * Implements high accuracy positioning for in-car EV navigation, multi-tiered fallback
 * (Fresh GPS -> Fused Cache -> Hardware GNSS/LocationManager), runtime permission checks,
 * and exposes reactive location updates via [StateFlow].
 */
open class LocationService(
    context: Context? = null,
    private val fusedLocationClient: FusedLocationProviderClient? = (context?.applicationContext ?: context)?.let {
        LocationServices.getFusedLocationProviderClient(it)
    },
    private val locationProvider: (suspend () -> Location?)? = null,
    private val locationManager: LocationManager? = (context?.applicationContext ?: context)?.let {
        it.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    },
    private val elapsedNanosProvider: () -> Long = { SystemClock.elapsedRealtimeNanos() },
    private val wallTimeProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val context: Context? = context?.applicationContext ?: context

    private val _locationState = MutableStateFlow<Location?>(null)

    /**
     * Emits current user location updates as a reactive [StateFlow].
     */
    val locationState: StateFlow<Location?> = _locationState.asStateFlow()
    val currentLocation: StateFlow<Location?> = _locationState.asStateFlow()
    val userLocation: StateFlow<Location?> = _locationState.asStateFlow()

    private val locationUpdateLock = Any()
    private val directExecutor = Executor { runnable -> runnable.run() }
    private var locationCallback: LocationCallback? = null
    private var isUpdatingLocation: Boolean = false

    internal var frameworkProvidersFetcher: (() -> List<String>)? = null
    internal var frameworkLocationFetcher: ((String) -> Location?)? = null

    /**
     * Checks whether the app currently holds fine or coarse location runtime permission.
     */
    open fun hasLocationPermission(): Boolean {
        val ctx = context ?: return (locationProvider != null)
        val fineGranted = ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        val coarseGranted = ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        return fineGranted || coarseGranted
    }

    private fun hasFineLocationPermission(): Boolean {
        val ctx = context ?: return true
        return ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Checks whether system-wide Location Services (GPS or Network) are enabled in device settings.
     */
    open fun isLocationEnabled(): Boolean {
        val ctx = context ?: return true
        val lm = locationManager ?: (ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager) ?: return true
        return try {
            LocationManagerCompat.isLocationEnabled(lm)
        } catch (e: Exception) {
            true
        }
    }

    /**
     * Provides latest known coordinates as a (latitude, longitude) Pair,
     * or null if no location is available yet.
     * Can be passed directly to `EvcsRepository.getFavorites(userLat, userLon)`.
     */
    open val latestCoordinates: Pair<Double, Double>?
        get() = _locationState.value?.let { Pair(it.latitude, it.longitude) }

    open val latestLatitude: Double?
        get() = _locationState.value?.latitude

    open val latestLongitude: Double?
        get() = _locationState.value?.longitude

    /**
     * Fetches a single fresh location update using [Priority.PRIORITY_HIGH_ACCURACY]
     * with default 8s timeout.
     */
    open suspend fun getFreshLocation(): Location? = getFreshLocation(timeoutMs = 8_000L)

    /**
     * Fetches a single fresh location update using [Priority.PRIORITY_HIGH_ACCURACY]
     * for automotive EV navigation.
     *
     * Implements a resilient 3-tier fallback strategy:
     * 1. Fresh active GNSS/Fused location via [FusedLocationProviderClient.getCurrentLocation].
     * 2. If fresh location returns null or fails, falls back immediately to [FusedLocationProviderClient.getLastLocation].
     * 3. If Google Play Services is absent, fails, or returns null, falls back to Android framework [LocationManager.getLastKnownLocation].
     *
     * Enforces a configurable timeout (default 8,000ms) to prevent caller freezing.
     *
     * @param timeoutMs Timeout limit in milliseconds (default 8,000ms).
     * @return Fresh or cached [Location], or null if permissions are absent, location is disabled, or acquisition times out.
     */
    @SuppressLint("MissingPermission")
    open suspend fun getFreshLocation(timeoutMs: Long): Location? {
        if (!hasLocationPermission()) {
            return null
        }

        val customProvider = locationProvider
        if (customProvider != null) {
            return withTimeoutOrNull(timeoutMs) {
                val loc = customProvider()
                if (loc != null) {
                    _locationState.value = loc
                }
                loc
            }
        }

        if (!isLocationEnabled()) {
            return null
        }

        val client = fusedLocationClient
        if (client == null) {
            val fwLoc = getLastKnownLocationFromFramework()
            if (fwLoc != null) {
                _locationState.value = fwLoc
            }
            return fwLoc
        }

        val priority = if (hasFineLocationPermission()) {
            Priority.PRIORITY_HIGH_ACCURACY
        } else {
            Priority.PRIORITY_BALANCED_POWER_ACCURACY
        }

        val tier1Loc = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val cancellationTokenSource = CancellationTokenSource()
                val resumed = AtomicBoolean(false)

                fun resumeOnce(location: Location?) {
                    if (resumed.compareAndSet(false, true)) {
                        if (continuation.isActive) {
                            continuation.resume(location)
                        }
                    }
                }

                continuation.invokeOnCancellation {
                    cancellationTokenSource.cancel()
                }

                try {
                    val request = CurrentLocationRequest.Builder()
                        .setPriority(priority)
                        .build()
                    client.getCurrentLocation(request, cancellationTokenSource.token)
                        .addOnSuccessListener(directExecutor) { freshLoc ->
                            resumeOnce(freshLoc?.takeIf { isValidAndFreshLocation(it) })
                        }
                        .addOnFailureListener(directExecutor) {
                            resumeOnce(null)
                        }
                        .addOnCanceledListener(directExecutor) {
                            resumeOnce(null)
                        }
                } catch (e: Exception) {
                    resumeOnce(null)
                }
            }
        }

        if (tier1Loc != null) {
            _locationState.value = tier1Loc
            return tier1Loc
        }

        // Tier 2: Fused lastLocation (bounded by 2000ms) after Tier 1 timeout/failure/null
        val tier2Loc = withTimeoutOrNull(TIER2_LAST_LOCATION_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val resumed = AtomicBoolean(false)
                fun resumeOnce(location: Location?) {
                    if (resumed.compareAndSet(false, true) && continuation.isActive) {
                        continuation.resume(location)
                    }
                }

                try {
                    client.lastLocation
                        .addOnSuccessListener(directExecutor) { lastLoc ->
                            resumeOnce(lastLoc?.takeIf { isValidAndFreshLocation(it) })
                        }
                        .addOnFailureListener(directExecutor) {
                            resumeOnce(null)
                        }
                        .addOnCanceledListener(directExecutor) {
                            resumeOnce(null)
                        }
                } catch (e: Exception) {
                    resumeOnce(null)
                }
            }
        }

        if (tier2Loc != null) {
            _locationState.value = tier2Loc
            return tier2Loc
        }

        // Tier 3: Android framework LocationManager fallback
        val tier3Loc = getLastKnownLocationFromFramework()
        if (tier3Loc != null) {
            _locationState.value = tier3Loc
        }
        return tier3Loc
    }

    internal fun isValidAndFreshLocation(loc: Location): Boolean {
        if (!loc.latitude.isFinite() || !loc.longitude.isFinite()) return false
        if (loc.latitude == 0.0 && loc.longitude == 0.0) return false

        val elapsedNanos = loc.elapsedRealtimeNanos
        if (elapsedNanos > 0L) {
            val ageNanos = elapsedNanosProvider() - elapsedNanos
            return ageNanos <= MAX_LOCATION_AGE_NANOS
        }

        val wallTime = loc.time
        if (wallTime > 0L) {
            val ageMs = wallTimeProvider() - wallTime
            return ageMs <= MAX_LOCATION_AGE_MS
        }

        return true
    }

    private fun effectiveAgeComparisonMs(loc: Location): Long {
        val elapsedNanos = loc.elapsedRealtimeNanos
        if (elapsedNanos > 0L) {
            return elapsedNanos / 1_000_000L
        }
        return loc.time
    }

    private fun isBetterLocation(candidate: Location, currentBest: Location?): Boolean {
        if (currentBest == null) return true
        val timeDeltaMs = effectiveAgeComparisonMs(candidate) - effectiveAgeComparisonMs(currentBest)
        if (timeDeltaMs > LOCATION_RECENCY_TIE_WINDOW_MS) return true
        if (timeDeltaMs < -LOCATION_RECENCY_TIE_WINDOW_MS) return false

        val candidateHasAcc = candidate.hasAccuracy()
        val bestHasAcc = currentBest.hasAccuracy()
        return when {
            candidateHasAcc && bestHasAcc -> {
                if (candidate.accuracy != currentBest.accuracy) {
                    candidate.accuracy < currentBest.accuracy
                } else {
                    timeDeltaMs > 0L
                }
            }
            candidateHasAcc -> true
            bestHasAcc -> false
            else -> timeDeltaMs > 0L
        }
    }

    /**
     * Fallback to Android framework [LocationManager] enabled providers (GPS, Network, Passive).
     * Especially vital for AOSP car head units, Carlinkit TBox, and non-GAS automotive environments.
     */
    @SuppressLint("MissingPermission")
    open fun getLastKnownLocationFromFramework(): Location? {
        val customProviders = frameworkProvidersFetcher
        val customFetcher = frameworkLocationFetcher
        val lm = if (customProviders != null && customFetcher != null) {
            null
        } else {
            val ctx = context ?: return null
            locationManager ?: (ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager) ?: return null
        }
        return try {
            val providers = customProviders?.invoke() ?: lm!!.getProviders(true).orEmpty()
            var bestLocation: Location? = null
            for (provider in providers) {
                val loc = try {
                    customFetcher?.invoke(provider) ?: lm!!.getLastKnownLocation(provider)
                } catch (_: SecurityException) {
                    null
                } catch (_: Exception) {
                    null
                } ?: continue
                if (!isValidAndFreshLocation(loc)) continue
                if (isBetterLocation(loc, bestLocation)) {
                    bestLocation = loc
                }
            }
            bestLocation
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Starts listening for high accuracy periodic location updates for active driving/navigation.
     *
     * @param intervalMs Desired update interval in ms (default 10,000ms for car navigation).
     * @param minUpdateDistanceMeters Minimum distance displacement in meters (default 20m).
     */
    @SuppressLint("MissingPermission")
    fun startLocationUpdates(
        intervalMs: Long = 10_000L,
        minUpdateDistanceMeters: Float = 20f
    ) {
        synchronized(locationUpdateLock) {
            val client = fusedLocationClient ?: return
            if (isUpdatingLocation || !hasLocationPermission()) {
                return
            }

            val priority = if (hasFineLocationPermission()) {
                Priority.PRIORITY_HIGH_ACCURACY
            } else {
                Priority.PRIORITY_BALANCED_POWER_ACCURACY
            }

            val request = LocationRequest.Builder(priority, intervalMs)
                .setMinUpdateDistanceMeters(minUpdateDistanceMeters)
                .setMinUpdateIntervalMillis(intervalMs / 2)
                .build()

            val callback = object : LocationCallback() {
                override fun onLocationResult(result: LocationResult) {
                    result.lastLocation?.let { location ->
                        if (isValidAndFreshLocation(location)) {
                            _locationState.value = location
                        }
                    }
                }
            }

            locationCallback = callback
            isUpdatingLocation = true
            try {
                client.requestLocationUpdates(request, callback, Looper.getMainLooper())
                    .addOnFailureListener {
                        synchronized(locationUpdateLock) {
                            if (locationCallback === callback) {
                                locationCallback = null
                                isUpdatingLocation = false
                            }
                        }
                    }
            } catch (e: Exception) {
                locationCallback = null
                isUpdatingLocation = false
            }
        }
    }

    /**
     * Stops receiving periodic location updates to conserve battery when idle.
     */
    fun stopLocationUpdates() {
        synchronized(locationUpdateLock) {
            locationCallback?.let { callback ->
                try {
                    fusedLocationClient?.removeLocationUpdates(callback)
                } catch (e: Exception) {
                    // Ignore removal failure if client disconnected
                }
                locationCallback = null
            }
            isUpdatingLocation = false
        }
    }

    /**
     * Manually updates the location state (for testing or simulated movement).
     */
    fun setLocation(location: Location?) {
        _locationState.value = location
    }

    companion object {
        const val MAX_LOCATION_AGE_MS = 10L * 60L * 1000L
        const val MAX_LOCATION_AGE_NANOS = MAX_LOCATION_AGE_MS * 1_000_000L
        const val TIER2_LAST_LOCATION_TIMEOUT_MS = 2_000L
        const val LOCATION_RECENCY_TIE_WINDOW_MS = 30_000L
    }
}
