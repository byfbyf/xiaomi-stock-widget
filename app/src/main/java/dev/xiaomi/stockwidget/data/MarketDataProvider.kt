package dev.xiaomi.stockwidget.data

import dev.xiaomi.stockwidget.model.DataProviderType
import dev.xiaomi.stockwidget.model.StockQuoteData

data class ProviderRequestContext(
    val apiKey: String = "",
    val includeExtendedHours: Boolean = true,
    /** Absolute deadline on [Clocks.monotonicMs]. */
    val deadlineAtMs: Long = Long.MAX_VALUE,
    /** Whether the provider may spend an extra request unit for intraday chart points. */
    val allowChartFetch: Boolean = true,
    /** Existing cached quote (if any), allowing 1-credit quote-only refreshes to preserve same-day sparkline points. */
    val cachedQuote: StockQuoteData? = null
)

/** Upstream quota expressed as "at most [capacity] request units per [windowMs]". */
data class RateLimit(val capacity: Int, val windowMs: Long)

interface MarketDataProvider {
    val type: DataProviderType

    /** Minimum upstream request units consumed by a quote fetch. */
    val requestCost: Int get() = 1

    /** Extra upstream request units consumed when fetching a separate chart endpoint (0 if single-endpoint). */
    val chartCost: Int get() = 0

    /** Client-side quotas enforced before any network I/O. */
    val rateLimits: List<RateLimit> get() = emptyList()

    /** @throws FetchException on any failure. */
    fun fetchQuote(ticker: String, requestContext: ProviderRequestContext): StockQuoteData
}

class ProviderRegistry(
    providers: List<MarketDataProvider>
) {
    private val map: Map<DataProviderType, MarketDataProvider> = providers.associateBy { it.type }

    fun get(type: DataProviderType): MarketDataProvider {
        return map[type] ?: error("No MarketDataProvider registered for $type")
    }

    companion object {
        fun createDefault(transport: HttpTransport = BoundedHttpsTransport()): ProviderRegistry {
            return ProviderRegistry(
                listOf(
                    YahooChartProvider(transport),
                    TwelveDataProvider(transport)
                )
            )
        }
    }
}
