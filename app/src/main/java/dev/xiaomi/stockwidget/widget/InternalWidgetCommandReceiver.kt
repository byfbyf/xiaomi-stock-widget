package dev.xiaomi.stockwidget.widget

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.xiaomi.stockwidget.data.WidgetStore

/**
 * Non-exported (`android:exported="false"`) internal receiver in `:widgetProvider`.
 * Handles manual refresh taps, config updates from MainActivity, and nonce-verified pin callbacks.
 * All I/O and AppWidgetManager queries execute off the main thread inside [StockWidgetProvider.runAsync].
 */
class InternalWidgetCommandReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "XiaomiStockWidget"
        const val ACTION_MANUAL_REFRESH = "dev.xiaomi.stockwidget.INTERNAL_MANUAL_REFRESH"
        const val ACTION_CONFIG_UPDATED = "dev.xiaomi.stockwidget.INTERNAL_CONFIG_UPDATED"
        const val ACTION_PIN_SUCCESS = "dev.xiaomi.stockwidget.INTERNAL_PIN_SUCCESS"
        const val EXTRA_PIN_NONCE = "extra_pin_nonce"
        const val EXTRA_FORCE_REFRESH = "extra_force_refresh"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val requestedId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val force = intent.getBooleanExtra(EXTRA_FORCE_REFRESH, true)
        val nonce = intent.getStringExtra(EXTRA_PIN_NONCE)

        StockWidgetProvider.runAsync(this, context, action) { appContext, deadlineAtMs ->
            val manager = AppWidgetManager.getInstance(appContext)
            val provider = ComponentName(appContext, StockWidgetProvider::class.java)
            val validIds = manager.getAppWidgetIds(provider).toSet()

            when (action) {
                ACTION_MANUAL_REFRESH -> {
                    val targets = if (requestedId in validIds) intArrayOf(requestedId) else validIds.toIntArray()
                    Log.i(TAG, "MANUAL_REFRESH requestedId=$requestedId targets=${targets.contentToString()}")
                    StockWidgetProvider.refreshNow(appContext, targets, force = true, trigger = "MANUAL", deadlineAtMs = deadlineAtMs)
                }

                ACTION_CONFIG_UPDATED -> {
                    val targets = if (requestedId in validIds) intArrayOf(requestedId) else validIds.toIntArray()
                    Log.i(TAG, "CONFIG_UPDATED requestedId=$requestedId targets=${targets.contentToString()}")
                    StockWidgetProvider.refreshNow(appContext, targets, force = force, trigger = "CONFIG_UPDATED", deadlineAtMs = deadlineAtMs)
                }

                ACTION_PIN_SUCCESS -> {
                    val store = WidgetStore(appContext)
                    val verifiedTicker = store.consumePinNonce(nonce)
                    if (requestedId != AppWidgetManager.INVALID_APPWIDGET_ID && requestedId in validIds && verifiedTicker != null) {
                        store.setWidgetTicker(requestedId, verifiedTicker)
                        Log.i(TAG, "PIN_SUCCESS verified id=$requestedId ticker=$verifiedTicker")
                        StockWidgetProvider.refreshNow(appContext, intArrayOf(requestedId), force = true, trigger = "PIN_SUCCESS", deadlineAtMs = deadlineAtMs)
                    } else {
                        Log.w(TAG, "PIN_SUCCESS ignored (invalid id=$requestedId or expired/missing nonce)")
                    }
                }
            }
        }
    }
}
