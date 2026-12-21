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
    fun marketCalendar_handlesPerExchangeWeekendsPreOpenAndHolidays() {
        fun utcMs(year: Int, monthZeroBased: Int, day: Int, hour: Int, minute: Int, tzId: String): Long {
            return Calendar.getInstance(TimeZone.getTimeZone(tzId)).apply {
                clear()
                set(year, monthZeroBased, day, hour, minute, 0)
            }.timeInMillis
        }

        fun makeQuote(symbol: String, quoteSec: Long, winStartSec: Long?, winEndSec: Long?, tz: String) = StockQuoteData(
            symbol = symbol,
            price = 141.77,
            previousClose = 137.77,
            change = 4.0,
            changePercent = 2.90,
            quoteEpochSec = quoteSec,
            fetchedAtMs = quoteSec * 1000L,
            points = emptyList(),
            sessionStartSec = null,
            sessionEndSec = null,
            marketSession = MarketSession.CLOSED,
            tradingWindowStartSec = winStartSec,
            tradingWindowEndSec = winEndSec,
            exchangeTimezone = tz
        )

        // 1. Exact live reproducer: Sun Dec 20 21:51 PST == Mon Dec 21 00:51 EST == Mon Dec 21 13:51 HKT.
        val mon0051Est = utcMs(2026, Calendar.DECEMBER, 21, 0, 51, "America/New_York")
        val friCloseSec = utcMs(2026, Calendar.DECEMBER, 18, 19, 59, "America/New_York") / 1000L
        val monPreOpenSec = utcMs(2026, Calendar.DECEMBER, 21, 4, 0, "America/New_York") / 1000L
        val monPostEndSec = utcMs(2026, Calendar.DECEMBER, 21, 20, 0, "America/New_York") / 1000L
        val friPreOpenSec = utcMs(2026, Calendar.DECEMBER, 18, 4, 0, "America/New_York") / 1000L
        val hkMonOpenSec = utcMs(2026, Calendar.DECEMBER, 21, 9, 0, "Asia/Hong_Kong") / 1000L
        val hkMonQuoteSec = utcMs(2026, Calendar.DECEMBER, 21, 12, 0, "Asia/Hong_Kong") / 1000L

        val freshNvda = makeQuote("NVDA", friCloseSec, monPreOpenSec, monPostEndSec, "America/New_York")
        val staleVoo = makeQuote("VOO", friCloseSec, friPreOpenSec, friCloseSec, "America/New_York")
        val twelveDataNvda = makeQuote("NVDA", friCloseSec, null, null, "America/New_York")
        val liveHk = makeQuote("0700.HK", hkMonQuoteSec, hkMonOpenSec, hkMonOpenSec + 25_200L, "Asia/Hong_Kong")

        assertTrue("Fresh US quote on Mon 00:51 EST (before 04:00 pre-market) must stay calm",
            MarketCalendar.isNonTradingDay(freshNvda, "NVDA", mon0051Est))
        assertTrue("Stale Friday US cache on Mon 00:51 EST must stay calm",
            MarketCalendar.isNonTradingDay(staleVoo, "VOO", mon0051Est))
        assertTrue("Twelve Data US quote without window on Mon 00:51 EST must stay calm",
            MarketCalendar.isNonTradingDay(twelveDataNvda, "NVDA", mon0051Est))
        assertFalse("HK stock on Mon 13:51 HKT must be active",
            MarketCalendar.isNonTradingDay(liveHk, "0700.HK", mon0051Est))

        // 2. Monday 04:05 EST (pre-market opened) -> US resumes active display!
        val mon0405Est = utcMs(2026, Calendar.DECEMBER, 21, 4, 5, "America/New_York")
        assertFalse("US stock must wake up once Monday pre-market opens",
            MarketCalendar.isNonTradingDay(freshNvda, "NVDA", mon0405Est))

        // 3. Normal weekday overnight (Tue Dec 22 00:51 EST with Mon Dec 21 quote) -> NOT calm!
        val tue0051Est = utcMs(2026, Calendar.DECEMBER, 22, 0, 51, "America/New_York")
        val monCloseSec = utcMs(2026, Calendar.DECEMBER, 21, 19, 59, "America/New_York") / 1000L
        val tuePreOpenSec = utcMs(2026, Calendar.DECEMBER, 22, 4, 0, "America/New_York") / 1000L
        val tueNvda = makeQuote("NVDA", monCloseSec, tuePreOpenSec, tuePreOpenSec + 57_600L, "America/New_York")
        assertFalse("Normal Tuesday overnight must keep showing Monday's close",
            MarketCalendar.isNonTradingDay(tueNvda, "NVDA", tue0051Est))

        // 4. Weekday holiday (Thanksgiving Thu) AND Black Friday 00:51 EST pre-open -> BOTH calm, resumes Fri 04:00 EST!
        val wedCloseSec = utcMs(2026, Calendar.NOVEMBER, 25, 16, 0, "America/New_York") / 1000L
        val thuNoonMs = utcMs(2026, Calendar.NOVEMBER, 26, 12, 0, "America/New_York")
        val fri0051Est = utcMs(2026, Calendar.NOVEMBER, 27, 0, 51, "America/New_York")
        val friPreStartSec = utcMs(2026, Calendar.NOVEMBER, 27, 4, 0, "America/New_York") / 1000L
        val friPostEndSec = utcMs(2026, Calendar.NOVEMBER, 27, 20, 0, "America/New_York") / 1000L
        val holidayQuote = makeQuote("VOO", wedCloseSec, friPreStartSec, friPostEndSec, "America/New_York")

        assertTrue("Thanksgiving Thursday must be calm", MarketCalendar.isNonTradingDay(holidayQuote, "VOO", thuNoonMs))
        assertTrue("Black Friday 00:51 EST before open must stay calm", MarketCalendar.isNonTradingDay(holidayQuote, "VOO", fri0051Est))
        assertFalse("Black Friday 05:00 EST after pre-open must resume", MarketCalendar.isNonTradingDay(holidayQuote, "VOO", (friPreStartSec + 3600L) * 1000L))

        // 5. Year rollover (Thu Dec 31 -> Fri Jan 1 normal weekday diff == 1, NOT miscomputed as 636!).
        val dec31CloseSec = utcMs(2026, Calendar.DECEMBER, 31, 16, 0, "America/New_York") / 1000L
        val jan1Morning = utcMs(2027, Calendar.JANUARY, 1, 1, 0, "America/New_York")
        val jan4PreOpenSec = utcMs(2027, Calendar.JANUARY, 4, 4, 0, "America/New_York") / 1000L
        val newYearHoliday = makeQuote("VOO", dec31CloseSec, jan4PreOpenSec, jan4PreOpenSec + 57_600L, "America/New_York")
        assertTrue("New Year's Day (Jan 1) holiday must be calm", MarketCalendar.isNonTradingDay(newYearHoliday, "VOO", jan1Morning))
    }
}
