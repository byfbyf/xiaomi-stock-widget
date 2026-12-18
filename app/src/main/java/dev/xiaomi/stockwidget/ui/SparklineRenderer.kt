package dev.xiaomi.stockwidget.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import dev.xiaomi.stockwidget.model.StockQuoteData

object SparklineRenderer {

    // Ultra-minimalist Robinhood accent palette (works cleanly on both #FFFFFF and #14161A)
    const val COLOR_UP = 0xFF00C805.toInt()
    const val COLOR_DOWN = 0xFFFF5000.toInt()
    const val COLOR_NEUTRAL = 0xFF8A94A6.toInt()
    private const val COLOR_BASELINE_DOT = 0x998A94A6.toInt()

    const val DEFAULT_WIDTH_PX = 280
    const val DEFAULT_HEIGHT_PX = 96
    const val MIN_WIDTH_PX = 160
    const val MAX_WIDTH_PX = 360
    const val MIN_HEIGHT_PX = 64
    const val MAX_HEIGHT_PX = 140

    /**
     * Renders a compact, minimalist Robinhood-style sparkline bitmap (capped at <=360x140 ARGB_8888, <=200KB):
     * - Evenly spaced circular dotted baseline at previousClose
     * - Crisp solid stroke scaled proportionally to bitmap height
     * - Subtle extended-hours stroke softening when plotting post-market data
     */
    fun render(
        data: StockQuoteData?,
        widthPx: Int = DEFAULT_WIDTH_PX,
        heightPx: Int = DEFAULT_HEIGHT_PX
    ): Bitmap {
        val w = widthPx.coerceIn(MIN_WIDTH_PX, MAX_WIDTH_PX)
        val h = heightPx.coerceIn(MIN_HEIGHT_PX, MAX_HEIGHT_PX)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val scale = h / 84f
        val padLeft = 3f * scale
        val padRight = 5f * scale
        val padTop = 6f * scale
        val padBottom = 6f * scale
        val chartW = w - padLeft - padRight
        val chartH = h - padTop - padBottom

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_BASELINE_DOT
            style = Paint.Style.FILL
        }

        fun drawDottedBaseline(y: Float) {
            val dotRadius = 1.55f * scale
            val step = 11.5f * scale
            var x = padLeft + dotRadius
            while (x <= padLeft + chartW - dotRadius) {
                canvas.drawCircle(x, y, dotRadius, dotPaint)
                x += step
            }
        }

        if (data == null || data.points.size < 2) {
            drawDottedBaseline(padTop + chartH / 2f)
            return bmp
        }

        val pts = data.points
        val accentColor = if (data.change >= 0.0) COLOR_UP else COLOR_DOWN

        var minP = data.previousClose
        var maxP = data.previousClose
        for (pt in pts) {
            if (pt.price < minP) minP = pt.price
            if (pt.price > maxP) maxP = pt.price
        }
        val spanP = (maxP - minP).let { if (it < 1e-6) maxOf(data.price * 0.01, 0.01) else it }

        fun priceToY(price: Double): Float {
            val norm = ((price - minP) / spanP).toFloat().coerceIn(0f, 1f)
            return padTop + chartH * (1f - norm)
        }

        drawDottedBaseline(priceToY(data.previousClose))

        val sStart = data.sessionStartSec
        val sEnd = data.sessionEndSec
        val useSessionX = sStart != null && sEnd != null && sEnd > sStart &&
            pts.first().epochSec >= sStart - 900 && pts.last().epochSec <= sEnd + 900

        fun indexToX(idx: Int): Float {
            if (useSessionX) {
                val frac = ((pts[idx].epochSec - sStart!!).toDouble() / (sEnd!! - sStart).toDouble())
                    .toFloat().coerceIn(0f, 1f)
                return padLeft + chartW * frac
            }
            val frac = idx.toFloat() / (pts.size - 1).toFloat()
            return padLeft + chartW * frac
        }

        val regularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.STROKE
            strokeWidth = 3.2f * scale
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        val extendedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(150, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            style = Paint.Style.STROKE
            strokeWidth = 3.0f * scale
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        val regPath = Path()
        val extPath = Path()
        var regStarted = false
        var extStarted = false
        var prevX = 0f
        var prevY = 0f

        for (i in pts.indices) {
            val x = indexToX(i)
            val y = priceToY(pts[i].price)
            val isExt = pts[i].isExtended

            if (!isExt) {
                if (!regStarted) {
                    regPath.moveTo(x, y)
                    regStarted = true
                } else {
                    regPath.lineTo(x, y)
                }
            } else {
                if (!extStarted) {
                    if (i > 0) {
                        extPath.moveTo(prevX, prevY)
                        extPath.lineTo(x, y)
                    } else {
                        extPath.moveTo(x, y)
                    }
                    extStarted = true
                } else {
                    extPath.lineTo(x, y)
                }
            }
            prevX = x
            prevY = y
        }

        if (regStarted) canvas.drawPath(regPath, regularPaint)
        if (extStarted) canvas.drawPath(extPath, extendedPaint)

        return bmp
    }
}
