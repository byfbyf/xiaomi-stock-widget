package dev.xiaomi.stockwidget.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.util.Log
import dev.xiaomi.stockwidget.model.AppSettings
import dev.xiaomi.stockwidget.model.DataProviderType
import dev.xiaomi.stockwidget.model.StockQuoteData
import dev.xiaomi.stockwidget.model.WidgetConfig
import dev.xiaomi.stockwidget.security.SecretKeyStore
import java.io.File

internal object AndroidLogger : Logger {
    private const val TAG = "XiaomiStockWidget"
    override fun i(msg: String) { Log.i(TAG, msg) }
    override fun w(msg: String) { Log.w(TAG, msg) }
    override fun e(msg: String) { Log.e(TAG, msg) }
}

internal class AndroidNetworkGate(context: Context) : NetworkGate {
    private val appContext = context.applicationContext

    override fun isOnline(): Boolean {
        return try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            // Do not require NET_CAPABILITY_VALIDATED: background UIDs, VPNs, and Wi-Fi transitions
            // may transiently omit VALIDATED even when HTTPS succeeds.
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }
}

internal class AndroidPowerSaverProbe(context: Context) : PowerSaverProbe {
    private val appContext = context.applicationContext

    override fun isPowerSaveMode(): Boolean {
        return try {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
            pm.isPowerSaveMode
        } catch (_: Exception) {
            false
        }
    }

    override fun isRestrictedInPowerSaver(): Boolean {
        return try {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
            if (!pm.isPowerSaveMode) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                !pm.isIgnoringBatteryOptimizations(appContext.packageName)
            } else {
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * Android facade over [FileWidgetStore], wiring app-private storage and [SecretKeyStore].
 */
class WidgetStore(context: Context) : QuoteStoreBackend {

    companion object {
        private const val STORE_DIR = "stock_widget_store"
    }

    private val delegate = FileWidgetStore(
        dir = File(context.applicationContext.filesDir, STORE_DIR),
        secrets = SecretKeyStore,
        log = AndroidLogger
    )

    override fun getSettings(): AppSettings = delegate.getSettings()
    fun saveSettings(settings: AppSettings): Boolean = delegate.saveSettings(settings)

    fun issuePinNonce(ticker: String): String = delegate.issuePinNonce(ticker)
    fun consumePinNonce(providedNonce: String?): String? = delegate.consumePinNonce(providedNonce)

    fun getWidgetConfig(appWidgetId: Int): WidgetConfig? = delegate.getWidgetConfig(appWidgetId)
    fun getWidgetTicker(appWidgetId: Int): String? = delegate.getWidgetTicker(appWidgetId)
    override fun getOrBindWidgetTicker(appWidgetId: Int): String = delegate.getOrBindWidgetTicker(appWidgetId)
    fun setWidgetTicker(appWidgetId: Int, ticker: String, range: String = "1d"): Boolean =
        delegate.setWidgetTicker(appWidgetId, ticker, range)

    fun deleteWidget(appWidgetId: Int) = delegate.deleteWidget(appWidgetId)
    fun remapWidgetIds(oldIds: IntArray?, newIds: IntArray?): Boolean = delegate.remapWidgetIds(oldIds, newIds)

    override fun getCachedQuote(provider: DataProviderType, ticker: String, extendedHours: Boolean): StockQuoteData? =
        delegate.getCachedQuote(provider, ticker, extendedHours)

    override fun saveCachedQuote(provider: DataProviderType, ticker: String, extendedHours: Boolean, data: StockQuoteData) =
        delegate.saveCachedQuote(provider, ticker, extendedHours, data)
}
