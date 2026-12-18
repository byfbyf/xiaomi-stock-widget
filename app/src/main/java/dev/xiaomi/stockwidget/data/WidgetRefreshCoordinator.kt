package dev.xiaomi.stockwidget.data

import dev.xiaomi.stockwidget.model.DataProviderType
import dev.xiaomi.stockwidget.model.MarketSession
import dev.xiaomi.stockwidget.model.StockQuoteData
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

data class WidgetRenderPayload(
    val appWidgetId: Int,
    val ticker: String,
    val quote: StockQuoteData?,
    val statusOverride: String?
)

/**
 * Sliding-window client-side rate limiter per provider (protects Twelve Data's 8/min & 800/day
 * free quota and prevents Yahoo hammering).
 */
internal class ProviderRateLimiter(
    private val monotonicMs: () -> Long = Clocks.monotonicMs
) {
    private val windows = HashMap<Pair<DataProviderType, Long>, ArrayDeque<Long>>()

    @Synchronized
    fun tryAcquire(provider: DataProviderType, cost: Int, limits: List<RateLimit>): Boolean {
        if (limits.isEmpty() || cost <= 0) return true
        val now = monotonicMs()
        // Check all windows before consuming any units.
        for (limit in limits) {
            val deque = windows.getOrPut(provider to limit.windowMs) { ArrayDeque() }
            while (true) {
                val first = deque.peekFirst() ?: break
                if (now - first >= limit.windowMs) deque.removeFirst() else break
            }
            if (deque.size + cost > limit.capacity) return false
        }
        for (limit in limits) {
            val deque = windows.getValue(provider to limit.windowMs)
            repeat(cost) { deque.addLast(now) }
        }
        return true
    }
}

/**
 * Pure JVM-testable refresh coordinator for `:widgetProvider`.
 *
 * Design guarantees:
 * - Singleflight coalescing across both batched widgets and concurrent broadcasts (1 network fetch -> N renders).
 * - End-to-end monotonic deadline ([deadlineAtMs]) computed at `onReceive` so `goAsync()` stays well below 10s ANR.
 * - Battery-aware cooldown: 60s during active market hours, 15m when market is closed, 5s manual debounce.
 * - Offline short-circuit via [NetworkGate] (no radio wakeup / DNS wait when offline).
 * - Per-provider rate limiting + exponential failure backoff (negative cache) to protect quotas & battery.
 * - Late-arriving fetches still populate the disk cache so upstream quota is never wasted.
 * - Skips redundant second render when cache is already fresh.
 */
