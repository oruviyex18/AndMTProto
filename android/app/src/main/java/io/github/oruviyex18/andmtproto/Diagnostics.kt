package io.github.oruviyex18.andmtproto

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import io.github.oruviyex18.andmtproto.ui.proxyNotificationShown
import java.net.Inet4Address
import java.net.Inet6Address

/*
 * Lines for the log at every core start, so a log a user sends says what it ran
 * on. Nothing here identifies the user: no Wi-Fi name (Android hides it without
 * the location permission anyway), no domains, no secrets, no DNS server name.
 */

/** "App 1.11.4-android.7 (17); Xiaomi M2101K6G, Android 13 (SDK 33), build V14.0.6.0.TKFMIXM; …" */
internal fun Context.deviceSummary(): String {
    val power = getSystemService(PowerManager::class.java)
    val unrestricted = power?.isIgnoringBatteryOptimizations(packageName) == true
    // As the setup checklist reads it: the app's notifications, and the proxy's channel.
    val notifications = when {
        !NotificationManagerCompat.from(this).areNotificationsEnabled() -> "off"
        !proxyNotificationShown() -> "on, but the proxy's notification off"
        else -> "on"
    }
    return "App ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}); " +
        "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), " +
        "build ${buildText(Build.VERSION.INCREMENTAL)}; battery optimisation ${if (unrestricted) "off" else "on"}, " +
        "notifications $notifications"
}

/**
 * "V14.0.6.0.TKFRUXM" -> "V14.0.6.0 (TKFRUXM)": the log hides anything that looks
 * like a domain (DomainCensorFilter), and a build ending in letters does.
 */
internal fun buildText(incremental: String): String =
    incremental.replace(Regex("""\.([A-Za-z][A-Za-z0-9]*)$"""), " ($1)").replace(Regex("""\.(?=[A-Za-z])"""), " ")

/** The settings that change how traffic goes, without domains or secrets. */
internal fun settingsSummary(s: ProxySettings): String {
    val now = when (s.cfTransport) {
        CfTransport.BYPASS -> "TLS with the bypass (${s.tlsStrategy})"
        CfTransport.TLS -> "plain TLS"
        CfTransport.PLAIN -> "no TLS"
    }
    val cf = when {
        !s.cfproxy -> "off"
        s.cfAuto -> "auto (now $now)"
        else -> "$now, set by the user"
    }
    fun count(enabled: Boolean, list: String): String {
        val n = list.split(',', '\n', ' ').count { it.isNotBlank() }
        return if (enabled && n > 0) "$n" else "off"
    }
    return "Settings: CF proxy $cf; own CF domains ${count(s.cfUserDomainEnabled, s.cfUserDomains)}, " +
        "CF Worker ${count(s.cfWorkerEnabled, s.cfWorkerDomains)}, " +
        "Fake TLS ${if (s.fakeTlsDomain.isBlank()) "off" else "on"}, " +
        "DC routes ${s.dcIp.size}, pool ${s.poolSize}, buffer ${s.bufKb} KB" +
        (if (s.h2) "" else ", no H2 for media") +
        (if (s.cfDoh) ", DNS over HTTPS" else "") + (if (s.cfIp.isNotBlank()) ", own Cloudflare IP" else "") +
        (if (s.forceTestDc) ", test DCs" else "") + (if (s.verbose) ", verbose" else "")
}

/**
 * "validated, Wi-Fi 5 GHz -54 dBm, IPv4 192.168.50.0/24, IPv6 yes, Private DNS off,
 * MTU 1500": what tells one network from another and what often breaks connections.
 */
