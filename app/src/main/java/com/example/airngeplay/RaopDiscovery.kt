package com.example.airngeplay

import android.annotation.SuppressLint
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log

/** An AirPlay receiver found on the local network. */
data class RaopDevice(
    val name: String,
    val host: String,
    val port: Int,
)

/**
 * Browses the network for AirPlay receivers.
 *
 * AirPlay receivers advertise themselves as an `_raop._tcp` mDNS service whose name
 * looks like `08DF1F0752D0@SoundTouch 20`; the part after the `@` is the friendly
 * name shown to the user.
 */
class RaopDiscovery(
    context: Context,
    private val onFound: (RaopDevice) -> Unit,
    private val onLost: (RaopDevice) -> Unit,
) {
    private val nsdManager = context.getSystemService(NsdManager::class.java)
    private val resolved = mutableMapOf<String, RaopDevice>()

    // Before Android 14 NsdManager resolves one service at a time and fails the rest
    // with FAILURE_ALREADY_ACTIVE, so resolves are queued. Guarded by `this`.
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var started = false

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {
            Log.i(TAG, "Looking for $serviceType")
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            if (!serviceInfo.serviceType.contains(RAOP_SERVICE_TYPE)) return
            enqueueResolve(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            val key = serviceInfo.serviceName ?: return
            synchronized(this@RaopDiscovery) { resolved.remove(key) }?.let(onLost)
        }

        override fun onDiscoveryStopped(serviceType: String) = Unit

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "Could not start the discovery: $errorCode")
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "Could not stop the discovery: $errorCode")
        }
    }

    fun start() {
        if (started) return
        started = true
        nsdManager.discoverServices(RAOP_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
    }

    @Synchronized
    private fun enqueueResolve(serviceInfo: NsdServiceInfo) {
        pending.addLast(serviceInfo)
        if (!resolving) resolveNext()
    }

    @Synchronized
    private fun resolveNext() {
        val next = pending.removeFirstOrNull()
        resolving = next != null
        if (next != null) resolve(next)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun resolve(serviceInfo: NsdServiceInfo) {
        nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "Could not resolve ${serviceInfo.serviceName}: $errorCode")
                resolveNext()
            }

            @Suppress("DEPRECATION")
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val host = serviceInfo.host?.hostAddress
                if (host != null) {
                    val device = RaopDevice(displayName(serviceInfo), host, serviceInfo.port)
                    val key = serviceInfo.serviceName ?: host
                    val previous = synchronized(this@RaopDiscovery) { resolved.put(key, device) }
                    if (previous != device) {
                        previous?.let(onLost)
                        onFound(device)
                    }
                }
                resolveNext()
            }
        })
    }

    private fun displayName(serviceInfo: NsdServiceInfo): String {
        val serviceName = serviceInfo.serviceName ?: return "AirPlay speaker"
        return serviceName.substringAfter('@', serviceName)
    }

    companion object {
        private const val TAG = "AirNgePlay"
        private const val RAOP_SERVICE_TYPE = "_raop._tcp."
    }
}
