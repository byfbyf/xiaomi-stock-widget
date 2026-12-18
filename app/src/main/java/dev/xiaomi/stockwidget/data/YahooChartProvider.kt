package dev.xiaomi.stockwidget.data

import dev.xiaomi.stockwidget.model.DataProviderType
import dev.xiaomi.stockwidget.model.StockQuoteData
import java.net.URLEncoder

class YahooChartProvider(
    private val transport: HttpTransport,
    private val monotonicMs: () -> Long = Clocks.monotonicMs,
    private val wallMs: () -> Long = Clocks.wallMs
) : MarketDataProvider {

    companion object {
        /** Don't start a failover attempt with less than this much budget left. */
        private const val MIN_FAILOVER_WINDOW_MS = 1_000L
        private val HOSTS = listOf("query1.finance.yahoo.com", "query2.finance.yahoo.com")
    }

    override val type: DataProviderType = DataProviderType.YAHOO_FREE

    // Unofficial endpoint: self-impose a modest ceiling to avoid hammering / getting IP-banned.
    override val rateLimits: List<RateLimit> = listOf(RateLimit(capacity = 30, windowMs = 60_000L))

    override fun fetchQuote(ticker: String, requestContext: ProviderRequestContext): StockQuoteData {
        val enc = URLEncoder.encode(ticker, "UTF-8")
        val prePost = if (requestContext.includeExtendedHours) "true" else "false"
        var lastError: FetchException? = null

        for ((index, host) in HOSTS.withIndex()) {
            if (index > 0 && requestContext.deadlineAtMs - monotonicMs() < MIN_FAILOVER_WINDOW_MS) break
            val url = "https://$host/v8/finance/chart/$enc?interval=5m&range=1d&includePrePost=$prePost"
            val resp = try {
                transport.get(url, emptyMap(), requestContext.deadlineAtMs)
            } catch (e: Exception) {
                val fe = FetchErrors.classify(e)
                lastError = fe
                if (fe.kind.isFailoverable) continue else throw fe
            }
            if (resp.statusCode !in 200..299) {
                val fe = FetchErrors.fromHttpStatus(resp.statusCode, "Yahoo")
                lastError = fe
                if (fe.kind.isFailoverable) continue else throw fe
            }
            // Parse errors / unknown symbols are deterministic: never retried on the alternate host.
            return try {
                StockParsers.parseYahooChart(
                    jsonBody = resp.body,
                    fallbackSymbol = ticker,
                    includeExtendedHours = requestContext.includeExtendedHours,
                    nowMs = wallMs()
                )
            } catch (e: Exception) {
                throw FetchErrors.classify(e)
            }
        }
        throw lastError ?: FetchException(FetchErrorKind.TIMEOUT, "Yahoo Finance fetch skipped (no budget)")
    }
}
