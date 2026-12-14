package app.winix.sdk

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.URI
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket

internal data class Reply(val status: Int, val body: JSONObject?, val retryAfter: Long?)

internal class TransportException(val code: String) : IOException(code)

internal class ResponseReader(private val input: InputStream, private val socket: Socket?, private val deadlineNanos: Long) {
    private val buffer = ByteArray(8192)
    private var start = 0
    private var end = 0
    private var total = 0L
    var received = false
        private set
    var keepAlive = false
        private set

    private fun fill(): Boolean {
        val remaining = (deadlineNanos - System.nanoTime()) / 1_000_000
        if (remaining <= 0) throw TransportException("timed_out")
        socket?.soTimeout = remaining.coerceIn(1, 3_600_000).toInt()
        if (start == end) { start = 0; end = 0 }
        if (end == buffer.size) {
            System.arraycopy(buffer, start, buffer, 0, end - start)
            end -= start
            start = 0
        }
        val count = try { input.read(buffer, end, buffer.size - end) } catch (error: java.net.SocketTimeoutException) { throw TransportException("timed_out") }
        if (count < 0) return false
        if (count > 0) received = true
        total += count
        if (total > TOTAL_LIMIT) throw TransportException("too_large")
        end += count
        return true
    }

    private fun line(limit: Int, tooLong: String): String? {
        val output = ByteArrayOutputStream(64)
        while (true) {
            if (start == end && !fill()) return if (output.size() == 0) null else throw TransportException("incomplete")
            while (start < end) {
                val value = buffer[start++]
                if (value == '\n'.code.toByte()) {
                    val bytes = output.toByteArray()
                    val length = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else throw TransportException("malformed")
                    return String(bytes, 0, length, Charsets.UTF_8)
                }
                output.write(value.toInt())
                if (output.size() > limit) throw TransportException(tooLong)
            }
        }
    }

    private fun exactly(count: Int, into: ByteArrayOutputStream) {
        var needed = count
        while (needed > 0) {
            if (start == end && !fill()) throw TransportException("incomplete")
            val take = minOf(needed, end - start)
            into.write(buffer, start, take)
            start += take
            needed -= take
        }
    }

    fun head(): Pair<Int, Map<String, String>> {
        var interim = 0
        while (true) {
            var budget = HEAD_LIMIT
            val first = line(budget, "too_large") ?: throw TransportException("incomplete")
            budget -= first.length + 2
            val parts = first.split(" ", limit = 3)
            if (parts.size < 2 || parts[0] !in setOf("HTTP/1.1", "HTTP/1.0") || parts[1].length != 3 || !parts[1].all { it in '0'..'9' }) throw TransportException("malformed")
            val status = parts[1].toInt()
            if (status !in 100..599) throw TransportException("malformed")
            val headers = HashMap<String, String>()
            while (true) {
                if (budget <= 0) throw TransportException("too_large")
                val text = line(budget, "too_large") ?: throw TransportException("incomplete")
                budget -= text.length + 2
                if (text.isEmpty()) break
                val separator = text.indexOf(':')
                if (separator <= 0) throw TransportException("malformed")
                val name = text.substring(0, separator).lowercase(Locale.ROOT)
                val value = text.substring(separator + 1).trim()
                if (name.any { it == ' ' || it == '\t' }) throw TransportException("malformed")
                val existing = headers[name]
                if (existing == null) headers[name] = value
                else if (name == "content-length" || name == "transfer-encoding") { if (existing != value) throw TransportException("malformed") }
                else headers[name] = "$existing, $value"
            }
            if (status in 100..199) {
                interim++
                if (interim > 4 || status == 101) throw TransportException("malformed")
                continue
            }
            keepAlive = parts[0] == "HTTP/1.1" && headers["connection"]?.lowercase(Locale.ROOT)?.contains("close") != true
            return status to headers
        }
    }

