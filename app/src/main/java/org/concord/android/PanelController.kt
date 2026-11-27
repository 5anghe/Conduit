package org.concord.android

import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import java.net.URI

internal class PanelController private constructor(
    private val addresses: List<InetAddress>,
    private val port: Int,
    private val secured: Boolean,
) {
    fun isListening(): Boolean = addresses.any { address ->
        runCatching { isListening(address) }.getOrDefault(false)
    }

    private fun isListening(address: InetAddress): Boolean {
        if (!address.isLoopbackAddress && NetworkInterface.getByInetAddress(address) == null) return false
        val ip = address.hostAddress ?: return false
        val host = if (':' in ip) "[$ip]" else ip
        return Socket(Proxy.NO_PROXY).use { socket ->
            socket.soTimeout = PROBE_TIMEOUT_MS
            socket.connect(InetSocketAddress(address, port), PROBE_TIMEOUT_MS)
            // A port collision must never send the profile's credential to the process that owns that port.
            socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.US_ASCII))
            val input = PanelHttpInput(socket.getInputStream().buffered(), PROBE_TIMEOUT_MS)
            val status = if (secured) "401" else "200"
            if (!input.line().startsWith("HTTP/1.1 $status ")) return false
            val headers = input.headers()
            if (headers["content-type"]?.substringBefore(';') != "application/json") return false
            val length = headers["content-length"]?.toIntOrNull()?.takeIf { it in 1..1024 } ?: return false
            val body = JSONObject(String(input.body(length), Charsets.UTF_8))
            if (secured) body.optString("message") == "Unauthorized" else body.optString("hello") == "concord"
        }
    }

    companion object {
        private const val PROBE_TIMEOUT_MS = 250
        private val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private val ipv6Loopback = InetAddress.getByAddress(ByteArray(16).apply { this[15] = 1 })

        fun from(value: String, hasSecret: Boolean): PanelController? {
            val authority = if (value.startsWith(':')) "0.0.0.0$value" else value
            val uri = runCatching { URI("http://$authority") }.getOrNull() ?: return null
            val host = uri.host ?: return null
            if (uri.rawUserInfo != null || uri.rawPath != "" || uri.rawQuery != null || uri.rawFragment != null ||
                uri.port !in 1..65535) return null
            val addresses = when {
                host.trimEnd('.').equals("localhost", ignoreCase = true) -> listOf(ipv4Loopback, ipv6Loopback)
                host == "0.0.0.0" -> listOf(ipv4Loopback)
                host.startsWith('[') || (host.count { it == '.' } == 3 && host.all { it in '0'..'9' || it == '.' }) -> {
                    val ip = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return null
                    listOf(if (ip.isAnyLocalAddress) ipv6Loopback else ip)
                }
                else -> return null
            }
            return PanelController(addresses, uri.port, hasSecret)
        }
    }
}
