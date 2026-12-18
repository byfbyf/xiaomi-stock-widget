package dev.xiaomi.stockwidget.data

import java.io.IOException
import java.net.SocketTimeoutException

/** Small injectable seams so all core logic runs in plain-JVM unit tests. */
interface Logger {
    fun i(msg: String)
    fun w(msg: String)
    fun e(msg: String)

    object NONE : Logger {
        override fun i(msg: String) = Unit
        override fun w(msg: String) = Unit
        override fun e(msg: String) = Unit
    }
}

interface SecretCodec {
    fun encrypt(plaintext: String): String
    fun decrypt(encoded: String?): String
}

fun interface NetworkGate {
    fun isOnline(): Boolean

    companion object {
        val ALWAYS_ONLINE = NetworkGate { true }
    }
}

interface PowerSaverProbe {
    /** True whenever system Power Saver / Battery Saver is ON (used to throttle auto-refresh cadence). */
    fun isPowerSaveMode(): Boolean = isRestrictedInPowerSaver()

    /** True when system Power Saver is ON and this app is NOT exempted from battery optimization. */
    fun isRestrictedInPowerSaver(): Boolean

    companion object {
        val NONE = object : PowerSaverProbe {
            override fun isPowerSaveMode(): Boolean = false
            override fun isRestrictedInPowerSaver(): Boolean = false
        }
    }
}

object Clocks {
    /** Wall clock, used for data freshness / persisted timestamps. */
    val wallMs: () -> Long = { System.currentTimeMillis() }

    /** Monotonic clock, used for every deadline/timeout so wall-clock jumps can't break budgets. */
    val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L }
}

enum class FetchErrorKind {
    NETWORK,
    TIMEOUT,
    RATE_LIMITED,
    AUTH,
    PLAN_LIMITED,
    MISSING_KEY,
    NOT_FOUND,
    SERVER,
    PARSE,
    CLIENT;

    /** Only transient transport-level failures are worth trying on an alternate host. */
    val isFailoverable: Boolean
        get() = this == NETWORK || this == TIMEOUT || this == SERVER || this == RATE_LIMITED
}

class FetchException(
    val kind: FetchErrorKind,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/** Thrown by the transport when the caller-supplied overall deadline is exhausted. */
class DeadlineExceededException(message: String) : IOException(message)

internal object FetchErrors {
    fun fromHttpStatus(code: Int, source: String): FetchException {
        val kind = when (code) {
            401, 403 -> FetchErrorKind.AUTH
            404 -> FetchErrorKind.NOT_FOUND
            429 -> FetchErrorKind.RATE_LIMITED
            in 500..599 -> FetchErrorKind.SERVER
            else -> FetchErrorKind.CLIENT
        }
        return FetchException(kind, "$source HTTP $code")
    }

    fun classify(e: Throwable): FetchException = when (e) {
        is FetchException -> e
        is DeadlineExceededException, is SocketTimeoutException ->
            FetchException(FetchErrorKind.TIMEOUT, e.javaClass.simpleName, e)
        is IOException -> FetchException(FetchErrorKind.NETWORK, e.javaClass.simpleName, e)
        is SecurityException -> FetchException(FetchErrorKind.CLIENT, e.message ?: "SecurityException", e)
        is org.json.JSONException -> FetchException(FetchErrorKind.PARSE, "Malformed JSON", e)
        else -> FetchException(FetchErrorKind.PARSE, e.javaClass.simpleName, e)
    }
}
