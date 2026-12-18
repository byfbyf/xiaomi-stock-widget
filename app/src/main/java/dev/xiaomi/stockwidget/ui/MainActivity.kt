package dev.xiaomi.stockwidget.ui

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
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
    }

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "main-ui-io").apply { isDaemon = true }
    }

    private lateinit var store: WidgetStore
    private lateinit var tickerInput: EditText
    private lateinit var updateExistingBtn: Button
    private lateinit var cancelEditBtn: TextView
    private lateinit var addWidgetBtn: Button
    private lateinit var activeWidgetsContainer: LinearLayout
    private lateinit var swExtendedHours: Switch
    private lateinit var segYahoo: TextView
    private lateinit var segTwelve: TextView
    private lateinit var sectionApiKey: LinearLayout
    private lateinit var apiKeyInput: EditText
    private lateinit var btnToggleKey: TextView
    private lateinit var btnClearKey: TextView
    private lateinit var batteryBannerCard: LinearLayout

    private var editingWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID
    private var selectedProvider: DataProviderType = DataProviderType.YAHOO_FREE
    private var apiKeyVisible: Boolean = false
    private var hasSavedApiKey: Boolean = false
    private var bindingUi: Boolean = false
    private val tileBitmaps = ArrayList<Bitmap>()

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
        updateBatteryBanner()
        loadActiveWidgetsAsync()
    }

    override fun onDestroy() {
        super.onDestroy()
        recycleTileBitmaps()
        ioExecutor.shutdown()
    }

    private fun recycleTileBitmaps() {
        for (bmp in tileBitmaps) {
            if (!bmp.isRecycled) bmp.recycle()
        }
        tileBitmaps.clear()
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
        val padH = dp(14)
        val padTop = dp(12)
        val padBot = dp(24)
        contentRoot.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(padH + sys.left, padTop + sys.top, padH + sys.right, padBot + sys.bottom)
            }
            insets
        }

        tickerInput = findViewById<EditText>(R.id.et_ticker).apply {
            filters = arrayOf(InputFilter.AllCaps(), InputFilter.LengthFilter(12))
        }
        updateExistingBtn = findViewById<Button>(R.id.btn_update_existing).apply {
            setOnClickListener { onUpdateExistingWidget() }
        }
        cancelEditBtn = findViewById<TextView>(R.id.btn_cancel_edit).apply {
            setOnClickListener {
                editingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
                loadStateAsync()
            }
        }
        addWidgetBtn = findViewById<Button>(R.id.btn_add_widget).apply {
            setOnClickListener { onPinNewWidget() }
        }
        activeWidgetsContainer = findViewById(R.id.container_active_widgets)

        findViewById<View>(R.id.btn_refresh_all).setOnClickListener {
            broadcastInternalCommand(
                action = InternalWidgetCommandReceiver.ACTION_MANUAL_REFRESH,
                appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                force = true
            )
            Toast.makeText(this, "Refreshing…", Toast.LENGTH_SHORT).show()
            activeWidgetsContainer.postDelayed({ loadActiveWidgetsAsync() }, 2_500L)
        }

        swExtendedHours = findViewById<Switch>(R.id.sw_extended_hours).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (!bindingUi) persistSettingsQuick(selectedProvider, isChecked)
            }
        }

        segYahoo = findViewById<TextView>(R.id.seg_yahoo).apply {
            setOnClickListener { onSelectProvider(DataProviderType.YAHOO_FREE) }
        }
        segTwelve = findViewById<TextView>(R.id.seg_twelve).apply {
            setOnClickListener { onSelectProvider(DataProviderType.TWELVE_DATA) }
        }

        sectionApiKey = findViewById(R.id.section_api_key)
        apiKeyInput = findViewById(R.id.et_api_key)
        btnToggleKey = findViewById<TextView>(R.id.btn_toggle_key).apply {
            setOnClickListener { toggleApiKeyVisibility() }
        }
        btnClearKey = findViewById<TextView>(R.id.btn_clear_key).apply {
            setOnClickListener { onClearApiKey() }
        }
        findViewById<Button>(R.id.btn_save_settings).setOnClickListener { onSaveApiKeyAndProvider() }

        batteryBannerCard = findViewById(R.id.card_battery_banner)
        findViewById<View>(R.id.btn_battery_settings).setOnClickListener { openAppBatterySettings() }
    }

    private fun updateSegmentUi(provider: DataProviderType) {
        selectedProvider = provider
        val isTwelve = provider == DataProviderType.TWELVE_DATA
        segYahoo.setBackgroundResource(if (!isTwelve) R.drawable.bg_seg_active else 0)
        segYahoo.setTextColor(getColor(if (!isTwelve) R.color.app_text_primary else R.color.app_text_secondary))
        segTwelve.setBackgroundResource(if (isTwelve) R.drawable.bg_seg_active else 0)
        segTwelve.setTextColor(getColor(if (isTwelve) R.color.app_text_primary else R.color.app_text_secondary))
        sectionApiKey.visibility = if (isTwelve) View.VISIBLE else View.GONE
    }

    private fun onSelectProvider(provider: DataProviderType) {
        if (provider == selectedProvider && (provider == DataProviderType.YAHOO_FREE || hasSavedApiKey)) return
        updateSegmentUi(provider)
        if (provider == DataProviderType.YAHOO_FREE || hasSavedApiKey) {
            persistSettingsQuick(provider, swExtendedHours.isChecked)
        }
    }

    private fun persistSettingsQuick(provider: DataProviderType, extHours: Boolean) {
        runIo {
            val cur = store.getSettings()
            val ok = store.saveSettings(cur.copy(providerType = provider, includeExtendedHours = extHours))
            runUiIfAlive {
                if (!ok) return@runUiIfAlive
                broadcastInternalCommand(
                    action = InternalWidgetCommandReceiver.ACTION_CONFIG_UPDATED,
                    appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                    force = true
                )
                activeWidgetsContainer.postDelayed({ loadActiveWidgetsAsync() }, 2_500L)
            }
        }
    }

    private fun updateBatteryBanner() {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        val ignoring = if (pm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pm.isIgnoringBatteryOptimizations(packageName)
        } else {
            true
        }
        batteryBannerCard.visibility = if (ignoring) View.GONE else View.VISIBLE
    }

    private fun openAppBatterySettings() {
        val details = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)
        )
        try {
            startActivity(details)
        } catch (_: Exception) {
            Toast.makeText(this, "Settings → Apps → Stock Widget → Battery saver", Toast.LENGTH_LONG).show()
        }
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
            apiKeyInput.hint = "Saved ${ApiKeySanitizer.mask(savedKey)}"
            btnClearKey.visibility = View.VISIBLE
        } else {
            apiKeyInput.hint = "API Key"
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

            runUiIfAlive {
                bindingUi = true
                swExtendedHours.isChecked = settings.includeExtendedHours
                updateApiKeyUi(settings.twelveDataApiKey)
                updateSegmentUi(settings.providerType)
                bindingUi = false

                val editing = targetEditId != AppWidgetManager.INVALID_APPWIDGET_ID
                updateExistingBtn.visibility = if (editing) View.VISIBLE else View.GONE
                cancelEditBtn.visibility = if (editing) View.VISIBLE else View.GONE
                addWidgetBtn.visibility = if (editing) View.GONE else View.VISIBLE
                tickerInput.setText(boundTicker)
                if (editing) tickerInput.setSelection(boundTicker.length)
            }
        }
    }

    private fun onUpdateExistingWidget() {
        val ticker = TickerSanitizer.normalize(tickerInput.text?.toString())
        if (ticker == null) {
            Toast.makeText(this, "Invalid ticker", Toast.LENGTH_SHORT).show()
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
                    Toast.makeText(this, "Failed to save", Toast.LENGTH_SHORT).show()
                    return@runUiIfAlive
                }
                broadcastInternalCommand(
                    action = InternalWidgetCommandReceiver.ACTION_CONFIG_UPDATED,
                    appWidgetId = targetId,
                    force = true
                )
                editingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
                loadStateAsync()
                loadActiveWidgetsAsync()
                activeWidgetsContainer.postDelayed({ loadActiveWidgetsAsync() }, 2_000L)
            }
        }
    }

    private fun onPinNewWidget() {
        val ticker = TickerSanitizer.normalize(tickerInput.text?.toString())
        if (ticker == null) {
            Toast.makeText(this, "Invalid ticker", Toast.LENGTH_SHORT).show()
            return
        }

        val manager = AppWidgetManager.getInstance(this)
        if (!manager.isRequestPinAppWidgetSupported) {
            Toast.makeText(this, "Pin widget unsupported", Toast.LENGTH_SHORT).show()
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

                val requested = manager.requestPinAppWidget(provider, null, successCallback)
                Log.i(TAG, "requestPinAppWidget(ticker=$ticker) -> $requested")
                if (!requested) {
                    Toast.makeText(this, "Unable to pin widget", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun onClearApiKey() {
        runIo {
            val cur = store.getSettings()
            val ok = store.saveSettings(cur.copy(providerType = DataProviderType.YAHOO_FREE, twelveDataApiKey = ""))
            runUiIfAlive {
                if (!ok) return@runUiIfAlive
                updateApiKeyUi("")
                updateSegmentUi(DataProviderType.YAHOO_FREE)
                broadcastInternalCommand(
                    action = InternalWidgetCommandReceiver.ACTION_CONFIG_UPDATED,
                    appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                    force = true
                )
                Toast.makeText(this, "Key cleared", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun onSaveApiKeyAndProvider() {
        val typedKey = apiKeyInput.text?.toString()?.trim().orEmpty()
        if (typedKey.isNotEmpty() && ApiKeySanitizer.normalize(typedKey) == null) {
            Toast.makeText(this, "Invalid API key format", Toast.LENGTH_SHORT).show()
            return
        }
        if (typedKey.isEmpty() && !hasSavedApiKey) {
            Toast.makeText(this, "Enter API key", Toast.LENGTH_SHORT).show()
            return
        }

        runIo {
            val cur = store.getSettings()
            val finalKey = if (typedKey.isNotEmpty()) typedKey else cur.twelveDataApiKey
            val ok = store.saveSettings(
                cur.copy(
                    providerType = DataProviderType.TWELVE_DATA,
                    twelveDataApiKey = finalKey,
                    includeExtendedHours = swExtendedHours.isChecked
                )
            )
            runUiIfAlive {
                if (!ok) return@runUiIfAlive
                updateApiKeyUi(finalKey)
                broadcastInternalCommand(
                    action = InternalWidgetCommandReceiver.ACTION_CONFIG_UPDATED,
                    appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                    force = true
                )
                Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
                activeWidgetsContainer.postDelayed({ loadActiveWidgetsAsync() }, 2_500L)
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

    private data class TileModel(
        val id: Int,
        val ticker: String,
        val quote: StockQuoteData?,
        val sparkline: Bitmap
    )

    private fun loadActiveWidgetsAsync() {
        runIo {
            val manager = AppWidgetManager.getInstance(this)
            val ids = manager.getAppWidgetIds(ComponentName(this, StockWidgetProvider::class.java))
            val settings = store.getSettings()
            val tiles = ArrayList<TileModel>(ids.size)
            for (id in ids) {
                val ticker = store.getWidgetTicker(id) ?: AppSettings.DEFAULT_TICKER
                val cached = store.getCachedQuote(settings.providerType, ticker, settings.includeExtendedHours)
                val bmp = SparklineRenderer.render(cached, 200, 64)
                tiles.add(TileModel(id, ticker, cached, bmp))
            }

            runUiIfAlive {
                recycleTileBitmaps()
                activeWidgetsContainer.removeAllViews()
                if (tiles.isEmpty()) {
                    activeWidgetsContainer.addView(TextView(this).apply {
                        text = "No widgets pinned"
                        textSize = 13.5f
                        setTextColor(getColor(R.color.app_text_secondary))
                        setPadding(dp(4), dp(8), dp(4), dp(8))
                    })
                    return@runUiIfAlive
                }

                val gap = dp(8)
                for (i in tiles.indices step 2) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            if (i > 0) topMargin = gap
                        }
                    }

                    val left = tiles[i]
                    tileBitmaps.add(left.sparkline)
                    row.addView(buildWidgetTile(left), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = gap / 2
                    })

                    if (i + 1 < tiles.size) {
                        val right = tiles[i + 1]
                        tileBitmaps.add(right.sparkline)
                        row.addView(buildWidgetTile(right), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = gap / 2
                        })
                    } else {
                        row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply {
                            marginStart = gap / 2
                        })
                    }
                    activeWidgetsContainer.addView(row)
                }
            }
        }
    }

    private fun buildWidgetTile(tile: TileModel): View {
        val q = tile.quote
        val isUp = (q?.change ?: 0.0) >= 0.0
        val accent = getColor(if (isUp) R.color.app_up else R.color.app_down)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_bento_card)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                editingWidgetId = tile.id
                loadStateAsync()
            }
        }

        // Top row: Ticker + % change
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(TextView(this).apply {
            text = tile.ticker
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(getColor(R.color.app_text_primary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        topRow.addView(TextView(this).apply {
            text = if (q != null) String.format(Locale.US, "%+.2f%%", q.changePercent) else "--"
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (q != null) accent else getColor(R.color.app_text_secondary))
        })
        card.addView(topRow)

        // Middle: Real live sparkline
        card.addView(ImageView(this).apply {
            setImageBitmap(tile.sparkline)
            scaleType = ImageView.ScaleType.FIT_XY
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(36)).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
        })

        // Bottom: Price
        card.addView(TextView(this).apply {
            text = if (q != null) WidgetFormatting.formatPrice(q.price, q.currency) else "--"
            textSize = 16.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(getColor(R.color.app_text_primary))
        })

        return card
    }
}
