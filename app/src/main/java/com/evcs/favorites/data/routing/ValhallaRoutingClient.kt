package com.evcs.favorites.data.routing

import com.evcs.favorites.data.logging.DebugLoggingInterceptor
import com.evcs.favorites.data.network.AppOkHttpClientProvider
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Tier 3 HTTP network client for Valhalla `sources_to_targets` matrix routing API.
 * Provides accurate OSM road-network driving distances and durations without API keys.
 */
open class ValhallaRoutingClient(
    private val okHttpClient: OkHttpClient = defaultClient(),
    private val defaultBaseUrl: String = DEFAULT_BASE_URL
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://valhalla1.openstreetmap.de/"
        const val DEFAULT_TIMEOUT_MS = 3500L
        const val HEADER_USER_AGENT = "User-Agent"
        const val USER_AGENT_VALUE = "EVCSFavorites-Android/1.0"

        private fun defaultClient(): OkHttpClient {
            return AppOkHttpClientProvider.getSharedClient().newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .addInterceptor(DebugLoggingInterceptor())
                .build()
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * Computes a 1-to-N driving distance & duration matrix from origin to [destinations]
     * using Valhalla `POST /sources_to_targets`.
     */
    open suspend fun computeMatrix(
        originLat: Double,
        originLng: Double,
        destinations: List<RoutingDestination>,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): Result<Map<String, DrivingMetrics>> = withContext(Dispatchers.IO) {
        if (destinations.isEmpty()) {
            return@withContext Result.success(emptyMap())
        }

        val groupedByCoord: Map<Pair<Double, Double>, List<RoutingDestination>> =
            destinations.groupBy { Pair(it.latitude, it.longitude) }
        val uniqueCoords = groupedByCoord.keys.toList()

        val requestPayload = ValhallaMatrixRequest(
            sources = listOf(ValhallaLocation(lat = originLat, lon = originLng)),
            targets = uniqueCoords.map { ValhallaLocation(lat = it.first, lon = it.second) },
            costing = "auto",
            units = "km"
        )
        val jsonBody = json.encodeToString(requestPayload)

        val endpointUrl = "${defaultBaseUrl.trimEnd('/')}/sources_to_targets"
        val request = Request.Builder()
            .url(endpointUrl)
            .addHeader(HEADER_USER_AGENT, USER_AGENT_VALUE)
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "application/json")
            .post(jsonBody.toRequestBody(jsonMediaType))
            .build()

        val effectiveClient = if (timeoutMs > 0L) {
            okHttpClient.newBuilder()
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
        } else {
            okHttpClient
        }
        val call = effectiveClient.newCall(request)

        try {
            val response = suspendCancellableCoroutine<Response> { continuation ->
                continuation.invokeOnCancellation {
                    call.cancel()
                }
                call.enqueue(object : Callback {
                    override fun onResponse(call: Call, response: Response) {
                        if (continuation.isCancelled) {
                            response.close()
                            return
                        }
                        continuation.resume(response)
                    }

                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isCancelled) return
                        continuation.resumeWithException(e)
                    }
                })
            }

            response.use { resp ->
                val responseBody = resp.body?.string().orEmpty()

                if (!resp.isSuccessful) {
                    return@withContext Result.failure(
                        RoutingApiException(
                            statusCode = resp.code,
                            message = "Valhalla API error HTTP ${resp.code}: $responseBody"
                        )
                    )
                }

                val matrixResponse = json.decodeFromString<ValhallaMatrixResponse>(responseBody)
                val row = matrixResponse.sourcesToTargets?.firstOrNull()
                    ?: return@withContext Result.failure(
                        RoutingApiException(
                            statusCode = resp.code,
                            message = "Valhalla Matrix returned empty sources_to_targets"
                        )
                    )

                val isMiles = matrixResponse.units.equals("miles", ignoreCase = true)
                val resultMap = mutableMapOf<String, DrivingMetrics>()

                for ((posIdx, cell) in row.withIndex()) {
                    if (cell == null) continue

                    val targetIdx = cell.toIndex.takeIf { it in uniqueCoords.indices } ?: posIdx
                    if (targetIdx !in uniqueCoords.indices) continue

                    val distRaw = cell.distance
                    val timeSec = cell.time
                    if (distRaw == null || distRaw < 0.0 || timeSec == null || timeSec < 0L) continue

                    val distanceMeters = (distRaw * if (isMiles) 1609.344 else 1000.0).roundToLong()

                    val trafficCondition = TrafficCondition.computeCondition(
                        durationSeconds = timeSec,
                        staticDurationSeconds = null,
                        distanceMeters = distanceMeters
                    )

                    val metrics = DrivingMetrics(
                        distanceMeters = distanceMeters,
                        durationSeconds = timeSec,
                        staticDurationSeconds = null,
                        trafficCondition = trafficCondition,
                        engineUsed = RoutingEngineType.VALHALLA
                    )

                    val coord = uniqueCoords[targetIdx]
                    for (dest in groupedByCoord[coord].orEmpty()) {
                        resultMap[dest.id] = metrics
                    }
                }

                if (resultMap.isEmpty()) {
                    return@withContext Result.failure(
                        RoutingApiException(
                            statusCode = 200,
                            message = "Valhalla Matrix returned no reachable routes"
                        )
                    )
                }

                Result.success(resultMap)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }
    }
}
