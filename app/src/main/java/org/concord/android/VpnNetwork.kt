package org.concord.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.net.Inet6Address
import java.net.NetworkInterface

internal class VpnNetwork(
    context: Context,
    handler: Handler,
    private val onChange: () -> Unit,
) : Closeable {
    data class State(val network: Network?, val name: String?, val dns: List<String>) {
        fun params(previous: State?) = JSONObject()
            .put("dnsServers", JSONArray(dns))
            .put("interfaceChanged", previous != null && (previous.network != network || previous.name != name))
    }

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var selected: Network? = null
    private var closed = false
    @Volatile var state: State? = null
        private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            selected = network
        }

        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
            if (network == selected) publish(network, link)
        }

        override fun onLost(network: Network) {
            if (network == selected) {
                selected = null
                publish(null, null)
            }
        }
    }

    init {
        val current = connectivity.activeNetwork
        if (current != null && connectivity.getNetworkCapabilities(current)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true) {
            publish(current, connectivity.getLinkProperties(current))
        }
        // The UID's default network can be the VPN and include its synthetic DNS addresses.
        connectivity.requestNetwork(NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build(), callback, handler)
    }

    private fun publish(network: Network?, link: LinkProperties?) {
        if (closed) return
        val dns = link?.dnsServers.orEmpty().mapNotNull { ip ->
            val host = ip.hostAddress?.substringBefore('%') ?: return@mapNotNull null
            if (ip is Inet6Address) {
                val scope = ip.scopeId.takeIf { it != 0 } ?: if (ip.isLinkLocalAddress) {
                    runCatching { NetworkInterface.getByName(link?.interfaceName)?.index }.getOrNull()
                } else null
                if (scope != null) "[$host%$scope]:53" else "[$host]:53"
            } else "$host:53"
        }.distinct()
        val next = State(network, link?.interfaceName, dns)
        if (state != next) {
            state = next
            onChange()
        }
    }

    override fun close() {
        closed = true
        connectivity.unregisterNetworkCallback(callback)
    }
}
