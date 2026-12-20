package dev.xiaomi.stockwidget.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews
import dev.xiaomi.stockwidget.R
import dev.xiaomi.stockwidget.data.WidgetRenderPayload
import dev.xiaomi.stockwidget.model.StockQuoteData
import dev.xiaomi.stockwidget.ui.MainActivity
import dev.xiaomi.stockwidget.ui.SparklineRenderer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object WidgetFormatting {

    fun currencyPrefix(currency: String?): String {
        if (currency == "GBp") return "p"
        return when (currency?.uppercase(Locale.US)) {
            null, "", "USD" -> "$"
            "HKD" -> "HK$"
            "EUR" -> "€"
            "GBP" -> "£"
            "GBX" -> "p"
            "JPY", "CNY", "CNH" -> "¥"
            "CAD" -> "CA$"
            "AUD" -> "A$"
            "SGD" -> "S$"
            "KRW" -> "₩"
            "TWD" -> "NT$"
            else -> "${currency.uppercase(Locale.US)} "
        }
    }

    fun formatPrice(price: Double, currency: String? = null): String {
        val prefix = currencyPrefix(currency)
        val abs = kotlin.math.abs(price)
        return when {
            abs >= 1000.0 -> String.format(Locale.US, "%s%,.2f", prefix, price)
            abs > 0.0 && abs < 1.0 -> String.format(Locale.US, "%s%.4f", prefix, price)
            else -> String.format(Locale.US, "%s%.2f", prefix, price)
        }
    }

    fun formatChange(change: Double, changePercent: Double, currency: String? = null): String {
        val sign = if (change >= 0.0) "+" else "-"
        val prefix = currencyPrefix(currency)
        val absChange = kotlin.math.abs(change)
        val absPct = kotlin.math.abs(changePercent)
        val changeStr = if (absChange > 0.0 && absChange < 0.01) {
            String.format(Locale.US, "%.4f", absChange)
        } else {
            String.format(Locale.US, "%.2f", absChange)
        }
        return String.format(Locale.US, "%s%s%s (%s%.2f%%)", sign, prefix, changeStr, sign, absPct)
    }

    /**
     * Shows "h:mm a" when the quote is from today in [timeZone], otherwise "MMM d, h:mm a"
     * so weekend/Monday morning cards never masquerade Friday's close as today.
     */
    fun formatQuoteTime(
        quoteEpochSec: Long,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val quoteMs = quoteEpochSec * 1000L
        val qCal = Calendar.getInstance(timeZone).apply { timeInMillis = quoteMs }
        val nCal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        val sameDay = qCal.get(Calendar.YEAR) == nCal.get(Calendar.YEAR) &&
            qCal.get(Calendar.DAY_OF_YEAR) == nCal.get(Calendar.DAY_OF_YEAR)
        val pattern = if (sameDay) "h:mm a" else "MMM d, h:mm a"
        return SimpleDateFormat(pattern, Locale.US).apply { this.timeZone = timeZone }.format(Date(quoteMs))
    }
}

internal object MarketCalendar {

    /**
     * Returns true when [nowMs] falls on a weekend (Saturday/Sunday) or a detected exchange holiday
     * in the stock's own exchange timezone.
     */
    fun isNonTradingDay(
        quote: StockQuoteData?,
        ticker: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val tz = resolveTimeZone(quote?.exchangeTimezone, ticker)
        val nowCal = Calendar.getInstance(tz).apply { timeInMillis = nowMs }
        val dow = nowCal.get(Calendar.DAY_OF_WEEK)
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return true

        // Weekday holiday detection via upstream trading window: if the latest quote is from a
        // prior exchange day AND the next trading window starts on a future exchange day, today is a holiday.
        val winStartSec = quote?.tradingWindowStartSec
        if (quote != null && winStartSec != null && winStartSec > 0L) {
            val nowDay = dayKey(nowCal)
            val quoteDay = dayKey(Calendar.getInstance(tz).apply { timeInMillis = quote.quoteEpochSec * 1000L })
            val nextWinDay = dayKey(Calendar.getInstance(tz).apply { timeInMillis = winStartSec * 1000L })
            if (nowDay > quoteDay && nowDay < nextWinDay) return true
        }
        return false
    }

    private fun resolveTimeZone(exchangeTz: String?, ticker: String): TimeZone {
        if (!exchangeTz.isNullOrBlank()) return TimeZone.getTimeZone(exchangeTz)
        val upper = ticker.uppercase(Locale.US)
        val id = when {
            upper.endsWith(".HK") || upper.endsWith(":HKEX") -> "Asia/Hong_Kong"
            upper.endsWith(".SS") || upper.endsWith(".SZ") -> "Asia/Shanghai"
            upper.endsWith(".T") || upper.endsWith(":TSE") -> "Asia/Tokyo"
            upper.endsWith(".L") || upper.endsWith(":LSE") -> "Europe/London"
            upper.endsWith(".SI") -> "Asia/Singapore"
            upper.endsWith(".AX") -> "Australia/Sydney"
            else -> "America/New_York"
        }
        return TimeZone.getTimeZone(id)
    }

