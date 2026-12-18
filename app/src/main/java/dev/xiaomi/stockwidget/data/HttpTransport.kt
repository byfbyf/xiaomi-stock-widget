package dev.xiaomi.stockwidget.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class HttpResponse(
    val statusCode: Int,
    val body: String
)

interface HttpTransport {
    /**
     * @param deadlineAtMs absolute deadline on [Clocks.monotonicMs]; the whole request
     *   (DNS + connect + headers + body) is aborted once it passes.
     */
    fun get(url: String, headers: Map<String, String> = emptyMap(), deadlineAtMs: Long): HttpResponse
}

/**
 * HTTPS-only transport with:
 * - per-phase connect/read timeouts AND an overall wall deadline enforced by a watchdog that
 *   disconnects the socket (readTimeout alone is per-read and does not bound slow-drip bodies / DNS),
 * - no redirects, no HTTP cache,
 * - a hard response byte cap (Content-Length pre-check + streaming cap).
 */
class BoundedHttpsTransport(
    private val connectTimeoutMs: Int = 3_000,
    private val readTimeoutMs: Int = 3_000,
    private val maxResponseBytes: Int = 512 * 1024,
    private val monotonicMs: () -> Long = Clocks.monotonicMs,
    private val watchdog: ScheduledExecutorService = SHARED_WATCHDOG
) : HttpTransport {

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
        private const val MIN_REQUEST_WINDOW_MS = 250L

        private val SHARED_WATCHDOG: ScheduledExecutorService by lazy {
            ScheduledThreadPoolExecutor(1) { r ->
                Thread(r, "http-watchdog").apply { isDaemon = true }
            }.apply {
                removeOnCancelPolicy = true
                setKeepAliveTime(10, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }
        }

        internal fun requireHttps(url: String): URL {
            val parsed = URL(url)
            if (!parsed.protocol.equals("https", ignoreCase = true)) {
                throw SecurityException("Cleartext HTTP blocked")
            }
            return parsed
        }

        internal fun readBoundedUtf8(input: InputStream, maxBytes: Int): String {
            input.use { stream ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    total += n
                    if (total > maxBytes) {
                        throw IOException("HTTP response exceeded ${maxBytes}B cap")
                    }
                    out.write(buf, 0, n)
                }
                return out.toString("UTF-8")
            }
        }
    }

    override fun get(url: String, headers: Map<String, String>, deadlineAtMs: Long): HttpResponse {
        val parsed = requireHttps(url)
        val remaining = deadlineAtMs - monotonicMs()
        if (remaining < MIN_REQUEST_WINDOW_MS) {
            throw DeadlineExceededException("Deadline exhausted before request")
        }

        val conn = (parsed.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = minOf(connectTimeoutMs.toLong(), remaining).toInt()
            readTimeout = minOf(readTimeoutMs.toLong(), remaining).toInt()
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
            for ((k, v) in headers) {
                setRequestProperty(k, v)
            }
        }

        val timedOut = AtomicBoolean(false)
        val guard = watchdog.schedule({
            timedOut.set(true)
            conn.disconnect()
        }, remaining, TimeUnit.MILLISECONDS)

        return try {
            val code = conn.responseCode
            val declared = conn.contentLengthLong
            if (declared > maxResponseBytes) {
                throw IOException("Declared Content-Length $declared exceeds ${maxResponseBytes}B cap")
            }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream != null) readBoundedUtf8(stream, maxResponseBytes) else ""
            HttpResponse(statusCode = code, body = body)
        } catch (e: Exception) {
            if (timedOut.get()) throw DeadlineExceededException("Overall request deadline exceeded")
            throw e
        } finally {
            guard.cancel(false)
            conn.disconnect()
        }
    }
}
