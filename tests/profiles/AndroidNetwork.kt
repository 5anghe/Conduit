package android.net

import java.net.URI
import java.net.URL

class Uri private constructor(val value: String) {
    val scheme: String? get() = URI(value).scheme

    companion object {
        fun parse(value: String) = Uri(value)
    }
}

@Suppress("UNUSED_PARAMETER")
class ConnectivityManager {
    val activeNetwork: Network? = null
    val allNetworks: Array<Network> = emptyArray()
    fun getNetworkCapabilities(network: Network): NetworkCapabilities? = null
}

class Network {
    fun openConnection(url: URL) = url.openConnection()
}

@Suppress("UNUSED_PARAMETER")
class NetworkCapabilities {
    fun hasCapability(value: Int) = false
    fun hasTransport(value: Int) = false

    companion object {
        const val TRANSPORT_VPN = 4
        const val NET_CAPABILITY_INTERNET = 12
        const val NET_CAPABILITY_NOT_VPN = 15
    }
}
