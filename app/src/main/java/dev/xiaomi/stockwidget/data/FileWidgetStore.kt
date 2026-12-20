package dev.xiaomi.stockwidget.data

import dev.xiaomi.stockwidget.model.AppSettings
import dev.xiaomi.stockwidget.model.ChartPoint
import dev.xiaomi.stockwidget.model.DataProviderType
import dev.xiaomi.stockwidget.model.MarketSession
import dev.xiaomi.stockwidget.model.StockQuoteData
import dev.xiaomi.stockwidget.model.TickerSanitizer
import dev.xiaomi.stockwidget.model.WidgetConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

interface QuoteStoreBackend {
    fun getSettings(): AppSettings
    fun getOrBindWidgetTicker(appWidgetId: Int): String
    fun getCachedQuote(provider: DataProviderType, ticker: String, extendedHours: Boolean): StockQuoteData?
    fun saveCachedQuote(provider: DataProviderType, ticker: String, extendedHours: Boolean, data: StockQuoteData)
}

/**
 * Multiprocess-safe JSON file store shared by the UI process and `:widgetProvider`.
 *
 * - Every write is tmp-file + rename (atomic on the same filesystem); config/settings are fsync'd.
 *   A failed write never falls back to a non-atomic overwrite and is reported to the caller.
 * - "Missing" vs "corrupt" files are distinguished, so a transient/corrupt read never silently rebinds
 *   a widget to another ticker.
 * - Pin nonces are a bounded TTL map guarded by a cross-process file lock (single-use, multi-pin safe).
 * - ID remaps read-all-then-write (overlap/swap safe) and are journaled so repeated MIUI callbacks are idempotent.
 * - Quote caches are keyed by the *requested* ticker + provider + extended-hours flag and pruned by TTL/count.
 *
 * Pure JVM (no android.*) so it is covered by offline unit tests.
 */
