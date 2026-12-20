package dev.xiaomi.stockwidget.data

import dev.xiaomi.stockwidget.model.ChartPoint
import dev.xiaomi.stockwidget.model.MarketSession
import dev.xiaomi.stockwidget.model.StockQuoteData
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

object StockParsers {

    private const val DAY_SEC = 86_400L
    private const val PERIOD_SLACK_SEC = 3_600L
    private const val US_EASTERN = "America/New_York"

    private class Periods(
        val preStart: Long?,
        val regStart: Long?,
        val regEnd: Long?,
        val postEnd: Long?
    ) {
        fun shiftedBy(sec: Long) = Periods(
            preStart?.plus(sec), regStart?.plus(sec), regEnd?.plus(sec), postEnd?.plus(sec)
        )
    }

    fun parseYahooChart(
        jsonBody: String,
        fallbackSymbol: String,
        includeExtendedHours: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): StockQuoteData {
        val nowSec = nowMs / 1000L
        val root = JSONObject(jsonBody)
        val chart = root.getJSONObject("chart")
        val error = chart.optJSONObject("error")
        if (error != null) {
            val code = error.optString("code", "")
            val kind = if (code.equals("Not Found", ignoreCase = true)) FetchErrorKind.NOT_FOUND else FetchErrorKind.PARSE
            throw FetchException(kind, error.optString("description", "Yahoo chart error"))
        }
        val results = chart.optJSONArray("result")
        if (results == null || results.length() == 0) {
            throw FetchException(FetchErrorKind.NOT_FOUND, "No chart result for $fallbackSymbol")
        }
        val result = results.getJSONObject(0)
        val meta = result.getJSONObject("meta")

        val symbol = meta.optString("symbol", fallbackSymbol).ifBlank { fallbackSymbol }.uppercase(Locale.US)
        val regularPrice = meta.optDouble("regularMarketPrice", Double.NaN)
        if (regularPrice.isNaN() || regularPrice.isInfinite() || regularPrice <= 0.0) {
            throw FetchException(FetchErrorKind.PARSE, "Missing regularMarketPrice for $symbol")
        }

        val prevClose = positiveOrNull(meta, "previousClose")
            ?: positiveOrNull(meta, "chartPreviousClose")
            ?: regularPrice

        val regularMarketTime = meta.optLong("regularMarketTime", nowSec)
        val delayMinutes = meta.optInt("exchangeDataDelayedBy", 0).coerceIn(0, 24 * 60)
        val currency = meta.optString("currency", "").trim().takeIf { it.isNotEmpty() && it.length <= 8 }
        val exchangeTz = meta.optString("exchangeTimezoneName", "").trim().ifBlank { null }

        val tp = meta.optJSONObject("currentTradingPeriod")
        val current = Periods(
            preStart = tp?.optJSONObject("pre")?.optLong("start", -1L)?.takeIf { it > 0 },
            regStart = tp?.optJSONObject("regular")?.optLong("start", -1L)?.takeIf { it > 0 },
            regEnd = tp?.optJSONObject("regular")?.optLong("end", -1L)?.takeIf { it > 0 },
            postEnd = tp?.optJSONObject("post")?.optLong("end", -1L)?.takeIf { it > 0 }
        )

        val samples = ArrayList<Pair<Long, Double>>()
        val timestamps = result.optJSONArray("timestamp")
        val closes = result.optJSONObject("indicators")
            ?.optJSONArray("quote")
            ?.optJSONObject(0)
            ?.optJSONArray("close")
        if (timestamps != null && closes != null) {
            val n = minOf(timestamps.length(), closes.length())
            for (i in 0 until n) {
                if (closes.isNull(i)) continue
                val p = closes.optDouble(i, Double.NaN)
                val t = timestamps.optLong(i, -1L)
                if (!p.isNaN() && !p.isInfinite() && p > 0.0 && t > 0L) samples.add(t to p)
            }
        }

        // On weekends/holidays Yahoo's currentTradingPeriod may describe a different day than the
        // returned bars. Align the periods to the bars' day (whole-day shift) before classifying.
        val periods = alignPeriodsToBars(current, samples.lastOrNull()?.first)
        val regStart = periods.regStart
        val regEnd = periods.regEnd

        val rawPoints = samples.map { (t, p) ->
            val isExt = (regStart != null && t < regStart) || (regEnd != null && t > regEnd)
            ChartPoint(t, p, isExtended = isExt)
        }

        // Robinhood-style display window:
        // - regular session started + extended enabled: regular open .. live post-market,
        //   so thin 4am pre-market doesn't compress the main curve;
        // - still pre-market: show pre-market points.
        val hasRegularOrPost = regStart != null && rawPoints.any { it.epochSec >= regStart }
        val displayPoints = when {
            !includeExtendedHours && regStart != null && regEnd != null ->
                rawPoints.filter { it.epochSec in regStart..regEnd }
            includeExtendedHours && regStart != null && hasRegularOrPost ->
                rawPoints.filter { it.epochSec >= regStart }
            else -> rawPoints
        }.ifEmpty { rawPoints }

        val latestPoint = displayPoints.lastOrNull()
        val liveExtendedPoint = latestPoint?.takeIf {
            includeExtendedHours && it.isExtended && it.epochSec > regularMarketTime
        }

        val fulldayPrice = positiveOrNull(meta, "fulldayPrice")

        // Prefer the latest extended-hours bar so the price matches the chart tip and doesn't snap
        // back to regularMarketPrice when Yahoo resets meta.fulldayPrice at 8:00 PM ET.
        val effectivePrice = when {
            liveExtendedPoint != null -> liveExtendedPoint.price
            includeExtendedHours && fulldayPrice != null && regEnd != null && nowSec > regEnd -> fulldayPrice
            else -> regularPrice
        }
        val effectiveQuoteEpochSec = liveExtendedPoint?.epochSec ?: regularMarketTime

        val windowStart = if (includeExtendedHours) current.preStart ?: current.regStart else current.regStart
        val windowEnd = if (includeExtendedHours) current.postEnd ?: current.regEnd else current.regEnd
        val inWindow = windowStart != null && windowEnd != null && nowSec in windowStart..windowEnd

        val session = when {
            windowStart != null && windowEnd != null && !inWindow -> MarketSession.CLOSED
            regStart != null && regEnd != null && nowSec in regStart..regEnd -> MarketSession.REGULAR
            liveExtendedPoint != null -> MarketSession.EXTENDED
            inWindow -> MarketSession.EXTENDED
            else -> MarketSession.CLOSED
        }

        val sessionStartSec = when {
            hasRegularOrPost -> regStart
            periods.preStart != null -> periods.preStart
            else -> displayPoints.firstOrNull()?.epochSec
        }
        val sessionEndSec = when {
            liveExtendedPoint != null && periods.postEnd != null -> periods.postEnd
            hasRegularOrPost && regEnd != null -> regEnd
            !hasRegularOrPost && regStart != null && periods.preStart != null -> regStart
            else -> displayPoints.lastOrNull()?.epochSec
        }

        val change = effectivePrice - prevClose
        val changePct = if (prevClose > 0.0) (change / prevClose) * 100.0 else 0.0

        return StockQuoteData(
            symbol = symbol,
            price = effectivePrice,
            previousClose = prevClose,
            change = change,
            changePercent = changePct,
            quoteEpochSec = effectiveQuoteEpochSec,
            fetchedAtMs = nowMs,
            points = displayPoints,
            sessionStartSec = sessionStartSec,
            sessionEndSec = sessionEndSec,
            regularEndSec = regEnd,
            marketSession = session,
            delayMinutes = delayMinutes,
            isCachedFallback = false,
            currency = currency,
            tradingWindowStartSec = windowStart,
            tradingWindowEndSec = windowEnd,
            exchangeTimezone = exchangeTz
        )
    }

