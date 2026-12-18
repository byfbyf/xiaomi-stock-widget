package dev.xiaomi.stockwidget.data

import dev.xiaomi.stockwidget.model.DataProviderType
import dev.xiaomi.stockwidget.model.StockQuoteData

data class ProviderRequestContext(
    val apiKey: String = "",
    val includeExtendedHours: Boolean = true,
    /** Absolute deadline on [Clocks.monotonicMs]. */
    val deadlineAtMs: Long = Long.MAX_VALUE
)

/** Upstream quota expressed as "at most [capacity] request units per [windowMs]". */
data class RateLimit(val capacity: Int, val windowMs: Long)

interface MarketDataProvider {
    val type: DataProviderType

    /** Upstream request units consumed by one [fetchQuote] (worst case, excluding failover). */
    val requestCost: Int get() = 1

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
