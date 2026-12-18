package com.localconnect

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {
    /**
     * Private IPv4 addresses of every up, non-loopback interface. Enumerating interfaces (rather than
     * asking ConnectivityManager for the default network) also finds the Wi-Fi hotspot AP interface
     * (ap0 / swlan0 / wlan1), which is not a "Network" for the device that hosts the hotspot.
     */
    fun localIpv4Addresses(): List<String> {
        val out = ArrayList<Pair<Int, String>>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (nif in ifaces) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                // wlan0/eth first; hotspot interfaces next; mobile data (rmnet/ccmni) is never a LAN.
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("v4-") ||
                    name.startsWith("tun") || name.startsWith("dummy")
                ) continue
                val rank = when {
                    name.startsWith("wlan0") || name.startsWith("eth") -> 0
                    name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("wlan") -> 1
                    else -> 2
                }
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && addr.isSiteLocalAddress) {
                        out += rank to addr.hostAddress!!
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out.sortedBy { it.first }.map { it.second }.distinct()
    }

    fun networkType(ctx: Context): String {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return if (localIpv4Addresses().isEmpty()) "none" else "other"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                // Cellular default network is fine if the device is hosting a hotspot (has a LAN address).
                if (localIpv4Addresses().isEmpty()) "cellular" else "other"
            else -> "other"
        }
    }
}

/**
 * Watches for LAN reachability changes. ConnectivityManager callbacks give fast notification on
 * Wi-Fi changes; a slow poll catches hotspot (AP interface) changes, which raise no callback.
 */
class NetworkMonitor(
    private val ctx: Context,
    private val onChange: (connected: Boolean, type: String, addresses: List<String>) -> Unit,
) {
    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val main = Handler(Looper.getMainLooper())
    private var last: Triple<Boolean, String, List<String>>? = null
    private var started = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = check()
        override fun onLost(network: Network) = check()
        override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) = check()
    }

    private val poll = object : Runnable {
        override fun run() {
            check()
            if (started) main.postDelayed(this, 3000)
        }
    }

    fun start() {
        if (started) return
        started = true
        try {
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
        } catch (_: Exception) {
        }
        main.post(poll)
    }

    fun stop() {
        if (!started) return
        started = false
        main.removeCallbacks(poll)
        try {
            cm.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        last = null
    }

    fun current(): Triple<Boolean, String, List<String>> {
        val addrs = NetworkUtils.localIpv4Addresses()
        return Triple(addrs.isNotEmpty(), if (addrs.isEmpty()) "none" else NetworkUtils.networkType(ctx), addrs)
    }

    private fun check() {
        val now = current()
        if (now != last) {
            last = now
            onChange(now.first, now.second, now.third)
        }
    }
}

/** Multicast must be allowed on Wi-Fi for mDNS (NSD) on many devices. */
class MulticastLockHolder(ctx: Context) {
    private val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var lock: WifiManager.MulticastLock? = null

    @Synchronized
    fun acquire() {
        if (lock?.isHeld == true) return
        lock = wifi.createMulticastLock("localconnect-nsd").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    @Synchronized
    fun release() {
        lock?.let { if (it.isHeld) it.release() }
        lock = null
    }
}
