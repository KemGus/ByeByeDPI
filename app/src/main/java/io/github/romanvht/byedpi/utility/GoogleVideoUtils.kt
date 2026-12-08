package io.github.romanvht.byedpi.utility

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL

/** Finds the GoogleVideo cache node selected for the user's current network. */
object GoogleVideoUtils {
    private const val TAG = "GoogleVideoUtils"
    private const val CLUSTER_FROM = "uzpkfa50vqlgb61wrmhc72xsnid83ytoje94-"
    private const val CLUSTER_TO = "0123456789abcdefghijklmnopqrstuvwxyz-"
    private val mappingUrls = listOf(
        "http://redirector.googlevideo.com/report_mapping?di=no",
        "https://redirector.gvt1.com/report_mapping?di=no",
    )
    private val hostRegex = Regex("""(?:rr|r)\d+---sn-[a-z0-9-]+\.googlevideo\.com""")

    fun augmentSites(sites: List<String>, timeoutMs: Int = 3000): List<String> {
        val host = discover(timeoutMs) ?: return sites
        val probe = "$host/generate_204"
        return listOf(probe) + sites.filter { it != probe && !isCacheProbe(it) }
    }

    fun isCacheProbe(site: String): Boolean {
        val host = site.removePrefix("https://").removePrefix("http://").substringBefore('/').lowercase()
        return Regex("""(?:rr|r)\d+---sn-[a-z0-9-]+\.googlevideo\.com""").matches(host)
    }

    fun discover(timeoutMs: Int = 3000): String? {
        for (endpoint in mappingUrls) {
            try {
                val connection = URL(endpoint).openConnection() as HttpURLConnection
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("User-Agent", "Mozilla/5.0")
                val body = try {
                    if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                        connection.inputStream.readNBytes(4096).toString(Charsets.UTF_8)
                    } else ""
                } finally {
                    connection.disconnect()
                }
                parseReportMapping(body)?.let { return it }
            } catch (e: Exception) {
                Log.d(TAG, "GoogleVideo mapping unavailable at $endpoint: ${e.message}")
            }
        }
        return null
    }

    fun parseReportMapping(body: String): String? {
        val cluster = Regex("""=>\s*([a-z0-9-]+)""").find(body.lowercase())?.groupValues?.get(1) ?: return null
        return clusterToHost(cluster)
    }

    fun clusterToHost(cluster: String): String? {
        if (cluster.isEmpty() || cluster.any { it !in CLUSTER_FROM }) return null
        val suffix = cluster.map { char -> CLUSTER_TO[CLUSTER_FROM.indexOf(char)] }.joinToString("")
        return "rr1---sn-$suffix.googlevideo.com".takeIf { hostRegex.matches(it) }
    }
}
