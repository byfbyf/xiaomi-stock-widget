package dev.xiaomi.stockwidget.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import dev.xiaomi.stockwidget.data.AndroidLogger
import dev.xiaomi.stockwidget.data.AndroidNetworkGate
import dev.xiaomi.stockwidget.data.AndroidPowerSaverProbe
import dev.xiaomi.stockwidget.data.Clocks
import dev.xiaomi.stockwidget.data.ProviderRegistry
import dev.xiaomi.stockwidget.data.WidgetRefreshCoordinator
import dev.xiaomi.stockwidget.data.WidgetStore
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Public Xiaomi Widget Provider (runs in isolated `:widgetProvider` process).
 * Only processes system APPWIDGET_UPDATE and Xiaomi exposure refresh broadcasts.
 * Internal commands (manual refresh, config updates, pin callbacks) live in non-exported
 * [InternalWidgetCommandReceiver] to prevent third-party intent spoofing.
 */
class StockWidgetProvider : AppWidgetProvider() {

    companion object {
        private const val TAG = "XiaomiStockWidget"
        const val ACTION_MIUI_APPWIDGET_UPDATE = "miui.appwidget.action.APPWIDGET_UPDATE"

        /** Strictly below Android's 10s BroadcastReceiver ANR window; measured from onReceive(). */
        private const val REFRESH_BUDGET_MS = 7_500L

        private class AsyncBroadcastTask(
            private val pendingResult: BroadcastReceiver.PendingResult,
            private val tag: String,
            private val work: () -> Unit
        ) : Runnable {
            override fun run() {
                try {
                    work()
                } catch (e: Exception) {
                    Log.e(TAG, "async task failed ($tag): ${e.javaClass.simpleName}")
                } finally {
                    finishSafely()
                }
            }

            fun finishSafely() {
                try {
                    pendingResult.finish()
                } catch (_: IllegalStateException) {
                    // Already finished
                }
            }
        }

        private fun createBoundedPool(threads: Int, queueSize: Int, prefix: String): ThreadPoolExecutor {
            var idx = 0
            return ThreadPoolExecutor(
                threads,
                threads,
                15L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(queueSize),
                { r -> Thread(r, "$prefix-${++idx}").apply { isDaemon = true } }
            ) { r, executor ->
                if (!executor.isShutdown) {
                    val dropped = executor.queue.poll()
                    if (dropped is AsyncBroadcastTask) dropped.finishSafely()
                    if (!executor.queue.offer(r) && r is AsyncBroadcastTask) r.finishSafely()
                } else if (r is AsyncBroadcastTask) {
                    r.finishSafely()
                }
            }.apply {
                allowCoreThreadTimeOut(true)
            }
        }

        // 2 coordinator threads let concurrent broadcasts join inFlight singleflight instead of serializing behind each other.
        internal val coordinatorExecutor: ThreadPoolExecutor = createBoundedPool(2, 8, "widget-coord")
        private val fetchExecutor: ThreadPoolExecutor = createBoundedPool(2, 16, "widget-fetch")
        private val registry: ProviderRegistry by lazy { ProviderRegistry.createDefault() }

        @Volatile
        private var coordinatorInstance: WidgetRefreshCoordinator? = null

        private fun getCoordinator(context: Context): WidgetRefreshCoordinator {
            return coordinatorInstance ?: synchronized(this) {
                coordinatorInstance ?: WidgetRefreshCoordinator(
                    store = WidgetStore(context.applicationContext),
                    registry = registry,
                    fetchExecutor = fetchExecutor,
                    networkGate = AndroidNetworkGate(context.applicationContext),
                    powerSaverProbe = AndroidPowerSaverProbe(context.applicationContext),
                    log = AndroidLogger
                ).also { coordinatorInstance = it }
            }
        }

        internal fun runAsync(
            receiver: BroadcastReceiver,
            context: Context,
            tag: String,
            block: (Context, Long) -> Unit
        ) {
            val deadlineAtMs = Clocks.monotonicMs() + REFRESH_BUDGET_MS
            val pendingResult = receiver.goAsync()
            val appContext = context.applicationContext
            val task = AsyncBroadcastTask(pendingResult, tag) {
                block(appContext, deadlineAtMs)
            }
            try {
                coordinatorExecutor.execute(task)
            } catch (e: Exception) {
                Log.e(TAG, "async submit failed ($tag): ${e.javaClass.simpleName}")
                task.finishSafely()
            }
        }

        internal fun refreshNow(
            appContext: Context,
            appWidgetIds: IntArray,
            force: Boolean,
            trigger: String,
            deadlineAtMs: Long
        ) {
            if (appWidgetIds.isEmpty()) return
            val manager = AppWidgetManager.getInstance(appContext)
            val coord = getCoordinator(appContext)
            coord.refreshWidgets(appWidgetIds, force, trigger, deadlineAtMs) { payload ->
                WidgetRenderer.render(appContext, manager, payload)
            }
        }

        internal fun dispatchRefresh(
            receiver: BroadcastReceiver,
            context: Context,
            appWidgetIds: IntArray?,
            force: Boolean,
            trigger: String
        ) {
            runAsync(receiver, context, trigger) { appContext, deadlineAtMs ->
                val ids = appWidgetIds ?: AppWidgetManager.getInstance(appContext)
                    .getAppWidgetIds(ComponentName(appContext, StockWidgetProvider::class.java))
                refreshNow(appContext, ids, force, trigger, deadlineAtMs)
            }
        }
    }

