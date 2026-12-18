package dev.xiaomi.stockwidget

import dev.xiaomi.stockwidget.data.BoundedHttpsTransport
import dev.xiaomi.stockwidget.data.DeadlineExceededException
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class HttpTransportTest {

    @Test
    fun requireHttps_blocksCleartextHttp() {
        BoundedHttpsTransport.requireHttps("https://example.com/quote")
        try {
            BoundedHttpsTransport.requireHttps("http://example.com/quote")
            fail("Expected SecurityException for cleartext HTTP")
        } catch (_: SecurityException) {
            // expected
        }
    }

    @Test
    fun readBoundedUtf8_enforcesMaxBytesCap() {
        val ok = BoundedHttpsTransport.readBoundedUtf8(ByteArrayInputStream("hello".toByteArray()), maxBytes = 5)
        assertEquals("hello", ok)

        try {
            BoundedHttpsTransport.readBoundedUtf8(ByteArrayInputStream("123456".toByteArray()), maxBytes = 5)
            fail("Expected IOException when exceeding byte cap")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun get_abortsImmediatelyWhenDeadlineExhausted() {
        val transport = BoundedHttpsTransport(monotonicMs = { 5_000L })
        try {
            transport.get("https://example.com/quote", deadlineAtMs = 5_100L)
            fail("Expected DeadlineExceededException")
        } catch (_: DeadlineExceededException) {
            // expected
        }
    }
}
