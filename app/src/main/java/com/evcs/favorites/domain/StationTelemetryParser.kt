package com.evcs.favorites.domain

import com.evcs.favorites.data.model.PowerPort
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.math.roundToInt

/**
 * Parser and normalizer for EVCS live station telemetry, authentication tokens, and port status.
 */
object StationTelemetryParser {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        coerceInputValues = true
    }

    private const val PROMOTIONAL_UPSELL_TEXT = "Xem dự báo cổng sạc trống của trạm"

    private val BUTTON_REGEX = Regex("""<button[\s\S]*?</button>""", RegexOption.IGNORE_CASE)
    private val SVG_REGEX = Regex("""<svg[\s\S]*?</svg>""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val TICKER_DIV_REGEX = Regex("""<div[^>]*class=["']([^"']+)["'][^>]*>""")
    private val PORTS_PILL_REGEX = Regex("""(\d+(?:\.\d+)?)\s*kW[^0-9]*?(\d+)\s*/\s*(\d+)""", RegexOption.IGNORE_CASE)

    val KW_REGEX = Regex("""(\d+(?:\.\d+)?)\s*kW""", RegexOption.IGNORE_CASE)
    val MULTIPLIER_BEFORE_REGEX = Regex("""(\d+)\s*(?:x|\*)\s*(\d+(?:\.\d+)?)\s*kW""", RegexOption.IGNORE_CASE)
    val MULTIPLIER_AFTER_REGEX = Regex("""kW\s*(?:x|\*)\s*(\d+)""", RegexOption.IGNORE_CASE)
    val PAREN_COUNT_REGEX = Regex("""\(\s*(\d+)\s*\)""")
    val COLON_COUNT_REGEX = Regex(""":\s*(\d+)\s*(?:cổng|trụ|port)?""")
    val SLASH_TOTAL_REGEX = Regex("""/\s*(\d+)\s*(?:cổng|trụ|port)?""")

    /**
     * Extracts multiplier port count from a single connector part string (e.g. "60kW x 4" -> 4).
     * Returns null if no multiplier is present.
     */
    fun extractMultiplierCount(part: String): Int? {
        return when {
            MULTIPLIER_BEFORE_REGEX.find(part) != null -> {
                MULTIPLIER_BEFORE_REGEX.find(part)!!.groupValues[1].toIntOrNull()
            }
            MULTIPLIER_AFTER_REGEX.find(part) != null -> {
                MULTIPLIER_AFTER_REGEX.find(part)!!.groupValues[1].toIntOrNull()
            }
            PAREN_COUNT_REGEX.find(part) != null -> {
                PAREN_COUNT_REGEX.find(part)!!.groupValues[1].toIntOrNull()
            }
            SLASH_TOTAL_REGEX.find(part) != null -> {
                SLASH_TOTAL_REGEX.find(part)!!.groupValues[1].toIntOrNull()
            }
            COLON_COUNT_REGEX.find(part) != null -> {
                COLON_COUNT_REGEX.find(part)!!.groupValues[1].toIntOrNull()
            }
            else -> null
        }
    }

    @Serializable
    private data class AccessTokensResponseRaw(
        val chargeToken: String? = null,
        val apiToken: String? = null,
        val rating: StationRatingRaw? = null,
        val ratingCsrf: String? = null,
        val hasGo: Boolean = false,
        val hasBiz: Boolean = false,
        val historyToken7: String? = null,
        val historyToken30: String? = null
    )

    @Serializable
    private data class StationRatingRaw(
        val avg: Double = 0.0,
        val count: Int = 0,
        val mine: Int = 0
    )

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class ChargingResponseRaw(
        val ticker: String? = null,
        @JsonNames("chargingKw", "busyKw")
        val busyKw: Map<String, Int>? = emptyMap(),
        val partial: Boolean = false,
        val u: String? = null,
        val totalPorts: Int = 0,
        val charging: Int = 0,
        val free: Int = 0,
        val maintPorts: Int = 0,
        val depotMaint: Boolean = false,
        val ports: String? = null
    )

    /**
     * Parses session access and telemetry tokens returned from `POST /{slug}.html` with `X-Partial: user`.
     */
    fun parseAccessTokens(jsonString: String): Result<StationAccessTokens> = runCatching {
        val raw = json.decodeFromString<AccessTokensResponseRaw>(jsonString)
        val chargeToken = raw.chargeToken?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing chargeToken in response")
        val apiToken = raw.apiToken?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing apiToken in response")

        StationAccessTokens(
            chargeToken = chargeToken,
            apiToken = apiToken,
            rating = raw.rating?.let {
                StationRating(
                    avg = it.avg,
                    count = it.count,
                    mine = it.mine
                )
            },
            ratingCsrf = raw.ratingCsrf,
            hasGo = raw.hasGo,
            hasBiz = raw.hasBiz,
            historyToken7 = raw.historyToken7,
            historyToken30 = raw.historyToken30
        )
    }

    /**
     * Parses real-time charging telemetry payload returned by `POST /charging`.
     */
    fun parseChargingResponse(jsonString: String): Result<StationTelemetry> = runCatching {
        val rawElement = json.parseToJsonElement(jsonString)
        val rawObj = rawElement as? JsonObject
            ?: throw IllegalArgumentException("Charging response must be a JSON object")
        val hasBusyKey = (rawObj["busyKw"] != null && rawObj["busyKw"] != JsonNull) ||
            (rawObj["chargingKw"] != null && rawObj["chargingKw"] != JsonNull)

        val raw = json.decodeFromString<ChargingResponseRaw>(jsonString)

        val totalPorts = maxOf(0, raw.totalPorts)
        val charging = maxOf(0, raw.charging)
        val free = maxOf(0, raw.free)
        val maintPorts = maxOf(0, raw.maintPorts)
        val portsHtml = raw.ports?.takeIf { it.isNotBlank() }
        val hasLiveTelemetry = hasBusyKey || !portsHtml.isNullOrBlank() || totalPorts > 0 || charging > 0 || free > 0

        val busyByKw = if (hasLiveTelemetry) {
            (raw.busyKw ?: emptyMap()).mapNotNull { (k, v) ->
                val kw = k.toDoubleOrNull()?.toInt() ?: return@mapNotNull null
                kw to maxOf(0, v)
            }.toMap()
        } else {
            emptyMap()
        }

        val locked = isLockedTicker(raw.ticker)
        val cleanForecast = if (locked) null else sanitizeForecast(raw.ticker)

        StationTelemetry(
            busyByKw = busyByKw,
            rawTicker = raw.ticker,
            cleanForecast = cleanForecast,
            isLocked = locked,
            uToken = raw.u,
            totalPorts = totalPorts,
            charging = charging,
            free = free,
            maintPorts = maintPorts,
            depotMaint = raw.depotMaint,
            portsHtml = portsHtml,
            hasLiveTelemetry = hasLiveTelemetry,
            isPartial = raw.partial
        )
    }

    /**
     * Parses HTML port pills returned by `POST /charging` (`ports` field) into per-kW [StationPortStatus]
     * rows sorted descending by kW. Returns `emptyList()` for null/blank or unparseable HTML.
     */
    fun parsePortsHtml(portsHtml: String?): List<StationPortStatus> {
        if (portsHtml.isNullOrBlank()) return emptyList()

        val plainText = HTML_TAG_REGEX.replace(portsHtml, " ")
        val byKw = LinkedHashMap<Int, StationPortStatus>()
        for (match in PORTS_PILL_REGEX.findAll(plainText)) {
            val kw = match.groups[1]?.value?.toDoubleOrNull()?.toInt() ?: continue
            val rawAvail = match.groups[2]?.value?.toIntOrNull() ?: continue
            val total = match.groups[3]?.value?.toIntOrNull() ?: continue
            if (kw <= 0 || total <= 0) continue

            val available = rawAvail.coerceIn(0, total)
            val existing = byKw[kw]
            if (existing == null) {
                byKw[kw] = StationPortStatus(
                    kw = kw,
                    availablePorts = available,
                    totalPorts = total,
                    busyCount = total - available
                )
            } else {
                val newAvail = existing.availablePorts + available
                val newTotal = existing.totalPorts + total
                byKw[kw] = StationPortStatus(
                    kw = kw,
                    availablePorts = newAvail,
                    totalPorts = newTotal,
                    busyCount = newTotal - newAvail
                )
            }
        }
        return byKw.values.sortedByDescending { it.kw }
    }

    /**
     * Parses 24-hour historical usage time-series matrix returned by EVCS telemetry backend.
     * Matrix is an array of [timestamp, count] points: [[1732440000000, 4], [1732441800000, 5]].
     * Clamps counts to maxOf(0, count) and ensures valid pair coordinates.
     */
    fun parse24hHistory(jsonString: String): Result<List<Pair<Long, Int>>> = runCatching {
        if (jsonString.isBlank()) return@runCatching emptyList()
        val rawMatrix = json.decodeFromString<List<List<Long>>>(jsonString)
        rawMatrix.mapNotNull { point ->
            if (point.size >= 2) {
                Pair(point[0], maxOf(0, point[1].toInt()))
            } else {
                null
            }
        }
    }

    /**
     * Parses either the compact hourly-bucketed 24h history object (`{"z": ..., "h": ..., "b": [...]}`)
     * or the legacy 2D time-series array (`[[timestamp, count], ...]`) using structural [JsonElement]
     * inspection without exception-driven control flow.
     */
    fun parse24hHistoryData(jsonString: String): Result<Station24hHistoryData> = runCatching {
        if (jsonString.isBlank()) {
            return@runCatching Station24hHistoryData.RawPoints(emptyList())
        }

        when (val root = json.parseToJsonElement(jsonString)) {
            is JsonObject -> {
                val startHour = (root["h"] as? JsonPrimitive)?.longOrNull
                    ?: throw IllegalArgumentException("Missing start epoch hour 'h'")
                val serverTs = (root["z"] as? JsonPrimitive)?.longOrNull ?: 0L
                val bucketsArray = root["b"] as? JsonArray
                    ?: throw IllegalArgumentException("Missing bucket array 'b'")

                val buckets = bucketsArray.mapIndexed { index, element ->
                    val row = element as? JsonArray
                        ?: throw IllegalArgumentException("Bucket entry at index $index must be a JSON array")
                    if (row.size < 3) {
                        throw IllegalArgumentException("Bucket entry at index $index must have at least 3 elements")
                    }

                    val sum = maxOf(
                        0L,
                        (row[0] as? JsonPrimitive)?.longOrNull
                            ?: throw IllegalArgumentException("Invalid bucket sum at index $index")
                    )
                    val count = maxOf(
                        0,
                        (row[1] as? JsonPrimitive)?.longOrNull?.toInt()
                            ?: throw IllegalArgumentException("Invalid bucket count at index $index")
                    )
                    val max = maxOf(
                        0,
                        (row[2] as? JsonPrimitive)?.longOrNull?.toInt()
                            ?: throw IllegalArgumentException("Invalid bucket max at index $index")
                    )
                    val activeMeta = maxOf(
                        0,
                        (row.getOrNull(3) as? JsonPrimitive)?.longOrNull?.toInt() ?: 0
                    )

                    HourlyHistoryBucket(
                        epochHour = startHour + index.toLong(),
                        sum = sum,
                        count = count,
                        max = max,
                        activeMeta = activeMeta
                    )
                }

                Station24hHistoryData.CompactBuckets(
                    serverTimestampMs = serverTs,
                    startEpochHour = startHour,
                    buckets = buckets
                )
            }

            is JsonArray -> {
                val points = root.mapNotNull { element ->
                    val row = element as? JsonArray ?: return@mapNotNull null
                    if (row.size < 2) return@mapNotNull null
                    val ts = (row[0] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
                    val count = (row[1] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
                    Pair(ts, maxOf(0, count.toInt()))
                }
                Station24hHistoryData.RawPoints(points)
            }

            else -> throw IllegalArgumentException("Unsupported 24h history JSON format")
        }
    }

    /**
     * Checks if the ticker payload contains locked styling or upsell promotional text.
     */
    fun isLockedTicker(tickerHtml: String?): Boolean {
        if (tickerHtml.isNullOrBlank()) return false
        if (tickerHtml.contains("amd-ticker amd-locked") || tickerHtml.contains(PROMOTIONAL_UPSELL_TEXT, ignoreCase = true)) {
            return true
        }
        for (tickerDivMatch in TICKER_DIV_REGEX.findAll(tickerHtml)) {
            val classes = tickerDivMatch.groupValues[1].trim().split(WHITESPACE_REGEX)
            if (classes.contains("amd-locked")) {
                return true
            }
        }
        return false
    }

    /**
     * Strips HTML markup (`<b>`, `<span>`, `<button>`, `<svg>`) and unescapes entities, preserving
     * Vietnamese diacritics, numbers, and punctuation. Returns null if locked or empty.
     */
    fun sanitizeForecast(tickerHtml: String?): String? {
        if (tickerHtml.isNullOrBlank()) return null
        if (isLockedTicker(tickerHtml)) return null

        var cleaned = BUTTON_REGEX.replace(tickerHtml, "")
        cleaned = SVG_REGEX.replace(cleaned, "")
        cleaned = HTML_TAG_REGEX.replace(cleaned, "")
        cleaned = unescapeHtml(cleaned)
        cleaned = WHITESPACE_REGEX.replace(cleaned, " ").trim()

        return if (cleaned.isBlank() || cleaned.contains(PROMOTIONAL_UPSELL_TEXT, ignoreCase = true)) {
            null
        } else {
            cleaned
        }
    }

    /**
     * Parses connector definitions (e.g. "60kW x 4, 120kW x 6" or "120kW, 60kW") and derives
     * available port counts per kW tier using `availablePorts = max(0, totalPorts - busyCount)`.
     */
    fun derivePortStatuses(
        connectors: String?,
        busyByKw: Map<Int, Int>,
        hasLiveTelemetry: Boolean = true,
        depotMaint: Boolean = false,
        maintPorts: Int = 0
    ): List<StationPortStatus> {
        val portConfigs = parseConnectorDefinitions(connectors)
        val allKws = if (portConfigs.isNotEmpty() || busyByKw.isNotEmpty()) {
            (portConfigs.keys + busyByKw.keys).filter { it > 0 }.distinct().sortedDescending()
        } else {
            emptyList()
        }

        var remainingMaint = if (!depotMaint && hasLiveTelemetry) maxOf(0, maintPorts) else 0
        return allKws.map { kw ->
            val busyCount = maxOf(0, busyByKw[kw] ?: 0)
            val totalPorts = portConfigs[kw] ?: maxOf(busyCount, 1)
            val rawAvailable = maxOf(0, totalPorts - busyCount)
            val tierMaint = minOf(rawAvailable, remainingMaint)
            remainingMaint -= tierMaint
            val available = if (depotMaint || !hasLiveTelemetry) 0 else maxOf(0, rawAvailable - tierMaint)
            StationPortStatus(
                kw = kw,
                availablePorts = available,
                totalPorts = totalPorts,
                busyCount = busyCount
            )
        }
    }

    /**
     * Overload accepting parsed [PowerPort] list from station model.
     * When [PowerPort.totalPlugs] <= 0, inspects connector definitions before clamping to maxOf(busyByKw, 1).
     */
    fun derivePortStatuses(
        powers: List<PowerPort>,
        busyByKw: Map<Int, Int>,
        connectors: String? = null,
        hasLiveTelemetry: Boolean = true,
        depotMaint: Boolean = false,
        maintPorts: Int = 0
    ): List<StationPortStatus> {
        val groupedPowers = powers.filter { it.typeWatts > 0 }
            .groupBy { (it.typeWatts / 1000.0).roundToInt() }
        val allKws = (groupedPowers.keys + busyByKw.keys).filter { it > 0 }.distinct().sortedDescending()
        val connectorCounts = parseConnectorDefinitions(connectors)

        var remainingMaint = if (!depotMaint && hasLiveTelemetry) maxOf(0, maintPorts) else 0
        return allKws.map { kw ->
            val group = groupedPowers[kw].orEmpty()
            val totalFromPower = group.sumOf { maxOf(0, it.totalPlugs) }.takeIf { it > 0 }
            val totalFromConnector = connectorCounts[kw]?.takeIf { it > 0 }
                ?: group.firstNotNullOfOrNull { p ->
                    extractMultiplierCount(p.label)?.takeIf { c -> c > 0 }
                        ?: extractMultiplierCount(p.displayString)?.takeIf { c -> c > 0 }
                }
            val busyCount = maxOf(0, busyByKw[kw] ?: 0)
            val totalPorts = totalFromPower
                ?: totalFromConnector
                ?: maxOf(busyCount, 1)

            val rawAvailable = maxOf(0, totalPorts - busyCount)
            val tierMaint = minOf(rawAvailable, remainingMaint)
            remainingMaint -= tierMaint
            val available = if (depotMaint || !hasLiveTelemetry) 0 else maxOf(0, rawAvailable - tierMaint)
            StationPortStatus(
                kw = kw,
                availablePorts = available,
                totalPorts = totalPorts,
                busyCount = busyCount
            )
        }
    }

    /**
     * Extracts kW rating to total port count mapping from static connector strings.
     */
    fun parseConnectorDefinitions(connectors: String?): Map<Int, Int> {
        if (connectors.isNullOrBlank()) return emptyMap()
        val counts = mutableMapOf<Int, Int>()

        val parts = connectors.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        for (part in parts) {
            val kwMatch = KW_REGEX.find(part) ?: continue
            val kw = kwMatch.groupValues[1].toDoubleOrNull()?.toInt() ?: continue

            val count = extractMultiplierCount(part) ?: 1
            counts[kw] = (counts[kw] ?: 0) + count
        }
        return counts
    }

    private fun unescapeHtml(text: String): String {
        return text
            .replace("&nbsp;", " ")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    }
}
