package app.winix.sdk

import android.app.ActivityManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Debug
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.telephony.TelephonyManager
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

fun interface OaidProvider {
    fun read(context: Context): String?
}

internal class SignalCollector(
    private val context: Context,
    private val options: WinixOptions,
    private val timer: ScheduledExecutorService,
    private val emit: (String, JSONObject) -> Unit,
    private val observeStatus: (String, String) -> Unit,
    private val referrerClient: (Context) -> InstallReferrerClient = { InstallReferrerClient.newBuilder(it).build() },
) {
    private val workers = Executors.newFixedThreadPool(2) { Workers.thread("winix-source", it) }
    private val closed = AtomicBoolean(false)
    private val providerRetries = AtomicInteger()
    private val referrerRetries = AtomicInteger()
    private val succeeded = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val providerDeadline = maxOf(options.sourceTimeoutMillis * 8, 20000L)

    private fun observe(name: String, state: String) {
        if (!closed.get()) runCatching { observeStatus(name, state) }
    }

    private fun status(name: String, state: String) {
        if (closed.get()) return
        if (state == "available") succeeded.add(name)
        runCatching { observeStatus(name, state) }
        if (state !in setOf("timeout", "unavailable", "disconnected") || name in succeeded) return
        val counter = when (name) { "provider_token" -> providerRetries; "play_referrer" -> referrerRetries; else -> return }
        val attempt = counter.getAndIncrement()
        if (attempt >= 3) return
        val delay = longArrayOf(5000, 15000, 45000)[attempt]
        runCatching {
            timer.schedule({
                if (!closed.get() && name !in succeeded) runCatching { if (name == "provider_token") provider() else referrer() }
            }, delay, TimeUnit.MILLISECONDS)
        }
    }

    fun collect(oaid: OaidProvider?) {
        provider()
        referrer()
        run("install_observation", acceptLate = true) { installObservation(context) }
        if (options.collectDeviceSignals) {
            run("device", acceptLate = true) { device(context) }
            run("integrity", acceptLate = true) { integrity(context) }
        } else {
            status("device", "disabled")
            status("integrity", "disabled")
        }
        if (options.collectAndroidId) run("android_id", acceptLate = true) { androidId(context) } else status("android_id", "disabled")
        if (options.collectAdvertisingId) {
            run("advertising_id") {
                val clazz = Class.forName("com.google.android.gms.ads.identifier.AdvertisingIdClient")
                val info = clazz.getMethod("getAdvertisingIdInfo", Context::class.java).invoke(null, context)
                val limited = info.javaClass.getMethod("isLimitAdTrackingEnabled").invoke(info) as Boolean
                if (limited) null else Wire.advertisingIdentifier(info.javaClass.getMethod("getId").invoke(info) as? String)?.let {
                    JSONObject().put("value", it).put("type", "gaid")
                }
            }
            if (oaid != null) collectOaid(oaid)
            else status("oaid", "adapter_not_installed")
        } else status("advertising_id", "disabled")
    }

    fun close() {
        closed.set(true)
        workers.shutdownNow()
    }

    fun collectOaid(provider: OaidProvider) {
        if (options.collectAdvertisingId && !closed.get()) run("oaid") {
            Wire.advertisingIdentifier(provider.read(context))?.let { JSONObject().put("value", Wire.text(it)).put("type", "oaid") }
        }
    }

    private fun run(name: String, acceptLate: Boolean = false, block: () -> JSONObject?) {
        if (closed.get()) return
        val completed = AtomicBoolean(false)
        val timeout = runCatching {
            timer.schedule({
                if (acceptLate) { if (!completed.get()) observe(name, "timeout") }
                else if (completed.compareAndSet(false, true)) status(name, "timeout")
            }, options.sourceTimeoutMillis, TimeUnit.MILLISECONDS)
        }.getOrNull()
        runCatching {
            workers.execute {
                runCatching {
                    val result = runCatching(block)
                    if (completed.compareAndSet(false, true) && !closed.get()) {
                        timeout?.cancel(false)
                        result.onSuccess {
                            if (it == null) status(name, "unavailable") else {
                                runCatching { emit(if (name == "oaid") "advertising_id" else name, it) }
                                status(name, "available")
                            }
                        }.onFailure { status(name, when (it) { is NoMission -> "no_mission"; is SecurityException -> "untrusted"; is ClassNotFoundException -> "dependency_not_installed"; is android.os.OperationCanceledException -> "timeout"; else -> "unavailable" }) }
                    }
                }
            }
        }
    }

    private fun provider() {
        if (options.trustedWinixCertificate.isBlank()) {
            status("provider_token", "certificate_not_configured")
            return
        }
        run("provider_token", acceptLate = true) {
            val provider = context.packageManager.resolveContentProvider(options.winixAuthority, 0) ?: return@run null
            val expected = options.trustedWinixCertificate.replace(":", "").lowercase(Locale.ROOT)
            if (!trusted(context, provider.packageName, expected)) throw SecurityException("untrusted_provider")
            val cancellation = CancellationSignal()
            val timeout = timer.schedule({ cancellation.cancel() }, providerDeadline, TimeUnit.MILLISECONDS)
            val uri = Uri.parse("content://${options.winixAuthority}/mission").buildUpon().appendQueryParameter("app_id", options.appId).build()
            val client = context.contentResolver.acquireUnstableContentProviderClient(uri)
            try {
                client?.query(uri, arrayOf("token"), null, null, null, cancellation)?.use { cursor ->
                    if (!cursor.moveToFirst()) throw NoMission()
                    cursor.getString(cursor.getColumnIndexOrThrow("token"))?.takeIf { it.matches(Wire.TOKEN) }?.let { JSONObject().put("token", it) }
                }
            } finally {
                timeout.cancel(false)
                runCatching { client?.close() }
            }
        }
    }

    private class NoMission : Exception()

    private fun referrer() {
        val completed = AtomicBoolean(false)
        val abandoned = AtomicBoolean(false)
        val client = runCatching { referrerClient(context) }.getOrElse {
            status("play_referrer", "unavailable")
            return
        }
        val timeout = runCatching {
            timer.schedule({
                if (completed.compareAndSet(false, true)) {
                    abandoned.set(true)
                    runCatching { client.endConnection() }
                    status("play_referrer", "timeout")
                }
            }, options.sourceTimeoutMillis, TimeUnit.MILLISECONDS)
        }.getOrNull() ?: return
        if (closed.get()) return
        val fail = { state: String ->
            if (completed.compareAndSet(false, true)) {
                abandoned.set(true)
                timeout.cancel(false)
                runCatching { timer.execute { runCatching { client.endConnection() } } }
                status("play_referrer", state)
            }
        }
        runCatching { workers.execute {
            if (abandoned.get() || closed.get()) {
                runCatching { client.endConnection() }
                return@execute
            }
            runCatching {
                client.startConnection(object : InstallReferrerStateListener {
                    override fun onInstallReferrerSetupFinished(responseCode: Int) {
                        if (responseCode != InstallReferrerClient.InstallReferrerResponse.OK || closed.get()) {
                            fail("unavailable")
                            return
                        }
                        val queued = runCatching { workers.execute {
                            if (!completed.compareAndSet(false, true)) return@execute
                            timeout.cancel(false)
                            try {
                                val details = client.installReferrer
                                val raw = details.installReferrer.take(4096)
                                val uri = Uri.parse("https://referrer.invalid/?$raw")
                                val tokens = uri.getQueryParameters("t")
                                val data = JSONObject().put("click_time_seconds", details.referrerClickTimestampSeconds)
                                    .put("install_begin_time_seconds", details.installBeginTimestampSeconds)
                                val token = tokens.singleOrNull()?.takeIf { it.matches(Wire.TOKEN) }
                                token?.let { data.put("token", it) }
                                emit("play_referrer", data)
                                status("play_referrer", if (token != null) "available" else "no_token")
                            } catch (_: Throwable) {
                                status("play_referrer", "unavailable")
                            } finally {
                                runCatching { client.endConnection() }
                            }
                        } }
                        if (queued.isFailure) fail("unavailable")
                    }
                    override fun onInstallReferrerServiceDisconnected() { fail("disconnected") }
                })
            }.onFailure { fail("unavailable") }
            if (abandoned.get() || closed.get()) runCatching { client.endConnection() }
        } }
    }

    companion object {
        fun trusted(context: Context, packageName: String, expected: String): Boolean {
            if (expected.length != 64) return false
            if (Build.VERSION.SDK_INT >= 28) {
                val digest = ByteArray(32) { expected.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                if (runCatching { context.packageManager.hasSigningCertificate(packageName, digest, PackageManager.CERT_INPUT_SHA256) }.getOrDefault(false)) return true
            }
            return expected in certificates(context, packageName)
        }

        fun certificates(context: Context, packageName: String): Set<String> {
            val info = context.packageManager.getPackageInfo(packageName, if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)
            val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners.orEmpty() else info.signatures.orEmpty()
            return signatures.map { signature -> MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
        }

        fun androidId(context: Context): JSONObject? =
            Wire.androidIdDigest(context.packageName, Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID))
                ?.let { JSONObject().put("digest", it) }

        private val SU_PATHS = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/system/su", "/su/bin/su", "/system/bin/.ext/su", "/system/sd/xbin/su",
            "/system/bin/failsafe/su", "/data/local/su", "/data/local/bin/su", "/data/local/xbin/su", "/vendor/bin/su", "/system/app/Superuser.apk",
            "/system/app/SuperSU.apk", "/data/adb/magisk", "/sbin/.magisk", "/cache/.disable_magisk",
        )
        private val EMULATOR_FILES = listOf(
            "/dev/qemu_pipe", "/dev/goldfish_pipe", "/dev/socket/qemud", "/dev/socket/genyd", "/dev/socket/baseband_genyd", "/system/bin/qemu-props",
            "/system/lib/libc_malloc_debug_qemu.so", "/sys/qemu_trace", "/system/bin/nox-prop", "/system/bin/ldinit", "/system/bin/microvirtd",
            "/system/lib/libdroid4x.so", "/system/bin/windroyed", "/system/lib/vboxguest.ko", "/system/bin/androVM-prop", "/data/.bluestacks.prop",
        )

        fun installObservation(context: Context): JSONObject {
            val manager = context.packageManager
            val info = manager.getPackageInfo(context.packageName, 0)
            val data = JSONObject().put("first_install_time", info.firstInstallTime).put("last_update_time", info.lastUpdateTime)
                .put("app_version", info.versionName ?: "unknown")
            if (Build.VERSION.SDK_INT >= 30) {
                val source = manager.getInstallSourceInfo(context.packageName)
                data.put("store", source.installingPackageName ?: "unknown")
                source.initiatingPackageName?.let { data.put("initiating_store", it) }
                if (Build.VERSION.SDK_INT >= 33) data.put("package_source", Wire.packageSource(source.packageSource))
            } else data.put("store", manager.getInstallerPackageName(context.packageName) ?: "unknown")
            return data
        }

        fun device(context: Context): JSONObject {
            val config = context.resources.configuration
            val metrics = context.resources.displayMetrics
            val locales = (0 until config.locales.size()).map { config.locales[it].toLanguageTag() }
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val network = runCatching { connectivity.getNetworkCapabilities(connectivity.activeNetwork) }.getOrNull()
            val type = when {
                network?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
                network?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
                network?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
                else -> "unknown"
            }
            val data = JSONObject().put("model", Build.MODEL).put("manufacturer", Build.MANUFACTURER)
                .put("os_version", Build.VERSION.RELEASE).put("os_build", Build.ID).put("api_level", Build.VERSION.SDK_INT)
                .put("rom_build", Build.FINGERPRINT).put("languages", JSONArray(locales))
                .put("region", config.locales[0].country).put("timezone", TimeZone.getDefault().id)
                .put("screen_width", metrics.widthPixels).put("screen_height", metrics.heightPixels).put("density", metrics.density.toDouble())
                .put("network_type", type).put("uptime_ms", SystemClock.elapsedRealtime())
                .put("boot_time_estimate_ms", Wire.now() - SystemClock.elapsedRealtime())
                .put("brand", Build.BRAND).put("device", Build.DEVICE).put("product", Build.PRODUCT).put("hardware", Build.HARDWARE)
                .put("board", Build.BOARD).put("bootloader", Build.BOOTLOADER).put("build_type", Build.TYPE).put("build_tags", Build.TAGS)
                .put("abis", JSONArray(Build.SUPPORTED_ABIS.toList())).put("cpu_cores", Runtime.getRuntime().availableProcessors())
            if (Build.VERSION.SDK_INT >= 31) data.put("soc_manufacturer", Build.SOC_MANUFACTURER).put("soc_model", Build.SOC_MODEL)
            if (network != null) data.put("vpn", network.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
            runCatching {
                data.put("proxy", connectivity.getLinkProperties(connectivity.activeNetwork)?.httpProxy != null || !System.getProperty("http.proxyHost").isNullOrBlank())
            }
            runCatching {
                val memory = ActivityManager.MemoryInfo()
                context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
                data.put("memory_bytes", memory.totalMem)
            }
            runCatching { data.put("storage_bytes", StatFs(Environment.getDataDirectory().path).totalBytes) }
            runCatching {
                val sensors = context.getSystemService(SensorManager::class.java).getSensorList(Sensor.TYPE_ALL)
                data.put("sensor_count", sensors.size)
                data.put("sensor_vendors", JSONArray(sensors.mapNotNull { sensor -> sensor.vendor?.let { Wire.text(it.take(64)) } }.distinct().sorted().take(16)))
            }
            runCatching {
                val battery = context.getSystemService(BatteryManager::class.java)
                battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }?.let { data.put("battery_level", it) }
                data.put("charging", battery.isCharging)
            }
            runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { intent ->
                    data.put("battery_plugged", JSONArray(Wire.plugged(intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0))))
                    intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }?.let { data.put("battery_temperature_c", it / 10.0) }
                    intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1).takeIf { it > 0 }?.let { data.put("battery_voltage_mv", it) }
                }
            }
            runCatching {
                val phone = context.getSystemService(TelephonyManager::class.java)
                data.put("sim_state", Wire.simState(phone.simState))
                phone.simCountryIso?.takeIf { it.isNotBlank() }?.let { data.put("sim_country", it.lowercase(Locale.ROOT)) }
                phone.simOperator?.takeIf { it.isNotBlank() }?.let { data.put("sim_operator", it) }
                phone.simOperatorName?.takeIf { it.isNotBlank() }?.let { data.put("sim_carrier", Wire.text(it.take(64))) }
            }
            val resolver = context.contentResolver
            global(resolver, Settings.Global.AUTO_TIME)?.let { data.put("auto_time", it != 0) }
            global(resolver, Settings.Global.AUTO_TIME_ZONE)?.let { data.put("auto_time_zone", it != 0) }
            return data
        }

        fun integrity(context: Context): JSONObject {
            val info = context.applicationInfo
            val resolver = context.contentResolver
            val data = JSONObject().put("user_id", Process.myUid() / 100000).put("data_dir", Wire.text(info.dataDir ?: "unknown"))
                .put("app_debuggable", info.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
                .put("debugger_attached", Debug.isDebuggerConnected() || Debug.waitingForDebugger())
            if (Build.VERSION.SDK_INT >= 30) runCatching { data.put("managed_profile", context.getSystemService(UserManager::class.java).isManagedProfile) }
            runCatching { data.put("app_certificates", JSONArray(certificates(context, context.packageName).sorted())) }
            global(resolver, Settings.Global.ADB_ENABLED)?.let { data.put("adb_enabled", it != 0) }
            global(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)?.let { data.put("developer_options", it != 0) }
            global(resolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN)?.let { data.put("stay_awake_while_charging", it != 0) }
            runCatching { data.put("accessibility_enabled", Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED) != 0) }
            runCatching {
                val services = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                data.put("accessibility_services", services?.split(':')?.count { it.isNotBlank() } ?: 0)
            }
            data.put("su_paths", JSONArray(existing(SU_PATHS)))
            data.put("emulator_files", JSONArray(existing(EMULATOR_FILES)))
            val maps = runCatching { File("/proc/self/maps").reader().use { Wire.markers(it) } }.getOrDefault(emptyList())
            val bridge = runCatching { Class.forName("de.robv.android.xposed.XposedBridge", false, ClassLoader.getSystemClassLoader()) }.isSuccess
            data.put("hook_markers", JSONArray(if (bridge) maps + "xposed_bridge" else maps))
            return data
        }

        private fun existing(paths: List<String>) = paths.filter { runCatching { File(it).exists() }.getOrDefault(false) }

        private fun global(resolver: ContentResolver, name: String): Int? = runCatching { Settings.Global.getInt(resolver, name) }.getOrNull()
    }
}
