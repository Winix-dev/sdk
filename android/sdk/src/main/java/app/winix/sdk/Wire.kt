package app.winix.sdk

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal object Wire {
    const val VERSION = "0.3.0"
    val TOKEN = Regex("[A-Za-z0-9_-]{20,512}")
    val APP_ID = Regex("app_[0-7][0-9a-hjkmnp-tv-z]{25}")
    val URGENT = setOf("install", "signal", "link")
    val TYPES = URGENT + "event"
    private val LEGACY = setOf("open", "signals", "events")
    private val PROPERTY_NAME = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
    fun id() = UUID.randomUUID().toString()
    fun now() = System.currentTimeMillis()
    fun scheme(packageName: String) = "wnx-" + packageName.lowercase(java.util.Locale.ROOT).replace('_', '-')
    fun identity(options: WinixOptions, installation: String) = JSONObject()
        .put("schema_version", 1).put("app_id", options.appId)
        .put("environment", options.environment).put("installation_id", installation)

    fun message(type: String, id: String, createdAt: Long, data: JSONObject) = JSONObject()
        .put("id", id).put("type", type).put("created_at", createdAt).put("data", data)

    fun signal(kind: String, data: JSONObject): JSONObject {
        val merged = JSONObject()
        for (key in data.keys()) merged.put(key, data.get(key))
        return message("signal", id(), now(), merged.put("kind", kind))
    }

    fun envelope(options: WinixOptions, installation: String, packageName: String, messages: JSONArray) = identity(options, installation)
        .put("platform", "android").put("package_name", packageName).put("sdk_version", VERSION).put("sent_at", now()).put("messages", messages)

    fun log(id: String, body: JSONObject, sequence: Long): JSONObject {
        val data = JSONObject().put("level", body.getString("level")).put("step", body.getString("step"))
            .put("outcome", body.getString("outcome")).put("sequence", sequence)
            .put("attributes", body.optJSONObject("attrs") ?: JSONObject())
        if (body.has("code")) data.put("code", body.getString("code"))
        if (body.has("duration_ms")) data.put("duration_ms", body.getLong("duration_ms"))
        return message("log", id, body.getLong("at"), data)
    }

    fun legacy(kind: String, body: JSONObject) = kind in LEGACY || (kind == "link" && !body.has("type"))

    fun convert(kind: String, body: JSONObject, createdAt: Long): List<JSONObject> = when (kind) {
        "open" -> listOf(message("install", body.getString("request_id"), body.getLong("first_opened_at"), JSONObject().put("first_opened_at", body.getLong("first_opened_at")))) +
            convertSignals(body.optJSONArray("signals"))
        "signals" -> convertSignals(body.getJSONArray("signals")).also { require(it.isNotEmpty()) }
        "link" -> listOf(message("link", body.getString("request_id"), createdAt, JSONObject().put("token", body.getString("token")).put("source", body.optString("source", "link"))))
        "events" -> listOf(message("event", body.getString("event_id"), body.getLong("occurred_at"), JSONObject().put("name", body.getString("name"))
            .put("sequence", body.getLong("sequence")).put("properties", body.optJSONObject("properties") ?: JSONObject())))
        else -> throw IllegalArgumentException("unknown_kind")
    }

    private fun convertSignals(signals: JSONArray?): List<JSONObject> = (0 until (signals?.length() ?: 0)).map { index ->
        val signal = signals!!.getJSONObject(index)
        val data = JSONObject()
        val source = signal.getJSONObject("data")
        for (key in source.keys()) data.put(key, source.get(key))
        message("signal", signal.getString("signal_id"), signal.getLong("captured_at"), data.put("kind", signal.getString("kind")))
    }

    fun gzip(data: ByteArray): ByteArray {
        val output = java.io.ByteArrayOutputStream(data.size / 3 + 64)
        java.util.zip.GZIPOutputStream(output).use { it.write(data) }
        return output.toByteArray()
    }

    fun properties(value: Map<String, Any?>): JSONObject {
        val converted = convert(value, 0, intArrayOf(2048, 8192)) as JSONObject
        require(encodedSize(converted) <= 8192) { "properties_too_large" }
        return converted
    }

    fun encodedSize(value: JSONObject) = value.toString().replace("\\/", "/").toByteArray(Charsets.UTF_8).size

    fun advertisingIdentifier(value: String?): String? =
        value?.trim()?.takeIf { it.isNotEmpty() && it.length <= 512 && it.any { character -> character != '0' && character != '-' } }

    private val ANDROID_ID = Regex("[0-9a-f]{1,64}")
    private const val SHARED_LEGACY_ANDROID_ID = "9774d56d682e549c"

    fun androidIdDigest(packageName: String, value: String?): String? {
        val id = value?.trim()?.lowercase(java.util.Locale.ROOT)
            ?.takeIf { it.matches(ANDROID_ID) && it.any { character -> character != '0' } && it != SHARED_LEGACY_ANDROID_ID } ?: return null
        if (packageName.isBlank()) return null
        return java.security.MessageDigest.getInstance("SHA-256").digest("winix:android_id:$packageName:$id".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    val HOOK_MARKERS = listOf("frida", "gadget", "xposed", "lspd", "lsposed", "edxp", "substrate", "riru", "zygisk")

    fun markers(reader: java.io.Reader, markers: List<String> = HOOK_MARKERS, limit: Int = 4 shl 20, chunk: Int = 65536): List<String> {
        val found = java.util.TreeSet<String>()
        val buffer = CharArray(chunk)
        val overlap = markers.maxOf { it.length } - 1
        var carried = ""
        var read = 0
        while (read < limit && found.size < markers.size) {
            val count = reader.read(buffer, 0, minOf(chunk, limit - read))
            if (count <= 0) break
            read += count
            val text = carried + String(buffer, 0, count).lowercase(java.util.Locale.ROOT)
            markers.filterTo(found) { text.contains(it) }
            carried = text.takeLast(overlap)
        }
        return found.toList()
    }

    fun simState(code: Int) = when (code) {
        0 -> "unknown"; 1 -> "absent"; 2 -> "pin_required"; 3 -> "puk_required"; 4 -> "network_locked"
        5 -> "ready"; 6 -> "not_ready"; 7 -> "disabled"; 8 -> "card_io_error"; 9 -> "card_restricted"
        else -> "code_$code"
    }

    fun packageSource(code: Int) = when (code) {
        0 -> "unspecified"; 1 -> "other"; 2 -> "store"; 3 -> "local_file"; 4 -> "downloaded_file"
        else -> "code_$code"
    }

    fun plugged(code: Int): List<String> =
        listOf(1 to "ac", 2 to "usb", 4 to "wireless", 8 to "dock").filter { code > 0 && code and it.first != 0 }.map { it.second }

    fun text(value: String): String {
        var index = 0
        while (index < value.length) {
            val current = value[index]
            if (current.isHighSurrogate() && index + 1 < value.length && value[index + 1].isLowSurrogate()) index += 2
            else if (current.isSurrogate() || current == '\u0000') break
            else index++
        }
        if (index == value.length) return value
        val repaired = StringBuilder(value.length)
        index = 0
        while (index < value.length) {
            val current = value[index]
            if (current.isHighSurrogate() && index + 1 < value.length && value[index + 1].isLowSurrogate()) {
                repaired.append(current).append(value[index + 1])
                index += 2
            } else {
                repaired.append(if (current.isSurrogate() || current == '\u0000') '\uFFFD' else current)
                index++
            }
        }
        return repaired.toString()
    }

    private fun convert(value: Any?, depth: Int, budget: IntArray): Any {
        require(depth <= 4) { "properties_too_deep" }
        budget[0]--
        require(budget[0] >= 0 && budget[1] >= 0) { "properties_too_large" }
        return when (value) {
            null -> JSONObject.NULL
            is Boolean, is Byte, is Short, is Int, is Long -> value
            is Float -> value.also { require(it.isFinite()) { "non_finite_number" } }.toDouble()
            is Double -> value.also { require(it.isFinite()) { "non_finite_number" } }
            is String -> {
                require(value.length <= 4096 && value.codePointCount(0, value.length) <= 2048) { "property_string_too_long" }
                val clean = text(value)
                budget[1] -= clean.toByteArray(Charsets.UTF_8).size
                require(budget[1] >= 0) { "properties_too_large" }
                clean
            }
            is Map<*, *> -> {
                require(value.size <= 50) { "too_many_properties" }
                val entries = value.entries.toList()
                require(entries.size <= 50) { "too_many_properties" }
                val target = JSONObject()
                for ((key, item) in entries) {
                    require(key is String && key.matches(PROPERTY_NAME) && !key.startsWith("winix_")) { "invalid_property_name" }
                    budget[1] -= key.length
                    target.put(key, convert(item, depth + 1, budget))
                }
                target
            }
            is List<*> -> {
                require(value.size <= 50) { "array_too_large" }
                val items = value.toList()
                require(items.size <= 50) { "array_too_large" }
                val target = JSONArray()
                for (item in items) target.put(convert(item, depth + 1, budget))
                target
            }
            else -> throw IllegalArgumentException("unsupported_property_type")
        }
    }

    fun linkSenderRefusal(senderUid: Int?, verifiedBefore: Boolean, fromWinix: (Int) -> Boolean): String? = when {
        senderUid == null || verifiedBefore -> null
        senderUid < 0 -> "sender_unknown"
        fromWinix(senderUid) -> null
        else -> "sender_not_winix"
    }

    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    fun referrerPackage(referrer: String?, overridden: Boolean): String? {
        if (overridden || referrer == null || !referrer.startsWith("android-app://")) return null
        return referrer.removePrefix("android-app://").substringBefore('/').takeIf { it.length <= 255 && it.matches(PACKAGE) }
    }

    fun tokenFromLink(raw: String, expectedScheme: String): String? {
        if (raw.length > 2048) return null
        val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return null
        if (uri.scheme != expectedScheme || uri.host != "m" || uri.userInfo != null || uri.fragment != null) return null
        val parts = uri.rawQuery?.split("&") ?: return null
        val tokens = parts.mapNotNull { pair ->
            val split = pair.split("=", limit = 2)
            if (split.size == 2 && split[0] == "t") runCatching { java.net.URLDecoder.decode(split[1], "UTF-8") }.getOrNull() else null
        }
        return tokens.singleOrNull()?.takeIf { it.matches(TOKEN) }
    }

    fun strings(array: JSONArray) = (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
}
