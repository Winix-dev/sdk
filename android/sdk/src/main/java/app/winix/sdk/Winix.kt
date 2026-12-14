package app.winix.sdk

import android.app.Activity
import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteReadOnlyDatabaseException
import android.net.ConnectivityManager
import android.net.Network
import android.net.TrafficStats
import android.os.Bundle
import android.security.NetworkSecurityPolicy
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal data class Consent(val deletion: Boolean = false, val withdrawal: Boolean = false, val requested: Boolean? = null) {
    val empty get() = !deletion && !withdrawal && requested == null

    fun then(call: Consent) = Consent(deletion || call.deletion, withdrawal || call.withdrawal || call.deletion, call.requested ?: requested)

    fun encode() = (if (deletion) "delete" else if (withdrawal) "disable" else "none") + ";" + when (requested) { true -> "1"; false -> "0"; null -> "" }

    companion object {
        const val FILE = "winix-pending.consent"

        fun decode(text: String): Consent? {
            val parts = text.trim().split(";")
            if (parts.size != 2) return null
            val requested = when (parts[1]) { "1" -> true; "0" -> false; "" -> null; else -> return null }
            return when (parts[0]) {
                "delete" -> Consent(true, true, requested)
                "disable" -> Consent(false, true, requested)
                "none" -> Consent(false, false, requested)
                else -> null
            }
        }
    }
}

object Winix {
    @Volatile private var engine: Engine? = null
    @Volatile private var initializationError: String? = null
    @Volatile private var oaid: OaidProvider? = null
    @Volatile private var appContext: Context? = null
    private var pending = Consent()
    private val consentWriter = java.util.concurrent.ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue()) { Workers.thread("winix-consent", it) }

    @Synchronized fun initialize(context: Context?, options: WinixOptions?): Boolean {
        if (context == null || options == null) {
            initializationError = "invalid_configuration"
            return false
        }
        if (!isMainProcess(context)) {
            initializationError = "secondary_process"
            return false
        }
        return try {
            options.validate()
            val effective = options.forBuild(isDebuggable(context))
            val current = engine
            if (current != null) {
                if (current.options != effective) {
                    initializationError = "already_initialized_with_different_options"
                    current.record("warn", "sdk.init", "rejected", "different_options")
                    if (current.options.collectionEnabled && !effective.collectionEnabled) current.setEnabled(false)
                }
                current.options == effective
            } else {
                val created = Engine(context.applicationContext, effective, oaid, pending)
                engine = created
                pending = Consent()
                if (effective.developmentEndpoint != options.developmentEndpoint) created.record("warn", "sdk.init", "development_endpoint_ignored", "release_build")
                if (effective.environment != options.environment) created.record("warn", "sdk.init", "development_environment_ignored", "release_build")
                true
            }
        } catch (error: Exception) {
            initializationError = "invalid_configuration"
            if (options.localLogs) Log.e("WinixSDK", "sdk.init invalid_configuration code=" + (error.message ?: "unknown"))
            false
        }
    }

    fun registerOaidProvider(provider: OaidProvider?) {
        if (provider == null) return
        oaid = provider
        engine?.registerOaid(provider)
    }

    fun track(name: String?, properties: Map<String, Any?>? = emptyMap()): CompletableFuture<TrackResult> {
        if (name == null) return CompletableFuture.completedFuture(TrackResult(false, reason = "invalid_event"))
        return engine?.track(name, properties ?: emptyMap()) ?: CompletableFuture.completedFuture(TrackResult(false, reason = initializationError ?: "not_initialized"))
    }

    fun handleLink(url: String?): Boolean = handleLink(url, null)
    fun handleLink(url: String?, activity: Activity?): Boolean = url?.let { engine?.link(it, activity) } ?: false
    fun handleIntent(intent: Intent?): Boolean = handleIntent(null, intent)
    fun handleIntent(activity: Activity?, intent: Intent?): Boolean = intent?.dataString?.let { url -> engine?.link(url, activity, intent) } ?: false
    fun flush() { engine?.flush() }
    fun setCollectionEnabled(enabled: Boolean) {
        val current = synchronized(this) { engine ?: run { remember(Consent(withdrawal = !enabled, requested = enabled)); null } }
        current?.setEnabled(enabled)
    }

    fun deleteLocalData() {
        val current = synchronized(this) { engine ?: run { remember(Consent(deletion = true, withdrawal = true, requested = false)); null } }
        current?.delete()
    }

    internal fun isDebuggable(context: Context): Boolean =
        runCatching { (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 }.getOrDefault(false)

    internal fun isMainProcess(context: Context): Boolean {
        val expected = runCatching { context.applicationInfo?.processName }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return true
        val current = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 28) Application.getProcessName()
            else context.getSystemService(android.app.ActivityManager::class.java)?.runningAppProcesses?.firstOrNull { it.pid == android.os.Process.myPid() }?.processName
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return true
        return current == expected
    }

    internal fun attach(context: Context) {
        if (appContext == null) appContext = runCatching { context.applicationContext }.getOrNull() ?: context
    }

    private fun remember(call: Consent) {
        pending = pending.then(call)
        val context = appContext ?: return
        runCatching { consentWriter.execute { runCatching { writePending(context, (readPendingFile(context) ?: Consent()).then(call)) } } }
    }

    private fun pendingFile(context: Context) = java.io.File(context.noBackupFilesDir, Consent.FILE)

    private fun readPendingFile(context: Context): Consent? = pendingFile(context).takeIf { it.isFile }?.readText()?.let(Consent::decode)

    private fun writePending(context: Context, value: Consent) {
        val file = pendingFile(context)
        file.parentFile?.mkdirs()
        val temp = java.io.File(file.path + ".tmp")
        java.io.FileOutputStream(temp).use { stream ->
            stream.write(value.encode().toByteArray())
            stream.fd.sync()
        }
        check(temp.renameTo(file))
    }

    internal fun readPending(context: Context): Consent? =
        runCatching { consentWriter.submit<Consent?> { runCatching { readPendingFile(context) }.getOrNull() }.get(2, TimeUnit.SECONDS) }.getOrNull()

    internal fun clearPending(context: Context) {
        runCatching { consentWriter.execute { runCatching { pendingFile(context).delete() } } }
    }
    fun diagnostics(): CompletableFuture<WinixDiagnostics> = engine?.diagnostics() ?: CompletableFuture.completedFuture(
        WinixDiagnostics(false, null, 0, 0, 0, 0, null, initializationError ?: "not_initialized", null, null, emptyMap()),
    )

    internal fun initializeFromManifest(context: Context) {
        runCatching {
            val meta = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData ?: return
            val options = manifestOptions(meta) ?: return
            initialize(context, options)
        }.onFailure { initializationError = if (it.message == MANIFEST_NOT_TEXT) MANIFEST_NOT_TEXT else "manifest_configuration_failed" }
    }

    private const val MANIFEST_NOT_TEXT = "manifest_value_not_a_string"

    private fun text(meta: Bundle, key: String): String? {
        if (!meta.containsKey(key)) return null
        @Suppress("DEPRECATION")
        return meta.get(key) as? String ?: throw IllegalArgumentException(MANIFEST_NOT_TEXT)
    }

    internal fun manifestOptions(meta: Bundle): WinixOptions? {
        val appId = text(meta, "app.winix.APP_ID") ?: return null
        return WinixOptions(
            appId, text(meta, "app.winix.DEVELOPMENT_ENDPOINT")?.takeIf { it.isNotBlank() },
            environment = text(meta, "app.winix.ENVIRONMENT") ?: "production",
            collectionEnabled = meta.getBoolean("app.winix.COLLECTION_ENABLED", true),
            collectDeviceSignals = meta.getBoolean("app.winix.DEVICE_SIGNALS", true),
            collectAdvertisingId = meta.getBoolean("app.winix.ADVERTISING_ID", false),
            winixAuthority = text(meta, "app.winix.AUTHORITY") ?: "app.winix.attribution",
            trustedWinixCertificate = text(meta, "app.winix.CERTIFICATE")?.takeIf { it.isNotBlank() } ?: WinixOptions.PRODUCTION_WINIX_CERTIFICATE,
            allowLocalHttp = meta.getBoolean("app.winix.LOCAL_HTTP", false),
            diagnosticsLevel = text(meta, "app.winix.DIAGNOSTICS") ?: "auto",
            remoteDiagnostics = meta.getBoolean("app.winix.REMOTE_DIAGNOSTICS", true),
            localLogs = meta.getBoolean("app.winix.LOCAL_LOGS", false),
            collectAndroidId = meta.getBoolean("app.winix.ANDROID_ID", true),
        )
    }
}

