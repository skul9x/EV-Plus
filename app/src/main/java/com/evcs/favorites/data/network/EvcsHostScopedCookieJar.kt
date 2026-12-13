package com.evcs.favorites.data.network

import com.evcs.favorites.data.auth.SessionManager
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

/**
 * Host-scoped OkHttp [CookieJar] that attaches EVCS session cookies (`PHPSESSID`, `evcs`,
 * `__Host-tp`, `evcs_did`) strictly to requests whose host matches [allowedHostProvider]
 * (case-insensitive), and persists `Set-Cookie` headers only from that same host.
 *
 * Enforces RFC 6265bis `__Host-tp` security by transmitting and storing `__Host-tp`
 * exclusively over HTTPS connections.
 */
class EvcsHostScopedCookieJar(
    private val sessionManager: SessionManager,
    private val allowedHostProvider: () -> String?
) : CookieJar {

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (url.encodedPath.startsWith("/history")) {
            return emptyList()
        }
        val allowedHost = allowedHostProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        if (!url.host.equals(allowedHost, ignoreCase = true)) {
            return emptyList()
        }

        val cookies = mutableListOf<Cookie>()

        sessionManager.phpSessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { php ->
            cookies.add(
                Cookie.Builder()
                    .name(SessionManager.KEY_PHP_SESSION)
                    .value(php)
                    .domain(url.host)
                    .path("/")
                    .build()
            )
        }

        sessionManager.authCookie?.trim()?.takeIf { it.isNotEmpty() }?.let { evcs ->
            cookies.add(
                Cookie.Builder()
                    .name(SessionManager.KEY_AUTH_COOKIE)
                    .value(evcs)
                    .domain(url.host)
                    .path("/")
                    .build()
            )
        }

        if (url.isHttps) {
            sessionManager.hostTpCookie?.trim()?.takeIf { it.isNotEmpty() }?.let { hostTp ->
                cookies.add(
                    Cookie.Builder()
                        .name(SessionManager.KEY_HOST_TP)
                        .value(hostTp)
                        .hostOnlyDomain(url.host)
                        .path("/")
                        .secure()
                        .build()
                )
            }
        }

        sessionManager.deviceId.trim().takeIf { it.isNotEmpty() }?.let { did ->
            cookies.add(
                Cookie.Builder()
                    .name(SessionManager.KEY_DEVICE_ID)
                    .value(did)
                    .domain(url.host)
                    .path("/")
                    .build()
            )
        }

        return cookies
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val allowedHost = allowedHostProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (!url.host.equals(allowedHost, ignoreCase = true)) {
            return
        }

        for (cookie in cookies) {
            val sanitized = cookie.value.trim().removeSurrounding("\"")
            when (cookie.name) {
                SessionManager.KEY_AUTH_COOKIE -> sessionManager.authCookie = sanitized
                SessionManager.KEY_PHP_SESSION -> sessionManager.phpSessionId = sanitized
                SessionManager.KEY_HOST_TP -> if (url.isHttps) {
                    sessionManager.hostTpCookie = sanitized
                }
            }
        }
    }
}