    fun body(status: Int, headers: Map<String, String>): ByteArray {
        val output = ByteArrayOutputStream()
        val encoding = headers["transfer-encoding"]
        val chunked = encoding?.lowercase(Locale.ROOT)?.split(",")?.last()?.trim() == "chunked"
        if (encoding != null && !chunked) throw TransportException("malformed")
        val declared = headers["content-length"]
        if (chunked && declared != null) throw TransportException("malformed")
        if (status == 204 || status == 304) {
            if (start != end) keepAlive = false
            return ByteArray(0)
        }
        if (chunked) {
            while (true) {
                val text = line(64, "malformed") ?: throw TransportException("incomplete")
                val digits = text.substringBefore(';').trim()
                if (digits.isEmpty() || digits.length > 8 || !digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) throw TransportException("malformed")
                val size = digits.toLong(16)
                if (output.size() + size > BODY_LIMIT) throw TransportException("too_large")
                if (size == 0L) break
                exactly(size.toInt(), output)
                if (line(2, "malformed")?.isEmpty() != true) throw TransportException("malformed")
            }
            var trailers = 0
            while (true) {
                val text = line(1024, "malformed") ?: throw TransportException("incomplete")
                if (text.isEmpty()) break
                if (++trailers > 16) throw TransportException("malformed")
            }
        } else if (declared != null) {
            if (declared.isEmpty() || declared.length > 10 || !declared.all { it in '0'..'9' }) throw TransportException("malformed")
            val length = declared.toLong()
            if (length > BODY_LIMIT) throw TransportException("too_large")
            exactly(length.toInt(), output)
        } else {
            keepAlive = false
            while (true) {
                if (start == end && !fill()) break
                output.write(buffer, start, end - start)
                start = end
                if (output.size() > BODY_LIMIT) throw TransportException("too_large")
            }
        }
        if (start != end) keepAlive = false
        return output.toByteArray()
    }

    companion object {
        const val HEAD_LIMIT = 16384
        const val BODY_LIMIT = 65536
        const val TOTAL_LIMIT = HEAD_LIMIT * 5L + BODY_LIMIT * 2L
    }
}

