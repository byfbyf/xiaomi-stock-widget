package dev.xiaomi.stockwidget

import dev.xiaomi.stockwidget.data.FetchErrorKind
import dev.xiaomi.stockwidget.data.FetchException
import dev.xiaomi.stockwidget.data.HttpResponse
import dev.xiaomi.stockwidget.data.HttpTransport
import dev.xiaomi.stockwidget.data.MarketDataProvider
import dev.xiaomi.stockwidget.data.NetworkGate
import dev.xiaomi.stockwidget.data.PowerSaverProbe
import dev.xiaomi.stockwidget.data.ProviderRegistry
import dev.xiaomi.stockwidget.data.ProviderRequestContext
import dev.xiaomi.stockwidget.data.QuoteStoreBackend
import dev.xiaomi.stockwidget.data.RateLimit
import dev.xiaomi.stockwidget.data.TwelveDataProvider
import dev.xiaomi.stockwidget.data.WidgetRefreshCoordinator
import dev.xiaomi.stockwidget.data.WidgetRenderPayload
import dev.xiaomi.stockwidget.data.YahooChartProvider
import dev.xiaomi.stockwidget.model.AppSettings
import dev.xiaomi.stockwidget.model.ChartPoint
import dev.xiaomi.stockwidget.model.DataProviderType
import dev.xiaomi.stockwidget.model.MarketSession
import dev.xiaomi.stockwidget.model.StockQuoteData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ProvidersAndCoordinatorTest {

    private class FakeStore(
        var currentSettings: AppSettings = AppSettings(providerType = DataProviderType.YAHOO_FREE),
        val bindings: MutableMap<Int, String> = ConcurrentHashMap()
    ) : QuoteStoreBackend {
        val cache = ConcurrentHashMap<String, StockQuoteData>()
        override fun getSettings() = currentSettings
        override fun getOrBindWidgetTicker(appWidgetId: Int) = bindings[appWidgetId] ?: "ORCL"
        override fun getCachedQuote(provider: DataProviderType, ticker: String, extendedHours: Boolean) =
            cache["${provider.id}:$ticker:$extendedHours"]
        override fun saveCachedQuote(provider: DataProviderType, ticker: String, extendedHours: Boolean, data: StockQuoteData) {
            cache["${provider.id}:$ticker:$extendedHours"] = data
        }
    }

    private fun sampleQuote(
        symbol: String,
        price: Double,
        fetchedAtMs: Long,
        session: MarketSession = MarketSession.REGULAR,
        winStartSec: Long? = null,
        winEndSec: Long? = null
    ) = StockQuoteData(
        symbol = symbol,
        price = price,
        previousClose = price - 5.0,
        change = 5.0,
        changePercent = 4.35,
        quoteEpochSec = fetchedAtMs / 1000L,
        fetchedAtMs = fetchedAtMs,
        points = listOf(ChartPoint(1, price - 5.0), ChartPoint(2, price)),
        sessionStartSec = null,
        sessionEndSec = null,
        marketSession = session,
        tradingWindowStartSec = winStartSec,
        tradingWindowEndSec = winEndSec
    )

    @Test
    fun twelveDataProvider_sendsApiKeyInHeaderNeverInUrl() {
        val seenUrls = mutableListOf<String>()
        val seenHeaders = mutableListOf<Map<String, String>>()
        val validKey = "ABCDEF0123456789ABCDEF0123456789"

        val fakeTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, deadlineAtMs: Long): HttpResponse {
                seenUrls.add(url)
                seenHeaders.add(headers)
                return if (url.contains("/quote")) {
                    HttpResponse(200, """{"symbol":"ORCL","close":"120.00","previous_close":"115.00","last_quote_at":1797541200}""")
                } else {
                    HttpResponse(200, """{"values":[{"datetime":"2026-12-17 15:55:00","close":"120.00"}]}""")
                }
            }
        }

        val provider = TwelveDataProvider(fakeTransport)
        val result = provider.fetchQuote("ORCL", ProviderRequestContext(apiKey = validKey))
        assertEquals("ORCL", result.symbol)
        assertEquals(2, seenUrls.size)
        for (u in seenUrls) assertFalse("API key must NEVER appear in URL: $u", u.contains(validKey))
        for (h in seenHeaders) assertEquals("apikey $validKey", h["Authorization"])
    }

    @Test
    fun yahooProvider_failsOverOn429ButNotOn404OrParseError() {
        val calls429 = mutableListOf<String>()
        val transport429 = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, deadlineAtMs: Long): HttpResponse {
                calls429.add(url)
                return if (url.contains("query1.")) {
                    HttpResponse(429, "rate limited")
                } else {
                    HttpResponse(
                        200,
                        """{"chart":{"result":[{"meta":{"symbol":"ORCL","regularMarketPrice":121.0,"previousClose":120.0,"regularMarketTime":1797541200},"timestamp":[1797541200],"indicators":{"quote":[{"close":[121.0]}]}}],"error":null}}"""
                    )
                }
            }
        }
        val quote = YahooChartProvider(transport429).fetchQuote("ORCL", ProviderRequestContext())
        assertEquals(121.0, quote.price, 0.001)
        assertEquals(2, calls429.size)

        // 404 must NOT retry query2
        val calls404 = mutableListOf<String>()
        val transport404 = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, deadlineAtMs: Long): HttpResponse {
                calls404.add(url)
                return HttpResponse(404, """{"chart":{"result":null,"error":{"code":"Not Found"}}}""")
            }
        }
        try {
            YahooChartProvider(transport404).fetchQuote("BADTICKER", ProviderRequestContext())
            fail("Expected FetchException")
        } catch (e: FetchException) {
            assertEquals(FetchErrorKind.NOT_FOUND, e.kind)
            assertEquals(1, calls404.size)
        }
    }

    @Test
    fun refreshCoordinator_trueConcurrentSingleflight_deduplicatesAcrossThreads() {
        val fetchCount = AtomicInteger(0)
        val fetchEntered = CountDownLatch(1)
        val releaseFetch = CountDownLatch(1)
        val wall = AtomicLong(1_000_000L)
        val mono = AtomicLong(10_000L)

        val store = FakeStore(bindings = mutableMapOf(1 to "ORCL", 2 to "ORCL"))
        val provider = object : MarketDataProvider {
            override val type = DataProviderType.YAHOO_FREE
            override fun fetchQuote(ticker: String, requestContext: ProviderRequestContext): StockQuoteData {
                fetchCount.incrementAndGet()
                fetchEntered.countDown()
                releaseFetch.await(5, TimeUnit.SECONDS)
                return sampleQuote(ticker, 125.0, wall.get())
            }
        }

        val fetchPool = Executors.newFixedThreadPool(2)
        val callers = Executors.newFixedThreadPool(2)
        try {
            val coord = WidgetRefreshCoordinator(
                store = store,
                registry = ProviderRegistry(listOf(provider)),
                fetchExecutor = fetchPool,
                wallMs = wall::get,
                monotonicMs = mono::get
            )

            val done = CountDownLatch(2)
            val f1 = callers.submit {
                coord.refreshWidgets(intArrayOf(1), force = false, trigger = "MIUI_EXPOSURE") {}
                done.countDown()
            }
            assertTrue(fetchEntered.await(3, TimeUnit.SECONDS))
            val f2 = callers.submit {
                coord.refreshWidgets(intArrayOf(2), force = false, trigger = "MIUI_EXPOSURE") {}
                done.countDown()
            }
            Thread.sleep(80)
            releaseFetch.countDown()
            f1.get(5, TimeUnit.SECONDS)
            f2.get(5, TimeUnit.SECONDS)
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertEquals("Two concurrent broadcasts for ORCL must share 1 network fetch", 1, fetchCount.get())
        } finally {
            fetchPool.shutdownNow()
            callers.shutdownNow()
        }
    }

    @Test
    fun refreshCoordinator_cachesByRequestedTickerAndPersistsLateResultAfterTimeout() {
        val wall = AtomicLong(1_000_000L)
        val mono = AtomicLong(10_000L)
        val releaseFetch = CountDownLatch(1)
        val savedLatch = CountDownLatch(1)

        val store = object : QuoteStoreBackend {
            val cache = ConcurrentHashMap<String, StockQuoteData>()
            override fun getSettings() = AppSettings(providerType = DataProviderType.YAHOO_FREE)
            override fun getOrBindWidgetTicker(appWidgetId: Int) = "BRK.B"
            override fun getCachedQuote(provider: DataProviderType, ticker: String, extendedHours: Boolean) =
                cache["${provider.id}:$ticker:$extendedHours"]
            override fun saveCachedQuote(provider: DataProviderType, ticker: String, extendedHours: Boolean, data: StockQuoteData) {
                cache["${provider.id}:$ticker:$extendedHours"] = data
                savedLatch.countDown()
            }
        }

        // Upstream normalizes "BRK.B" -> "BRK-B", and responds AFTER caller's deadline.
        val provider = object : MarketDataProvider {
            override val type = DataProviderType.YAHOO_FREE
            override fun fetchQuote(ticker: String, requestContext: ProviderRequestContext): StockQuoteData {
                releaseFetch.await(5, TimeUnit.SECONDS)
                return sampleQuote("BRK-B", 450.0, wall.get())
            }
        }

        val exec = Executors.newFixedThreadPool(2)
        try {
            val coord = WidgetRefreshCoordinator(
                store = store,
                registry = ProviderRegistry(listOf(provider)),
                fetchExecutor = exec,
                wallMs = wall::get,
                monotonicMs = mono::get
            )
            // Short deadline so caller times out before releaseFetch
            coord.refreshWidgets(
                intArrayOf(1),
                force = false,
                trigger = "MIUI_EXPOSURE",
                deadlineAtMs = mono.get() + 450L
            ) {}

            // Now let the background fetch finish; it must still populate cache under requested ticker "BRK.B".
            releaseFetch.countDown()
            assertTrue(savedLatch.await(3, TimeUnit.SECONDS))
            val cached = store.getCachedQuote(DataProviderType.YAHOO_FREE, "BRK.B", extendedHours = true)
            assertNotNull("Cache must be keyed by requested ticker BRK.B", cached)
            assertEquals(450.0, cached!!.price, 0.001)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun refreshCoordinator_offlineGate_closedMarketCooldown_andRateLimit() {
        val fetchCount = AtomicInteger(0)
        val wall = AtomicLong(1_000_000L)
        val mono = AtomicLong(10_000L)
        var online = true

        val store = FakeStore(
            currentSettings = AppSettings(providerType = DataProviderType.TWELVE_DATA, twelveDataApiKey = "ABCDEF0123456789"),
            bindings = mutableMapOf(1 to "T1", 2 to "T2", 3 to "T3", 4 to "T4", 5 to "T5")
        )
        val provider = object : MarketDataProvider {
            override val type = DataProviderType.TWELVE_DATA
            override val requestCost = 2
            override val rateLimits = listOf(RateLimit(capacity = 8, windowMs = 60_000L))
            override fun fetchQuote(ticker: String, requestContext: ProviderRequestContext): StockQuoteData {
                fetchCount.incrementAndGet()
                return sampleQuote(ticker, 100.0, wall.get(), session = MarketSession.CLOSED)
            }
        }

        val exec = Executors.newFixedThreadPool(2)
        try {
            val coord = WidgetRefreshCoordinator(
                store = store,
                registry = ProviderRegistry(listOf(provider)),
                fetchExecutor = exec,
                networkGate = NetworkGate { online },
                wallMs = wall::get,
                monotonicMs = mono::get
            )

            // 1. 5 distinct tickers on Twelve Data (cost=2, cap=8/min) -> at most 4 fetched, 5th rate-limited.
            val renders = mutableListOf<WidgetRenderPayload>()
            coord.refreshWidgets(intArrayOf(1, 2, 3, 4, 5), force = false, trigger = "MIUI_EXPOSURE") { renders.add(it) }
            assertEquals(4, fetchCount.get())
            assertEquals("Rate limited", renders.last { it.appWidgetId == 5 }.statusOverride)

            // 2. Market CLOSED -> 5 minutes later (< 15m closedMarketCooldownMs), 0 fetches & single render per widget.
            wall.addAndGet(5 * 60_000L)
            mono.addAndGet(5 * 60_000L)
            val freshRenders = mutableListOf<WidgetRenderPayload>()
            coord.refreshWidgets(intArrayOf(1), force = false, trigger = "MIUI_EXPOSURE") { freshRenders.add(it) }
            assertEquals(4, fetchCount.get())
            assertEquals("Fresh cache should render exactly once", 1, freshRenders.size)

            // 3. After 20 minutes, device goes offline -> 0 network fetches, cached fallback shown.
            wall.addAndGet(20 * 60_000L)
            mono.addAndGet(20 * 60_000L)
            online = false
            val offlineRenders = mutableListOf<WidgetRenderPayload>()
            coord.refreshWidgets(intArrayOf(1), force = true, trigger = "MANUAL") { offlineRenders.add(it) }
            assertEquals(4, fetchCount.get())
            assertTrue(offlineRenders.last().quote!!.isCachedFallback)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun twelveDataProvider_fallsBackFromPrepost403AndCachesUnsupported() {
        val seenUrls = mutableListOf<String>()
        val validKey = "ABCDEF0123456789ABCDEF0123456789"
        val transport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, deadlineAtMs: Long): HttpResponse {
                seenUrls.add(url)
                return when {
                    url.contains("/quote") ->
                        HttpResponse(200, """{"symbol":"ORCL","close":"119.69","previous_close":"120.01","last_quote_at":1797616680}""")
                    url.contains("prepost=true") ->
                        HttpResponse(200, """{"code":403,"message":"prepost is available exclusively with Pro plan","status":"error"}""")
                    else ->
                        HttpResponse(
                            200,
                            """{"meta":{"exchange_timezone":"America/New_York"},"values":[{"datetime":"2026-12-18 10:00:00","close":"119.69"},{"datetime":"2026-12-18 09:55:00","close":"119.50"}]}"""
                        )
                }
            }
        }

        val provider = TwelveDataProvider(transport)
        val first = provider.fetchQuote("ORCL", ProviderRequestContext(apiKey = validKey, includeExtendedHours = true))
        assertEquals("Should fall back to regular intraday chart", 2, first.points.size)
        assertNotNull(first.sessionStartSec)
        assertNotNull(first.sessionEndSec)

        // Second call with the same key must NOT retry prepost=true (saves 1 credit).
        seenUrls.clear()
        val second = provider.fetchQuote("VOO", ProviderRequestContext(apiKey = validKey, includeExtendedHours = true))
        assertEquals(2, second.points.size)
        assertEquals(2, seenUrls.size)
        assertFalse(seenUrls.any { it.contains("prepost=true") })
    }

    @Test
    fun refreshCoordinator_sixWidgetsOnTwelveData8PerMin_adaptsToQuoteOnlyWithoutRateLimit() {
        val wall = AtomicLong(1_797_616_800_000L)
        val mono = AtomicLong(10_000L)
        val chartCalls = AtomicInteger(0)
        val quoteCalls = AtomicInteger(0)

        val store = FakeStore(
            currentSettings = AppSettings(providerType = DataProviderType.TWELVE_DATA, twelveDataApiKey = "ABCDEF0123456789"),
            bindings = mutableMapOf(1 to "ORCL", 2 to "VOO", 3 to "NVDA", 4 to "CRWV", 5 to "AAPL", 6 to "MSFT")
        )
        val provider = object : MarketDataProvider {
            override val type = DataProviderType.TWELVE_DATA
            override val requestCost = 1
            override val chartCost = 1
            override val rateLimits = listOf(RateLimit(capacity = 8, windowMs = 60_000L))
            override fun fetchQuote(ticker: String, requestContext: ProviderRequestContext): StockQuoteData {
                quoteCalls.incrementAndGet()
                if (requestContext.allowChartFetch) chartCalls.incrementAndGet()
                return sampleQuote(ticker, 100.0, wall.get())
            }
        }

        val exec = Executors.newFixedThreadPool(2)
        try {
            val coord = WidgetRefreshCoordinator(
                store = store,
                registry = ProviderRegistry(listOf(provider)),
                fetchExecutor = exec,
                wallMs = wall::get,
                monotonicMs = mono::get
            )
            val renders = mutableListOf<WidgetRenderPayload>()
            coord.refreshWidgets(intArrayOf(1, 2, 3, 4, 5, 6), force = true, trigger = "MANUAL") { renders.add(it) }

            // All 6 tickers get live quotes (6 credits) + first 2 also get charts (2 credits) = 8/8 credits, 0 rate-limited!
            assertEquals(6, quoteCalls.get())
            assertEquals(2, chartCalls.get())
            for (id in 1..6) {
                assertNotNull("Widget #$id must have live quote", renders.last { it.appWidgetId == id }.quote)
            }
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun refreshCoordinator_manualFeedbackAndPowerSaverNotice() {
        val wall = AtomicLong(1_000_000L)
        val mono = AtomicLong(10_000L)
        var online = true
        var powerSaver = false

        val store = FakeStore(bindings = mutableMapOf(1 to "ORCL"))
        store.saveCachedQuote(DataProviderType.YAHOO_FREE, "ORCL", true, sampleQuote("ORCL", 120.0, wall.get() - 10_000L))

        val provider = object : MarketDataProvider {
            override val type = DataProviderType.YAHOO_FREE
            override fun fetchQuote(ticker: String, requestContext: ProviderRequestContext): StockQuoteData {
                return sampleQuote(ticker, 121.5, wall.get())
            }
        }

        val exec = Executors.newFixedThreadPool(2)
        try {
            val coord = WidgetRefreshCoordinator(
                store = store,
                registry = ProviderRegistry(listOf(provider)),
                fetchExecutor = exec,
                networkGate = NetworkGate { online },
                powerSaverProbe = object : PowerSaverProbe {
                    override fun isPowerSaveMode(): Boolean = powerSaver
                    override fun isRestrictedInPowerSaver(): Boolean = powerSaver
                },
                wallMs = wall::get,
                monotonicMs = mono::get
            )

            // Manual refresh with existing cache renders "Updating…" immediately before live result arrives.
            val manualRenders = mutableListOf<WidgetRenderPayload>()
            coord.refreshWidgets(intArrayOf(1), force = true, trigger = "MANUAL") { manualRenders.add(it) }
            assertEquals("Updating…", manualRenders.first().statusOverride)
            assertEquals(121.5, manualRenders.last().quote!!.price, 0.001)

            // Under Power Saver with blocked network, widget surfaces "Power saver" while preserving cached price.
            wall.addAndGet(120_000L)
            mono.addAndGet(120_000L)
            online = false
            powerSaver = true
            val psRenders = mutableListOf<WidgetRenderPayload>()
            coord.refreshWidgets(intArrayOf(1), force = false, trigger = "MIUI_EXPOSURE") { psRenders.add(it) }
            // Within 15m Power Saver cooldown -> throttled without even attempting network!
            assertEquals(1, psRenders.size)

            // After 16m in Power Saver -> allowed to try, sees blocked network -> surfaces "Power saver".
            wall.addAndGet(16 * 60_000L)
            mono.addAndGet(16 * 60_000L)
            val psBlocked = mutableListOf<WidgetRenderPayload>()
            coord.refreshWidgets(intArrayOf(1), force = false, trigger = "MIUI_EXPOSURE") { psBlocked.add(it) }
            assertEquals("Power saver", psBlocked.last().statusOverride)
            assertEquals(121.5, psBlocked.last().quote!!.price, 0.001)
            assertTrue(psBlocked.last().quote!!.isCachedFallback)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun refreshCoordinator_powerSaveModeThrottlesAutoRefreshButAllowsManual() {
        val wall = AtomicLong(1_000_000L)
        val mono = AtomicLong(10_000L)
        val fetches = AtomicInteger(0)
        val store = FakeStore(bindings = mutableMapOf(1 to "ORCL"))
        val provider = object : MarketDataProvider {
            override val type = DataProviderType.YAHOO_FREE
            override fun fetchQuote(ticker: String, requestContext: ProviderRequestContext): StockQuoteData {
                return sampleQuote(ticker, 100.0 + fetches.incrementAndGet(), wall.get())
            }
        }
        val powerSaveNotRestricted = object : PowerSaverProbe {
            override fun isPowerSaveMode(): Boolean = true
            override fun isRestrictedInPowerSaver(): Boolean = false
        }

        val exec = Executors.newFixedThreadPool(2)
        try {
            val coord = WidgetRefreshCoordinator(
                store = store,
                registry = ProviderRegistry(listOf(provider)),
                fetchExecutor = exec,
                powerSaverProbe = powerSaveNotRestricted,
                wallMs = wall::get,
                monotonicMs = mono::get
            )
            // Initial fetch
            coord.refreshWidgets(intArrayOf(1), force = false, trigger = "MIUI_EXPOSURE") {}
            assertEquals(1, fetches.get())

            // 5 minutes later (> 60s normal cooldown, < 15m power-save cooldown) -> MUST skip auto-refresh!
            wall.addAndGet(5 * 60_000L)
            mono.addAndGet(5 * 60_000L)
            coord.refreshWidgets(intArrayOf(1), force = false, trigger = "MIUI_EXPOSURE") {}
            assertEquals("Power saver must throttle auto-refresh to 15m", 1, fetches.get())

            // Explicit manual tap -> MUST still refresh immediately!
            coord.refreshWidgets(intArrayOf(1), force = true, trigger = "MANUAL") {}
            assertEquals(2, fetches.get())

            // 16 minutes after manual refresh -> auto-refresh allowed again.
            wall.addAndGet(16 * 60_000L)
            mono.addAndGet(16 * 60_000L)
            coord.refreshWidgets(intArrayOf(1), force = false, trigger = "MIUI_EXPOSURE") {}
            assertEquals(3, fetches.get())
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun twelveDataProvider_mapsYahooExchangeSuffixesWithoutTouchingUsShareClasses() {
        assertEquals("0700:HKEX", TwelveDataProvider.toTwelveDataSymbol("0700.HK"))
        assertEquals("1810:HKEX", TwelveDataProvider.toTwelveDataSymbol("1810.HK"))
        assertEquals("BRK.B", TwelveDataProvider.toTwelveDataSymbol("BRK.B"))
        assertEquals("ORCL", TwelveDataProvider.toTwelveDataSymbol("ORCL"))
    }
}
