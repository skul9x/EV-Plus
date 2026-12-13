package com.evcs.favorites.data.crypto

import com.evcs.favorites.BuildConfig
import java.nio.charset.StandardCharsets
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Utility for HMAC-SHA256 request signing required by EVCS background search API.
 * - Secret key: injected via `BuildConfig.EVCS_HMAC_SECRET`
 * - Algorithm: `HmacSHA256(body + timestamp)`
 * - Output: lowercase hex string
 * - Headers: `User-Agent: EVCS/A1.57`, `X-App-Timestamp`, `X-App-Signature`, `Referer`, `Origin`
 */
object EvcsHmacSigner {
    val DEFAULT_SECRET_KEY: String
        get() = BuildConfig.EVCS_HMAC_SECRET

    val SECRET_KEY: String
        get() = DEFAULT_SECRET_KEY

    const val USER_AGENT: String = "EVCS/A1.57"
    const val DEFAULT_ORIGIN: String = "https://evcs.vn"
    const val DEFAULT_REFERER: String = "https://evcs.vn/"

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    /**
     * Signs the request body and timestamp using HMAC-SHA256.
     *
     * @param body Raw JSON body string
     * @param timestamp Epoch timestamp in milliseconds as string
     * @param secret Optional secret override (defaults to EVCS app secret)
     * @return Lowercase hexadecimal signature string
     */
    fun sign(body: String, timestamp: String, secret: String = DEFAULT_SECRET_KEY): String {
        if (secret.isBlank()) {
            try {
                android.util.Log.w("EvcsHmacSigner", "EVCS_HMAC_SECRET is not configured; returning empty signature")
            } catch (_: Throwable) {}
            return ""
        }
        val mac = Mac.getInstance("HmacSHA256")
        val secretKeySpec = SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256")
        mac.init(secretKeySpec)
        val dataToSign = (body + timestamp).toByteArray(StandardCharsets.UTF_8)
        val hmacBytes = mac.doFinal(dataToSign)
        val sb = StringBuilder(hmacBytes.size * 2)
        for (b in hmacBytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    /**
     * Creates all necessary headers for authenticated search API calls.
     */
    fun createSignedHeaders(
        body: String,
        timestamp: String = System.currentTimeMillis().toString()
    ): Map<String, String> {
        val signature = sign(body, timestamp)
        return mapOf(
            "User-Agent" to USER_AGENT,
            "X-App-Timestamp" to timestamp,
            "X-App-Signature" to signature,
            "Referer" to DEFAULT_REFERER,
            "Origin" to DEFAULT_ORIGIN,
            "Content-Type" to "application/json",
            "Accept" to "application/json"
        )
    }
}
