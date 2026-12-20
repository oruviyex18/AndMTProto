package io.github.oruviyex18.andmtproto

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TelephonyNetworkSpecifier
import android.os.Build
import android.telephony.TelephonyManager
import androidx.core.content.edit
import org.json.JSONObject
import java.net.Inet4Address
import java.security.MessageDigest

/**
 * The way to the CF proxy that "Choose automatically" last found working on a
 * network: [transport], and with the bypass the TLS strategy its check picked
 * ([strategy], "" if none), found at [atMillis] (System.currentTimeMillis).
 * [rootStrategy]: with the root mode module, the number of its strategy that got
 * plain TLS through there, or null.
 */
internal data class RememberedWay(
    val transport: CfTransport,
    val strategy: String,
    val atMillis: Long,
    val rootStrategy: Int? = null,
)

/**
 * What worked on each network, kept across restarts and reboots (Mirrly-TG-Proxy
 * does the same). Every start, network change and watchdog restart used to begin
 * with the way that worked on the previous network and switch only once the check
 * had run, 10-70 s later, with a second restart; on a network it has seen,
 * ProxyService now starts with the way that worked there, and the check that
 * follows only confirms it. Networks are told apart by [networkKey], which is
 * stored only as a hash. At most [MAX_NETWORKS], each for [KEEP_MS].
 */
internal class NetworkMemory(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("cf_networks", Context.MODE_PRIVATE)

    /** The way remembered for [key] at [now], if it isn't older than [KEEP_MS]. */
    fun get(key: String, now: Long): RememberedWay? = rememberedFrom(prefs.getString(key, null), now)

    fun put(key: String, way: RememberedWay) {
        val ats = prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to rememberedAt(it) } }.toMap()
        val drop = keysToDrop(ats, key, MAX_NETWORKS)
        prefs.edit {
            drop.forEach { remove(it) }
            putString(key, rememberedJson(way))
        }
    }

    fun forget(key: String) = prefs.edit { remove(key) }

    companion object {
        const val MAX_NETWORKS = 30
        const val KEEP_MS = 30L * 24 * 60 * 60_000
    }
}

/** A stored [RememberedWay], or null if it is unreadable or not from the last [NetworkMemory.KEEP_MS] before [now]. */
internal fun rememberedFrom(text: String?, now: Long): RememberedWay? {
    val o = text?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
    val way = runCatching { CfTransport.valueOf(o.getString("t")) }.getOrNull() ?: return null
    val at = o.optLong("at")
    if (now - at !in 0 until NetworkMemory.KEEP_MS) return null
    val root = if (o.has("r")) o.optInt("r", -1).takeIf { it >= 0 } else null
    return RememberedWay(way, o.optString("s"), at, root)
}

internal fun rememberedJson(way: RememberedWay): String =
    JSONObject().put("t", way.transport.name).put("s", way.strategy).put("at", way.atMillis)
        .apply { way.rootStrategy?.let { put("r", it) } }.toString()

/**
 * The root mode module's strategy to try next where plain TLS doesn't get through:
 * the first of [count] not in [tried] (which holds the one in use too), or null
 * when every one was tried on this network.
 */
internal fun nextRootStrategy(count: Int, tried: Set<Int>): Int? = (0 until count).firstOrNull { it !in tried }

private fun rememberedAt(text: String): Long = runCatching { JSONObject(text).optLong("at") }.getOrDefault(0L)

/**
 * The networks to forget so that, with [key] written, at most [max] stay: the
 * oldest others ([ats]: when each was found working).
 */
internal fun keysToDrop(ats: Map<String, Long>, key: String, max: Int): List<String> =
    ats.filterKeys { it != key }.entries.sortedByDescending { it.value }.drop(max - 1).map { it.key }

/**
 * The way to start with on a network: [remembered], unless "Choose automatically"
 * is off or the CF proxy is ([settings]), the way was set aside there
 * ([stalled]), or it is the app's own bypass while the root mode module runs
 * ([rootMode]: they clash). Null: start with the way in [settings].
 */
