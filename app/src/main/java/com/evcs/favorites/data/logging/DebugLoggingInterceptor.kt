package com.evcs.favorites.data.logging

import com.evcs.favorites.BuildConfig
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.Sink
import okio.Timeout
import okio.buffer

/**
 * OkHttp Interceptor that systematically captures outgoing requests and incoming responses,
 * recording latencies and peeking response bodies safely without consuming stream data.
 *
 * Defaults to enabled only in debug builds ([BuildConfig.DEBUG]) to avoid body peeking,
 * string buffering, and latency logging overhead in production release builds.
 * Redacts sensitive query parameters, headers, and JSON body fields before logging.
 */
class DebugLoggingInterceptor(
    @Volatile var enabled: Boolean = BuildConfig.DEBUG,
    private val maxBodySnippetLength: Int = 500,
    private val maxPeekBytes: Long = 4096L
) : Interceptor {

    companion object {
        private const val REDACTED = "[REDACTED]"
        private const val MAX_REQUEST_BODY_BYTES = 2048L

        private val SENSITIVE_QUERY_PARAM_REGEX = Regex(
            """([?&](?:apiKey|t|token|key|sig|access_token)=)([^&#]*)""",
            RegexOption.IGNORE_CASE
        )

        private val SENSITIVE_JSON_FIELD_REGEX = Regex(
            """("(?:csrf|otp|email|password|googleApiKey|uToken)"\s*:\s*)"([^"\\]*(?:\\.[^"\\]*)*)"""",
            RegexOption.IGNORE_CASE
        )

        private val SENSITIVE_HEADERS = setOf(
            "cookie",
            "authorization",
            "x-t",
            "x-goog-api-key"
        )

        fun redactUrl(url: HttpUrl): String = redactUrlString(url.toString())

        fun redactUrlString(url: String): String {
            return SENSITIVE_QUERY_PARAM_REGEX.replace(url) { match ->
                "${match.groupValues[1]}$REDACTED"
            }
        }

        fun redactHeaders(headers: Headers): String? {
            val redactedPairs = mutableListOf<String>()
            for (i in 0 until headers.size) {
                val name = headers.name(i)
                if (name.lowercase() in SENSITIVE_HEADERS) {
                    redactedPairs.add("$name: $REDACTED")
                }
            }
            return if (redactedPairs.isEmpty()) null else redactedPairs.joinToString(", ")
        }

        fun redactBodySnippet(text: String): String {
            return SENSITIVE_JSON_FIELD_REGEX.replace(text) { match ->
                "${match.groupValues[1]}\"$REDACTED\""
            }
        }
    }

    constructor(maxBodySnippetLength: Int, maxPeekBytes: Long = 4096L) : this(
        enabled = BuildConfig.DEBUG,
        maxBodySnippetLength = maxBodySnippetLength,
        maxPeekBytes = maxPeekBytes
    )

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!enabled) {
            return chain.proceed(request)
        }

        val startTime = System.currentTimeMillis()
        val method = request.method
        val sanitizedUrl = redactUrl(request.url)
        val tag = resolveTag(request)
        val requestSnippet = buildRequestSnippet(request)

        try {
            val response = chain.proceed(request)
            val latencyMs = System.currentTimeMillis() - startTime

            val responseSnippet = try {
                val peeked = response.peekBody(maxPeekBytes).string()
                truncate(redactBodySnippet(peeked), maxBodySnippetLength)
            } catch (e: Exception) {
                null
            }

            val level = if (response.isSuccessful) DebugLogLevel.INFO else DebugLogLevel.WARN
            val message = "$method $sanitizedUrl -> HTTP ${response.code} (${latencyMs}ms)"

            AppDebugLogger.log(
                DebugLogEntry(
                    tag = tag,
                    level = level,
                    message = message,
                    endpointUrl = sanitizedUrl,
                    method = method,
                    statusCode = response.code,
                    latencyMs = latencyMs,
                    requestSnippet = requestSnippet,
                    responseSnippet = responseSnippet
                )
            )

            return response
        } catch (e: Exception) {
            val latencyMs = System.currentTimeMillis() - startTime
            val safeError = redactUrlString(e.message ?: e.toString())
            val message = "$method $sanitizedUrl -> THẤT BẠI (${latencyMs}ms): $safeError"

            AppDebugLogger.log(
                DebugLogEntry(
                    tag = tag,
                    level = DebugLogLevel.ERROR,
                    message = message,
                    endpointUrl = sanitizedUrl,
                    method = method,
                    latencyMs = latencyMs,
                    requestSnippet = requestSnippet,
                    errorDetails = safeError
                )
            )
            throw e
        }
    }

    private fun resolveTag(request: Request): DebugLogTag {
        val url = request.url.toString()
        val partialHeader = request.header("X-Partial")

        return when {
            url.contains("here.com") || url.contains("/ev/") -> DebugLogTag.FOCUS_MODE
            url.contains("/search") -> DebugLogTag.SEARCH
            url.contains("/favorite") || partialHeader.equals("fav", ignoreCase = true) -> DebugLogTag.FAVORITES
            url.contains("/table/v1/driving") || url.contains("osrm") || url.contains("google") -> DebugLogTag.ROUTING
            else -> DebugLogTag.NETWORK
        }
    }

    private fun buildRequestSnippet(request: Request): String? {
        val redactedHeaderSummary = redactHeaders(request.headers)
        val bodySnippet = extractRequestSnippet(request)
        return when {
            redactedHeaderSummary != null && bodySnippet != null ->
                "Headers: [$redactedHeaderSummary]\n$bodySnippet"
            redactedHeaderSummary != null ->
                "Headers: [$redactedHeaderSummary]"
            else -> bodySnippet
        }
    }

    private fun extractRequestSnippet(request: Request): String? {
        val body = request.body ?: return null
        if (body.isOneShot() || body.isDuplex()) {
            return "[one-shot body omitted]"
        }
        return try {
            val buffer = Buffer()
            val boundedSink = BoundedBufferSink(buffer, MAX_REQUEST_BODY_BYTES).buffer()
            body.writeTo(boundedSink)
            boundedSink.flush()
            val content = buffer.readUtf8()
            truncate(redactBodySnippet(content), maxBodySnippetLength)
        } catch (e: Exception) {
            null
        }
    }

    private fun truncate(text: String, maxLength: Int): String {
        return if (text.length > maxLength) {
            text.take(maxLength) + "..."
        } else {
            text
        }
    }

    private class BoundedBufferSink(
        private val target: Buffer,
        private val maxBytes: Long
    ) : Sink {
        private var bytesWritten = 0L

        override fun write(source: Buffer, byteCount: Long) {
            val remaining = (maxBytes - bytesWritten).coerceAtLeast(0L)
            if (remaining > 0L) {
                val toWrite = minOf(byteCount, remaining)
                target.write(source, toWrite)
                bytesWritten += toWrite
                val excess = byteCount - toWrite
                if (excess > 0L) {
                    source.skip(excess)
                }
            } else {
                source.skip(byteCount)
            }
        }

        override fun flush() {}
        override fun timeout(): Timeout = Timeout.NONE
        override fun close() {}
    }
}
