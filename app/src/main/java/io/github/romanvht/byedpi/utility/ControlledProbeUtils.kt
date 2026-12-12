package io.github.romanvht.byedpi.utility

object ControlledProbeUtils {
    private const val MIN_BYTES = 65536

    private data class ControlledProbe(
        val serviceHost: String,
        val controlHost: String,
        val connectIp: String,
        val path: String,
    ) {
        val url: String
            get() = "https://$serviceHost/$path#connect=$connectIp&min=$MIN_BYTES"
        val validationUrl: String
            get() = "https://$controlHost/$path#connect=$connectIp&min=$MIN_BYTES"
    }

    private val probes = listOf(
        ControlledProbe("www.youtube.com", "speedtest.hetzner.com", "5.78.7.195", "100MB.bin"),
        ControlledProbe("x.com", "speedtest.fra1.linode.com", "139.162.130.8", "100MB-frankfurt.bin"),
        ControlledProbe("discord.com", "proof.ovh.net", "141.95.207.211", "files/1Mb.dat"),
        ControlledProbe("web.telegram.org", "proof.ovh.net", "141.95.207.211", "files/1Mb.dat"),
        ControlledProbe("instagram.com", "speedtest.hetzner.com", "5.78.7.195", "100MB.bin"),
    )

    fun augmentSites(sites: List<String>): List<String> {
        val controlled = probes.filter { probe ->
            probe.url !in sites && sites.any { site ->
                val host = site.removePrefix("https://").removePrefix("http://").substringBefore('/').lowercase()
                probe.serviceHost.removePrefix("www.") in host || host in probe.serviceHost
            }
        }.flatMap { listOf(it.url, it.validationUrl) }.distinct()
        return controlled + sites
    }

    fun removeInvalid(sites: List<String>, open: Set<String>): List<String> =
        sites.filter { site ->
            val probe = probes.firstOrNull { it.url == site || it.validationUrl == site }
            probe == null || probe.validationUrl in open
        }

    fun validationSummary(open: Set<String>, diagnostics: Map<String, String> = emptyMap()): String =
        probes.map { probe ->
            val endpoint = if (probe.validationUrl in open) "reachable" else "unreachable"
            val reason = diagnostics[probe.validationUrl]?.let { " ($it)" }.orEmpty()
            val service = if (probe.url in open) ", service probe already open" else ""
            "${probe.serviceHost}: $endpoint$reason$service"
        }.joinToString("\n")
}
