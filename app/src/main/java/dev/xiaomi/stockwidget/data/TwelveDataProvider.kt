package dev.xiaomi.stockwidget.data

import dev.xiaomi.stockwidget.model.ApiKeySanitizer
import dev.xiaomi.stockwidget.model.ChartPoint
import dev.xiaomi.stockwidget.model.DataProviderType
import dev.xiaomi.stockwidget.model.StockQuoteData
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Official Twelve Data provider authenticating via HTTP Authorization header
 * (`Authorization: apikey <key>`) so API keys never appear in URLs or logs.
 *
 * Free Basic plan realities handled cleanly:
 * - `prepost=true` requires Pro plan; on 400/403 error from `/time_series`, automatically
 *   falls back to regular intraday `/time_series` and remembers `prepostUnsupported` for this key.
 * - `/quote` costs 1 credit and `/time_series` costs 1 credit (8 credits/min, 800/day).
 *   When [ProviderRequestContext.allowChartFetch] is false or `/time_series` is skipped,
 *   same-day cached intraday points are preserved and updated with the latest quote tick.
 */
class TwelveDataProvider(
    private val transport: HttpTransport,
    private val monotonicMs: () -> Long = Clocks.monotonicMs,
    private val wallMs: () -> Long = Clocks.wallMs
) : MarketDataProvider {

    companion object {
        private const val MIN_SERIES_WINDOW_MS = 800L
        private const val SAME_DAY_TOLERANCE_SEC = 18 * 3600L

        private val YAHOO_TO_TWELVE_EXCHANGE = mapOf(
            ".HK" to ":HKEX",
            ".L" to ":LSE",
            ".T" to ":TSE",
            ".TO" to ":TSX",
            ".AX" to ":ASX",
            ".SI" to ":SGX",
            ".SS" to ":SSE",
            ".SZ" to ":SZSE"
        )

        internal fun toTwelveDataSymbol(ticker: String): String {
            for ((suffix, exchange) in YAHOO_TO_TWELVE_EXCHANGE) {
                if (ticker.endsWith(suffix, ignoreCase = true) && ticker.length > suffix.length) {
                    return ticker.dropLast(suffix.length) + exchange
                }
            }
            return ticker
        }
    }

    @Volatile
    private var prepostUnsupportedKeyHash: Int = 0

    override val type: DataProviderType = DataProviderType.TWELVE_DATA

    /** `/quote` consumes 1 credit; `/time_series` consumes an optional 1 credit ([chartCost]). */
    override val requestCost: Int = 1
    override val chartCost: Int = 1

    // Basic (free) plan: 8 credits/minute, 800 credits/day.
    override val rateLimits: List<RateLimit> = listOf(
        RateLimit(capacity = 8, windowMs = 60_000L),
        RateLimit(capacity = 800, windowMs = 24L * 60 * 60 * 1000)
    )

    override fun fetchQuote(ticker: String, requestContext: ProviderRequestContext): StockQuoteData {
        if (requestContext.apiKey.isBlank()) {
            throw FetchException(FetchErrorKind.MISSING_KEY, "Twelve Data API key not configured")
        }
        val key = ApiKeySanitizer.normalize(requestContext.apiKey)
            ?: throw FetchException(FetchErrorKind.AUTH, "Twelve Data API key has invalid format")

        val tdSymbol = toTwelveDataSymbol(ticker)
        val encTicker = URLEncoder.encode(tdSymbol, "UTF-8")
        val authHeaders = mapOf("Authorization" to "apikey $key")

        val quoteResp = try {
            transport.get("https://api.twelvedata.com/quote?symbol=$encTicker", authHeaders, requestContext.deadlineAtMs)
        } catch (e: Exception) {
            throw FetchErrors.classify(e)
        }
        if (quoteResp.statusCode !in 200..299) {
            throw FetchErrors.fromHttpStatus(quoteResp.statusCode, "Twelve Data quote")
        }

        // Validate quote JSON before spending a second credit on /time_series (prevents burning
        // chart credits on unsupported exchanges like .HK or invalid symbols).
        val baseQuote = try {
            StockParsers.parseTwelveData(quoteResp.body, null, ticker, nowMs = wallMs())
        } catch (e: Exception) {
            throw FetchErrors.classify(e)
        }

        // Chart is best-effort: skip when coordinator requests 1-credit mode or deadline is tight.
        val seriesBody = if (requestContext.allowChartFetch &&
            requestContext.deadlineAtMs - monotonicMs() >= MIN_SERIES_WINDOW_MS
        ) {
            fetchTimeSeriesBestEffort(encTicker, key, authHeaders, requestContext)
        } else {
            null
        }

        val parsed = if (seriesBody != null) {
            try {
                StockParsers.parseTwelveData(quoteResp.body, seriesBody, ticker, nowMs = wallMs())
            } catch (_: Exception) {
                baseQuote
            }
        } else {
            baseQuote
        }

        // If chart was skipped or returned empty, preserve same-day cached intraday points so
        // the sparkline never vanishes during 1-credit refreshes or transient chart errors.
        if (parsed.points.size < 2) {
            val prev = requestContext.cachedQuote
            if (prev != null && prev.points.size >= 2) {
                val lastPrevSec = prev.points.last().epochSec
                if (kotlin.math.abs(parsed.quoteEpochSec - lastPrevSec) <= SAME_DAY_TOLERANCE_SEC) {
                    val merged = ArrayList<ChartPoint>(prev.points.size + 1)
                    merged.addAll(prev.points)
                    if (parsed.quoteEpochSec > lastPrevSec) {
                        merged.add(ChartPoint(parsed.quoteEpochSec, parsed.price, isExtended = false))
                    } else if (merged.isNotEmpty()) {
                        val last = merged[merged.lastIndex]
                        merged[merged.lastIndex] = last.copy(price = parsed.price)
                    }
                    return parsed.copy(
                        points = merged,
                        sessionStartSec = prev.sessionStartSec ?: parsed.sessionStartSec,
                        sessionEndSec = prev.sessionEndSec ?: parsed.sessionEndSec,
                        regularEndSec = prev.regularEndSec ?: parsed.regularEndSec
                    )
                }
            }
        }

        return parsed
    }

    private fun fetchTimeSeriesBestEffort(
        encTicker: String,
        key: String,
        authHeaders: Map<String, String>,
        requestContext: ProviderRequestContext
    ): String? {
        val keyHash = key.hashCode()
        val tryPrePost = requestContext.includeExtendedHours && prepostUnsupportedKeyHash != keyHash
        val baseUrl = "https://api.twelvedata.com/time_series?symbol=$encTicker&interval=5min&outputsize=96"

        if (tryPrePost) {
            val prePostResp = try {
                transport.get("$baseUrl&prepost=true", authHeaders, requestContext.deadlineAtMs)
            } catch (_: Exception) {
                return null
            }
            if (prePostResp.statusCode in 200..299 && !isPlanOrParamError(prePostResp.body)) {
                return prePostResp.body
            }
            // Twelve Data Basic/Grow plans reject `prepost=true` (HTTP 200 JSON code=403/400 or HTTP 403).
            if (prePostResp.statusCode == 400 || prePostResp.statusCode == 403 || isPlanOrParamError(prePostResp.body)) {
                prepostUnsupportedKeyHash = keyHash
                if (requestContext.deadlineAtMs - monotonicMs() < MIN_SERIES_WINDOW_MS) return null
            } else {
                return null
            }
        }

        return try {
            val regularResp = transport.get(baseUrl, authHeaders, requestContext.deadlineAtMs)
            if (regularResp.statusCode in 200..299) regularResp.body else null
        } catch (_: Exception) {
            null
        }
    }

    private fun isPlanOrParamError(body: String): Boolean {
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return false
        if (obj.optString("status") != "error") return false
        val code = obj.optInt("code", 0)
        return code == 400 || code == 403
    }
}
