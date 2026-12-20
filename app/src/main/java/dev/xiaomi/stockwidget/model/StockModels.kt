package dev.xiaomi.stockwidget.model

enum class DataProviderType(val id: String, val displayName: String) {
    YAHOO_FREE("yahoo_free", "Yahoo Finance"),
    TWELVE_DATA("twelve_data", "Twelve Data");

    companion object {
        fun fromId(id: String?): DataProviderType {
            return entries.firstOrNull { it.id == id } ?: YAHOO_FREE
        }
    }
}

enum class MarketSession {
    REGULAR,
    EXTENDED,
    CLOSED
}

data class ChartPoint(
    val epochSec: Long,
    val price: Double,
    val isExtended: Boolean = false
)

data class StockQuoteData(
    val symbol: String,
    val price: Double,
    val previousClose: Double,
    val change: Double,
    val changePercent: Double,
    val quoteEpochSec: Long,
    val fetchedAtMs: Long,
    val points: List<ChartPoint>,
    val sessionStartSec: Long?,
    val sessionEndSec: Long?,
    val regularEndSec: Long? = null,
    val marketSession: MarketSession = MarketSession.REGULAR,
    val delayMinutes: Int = 0,
    val isCachedFallback: Boolean = false,
    /** ISO-4217 code reported by the provider (e.g. USD, HKD). Null = unknown, rendered as USD. */
    val currency: String? = null,
    /**
     * Wall-clock window (epoch sec) during which prices for this symbol can move
     * (pre-market start .. post-market end when extended hours are enabled).
     * Used to pick a long refresh cooldown while the market is closed (battery).
     */
    val tradingWindowStartSec: Long? = null,
    val tradingWindowEndSec: Long? = null,
    /** IANA exchange timezone (e.g. America/New_York, Asia/Hong_Kong) for non-trading day detection. */
    val exchangeTimezone: String? = null
)

data class WidgetConfig(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val appWidgetId: Int,
    val ticker: String,
    val range: String = "1d",
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

data class AppSettings(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val providerType: DataProviderType = DataProviderType.YAHOO_FREE,
    val twelveDataApiKey: String = "",
    val includeExtendedHours: Boolean = true,
    val pendingTicker: String = DEFAULT_TICKER
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
        const val DEFAULT_TICKER = "VOO"
    }
}

object TickerSanitizer {
    private val ALLOWED = Regex("^[A-Z0-9.\\-^=]{1,12}$")

    fun normalize(raw: String?): String? {
        val cleaned = raw?.trim()?.uppercase()?.replace(" ", "") ?: return null
        if (cleaned.isEmpty() || !ALLOWED.matches(cleaned)) return null
        return cleaned
    }
}

object ApiKeySanitizer {
    // Twelve Data keys are 32 hex chars; allow a conservative alnum range. Rejects CR/LF (header injection).
    private val ALLOWED = Regex("^[A-Za-z0-9]{16,64}$")

    fun normalize(raw: String?): String? {
        val cleaned = raw?.trim() ?: return null
        return if (ALLOWED.matches(cleaned)) cleaned else null
    }

    fun mask(key: String): String = if (key.length <= 4) "••••" else "••••" + key.takeLast(4)
}
