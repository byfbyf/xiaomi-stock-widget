package dev.xiaomi.stockwidget.ui

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import dev.xiaomi.stockwidget.R
import dev.xiaomi.stockwidget.data.WidgetStore
import dev.xiaomi.stockwidget.model.ApiKeySanitizer
import dev.xiaomi.stockwidget.model.AppSettings
import dev.xiaomi.stockwidget.model.DataProviderType
import dev.xiaomi.stockwidget.model.StockQuoteData
import dev.xiaomi.stockwidget.model.TickerSanitizer
import dev.xiaomi.stockwidget.widget.InternalWidgetCommandReceiver
import dev.xiaomi.stockwidget.widget.StockWidgetProvider
import dev.xiaomi.stockwidget.widget.WidgetFormatting
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MainActivity : Activity() {

    companion object {
        private const val TAG = "XiaomiStockWidget"
        private const val GLOBAL_PROVIDER_URI = "content://com.mi.globalminusscreen.widget.external"
    }

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "main-ui-io").apply { isDaemon = true }
    }

    private lateinit var store: WidgetStore
    private lateinit var tickerInput: EditText
    private lateinit var editingBanner: TextView
    private lateinit var updateExistingBtn: Button
    private lateinit var activeWidgetsContainer: LinearLayout
    private lateinit var cbExtendedHours: CheckBox
    private lateinit var radioYahoo: RadioButton
    private lateinit var radioTwelve: RadioButton
    private lateinit var apiKeyInput: EditText
    private lateinit var btnToggleKey: Button
    private lateinit var btnClearKey: Button
    private lateinit var statusFooter: TextView

    private var editingWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID
    private var apiKeyVisible: Boolean = false
    private var hasSavedApiKey: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = WidgetStore(this)

        bindViews()
        resolveValidatedEditingWidgetId(intent)
        loadStateAsync()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        resolveValidatedEditingWidgetId(intent)
        loadStateAsync()
    }

    override fun onResume() {
        super.onResume()
        loadActiveWidgetsAsync()
    }

    override fun onDestroy() {
        super.onDestroy()
        ioExecutor.shutdown()
    }

    private fun runIo(block: () -> Unit) {
        try {
            ioExecutor.execute(block)
        } catch (_: RejectedExecutionException) {
            // Activity already destroyed
        }
    }

    private fun runUiIfAlive(block: () -> Unit) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) block()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun bindViews() {
        val contentRoot = findViewById<LinearLayout>(R.id.content_root)
        val basePad = dp(18)
        contentRoot.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(basePad + sys.left, basePad + sys.top, basePad + sys.right, basePad + sys.bottom)
            }
            insets
        }

        editingBanner = findViewById(R.id.tv_editing_banner)
        tickerInput = findViewById<EditText>(R.id.et_ticker).apply {
            filters = arrayOf(InputFilter.AllCaps(), InputFilter.LengthFilter(12))
        }
        updateExistingBtn = findViewById<Button>(R.id.btn_update_existing).apply {
            setOnClickListener { onUpdateExistingWidget() }
        }
        findViewById<Button>(R.id.btn_add_widget).setOnClickListener { onPinNewWidget() }
        activeWidgetsContainer = findViewById(R.id.container_active_widgets)
        findViewById<Button>(R.id.btn_refresh_all).setOnClickListener {
            broadcastInternalCommand(
                action = InternalWidgetCommandReceiver.ACTION_MANUAL_REFRESH,
                appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                force = true
            )
            Toast.makeText(this, "Refreshing widgets…", Toast.LENGTH_SHORT).show()
        }

        cbExtendedHours = findViewById(R.id.cb_extended_hours)
        radioYahoo = findViewById(R.id.rb_yahoo)
        radioTwelve = findViewById(R.id.rb_twelve_data)
        apiKeyInput = findViewById(R.id.et_api_key)
        btnToggleKey = findViewById<Button>(R.id.btn_toggle_key).apply {
            setOnClickListener { toggleApiKeyVisibility() }
        }
        btnClearKey = findViewById<Button>(R.id.btn_clear_key).apply {
            setOnClickListener { onClearApiKey() }
        }
        findViewById<Button>(R.id.btn_save_settings).setOnClickListener { onSaveSettings() }
        statusFooter = findViewById(R.id.tv_status_footer)
    }

    /**
     * Validates that any incoming widget ID (from card tap or external stockwidget:// deep link)
     * actually belongs to a currently bound StockWidgetProvider instance.
     */
    private fun resolveValidatedEditingWidgetId(intent: Intent?) {
        editingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
        if (intent == null) return

        val candidate = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            .takeIf { it != AppWidgetManager.INVALID_APPWIDGET_ID }
            ?: intent.data?.getQueryParameter("miuiWidgetId")?.toIntOrNull()
            ?: return

        val boundIds = AppWidgetManager.getInstance(this)
            .getAppWidgetIds(ComponentName(this, StockWidgetProvider::class.java))
        if (candidate in boundIds) {
            editingWidgetId = candidate
        } else {
            Log.w(TAG, "Ignored unowned widgetId=$candidate from intent")
        }
    }

    private fun toggleApiKeyVisibility() {
        apiKeyVisible = !apiKeyVisible
        val sel = apiKeyInput.selectionEnd.coerceAtLeast(0)
        apiKeyInput.inputType = if (apiKeyVisible) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        apiKeyInput.setSelection(sel.coerceAtMost(apiKeyInput.text?.length ?: 0))
        btnToggleKey.text = if (apiKeyVisible) "Hide" else "Show"
    }

    private fun updateApiKeyUi(savedKey: String) {
        hasSavedApiKey = savedKey.isNotEmpty()
        apiKeyInput.setText("") // Never hold decrypted secret inside EditText / saved-instance state
        if (hasSavedApiKey) {
            apiKeyInput.hint = "Saved (${ApiKeySanitizer.mask(savedKey)}) · leave blank to keep"
            btnClearKey.visibility = View.VISIBLE
        } else {
            apiKeyInput.hint = "Leave blank for Yahoo Finance default"
            btnClearKey.visibility = View.GONE
        }
    }

    private fun loadStateAsync() {
        val targetEditId = editingWidgetId
        runIo {
            val settings = store.getSettings()
            val boundTicker = if (targetEditId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                store.getWidgetTicker(targetEditId) ?: settings.pendingTicker
            } else {
                settings.pendingTicker
            }
            val globalSupport = queryGlobalWidgetSupportWorker()

            runUiIfAlive {
                cbExtendedHours.isChecked = settings.includeExtendedHours
                if (settings.providerType == DataProviderType.TWELVE_DATA) {
                    radioTwelve.isChecked = true
                } else {
                    radioYahoo.isChecked = true
                }
                updateApiKeyUi(settings.twelveDataApiKey)

                if (targetEditId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    editingBanner.text = "Editing Widget #$targetEditId (currently $boundTicker)"
                    editingBanner.visibility = View.VISIBLE
                    updateExistingBtn.text = "Update Widget #$targetEditId Ticker"
                    updateExistingBtn.visibility = View.VISIBLE
                } else {
                    editingBanner.visibility = View.GONE
                    updateExistingBtn.visibility = View.GONE
                }
                tickerInput.setText(boundTicker)
                statusFooter.text =
                    "Global Xiaomi Widget support=$globalSupport · Refresh: Exposure (60s open / 15m closed) + Manual"
            }
        }
    }

    // Runs strictly on background worker thread per Xiaomi official spec (pId=1584 §四.7 @WorkerThread)
    private fun queryGlobalWidgetSupportWorker(): String {
        return try {
            val b = contentResolver.call(Uri.parse(GLOBAL_PROVIDER_URI), "isMiuiWidgetSupported", null, null)
            b?.getBoolean("isMiuiWidgetSupported")?.toString() ?: "null"
        } catch (e: Exception) {
            "unavailable (${e.javaClass.simpleName})"
        }
    }

    private fun onUpdateExistingWidget() {
        val ticker = TickerSanitizer.normalize(tickerInput.text?.toString())
        if (ticker == null) {
            Toast.makeText(this, "Enter a valid ticker (e.g. ORCL, NVDA, VOO)", Toast.LENGTH_SHORT).show()
            return
        }
        val targetId = editingWidgetId
        if (targetId == AppWidgetManager.INVALID_APPWIDGET_ID) return

        runIo {
            val ok = store.setWidgetTicker(targetId, ticker)
            if (ok) {
                val cur = store.getSettings()
                store.saveSettings(cur.copy(pendingTicker = ticker))
            }
            runUiIfAlive {
                if (!ok) {
                    Toast.makeText(this, "Failed to save widget configuration", Toast.LENGTH_SHORT).show()
                    return@runUiIfAlive
                }
                broadcastInternalCommand(
                    action = InternalWidgetCommandReceiver.ACTION_CONFIG_UPDATED,
                    appWidgetId = targetId,
                    force = true
                )
                editingBanner.text = "Editing Widget #$targetId (currently $ticker)"
                Toast.makeText(this, "Widget #$targetId updated to $ticker", Toast.LENGTH_SHORT).show()
                loadActiveWidgetsAsync()
            }
        }
    }

    private fun onPinNewWidget() {
        val ticker = TickerSanitizer.normalize(tickerInput.text?.toString())
        if (ticker == null) {
            Toast.makeText(this, "Enter a valid ticker (e.g. ORCL, NVDA, VOO)", Toast.LENGTH_SHORT).show()
            return
        }

        val manager = AppWidgetManager.getInstance(this)
        if (!manager.isRequestPinAppWidgetSupported) {
            Toast.makeText(this, "Launcher does not support requestPinAppWidget", Toast.LENGTH_LONG).show()
            return
        }

        runIo {
            val cur = store.getSettings()
            store.saveSettings(cur.copy(pendingTicker = ticker))
            val nonce = store.issuePinNonce(ticker)

            runUiIfAlive {
                val provider = ComponentName(this, StockWidgetProvider::class.java)
                val callbackIntent = Intent(this, InternalWidgetCommandReceiver::class.java).apply {
                    action = InternalWidgetCommandReceiver.ACTION_PIN_SUCCESS
                    putExtra(InternalWidgetCommandReceiver.EXTRA_PIN_NONCE, nonce)
                }
                val callbackFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val successCallback = PendingIntent.getBroadcast(
                    this,
                    (System.currentTimeMillis() % 100000).toInt(),
                    callbackIntent,
                    callbackFlags
                )

                // Verified in Phase 1: pass extras=null so HyperOS 4 Global falls through to standard Pin dialog
                val requested = manager.requestPinAppWidget(provider, null, successCallback)
                Log.i(TAG, "requestPinAppWidget(ticker=$ticker) -> $requested")
                if (!requested) {
                    Toast.makeText(this, "Unable to request pin widget", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun onClearApiKey() {
        runIo {
            val cur = store.getSettings()
            val nextProvider = if (cur.providerType == DataProviderType.TWELVE_DATA) {
                DataProviderType.YAHOO_FREE
            } else {
                cur.providerType
            }
            val ok = store.saveSettings(cur.copy(providerType = nextProvider, twelveDataApiKey = ""))
            runUiIfAlive {
                if (!ok) {
                    Toast.makeText(this, "Failed to clear API key", Toast.LENGTH_SHORT).show()
                    return@runUiIfAlive
                }
                updateApiKeyUi("")
                if (nextProvider == DataProviderType.YAHOO_FREE) radioYahoo.isChecked = true
                Toast.makeText(this, "API key cleared", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun onSaveSettings() {
        val provider = if (radioTwelve.isChecked) DataProviderType.TWELVE_DATA else DataProviderType.YAHOO_FREE
        val typedKey = apiKeyInput.text?.toString()?.trim().orEmpty()
        val extHours = cbExtendedHours.isChecked

        if (typedKey.isNotEmpty() && ApiKeySanitizer.normalize(typedKey) == null) {
            Toast.makeText(this, "API key format invalid (16–64 letters/digits)", Toast.LENGTH_SHORT).show()
            return
        }
        if (provider == DataProviderType.TWELVE_DATA && typedKey.isEmpty() && !hasSavedApiKey) {
            Toast.makeText(this, "Enter your free Twelve Data API key first", Toast.LENGTH_SHORT).show()
            return
        }

        runIo {
            val cur = store.getSettings()
            val finalKey = if (typedKey.isNotEmpty()) typedKey else cur.twelveDataApiKey
            val ok = store.saveSettings(
                cur.copy(
                    providerType = provider,
                    twelveDataApiKey = finalKey,
                    includeExtendedHours = extHours
                )
            )
            runUiIfAlive {
                if (!ok) {
                    Toast.makeText(this, "Failed to save settings", Toast.LENGTH_SHORT).show()
                    return@runUiIfAlive
                }
                updateApiKeyUi(finalKey)
                broadcastInternalCommand(
                    action = InternalWidgetCommandReceiver.ACTION_CONFIG_UPDATED,
                    appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                    force = true
                )
                Toast.makeText(this, "Saved: ${provider.displayName}", Toast.LENGTH_SHORT).show()
                loadActiveWidgetsAsync()
            }
        }
    }

    private fun broadcastInternalCommand(action: String, appWidgetId: Int, force: Boolean) {
        val intent = Intent(this, InternalWidgetCommandReceiver::class.java).apply {
            this.action = action
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            putExtra(InternalWidgetCommandReceiver.EXTRA_FORCE_REFRESH, force)
        }
        sendBroadcast(intent)
    }

    private fun loadActiveWidgetsAsync() {
        runIo {
            val manager = AppWidgetManager.getInstance(this)
            val ids = manager.getAppWidgetIds(ComponentName(this, StockWidgetProvider::class.java))
            val settings = store.getSettings()
            val rows = ArrayList<Triple<Int, String, StockQuoteData?>>(ids.size)
            for (id in ids) {
                val ticker = store.getWidgetTicker(id) ?: AppSettings.DEFAULT_TICKER
                val cached = store.getCachedQuote(settings.providerType, ticker, settings.includeExtendedHours)
                rows.add(Triple(id, ticker, cached))
            }

            runUiIfAlive {
                activeWidgetsContainer.removeAllViews()
                if (rows.isEmpty()) {
                    activeWidgetsContainer.addView(TextView(this).apply {
                        text = "No pinned widgets yet. Tap 'Add 2×2 Xiaomi Widget to Home' above."
                        textSize = 12f
                        alpha = 0.7f
                        setPadding(0, dp(4), 0, dp(8))
                    })
                    return@runUiIfAlive
                }

                for ((id, ticker, cached) in rows) {
                    val summary = if (cached != null) {
                        val ts = WidgetFormatting.formatQuoteTime(cached.quoteEpochSec)
                        val priceStr = WidgetFormatting.formatPrice(cached.price, cached.currency)
                        String.format(Locale.US, "#%d · %s · %s (%+.2f%%) · %s", id, ticker, priceStr, cached.changePercent, ts)
                    } else {
                        "#$id · $ticker · not fetched yet"
                    }

                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dp(4), 0, dp(4))
                    }
                    row.addView(TextView(this).apply {
                        text = summary
                        textSize = 13f
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    row.addView(Button(this).apply {
                        text = "Edit"
                        textSize = 11f
                        setOnClickListener {
                            editingWidgetId = id
                            loadStateAsync()
                        }
                    })
                    activeWidgetsContainer.addView(row)
                }
            }
        }
    }
}