internal fun Context.networkDetails(network: Network?): String {
    val connectivity = getSystemService(ConnectivityManager::class.java)
    val caps = network?.let { connectivity.getNetworkCapabilities(it) } ?: return "Network details: none"
    val link = connectivity.getLinkProperties(network)
    val parts = mutableListOf<String>()
    parts += if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "validated" else "not validated"
    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) parts += "metered"
    if (Build.VERSION.SDK_INT >= 29) {
        (caps.transportInfo as? WifiInfo)?.let { wifi ->
            val band = when (wifi.frequency) {
                in 2400..2500 -> "2.4 GHz"
                in 4900..5900 -> "5 GHz"
                in 5925..7125 -> "6 GHz"
                else -> null
            }
            parts += listOfNotNull("Wi-Fi", band, wifi.rssi.takeIf { it in -126..0 }?.let { "$it dBm" })
                .joinToString(" ")
        }
    }
    link?.linkAddresses.orEmpty().forEach { la ->
        val a = la.address
        if (a is Inet4Address) {
            // A public address would identify the user: only private ranges are shown.
            parts += if (isPrivateIpv4(a.address)) {
                "IPv4 ${ipv4Network(a.address, la.prefixLength)}/${la.prefixLength}"
            } else {
                "IPv4 public"
            }
        }
    }
    val ipv6 = link?.linkAddresses.orEmpty().any {
        val a = it.address
        a is Inet6Address && !a.isLinkLocalAddress && !a.isSiteLocalAddress && !a.isLoopbackAddress
    }
    parts += "IPv6 ${if (ipv6) "yes" else "no"}"
    if (Build.VERSION.SDK_INT >= 28 && link != null) {
        parts += "Private DNS " + when {
            link.privateDnsServerName != null -> "strict"
            link.isPrivateDnsActive -> "automatic"
            else -> "off"
        }
    }
    if (Build.VERSION.SDK_INT >= 29 && (link?.mtu ?: 0) > 0) parts += "MTU ${link?.mtu}"
    return "Network details: " + parts.joinToString(", ")
}

/** 10/8, 172.16/12, 192.168/16, and the carriers' shared 100.64/10. */
internal fun isPrivateIpv4(a: ByteArray): Boolean {
    val b0 = a[0].toInt() and 0xFF
    val b1 = a[1].toInt() and 0xFF
    return b0 == 10 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168) || (b0 == 100 && b1 in 64..127)
}

/** The network part of an IPv4 address: 192.168.50.17/24 -> "192.168.50.0". */
internal fun ipv4Network(address: ByteArray, prefix: Int): String {
    val bits = address.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
    val mask = if (prefix <= 0) 0L else (0xFFFFFFFFL shl (32 - prefix.coerceAtMost(32))) and 0xFFFFFFFFL
    val net = bits and mask
    return (3 downTo 0).joinToString(".") { ((net shr (it * 8)) and 0xFF).toString() }
}

/** The report's names for the ways in [DcStatus.way] and [ProxyStatus.speeds]. */
private val wayNames = mapOf("ws" to "WebSocket", "cf" to "CF proxy", "worker" to "own CF Worker", "tcp" to "TCP")

/** "WebSocket 2.1 MB/s, CF proxy 640 KB/s": [ProxyStatus.speeds] for the report; "none" when empty. */
internal fun speedSummary(speeds: Map<String, Long>): String =
    if (speeds.isEmpty()) "none"
    else speeds.entries.sortedByDescending { it.value }.joinToString(", ") { (way, v) ->
        val name = wayNames[way] ?: way
        if (v >= 1_000_000) "$name %.1f MB/s".format(java.util.Locale.ROOT, v / 1e6) else "$name ${maxOf(1, v / 1000)} KB/s"
    }

/** "DC2 WebSocket (12), DC5 fails (3)": [ProxyStatus.dcs] for the report; "none used" when empty. */
internal fun dcSummary(dcs: Map<Int, DcStatus>): String {
    if (dcs.isEmpty()) return "none used"
    return dcs.entries.joinToString(", ") { (dc, s) ->
        val way = s.way?.let { wayNames[it] ?: it } ?: "fails"
        // ok: data came back (once a minute at most per connection); failed: connections.
        "DC$dc $way (data back ${s.ok}×, failed connections: ${s.failed})"
    }
}