    private fun dayKey(cal: Calendar): Int = cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)
}

internal object WidgetRenderer {

    private const val TAG = "XiaomiStockWidget"

    fun render(context: Context, manager: AppWidgetManager, payload: WidgetRenderPayload) {
        val appWidgetId = payload.appWidgetId
        val data = payload.quote
        val views = RemoteViews(context.packageName, R.layout.widget_stock_2x2)
        val calmNonTrading = MarketCalendar.isNonTradingDay(data, payload.ticker)

        views.setTextViewText(R.id.tv_ticker, data?.symbol ?: payload.ticker)

        if (calmNonTrading) {
            // Ultra-minimalist non-trading day card: ticker + quiet dotted baseline + neutral dash only.
            views.setTextViewText(R.id.tv_time, "")
            views.setTextViewText(R.id.tv_price, "—")
            views.setTextColor(R.id.tv_price, SparklineRenderer.COLOR_NEUTRAL)
            views.setTextViewText(R.id.tv_change, "")
            views.setTextColor(R.id.tv_change, SparklineRenderer.COLOR_NEUTRAL)
        } else if (data != null) {
            val isUp = data.change >= 0.0
            val accentColor = if (isUp) SparklineRenderer.COLOR_UP else SparklineRenderer.COLOR_DOWN

            views.setTextViewText(R.id.tv_price, WidgetFormatting.formatPrice(data.price, data.currency))
            views.setTextColor(R.id.tv_price, accentColor)
            views.setTextViewText(
                R.id.tv_change,
                WidgetFormatting.formatChange(data.change, data.changePercent, data.currency)
            )
            views.setTextColor(R.id.tv_change, accentColor)

            val timeStr = WidgetFormatting.formatQuoteTime(data.quoteEpochSec)
            val subtitle = payload.statusOverride ?: when {
                data.isCachedFallback -> "Cached $timeStr"
                data.delayMinutes > 0 -> "$timeStr · ${data.delayMinutes}m"
                else -> timeStr
            }
            views.setTextViewText(R.id.tv_time, subtitle)
        } else {
            views.setTextViewText(R.id.tv_price, "--")
            views.setTextColor(R.id.tv_price, SparklineRenderer.COLOR_NEUTRAL)
            views.setTextViewText(R.id.tv_change, "Tap to set ticker")
            views.setTextColor(R.id.tv_change, SparklineRenderer.COLOR_NEUTRAL)
            views.setTextViewText(R.id.tv_time, payload.statusOverride ?: "Offline")
        }

        // Tap top-right subtle refresh icon -> non-exported InternalWidgetCommandReceiver
        val refreshIntent = Intent(context, InternalWidgetCommandReceiver::class.java).apply {
            action = InternalWidgetCommandReceiver.ACTION_MANUAL_REFRESH
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        }
        val refreshPi = PendingIntent.getBroadcast(
            context,
            appWidgetId * 10 + 1,
            refreshIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.btn_refresh, refreshPi)
        views.setOnClickPendingIntent(R.id.tv_time, refreshPi)

        // Tap card body -> MainActivity focused on this appWidgetId
        val editIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        }
        val editPi = PendingIntent.getActivity(
            context,
            appWidgetId * 10 + 2,
            editIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(android.R.id.background, editPi)

        // Read options once: update miuiEditUri if needed and compute crisp sparkline bitmap size.
        var chartW = SparklineRenderer.DEFAULT_WIDTH_PX
        var chartH = SparklineRenderer.DEFAULT_HEIGHT_PX
        try {
            val options = manager.getAppWidgetOptions(appWidgetId) ?: Bundle()
            val editUri = Uri.parse("stockwidget://dev.xiaomi.stockwidget/edit")
                .buildUpon()
                .appendQueryParameter("miuiWidgetId", appWidgetId.toString())
                .build()
                .toString()
            if (options.getString("miuiEditUri") != editUri) {
                options.putString("miuiEditUri", editUri)
                manager.updateAppWidgetOptions(appWidgetId, options)
            }
            val minWidthDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
            if (minWidthDp > 0) {
                val density = context.resources.displayMetrics.density.coerceIn(1f, 3f)
                val innerW = ((minWidthDp - 24).coerceAtLeast(80) * density).toInt()
                chartW = innerW.coerceIn(SparklineRenderer.MIN_WIDTH_PX, SparklineRenderer.MAX_WIDTH_PX)
                chartH = (chartW * 0.35f).toInt().coerceIn(SparklineRenderer.MIN_HEIGHT_PX, SparklineRenderer.MAX_HEIGHT_PX)
            }
        } catch (e: Exception) {
            Log.w(TAG, "getAppWidgetOptions skipped: ${e.javaClass.simpleName}")
        }

        val bmp = SparklineRenderer.render(if (calmNonTrading) null else data, chartW, chartH)
        try {
            views.setImageViewBitmap(R.id.iv_chart, bmp)
            manager.updateAppWidget(appWidgetId, views)
        } finally {
            bmp.recycle()
        }
    }
}
