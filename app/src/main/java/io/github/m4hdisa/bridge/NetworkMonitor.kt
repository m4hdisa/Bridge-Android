package io.github.m4hdisa.bridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import io.nekohasekai.libbox.InterfaceUpdateListener
import java.net.NetworkInterface

/**
 * A short code for the internet connection in use, so Bridge can remember what works on each: from
 * the kind of network, its router or the mobile operator. Only a hash is kept, never the network's
 * name, which Android would want the location permission for. Null when there is no network.
 */
object NetworkCode {
    fun of(context: Context): String? = runCatching {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        // Bridge is left out of its own VPN, so this is the real network, connected or not.
        val network = connectivity.activeNetwork ?: return null
        val caps = connectivity.getNetworkCapabilities(network) ?: return null
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            val operator = context.getSystemService(android.telephony.TelephonyManager::class.java)?.networkOperator
            return code("mobile|$operator")
        }
        val link = connectivity.getLinkProperties(network) ?: return null
        // IPv4 only: IPv6 addresses (and the DNS servers given with them) change on many lines every day or
        // so, which made the same Wi-Fi look like a new network each time and Auto forget what it learned there.
        val router = link.routes.filter { it.isDefaultRoute }.mapNotNull { (it.gateway as? java.net.Inet4Address)?.hostAddress }.sorted()
        val dns = link.dnsServers.filterIsInstance<java.net.Inet4Address>().map { it.hostAddress }.sorted()
        code("fixed|$router|$dns|${link.domains}")
    }.getOrNull()

    private fun code(id: String): String = java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
}

/**
 * Tells sing-box which real network (Wi-Fi or mobile data) is in use, so its own connections
 * leave through it and it reconnects when the phone switches. The VPN's own network doesn't
 * count: since Android 9 the plain default-network callback would report it, so newer
 * versions ask for the best network that isn't a VPN.
 */
class NetworkMonitor(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val thread = HandlerThread("network-monitor").apply { start() }
    private val handler = Handler(thread.looper)
    private var registered = false

    @Volatile
    var defaultNetwork: Network? = null
        private set

    @Volatile
    private var listener: InterfaceUpdateListener? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = update(network)

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (network == defaultNetwork) update(network)
        }

        override fun onLost(network: Network) {
            if (network == defaultNetwork) update(null)
        }
    }

    fun start() {
        defaultNetwork = connectivity.activeNetwork
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .build()
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> connectivity.registerBestMatchingNetworkCallback(request, callback, handler)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> connectivity.requestNetwork(request, callback, handler)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> connectivity.registerDefaultNetworkCallback(callback, handler)
            else -> connectivity.registerDefaultNetworkCallback(callback)
        }
        registered = true
    }

    fun stop() {
        if (registered) runCatching { connectivity.unregisterNetworkCallback(callback) }
        registered = false
        listener = null
        thread.quitSafely()
    }

    /**
     * sing-box asks for the network as it starts and dials right after, so the answer is given
     * at once; posting it for later left sing-box without a network for its first connections
     * ("missing default interface").
     */
    fun setListener(listener: InterfaceUpdateListener?) {
        this.listener = listener
        if (listener != null) report(defaultNetwork ?: connectivity.activeNetwork)
    }

    /**
     * When the phone last moved to another network (Wi-Fi to mobile data, another Wi-Fi), in
     * SystemClock.elapsedRealtime; 0 never. A tunnel that dies right after is the old network's.
     */
    @Volatile
    var movedAt = 0L
        private set

    private fun update(network: Network?) {
        // Losing the network is no move; the one that comes after it, or a straight switch, is.
        if (network != null && network != defaultNetwork) movedAt = android.os.SystemClock.elapsedRealtime()
        defaultNetwork = network
        report(network)
    }

    private fun report(network: Network?) {
        val listener = listener ?: return
        if (network == null) {
            listener.updateDefaultInterface("", -1, false, false)
            return
        }
        // A new network's details can take a moment to appear.
        repeat(10) {
            val name = connectivity.getLinkProperties(network)?.interfaceName
            val index = name?.let { n -> runCatching { NetworkInterface.getByName(n)?.index }.getOrNull() }
            if (name != null && index != null) {
                listener.updateDefaultInterface(name, index, false, false)
                return
            }
            Thread.sleep(100)
        }
    }
}
