package app.winix.sdk

import java.net.URI

data class WinixOptions(
    val appId: String,
    val developmentEndpoint: String? = null,
    val environment: String = "production",
    val collectionEnabled: Boolean = true,
    val collectDeviceSignals: Boolean = true,
    val collectAdvertisingId: Boolean = false,
    val winixAuthority: String = "app.winix.attribution",
    val trustedWinixCertificate: String = PRODUCTION_WINIX_CERTIFICATE,
    val allowLocalHttp: Boolean = false,
    val maxEvents: Int = 10000,
    val maxQueueBytes: Long = 10L * 1024 * 1024,
    val retentionMillis: Long = 7L * 24 * 60 * 60 * 1000,
    val networkTimeoutMillis: Int = 10000,
    val sourceTimeoutMillis: Long = 2500,
    val diagnosticsLevel: String = "auto",
    val remoteDiagnostics: Boolean = true,
    val localLogs: Boolean = false,
    val collectAndroidId: Boolean = true,
) {
    companion object {
        const val PRODUCTION_ENDPOINT = "https://api-business.winix.online"
        internal const val PRODUCTION_ENVIRONMENT = "production"
        const val PRODUCTION_WINIX_CERTIFICATE = "2F:67:9F:EB:8A:60:2E:CF:D0:0D:B4:FA:ED:74:E1:46:AE:87:B1:39:37:9E:E6:FD:93:88:AD:2A:F8:CE:CC:93"
    }

    val endpoint: String get() = developmentEndpoint ?: PRODUCTION_ENDPOINT

    internal fun forBuild(debuggable: Boolean): WinixOptions =
        if (debuggable || (developmentEndpoint == null && environment == PRODUCTION_ENVIRONMENT)) this
        else copy(developmentEndpoint = null, environment = PRODUCTION_ENVIRONMENT)

    private fun onLink(raw: String): Boolean {
        val host = raw.trim('[', ']').lowercase(java.util.Locale.ROOT)
        if (host.endsWith(".local") || host == "local") return true
        val v4 = Regex("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})").matchEntire(host)
        if (v4 != null) {
            val (a, b) = v4.destructured.let { it.component1().toInt() to it.component2().toInt() }
            return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
        }
        if (!host.contains(':') || !host.all { it.isLetterOrDigit() || it == ':' || it == '.' || it == '%' }) return false
        val bytes = runCatching { java.net.InetAddress.getByName(host.substringBefore('%')).address }.getOrNull() ?: return false
        return bytes.size == 16 && ((bytes[0].toInt() and 0xfe) == 0xfc || ((bytes[0].toInt() and 0xff) == 0xfe && (bytes[1].toInt() and 0xc0) == 0x80))
    }

    internal fun validate() {
        require(appId.matches(Wire.APP_ID)) { "invalid_app_id" }
        require(environment in setOf("development", "production")) { "invalid_environment" }
        val url = URI(endpoint)
        require(url.userInfo == null && url.query == null && url.fragment == null && !url.host.isNullOrEmpty()) { "invalid_endpoint" }
        val local = url.host in setOf("127.0.0.1", "localhost", "10.0.2.2", "[::1]", "::1")
        val developmentNetwork = allowLocalHttp && environment == "development"
        require(!onLink(url.host) || developmentNetwork) { "local_network_endpoint" }
        require(url.scheme == "https" || (url.scheme == "http" && local && developmentNetwork)) { "https_required" }
        require(maxEvents in 1..100000 && maxQueueBytes in 1024..104857600) { "invalid_queue_limits" }
        require(retentionMillis > 0 && networkTimeoutMillis in 500..30000 && sourceTimeoutMillis in 100..10000) { "invalid_time_limits" }
        require(trustedWinixCertificate.isEmpty() || trustedWinixCertificate.replace(":", "").matches(Regex("[A-Fa-f0-9]{64}"))) { "invalid_certificate" }
        require(diagnosticsLevel in TraceLevel.NAMES) { "invalid_diagnostics_level" }
    }
}

data class TrackResult(val accepted: Boolean, val eventId: String? = null, val reason: String? = null)

data class WinixDiagnostics(
    val enabled: Boolean,
    val installationId: String?,
    val queued: Int,
    val queueBytes: Long,
    val rejected: Long,
    val expired: Long,
    val lastHttpStatus: Int?,
    val lastError: String?,
    val attributionStatus: String?,
    val attributionMethod: String?,
    val sourceStates: Map<String, String>,
    val diagnosticsQueued: Int = 0,
    val diagnosticsDropped: Long = 0,
    val diagnosticsRemote: Boolean = false,
)
