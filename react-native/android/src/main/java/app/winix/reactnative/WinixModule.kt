package app.winix.reactnative

import android.content.Intent
import app.winix.sdk.Winix
import app.winix.sdk.WinixOptions
import com.facebook.react.bridge.ActivityEventListener
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Dynamic
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.ReadableType
import com.facebook.react.bridge.WritableMap

class WinixModule(private val context: ReactApplicationContext) : ReactContextBaseJavaModule(context), ActivityEventListener {
    init { runCatching { context.addActivityEventListener(this) } }
    override fun getName() = "WinixModule"

    private fun text(value: Dynamic?): String? = runCatching { if (value?.type == ReadableType.String) value.asString() else null }.getOrNull()

    private fun map(value: Dynamic?): ReadableMap? = runCatching { if (value?.type == ReadableType.Map) value.asMap() else null }.getOrNull()

    private fun invalidEvent(): WritableMap = Arguments.createMap().apply { putBoolean("accepted", false); putString("reason", "invalid_event") }

    private fun settle(promise: Promise, action: () -> Unit) {
        runCatching(action).onFailure { runCatching { promise.reject("WINIX_UNAVAILABLE", "Winix call failed") } }
    }

    @ReactMethod fun initialize(config: Dynamic, promise: Promise) = settle(promise) {
        val values = map(config)
        if (values == null) {
            promise.reject("WINIX_CONFIG", "Invalid configuration")
            return@settle
        }
        fun bool(key: String, fallback: Boolean = false) = if (values.hasKey(key) && values.getType(key) == ReadableType.Boolean) values.getBoolean(key) else fallback
        fun text(key: String, fallback: String) = if (values.hasKey(key) && values.getType(key) == ReadableType.String) values.getString(key) ?: fallback else fallback
        val developmentEndpoint = if (!values.hasKey("developmentEndpoint") || values.getType("developmentEndpoint") == ReadableType.Null) null else text("developmentEndpoint", "")
        val options = runCatching {
            WinixOptions(
                text("appId", ""), developmentEndpoint, environment = text("environment", "production"),
                collectionEnabled = bool("collectionEnabled", true), collectDeviceSignals = bool("collectDeviceSignals", true),
                collectAdvertisingId = bool("collectAdvertisingId"), allowLocalHttp = bool("allowLocalHttp"),
                winixAuthority = text("winixAuthority", "app.winix.attribution"), trustedWinixCertificate = text("trustedWinixCertificate", "").ifBlank { WinixOptions.PRODUCTION_WINIX_CERTIFICATE },
                diagnosticsLevel = text("diagnosticsLevel", "auto"),
                remoteDiagnostics = bool("remoteDiagnostics", true),
                localLogs = bool("localLogs"),
                collectAndroidId = bool("collectAndroidId", true),
            )
        }.getOrNull()
        if (options == null) promise.reject("WINIX_CONFIG", "Invalid configuration") else promise.resolve(Winix.initialize(context, options))
    }

    @ReactMethod fun track(name: Dynamic, properties: Dynamic, promise: Promise) = settle(promise) {
        val event = text(name)
        val values = if (properties.isNull) HashMap() else map(properties)?.toHashMap()
        if (event == null || values == null) {
            promise.resolve(invalidEvent())
            return@settle
        }
        Winix.track(event, values).whenComplete { result, error ->
            runCatching {
                if (error != null || result == null) promise.reject("WINIX_TRACK", "Unable to persist event")
                else promise.resolve(Arguments.createMap().apply { putBoolean("accepted", result.accepted); putString("eventId", result.eventId); putString("reason", result.reason) })
            }
        }
    }

    @ReactMethod fun handleLink(url: Dynamic, promise: Promise) = settle(promise) { promise.resolve(text(url)?.let { Winix.handleLink(it, context.currentActivity) } ?: false) }

    @ReactMethod fun flush(promise: Promise) = settle(promise) { Winix.flush(); promise.resolve(null) }

    @ReactMethod fun setCollectionEnabled(enabled: Dynamic, promise: Promise) = settle(promise) {
        if (enabled.type != ReadableType.Boolean) {
            promise.reject("WINIX_ARGUMENT", "setCollectionEnabled expects a boolean")
            return@settle
        }
        Winix.setCollectionEnabled(enabled.asBoolean())
        promise.resolve(null)
    }

    @ReactMethod fun deleteLocalData(promise: Promise) = settle(promise) { Winix.deleteLocalData(); promise.resolve(null) }

    @ReactMethod fun diagnostics(promise: Promise) = settle(promise) {
        Winix.diagnostics().whenComplete { value, error ->
            runCatching {
                if (error != null || value == null) promise.reject("WINIX_DIAGNOSTICS", "Diagnostics unavailable")
                else promise.resolve(Arguments.createMap().apply {
                    putBoolean("enabled", value.enabled); putString("installationId", value.installationId)
                    putInt("queued", value.queued); putDouble("queueBytes", value.queueBytes.toDouble())
                    putDouble("rejected", value.rejected.toDouble()); putDouble("expired", value.expired.toDouble())
                    putString("lastError", value.lastError); value.lastHttpStatus?.let { putInt("lastHttpStatus", it) }
                    putString("attributionStatus", value.attributionStatus); putString("attributionMethod", value.attributionMethod)
                    putMap("sources", Arguments.makeNativeMap(value.sourceStates))
                    putInt("diagnosticsQueued", value.diagnosticsQueued); putDouble("diagnosticsDropped", value.diagnosticsDropped.toDouble())
                    putBoolean("diagnosticsRemote", value.diagnosticsRemote)
                })
            }
        }
    }

    override fun onNewIntent(intent: Intent) { runCatching { Winix.handleIntent(context.currentActivity, intent) } }
    override fun onActivityResult(activity: android.app.Activity, requestCode: Int, resultCode: Int, data: Intent?) = Unit
    override fun invalidate() {
        runCatching { context.removeActivityEventListener(this) }
        super.invalidate()
    }
}
