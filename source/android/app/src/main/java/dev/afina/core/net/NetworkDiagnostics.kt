package dev.afina.core.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL

/**
 * Read-only network diagnostics for the standalone server. It deliberately
 * reports only addresses, transports and latency; it never returns a token,
 * API key or request body.
 */
object NetworkDiagnostics {
    fun snapshot(context: Context): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val active = cm?.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val lp = active?.let { cm.getLinkProperties(it) }
        val transports = buildList {
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("wifi")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("cellular")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("vpn")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ethernet")
        }
        out["transport"] = transports.joinToString("+").ifBlank { "none" }
        out["validated"] = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        out["internet"] = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        out["interface"] = lp?.interfaceName ?: ""
        out["dnsServers"] = lp?.dnsServers?.joinToString(", ") { it.hostAddress ?: it.toString() }.orEmpty()
        out["privateDnsMode"] = Settings.Global.getString(
            context.contentResolver, "private_dns_mode",
        )?.ifBlank { "default" } ?: "default"
        out["privateDnsSpecifier"] = Settings.Global.getString(
            context.contentResolver, "private_dns_specifier",
        ).orEmpty()
        out["privateDnsActive"] = runCatching { lp?.isPrivateDnsActive == true }.getOrDefault(false)
        out["privateDnsServer"] = runCatching { lp?.privateDnsServerName.orEmpty() }.getOrDefault("")
        out["httpProxy"] = Settings.Global.getString(
            context.contentResolver, "http_proxy",
        ).orEmpty().ifBlank { "off" }

        val vpn = cm?.allNetworks.orEmpty().mapNotNull { n ->
            val c = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
            if (!c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            val p = cm.getLinkProperties(n) ?: return@mapNotNull null
            "${p.interfaceName ?: "vpn"}: " +
                p.dnsServers.joinToString(",") { it.hostAddress ?: it.toString() }
        }
        out["vpnActive"] = vpn.isNotEmpty()
        out["vpnNetworks"] = vpn.joinToString("; ")

        val wifi = cm?.allNetworks.orEmpty().firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        out["wifiIp"] = wifi?.let { cm.getLinkProperties(it)?.linkAddresses?.joinToString(", ") { a -> a.address.hostAddress ?: a.toString() } }.orEmpty()
        return out
    }

    /** Blocking probe; call from Dispatchers.IO only. */
    fun probe(): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        var t = System.nanoTime()
        out["dnsProbeOk"] = try {
            val addresses = InetAddress.getAllByName("opencode.ai")
            out["dnsProbeAddresses"] = addresses.take(4).joinToString(", ") { it.hostAddress ?: it.toString() }
            addresses.isNotEmpty()
        } catch (e: Throwable) {
            out["dnsProbeError"] = (e.message ?: e.javaClass.simpleName).take(160)
            false
        }
        out["dnsProbeMs"] = (System.nanoTime() - t) / 1_000_000

        t = System.nanoTime()
        out["httpsProbeOk"] = try {
            val conn = (URL("https://opencode.ai").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Range", "bytes=0-0")
                setRequestProperty("User-Agent", "Fold5Companion/2.4.2 network-check")
            }
            try {
                out["httpsStatus"] = conn.responseCode
                conn.inputStream.use { it.read() }
                conn.responseCode in 200..399
            } finally {
                conn.disconnect()
            }
        } catch (e: Throwable) {
            out["httpsProbeError"] = (e.message ?: e.javaClass.simpleName).take(160)
            false
        }
        out["httpsProbeMs"] = (System.nanoTime() - t) / 1_000_000

        t = System.nanoTime()
        out["searchProbeOk"] = try {
            val conn = (URL("https://lite.duckduckgo.com/lite/?q=network%20check").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("User-Agent", "Fold5Companion/2.4.2 network-check")
            }
            try {
                out["searchProbeStatus"] = conn.responseCode
                conn.inputStream.use { it.read() }
                conn.responseCode in 200..399
            } finally {
                conn.disconnect()
            }
        } catch (e: Throwable) {
            out["searchProbeError"] = (e.message ?: e.javaClass.simpleName).take(160)
            false
        }
        out["searchProbeMs"] = (System.nanoTime() - t) / 1_000_000
        return out
    }
}
