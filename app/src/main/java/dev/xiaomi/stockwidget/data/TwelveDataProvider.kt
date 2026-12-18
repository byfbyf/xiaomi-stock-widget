package dev.xiaomi.stockwidget.data

import dev.xiaomi.stockwidget.model.ApiKeySanitizer
import dev.xiaomi.stockwidget.model.DataProviderType
import dev.xiaomi.stockwidget.model.StockQuoteData
import java.net.URLEncoder

/**
 * Official Twelve Data provider authenticating via HTTP Authorization header
 * (`Authorization: apikey <key>`) so API keys never appear in URLs or logs.
 */
class TwelveDataProvider(
    private val transport: HttpTransport,
    private val monotonicMs: () -> Long = Clocks.monotonicMs,
    private val wallMs: () -> Long = Clocks.wallMs
) : MarketDataProvider {

    companion object {
        private const val MIN_SERIES_WINDOW_MS = 800L
    }

    override val type: DataProviderType = DataProviderType.TWELVE_DATA

    /** quote + time_series. */
    override val requestCost: Int = 2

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

        val encTicker = URLEncoder.encode(ticker, "UTF-8")
        val authHeaders = mapOf("Authorization" to "apikey $key")

        val quoteResp = try {
            transport.get("https://api.twelvedata.com/quote?symbol=$encTicker", authHeaders, requestContext.deadlineAtMs)
        } catch (e: Exception) {
            throw FetchErrors.classify(e)
        }
        if (quoteResp.statusCode !in 200..299) {
            throw FetchErrors.fromHttpStatus(quoteResp.statusCode, "Twelve Data quote")
        }

        // Chart is best-effort: skip it rather than blowing the budget.
        val seriesBody = if (requestContext.deadlineAtMs - monotonicMs() >= MIN_SERIES_WINDOW_MS) {
            val prePostParam = if (requestContext.includeExtendedHours) "&prepost=true" else ""
            try {
                val seriesResp = transport.get(
                    "https://api.twelvedata.com/time_series?symbol=$encTicker&interval=5min&outputsize=96$prePostParam",
                    authHeaders,
                    requestContext.deadlineAtMs
                )
                if (seriesResp.statusCode in 200..299) seriesResp.body else null
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }

        return try {
            StockParsers.parseTwelveData(quoteResp.body, seriesBody, ticker, nowMs = wallMs())
        } catch (e: Exception) {
            throw FetchErrors.classify(e)
        }
    }
}