    private fun alignPeriodsToBars(p: Periods, lastBarSec: Long?): Periods {
        val anchorStart = p.preStart ?: p.regStart ?: return p
        val anchorEnd = p.postEnd ?: p.regEnd ?: return p
        if (lastBarSec == null) return p
        if (lastBarSec >= anchorStart - PERIOD_SLACK_SEC && lastBarSec <= anchorEnd + PERIOD_SLACK_SEC) return p
        val dayShift = Math.floorDiv(lastBarSec - anchorStart, DAY_SEC)
        return p.shiftedBy(dayShift * DAY_SEC)
    }

    private fun positiveOrNull(obj: JSONObject, key: String): Double? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.optDouble(key, Double.NaN)
        return v.takeIf { !it.isNaN() && !it.isInfinite() && it > 0.0 }
    }

    fun parseTwelveData(
        quoteJson: String,
        seriesJson: String?,
        fallbackSymbol: String,
        nowMs: Long = System.currentTimeMillis()
    ): StockQuoteData {
        val q = JSONObject(quoteJson)
        if (q.optString("status") == "error") {
            throw twelveError(q)
        }

        val symbol = q.optString("symbol", fallbackSymbol).ifBlank { fallbackSymbol }.uppercase(Locale.US)
        val price = q.optString("close", "").toDoubleOrNull()?.takeIf { it > 0.0 && !it.isInfinite() }
            ?: q.optString("price", "").toDoubleOrNull()?.takeIf { it > 0.0 && !it.isInfinite() }
            ?: throw FetchException(FetchErrorKind.PARSE, "Missing price in Twelve Data quote for $symbol")

        val prevClose = q.optString("previous_close", "").toDoubleOrNull()?.takeIf { it > 0.0 } ?: price
        val change = q.optString("change", "").toDoubleOrNull() ?: (price - prevClose)
        val changePct = q.optString("percent_change", "").toDoubleOrNull()
            ?: if (prevClose > 0.0) (change / prevClose) * 100.0 else 0.0
        // `timestamp` is the candle open (start of day for 1day); `last_quote_at` is the actual last tick.
        val quoteEpochSec = q.optLong("last_quote_at", 0L).takeIf { it > 0 }
            ?: q.optLong("timestamp", 0L).takeIf { it > 0 }
            ?: (nowMs / 1000L)
        val currency = q.optString("currency", "").trim().takeIf { it.isNotEmpty() && it.length <= 8 }
        val isMarketOpen: Boolean? = if (q.has("is_market_open") && !q.isNull("is_market_open")) {
            q.optBoolean("is_market_open")
        } else {
            null
        }

        val points = ArrayList<ChartPoint>()
        var sessionStartSec: Long? = null
        var sessionEndSec: Long? = null
        var regularEndSec: Long? = null
        var exchangeTz: String? = null
        if (!seriesJson.isNullOrBlank()) {
            val sObj = runCatching { JSONObject(seriesJson) }.getOrNull()
            if (sObj != null && sObj.optString("status") != "error") {
                val tzId = sObj.optJSONObject("meta")?.optString("exchange_timezone", "")?.ifBlank { null }
                    ?: US_EASTERN
                exchangeTz = tzId
                val tz = TimeZone.getTimeZone(tzId)
                val isUsEastern = tz.id == US_EASTERN
                val values = sObj.optJSONArray("values")
                if (values != null && values.length() > 0) {
                    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = tz }
                    val lastDate = values.getJSONObject(0).optString("datetime", "").take(10)
                    for (i in values.length() - 1 downTo 0) {
                        val item = values.optJSONObject(i) ?: continue
                        val dt = item.optString("datetime", "")
                        if (lastDate.length == 10 && !dt.startsWith(lastDate)) continue
                        val c = item.optString("close", "").toDoubleOrNull()?.takeIf { it > 0.0 } ?: continue
                        val epoch = runCatching { fmt.parse(dt)?.time }.getOrNull()?.div(1000L) ?: continue
                        points.add(ChartPoint(epoch, c, isExtended = isUsEastern && isOutsideUsRegular(dt)))
                    }
                    if (isUsEastern && lastDate.length == 10 && points.isNotEmpty()) {
                        val regStart = runCatching { fmt.parse("$lastDate 09:30:00")?.time }.getOrNull()?.div(1000L)
                        val regEnd = runCatching { fmt.parse("$lastDate 16:00:00")?.time }.getOrNull()?.div(1000L)
                        val postEnd = runCatching { fmt.parse("$lastDate 20:00:00")?.time }.getOrNull()?.div(1000L)
                        if (regStart != null && regEnd != null) {
                            sessionStartSec = regStart
                            regularEndSec = regEnd
                            sessionEndSec = if (points.last().isExtended && postEnd != null) postEnd else regEnd
                        }
                    }
                }
            }
        }

        val session = when {
            isMarketOpen == false -> MarketSession.CLOSED
            points.lastOrNull()?.isExtended == true -> MarketSession.EXTENDED
            else -> MarketSession.REGULAR
        }

        return StockQuoteData(
            symbol = symbol,
            price = price,
            previousClose = prevClose,
            change = change,
            changePercent = changePct,
            quoteEpochSec = quoteEpochSec,
            fetchedAtMs = nowMs,
            points = points,
            sessionStartSec = sessionStartSec,
            sessionEndSec = sessionEndSec,
            regularEndSec = regularEndSec,
            marketSession = session,
            delayMinutes = 0,
            isCachedFallback = false,
            currency = currency,
            exchangeTimezone = exchangeTz
        )
    }

    /** "yyyy-MM-dd HH:mm:ss" in exchange-local time; US regular session is 09:30–16:00. */
    private fun isOutsideUsRegular(dt: String): Boolean {
        if (dt.length < 16) return false
        val hh = dt.substring(11, 13).toIntOrNull() ?: return false
        val mm = dt.substring(14, 16).toIntOrNull() ?: return false
        val minutes = hh * 60 + mm
        return minutes < 9 * 60 + 30 || minutes >= 16 * 60
    }

    private fun twelveError(q: JSONObject): FetchException {
        val code = q.optInt("code", 0)
        val kind = when (code) {
            401 -> FetchErrorKind.AUTH
            403 -> FetchErrorKind.PLAN_LIMITED
            400, 404 -> FetchErrorKind.NOT_FOUND
            429 -> FetchErrorKind.RATE_LIMITED
            in 500..599 -> FetchErrorKind.SERVER
            else -> FetchErrorKind.CLIENT
        }
        // Upstream message may echo request details; keep it out of UI/logs beyond the code.
        return FetchException(kind, "Twelve Data error code=$code")
    }
}
