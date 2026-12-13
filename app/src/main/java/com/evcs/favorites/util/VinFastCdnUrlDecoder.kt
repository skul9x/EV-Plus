package com.evcs.favorites.util

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/**
 * High-performance multi-pass Base64 decoder for extracting direct CDN URLs
 * (`https://cpo-prod-s3.vinfastauto.com/...` and `https://media.evcs.vn/...`)
 * from EVCS media tokens.
 *
 * Implemented using standard [java.util.Base64], [java.net.URI], and pure regex query parsing
 * to run seamlessly across both Android (minSdk 26+) and local JVM JUnit environments without
 * unmocked framework dependencies.
 */
object VinFastCdnUrlDecoder {

    private val FILE_PARAM_REGEX = Regex("""[?&]file=([^&#]+)""")
    private const val VINFAST_CDN_HOST = "cpo-prod-s3.vinfastauto.com"
    private const val EVCS_MEDIA_CDN_HOST = "media.evcs.vn"
    private val DIRECT_CDN_HOSTS = setOf(VINFAST_CDN_HOST, EVCS_MEDIA_CDN_HOST)
    const val MAX_CACHE_CAPACITY = 500

    private val cacheLock = Any()
    private val lruCache = object : LinkedHashMap<String, String>(MAX_CACHE_CAPACITY, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > MAX_CACHE_CAPACITY
        }
    }

    private val cacheHitsCounter = AtomicLong(0L)
    private val cacheMissesCounter = AtomicLong(0L)

    val cacheHits: Long
        get() = cacheHitsCounter.get()

    val cacheMisses: Long
        get() = cacheMissesCounter.get()

    /**
     * Decodes a raw media string into a direct VinFast CloudFront S3 CDN URL.
     *
     * Supported formats:
     * - Full URL: `https://evcs.vn/media?file=...`
     * - Relative path: `media?file=...` or `?file=...`
     * - Direct CDN URL: `https://cpo-prod-s3.vinfastauto.com/...`
     * - Raw double-base64 encoded token
     *
     * Pipeline:
     * 1. Extract raw token via regex (without android.net.Uri).
     * 2. Check in-memory bounded LRU cache for $O(1)$ hit.
     * 3. Pass 1: Base64 decode to intermediate base64 string.
     * 4. Pass 2: Base64 decode intermediate string to percent-encoded URL string.
     * 5. Pass 3: URL unescape via URLDecoder to yield direct CDN URL.
     * 6. Cache successfully resolved CDN URL.
     *
     * Gracefully returns `null` on corrupted, empty, or malformed inputs without throwing exceptions.
     */
    fun decode(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()

        // 1. Return immediately if already an allowlisted direct CDN URL
        if (isAllowedDirectCdnUrl(trimmed)) {
            return trimmed
        }

        // 2. Extract token from URL query or use input directly
        val token = extractToken(trimmed)
        if (token.isBlank()) {
            return null
        }

        // 3. Check cache before performing Base64 decoding
        synchronized(cacheLock) {
            val cached = lruCache[token]
            if (cached != null) {
                cacheHitsCounter.incrementAndGet()
                return cached
            }
        }

        return try {
            cacheMissesCounter.incrementAndGet()
            // Pass 1: Decode raw Base64 token to intermediate base64 string or direct URL
            val pass1Bytes = decodeBase64(token) ?: return null
            val pass1Str = String(pass1Bytes, StandardCharsets.UTF_8).trim()

            // If Pass 1 already resolved to a URL (e.g. single-encoded token)
            resolveCandidateUrl(pass1Str)?.let { allowedUrl ->
                synchronized(cacheLock) {
                    lruCache[token] = allowedUrl
                }
                return allowedUrl
            }
            if (isHttpSchemeOrEncodedPrefix(pass1Str)) {
                // Resolved to a non-allowlisted or invalid HTTP URL; do not fall through to Pass 2
                return null
            }

            // Pass 2: Decode intermediate base64 string to URL string (raw or percent-encoded)
            val pass2Bytes = decodeBase64(pass1Str) ?: return null
            val pass2Str = String(pass2Bytes, StandardCharsets.UTF_8).trim()

            val allowedUrl = resolveCandidateUrl(pass2Str) ?: return null
            synchronized(cacheLock) {
                lruCache[token] = allowedUrl
            }
            allowedUrl
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Decodes a list of raw media items, returning a list of valid direct CDN URLs.
     */
    fun decodeList(rawList: List<String>?): List<String> {
        if (rawList.isNullOrEmpty()) return emptyList()
        return rawList.mapNotNull { decode(it) }
    }

    /**
     * Clears all cached decoded URLs and resets hit/miss counters.
     */
    fun clearCache() {
        synchronized(cacheLock) {
            lruCache.clear()
            cacheHitsCounter.set(0L)
            cacheMissesCounter.set(0L)
        }
    }

    /**
     * Returns current number of items cached in the LRU cache.
     */
    fun getCacheSize(): Int {
        return synchronized(cacheLock) {
            lruCache.size
        }
    }

    /**
     * Retrieves cached CDN URL for the given key (raw URL or token) if present.
     */
    fun getCached(key: String): String? {
        val token = extractToken(key.trim())
        return synchronized(cacheLock) {
            lruCache[token] ?: lruCache[key]
        }
    }

    /**
     * Injects a key-value mapping directly into the LRU cache (useful for testing eviction).
     */
    internal fun putCached(key: String, url: String) {
        synchronized(cacheLock) {
            lruCache[key] = url
        }
    }

    /**
     * Extracts the `file` parameter token from a URL or relative string.
     * Falls back to returning the input string if no `file` query parameter is present.
     */
    internal fun extractToken(input: String): String {
        val match = FILE_PARAM_REGEX.find(input)
        return if (match != null) {
            val rawParam = match.groupValues[1].trim()
            if (rawParam.contains('%')) {
                runCatching { decodePercentPreservingPlus(rawParam) }.getOrDefault(rawParam)
            } else {
                rawParam
            }
        } else {
            if (input.startsWith("http://", ignoreCase = true) || input.startsWith("https://", ignoreCase = true)) {
                ""
            } else {
                input
            }
        }
    }

    private fun isHttpSchemeOrEncodedPrefix(value: String): Boolean {
        return value.startsWith("http://", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true) ||
            value.startsWith("http%3A", ignoreCase = true) ||
            value.startsWith("https%3A", ignoreCase = true)
    }

    private fun resolveCandidateUrl(candidate: String): String? {
        val url = when {
            candidate.startsWith("http://", ignoreCase = true) ||
                candidate.startsWith("https://", ignoreCase = true) -> candidate
            candidate.startsWith("http%3A", ignoreCase = true) ||
                candidate.startsWith("https%3A", ignoreCase = true) ->
                runCatching { decodePercentPreservingPlus(candidate).trim() }.getOrNull() ?: return null
            else -> return null
        }
        return if (isAllowedDirectCdnUrl(url)) url else null
    }

    private fun decodePercentPreservingPlus(value: String): String {
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
    }

    private fun decodeBase64(input: String): ByteArray? {
        return try {
            Base64.getDecoder().decode(input)
        } catch (_: IllegalArgumentException) {
            try {
                Base64.getUrlDecoder().decode(input)
            } catch (_: Exception) {
                null
            }
        }
    }

    internal fun isAllowedDirectCdnUrl(url: String): Boolean {
        if (!url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true)) {
            return false
        }
        return runCatching {
            val uri = URI(url)
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            (scheme == "http" || scheme == "https") &&
                uri.userInfo == null &&
                host != null &&
                host in DIRECT_CDN_HOSTS
        }.getOrDefault(false)
    }

    private fun isValidHttpUrl(url: String): Boolean {
        if (!url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true)) {
            return false
        }
        return runCatching {
            val uri = URI(url)
            val scheme = uri.scheme?.lowercase()
            (scheme == "http" || scheme == "https") &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null
        }.getOrDefault(false)
    }
}