class WidgetRefreshCoordinator(
    private val store: QuoteStoreBackend,
    private val registry: ProviderRegistry,
    private val fetchExecutor: ExecutorService,
    private val networkGate: NetworkGate = NetworkGate.ALWAYS_ONLINE,
    private val wallMs: () -> Long = Clocks.wallMs,
    private val monotonicMs: () -> Long = Clocks.monotonicMs,
    private val exposureCooldownMs: Long = 60_000L,
    private val closedMarketCooldownMs: Long = 15 * 60_000L,
    private val manualDebounceMs: Long = 5_000L,
    private val defaultDeadlineBudgetMs: Long = 7_500L
) {
    companion object {
        private const val BASE_BACKOFF_MS = 30_000L
        private const val MAX_BACKOFF_MS = 10 * 60_000L
        private const val RATE_LIMIT_BACKOFF_MS = 65_000L
        private const val NOT_FOUND_BACKOFF_MS = 15 * 60_000L
        private const val MIN_FETCH_WINDOW_MS = 400L
        private const val MAX_FAILURE_ENTRIES = 64
    }

    private sealed class FetchOutcome {
        data class Ok(val data: StockQuoteData) : FetchOutcome()
        data class Err(val kind: FetchErrorKind, val message: String) : FetchOutcome()
    }

    private data class FailureRecord(val failures: Int, val retryAfterMonotonicMs: Long, val kind: FetchErrorKind)

    private val inFlight = ConcurrentHashMap<String, CompletableFuture<FetchOutcome>>()
    private val failures = ConcurrentHashMap<String, FailureRecord>()
    private val rateLimiter = ProviderRateLimiter(monotonicMs)

    fun refreshWidgets(
        appWidgetIds: IntArray,
        force: Boolean,
        trigger: String,
        deadlineAtMs: Long = monotonicMs() + defaultDeadlineBudgetMs,
        onRender: (WidgetRenderPayload) -> Unit
    ) {
        if (appWidgetIds.isEmpty()) return
        val settings = store.getSettings()
        val provider = registry.get(settings.providerType)
        val ext = settings.includeExtendedHours
        val nowWall = wallMs()
        val nowMono = monotonicMs()

        val byTicker = LinkedHashMap<String, MutableList<Int>>()
        val cachedByTicker = HashMap<String, StockQuoteData?>()

        for (id in appWidgetIds) {
            val ticker = store.getOrBindWidgetTicker(id)
            byTicker.getOrPut(ticker) { ArrayList() }.add(id)
            if (!cachedByTicker.containsKey(ticker)) {
                cachedByTicker[ticker] = store.getCachedQuote(settings.providerType, ticker, ext)
            }
        }

        val bypassCooldown = trigger == "CONFIG_UPDATED" || trigger == "PIN_SUCCESS"
        val online = networkGate.isOnline()

        val tickersToFetch = ArrayList<String>()
        val immediateFallback = HashMap<String, String>() // ticker -> shortStatus when no network fetch will run

        for ((ticker, _) in byTicker) {
            val cached = cachedByTicker[ticker]
            val key = cacheKey(settings.providerType, ticker, ext)

            if (!bypassCooldown && cached != null) {
                val cooldown = computeCooldownMs(cached, force, nowWall)
                if (nowWall - cached.fetchedAtMs < cooldown) {
                    continue
                }
            }

            if (!online) {
                immediateFallback[ticker] = "Offline"
                continue
            }

            // Negative-cache / backoff check (manual force refresh overrides transient backoff,
            // except rate-limit/not-found unless config changed).
            val fail = failures[key]
            if (!bypassCooldown && fail != null && nowMono < fail.retryAfterMonotonicMs) {
                if (!force || fail.kind == FetchErrorKind.RATE_LIMITED) {
                    immediateFallback[ticker] = shortErrorStatus(fail.kind)
                    continue
                }
            }

            if (deadlineAtMs - monotonicMs() < MIN_FETCH_WINDOW_MS) {
                immediateFallback[ticker] = "Offline"
                continue
            }

            tickersToFetch.add(ticker)
        }

        // First render pass:
        // - Fresh tickers: render cached once and done.
        // - Offline/backed-off tickers: render cached fallback (or status) once and done.
        // - Tickers about to fetch: render cached (or Loading…) immediately so the card is never blank.
        for ((ticker, ids) in byTicker) {
            val cached = cachedByTicker[ticker]
            val fallbackStatus = immediateFallback[ticker]
            for (id in ids) {
                when {
                    fallbackStatus != null && cached != null -> onRender(
                        WidgetRenderPayload(id, ticker, cached.copy(isCachedFallback = true), statusOverride = null)
                    )
                    fallbackStatus != null -> onRender(
                        WidgetRenderPayload(id, ticker, null, statusOverride = fallbackStatus)
                    )
                    cached != null -> onRender(
                        WidgetRenderPayload(id, ticker, cached, statusOverride = null)
                    )
                    else -> onRender(
                        WidgetRenderPayload(id, ticker, null, statusOverride = "Loading…")
                    )
                }
            }
        }

        if (tickersToFetch.isEmpty()) return

        val reqCtx = ProviderRequestContext(
            apiKey = settings.twelveDataApiKey,
            includeExtendedHours = ext,
            deadlineAtMs = deadlineAtMs
        )

        val futures = ArrayList<Pair<String, CompletableFuture<FetchOutcome>>>(tickersToFetch.size)
        for (ticker in tickersToFetch) {
            val key = cacheKey(settings.providerType, ticker, ext)
            val created = CompletableFuture<FetchOutcome>()
            val existing = inFlight.putIfAbsent(key, created)
            val future = if (existing != null) {
                existing
            } else {
                if (!rateLimiter.tryAcquire(provider.type, provider.requestCost, provider.rateLimits)) {
                    inFlight.remove(key, created)
                    recordFailure(key, FetchErrorKind.RATE_LIMITED)
                    created.complete(FetchOutcome.Err(FetchErrorKind.RATE_LIMITED, "Rate limit reached"))
                    created
                } else {
                    try {
                        fetchExecutor.execute {
                            try {
                                val data = provider.fetchQuote(ticker, reqCtx)
                                // Always persist on completion even if the caller already timed out (M3).
                                store.saveCachedQuote(settings.providerType, ticker, ext, data)
                                failures.remove(key)
                                created.complete(FetchOutcome.Ok(data))
                            } catch (e: Exception) {
                                val fe = FetchErrors.classify(e)
                                recordFailure(key, fe.kind)
                                created.complete(FetchOutcome.Err(fe.kind, fe.message ?: fe.kind.name))
                            } finally {
                                inFlight.remove(key, created)
                            }
                        }
                    } catch (e: Exception) {
                        inFlight.remove(key, created)
                        created.complete(FetchOutcome.Err(FetchErrorKind.CLIENT, e.javaClass.simpleName))
                    }
                    created
                }
            }
            futures.add(ticker to future)
        }

        for ((ticker, future) in futures) {
            val remainingMs = (deadlineAtMs - monotonicMs()).coerceAtLeast(1L)
            val outcome = try {
                future.get(remainingMs, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                FetchOutcome.Err(FetchErrorKind.TIMEOUT, "Deadline exceeded")
            }

            val widgetIds = byTicker[ticker].orEmpty()
            val cached = cachedByTicker[ticker]

            when (outcome) {
                is FetchOutcome.Ok -> {
                    for (id in widgetIds) {
                        onRender(WidgetRenderPayload(id, ticker, outcome.data, statusOverride = null))
                    }
                }
                is FetchOutcome.Err -> {
                    for (id in widgetIds) {
                        if (cached != null) {
                            onRender(
                                WidgetRenderPayload(
                                    appWidgetId = id,
                                    ticker = ticker,
                                    quote = cached.copy(isCachedFallback = true),
                                    statusOverride = null
                                )
                            )
                        } else {
                            onRender(
                                WidgetRenderPayload(
                                    appWidgetId = id,
                                    ticker = ticker,
                                    quote = null,
                                    statusOverride = shortErrorStatus(outcome.kind)
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    private fun computeCooldownMs(cached: StockQuoteData, force: Boolean, nowWallMs: Long): Long {
        if (force) return manualDebounceMs
        val nowSec = nowWallMs / 1000L
        val winStart = cached.tradingWindowStartSec
        val winEnd = cached.tradingWindowEndSec
        val marketClosed = when {
            winStart != null && winEnd != null -> nowSec !in winStart..winEnd
            else -> cached.marketSession == MarketSession.CLOSED
        }
        return if (marketClosed) closedMarketCooldownMs else exposureCooldownMs
    }

    private fun recordFailure(key: String, kind: FetchErrorKind) {
        if (failures.size >= MAX_FAILURE_ENTRIES) failures.clear()
        val now = monotonicMs()
        val prev = failures[key]
        val count = (prev?.failures ?: 0) + 1
        val backoffMs = when (kind) {
            FetchErrorKind.RATE_LIMITED -> RATE_LIMIT_BACKOFF_MS
            FetchErrorKind.NOT_FOUND -> NOT_FOUND_BACKOFF_MS
            FetchErrorKind.MISSING_KEY, FetchErrorKind.AUTH -> BASE_BACKOFF_MS
            else -> (BASE_BACKOFF_MS shl (count - 1).coerceAtMost(5)).coerceAtMost(MAX_BACKOFF_MS)
        }
        failures[key] = FailureRecord(count, now + backoffMs, kind)
    }

    private fun shortErrorStatus(kind: FetchErrorKind): String = when (kind) {
        FetchErrorKind.MISSING_KEY -> "Set API key"
        FetchErrorKind.AUTH -> "Invalid key"
        FetchErrorKind.NOT_FOUND -> "Not found"
        FetchErrorKind.RATE_LIMITED -> "Rate limited"
        else -> "Offline"
    }

    private fun cacheKey(provider: DataProviderType, ticker: String, ext: Boolean): String =
        "${provider.id}:$ticker:${if (ext) "x" else "r"}"
}