internal class Transport(
    private val options: WinixOptions,
    private val timer: ScheduledExecutorService,
    private val cleartextPermitted: (String) -> Boolean = { true },
) {
    private class Link(val raw: Socket, val stream: Socket, val absoluteForm: Boolean)

    private val lock = Any()
    private var active: Socket? = null
    private var idle: Link? = null
    private var idleClose: ScheduledFuture<*>? = null
    private var busy = false
    private var cancelled = false
    private var lookup: FutureTask<Array<InetAddress>>? = null
    private var lookupHost: String? = null

    private fun shut(socket: Socket?) {
        if (socket != null) runCatching { timer.execute { runCatching { socket.close() } } }.onFailure { runCatching { socket.close() } }
    }

    private fun release(link: Link) {
        runCatching { link.raw.close() }
        if (link.stream !== link.raw) runCatching { link.stream.close() }
    }

    private fun discard(link: Link) {
        runCatching { timer.execute { release(link) } }.onFailure { runCatching { link.raw.close() } }
    }

    fun cancel() {
        val socket = synchronized(lock) {
            cancelled = busy
            if (busy) {
                lookup?.cancel(false)
                lookup = null
                lookupHost = null
            }
            active
        }
        shut(socket)
    }

    fun close() {
        val (socket, link) = synchronized(lock) {
            val pair = active to idle
            idle = null
            idleClose?.cancel(false)
            pair
        }
        shut(socket)
        link?.let(::discard)
    }

    private fun track(socket: Socket) {
        val refused = synchronized(lock) {
            if (cancelled) true else {
                active = socket
                false
            }
        }
        if (refused) {
            runCatching { socket.close() }
            throw TransportException("cancelled")
        }
    }

    private fun resolve(host: String, deadline: Long): Array<InetAddress> {
        if (host.contains(':') || host.all { it == '.' || it in '0'..'9' }) return InetAddress.getAllByName(host)
        val pending = synchronized(lock) { lookup?.takeIf { lookupHost == host && !it.isDone } }
        val task = pending ?: FutureTask<Array<InetAddress>> { InetAddress.getAllByName(host) }.also { created ->
            Workers.thread("winix-dns", created).start()
            synchronized(lock) {
                lookup = created
                lookupHost = host
            }
        }
        return try {
            task.get(remaining(deadline).toLong(), TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            throw TransportException("timed_out")
        } catch (error: ExecutionException) {
            throw (error.cause as? Exception) ?: TransportException("unreachable")
        } finally {
            synchronized(lock) {
                if (lookup === task && task.isDone) {
                    lookup = null
                    lookupHost = null
                }
            }
        }
    }

    private fun remaining(deadline: Long): Int {
        val value = (deadline - System.nanoTime()) / 1_000_000
        if (value <= 0) throw TransportException("timed_out")
        return value.coerceAtMost(3_600_000).toInt()
    }

    private fun dial(host: String, port: Int, deadline: Long): Socket {
        val addresses = resolve(host, deadline)
        var failure: Exception = TransportException("unreachable")
        for ((index, address) in addresses.withIndex()) {
            val socket = Socket()
            track(socket)
            try {
                val share = (remaining(deadline) / (addresses.size - index)).coerceAtLeast(250)
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(address, port), minOf(share, remaining(deadline)))
                return socket
            } catch (error: Exception) {
                runCatching { socket.close() }
                failure = error
                if (error is TransportException) throw error
            }
        }
        throw failure
    }

    private fun connect(proxy: Proxy, host: String, port: Int, secure: Boolean, deadline: Long): Pair<Socket, Boolean> {
        val address = proxy.address() as? InetSocketAddress
        return when {
            proxy.type() == Proxy.Type.SOCKS && address != null -> {
                val socket = Socket(proxy)
                track(socket)
                try {
                    socket.connect(InetSocketAddress.createUnresolved(host, port), remaining(deadline))
                } catch (error: Exception) {
                    runCatching { socket.close() }
                    throw error
                }
                socket to false
            }
            proxy.type() == Proxy.Type.HTTP && address != null -> {
                val socket = dial(address.hostString, address.port, deadline)
                try {
                    if (secure) tunnel(socket, host, port, deadline)
                } catch (error: Exception) {
                    runCatching { socket.close() }
                    throw error
                }
                socket to !secure
            }
            else -> dial(host, port, deadline) to false
        }
    }

    private fun open(target: URI, host: String, port: Int, secure: Boolean, deadline: Long): Link {
        val routes = runCatching { ProxySelector.getDefault()?.select(target) }.getOrNull().orEmpty().take(MAX_ROUTES).ifEmpty { listOf(Proxy.NO_PROXY) }
        var failure: Exception = TransportException("unreachable")
        var connected: Pair<Socket, Boolean>? = null
        for (route in routes) {
            try {
                connected = connect(route, host, port, secure, deadline)
                break
            } catch (error: Exception) {
                if (error is TransportException && error.code in setOf("cancelled", "timed_out")) throw error
                failure = error
            }
        }
        val (raw, absolute) = connected ?: throw failure
        if (!secure) return Link(raw, raw, absolute)
        raw.soTimeout = remaining(deadline)
        val layered = HttpsURLConnection.getDefaultSSLSocketFactory().createSocket(raw, host, port, true) as SSLSocket
        try {
            runCatching { layered.sslParameters = layered.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" } }
            layered.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, layered.session)) throw SSLPeerUnverifiedException("hostname_mismatch")
        } catch (error: Exception) {
            runCatching { raw.close() }
            runCatching { layered.close() }
            throw error
        }
        return Link(raw, layered, false)
    }

    private fun authority(host: String, port: Int, secure: Boolean): String {
        val name = if (host.contains(':')) "[$host]" else host
        return if (port == (if (secure) 443 else 80)) name else "$name:$port"
    }

    private fun tunnel(socket: Socket, host: String, port: Int, deadline: Long) {
        val name = if (host.contains(':')) "[$host]:$port" else "$host:$port"
        socket.getOutputStream().write("CONNECT $name HTTP/1.1\r\nHost: $name\r\n\r\n".toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()
        val reader = ResponseReader(socket.getInputStream(), socket, deadline)
        val (status, _) = reader.head()
        if (status != 200) throw TransportException("proxy_refused")
    }

    private fun reusable(): Link? = synchronized(lock) {
        idleClose?.cancel(false)
        idleClose = null
        val link = idle
        idle = null
        link?.takeIf { !it.raw.isClosed && it.raw.isConnected && !it.raw.isInputShutdown }.also { if (it == null && link != null) discard(link) }
    }

    private fun keep(link: Link) {
        synchronized(lock) {
            idle = link
            idleClose = runCatching {
                timer.schedule({
                    val stale = synchronized(lock) { if (idle === link) { idle = null; link } else null }
                    stale?.let(::release)
                }, IDLE_MILLIS, TimeUnit.MILLISECONDS)
            }.getOrNull()
            if (idleClose == null) {
                idle = null
                discard(link)
            }
        }
    }

    internal fun target(path: String): URI = URI(options.endpoint.trimEnd('/') + path)

    fun post(path: String, payload: JSONObject, permitted: () -> Boolean = { true }): Reply =
        post(path, payload.toString().toByteArray(Charsets.UTF_8), false, permitted)

    fun post(path: String, content: ByteArray, gzip: Boolean, permitted: () -> Boolean = { true }): Reply {
        val body = if (gzip) Wire.gzip(content) else content
        val target = target(path)
        val secure = target.scheme == "https"
        if (!secure && target.scheme != "http") throw TransportException("unsupported")
        val host = target.host?.removePrefix("[")?.removeSuffix("]")?.takeIf { it.isNotEmpty() } ?: throw TransportException("unsupported")
        val port = if (target.port > 0) target.port else if (secure) 443 else 80
        val route = target.rawPath?.takeIf { it.isNotEmpty() && it.all { char -> char.code in 33..126 } } ?: throw TransportException("unsupported")
        if (!secure && !cleartextPermitted(host)) throw TransportException("cleartext_not_permitted")
        val deadline = System.nanoTime() + options.networkTimeoutMillis * 1_000_000L
        synchronized(lock) {
            busy = true
            cancelled = false
        }
        var watchdog: ScheduledFuture<*>? = null
        var done = false
        try {
            if (!permitted()) throw TransportException("cancelled")
            watchdog = runCatching {
                timer.schedule({ shut(synchronized(lock) { active }) }, options.networkTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            }.getOrNull() ?: throw TransportException("unavailable")
            var candidate = reusable()
            while (true) {
                val reused = candidate != null
                var link = candidate
                candidate = null
                var reader: ResponseReader? = null
                try {
                    if (link == null) link = open(target, host, port, secure, deadline) else track(link.raw)
                    val line = if (link.absoluteForm) "http://" + authority(host, port, false) + route else route
                    val head = "POST $line HTTP/1.1\r\nHost: ${authority(host, port, secure)}\r\nContent-Type: application/json\r\nAccept: application/json\r\n" +
                        "Accept-Encoding: identity\r\n" + (if (gzip) "Content-Encoding: gzip\r\n" else "") + "User-Agent: WinixSDK/${Wire.VERSION}\r\nContent-Length: ${body.size}\r\n\r\n"
                    if (synchronized(lock) { cancelled } || !permitted()) throw TransportException("cancelled")
                    val output = link.stream.getOutputStream()
                    output.write(head.toByteArray(Charsets.US_ASCII) + body)
                    output.flush()
                    reader = ResponseReader(link.stream.getInputStream(), link.raw, deadline)
                    val (status, headers) = reader.head()
                    val content = reader.body(status, headers)
                    val identity = (headers["content-encoding"] ?: "identity").lowercase(Locale.ROOT) == "identity"
                    val json = if (identity) runCatching { JSONObject(String(content, Charsets.UTF_8)) }.getOrNull() else null
                    val reply = Reply(status, json, RetryPolicy.retryAfter(headers["retry-after"], headers["date"]?.let(RetryPolicy::httpDate) ?: Wire.now()))
                    done = true
                    if (reader.keepAlive) keep(link) else discard(link)
                    return reply
                } catch (error: Exception) {
                    link?.let(::release)
                    synchronized(lock) { active }?.let { runCatching { it.close() } }
                    val expired = System.nanoTime() >= deadline
                    val stopped = synchronized(lock) { cancelled } || (error as? TransportException)?.code == "cancelled"
                    if (reused && reader?.received != true && !expired && !stopped) continue
                    if (stopped) throw TransportException("cancelled")
                    if (expired && error !is TransportException) throw TransportException("timed_out")
                    throw error
                }
            }
        } finally {
            watchdog?.cancel(false)
            val leftover = synchronized(lock) {
                val socket = active.takeIf { !done }
                active = null
                busy = false
                socket
            }
            leftover?.let { runCatching { it.close() } }
        }
    }

    companion object {
        const val IDLE_MILLIS = 4000L
        private const val MAX_ROUTES = 3
    }
}

internal object RetryPolicy {
    fun transient(status: Int) = status in 300..399 || status in setOf(408, 425, 429) || status in 500..599

    fun delay(attempt: Int, minimum: Long? = null): Long {
        val ceiling = (1000L shl attempt.coerceIn(0, 10)).coerceAtMost(900000)
        val jitter = ThreadLocalRandom.current().nextLong(ceiling / 2, ceiling + 1)
        return maxOf(jitter, minimum ?: 0).coerceIn(0, 86400000)
    }

    fun slow(attempt: Int): Long {
        val ceiling = (300_000L shl attempt.coerceIn(0, 4)).coerceAtMost(3_600_000)
        return ThreadLocalRandom.current().nextLong(ceiling / 2, ceiling + 1)
    }

    fun httpDate(value: String): Long? = if (value.length > 64) null else runCatching {
        java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrNull()

    fun retryAfter(value: String?, now: Long): Long? {
        value ?: return null
        if (value.length > 64) return null
        value.toLongOrNull()?.let { return it.coerceIn(0, 86400) * 1000 }
        return httpDate(value)?.let { (it - now).coerceIn(0, 86400000) }
    }
}
