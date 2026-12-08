package io.github.romanvht.byedpi.utility

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/** Finds short-lived GoogleVideo streaming URLs through the proxy currently being tested. */
object YouTubeMediaProbeUtils {
    private const val TAG = "YouTubeMediaProbe"
    private const val MAX_WATCH_BYTES = 1_500_000
    private val watchIds = listOf("aqz-KE-bpKQ", "dQw4w9WgXcQ")

    fun discover(host: String, port: Int, timeoutMs: Int, maxUrls: Int = 2): List<String> {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
        val found = linkedSetOf<String>()
        for (watchId in watchIds) {
            if (found.size >= maxUrls) break
            try {
                val connection = URL("https://www.youtube.com/watch?v=$watchId").openConnection(proxy) as HttpURLConnection
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120.0 Safari/537.36")
                connection.setRequestProperty("Accept-Encoding", "identity")
                val html = try {
                    if (connection.responseCode in 200..399) {
                        readUpTo(connection.inputStream, MAX_WATCH_BYTES).toString(Charsets.UTF_8)
                    } else ""
                } finally {
                    connection.disconnect()
                }
                extractStreamingUrl(html)?.let(found::add)
            } catch (e: Exception) {
                Log.d(TAG, "Streaming probe unavailable for $watchId: ${e.message}")
            }
        }
        return found.toList()
    }

    fun extractStreamingUrl(html: String): String? {
        for (key in listOf("probeUrl")) {
            val token = "\"$key\":\""
            var tokenIndex = html.indexOf(token)
            while (tokenIndex >= 0) {
                val start = tokenIndex + token.length
                var end = start
                var escaped = false
                while (end < html.length) {
                    val char = html[end]
                    if (char == '\\') {
                        escaped = !escaped
                    } else {
                        if (char == '"' && !escaped) break
                        escaped = false
                    }
                    end++
                }
                if (end < html.length) {
                    val url = decodeJsonString(html.substring(start, end))
                    if (url.startsWith("https://") && ".googlevideo.com/videoplayback?" in url) return url
                    tokenIndex = html.indexOf(token, end + 1)
                } else break
            }
        }
        return null
    }

    private fun decodeJsonString(value: String): String {
        val result = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char != '\\' || index + 1 >= value.length) {
                result.append(char)
                index++
                continue
            }
            when (val escape = value[index + 1]) {
                'n' -> result.append('\n')
                'r' -> result.append('\r')
                't' -> result.append('\t')
                'b' -> result.append('\b')
                'f' -> result.append('\u000C')
                '/', '"', '\\' -> result.append(escape)
                'u' -> {
                    if (index + 5 < value.length) {
                        value.substring(index + 2, index + 6).toIntOrNull(16)?.let { result.append(it.toChar()) }
                        index += 4
                    }
                }
                else -> result.append(escape)
            }
            index += 2
        }
        return result.toString()
    }

    private fun readUpTo(input: InputStream, maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var remaining = maxBytes
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (read < 0) break
            output.write(buffer, 0, read)
            remaining -= read
        }
        return output.toByteArray()
    }
}
