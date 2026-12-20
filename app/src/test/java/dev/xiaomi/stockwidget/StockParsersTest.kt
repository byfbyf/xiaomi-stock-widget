package dev.xiaomi.stockwidget

import dev.xiaomi.stockwidget.data.FetchErrorKind
import dev.xiaomi.stockwidget.data.FetchException
import dev.xiaomi.stockwidget.data.StockParsers
import dev.xiaomi.stockwidget.model.ApiKeySanitizer
import dev.xiaomi.stockwidget.model.MarketSession
import dev.xiaomi.stockwidget.model.StockQuoteData
import dev.xiaomi.stockwidget.model.TickerSanitizer
import dev.xiaomi.stockwidget.widget.MarketCalendar
import dev.xiaomi.stockwidget.widget.WidgetFormatting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class StockParsersTest {

    @Test
    fun tickerSanitizer_normalizesAndRejectsInvalid() {
        assertEquals("ORCL", TickerSanitizer.normalize(" orcl "))
        assertEquals("BRK.B", TickerSanitizer.normalize("brk.b"))
        assertEquals("^GSPC", TickerSanitizer.normalize("^gspc"))
        assertNull(TickerSanitizer.normalize(""))
        assertNull(TickerSanitizer.normalize("ORCL;DROP"))
        assertNull(TickerSanitizer.normalize("TOOLONGTICKER123"))
    }

    @Test
    fun apiKeySanitizer_rejectsHeaderInjectionAndMasks() {
        assertEquals("abcdef0123456789", ApiKeySanitizer.normalize("  abcdef0123456789 "))
        assertNull(ApiKeySanitizer.normalize("short"))
        assertNull(ApiKeySanitizer.normalize("abcdef0123456789\r\nX-Evil: 1"))
        assertNull(ApiKeySanitizer.normalize("abcdef0123456789 with spaces"))
        assertEquals("••••6789", ApiKeySanitizer.mask("abcdef0123456789"))
    }

    @Test
    fun parseYahooChart_regularHours_handlesNullClosesAndCurrency() {
        val sample = """
            {
              "chart": {
                "result": [{
                  "meta": {
                    "symbol": "1810.HK",
                    "currency": "HKD",
                    "regularMarketPrice": 32.50,
                    "chartPreviousClose": 31.00,
                    "previousClose": 31.00,
                    "regularMarketTime": 1797541200,
                    "exchangeDataDelayedBy": 15,
                    "currentTradingPeriod": {
                      "pre": { "start": 1797498000, "end": 1797517800 },
                      "regular": { "start": 1797517800, "end": 1797541200 },
                      "post": { "start": 1797541200, "end": 1797555600 }
                    }
                  },
                  "timestamp": [1797517800, 1797518100, 1797541200],
                  "indicators": {
                    "quote": [{ "close": [31.50, null, 32.50] }]
                  }
                }],
                "error": null
              }
            }
        """.trimIndent()

        val parsed = StockParsers.parseYahooChart(sample, "1810.HK", includeExtendedHours = true, nowMs = 1_797_541_200_000L)
        assertEquals("1810.HK", parsed.symbol)
        assertEquals("HKD", parsed.currency)
        assertEquals(32.50, parsed.price, 0.001)
        assertEquals(1.50, parsed.change, 0.001)
        assertEquals(2, parsed.points.size)
        assertEquals(MarketSession.REGULAR, parsed.marketSession)
        assertEquals("HK$32.50", WidgetFormatting.formatPrice(parsed.price, parsed.currency))
        assertEquals("+HK$1.50 (+4.84%)", WidgetFormatting.formatChange(parsed.change, parsed.changePercent, parsed.currency))
    }

    @Test
    fun parseYahooChart_afterHours_usesExtendedTipAndMarksExtendedPoints() {
        val sample = """
            {
              "chart": {
                "result": [{
                  "meta": {
                    "symbol": "ORCL",
                    "regularMarketPrice": 120.01,
                    "fulldayPrice": 117.97,
                    "chartPreviousClose": 112.42,
                    "previousClose": 112.42,
                    "regularMarketTime": 1797541200,
                    "currentTradingPeriod": {
                      "pre": { "start": 1797498000, "end": 1797517800 },
                      "regular": { "start": 1797517800, "end": 1797541200 },
                      "post": { "start": 1797541200, "end": 1797555600 }
                    }
                  },
                  "timestamp": [1797500000, 1797517800, 1797541200, 1797545000],
                  "indicators": {
                    "quote": [{ "close": [114.68, 117.37, 120.01, 117.97] }]
                  }
                }],
                "error": null
              }
            }
        """.trimIndent()

        val parsed = StockParsers.parseYahooChart(sample, "ORCL", includeExtendedHours = true, nowMs = 1_797_545_100_000L)
        assertEquals(117.97, parsed.price, 0.001)
        assertEquals(1797545000L, parsed.quoteEpochSec)
        assertEquals(MarketSession.EXTENDED, parsed.marketSession)
        assertEquals(3, parsed.points.size)
        assertFalse(parsed.points[0].isExtended)
        assertFalse(parsed.points[1].isExtended)
        assertTrue(parsed.points[2].isExtended)
    }

    @Test
    fun parseYahooChart_after8pmEtReset_keepsLastExtendedCloseAndMarksClosed() {
        val sample = """
            {
              "chart": {
                "result": [{
                  "meta": {
                    "symbol": "ORCL",
                    "regularMarketPrice": 120.01,
                    "fulldayPrice": 120.01,
                    "previousClose": 112.42,
                    "regularMarketTime": 1797541448,
                    "currentTradingPeriod": {
                      "pre": { "start": 1797498000, "end": 1797517800 },
                      "regular": { "start": 1797517800, "end": 1797541200 },
                      "post": { "start": 1797541200, "end": 1797555600 }
                    }
                  },
                  "timestamp": [1797517800, 1797541200, 1797555589],
                  "indicators": {
                    "quote": [{ "close": [117.37, 120.01, 118.258] }]
                  }
                }],
                "error": null
              }
            }
        """.trimIndent()

        val parsed = StockParsers.parseYahooChart(sample, "ORCL", includeExtendedHours = true, nowMs = 1_797_555_800_000L)
        assertEquals(118.258, parsed.price, 0.001)
        assertEquals(1797555589L, parsed.quoteEpochSec)
        assertEquals(MarketSession.CLOSED, parsed.marketSession)
    }

    @Test
    fun parseYahooChart_weekendNextDayPeriods_alignsBarsToFridaySession() {
        // Bars are from Friday; Yahoo's currentTradingPeriod already points 3 days ahead (Monday).
        val threeDays = 3 * 86_400L
        val friRegStart = 1797517800L
        val friRegEnd = 1797541200L
        val monPreStart = 1797498000L + threeDays
        val monRegStart = friRegStart + threeDays
        val monRegEnd = friRegEnd + threeDays
        val monPostEnd = 1797555600L + threeDays

        val sample = """
            {
              "chart": {
                "result": [{
                  "meta": {
                    "symbol": "ORCL",
                    "regularMarketPrice": 120.01,
                    "previousClose": 112.42,
                    "regularMarketTime": $friRegEnd,
                    "currentTradingPeriod": {
                      "pre": { "start": $monPreStart, "end": $monRegStart },
                      "regular": { "start": $monRegStart, "end": $monRegEnd },
                      "post": { "start": $monRegEnd, "end": $monPostEnd }
                    }
                  },
                  "timestamp": [$friRegStart, ${friRegStart + 3600}, $friRegEnd],
                  "indicators": {
                    "quote": [{ "close": [117.37, 119.00, 120.01] }]
                  }
                }],
                "error": null
              }
            }
        """.trimIndent()

        val saturdayMs = (friRegEnd + 86_400L) * 1000L
        val parsed = StockParsers.parseYahooChart(sample, "ORCL", includeExtendedHours = true, nowMs = saturdayMs)
        assertEquals(MarketSession.CLOSED, parsed.marketSession)
        assertEquals(3, parsed.points.size)
        // Regular Friday bars must NOT all be misclassified as extended!
        assertTrue(parsed.points.none { it.isExtended })
    }

    @Test
    fun parseTwelveData_prefersLastQuoteAtAndFlagsExtendedHours() {
        val quote = """
            {
              "symbol": "VOO",
              "currency": "USD",
              "close": "660.95",
              "previous_close": "639.83",
              "change": "21.12",
              "percent_change": "3.3008",
              "timestamp": 1797517800,
              "last_quote_at": 1797545000,
              "is_market_open": true
            }
        """.trimIndent()
        val series = """
            {
              "meta": { "exchange_timezone": "America/New_York" },
              "values": [
                {"datetime": "2026-12-17 16:15:00", "close": "660.95"},
                {"datetime": "2026-12-17 15:55:00", "close": "659.10"},
                {"datetime": "2026-12-16 15:55:00", "close": "639.83"}
              ]
            }
        """.trimIndent()

        val parsed = StockParsers.parseTwelveData(quote, series, "VOO", nowMs = 1_797_545_100_000L)
        assertEquals("VOO", parsed.symbol)
        assertEquals(1797545000L, parsed.quoteEpochSec)
        assertEquals(2, parsed.points.size)
        assertFalse(parsed.points[0].isExtended)
        assertTrue(parsed.points[1].isExtended)
        assertEquals(MarketSession.EXTENDED, parsed.marketSession)
    }

    @Test
    fun parseTwelveData_classifiesRateLimitAndPlanLimitErrors() {
        val err429 = """{"code":429,"message":"You have run out of API credits","status":"error"}"""
        try {
            StockParsers.parseTwelveData(err429, null, "VOO")
            fail("Expected FetchException")
        } catch (e: FetchException) {
            assertEquals(FetchErrorKind.RATE_LIMITED, e.kind)
        }

        val err403 = """{"code":403,"message":"Available exclusively with Pro plan","status":"error"}"""
        try {
            StockParsers.parseTwelveData(err403, null, "0700.HK")
            fail("Expected FetchException")
        } catch (e: FetchException) {
            assertEquals(FetchErrorKind.PLAN_LIMITED, e.kind)
        }
    }

    @Test
    fun widgetFormatting_showsDateWhenQuoteIsFromPreviousDay() {
        val tz = TimeZone.getTimeZone("America/New_York")
        // 2026-12-17 16:00:00 EST = 1797541200
        val quoteSec = 1797541200L
        val sameDayMs = (quoteSec + 600L) * 1000L
        val nextDayMs = (quoteSec + 86_400L) * 1000L

        assertEquals("4:00 PM", WidgetFormatting.formatQuoteTime(quoteSec, sameDayMs, tz))
        assertEquals("Dec 17, 4:00 PM", WidgetFormatting.formatQuoteTime(quoteSec, nextDayMs, tz))
        assertEquals("$0.4520", WidgetFormatting.formatPrice(0.452, "USD"))
        assertEquals("p452.00", WidgetFormatting.formatPrice(452.0, "GBp"))
        assertEquals("£452.00", WidgetFormatting.formatPrice(452.0, "GBP"))
    }

    @Test
    fun marketCalendar_handlesPerExchangeWeekendsAndWeekdayHolidays() {
        fun utcMs(year: Int, monthZeroBased: Int, day: Int, hour: Int, minute: Int, tzId: String): Long {
            return Calendar.getInstance(TimeZone.getTimeZone(tzId)).apply {
                clear()
                set(year, monthZeroBased, day, hour, minute, 0)
            }.timeInMillis
        }

        // Sunday Dec 20, 2026 20:30 EST == Monday Dec 21, 2026 09:30 HKT
        val sunNightEst = utcMs(2026, Calendar.DECEMBER, 20, 20, 30, "America/New_York")
        assertTrue("US stock is still Sunday -> calm mode", MarketCalendar.isNonTradingDay(null, "VOO", sunNightEst))
        assertFalse("HK stock is Monday 09:30 HKT -> active", MarketCalendar.isNonTradingDay(null, "0700.HK", sunNightEst))

        // Weekday holiday: Thursday Dec 24/25-style gap where last quote is Wed and next window starts Fri.
        val wedCloseSec = utcMs(2026, Calendar.NOVEMBER, 25, 16, 0, "America/New_York") / 1000L
        val thuNoonMs = utcMs(2026, Calendar.NOVEMBER, 26, 12, 0, "America/New_York")
        val friPreStartSec = utcMs(2026, Calendar.NOVEMBER, 27, 4, 0, "America/New_York") / 1000L
        val friPostEndSec = utcMs(2026, Calendar.NOVEMBER, 27, 20, 0, "America/New_York") / 1000L
        val holidayQuote = StockQuoteData(
            symbol = "VOO",
            price = 668.0,
            previousClose = 660.0,
            change = 8.0,
            changePercent = 1.21,
            quoteEpochSec = wedCloseSec,
            fetchedAtMs = thuNoonMs,
            points = emptyList(),
            sessionStartSec = null,
            sessionEndSec = null,
            marketSession = MarketSession.CLOSED,
            tradingWindowStartSec = friPreStartSec,
            tradingWindowEndSec = friPostEndSec,
            exchangeTimezone = "America/New_York"
        )
        assertTrue("Thanksgiving Thursday gap must be detected as non-trading day", MarketCalendar.isNonTradingDay(holidayQuote, "VOO", thuNoonMs))
        assertFalse("Friday morning must resume trading display", MarketCalendar.isNonTradingDay(holidayQuote, "VOO", (friPreStartSec + 3600L) * 1000L))
    }
}
