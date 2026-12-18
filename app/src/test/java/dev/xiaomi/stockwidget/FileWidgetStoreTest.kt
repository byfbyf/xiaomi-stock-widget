package dev.xiaomi.stockwidget

import dev.xiaomi.stockwidget.data.FileWidgetStore
import dev.xiaomi.stockwidget.data.SecretCodec
import dev.xiaomi.stockwidget.model.AppSettings
import dev.xiaomi.stockwidget.model.ChartPoint
import dev.xiaomi.stockwidget.model.DataProviderType
import dev.xiaomi.stockwidget.model.StockQuoteData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class FileWidgetStoreTest {

    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    private fun fakeCodec(decryptCount: AtomicInteger = AtomicInteger(0)) = object : SecretCodec {
        override fun encrypt(plaintext: String) = "enc:$plaintext"
        override fun decrypt(encoded: String?): String {
            decryptCount.incrementAndGet()
            return encoded?.removePrefix("enc:").orEmpty()
        }
    }

    @Test
    fun remapWidgetIds_handlesOverlapAndSwapAndIsIdempotent() {
        val store = FileWidgetStore(tmp.newFolder(), fakeCodec())
        store.setWidgetTicker(5, "ORCL")
        store.setWidgetTicker(6, "NVDA")

        // Overlap: [5,6] -> [6,7] must NOT overwrite 6 before reading it!
        assertTrue(store.remapWidgetIds(intArrayOf(5, 6), intArrayOf(6, 7)))
        assertNull(store.getWidgetTicker(5))
        assertEquals("ORCL", store.getWidgetTicker(6))
        assertEquals("NVDA", store.getWidgetTicker(7))

        // Duplicate delivery of the same MIUI remap must be a no-op.
        assertFalse(store.remapWidgetIds(intArrayOf(5, 6), intArrayOf(6, 7)))
        assertEquals("ORCL", store.getWidgetTicker(6))
        assertEquals("NVDA", store.getWidgetTicker(7))

        // Swap: [6,7] -> [7,6]
        assertTrue(store.remapWidgetIds(intArrayOf(6, 7), intArrayOf(7, 6)))
        assertEquals("NVDA", store.getWidgetTicker(6))
        assertEquals("ORCL", store.getWidgetTicker(7))
    }

    @Test
    fun getOrBindWidgetTicker_doesNotOverwriteCorruptConfig() {
        val dir = tmp.newFolder()
        val store = FileWidgetStore(dir, fakeCodec())
        store.saveSettings(AppSettings(pendingTicker = "VOO"))

        val corruptFile = File(dir, "widget_42.json")
        corruptFile.writeText("{corrupt json", Charsets.UTF_8)

        assertEquals("VOO", store.getOrBindWidgetTicker(42))
        // Must NOT overwrite the corrupt file on disk.
        assertEquals("{corrupt json", corruptFile.readText(Charsets.UTF_8))
    }

    @Test
    fun pinNonces_supportsConcurrentPinsSingleUseAndExpiry() {
        val now = AtomicLong(1_000_000L)
        val store = FileWidgetStore(tmp.newFolder(), fakeCodec(), wallMs = now::get)

        val n1 = store.issuePinNonce("ORCL")
        val n2 = store.issuePinNonce("NVDA")

        // Both pins coexist; each is single-use.
        assertEquals("ORCL", store.consumePinNonce(n1))
        assertNull(store.consumePinNonce(n1))
        assertEquals("NVDA", store.consumePinNonce(n2))

        // Expiry check
        val n3 = store.issuePinNonce("VOO")
        now.addAndGet(FileWidgetStore.PIN_NONCE_TTL_MS + 1_000L)
        assertNull(store.consumePinNonce(n3))
    }

    @Test
    fun cache_keyedByRequestedTickerAndExtendedHours_andPruned() {
        val dir = tmp.newFolder()
        val now = AtomicLong(10_000_000L)
        val store = FileWidgetStore(dir, fakeCodec(), wallMs = now::get)

        val q = StockQuoteData(
            symbol = "BRK-B",
            price = 450.0,
            previousClose = 445.0,
            change = 5.0,
            changePercent = 1.12,
            quoteEpochSec = 1797541200L,
            fetchedAtMs = now.get(),
            points = listOf(ChartPoint(1, 445.0), ChartPoint(2, 450.0)),
            sessionStartSec = null,
            sessionEndSec = null,
            currency = "USD"
        )
        store.saveCachedQuote(DataProviderType.YAHOO_FREE, "BRK.B", extendedHours = true, data = q)

        assertNotNull(store.getCachedQuote(DataProviderType.YAHOO_FREE, "BRK.B", extendedHours = true))
        assertNull(store.getCachedQuote(DataProviderType.YAHOO_FREE, "BRK.B", extendedHours = false))
        assertNull(store.getCachedQuote(DataProviderType.YAHOO_FREE, "BRK-B", extendedHours = true))
    }

    @Test
    fun settings_memoizesDecryptionWhenFileUnchanged() {
        val decrypts = AtomicInteger(0)
        val store = FileWidgetStore(tmp.newFolder(), fakeCodec(decrypts))
        assertTrue(store.saveSettings(AppSettings(twelveDataApiKey = "ABCDEF0123456789")))

        assertEquals("ABCDEF0123456789", store.getSettings().twelveDataApiKey)
        assertEquals("ABCDEF0123456789", store.getSettings().twelveDataApiKey)
        assertEquals("Unchanged settings file should decrypt only once", 1, decrypts.get())
    }
}
