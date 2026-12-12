package io.github.romanvht.byedpi.utility

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.telephony.TelephonyManager
import android.util.AtomicFile
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.google.gson.Gson
import io.github.romanvht.byedpi.strategy.DecisionKind
import io.github.romanvht.byedpi.strategy.ProfileBook
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import java.io.File
import java.security.MessageDigest

/** A network the user can be on. `key` identifies it, `label` is what we show. */
data class NetworkId(val key: String, val label: String)

enum class ApplyMode(val value: String) {
    Off("off"), Suggest("suggest"), Auto("auto");

    companion object {
        fun fromString(value: String) = entries.firstOrNull { it.value == value } ?: Off
    }
}

object NetworkProfileUtils {
    private const val TAG = "NetworkProfileUtils"
    private const val FILE = "network_profiles.json"
    private const val UNKNOWN_SSID = "<unknown ssid>"
    private val lock = Any()
    private val wifiSsids = mutableMapOf<String, String>()

    fun applyMode(context: Context): ApplyMode =
        ApplyMode.fromString(context.getPreferences().getStringNotNull("byedpi_network_apply", "suggest"))

    fun hasLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** Name typed by the user wins; otherwise the physical network we are connected to. */
    fun currentNetwork(context: Context): NetworkId {
        val manual = context.getPreferences().getStringNotNull("byedpi_network_name", "").trim()
        if (manual.isNotEmpty()) return NetworkId("manual:$manual", manual)

        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        // Prefer the network Android actually uses by default. Merely having Wi-Fi connected does
        // not mean traffic is going over Wi-Fi, especially when cellular data is still active.
        val activeNetwork = manager.activeNetwork
        val active = activeNetwork?.let { manager.getNetworkCapabilities(it) }
            ?.takeIf {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }
        @Suppress("DEPRECATION")
        val transports = if (active != null) {
            listOf(activeNetwork to active)
        } else {
            manager.allNetworks.mapNotNull { network ->
                manager.getNetworkCapabilities(network)
                    ?.takeIf {
                        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    }
                    ?.let { network to it }
            }
        }

        return when {
            transports.any { it.second.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } ->
                wifi(context, transports.first { it.second.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }.first)
            transports.any { it.second.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) } -> cellular(context)
            transports.any { it.second.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) } -> NetworkId("ethernet", "Ethernet")
            else -> NetworkId("other", "Other")
        }
    }

    @Suppress("DEPRECATION")
    private fun wifi(context: Context, network: Network?): NetworkId {
        val key = network?.toString()
        val fresh = if (hasLocationPermission(context)) {
            val manager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            manager.connectionInfo?.ssid?.trim('"')?.takeIf { it.isNotEmpty() && it != UNKNOWN_SSID }
        } else null

        val ssid = synchronized(lock) {
            val prefs = context.getPreferences()
            if (fresh != null && key != null) {
                wifiSsids[key] = fresh
                prefs.edit(commit = true) {
                    putString("byedpi_last_wifi_key", key)
                    putString("byedpi_last_wifi_ssid", fresh)
                }
            }
            fresh ?: key?.let {
                wifiSsids[it] ?: if (prefs.getStringNotNull("byedpi_last_wifi_key", "") == it) {
                    prefs.getStringNotNull("byedpi_last_wifi_ssid", "").ifEmpty { null }
                } else null
            }
        }
        return if (ssid != null) NetworkId("wifi:$ssid", ssid) else NetworkId("wifi", "Wi-Fi")
    }

    private fun cellular(context: Context): NetworkId {
        val manager = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val code = manager.networkOperator.orEmpty()
        val name = manager.networkOperatorName.orEmpty().ifEmpty { "Mobile" }
        return if (code.isNotEmpty()) NetworkId("cell:$code", name) else NetworkId("cell", name)
    }

    /** Stable fingerprint of the user-selected target lists; scores are not portable across corpus changes. */
    fun activeCorpusHash(context: Context): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DomainListUtils.getLists(context)
            .filter { it.isActive }
            .sortedBy { it.id }
            .forEach { list ->
                digest.update(list.id.toByteArray(Charsets.UTF_8))
                digest.update(0.toByte())
                list.domains.sorted().forEach { domain ->
                    digest.update(domain.toByteArray(Charsets.UTF_8))
                    digest.update(0.toByte())
                }
            }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun load(context: Context): ProfileBook = synchronized(lock) {
        val book = try {
            AtomicFile(File(context.filesDir, FILE)).openRead().bufferedReader().use {
                Gson().fromJson(it, ProfileBook::class.java) ?: ProfileBook()
            }
        } catch (_: Exception) {
            ProfileBook()
        }
        if (book.mergeGenericWifiIntoSingleSsid()) save(context, book)
        book
    }

    fun record(context: Context, network: NetworkId, command: String, score: Int, full: Boolean, latencyMs: Long = 0) = synchronized(lock) {
        val book = load(context)
        book.record(network.key, network.label, command, score, System.currentTimeMillis(), full, activeCorpusHash(context), latencyMs)
        save(context, book)
    }

    fun markDead(context: Context, network: NetworkId, sites: Collection<String>) = synchronized(lock) {
        val book = load(context)
        book.markDead(network.key, network.label, sites, System.currentTimeMillis())
        save(context, book)
    }

    private fun save(context: Context, book: ProfileBook) {
        val file = AtomicFile(File(context.filesDir, FILE))
        val output = file.startWrite()
        try {
            output.write(Gson().toJson(book).toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            Log.e(TAG, "Failed to save network profiles", e)
        }
    }

    /** What we know about the current network: its best command and whether that one is already in use. */
    data class NetworkBest(
        val network: NetworkId,
        val command: String?,
        val score: Int,
        val inUse: Boolean,
        val verified: Boolean,
        val currentCorpus: Boolean,
    )

    fun bestFor(context: Context): NetworkBest {
        val network = currentNetwork(context)
        val corpusHash = activeCorpusHash(context)
        val best = load(context).profiles[network.key]?.best(corpusHash)
        val inUse = best != null && best.key == context.getPreferences().getCmdArgs()
        return NetworkBest(
            network,
            best?.key,
            best?.value?.score ?: 0,
            inUse,
            best?.value?.full == true,
            best?.value?.corpusHash == corpusHash,
        )
    }

    /** Fully measured command for the current network, if it differs from the one in use. */
    fun pendingBest(context: Context): Pair<NetworkId, String>? {
        val best = bestFor(context)
        return if (best.command != null && best.verified && !best.inUse) best.network to best.command else null
    }

    fun apply(context: Context, command: String) {
        context.getPreferences().edit(commit = true) { putString("byedpi_cmd_args", command) }
    }

    /** Used before the service starts: in auto mode, switch to what worked best on this network. */
    fun applyIfAuto(context: Context) {
        if (applyMode(context) != ApplyMode.Auto) return
        pendingBest(context)?.let { (network, command) ->
            Log.i(TAG, "Applying best command for ${network.key}: $command")
            DecisionLogUtils.add(context, DecisionKind.Switch, "Auto-applying the verified strategy for ${network.label}", command)
            apply(context, command)
        }
    }

    /** Emits whenever a physical (non-VPN) network appears, changes or goes away. */
    fun networkChanges(context: Context): Flow<Unit> = callbackFlow {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(Unit) }
            override fun onLost(network: Network) { trySend(Unit) }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { trySend(Unit) }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        manager.registerNetworkCallback(request, callback)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }.conflate()
}
