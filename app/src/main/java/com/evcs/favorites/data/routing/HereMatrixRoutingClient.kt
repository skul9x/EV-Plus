package com.evcs.favorites.data.routing

import com.evcs.favorites.BuildConfig
import com.evcs.favorites.data.logging.DebugLoggingInterceptor
import com.evcs.favorites.data.network.AppOkHttpClientProvider
import com.evcs.favorites.data.network.here.HereEvApiClient
import com.evcs.favorites.data.network.here.HereOAuthManager
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Tier 2 HTTP network client for HERE Matrix Routing API v8 (`POST /v8/matrix?async=false`).
 *
 * Authenticates via [HereOAuthManager] Bearer token with automatic fallback to `apiKey`
 * when OAuth is absent/fails or returns HTTP 401/403.
 */
open class HereMatrixRoutingClient(
    private val oauthManager: HereOAuthManager? = null,
    private val apiKey: String = BuildConfig.HERE_EXTRACTED_API_KEY,
    private val okHttpClient: OkHttpClient = defaultClient(),
    private val baseUrl: String = DEFAULT_BASE_URL
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://matrix.router.hereapi.com/v8/matrix"
        const val DEFAULT_TIMEOUT_MS = 3500L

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
     * Returns true if either an API key or OAuth credentials are configured.
     */
    open fun hasCredentials(): Boolean = apiKey.isNotBlank() || (oauthManager?.hasCredentials() == true)

    /**
     * Computes a 1-to-N driving distance & duration matrix from origin to [destinations]
     * using HERE Matrix Routing API v8.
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

        if (!hasCredentials()) {
            return@withContext Result.failure(
                RoutingApiException(
                    statusCode = 401,
                    message = "Chưa cấu hình HERE API Key hoặc OAuth credentials"
                )
            )
        }

        val groupedByCoord: Map<Pair<Double, Double>, List<RoutingDestination>> =
            destinations.groupBy { Pair(it.latitude, it.longitude) }
        val uniqueCoords = groupedByCoord.keys.toList()

        val requestPayload = HereMatrixRequest(
            origins = listOf(HereMatrixOriginDest(lat = originLat, lng = originLng)),
            destinations = uniqueCoords.map { HereMatrixOriginDest(lat = it.first, lng = it.second) },
            regionDefinition = HereMatrixRegionDefinition(type = "autoCircle"),
            matrixAttributes = listOf("travelTimes", "distances")
        )
        val jsonBody = json.encodeToString(requestPayload)

        val effectiveClient = if (timeoutMs > 0L) {
            okHttpClient.newBuilder()
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
        } else {
            okHttpClient
        }

        try {
            val bearerToken = if (oauthManager != null && oauthManager.hasCredentials()) {
                val tokenResult = if (timeoutMs > 0L) {
                    withTimeoutOrNull(timeoutMs) { oauthManager.getAccessToken() }
                } else {
                    oauthManager.getAccessToken()
                }
                tokenResult?.getOrNull()?.takeIf { it.isNotBlank() }
            } else {
                null
            }

            if (bearerToken != null) {
                val bearerResult = executeMatrixRequest(
                    client = effectiveClient,
                    jsonBody = jsonBody,
                    bearerToken = bearerToken,
                    queryApiKey = null
                )
                val statusCode = bearerResult.statusCode
                if ((statusCode == 401 || statusCode == 403) && apiKey.isNotBlank()) {
                    return@withContext parseMatrixResult(
                        executeMatrixRequest(
                            client = effectiveClient,
                            jsonBody = jsonBody,
                            bearerToken = null,
                            queryApiKey = apiKey
                        ),
                        uniqueCoords = uniqueCoords,
                        groupedByCoord = groupedByCoord
                    )
                }
                return@withContext parseMatrixResult(
                    bearerResult,
                    uniqueCoords = uniqueCoords,
                    groupedByCoord = groupedByCoord
                )
            }

            val fallbackKey = apiKey.takeIf { it.isNotBlank() }
                ?: return@withContext Result.failure(
                    RoutingApiException(
                        statusCode = 401,
                        message = "HERE OAuth thất bại và chưa cấu hình HERE API Key dự phòng"
                    )
                )
            val keyResult = executeMatrixRequest(
                client = effectiveClient,
                jsonBody = jsonBody,
                bearerToken = null,
                queryApiKey = fallbackKey
            )
            parseMatrixResult(
                keyResult,
                uniqueCoords = uniqueCoords,
                groupedByCoord = groupedByCoord
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }
    }

    private data class HttpMatrixResult(
        val statusCode: Int,
        val isSuccessful: Boolean,
        val body: String
    )

    private suspend fun executeMatrixRequest(
        client: OkHttpClient,
        jsonBody: String,
        bearerToken: String?,
        queryApiKey: String?
    ): HttpMatrixResult {
        val parsedBaseUrl = baseUrl.toHttpUrlOrNull()
            ?: throw RoutingApiException(0, "Invalid HERE Matrix base URL: $baseUrl")

        val urlBuilder = parsedBaseUrl.newBuilder()
            .addQueryParameter("async", "false")
        if (!queryApiKey.isNullOrBlank()) {
            urlBuilder.addQueryParameter("apiKey", queryApiKey)
        }

        val requestBuilder = Request.Builder()
            .url(urlBuilder.build())
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "application/json")
            .post(jsonBody.toRequestBody(jsonMediaType))

        if (!bearerToken.isNullOrBlank()) {
            requestBuilder.addHeader("Authorization", "Bearer $bearerToken")
        }

        val call = client.newCall(requestBuilder.build())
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

        return response.use { resp ->
            HttpMatrixResult(
                statusCode = resp.code,
                isSuccessful = resp.isSuccessful,
                body = resp.body?.string().orEmpty()
            )
        }
    }

    private fun parseMatrixResult(
        httpResult: HttpMatrixResult,
        uniqueCoords: List<Pair<Double, Double>>,
        groupedByCoord: Map<Pair<Double, Double>, List<RoutingDestination>>
    ): Result<Map<String, DrivingMetrics>> {
        if (!httpResult.isSuccessful) {
            return Result.failure(
                RoutingApiException(
                    statusCode = httpResult.statusCode,
                    message = "HERE Matrix API error HTTP ${httpResult.statusCode}: ${httpResult.body}"
                )
            )
        }

        val matrixResponse = json.decodeFromString<HereMatrixResponse>(httpResult.body)
        val matrix = matrixResponse.matrix ?: return Result.failure(
            RoutingApiException(
                statusCode = httpResult.statusCode,
                message = "HERE Matrix response missing matrix payload"
            )
        )

        val resultMap = mutableMapOf<String, DrivingMetrics>()
        for ((index, coord) in uniqueCoords.withIndex()) {
            val errorCode = matrix.errorCodes?.getOrNull(index)
            val isErrorAcceptable = errorCode == null || errorCode == 0 || errorCode == 3
            if (!isErrorAcceptable) continue

            val distM = matrix.distances?.getOrNull(index)
            val timeSec = matrix.travelTimes?.getOrNull(index)
            if (distM == null || distM < 0L || timeSec == null || timeSec < 0L) continue

            val trafficCondition = TrafficCondition.computeCondition(
                durationSeconds = timeSec,
                staticDurationSeconds = null,
                distanceMeters = distM
            )

            val metrics = DrivingMetrics(
                distanceMeters = distM,
                durationSeconds = timeSec,
                staticDurationSeconds = null,
                trafficCondition = trafficCondition,
                engineUsed = RoutingEngineType.HERE
            )

            for (dest in groupedByCoord[coord].orEmpty()) {
                resultMap[dest.id] = metrics
            }
        }

        if (resultMap.isEmpty()) {
            return Result.failure(
                RoutingApiException(
                    statusCode = 200,
                    message = "HERE Matrix returned no reachable routes"
                )
            )
        }

        return Result.success(resultMap)
    }
}
