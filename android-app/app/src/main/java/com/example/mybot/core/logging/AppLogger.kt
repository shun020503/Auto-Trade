package com.example.mybot.core.logging

import android.util.Log
import com.example.mybot.BuildConfig
import com.example.mybot.core.contracts.AppLogEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Structured, secret-redacting application logger exposing a bounded ring buffer [logs]
 * for the Logs UI feature while emitting formatted `[FEATURE][LAYER] message | context={k=v}` entries.
 */
interface AppLogger {
    val logs: StateFlow<List<AppLogEntry>>

    fun d(feature: String, layer: String, message: String, context: Map<String, Any?> = emptyMap())
    fun i(feature: String, layer: String, message: String, context: Map<String, Any?> = emptyMap())
    fun success(feature: String, layer: String, message: String, context: Map<String, Any?> = emptyMap())
    fun w(
        feature: String,
        layer: String,
        message: String,
        context: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null
    )
    fun e(
        feature: String,
        layer: String,
        message: String,
        context: Map<String, Any?> = emptyMap(),
        throwable: Throwable? = null
    )
    fun clear()
}

class DefaultAppLogger(
    private val isDebugBuild: Boolean = BuildConfig.DEBUG,
    private val maxEntries: Int = MAX_LOG_ENTRIES
) : AppLogger {

    companion object {
        const val MAX_LOG_ENTRIES = 150
        const val REDACTED_MASK = "****REDACTED****"
        const val LOGCAT_TAG = "QuantBot"

        private val SECRET_KEY_REGEX = Regex(
            "(?i)(api[_-]?key|api[_-]?secret|secret|passphrase|password|mt5password|signature|token|x-mbx-apikey|authorization)"
        )
        private val INLINE_SECRET_KV_REGEX = Regex(
            """(?i)\b(api[_-]?key|api[_-]?secret|secret|passphrase|password|mt5password|signature|token|x-mbx-apikey|authorization)\b(\s*[=:]\s*["']?)([^"'\s,&}\]]+)"""
        )
        private val BEARER_TOKEN_REGEX = Regex(
            """(?i)\bBearer\s+[A-Za-z0-9._\-+/=]{16,}"""
        )
        private val LONG_TOKEN_REGEX = Regex(
            """\b(?:[0-9a-fA-F]{24,}|(?=[A-Za-z0-9+/=_-]{24,}\b)(?=.*[A-Za-z])(?=.*\d)[A-Za-z0-9+/=_-]{24,})\b"""
        )

        private val CLOCK_FORMATTER = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
        }
        private val REUSABLE_DATE = object : ThreadLocal<Date>() {
            override fun initialValue(): Date = Date()
        }

        fun redactText(raw: String): String {
            if (raw.isEmpty()) return raw
            var sanitized = INLINE_SECRET_KV_REGEX.replace(raw) { match ->
                "${match.groupValues[1]}${match.groupValues[2]}$REDACTED_MASK"
            }
            sanitized = BEARER_TOKEN_REGEX.replace(sanitized, "Bearer $REDACTED_MASK")
            sanitized = LONG_TOKEN_REGEX.replace(sanitized, REDACTED_MASK)
            return sanitized
        }

        fun redactContext(context: Map<String, Any?>): Map<String, String> {
            if (context.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, String>(context.size)
            for ((k, v) in context) {
                val safeVal = if (SECRET_KEY_REGEX.containsMatchIn(k)) {
                    REDACTED_MASK
                } else {
                    redactText(v?.toString() ?: "null")
                }
                out[k] = safeVal
            }
            return out
        }
    }

    private val lock = Any()
    private val boundedCapacity: Int = maxEntries.coerceAtLeast(1)
    private val ringBuffer = ArrayDeque<AppLogEntry>(boundedCapacity + 1)
    private val _logs = MutableStateFlow<List<AppLogEntry>>(emptyList())
    override val logs: StateFlow<List<AppLogEntry>> = _logs.asStateFlow()

    private val logcatAvailable = AtomicBoolean(true)

    override fun d(feature: String, layer: String, message: String, context: Map<String, Any?>) {
        if (!isDebugBuild) return
        emit("DEBUG", feature, layer, message, context, null)
    }

    override fun i(feature: String, layer: String, message: String, context: Map<String, Any?>) {
        emit("INFO", feature, layer, message, context, null)
    }

    override fun success(feature: String, layer: String, message: String, context: Map<String, Any?>) {
        emit("SUCCESS", feature, layer, message, context, null)
    }

    override fun w(
        feature: String,
        layer: String,
        message: String,
        context: Map<String, Any?>,
        throwable: Throwable?
    ) {
        emit("WARN", feature, layer, message, context, throwable)
    }

    override fun e(
        feature: String,
        layer: String,
        message: String,
        context: Map<String, Any?>,
        throwable: Throwable?
    ) {
        emit("ERROR", feature, layer, message, context, throwable)
    }

    override fun clear() {
        synchronized(lock) {
            ringBuffer.clear()
            _logs.value = emptyList()
        }
    }

    private fun emit(
        level: String,
        feature: String,
        layer: String,
        message: String,
        context: Map<String, Any?>,
        throwable: Throwable?
    ) {
        val normFeature = feature.trim().uppercase(Locale.US).ifBlank { "APP" }
        val normLayer = layer.trim().uppercase(Locale.US).ifBlank { "CORE" }
        val safeMsg = redactText(message)
        val safeCtx = redactContext(context)
        val ctxSuffix = if (safeCtx.isNotEmpty()) {
            buildString(safeCtx.size * 24 + 14) {
                append(" | context={")
                var first = true
                for ((k, v) in safeCtx) {
                    if (!first) append(", ")
                    first = false
                    append(k).append('=').append(v)
                }
                append('}')
            }
        } else {
            ""
        }
        val causeSuffix = throwable?.let { t ->
            val cls = t::class.java.simpleName.ifBlank { "Throwable" }
            val msg = t.message?.takeIf { it.isNotBlank() }?.let { redactText(it) }
            if (msg != null) " | cause=$cls: $msg" else " | cause=$cls"
        } ?: ""

        val formattedLine = "[$normFeature][$normLayer] $safeMsg$ctxSuffix$causeSuffix"
        val entry = AppLogEntry(
            timestamp = formatClock(System.currentTimeMillis()),
            level = level,
            tag = normFeature,
            message = formattedLine
        )

        synchronized(lock) {
            ringBuffer.addFirst(entry)
            while (ringBuffer.size > boundedCapacity) {
                ringBuffer.removeLast()
            }
            _logs.value = ArrayList(ringBuffer)
        }

        // Never pass raw unredacted Throwable objects to Android Logcat (prevents secret/query leaks)
        writeLogcatSafe(level, formattedLine)
    }

    private fun writeLogcatSafe(level: String, line: String) {
        if (!logcatAvailable.get()) return
        try {
            when (level) {
                "DEBUG" -> Log.d(LOGCAT_TAG, line)
                "INFO", "SUCCESS" -> Log.i(LOGCAT_TAG, line)
                "WARN" -> Log.w(LOGCAT_TAG, line)
                "ERROR" -> Log.e(LOGCAT_TAG, line)
                else -> Log.i(LOGCAT_TAG, line)
            }
        } catch (_: RuntimeException) {
            // Pure JVM unit test without Android Looper/Log implementation
            logcatAvailable.set(false)
        } catch (_: LinkageError) {
            logcatAvailable.set(false)
        }
    }

    private fun formatClock(epochMs: Long): String {
        val fmt = CLOCK_FORMATTER.get() ?: SimpleDateFormat("HH:mm:ss", Locale.US)
        val date = REUSABLE_DATE.get() ?: Date(epochMs)
        date.time = epochMs
        return fmt.format(date)
    }
}
