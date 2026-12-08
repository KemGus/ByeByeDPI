package io.github.romanvht.byedpi.utility

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

enum class ProbeOutcome {
    SUCCESS,
    PARTIAL,
    EMPTY,
    TRUNCATED,
    HTTP_ERROR,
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
            val active = AtomicReference<HttpURLConnection?>()
            // Blocking socket calls (DNS above all, which ignores timeouts and disconnect()) can hang for
            // minutes when the network drops. Run them outside this coroutine so cancelling or timing out
            // returns at once instead of waiting for the stuck thread; that thread just finishes on its own.
            val request = detachedScope.async { request(url, proxy, timeout, active) }
            val attempt = try {
                withTimeoutOrNull(timeout * 1000 * 3) { request.await() }
                    ?: Attempt(false, ProbeOutcome.TIMEOUT, timeout * 3000, 0)
            } finally {
                request.cancel()
                active.get()?.disconnect()
            }
            attempts += attempt
        }

        val successCount = attempts.count { it.success }
        val outcome = when {
            successCount == requestsCount -> ProbeOutcome.SUCCESS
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

    private fun request(
        url: URL,
        proxy: Proxy,
        timeout: Long,
        active: AtomicReference<HttpURLConnection?>,
    ): Attempt {
        val started = System.nanoTime()
        var actualLength = 0L
        var responseCode = -1
        var declaredLength = -1L
        var streamFailed = false
        try {
            val connection = url.openConnection(proxy) as HttpURLConnection
            active.set(connection)
            connection.connectTimeout = (timeout * 1000).toInt()
            connection.readTimeout = (timeout * 1000).toInt()
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Connection", "close")
            connection.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36"
            )

            responseCode = connection.responseCode
            declaredLength = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                connection.contentLengthLong
            } else {
                connection.contentLength.toLong()
            }

            try {
                val inputStream = if (responseCode in 200..299) connection.inputStream else connection.errorStream
                if (inputStream != null) {
                    val buffer = ByteArray(8192)
                    // Thirty-two KiB is enough to distinguish a working stream from the common
                    // 16-20 KiB cutoff without downloading megabytes for every candidate strategy.
                    while (actualLength < READ_LIMIT) {
                        val remaining = READ_LIMIT - actualLength
                        val toRead = if (remaining > buffer.size) buffer.size else remaining.toInt()
                        val bytesRead = inputStream.read(buffer, 0, toRead)
                        if (bytesRead == -1) break
                        actualLength += bytesRead
                    }
                }
            } catch (_: IOException) {
                streamFailed = true
            }
        } catch (e: Exception) {
            Log.d(TAG, "Error accessing $url: ${e.message}")
            return Attempt(false, ProbeOutcome.CONNECT_ERROR, elapsedMs(started), actualLength)
        } finally {
            active.get()?.disconnect()
        }

        val latency = elapsedMs(started)
        if (responseCode !in 200..399) {
            return Attempt(false, ProbeOutcome.HTTP_ERROR, latency, actualLength)
        }
        if (responseCode == HttpURLConnection.HTTP_NO_CONTENT || responseCode == HttpURLConnection.HTTP_NOT_MODIFIED || declaredLength == 0L) {
            return Attempt(true, ProbeOutcome.SUCCESS, latency, actualLength)
        }
        if (actualLength == 0L) {
            return Attempt(false, ProbeOutcome.EMPTY, latency, actualLength)
        }
        val enough = when {
            actualLength >= READ_LIMIT -> true
            declaredLength > 0 -> actualLength >= declaredLength
            else -> !streamFailed
        }
        return if (enough && !streamFailed) {
            Attempt(true, ProbeOutcome.SUCCESS, latency, actualLength)
        } else {
            Attempt(false, ProbeOutcome.TRUNCATED, latency, actualLength)
        }
    }

    private fun elapsedMs(started: Long): Long = (System.nanoTime() - started) / 1_000_000

    private companion object {
        private const val TAG = "SiteChecker"
        private const val READ_LIMIT = 32L * 1024
        val detachedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