/** "2026-11-14 12:34:56  WARNING ..." → a warning or an error line of the log. */
private val WARNING_LINE = Regex("""^(?:\d{4}-\d\d-\d\d )?\d\d:\d\d:\d\d\s+(WARNING|ERROR)\b""")

/**
 * A plain-text report to attach to an issue: what ran where, how the proxy and
 * the CF connection are doing, why the proxy last stopped, and the latest warnings.
 * Like the log lines above, nothing in it identifies the user: no secret, no
 * domains, no Wi-Fi name, no public IP (the log already has those censored).
 */
internal fun Context.diagnosticReport(): String {
    val settings = SettingsStore(this).load()
    val status = ProxyCore.state.value
    val network = getSystemService(ConnectivityManager::class.java)?.activeNetwork
    val check = ProxyCore.cfCheck.value
    val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT)
    fun at(millis: Long) = time.format(java.util.Date(millis))
    return buildString {
        appendLine("AndMTProto report, ${at(System.currentTimeMillis())}")
        appendLine(deviceSummary())
        appendLine(settingsSummary(settings))
        appendLine(
            RootModule.active(this@diagnosticReport)
                ?.let { "Root mode module ${it.version}: active, nfqws ${it.strategy}" }
                ?: "Root mode module: not active"
        )
        appendLine("Network: ${describeNetwork(network)}; ${networkDetails(network)}")
        appendLine(
            "Proxy: " + (if (status.running) "running${if (status.listening) "" else ", not listening yet"}, core ${status.coreVersion}" else "stopped") +
                (status.error?.let { ", error ${it.code}" } ?: "") +
                "; the user wants it ${if (ProxyWatch.wanted(this@diagnosticReport)) "on" else "off"}"
        )
        appendLine(
            "Connections: ${status.total} since start, ${status.lastHour} in the last hour, ${status.active} active; " +
                "WebSocket ${status.ws}, Cloudflare ${status.cf}, used by Telegram ${status.routed}, " +
                "wrong key ${status.badRecent}; down ${status.bytesDown} B, up ${status.bytesUp} B"
        )
        appendLine(
            "CF proxy: ${status.cfOk} opened, ${status.cfFailed} failed; last 2 minutes ${status.cfRecent}; " +
                "own Workers ${status.workerTrouble ?: "fine or not used"}"
        )
        appendLine(
            "CF H2 media: ${status.h2Requests} requests, ${status.h2Failed} failed " +
                "(core errors ${status.h2Errors}), ${status.h2Rotations} connections renewed early" +
                (if (settings.h2 && ProxyService.h2OffOn(network)) "; off on this network for now (kept failing)" else "")
        )
        appendLine("Data centers, last 10 minutes: ${dcSummary(status.dcs)}")
        appendLine("Fastest downloads, last 10 minutes: ${speedSummary(status.speeds)}")
        check?.let {
            appendLine(
                "CF check: ${it.networkLabel} at ${at(it.atMillis)}: ${it.chosen ?: "nothing works"}" +
                    (if (it.cutOff) ", cut off after about 16 KB" else "") + (if (it.failed) ", the check failed" else "")
            )
        }
        ProxyWatch.lastStop(this@diagnosticReport)?.let {
            appendLine("Last stop while on: ${it.kind.name.lowercase()} at ${at(it.atMillis)} (${it.detail})")
        }
        val exits = ProxyWatch.recentExits(this@diagnosticReport)
        if (exits.isNotEmpty()) {
            appendLine("Recent ends of the app's process:")
            exits.forEach { appendLine("  $it") }
        }
        val warnings = ProxyCore.readLogTail(this@diagnosticReport, maxLines = 3000).lines()
            .filter { WARNING_LINE.containsMatchIn(it) }.takeLast(40)
        appendLine()
        appendLine("Latest warnings and errors in the log (${warnings.size}):")
        warnings.forEach { appendLine(it) }
    }
}
