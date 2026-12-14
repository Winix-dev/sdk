package app.winix.sdk

import org.json.JSONObject

internal object TraceLevel {
    val NAMES = setOf("off", "error", "warn", "info", "debug", "auto")
    val SERVER = setOf("off", "error", "warn", "info", "debug")
    private val ranks = mapOf("debug" to 10, "info" to 20, "warn" to 30, "error" to 40, "off" to 100)
    fun rank(level: String?) = ranks[level] ?: 100
    fun enabled(configured: String?, level: String) = rank(configured) < 100 && rank(level) >= rank(configured)
    fun stricter(first: String, second: String?) = if (second == null || rank(first) >= rank(second)) first else second
    fun store(options: WinixOptions) = when {
        !options.remoteDiagnostics -> "off"
        options.diagnosticsLevel == "auto" -> if (options.environment == "development") "debug" else "off"
        else -> options.diagnosticsLevel
    }
    fun local(options: WinixOptions) = if (options.diagnosticsLevel == "off" || options.diagnosticsLevel == "auto") "info" else options.diagnosticsLevel
}

internal object TraceSanitizer {
    private val key = Regex("[a-z][a-z0-9_]{0,31}")
    private val step = Regex("[a-z][a-z0-9_.]{0,63}")
    private val outcome = Regex("[a-z][a-z0-9_]{0,47}")
    private val code = Regex("[A-Za-z0-9_.:-]{1,64}")
    private val secret = Regex("[A-Za-z0-9_-]{32,}")

    fun attrs(values: Map<String, Any?>): JSONObject {
        val result = JSONObject()
        for ((name, value) in values.entries.take(16)) {
            if (!key.matches(name)) continue
            when (value) {
                null -> result.put(name, JSONObject.NULL)
                is Boolean, is Int, is Long -> result.put(name, value)
                is Double -> if (value.isFinite()) result.put(name, value)
                is Float -> if (value.isFinite()) result.put(name, value.toDouble())
                else -> result.put(name, secret.replace(value.toString().take(128), "[redacted]"))
            }
        }
        return result
    }

    fun step(value: String) = value.takeIf(step::matches) ?: "sdk.invalid_step"
    fun outcome(value: String) = value.lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z0-9_]"), "_").take(48).takeIf(outcome::matches) ?: "unknown"
    fun code(value: String?) = value?.take(64)?.takeIf(code::matches)
    fun failure(error: Throwable) = error.javaClass.simpleName.ifBlank { "Exception" }.take(64)
}
