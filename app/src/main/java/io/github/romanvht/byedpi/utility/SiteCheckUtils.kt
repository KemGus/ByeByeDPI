package io.github.romanvht.byedpi.utility

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.coroutineContext

enum class ProbeOutcome {
    SUCCESS,
    PARTIAL,
    EMPTY,
    TRUNCATED,
    HTTP_ERROR,
    HTTP_REACHABLE,
    DNS_ERROR,
    TLS_ERROR,
    CONNECT_ERROR,
    TIMEOUT,
    INVALID_URL,
}

data class SiteProbe(
    val site: String,
    val successCount: Int,
    val totalCount: Int,
    val outcome: ProbeOutcome,
    val latencyMs: Long,
    val bytesRead: Long,
)

/** Checks sites through a local SOCKS proxy, or directly when `proxyIp` is null. */
class SiteCheckUtils(
    private val proxyIp: String?,
    private val proxyPort: Int
) {

    suspend fun checkSitesAsync(
        sites: List<String>,
        requestsCount: Int,
        requestTimeout: Long,
        concurrentRequests: Int = 20,
        fullLog: Boolean,
        onSiteChecked: (suspend (String, Int, Int) -> Unit)? = null
    ): List<Pair<String, Int>> = checkSitesDetailedAsync(
        sites, requestsCount, requestTimeout, concurrentRequests, fullLog
    ) { probe ->
        if (fullLog) onSiteChecked?.invoke(probe.site, probe.successCount, probe.totalCount)
    }.map { it.site to it.successCount }

    suspend fun checkSitesDetailedAsync(
        sites: List<String>,
        requestsCount: Int,
        requestTimeout: Long,
        concurrentRequests: Int = 20,
        fullLog: Boolean,
        onSiteChecked: (suspend (SiteProbe) -> Unit)? = null
    ): List<SiteProbe> {
        val semaphore = Semaphore(concurrentRequests)
        return withContext(Dispatchers.IO) {
            sites.map { site ->
                async {
                    semaphore.withPermit {
                        val probe = checkSiteAccess(site, requestsCount, requestTimeout)
                        coroutineContext.ensureActive()
                        if (fullLog) onSiteChecked?.invoke(probe)
                        probe
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun checkSiteAccess(
        site: String,
        requestsCount: Int,
        timeout: Long
    ): SiteProbe = withContext(Dispatchers.IO) {
        val formattedUrl = if (site.startsWith("http://") || site.startsWith("https://")) site
        else "https://$site"

        val url = try {
            URL(formattedUrl)
        } catch (_: Exception) {
            Log.e(TAG, "Invalid URL: $formattedUrl")
            return@withContext SiteProbe(site, 0, requestsCount, ProbeOutcome.INVALID_URL, 0, 0)
        }

        val proxy = if (proxyIp == null) Proxy.NO_PROXY else Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxyIp, proxyPort))
        val attempts = mutableListOf<Attempt>()

        repeat(requestsCount) {
            coroutineContext.ensureActive()
            val active = AtomicReference<Closeable?>()
            // Blocking socket calls (DNS above all, which ignores timeouts) can hang when the network
            // drops. Run them outside this coroutine; unlike HttpURLConnection, closing the active
            // socket reliably unblocks the worker when the watchdog fires.
            val request = detachedScope.async { request(url, proxy, timeout, active) }
            val attempt = try {
                withTimeoutOrNull(timeout * 1000 * 2) { request.await() }
                    ?: Attempt(false, ProbeOutcome.TIMEOUT, timeout * 2000, 0)
            } finally {
                request.cancel()
                runCatching { active.get()?.close() }
            }
            attempts += attempt
        }

        val successCount = attempts.count { it.success }
        val outcome = when {
            successCount == requestsCount -> if (attempts.any { it.outcome == ProbeOutcome.HTTP_REACHABLE }) ProbeOutcome.HTTP_REACHABLE else ProbeOutcome.SUCCESS
            successCount > 0 -> ProbeOutcome.PARTIAL
            else -> attempts.firstOrNull()?.outcome ?: ProbeOutcome.CONNECT_ERROR
        }
        SiteProbe(
            site = site,
            successCount = successCount,
            totalCount = requestsCount,
            outcome = outcome,
            latencyMs = attempts.filter { it.success }.map { it.latencyMs }.minOrNull()
                ?: attempts.maxOfOrNull { it.latencyMs } ?: 0,
            bytesRead = attempts.maxOfOrNull { it.bytesRead } ?: 0,
        )
    }

    private data class Attempt(
        val success: Boolean,
        val outcome: ProbeOutcome,
        val latencyMs: Long,
        val bytesRead: Long,
    )

    private data class HttpResponseHead(
        val status: Int,
        val headers: Map<String, String>,
    )

    private data class BodyResult(
        val bytesRead: Long,
        val complete: Boolean,
        val streamFailed: Boolean,
    )

    private data class TargetOptions(
        val connectHost: String?,
        val minBytes: Long,
        val strictMinBytes: Boolean,
    )

    private fun request(
        url: URL,
        proxy: Proxy,
        timeout: Long,
        active: AtomicReference<Closeable?>,
        redirects: Int = 0,
    ): Attempt {
        val started = System.nanoTime()
        var socket: Socket? = null
        var connection: Closeable? = null
        try {
            val host = url.host ?: throw IOException("Missing host")
            val port = if (url.port >= 0) url.port else url.defaultPort
            val targetOptions = targetOptions(url)
            val connectHost = targetOptions.connectHost ?: host
            val timeoutMs = (timeout * 1000).toInt()
            val raw = Socket()
            socket = raw
            active.set(raw)
            raw.tcpNoDelay = true

            if (proxy.type() == Proxy.Type.SOCKS) {
                val proxyAddress = proxy.address() as InetSocketAddress
                raw.connect(proxyAddress, timeoutMs)
                socksConnect(raw, connectHost, port, timeoutMs)
            } else {
                raw.connect(InetSocketAddress(connectHost, port), timeoutMs)
            }
            raw.soTimeout = timeoutMs

            val input: InputStream
            val output: java.io.OutputStream
            if (url.protocol.equals("https", ignoreCase = true)) {
                val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
                connection = tls
                active.set(tls)
                tls.soTimeout = timeoutMs
                tls.startHandshake()
                input = tls.inputStream
                output = tls.outputStream
            } else {
                connection = raw
                input = raw.inputStream
                output = raw.getOutputStream()
            }

            val path = buildString {
                append(if (url.path.isNullOrEmpty()) "/" else url.path)
                if (!url.query.isNullOrEmpty()) append('?').append(url.query)
            }
            val hostHeader = if ((url.protocol == "https" && port == 443) || (url.protocol == "http" && port == 80)) host else "$host:$port"
            val request = buildString {
                append("GET ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("User-Agent: Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36\r\n")
                append("Accept: */*\r\n")
                append("Accept-Encoding: identity\r\n")
                append("Range: bytes=0-").append(targetOptions.minBytes - 1).append("\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }
            output.write(request.toByteArray(Charsets.US_ASCII))
            output.flush()

            val head = readResponseHead(input)
            val latencyAtHead = elapsedMs(started)
            if (head.status in 300..399) {
                val location = head.headers["location"]
                val redirect = location?.let { runCatching { URL(url, it) }.getOrNull() }
                val canFollow = redirect != null && redirects < 2 &&
                    (redirect.protocol == url.protocol || (url.protocol == "http" && redirect.protocol == "https"))
                if (canFollow) {
                    runCatching { connection?.close() }
                    return request(redirect, proxy, timeout, active, redirects + 1)
                }
                return Attempt(true, ProbeOutcome.HTTP_REACHABLE, latencyAtHead, 0)
            }
            if (head.status >= 400) {
                return Attempt(true, ProbeOutcome.HTTP_REACHABLE, latencyAtHead, 0)
            }
            val body = readBody(input, head, targetOptions.minBytes)
            val latency = elapsedMs(started)
            val actualLength = body.bytesRead

            if (head.status !in 200..399) {
                return Attempt(false, ProbeOutcome.HTTP_ERROR, latency, actualLength)
            }
            if (head.status == HttpURLConnection.HTTP_NO_CONTENT || head.status == HttpURLConnection.HTTP_NOT_MODIFIED) {
                return Attempt(true, ProbeOutcome.HTTP_REACHABLE, latency, actualLength)
            }
            if (actualLength == 0L) {
                return Attempt(false, ProbeOutcome.EMPTY, latency, actualLength)
            }
            val enough = actualLength >= targetOptions.minBytes ||
                (!targetOptions.strictMinBytes && body.complete && !body.streamFailed)
            return if (enough) {
                val outcome = if (actualLength < 1024) ProbeOutcome.HTTP_REACHABLE else ProbeOutcome.SUCCESS
                Attempt(true, outcome, latency, actualLength)
            } else {
                Attempt(false, ProbeOutcome.TRUNCATED, latency, actualLength)
            }
        } catch (e: UnknownHostException) {
            return Attempt(false, ProbeOutcome.DNS_ERROR, elapsedMs(started), 0)
        } catch (e: SocketTimeoutException) {
            return Attempt(false, ProbeOutcome.TIMEOUT, elapsedMs(started), 0)
        } catch (e: SSLException) {
            return Attempt(false, ProbeOutcome.TLS_ERROR, elapsedMs(started), 0)
        } catch (e: ConnectException) {
            return Attempt(false, ProbeOutcome.CONNECT_ERROR, elapsedMs(started), 0)
        } catch (e: IOException) {
            Log.d(TAG, "Error accessing $url: ${e.message}")
            return Attempt(false, ProbeOutcome.CONNECT_ERROR, elapsedMs(started), 0)
        } catch (e: Exception) {
            Log.d(TAG, "Error accessing $url: ${e.message}")
            return Attempt(false, ProbeOutcome.CONNECT_ERROR, elapsedMs(started), 0)
        } finally {
            runCatching { connection?.close() }
            if (connection !== socket) runCatching { socket?.close() }
            active.set(null)
        }
    }


    private fun targetOptions(url: URL): TargetOptions {
        val values = url.ref.orEmpty().split('&').mapNotNull { part ->
            val key = part.substringBefore('=').lowercase()
            val value = part.substringAfter('=', "")
            if (key.isNotEmpty() && value.isNotEmpty()) key to value else null
        }.toMap()
        return TargetOptions(
            connectHost = values["connect"]?.takeIf { it.isNotBlank() },
            minBytes = values["min"]?.toLongOrNull()?.coerceIn(1, 1024 * 1024) ?: READ_LIMIT,
            strictMinBytes = values["min"]?.toLongOrNull() != null,
        )
    }

    private fun socksConnect(socket: Socket, host: String, port: Int, timeoutMs: Int) {
        socket.soTimeout = timeoutMs
        val input = socket.inputStream
        val output = socket.getOutputStream()
        output.write(byteArrayOf(0x05, 0x01, 0x00))
        output.flush()
        val greeting = readExactly(input, 2)
        if (greeting[0].toInt() != 0x05 || greeting[1].toInt() != 0x00) {
            throw IOException("SOCKS5 proxy does not allow unauthenticated connections")
        }

        val ipv4 = host.split('.').takeIf { parts ->
            parts.size == 4 && parts.all { part -> part.toIntOrNull()?.let { it in 0..255 } == true }
        }?.map { it.toInt() }
        val request = ByteArrayOutputStream()
        if (ipv4 != null) {
            request.write(byteArrayOf(0x05, 0x01, 0x00, 0x01))
            ipv4.forEach { request.write(it) }
        } else {
            val hostBytes = host.toByteArray(Charsets.UTF_8)
            if (hostBytes.size > 255) throw IOException("SOCKS5 host name is too long")
            request.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()))
            request.write(hostBytes)
        }
        request.write((port ushr 8) and 0xff)
        request.write(port and 0xff)
        output.write(request.toByteArray())
        output.flush()

        val header = readExactly(input, 4)
        if (header[0].toInt() != 0x05 || header[1].toInt() != 0) {
            throw IOException("SOCKS5 connect failed with reply ${header.getOrElse(1) { -1 }}")
        }
        when (header[3].toInt()) {
            0x01 -> readExactly(input, 4)
            0x03 -> {
                val length = readExactly(input, 1)[0].toInt() and 0xff
                readExactly(input, length)
            }
            0x04 -> readExactly(input, 16)
            else -> throw IOException("SOCKS5 proxy returned an invalid address type")
        }
        readExactly(input, 2)
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray {
        val result = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(result, offset, count - offset)
            if (read < 0) throw EOFException("Unexpected end of SOCKS response")
            offset += read
        }
        return result
    }

    private fun readAsciiLine(input: InputStream, limit: Int = 8192): String? {
        val line = ByteArrayOutputStream()
        while (line.size() < limit) {
            val value = input.read()
            if (value < 0) return if (line.size() == 0) null else line.toString(Charsets.US_ASCII.name())
            if (value == '\n'.code) break
            if (value != '\r'.code) line.write(value)
        }
        return line.toString(Charsets.US_ASCII.name())
    }

    private fun readResponseHead(input: InputStream): HttpResponseHead {
        var statusLine = readAsciiLine(input) ?: throw EOFException("Empty HTTP response")
        while (statusLine.isEmpty()) statusLine = readAsciiLine(input) ?: throw EOFException("Empty HTTP response")
        val parts = statusLine.split(' ', limit = 3)
        if (parts.size < 2 || !parts[0].startsWith("HTTP/")) throw IOException("Invalid HTTP status line")
        val status = parts[1].toIntOrNull() ?: throw IOException("Invalid HTTP status")
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readAsciiLine(input) ?: throw EOFException("EOF inside HTTP headers")
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).lowercase()] = line.substring(colon + 1).trim()
        }
        return HttpResponseHead(status, headers)
    }

    private fun readBody(input: InputStream, head: HttpResponseHead, minBytes: Long): BodyResult {
        if (head.status in 100..199 || head.status == 204 || head.status == 304) {
            return BodyResult(0, complete = true, streamFailed = false)
        }
        val contentLength = head.headers["content-length"]?.toLongOrNull()
        val chunked = head.headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        var bytesRead = 0L
        var complete = false
        var streamFailed = false
        try {
            if (chunked) {
                while (bytesRead < minBytes && !complete) {
                    val line = readAsciiLine(input) ?: break
                    val size = line.substringBefore(';').trim().toLongOrNull(16) ?: throw IOException("Invalid chunk size")
                    if (size == 0L) {
                        while (true) {
                            val trailer = readAsciiLine(input) ?: break
                            if (trailer.isEmpty()) break
                        }
                        complete = true
                        break
                    }
                    var remainingInChunk = size
                    while (remainingInChunk > 0 && bytesRead < minBytes) {
                        val wanted = minOf(8192L, remainingInChunk, minBytes - bytesRead).toInt()
                        val buffer = ByteArray(wanted)
                        val read = input.read(buffer, 0, wanted)
                        if (read < 0) break
                        remainingInChunk -= read
                        bytesRead += read
                    }
                    if (remainingInChunk > 0) break
                    if (bytesRead < minBytes) {
                        if (input.read() < 0) break
                        if (input.read() < 0) break
                    }
                }
                if (bytesRead >= minBytes) complete = true
            } else if (contentLength != null) {
                complete = contentLength == 0L
                val target = minOf(contentLength, minBytes)
                val buffer = ByteArray(8192)
                while (bytesRead < target) {
                    val wanted = minOf(buffer.size.toLong(), target - bytesRead).toInt()
                    val read = input.read(buffer, 0, wanted)
                    if (read < 0) break
                    bytesRead += read
                }
                if (bytesRead >= target) complete = true
            } else {
                val buffer = ByteArray(8192)
                while (bytesRead < minBytes) {
                    val wanted = minOf(buffer.size.toLong(), minBytes - bytesRead).toInt()
                    val read = input.read(buffer, 0, wanted)
                    if (read < 0) {
                        complete = true
                        break
                    }
                    bytesRead += read
                }
                if (bytesRead >= minBytes) complete = true
            }
        } catch (_: IOException) {
            streamFailed = true
        }
        return BodyResult(bytesRead, complete, streamFailed)
    }

    private fun elapsedMs(started: Long): Long = (System.nanoTime() - started) / 1_000_000

    private companion object {
        private const val TAG = "SiteChecker"
        private const val READ_LIMIT = 32L * 1024
        private val probeDispatcher = Executors.newFixedThreadPool(24) { runnable ->
            Thread(runnable, "site-check-probe").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        val detachedScope = CoroutineScope(SupervisorJob() + probeDispatcher)
    }
}