internal object Workers {
    private val quiet = Thread.UncaughtExceptionHandler { _, _ -> }

    fun thread(name: String, action: Runnable): Thread = Thread(action, name).apply {
        isDaemon = true
        uncaughtExceptionHandler = quiet
    }
}

internal class Engine(private val context: Context, val options: WinixOptions, private var oaid: OaidProvider?, initial: Consent = Consent()) {
    @Volatile private var coreThread: Thread? = null
    private val core = java.util.concurrent.ScheduledThreadPoolExecutor(1, java.util.concurrent.ThreadFactory { Workers.thread("winix-queue", it).also { thread -> coreThread = thread } }).apply {
        removeOnCancelPolicy = true
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }
    private val network = Executors.newSingleThreadExecutor { Workers.thread("winix-network", it) }
    private val timer = Executors.newSingleThreadScheduledExecutor { Workers.thread("winix-timeouts", it) }
    private val callbacks = java.util.concurrent.ThreadPoolExecutor(0, Int.MAX_VALUE, 30, TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue()) { Workers.thread("winix-callbacks", it) }
    private var storage: QueueStore? = null
    private val store: QueueStore get() = storage ?: QueueStore(context, options).also { storage = it }
    private val transport = Transport(options, timer) { host -> runCatching { NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host) }.getOrDefault(true) }
    private var installation = ""
    @Volatile private var enabled = options.collectionEnabled
    private var ready = false
    private var started = false
    private val consentLock = Any()
    private var granted = options.collectionEnabled
    private var consentEpoch = 0L
    private var requested: Boolean? = null
    private var withdrawals = 0
    private var deletions = 0
    private var purged = 0
    private var deleted = 0
    private var pendingAbsorbed = false
    private var pendingCleared = false
    private var storageFailures = 0
    private var storageRetryAt = 0L
    private var storageResetAt = 0L
    private var inFlight = false
    private var inFlightUrgent = false
    private var preempted = false
    private var retryDueAt = 0L
    private var flight = 0L
    private var flightAt = 0L
    private var retry: ScheduledFuture<*>? = null
    private var traceTimer: ScheduledFuture<*>? = null
    private var watchdog: ScheduledFuture<*>? = null
    private var liveness: ScheduledFuture<*>? = null
    private var livenessDueAt = 0L
    private val networkRetry = mutableSetOf<String>()
    private var networkFailedAt = 0L
    private var traceNetworkFailure = false
    private val pendingTracks = java.util.concurrent.atomic.AtomicInteger()
    private val pendingBytes = java.util.concurrent.atomic.AtomicLong()
    private val pendingCalls = java.util.concurrent.atomic.AtomicInteger()
    private val flushQueued = java.util.concurrent.atomic.AtomicBoolean()
    private val consentQueued = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var collector: SignalCollector? = null
    private var lastStatus: Int? = null
    private var lastError: String? = null
    private val sources = mutableMapOf<String, String>()
    private val pendingLinks = ArrayDeque<String>()
    private val verifiedLinks = ArrayDeque<String>()
    private val refusedLinks = LinkedHashMap<String, String>()
    @Volatile private var currentActivity: java.lang.ref.WeakReference<Activity>? = null
    private val advertising = mutableMapOf<String, String>()
    @Volatile private var generation = 0L
    private var batchLimit = QueueStore.MAX_BATCH
    private var sourcesStartedAt = 0L
    private val storeLevel = TraceLevel.store(options)
    @Volatile private var serverLevel: String? = null
    private var flushInterval = DEFAULT_FLUSH_INTERVAL
    private var flushRequested = false
    private var gzip = true
    private var startedActivities = 0
    private var laneNextAt = 0L
    private var laneNetwork = false
    private var traceNextAt = 0L
    private var traceAttempts = 0
    private var traceDropped = 0L
    private var jobDueAt = 0L
    private var jobChecked = false
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null

    init {
        absorb(initial)
        safe { ensureStorage() }
        registerLifecycle()
        runCatching { Workers.thread("winix-network-callback") { runCatching { registerNetworkCallback() } }.start() }
    }

    private fun uptime() = SystemClock.elapsedRealtime()

    private fun <T> deliver(future: CompletableFuture<T>, value: T) {
        if (runCatching { callbacks.execute { runCatching { future.complete(value) } } }.isFailure) runCatching { future.complete(value) }
    }

    private fun sendLevel() = TraceLevel.stricter(storeLevel, serverLevel)

    fun record(level: String, step: String, outcome: String, code: String? = null, duration: Long? = null, attrs: Map<String, Any?> = emptyMap()) {
        val server = serverLevel
        val remote = TraceLevel.enabled(storeLevel, level) && (server == null || TraceLevel.enabled(server, level))
        val local = options.localLogs && TraceLevel.enabled(TraceLevel.local(options), level)
        if (!remote && !local) return
        val action = Runnable {
            try {
                val body = JSONObject().put("record_id", Wire.id()).put("at", Wire.now()).put("level", level)
                    .put("step", TraceSanitizer.step(step)).put("outcome", TraceSanitizer.outcome(outcome)).put("attrs", TraceSanitizer.attrs(attrs))
                TraceSanitizer.code(code)?.let { body.put("code", it) }
                duration?.let { body.put("duration_ms", it.coerceIn(0, 86400000)) }
                if (local) {
                    val priority = when (level) { "error" -> Log.ERROR; "warn" -> Log.WARN; "info" -> Log.INFO; else -> Log.DEBUG }
                    Log.println(priority, "WinixSDK", step + " " + body.getString("outcome") + (code?.let { " code=$it" } ?: "") + (duration?.let { " ms=$it" } ?: "") + " " + body.getJSONObject("attrs"))
                }
                if (remote && enabled && ready && allowed()) {
                    traceDropped += store.traceInsert(body.getString("record_id"), body)
                    requestTraceFlush()
                }
            } catch (_: Exception) {
            }
        }
        if (Thread.currentThread() === coreThread) {
            if (storage?.inTransaction != true) action.run() else runCatching { core.execute(action) }
        } else if (core.queue.size < MAX_QUEUED_RECORDS) runCatching { core.execute(action) }
    }

    private fun requestTraceFlush() {
        if (traceTimer?.isDone == false) return
        traceTimer = runCatching { core.schedule({ traceTimer = null; guarded { pump() } }, flushInterval, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private fun guarded(action: () -> Unit) {
        try { action() } catch (error: Throwable) { recover(error) }
    }

    private fun recover(error: Throwable) {
        runCatching {
            if (error is Exception) fail(error) else {
                lastError = "local_operation_failed"
                record("error", "sdk.local", "failed", TraceSanitizer.failure(error))
            }
        }
        backoff()
        rearm()
    }

    private fun rearm(delay: Long = storageRetryAt - uptime()) {
        if (storageFailures > MAX_REARMS) return
        val bounded = delay.coerceIn(100, 3600000)
        val now = uptime()
        if (liveness?.isDone == false && livenessDueAt <= now + bounded) return
        liveness?.cancel(false)
        liveness = runCatching { core.schedule({ liveness = null; guarded { if (ensureStorage()) pump() else rearm() } }, bounded, TimeUnit.MILLISECONDS) }.getOrNull()
        livenessDueAt = now + bounded
    }

    private fun admit(): Boolean {
        if (pendingCalls.incrementAndGet() <= MAX_PENDING_CALLS) return true
        pendingCalls.decrementAndGet()
        return false
    }

    private fun call(action: () -> Unit): Boolean {
        if (!admit()) return false
        if (runCatching { core.execute { pendingCalls.decrementAndGet(); guarded(action) } }.isFailure) {
            pendingCalls.decrementAndGet()
            return false
        }
        return true
    }

    private fun safe(action: () -> Unit) {
        runCatching { core.execute { guarded(action) } }
    }

    private fun fail(error: Exception, step: String = "sdk.local", attrs: Map<String, Any?> = emptyMap()) {
        lastError = if (step == "sdk.track") "local_storage_failed" else "local_operation_failed"
        record("error", step, "failed", TraceSanitizer.failure(error), attrs = attrs)
        if (rebuildable(error)) resetStorage()
    }

    private fun rebuildable(error: Exception) = error is SQLiteDatabaseCorruptException || error is SQLiteReadOnlyDatabaseException ||
        (error.javaClass == android.database.sqlite.SQLiteException::class.java && error.message.orEmpty().let { it.contains("unsupported file format") || it.contains("malformed") })

    private fun unwritable() = runCatching { QueueStore.location(context, options).let { it.exists() && !it.canWrite() } }.getOrDefault(false)

    private data class Intent(val requested: Boolean?, val withdrawals: Int, val deletions: Int)

    private fun intent() = synchronized(consentLock) { Intent(requested, withdrawals, deletions) }

    private fun allowed() = synchronized(consentLock) { granted }

    private fun token() = synchronized(consentLock) { consentEpoch }

    private fun permitted(token: Long) = synchronized(consentLock) { granted && consentEpoch == token }

    private fun grant(value: Boolean) {
        synchronized(consentLock) {
            val next = value && requested != false && withdrawals == purged
            if (granted != next) consentEpoch++
            granted = next
        }
    }

    private fun absorb(call: Consent) {
        if (call.empty) return
        synchronized(consentLock) {
            if (call.deletion) deletions++
            if (call.withdrawal || call.deletion) {
                withdrawals++
                consentEpoch++
                granted = false
            }
            if (call.requested != null) requested = call.requested
        }
    }

    private fun settlePending() {
        if (pendingAbsorbed && !pendingCleared) {
            pendingCleared = true
            Winix.clearPending(context)
        }
    }

    private fun withdraw(deleting: Boolean) {
        synchronized(consentLock) {
            requested = false
            withdrawals++
            if (deleting) deletions++
            consentEpoch++
            granted = false
        }
        transport.cancel()
        collector?.close()
    }

    private fun consentPending(wanted: Intent) =
        wanted.deletions > deleted || wanted.withdrawals > purged || (wanted.requested != null && wanted.requested != enabled)

    private fun storedConsent(): Boolean? = runCatching {
        QueueStore.consentFile(context, options).takeIf { it.isFile }?.readText()
    }.getOrNull()?.let { if (it == "1") true else if (it == "0") false else null }

    private fun storeConsent(value: Boolean) {
        if (storedConsent() == value) return
        runCatching {
            val file = QueueStore.consentFile(context, options)
            file.parentFile?.mkdirs()
            val temp = java.io.File(file.path + ".tmp")
            java.io.FileOutputStream(temp).use { stream ->
                stream.write((if (value) "1" else "0").toByteArray())
                stream.fd.sync()
            }
            check(temp.renameTo(file))
        }
    }

    private fun releaseStorage() {
        runCatching { storage?.close() }
        storage = null
    }

    private fun backoff() {
        storageFailures = (storageFailures + 1).coerceAtMost(1000)
        storageRetryAt = uptime() + (1000L shl storageFailures.coerceAtMost(6)).coerceAtMost(60000)
    }

    private fun stopCollection() {
        generation++
        collector?.close()
        collector = null
        started = false
        retry?.cancel(false)
        retryDueAt = 0
        traceTimer?.cancel(false)
        transport.cancel()
    }

    private fun resetStorage() {
        stopCollection()
        ready = false
        installation = ""
        sources.clear()
        lastError = "local_storage_reset"
        releaseStorage()
        if (uptime() < storageResetAt) {
            storageRetryAt = storageResetAt
            rearm(storageResetAt - uptime())
            return
        }
        storageResetAt = uptime() + 60000
        QueueStore.destroy(context, options)
        storageRetryAt = 0
        ensureStorage()
    }

    private fun ensureStorage(): Boolean {
        if (ready) {
            if (uptime() >= storageRetryAt) reconcile()
            return ready
        }
        if (uptime() < storageRetryAt) return false
        return try {
            bootstrap()
            ready
        } catch (error: Exception) {
            ready = false
            releaseStorage()
            backoff()
            lastError = "local_storage_failed"
            record("error", "sdk.storage", "unavailable", TraceSanitizer.failure(error), attrs = mapOf("attempt" to storageFailures))
            if ((rebuildable(error) || unwritable()) && uptime() >= storageResetAt) {
                storageResetAt = uptime() + 60000
                QueueStore.destroy(context, options)
                storageRetryAt = 0
                return ensureStorage()
            }
            rearm()
            false
        }
    }

    private fun bootstrap() {
        val began = uptime()
        if (!pendingAbsorbed) {
            Winix.readPending(context)?.let(::absorb)
            pendingAbsorbed = true
        }
        store.onExpired = { count -> record("warn", "sdk.queue", "expired", "retention_elapsed", attrs = mapOf("count" to count)) }
        store.onCorrupt = { count -> record("error", "sdk.queue", "corrupt_rows_dropped", attrs = mapOf("count" to count)) }
        val existing = store.meta("installation")?.takeIf { it.isNotBlank() }
        val identifier = existing ?: store.claim("installation", Wire.id())
        val stored = store.meta("enabled")?.takeIf { it == "true" || it == "false" }
        val marker = storedConsent()
        val active = when {
            stored == "false" || marker == false -> false
            stored == "true" -> true
            else -> marker ?: options.collectionEnabled
        }
        if (stored == "false" || marker == false) store.disable() else if (!active) store.purgeQueues()
        if (stored != null || marker != null) storeConsent(active)
        if (store.meta("endpoint") != options.endpoint) store.meta("endpoint", options.endpoint)
        serverLevel = store.meta("server_log_level")?.takeIf { it in TraceLevel.SERVER }
        flushInterval = store.meta("flush_interval_ms")?.toLongOrNull()?.coerceIn(MIN_FLUSH_INTERVAL, MAX_FLUSH_INTERVAL) ?: DEFAULT_FLUSH_INTERVAL
        installation = identifier
        enabled = active
        ready = true
        storageFailures = 0
        record("info", "sdk.storage", "opened", duration = uptime() - began, attrs = mapOf("schema" to QueueStore.SCHEMA))
        record("info", "sdk.installation", if (existing == null) "created" else "restored", attrs = mapOf(
            "environment" to options.environment, "collection" to active, "sdk_version" to Wire.VERSION, "api_level" to android.os.Build.VERSION.SDK_INT,
        ))
        val wanted = intent()
        if (consentPending(wanted)) applyIntent(wanted)
        else {
            grant(active)
            if (active && allowed()) startCollection() else record("info", "sdk.collection", "disabled_by_host")
        }
        settlePending()
        guarded { drainLinks() }
    }

    private fun reconcile() {
        val wanted = intent()
        if (!consentPending(wanted)) {
            if (enabled && !started && allowed()) startCollection()
            return
        }
        try {
            applyIntent(wanted)
            settlePending()
        } catch (error: Exception) {
            backoff()
            fail(error)
            runCatching { core.schedule({ guarded { applyConsent() } }, (storageRetryAt - uptime()).coerceAtLeast(1000), TimeUnit.MILLISECONDS) }
        }
    }

    private fun applyIntent(wanted: Intent) {
        if (wanted.deletions > deleted) {
            stopCollection()
            cancelJob()
            storeConsent(false)
            val identifier = Wire.id()
            store.reset(identifier)
            installation = identifier
            sources.clear()
            deleted = wanted.deletions
            purged = maxOf(purged, wanted.withdrawals)
        } else if (wanted.withdrawals > purged) {
            stopCollection()
            cancelJob()
            storeConsent(false)
            store.disable()
            purged = wanted.withdrawals
        }
        val active = wanted.requested ?: enabled
        if (!active) {
            enabled = false
            grant(false)
            return
        }
        if (store.meta("enabled") != "true") store.meta("enabled", "true")
        storeConsent(true)
        if (enabled && started) {
            grant(true)
            guarded { pump() }
            return
        }
        generation++
        enabled = true
        grant(true)
        if (!allowed()) return
        record("info", "sdk.collection", "enabled")
        startCollection()
    }

    private fun applyConsent() {
        if (ready) {
            reconcile()
            return
        }
        if (ensureStorage()) return
        val wanted = intent()
        if (wanted.deletions > deleted) {
            releaseStorage()
            QueueStore.destroy(context, options)
            storageRetryAt = 0
        }
        if (wanted.withdrawals > purged) storeConsent(false)
        if (wanted.deletions > deleted && ensureStorage()) return
        enabled = wanted.requested ?: enabled
        grant(enabled)
        if (!allowed()) {
            stopCollection()
            cancelJob()
        }
    }

    private fun startCollection() {
        try {
            begin(oaid)
            started = true
            storageFailures = 0
        } catch (error: Exception) {
            started = false
            backoff()
            fail(error)
            rearm()
        }
    }

    private fun begin(oaid: OaidProvider?) {
        val known = store.meta("first_open")?.toLongOrNull()
        val first = known ?: Wire.now().also {
            store.meta("first_open", it.toString())
            record("info", "sdk.first_open", "recorded")
        }
        if (!store.hasPending("install")) {
            val message = Wire.message("install", Wire.id(), first, JSONObject().put("first_opened_at", first))
            store.transaction { store.enqueue(message.getString("id"), "install", message) }
        }
        if (!options.collectAdvertisingId) {
            val purged = store.purgeAdvertising()
            if (purged > 0) record("info", "sdk.source.advertising_id", "purged", "collection_disabled", attrs = mapOf("count" to purged))
        }
        collector?.close()
        sourcesStartedAt = uptime()
        record("debug", "sdk.sources", "started", attrs = mapOf("device" to options.collectDeviceSignals, "android_id" to options.collectAndroidId, "advertising_id" to options.collectAdvertisingId, "provider" to options.trustedWinixCertificate.isNotBlank()))
        val emit = { kind: String, data: JSONObject ->
            safe {
                if (enabled && ready && allowed()) {
                    if (kind == "advertising_id") advertising[data.optString("type")] = data.optString("value")
                    val message = Wire.signal(kind, data)
                    if (!store.enqueue(message.getString("id"), "signal", message)) record("warn", "sdk.queue", "rejected", "queue_full", attrs = mapOf("kind" to "signal"))
                    pump()
                }
            }
        }
        val observe = { source: String, state: String -> safe { sourceState(source, state) } }
        val created = SignalCollector(context, options, timer, emit, observe)
        collector = created
        if (!allowed()) {
            created.close()
            collector = null
            return
        }
        created.collect(oaid)
        pump()
    }

    private fun sourceState(source: String, state: String) {
        val previous = sources.put(source, state)
        val level = when (state) {
            "available" -> "info"
            "timeout", "disconnected", "dependency_not_installed" -> "warn"
            "untrusted" -> "error"
            "disabled", "adapter_not_installed", "certificate_not_configured" -> "debug"
            else -> "info"
        }
        record(level, "sdk.source." + source, state, duration = uptime() - sourcesStartedAt, attrs = mapOf("previous" to previous))
    }

    fun track(name: String, properties: Map<String, Any?>): CompletableFuture<TrackResult> {
        val future = CompletableFuture<TrackResult>()
        val validated = runCatching {
            require(name.length <= 64 && name.matches(EVENT_NAME)) { "invalid_event_name" }
            Wire.properties(properties)
        }.getOrElse { error ->
            future.complete(TrackResult(false, reason = "invalid_event"))
            record("warn", "sdk.track", "rejected", "invalid_event", attrs = mapOf("detail" to (error.message ?: "invalid")))
            return future
        }
        val weight = validated.toString().length.toLong() + 256
        val count = pendingTracks.incrementAndGet()
        val bytes = pendingBytes.addAndGet(weight)
        if (count > options.maxEvents || bytes > options.maxQueueBytes) {
            pendingTracks.decrementAndGet()
            pendingBytes.addAndGet(-weight)
            future.complete(TrackResult(false, reason = "queue_full"))
            return future
        }
        val submitted = runCatching { core.execute {
            pendingTracks.decrementAndGet()
            pendingBytes.addAndGet(-weight)
            var result = TrackResult(false, reason = "sdk_unavailable")
            try {
                val available = ensureStorage()
                result = if (!enabled || !allowed()) TrackResult(false, reason = "collection_disabled")
                else if (!available) {
                    lastError = "local_storage_failed"
                    TrackResult(false, reason = "local_storage_failed")
                } else {
                    val id = Wire.id()
                    val accepted = store.transaction {
                        val message = Wire.message("event", id, Wire.now(), JSONObject().put("name", name)
                            .put("sequence", store.nextSequence()).put("properties", validated))
                        store.enqueue(id, "event", message)
                    }
                    if (accepted) record("info", "sdk.track", "accepted", attrs = mapOf("event" to name, "properties" to validated.length()))
                    else record("warn", "sdk.track", "rejected", "queue_full", attrs = mapOf("event" to name))
                    TrackResult(accepted, if (accepted) id else null, if (accepted) null else "queue_full")
                }
            } catch (error: Exception) {
                result = TrackResult(false, reason = "local_storage_failed")
                fail(error, "sdk.track", mapOf("event" to name))
            } finally {
                deliver(future, result)
            }
            guarded { pump() }
        } }
        if (submitted.isFailure) {
            pendingTracks.decrementAndGet()
            pendingBytes.addAndGet(-weight)
            future.complete(TrackResult(false, reason = "sdk_unavailable"))
        }
        return future
    }

    fun link(raw: String, activity: Activity? = null, intent: android.content.Intent? = null): Boolean {
        if (Wire.tokenFromLink(raw, Wire.scheme(context.packageName)) == null) return false
        return linkFromSender(raw, sender(activity ?: currentActivity?.get(), intent), delivered = intent != null)
    }

    internal fun linkFromSender(raw: String, sender: Int?, delivered: Boolean = true): Boolean {
        val token = Wire.tokenFromLink(raw, Wire.scheme(context.packageName)) ?: return false
        return call {
            if (!trustedSender(token, sender, delivered)) return@call
            if (!ensureStorage()) {
                if (token !in pendingLinks) {
                    if (pendingLinks.size >= MAX_PENDING_LINKS) pendingLinks.removeFirst()
                    pendingLinks.addLast(token)
                }
                record("warn", "sdk.link", "deferred", "local_storage_failed")
                return@call
            }
            queueLink(token)
        }
    }

    private fun sender(activity: Activity?, intent: android.content.Intent?): Int? {
        if (android.os.Build.VERSION.SDK_INT < 34) return null
        return activity?.let { referrerUid(it, intent) } ?: android.os.Process.INVALID_UID
    }

    private fun referrerUid(activity: Activity, intent: android.content.Intent?): Int? = runCatching {
        val overridden = listOfNotNull(intent, activity.intent).any { it.hasExtra(android.content.Intent.EXTRA_REFERRER) || it.hasExtra(android.content.Intent.EXTRA_REFERRER_NAME) }
        Wire.referrerPackage(activity.referrer?.toString(), overridden)?.let { context.packageManager.getPackageUid(it, 0) }
    }.getOrNull()

    private fun trustedSender(token: String, sender: Int?, delivered: Boolean): Boolean {
        val digest = hash(token)
        val verified = digest in verifiedLinks
        val refusal = refusedLinks[digest]?.takeIf { !verified && !delivered } ?: Wire.linkSenderRefusal(sender, verified, ::fromWinix)
        if (refusal != null) {
            if (delivered) {
                refusedLinks.remove(digest)
                if (refusedLinks.size >= MAX_PENDING_LINKS) refusedLinks.remove(refusedLinks.keys.first())
                refusedLinks[digest] = refusal
            }
            record("warn", "sdk.link", "ignored", refusal)
            return false
        }
        if (sender != null && digest !in verifiedLinks) {
            if (verifiedLinks.size >= MAX_PENDING_LINKS) verifiedLinks.removeFirst()
            verifiedLinks.addLast(digest)
        }
        return true
    }

    private fun fromWinix(uid: Int): Boolean {
        val expected = options.trustedWinixCertificate.replace(":", "").lowercase(java.util.Locale.ROOT)
        return runCatching { context.packageManager.getPackagesForUid(uid).orEmpty().any { SignalCollector.trusted(context, it, expected) } }.getOrDefault(false)
    }

    private fun wake(trigger: String) {
        call {
            if (!ensureStorage() || !enabled || !allowed()) return@call
            if (trigger == "network" || uptime() - networkFailedAt >= FOREGROUND_SPACING) {
                if (networkRetry.isNotEmpty()) {
                    store.expedite(networkRetry)
                    networkRetry.clear()
                }
                if (traceNetworkFailure) {
                    traceNextAt = 0
                    traceNetworkFailure = false
                }
                if (laneNetwork) {
                    laneNextAt = 0
                    laneNetwork = false
                }
            }
            pump()
        }
    }

    private fun queueLink(token: String) {
        if (!enabled || !allowed()) {
            record("info", "sdk.link", "ignored", "collection_disabled")
        } else if (store.meta("last_link_hash") == hash(token)) {
            record("debug", "sdk.link", "duplicate")
        } else {
            val message = Wire.message("link", Wire.id(), Wire.now(), JSONObject().put("token", token).put("source", "link"))
            val queued = store.transaction {
                store.enqueue(message.getString("id"), "link", message).also { if (it) store.meta("last_link_hash", hash(token)) }
            }
            record(if (queued) "info" else "warn", "sdk.link", if (queued) "queued" else "rejected", if (queued) null else "queue_full")
            pump()
        }
    }

    private fun drainLinks() {
        while (ready && pendingLinks.isNotEmpty()) queueLink(pendingLinks.removeFirst())
    }

    fun flush() {
        if (!flushQueued.compareAndSet(false, true)) return
        if (!call { flushQueued.set(false); flushRequested = true; if (ensureStorage()) pump() }) flushQueued.set(false)
    }

    fun registerOaid(provider: OaidProvider) {
        call {
            oaid = provider
            if (enabled && allowed()) collector?.collectOaid(provider)
        }
    }

    private fun queueConsent() {
        if (!consentQueued.compareAndSet(false, true)) return
        if (runCatching { core.execute { consentQueued.set(false); guarded { applyConsent() } } }.isFailure) consentQueued.set(false)
    }

    fun setEnabled(value: Boolean) {
        if (value) synchronized(consentLock) { requested = true } else withdraw(false)
        queueConsent()
    }

    fun delete() {
        withdraw(true)
        queueConsent()
    }

    internal fun close() {
        enabled = false
        transport.cancel()
        collector?.close()
        networkCallback?.let { callback -> runCatching { context.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback) } }
        network.shutdownNow()
        core.shutdown()
        runCatching { core.awaitTermination(10, TimeUnit.SECONDS) }
        transport.close()
        runCatching { timer.submit {}.get(2, TimeUnit.SECONDS) }
        timer.shutdownNow()
        releaseStorage()
    }

    fun diagnostics(): CompletableFuture<WinixDiagnostics> {
        val future = CompletableFuture<WinixDiagnostics>()
        val unavailable = { reason: String ->
            WinixDiagnostics(enabled, installation.ifEmpty { null }, 0, 0, 0, 0, lastStatus, lastError ?: reason, null, null, sources.toMap(), 0, traceDropped, sendLevel() != "off")
        }
        if (!admit()) {
            future.complete(WinixDiagnostics(enabled, null, 0, 0, 0, 0, null, "sdk_unavailable", null, null, emptyMap()))
            return future
        }
        val submitted = runCatching { core.execute {
            pendingCalls.decrementAndGet()
            val value = runCatching {
                check(ready) { "storage_unavailable" }
                val stats = store.stats()
                WinixDiagnostics(enabled, installation.ifEmpty { null }, stats.first, stats.second,
                    store.meta("rejected")?.toLongOrNull() ?: 0, store.meta("expired")?.toLongOrNull() ?: 0,
                    lastStatus, lastError, store.meta("attribution_status"), store.meta("attribution_method"), sources.toMap(),
                    store.traceStats().first, traceDropped, sendLevel() != "off")
            }.getOrElse { unavailable("local_storage_failed") }
            deliver(future, value)
        } }
        if (submitted.isFailure) {
            pendingCalls.decrementAndGet()
            future.complete(WinixDiagnostics(enabled, null, 0, 0, 0, 0, null, "sdk_unavailable", null, null, emptyMap()))
        }
        return future
    }

    private fun dispatch(envelope: JSONObject, urgent: Boolean, complete: (Result<Reply>, Long, Boolean) -> Unit): Boolean {
        val ticket = ++flight
        val sentGeneration = generation
        val consent = token()
        val compressed = gzip
        inFlight = true
        inFlightUrgent = urgent
        preempted = false
        flightAt = uptime()
        watchdog?.cancel(false)
        watchdog = runCatching { core.schedule({ guarded { pump() } }, options.networkTimeoutMillis + FLIGHT_GRACE + 100L, TimeUnit.MILLISECONDS) }.getOrNull()
        val submitted = runCatching { network.execute { runCatching {
            val started = uptime()
            val response = runCatching {
                TrafficStats.setThreadStatsTag(TRAFFIC_TAG)
                val content = envelope.put("sent_at", Wire.now()).toString().toByteArray(Charsets.UTF_8)
                transport.post(BATCH_PATH, content, compressed) { permitted(consent) && generation == sentGeneration }
            }
            val elapsed = uptime() - started
            safe {
                if (ticket != flight) return@safe
                watchdog?.cancel(false)
                inFlight = false
                val yielded = preempted && !inFlightUrgent
                inFlightUrgent = false
                preempted = false
                if (!enabled || !ready || sentGeneration != generation) { pump(); return@safe }
                if (yielded && response.isFailure) { pump(); return@safe }
                try {
                    complete(response, elapsed, compressed)
                } catch (error: Exception) {
                    fail(error)
                    backoff()
                    schedule(storageRetryAt - uptime())
                    return@safe
                }
                pump()
            }
        } } }.isSuccess
        if (!submitted) {
            watchdog?.cancel(false)
            inFlight = false
            inFlightUrgent = false
        }
        return submitted
    }

    private fun pump() {
        if (!enabled || !ready || !allowed()) return
        if (inFlight) {
            if (uptime() - flightAt < options.networkTimeoutMillis + FLIGHT_GRACE) {
                if (!inFlightUrgent && !preempted && store.urgentDelay() == 0L) {
                    preempted = true
                    transport.cancel()
                }
                return
            }
            inFlight = false
            inFlightUrgent = false
            preempted = false
            flight++
            record("warn", "sdk.transport.send", "abandoned", "no_completion")
        }
        val paused = laneNextAt - uptime()
        if (paused > 0) {
            schedule(paused)
            return
        }
        val now = Wire.now()
        val rows = mutableListOf<QueuedMessage>()
        val refused = mutableListOf<String>()
        var waiting = false
        for (row in store.batch(batchLimit)) {
            val data = row.body.optJSONObject("data")
            if (row.kind == "signal" && data?.optString("kind") == "advertising_id") {
                when (advertisingVerdict(data)) {
                    false -> refused += row.id
                    null -> waiting = true
                    true -> rows += row
                }
            } else rows += row
        }
        if (refused.isNotEmpty()) {
            store.acknowledge(refused)
            record("info", "sdk.source.advertising_id", "dropped", "not_confirmed", attrs = mapOf("count" to refused.size))
        }
        val level = sendLevel()
        val logs = mutableListOf<Pair<String, JSONObject>>()
        if (level == "off") {
            if (store.traceStats().first > 0) store.traceClear()
        } else if (uptime() >= traceNextAt && rows.size < batchLimit) {
            val skipped = mutableListOf<String>()
            for ((id, body) in store.traceBatch(minOf(MAX_LOGS, batchLimit - rows.size))) {
                val message = if (TraceLevel.enabled(level, body.optString("level"))) runCatching { Wire.log(id, body, body.optLong("seq")) }.getOrNull() else null
                if (message != null) logs += id to message else skipped += id
            }
            if (skipped.isNotEmpty()) {
                store.traceAcknowledge(skipped)
                traceDropped += skipped.size
            }
        }
        val horizon = now - flushInterval
        val stale = { at: Long -> at <= horizon || at > now + CLOCK_TOLERANCE }
        val urgent = rows.any { it.kind in Wire.URGENT }
        val ready = urgent || ((rows.isNotEmpty() || logs.isNotEmpty()) && (flushRequested || rows.size + logs.size >= batchLimit ||
            rows.any { stale(it.createdAt) } || logs.any { stale(it.second.optLong("created_at")) }))
        if (!ready) {
            val delay = listOfNotNull(
                store.urgentDelay(),
                store.eventHead()?.let { (created, next) -> deferredDelay(created, next, now) },
                if (level != "off") store.traceHead()?.let { at -> maxOf(deferredDelay(at, now, now), traceNextAt - uptime()) } else null,
                if (waiting) 1000L else null,
            ).minOrNull()
            if (delay == null) cancelJob() else schedule(delay)
            return
        }
        flushRequested = false
        val messages = JSONArray()
        rows.forEach { messages.put(it.body) }
        logs.forEach { messages.put(it.second) }
        val attempt = maxOf(rows.maxOfOrNull { it.attempts } ?: 0, if (logs.isEmpty()) 0 else traceAttempts)
        val envelope = Wire.envelope(options, installation, context.packageName, messages)
        dispatch(envelope, urgent) { response, elapsed, compressed ->
            val reply = response.getOrNull()
            if (reply != null) {
                if (reply.status != 200 && rows.isNotEmpty()) record("warn", "sdk.transport.send", "http_" + reply.status, duration = elapsed,
                    attrs = mapOf("messages" to rows.size, "logs" to logs.size, "attempt" to attempt, "gzip" to compressed))
                handleReply(rows, logs, reply, compressed)
            } else {
                val error = response.exceptionOrNull()
                lastError = "network_unavailable"
                val delay = RetryPolicy.delay(attempt)
                retryLater(rows, logs, delay)
                pause(delay, network = true)
                if (networkRetry.size + rows.size > MAX_NETWORK_RETRY) networkRetry.clear()
                rows.mapTo(networkRetry) { it.id }
                traceNetworkFailure = logs.isNotEmpty()
                networkFailedAt = uptime()
                if (rows.isNotEmpty()) record("warn", "sdk.transport.send", "network_error", error?.let(TraceSanitizer::failure), elapsed,
                    mapOf("messages" to rows.size, "logs" to logs.size, "attempt" to attempt, "retry_ms" to delay, "detail" to (error as? TransportException)?.code))
                schedule(delay)
            }
            storageFailures = 0
        }
    }

    private fun deferredDelay(created: Long, next: Long, now: Long): Long {
        val due = if (flushRequested || created > now + CLOCK_TOLERANCE) next else maxOf(next, created + flushInterval)
        return (due - now).coerceIn(0, QueueStore.MAX_DELAY_MILLIS)
    }

    private fun advertisingVerdict(data: JSONObject): Boolean? {
        if (!options.collectAdvertisingId) return false
        val type = data.optString("type")
        val confirmed = advertising[type]
        val state = sources[if (type == "oaid") "oaid" else "advertising_id"]
        return when {
            confirmed != null -> confirmed == data.optString("value")
            state == null -> null
            else -> false
        }
    }

    private fun pause(delay: Long, network: Boolean = false) {
        laneNextAt = uptime() + delay.coerceIn(0, QueueStore.MAX_DELAY_MILLIS)
        laneNetwork = network
    }

    private fun retryLater(rows: List<QueuedMessage>, logs: List<Pair<String, JSONObject>>, delay: Long) {
        if (rows.isNotEmpty()) store.retry(rows, delay)
        if (logs.isNotEmpty()) {
            traceAttempts = (traceAttempts + 1).coerceAtMost(1000)
            traceNextAt = uptime() + delay
        }
    }

    private fun bounded(body: JSONObject?, name: String): String? {
        val value = body?.opt(name) as? String ?: return null
        return value.takeIf { it.isNotBlank() && it != "null" }?.take(64)
    }

    private fun handleReply(rows: List<QueuedMessage>, logs: List<Pair<String, JSONObject>>, reply: Reply, compressed: Boolean) {
        lastStatus = reply.status
        rows.forEach { networkRetry.remove(it.id) }
        laneNextAt = 0
        laneNetwork = false
        traceNetworkFailure = false
        val attempt = maxOf(rows.maxOfOrNull { it.attempts } ?: 0, if (logs.isEmpty()) 0 else traceAttempts)
        val serverCode = TraceSanitizer.code(bounded(reply.body, "code"))
        when {
            reply.status in 200..299 -> acknowledge(rows, logs, reply.body ?: JSONObject())
            reply.status == 400 && serverCode == "invalid_envelope" -> {
                store.acknowledge(rows.map { it.id })
                store.traceAcknowledge(logs.map { it.first })
                store.increment("rejected", rows.size.toLong())
                traceDropped += logs.size
                rows.filter { it.kind == "link" }.forEach { store.forgetLink(hash(it.body.optJSONObject("data")?.optString("token").orEmpty())) }
                lastError = "invalid_envelope"
                record("error", "sdk.transport.permanent", "dropped", "invalid_envelope", attrs = mapOf("messages" to rows.size, "logs" to logs.size))
            }
            reply.status == 413 && rows.size + logs.size > 1 -> {
                batchLimit = ((rows.size + logs.size) / 2).coerceAtLeast(1)
                store.retry(rows, 0)
                record("warn", "sdk.transport.split", "batch_reduced", "http_413", attrs = mapOf("limit" to batchLimit))
            }
            reply.status == 415 && compressed -> {
                gzip = false
                store.retry(rows, 0)
                record("warn", "sdk.transport.encoding", "identity", "http_415")
            }
            reply.status == 408 || reply.status == 429 || (reply.status in 500..599 && reply.status != 501) -> {
                val delay = RetryPolicy.delay(attempt, reply.retryAfter)
                retryLater(rows, logs, delay)
                pause(delay)
                lastError = "http_${reply.status}"
                record("warn", "sdk.transport.retry", "scheduled", "http_" + reply.status, attrs = mapOf("retry_ms" to delay, "server_code" to serverCode))
                schedule(delay)
            }
            else -> {
                val delay = RetryPolicy.slow(attempt)
                retryLater(rows, logs, delay)
                pause(delay)
                lastError = "http_${reply.status}"
                record("error", "sdk.transport.retry", "slow", "http_" + reply.status, attrs = mapOf("retry_ms" to delay, "server_code" to serverCode))
                schedule(delay)
            }
        }
    }

    private fun acknowledge(rows: List<QueuedMessage>, logs: List<Pair<String, JSONObject>>, body: JSONObject) {
        val rowIds = rows.mapTo(HashSet()) { it.id }
        val logIds = logs.mapTo(HashSet()) { it.first }
        val acked = body.opt("acked") as? JSONArray
        val done = HashSet<String>()
        if (acked != null) for (index in 0 until minOf(acked.length(), MAX_ACK_ENTRIES)) {
            val id = acked.opt(index) as? String ?: continue
            if (id in rowIds || id in logIds) done += id
        }
        val refusals = HashMap<String, String>()
        val rejected = body.opt("rejected") as? JSONArray
        if (rejected != null) for (index in 0 until minOf(rejected.length(), MAX_ACK_ENTRIES)) {
            val item = rejected.opt(index) as? JSONObject ?: continue
            val id = item.opt("id") as? String ?: continue
            if (id in rowIds || id in logIds) refusals[id] = TraceSanitizer.code(item.opt("code") as? String) ?: "unknown"
        }
        done += refusals.keys
        store.acknowledge(done.filter { it in rowIds })
        store.traceAcknowledge(done.filter { it in logIds })
        val refusedRows = refusals.keys.count { it in rowIds }
        if (refusedRows > 0) store.increment("rejected", refusedRows.toLong())
        traceDropped += refusals.keys.count { it in logIds }
        refusals.values.groupingBy { it }.eachCount().entries.sortedBy { it.key }.take(8)
            .forEach { (code, count) -> record("warn", "sdk.transport.ack", "message_rejected", code, attrs = mapOf("count" to count)) }
        val remaining = rows.filter { it.id !in done }
        val remainingLogs = logs.filter { it.first !in done }
        if (remaining.isNotEmpty() || remainingLogs.isNotEmpty()) {
            lastError = "incomplete_acknowledgement"
            val delay = RetryPolicy.delay(maxOf(remaining.maxOfOrNull { it.attempts } ?: 0, if (remainingLogs.isEmpty()) 0 else traceAttempts))
            retryLater(remaining, remainingLogs, delay)
            record("warn", "sdk.transport.ack", "incomplete", attrs = mapOf("missing" to remaining.size + remainingLogs.size, "retry_ms" to delay))
            schedule(delay)
        } else lastError = null
        if (logs.isNotEmpty() && remainingLogs.isEmpty()) {
            traceAttempts = 0
            traceNextAt = 0
        }
        if (acked != null) {
            applyAttribution(body.opt("attribution") as? JSONObject)
            applyConfig(body.opt("config") as? JSONObject)
        }
    }

    private fun applyAttribution(attribution: JSONObject?) {
        val status = bounded(attribution, "status") ?: return
        val method = bounded(attribution, "method")
        val reason = bounded(attribution, "reason")
        val previous = store.meta("attribution_status")
        val previousReason = store.meta("attribution_reason")
        if (previous != status) store.meta("attribution_status", status)
        if (reason != null && previousReason != reason) store.meta("attribution_reason", reason)
        if (previous != status || previousReason != reason) {
            record(if (status == "conflict") "warn" else "info", "sdk.attribution", status, reason, attrs = mapOf("method" to method, "previous" to previous))
        }
        if (method != null && store.meta("attribution_method") != method) store.meta("attribution_method", method)
    }

    private fun applyConfig(config: JSONObject?) {
        val interval = (config?.opt("flush_interval_ms") as? Number)?.toDouble()?.takeIf { it.isFinite() }
            ?.coerceIn(MIN_FLUSH_INTERVAL.toDouble(), MAX_FLUSH_INTERVAL.toDouble())?.toLong() ?: DEFAULT_FLUSH_INTERVAL
        if (interval != flushInterval) {
            flushInterval = interval
            store.meta("flush_interval_ms", interval.toString())
        }
        if (config?.has("log_level") != true) return
        val level = (config.opt("log_level") as? String)?.takeIf { it in TraceLevel.SERVER } ?: "off"
        if (level != serverLevel) {
            val previous = serverLevel
            serverLevel = level
            store.meta("server_log_level", level)
            record("info", "sdk.config", "log_level", level, attrs = mapOf("previous" to previous, "flush_interval_ms" to interval))
        }
    }

    private fun schedule(delay: Long) {
        val bounded = delay.coerceIn(100, 86400000)
        val now = uptime()
        val pending = retry
        if (pending == null || pending.isDone || retryDueAt <= now || retryDueAt > now + bounded + 1000) {
            pending?.cancel(false)
            retry = runCatching { core.schedule({ retryDueAt = 0; guarded { pump() } }, bounded, TimeUnit.MILLISECONDS) }.getOrNull()
            retryDueAt = if (retry != null) now + bounded else 0
        }
        val due = now + bounded.coerceAtLeast(1000)
        if (jobDueAt > now && jobDueAt <= due + 1000) return
        runCatching {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, WinixJobService::class.java)
            val existing = scheduler.getPendingJob(jobId())
            if (existing != null && existing.service != component) {
                lastError = "host_job_id_conflict"
                record("error", "sdk.job", "id_conflict", "host_job_id_conflict")
                return@runCatching
            }
            val info = JobInfo.Builder(jobId(), component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setMinimumLatency(bounded.coerceAtLeast(1000)).build()
            if (scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS) jobDueAt = due
        }
    }

    private fun jobId() = 0x57000000 or (options.appId.hashCode() and 0xffffff)
    private fun cancelJob() {
        if (jobDueAt == 0L && jobChecked) return
        jobChecked = true
        jobDueAt = 0
        runCatching {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(jobId())?.service == ComponentName(context, WinixJobService::class.java)) scheduler.cancel(jobId())
        }
    }
    private fun hash(value: String) = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun registerLifecycle() {
        runCatching {
            (context as? Application)?.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, state: Bundle?) {
                    currentActivity = java.lang.ref.WeakReference(activity)
                    if (state == null) runCatching { activity.intent?.dataString?.let { link(it, activity) } }
                }
                override fun onActivityResumed(activity: Activity) {
                    currentActivity = java.lang.ref.WeakReference(activity)
                    runCatching { wake("foreground") }
                }
                override fun onActivityStarted(activity: Activity) { startedActivities++ }
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) {
                    startedActivities = (startedActivities - 1).coerceAtLeast(0)
                    if (startedActivities == 0) runCatching { flush() }
                }
                override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) { if (currentActivity?.get() === activity) currentActivity = null }
            })
        }.onFailure { record("warn", "sdk.lifecycle", "registration_failed", TraceSanitizer.failure(it)) }
    }

    private fun registerNetworkCallback() {
        runCatching {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    runCatching {
                        record("debug", "sdk.network", "available")
                        wake("network")
                    }
                }
            }
            context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback)
            networkCallback = callback
        }.onFailure { record("warn", "sdk.network", "callback_registration_failed", TraceSanitizer.failure(it)) }
    }

    private companion object {
        val EVENT_NAME = Regex("[a-z][a-z0-9_]{0,63}")
        const val TRAFFIC_TAG = 0x57494E58
        const val FLIGHT_GRACE = 5000L
        const val MAX_PENDING_LINKS = 4
        const val MAX_REARMS = 10
        const val MAX_PENDING_CALLS = 256
        const val MAX_QUEUED_RECORDS = 2048
        const val FOREGROUND_SPACING = 5000L
        const val BATCH_PATH = "/v1/sdk/batch"
        const val MAX_LOGS = 100
        const val MAX_ACK_ENTRIES = 2000
        const val MAX_NETWORK_RETRY = 5000
        const val CLOCK_TOLERANCE = 60_000L
        const val DEFAULT_FLUSH_INTERVAL = 15_000L
        const val MIN_FLUSH_INTERVAL = 1_000L
        const val MAX_FLUSH_INTERVAL = 60_000L
    }
}