internal fun startWay(
    remembered: RememberedWay?,
    settings: ProxySettings,
    stalled: Set<CfTransport>,
    rootMode: Boolean,
): RememberedWay? {
    if (remembered == null || !settings.cfproxy || !settings.cfAuto) return null
    if (remembered.transport in stalled) return null
    if (rootMode && remembered.transport == CfTransport.BYPASS) return null
    // Plain TLS that got through only because of the root mode module, which is gone.
    if (!rootMode && remembered.rootStrategy != null) return null
    return remembered
}

/**
 * A key for [network] that stays the same when the phone comes back to it, or
 * null if there's too little to tell it apart. Mobile data: the carrier's network
 * code (MCC+MNC) and roaming. Wi-Fi and the rest: the local subnet, the default
 * gateway, the DNS servers and the search domain, since the Wi-Fi name needs the location
 * permission. Only a hash of it is kept, and it never goes to the log.
 */
internal fun Context.networkKey(network: Network?): String? {
    val connectivity = getSystemService(ConnectivityManager::class.java)
    val caps = network?.let { connectivity.getNetworkCapabilities(it) } ?: return null
    val kinds = listOf(
        NetworkCapabilities.TRANSPORT_VPN to "vpn",
        NetworkCapabilities.TRANSPORT_WIFI to "wifi",
        NetworkCapabilities.TRANSPORT_CELLULAR to "cell",
        NetworkCapabilities.TRANSPORT_ETHERNET to "eth",
    ).filter { (transport, _) -> caps.hasTransport(transport) }.map { it.second }
    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
        val operator = mobileOperatorCode(caps) ?: return null
        val roaming = Build.VERSION.SDK_INT >= 28 &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
        return networkKeyOf(kinds, listOf(operator, if (roaming) "roaming" else "home"))
    }
    val link = connectivity.getLinkProperties(network) ?: return null
    val subnets = link.linkAddresses.mapNotNull { la ->
        (la.address as? Inet4Address)?.let { a ->
            if (isPrivateIpv4(a.address)) "${ipv4Network(a.address, la.prefixLength)}/${la.prefixLength}" else "public"
        }
    }.sorted()
    val gateways = link.routes.filter { it.isDefaultRoute }.mapNotNull { (it.gateway as? Inet4Address)?.hostAddress }.sorted()
    // IPv4 only: an IPv6 address changes whenever the ISP hands out a new prefix.
    val dns = link.dnsServers.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }.sorted()
    if (subnets.isEmpty() && gateways.isEmpty() && dns.isEmpty()) return null
    // Routers with factory settings share subnet, gateway and DNS across ISPs; the
    // search domain they hand out often names the ISP or the router.
    val domains = link.domains?.lowercase().orEmpty()
    return networkKeyOf(kinds, subnets + "|" + gateways + "|" + dns + "|" + domains)
}

/** A short hash of [kinds] and [parts]: the key [networkKey] stores. */
internal fun networkKeyOf(kinds: List<String>, parts: List<String>): String {
    val text = (kinds + "#" + parts).joinToString("\n")
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    return digest.take(12).joinToString("") { "%02x".format(it) }
}

/** MCC+MNC of the network a mobile connection runs on ("25099"), or null if unknown. */
private fun Context.mobileOperatorCode(caps: NetworkCapabilities): String? = try {
    var telephony = getSystemService(TelephonyManager::class.java)
    if (Build.VERSION.SDK_INT >= 30) {
        // Dual SIM: the SIM this network belongs to, not the default one.
        val subId = (caps.networkSpecifier as? TelephonyNetworkSpecifier)?.subscriptionId
        if (subId != null) telephony = telephony.createForSubscriptionId(subId)
    }
    telephony.networkOperator.orEmpty().ifEmpty { telephony.simOperator.orEmpty() }.ifEmpty { null }
} catch (e: RuntimeException) {
    null // e.g. no telephony on this device
}