    private fun procName(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) Application.getProcessName() else "unknown"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        Log.i(TAG, "StockWidgetProvider.onReceive action=$action process=${procName()}")
        if (ACTION_MIUI_APPWIDGET_UPDATE == action) {
            val ids = intent.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS)
            dispatchRefresh(this, context, ids, force = false, trigger = "MIUI_EXPOSURE")
        } else {
            super.onReceive(context, intent)
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        Log.i(TAG, "onUpdate ids=${appWidgetIds.contentToString()} process=${procName()}")
        dispatchRefresh(this, context, appWidgetIds, force = false, trigger = "SYS_UPDATE")
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        runAsync(this, context, "DELETED") { appContext, _ ->
            val store = WidgetStore(appContext)
            for (id in appWidgetIds) {
                store.deleteWidget(id)
            }
            Log.i(TAG, "onDeleted ids=${appWidgetIds.contentToString()}")
        }
    }

    override fun onRestored(context: Context, oldWidgetIds: IntArray?, newWidgetIds: IntArray?) {
        super.onRestored(context, oldWidgetIds, newWidgetIds)
        runAsync(this, context, "RESTORED") { appContext, deadlineAtMs ->
            WidgetStore(appContext).remapWidgetIds(oldWidgetIds, newWidgetIds)
            if (newWidgetIds != null && newWidgetIds.isNotEmpty()) {
                refreshNow(appContext, newWidgetIds, force = false, trigger = "RESTORED", deadlineAtMs = deadlineAtMs)
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        // Official Xiaomi spec (pId=1584 §5): miuiIdChanged config migration
        if (newOptions.getBoolean("miuiIdChanged") && !newOptions.getBoolean("miuiIdChangedComplete")) {
            val oldIds = newOptions.getIntArray("miuiOldIds")
            val newIds = newOptions.getIntArray("miuiNewIds")
            val optionsCopy = Bundle(newOptions)
            runAsync(this, context, "MIUI_ID_REMAP") { appContext, deadlineAtMs ->
                val remapped = WidgetStore(appContext).remapWidgetIds(oldIds, newIds)
                optionsCopy.putBoolean("miuiIdChangedComplete", true)
                AppWidgetManager.getInstance(appContext).updateAppWidgetOptions(appWidgetId, optionsCopy)
                Log.i(TAG, "miuiIdChanged remap applied=$remapped old=${oldIds?.contentToString()} new=${newIds?.contentToString()}")
                if (remapped && newIds != null && newIds.isNotEmpty()) {
                    refreshNow(appContext, newIds, force = false, trigger = "MIUI_ID_REMAP", deadlineAtMs = deadlineAtMs)
                }
            }
        }
    }
}
