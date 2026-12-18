package com.localconnect

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.Inet4Address
import java.util.ArrayDeque

/**
 * Android NSD (mDNS/DNS-SD) wrapper: the Host advertises "_localconnect._tcp", the Client browses.
 * Each start/stop is idempotent so callers can't leak listeners.
 */
class NsdHelper(
    ctx: Context,
    private val onFound: (name: String, ip: String, port: Int, room: String) -> Unit,
    private val onLost: (name: String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val nsd = ctx.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val multicast = MulticastLockHolder(ctx)

    private var regListener: NsdManager.RegistrationListener? = null
    private var discListener: NsdManager.DiscoveryListener? = null

    // Pre-API-34 NSD can resolve only one service at a time.
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private val lock = Any()

    // ---- advertise (host) ----
    fun register(roomId: String, port: Int) = synchronized(lock) {
        unregisterLocked()
        multicast.acquire()
        val info = NsdServiceInfo().apply {
            serviceName = "LocalConnect-$roomId"
            serviceType = Proto.SERVICE_TYPE
            setPort(port)
            setAttribute("room", roomId)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) = onError("NSD registration failed ($code)")
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        regListener = l
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            regListener = null
            onError("NSD registration failed: ${e.message}")
        }
    }

    fun unregister() = synchronized(lock) {
        unregisterLocked()
        if (discListener == null) multicast.release()
    }

    private fun unregisterLocked() {
        regListener?.let {
            try { nsd.unregisterService(it) } catch (_: Exception) {}
        }
        regListener = null
    }

    // ---- browse (client) ----
    fun startDiscovery(): Unit = synchronized(lock) {
        if (discListener != null) return
        multicast.acquire()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, code: Int) {
                onError("Host discovery failed ($code). Enter the IP manually.")
                synchronized(lock) { discListener = null }
            }
            override fun onStopDiscoveryFailed(t: String, code: Int) {}
            override fun onServiceFound(s: NsdServiceInfo) = enqueueResolve(s)
            override fun onServiceLost(s: NsdServiceInfo) = onLost(s.serviceName)
        }
        discListener = l
        try {
            nsd.discoverServices(Proto.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            discListener = null
            onError("Host discovery failed: ${e.message}")
        }
    }

    fun stopDiscovery() = synchronized(lock) {
        discListener?.let {
            try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {}
        }
        discListener = null
        resolveQueue.clear()
        if (regListener == null) multicast.release()
    }

    fun shutdown() {
        stopDiscovery()
        unregister()
    }

    private fun enqueueResolve(s: NsdServiceInfo) = synchronized(lock) {
        resolveQueue.add(s)
        pump()
    }

    private fun pump() {
        if (resolving) return
        val next = resolveQueue.poll() ?: return
        resolving = true
        @Suppress("DEPRECATION")
        try {
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) = done()
                override fun onServiceResolved(i: NsdServiceInfo) {
                    val host = if (Build.VERSION.SDK_INT < 34) i.host else i.hostAddresses.firstOrNull { it is Inet4Address }
                    val ip = (host as? Inet4Address)?.hostAddress
                    if (ip != null) {
                        val room = i.attributes["room"]?.toString(Charsets.UTF_8) ?: i.serviceName.removePrefix("LocalConnect-")
                        onFound(i.serviceName, ip, i.port, room)
                    }
                    done()
                }

                private fun done() = synchronized(lock) {
                    resolving = false
                    pump()
                }
            })
        } catch (_: Exception) {
            resolving = false
        }
    }
}