class FileWidgetStore(
    private val dir: File,
    private val secrets: SecretCodec,
    private val log: Logger = Logger.NONE,
    private val wallMs: () -> Long = Clocks.wallMs
) : QuoteStoreBackend {

    companion object {
        const val CACHE_SCHEMA_VERSION = 2
        const val MAX_CACHE_FILES = 24
        const val CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000
        const val PIN_NONCE_TTL_MS = 120_000L
        const val MAX_PIN_NONCES = 8
        const val MAX_REMAP_JOURNAL = 16
        const val REMAP_JOURNAL_TTL_MS = 24L * 60 * 60 * 1000
        private const val STALE_TMP_MS = 60L * 60 * 1000
        private const val LEGACY_PIN_NONCE_FILE = "pin_nonce.json"

        private val RNG = SecureRandom()
        private val JVM_LOCKS = ConcurrentHashMap<String, Any>()

        internal fun safeTickerFileName(ticker: String): String {
            val sb = StringBuilder(ticker.length * 3)
            for (ch in ticker) {
                if (ch in 'A'..'Z' || ch in '0'..'9' || ch == '.' || ch == '-') {
                    sb.append(ch)
                } else {
                    sb.append('_').append(String.format("%02X", ch.code and 0xFF))
                }
            }
            return sb.toString()
        }
    }

    sealed class ReadResult {
        object Missing : ReadResult()
        object Corrupt : ReadResult()
        data class Ok(val obj: JSONObject) : ReadResult()
    }

    private val ioLock = Any()

    @Volatile
    private var settingsMemo: Pair<String, AppSettings>? = null

    @Volatile
    private var legacyCleaned = false

    // ---------------------------------------------------------------- files

    private fun settingsFile() = File(dir, "settings.json")
    private fun pinNonceFile() = File(dir, "pin_nonces.json")
    private fun remapJournalFile() = File(dir, "remap_journal.json")
    private fun widgetFile(appWidgetId: Int) = File(dir, "widget_$appWidgetId.json")
    private fun cacheFile(provider: DataProviderType, ticker: String, ext: Boolean) =
        File(dir, "cache_${provider.id}_${if (ext) "x" else "r"}_${safeTickerFileName(ticker)}.json")

    private fun ensureDir(): Boolean {
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) return false
        if (!legacyCleaned) {
            legacyCleaned = true
            File(dir, LEGACY_PIN_NONCE_FILE).delete()
        }
        return true
    }

    internal fun writeAtomic(target: File, content: String, durable: Boolean): Boolean {
        if (!ensureDir()) {
            log.e("store dir unavailable")
            return false
        }
        val tmp = File(dir, "${target.name}.${System.nanoTime()}.${RNG.nextInt() and 0x7fffffff}.tmp")
        return try {
            FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
                if (durable) out.fd.sync()
            }
            if (tmp.renameTo(target)) {
                true
            } else {
                log.e("writeAtomic rename failed for ${target.name}")
                tmp.delete()
                false
            }
        } catch (e: Exception) {
            log.e("writeAtomic failed for ${target.name}: ${e.javaClass.simpleName}")
            tmp.delete()
            false
        }
    }

    internal fun read(target: File): ReadResult {
        if (!target.exists()) return ReadResult.Missing
        return try {
            ReadResult.Ok(JSONObject(target.readText(Charsets.UTF_8)))
        } catch (e: Exception) {
            if (!target.exists()) return ReadResult.Missing
            log.w("read failed for ${target.name}: ${e.javaClass.simpleName}")
            ReadResult.Corrupt
        }
    }

    private fun readOk(target: File): JSONObject? = (read(target) as? ReadResult.Ok)?.obj

    /** In-process monitor + cross-process advisory file lock. */
    private fun <T> withCrossProcessLock(name: String, block: () -> T): T {
        ensureDir()
        val lockFile = File(dir, ".$name.lock")
        val monitor = JVM_LOCKS.getOrPut(lockFile.absolutePath) { Any() }
        synchronized(monitor) {
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use { return block() }
            }
        }
    }

    // ---------------------------------------------------------------- settings

    override fun getSettings(): AppSettings {
        val file = settingsFile()
        val raw = try {
            if (file.exists()) file.readText(Charsets.UTF_8) else null
        } catch (e: Exception) {
            log.w("settings read failed: ${e.javaClass.simpleName}")
            null
        } ?: return AppSettings()

        // Avoid a Keystore decrypt on every widget refresh when nothing changed (CPU/battery).
        settingsMemo?.let { (memoRaw, memo) -> if (memoRaw == raw) return memo }

        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return AppSettings()
        val encryptedKey = obj.optString("twelveDataApiKeyEnc", "")
        val settings = AppSettings(
            schemaVersion = obj.optInt("schemaVersion", AppSettings.CURRENT_SCHEMA_VERSION),
            providerType = DataProviderType.fromId(obj.optString("providerType", DataProviderType.YAHOO_FREE.id)),
            twelveDataApiKey = if (encryptedKey.isNotEmpty()) secrets.decrypt(encryptedKey) else "",
            includeExtendedHours = obj.optBoolean("includeExtendedHours", true),
            pendingTicker = TickerSanitizer.normalize(obj.optString("pendingTicker", AppSettings.DEFAULT_TICKER))
                ?: AppSettings.DEFAULT_TICKER
        )
        settingsMemo = raw to settings
        return settings
    }

    fun saveSettings(settings: AppSettings): Boolean {
        val encryptedKey = if (settings.twelveDataApiKey.isNotBlank()) {
            try {
                secrets.encrypt(settings.twelveDataApiKey)
            } catch (e: Exception) {
                log.e("API key encryption failed: ${e.javaClass.simpleName}")
                return false
            }
        } else {
            ""
        }
        val obj = JSONObject().apply {
            put("schemaVersion", AppSettings.CURRENT_SCHEMA_VERSION)
            put("providerType", settings.providerType.id)
            put("twelveDataApiKeyEnc", encryptedKey)
            put("includeExtendedHours", settings.includeExtendedHours)
            put("pendingTicker", TickerSanitizer.normalize(settings.pendingTicker) ?: AppSettings.DEFAULT_TICKER)
        }
        return synchronized(ioLock) { writeAtomic(settingsFile(), obj.toString(), durable = true) }
    }

    // ---------------------------------------------------------------- pin nonces

    private fun readNonces(now: Long): MutableList<JSONObject> {
        val arr = readOk(pinNonceFile())?.optJSONArray("entries") ?: return ArrayList()
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            if (e.optLong("expiresAtMs", 0L) >= now && e.optString("nonce").isNotEmpty()) out.add(e)
        }
        return out
    }

    private fun writeNonces(entries: List<JSONObject>): Boolean {
        val obj = JSONObject().apply {
            put("schemaVersion", 1)
            put("entries", JSONArray().apply { entries.forEach { put(it) } })
        }
        return writeAtomic(pinNonceFile(), obj.toString(), durable = true)
    }

    fun issuePinNonce(ticker: String): String {
        val bytes = ByteArray(16)
        RNG.nextBytes(bytes)
        val nonce = bytes.joinToString("") { "%02x".format(it) }
        withCrossProcessLock("pin") {
            val now = wallMs()
            val entries = readNonces(now)
            entries.add(JSONObject().apply {
                put("nonce", nonce)
                put("ticker", TickerSanitizer.normalize(ticker) ?: AppSettings.DEFAULT_TICKER)
                put("expiresAtMs", now + PIN_NONCE_TTL_MS)
            })
            writeNonces(entries.takeLast(MAX_PIN_NONCES))
        }
        return nonce
    }

    /** Single-use: returns the ticker bound to [providedNonce] and removes it, or null. */
    fun consumePinNonce(providedNonce: String?): String? {
        if (providedNonce.isNullOrBlank() || providedNonce.length > 64) return null
        val provided = providedNonce.toByteArray(Charsets.UTF_8)
        return withCrossProcessLock("pin") {
            val entries = readNonces(wallMs())
            val idx = entries.indexOfFirst {
                MessageDigest.isEqual(it.optString("nonce").toByteArray(Charsets.UTF_8), provided)
            }
            if (idx < 0) {
                null
            } else {
                val ticker = TickerSanitizer.normalize(entries[idx].optString("ticker", ""))
                entries.removeAt(idx)
                writeNonces(entries)
                ticker
            }
        }
    }

    // ---------------------------------------------------------------- widget configs

    fun getWidgetConfig(appWidgetId: Int): WidgetConfig? = when (val r = read(widgetFile(appWidgetId))) {
        is ReadResult.Ok -> parseConfig(appWidgetId, r.obj)
        else -> null
    }

    private fun parseConfig(appWidgetId: Int, obj: JSONObject): WidgetConfig? {
        val ticker = TickerSanitizer.normalize(obj.optString("ticker", "")) ?: return null
        return WidgetConfig(
            schemaVersion = obj.optInt("schemaVersion", WidgetConfig.CURRENT_SCHEMA_VERSION),
            appWidgetId = appWidgetId,
            ticker = ticker,
            range = obj.optString("range", "1d"),
            updatedAtMs = obj.optLong("updatedAtMs", 0L)
        )
    }

    fun getWidgetTicker(appWidgetId: Int): String? = getWidgetConfig(appWidgetId)?.ticker

    override fun getOrBindWidgetTicker(appWidgetId: Int): String = synchronized(ioLock) {
        when (val r = read(widgetFile(appWidgetId))) {
            is ReadResult.Ok -> parseConfig(appWidgetId, r.obj)?.ticker ?: run {
                log.w("widget $appWidgetId config invalid; not rebinding")
                getSettings().pendingTicker
            }
            ReadResult.Corrupt -> {
                // Never overwrite a config we failed to read; display fallback only.
                log.w("widget $appWidgetId config unreadable; not rebinding")
                getSettings().pendingTicker
            }
            ReadResult.Missing -> {
                val ticker = getSettings().pendingTicker
                setWidgetTicker(appWidgetId, ticker)
                ticker
            }
        }
    }

    fun setWidgetTicker(appWidgetId: Int, ticker: String, range: String = "1d"): Boolean {
        val norm = TickerSanitizer.normalize(ticker) ?: AppSettings.DEFAULT_TICKER
        val obj = JSONObject().apply {
            put("schemaVersion", WidgetConfig.CURRENT_SCHEMA_VERSION)
            put("appWidgetId", appWidgetId)
            put("ticker", norm)
            put("range", range)
            put("updatedAtMs", wallMs())
        }
        return synchronized(ioLock) { writeAtomic(widgetFile(appWidgetId), obj.toString(), durable = true) }
    }

    fun deleteWidget(appWidgetId: Int) {
        synchronized(ioLock) { widgetFile(appWidgetId).delete() }
    }

    /**
     * Migrates configs old[i] -> new[i]. Reads every source config before writing anything so
     * overlapping or swapped ID sets are safe, and journals the (old,new) signature so the same
     * remap delivered to N widgets (MIUI sends it per widget) is applied exactly once.
     *
     * @return true if the remap was applied by this call.
     */
    fun remapWidgetIds(oldIds: IntArray?, newIds: IntArray?): Boolean {
        if (oldIds == null || newIds == null) return false
        val count = minOf(oldIds.size, newIds.size)
        if (count == 0) return false
        val signature = oldIds.take(count).joinToString(",") + "->" + newIds.take(count).joinToString(",")

        return synchronized(ioLock) {
            val now = wallMs()
            val journal = readRemapJournal(now)
            if (journal.any { it.optString("sig") == signature }) return@synchronized false

            // 1. Snapshot all sources first.
            val moves = ArrayList<Pair<Int, WidgetConfig?>>(count)
            for (i in 0 until count) {
                if (oldIds[i] == newIds[i]) continue
                moves.add(newIds[i] to getWidgetConfig(oldIds[i]))
            }
            // 2. Write destinations (or clear stale ones whose source had no config).
            for ((newId, cfg) in moves) {
                if (cfg != null) setWidgetTicker(newId, cfg.ticker, cfg.range) else widgetFile(newId).delete()
            }
            // 3. Delete sources that are not themselves destinations.
            val newSet = newIds.take(count).toHashSet()
            for (i in 0 until count) {
                if (oldIds[i] !in newSet) widgetFile(oldIds[i]).delete()
            }

            journal.add(JSONObject().apply {
                put("sig", signature)
                put("atMs", now)
            })
            writeAtomic(
                remapJournalFile(),
                JSONObject().apply {
                    put("schemaVersion", 1)
                    put("entries", JSONArray().apply { journal.takeLast(MAX_REMAP_JOURNAL).forEach { put(it) } })
                }.toString(),
                durable = true
            )
            true
        }
    }

    private fun readRemapJournal(now: Long): MutableList<JSONObject> {
        val arr = readOk(remapJournalFile())?.optJSONArray("entries") ?: return ArrayList()
        val out = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            if (now - e.optLong("atMs", 0L) <= REMAP_JOURNAL_TTL_MS) out.add(e)
        }
        return out
    }

    // ---------------------------------------------------------------- quote cache

    override fun getCachedQuote(provider: DataProviderType, ticker: String, extendedHours: Boolean): StockQuoteData? {
        val obj = readOk(cacheFile(provider, ticker, extendedHours)) ?: return null
        return try {
            if (obj.optInt("schemaVersion", 0) != CACHE_SCHEMA_VERSION) return null
            if (obj.optString("ticker") != ticker) return null
            val ptsArr = obj.optJSONArray("points") ?: JSONArray()
            val points = ArrayList<ChartPoint>(ptsArr.length())
            for (i in 0 until ptsArr.length()) {
                val p = ptsArr.getJSONObject(i)
                points.add(ChartPoint(p.getLong("t"), p.getDouble("p"), p.optBoolean("e", false)))
            }
            val session = runCatching {
                MarketSession.valueOf(obj.optString("marketSession", MarketSession.REGULAR.name))
            }.getOrDefault(MarketSession.REGULAR)
            StockQuoteData(
                symbol = obj.getString("symbol"),
                price = obj.getDouble("price"),
                previousClose = obj.getDouble("previousClose"),
                change = obj.getDouble("change"),
                changePercent = obj.getDouble("changePercent"),
                quoteEpochSec = obj.getLong("quoteEpochSec"),
                fetchedAtMs = obj.getLong("fetchedAtMs"),
                points = points,
                sessionStartSec = optPositiveLong(obj, "sessionStartSec"),
                sessionEndSec = optPositiveLong(obj, "sessionEndSec"),
                regularEndSec = optPositiveLong(obj, "regularEndSec"),
                marketSession = session,
                delayMinutes = obj.optInt("delayMinutes", 0),
                isCachedFallback = false,
                currency = obj.optString("currency", "").ifBlank { null },
                tradingWindowStartSec = optPositiveLong(obj, "windowStartSec"),
                tradingWindowEndSec = optPositiveLong(obj, "windowEndSec"),
                exchangeTimezone = obj.optString("exchangeTz", "").ifBlank { null }
            )
        } catch (e: Exception) {
            log.w("cached quote parse failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun optPositiveLong(obj: JSONObject, key: String): Long? = obj.optLong(key, -1L).takeIf { it > 0 }

    override fun saveCachedQuote(provider: DataProviderType, ticker: String, extendedHours: Boolean, data: StockQuoteData) {
        val ptsArr = JSONArray()
        for (pt in data.points) {
            ptsArr.put(JSONObject().apply {
                put("t", pt.epochSec)
                put("p", pt.price)
                if (pt.isExtended) put("e", true)
            })
        }
        val obj = JSONObject().apply {
            put("schemaVersion", CACHE_SCHEMA_VERSION)
            put("ticker", ticker)
            put("symbol", data.symbol)
            put("price", data.price)
            put("previousClose", data.previousClose)
            put("change", data.change)
            put("changePercent", data.changePercent)
            put("quoteEpochSec", data.quoteEpochSec)
            put("fetchedAtMs", data.fetchedAtMs)
            put("points", ptsArr)
            data.sessionStartSec?.let { put("sessionStartSec", it) }
            data.sessionEndSec?.let { put("sessionEndSec", it) }
            data.regularEndSec?.let { put("regularEndSec", it) }
            data.currency?.let { put("currency", it) }
            data.tradingWindowStartSec?.let { put("windowStartSec", it) }
            data.tradingWindowEndSec?.let { put("windowEndSec", it) }
            data.exchangeTimezone?.let { put("exchangeTz", it) }
            put("marketSession", data.marketSession.name)
            put("delayMinutes", data.delayMinutes)
        }
        // Cache is disposable: skip fsync to save I/O.
        synchronized(ioLock) {
            writeAtomic(cacheFile(provider, ticker, extendedHours), obj.toString(), durable = false)
            pruneFiles()
        }
    }

    private fun pruneFiles() {
        val now = wallMs()
        val all = dir.listFiles() ?: return
        val caches = ArrayList<File>()
        for (f in all) {
            val name = f.name
            when {
                name.endsWith(".tmp") && now - f.lastModified() > STALE_TMP_MS -> f.delete()
                name.startsWith("cache_") && name.endsWith(".json") -> {
                    if (now - f.lastModified() > CACHE_TTL_MS) f.delete() else caches.add(f)
                }
            }
        }
        if (caches.size > MAX_CACHE_FILES) {
            caches.sortBy { it.lastModified() }
            for (i in 0 until caches.size - MAX_CACHE_FILES) caches[i].delete()
        }
    }
}
