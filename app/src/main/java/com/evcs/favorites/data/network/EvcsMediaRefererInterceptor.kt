package com.evcs.favorites.data.network

import okhttp3.Interceptor
import okhttp3.Response

/**
 * Host-scoped OkHttp interceptor injecting the canonical EVCS Referer header
 * exclusively for requests targeting EVCS's media CDN (`media.evcs.vn`).
 */
class EvcsMediaRefererInterceptor(
    private val targetHost: String = EVCS_MEDIA_HOST,
    private val referer: String = DEFAULT_REFERER
) : Interceptor {

    companion object {
        const val EVCS_MEDIA_HOST = "media.evcs.vn"
        const val DEFAULT_REFERER = "https://evcs.vn/"
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val host = request.url.host
        if (!request.url.isHttps || !host.equals(targetHost, ignoreCase = true) || request.header("Referer") != null) {
            return chain.proceed(request)
        }
        val updatedRequest = request.newBuilder()
            .header("Referer", referer)
            .build()
        return chain.proceed(updatedRequest)
    }
}
