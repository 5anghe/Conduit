package org.concord.android

import android.content.pm.PackageManager
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.net.Inet6Address
import java.net.InetAddress

internal class VpnTun private constructor(
    val settings: Settings,
    private val descriptor: ParcelFileDescriptor,
) : Closeable {
    data class Address(val ip: InetAddress, val length: Int) {
        fun contains(other: InetAddress): Boolean {
            val prefix = ip.address
            val address = other.address
            if (prefix.size != address.size) return false
            val index = length / Byte.SIZE_BITS
            for (i in 0 until index) if (prefix[i] != address[i]) return false
            val remainder = length % Byte.SIZE_BITS
            if (remainder == 0) return true
            val mask = 0xff shl (Byte.SIZE_BITS - remainder)
            return (prefix[index].toInt() and mask) == (address[index].toInt() and mask)
        }

        override fun toString() = "${ip.hostAddress}/$length"
    }

    data class Scope(val allow: Boolean, val packages: List<String>)

    data class Settings(
        val mtu: Int,
        val addresses: List<Address>,
        val routes: Set<Address>,
        val dns: List<InetAddress>,
        val scope: Scope,
        val httpProxyPort: Int? = null,
    )

    data class Plan(val settings: Settings, val hijack: List<String>, val congestion: String) {
        fun withHttpProxy(port: Int?): Plan = copy(settings = settings.copy(httpProxyPort = port))
        fun establish(host: VpnService): VpnTun {
            val builder = host.Builder().setSession(host.getString(R.string.app_name)).setMtu(settings.mtu)
            if (Build.VERSION.SDK_INT >= 29) {
                builder.setMetered(false)
                settings.httpProxyPort?.let { port ->
                    builder.setHttpProxy(ProxyInfo.buildDirectProxy(VpnSystemProxy.HOST, port))
                }
            }
            for (address in settings.addresses) builder.addAddress(address.ip, address.length)
            for (route in settings.routes) builder.addRoute(route.ip, route.length)
            for (address in settings.dns) builder.addDnsServer(address)
            for (name in settings.scope.packages) {
                if (settings.scope.allow) builder.addAllowedApplication(name)
                else builder.addDisallowedApplication(name)
            }
            return VpnTun(settings, checkNotNull(builder.establish()) { "系统未建立 VPN，请检查 VPN 授权" })
        }
    }

    fun start(rpc: CoreRpc, plan: Plan) {
        val handle = ParcelFileDescriptor.dup(descriptor.fileDescriptor).use { rpc.adoptFd(it.detachFd()) }
        check(handle != 0L) { "核心未接管 VPN 接口" }
        rpc.call("tun.start", JSONObject()
            .put("source", JSONObject().put("kind", "inherited").put("handle", handle))
            .put("mtu", settings.mtu)
            .put("address", JSONArray(settings.addresses.map { it.toString() }))
            .put("dns", JSONArray(plan.hijack))
            .put("congestionController", plan.congestion))
    }

    override fun close() = descriptor.close()

    companion object {
        // Concord's inherited TUN defaults in crates/engine/src/tun.rs.
        private val address4 = Address(ip("198.18.0.1"), 30)
        private val address6 = Address(ip("fdfe:dcba:9876::1"), 126)
        private val gateway4 = ip("198.18.0.2")
        private val gateway6 = ip("fdfe:dcba:9876::2")
        private val unsupportedScope = listOf(
            "include-interface", "exclude-interface", "include-uid", "exclude-uid",
            "include-uid-range", "exclude-uid-range", "include-android-user", "include-mac-address",
            "exclude-mac-address", "include-src-port", "exclude-src-port", "include-dst-port",
            "exclude-dst-port", "include-src-port-range", "exclude-src-port-range",
            "include-dst-port-range", "exclude-dst-port-range", "route-address-set", "route-exclude-address-set",
        )

        fun plan(config: JSONObject, ipv6: Boolean, pm: PackageManager): Plan {
            val tun = config.optJSONObject("tun") ?: JSONObject()
            val unsupported = unsupportedScope.filter { tun.strings(it).any(String::isNotBlank) }
            require(unsupported.isEmpty()) { "Android 无法应用这些 VPN 接管范围：${unsupported.joinToString()}" }
            val mtu = tun.optLong("mtu").takeUnless { it == 0L } ?: 9000L
            require(mtu in (if (ipv6) 1280L else 68L)..65535L) { "VPN MTU 无效：$mtu" }
            val addresses = if (ipv6) listOf(address4, address6) else listOf(address4)
            val (dns, hijack) = dnsSettings(tun, ipv6)
            val excluded = routeList(tun, "route-exclude-address", ipv6)
            require(dns.none { server -> excluded.any { it.contains(server) } }) {
                "VPN DNS 地址落在排除路由内，请调整 tun.dns-hijack 或排除路由"
            }
            val configuredRoutes = routeList(tun, "route-address", ipv6)
            val included = if (configuredRoutes.isEmpty() && !hasRoutes(tun, "route-address") && tun.optBoolean("auto-route", true)) {
                addresses.map { prefix(it.ip, 0) }
            } else configuredRoutes
            val routed = excluded.fold(included) { routes, exclude -> routes.flatMap { subtract(it, exclude) } }
            val routes = compact(routed + dns.map { Address(it, it.address.size * Byte.SIZE_BITS) })
            return Plan(
                Settings(mtu.toInt(), addresses, routes, dns, scope(tun, pm)),
                hijack,
                tun.optString("congestion-controller").lowercase().ifEmpty { "cubic" },
            )
        }

        @Suppress("DEPRECATION")
        private fun scope(tun: JSONObject, pm: PackageManager): Scope {
            val includes = tun.strings("include-package")
            val excludes = tun.strings("exclude-package")
            require(includes.isEmpty() || excludes.isEmpty()) { "VPN 白名单和黑名单不能同时指定" }
            val allow = includes.isNotEmpty() || (tun.optJSONArray("include-package") != null && excludes.isEmpty())
            val installed = (if (allow) includes else excludes).distinct().sorted().filter { name ->
                try {
                    pm.getApplicationInfo(name, 0)
                    true
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                }
            }
            require(!allow || installed.isNotEmpty()) { "VPN 白名单中没有已安装的应用，请修改分应用名单" }
            return Scope(allow, installed)
        }

        private fun dnsSettings(tun: JSONObject, ipv6: Boolean): Pair<List<InetAddress>, List<String>> {
            val dns = linkedSetOf<InetAddress>()
            val hijack = linkedSetOf<String>()
            val rules = if (tun.has("dns-hijack")) tun.strings("dns-hijack") else listOf("any:53")
            for (rule in rules) {
                val endpoint = rule.substringAfter("://").trim()
                val name = endpoint.substringBeforeLast(':').removeSurrounding("[", "]")
                require(endpoint.substringAfterLast(':').toIntOrNull() == 53) { "Android VPN 只支持 53 端口的 DNS 劫持：$rule" }
                val address = ip(if (name == "any") "0.0.0.0" else name)
                if (address.isAnyLocalAddress) {
                    dns.add(gateway4)
                    if (ipv6) dns.add(gateway6)
                    hijack.add("0.0.0.0")
                } else if (ipv6 || address.address.size == 4) {
                    dns.add(address)
                    hijack.add(checkNotNull(address.hostAddress))
                }
            }
            return dns.toList() to if ("0.0.0.0" in hijack) listOf("0.0.0.0") else hijack.sorted()
        }

        private fun routeKeys(key: String) = listOf(key, "inet4-$key", "inet6-$key")

        private fun hasRoutes(tun: JSONObject, key: String) = routeKeys(key).any { tun.strings(it).isNotEmpty() }

        private fun routeList(tun: JSONObject, key: String, ipv6: Boolean): List<Address> = routeKeys(key)
            .flatMap { tun.strings(it) }.map { text ->
                val address = ip(text.substringBefore('/'))
                prefix(address, text.substringAfter('/', "").toIntOrNull() ?: address.address.size * Byte.SIZE_BITS)
            }.filter { ipv6 || it.ip.address.size == 4 }

        private fun prefix(ip: InetAddress, length: Int): Address {
            val bytes = ip.address
            require(length in 0..bytes.size * Byte.SIZE_BITS) { "无效的 VPN 路由：${ip.hostAddress}/$length" }
            val index = length / Byte.SIZE_BITS
            val remaining = length % Byte.SIZE_BITS
            if (remaining != 0) bytes[index] = (bytes[index].toInt() and (0xff shl (Byte.SIZE_BITS - remaining))).toByte()
            bytes.fill(0, (length + Byte.SIZE_BITS - 1) / Byte.SIZE_BITS)
            return Address(address(bytes), length)
        }

        private fun flipBit(ip: InetAddress, bit: Int): InetAddress {
            val bytes = ip.address
            val index = bit / Byte.SIZE_BITS
            bytes[index] = (bytes[index].toInt() xor (0x80 shr (bit % Byte.SIZE_BITS))).toByte()
            return address(bytes)
        }

        private fun subtract(route: Address, exclude: Address): List<Address> {
            if (exclude.length <= route.length && exclude.contains(route.ip)) return emptyList()
            if (!route.contains(exclude.ip)) return listOf(route)
            val first = Address(route.ip, route.length + 1)
            val second = Address(flipBit(route.ip, route.length), route.length + 1)
            return subtract(first, exclude) + subtract(second, exclude)
        }

        private fun compact(routes: List<Address>): Set<Address> {
            val result = linkedSetOf<Address>()
            for (prefix in routes.sortedByDescending { it.length }) {
                var route = prefix
                if (route in result) continue
                while (route.length > 0) {
                    val bit = route.length - 1
                    if (!result.remove(Address(flipBit(route.ip, bit), route.length))) break
                    route = prefix(route.ip, bit)
                }
                result.add(route)
            }
            val covered = linkedSetOf<Address>()
            for (route in result.sortedBy { it.length }) {
                if (covered.none { it.contains(route.ip) }) covered.add(route)
            }
            return covered
        }

        private fun JSONObject.strings(key: String): List<String> = when (val value = opt(key)) {
            null, JSONObject.NULL -> emptyList()
            is JSONArray -> List(value.length()) { value.optString(it) }
            else -> listOf(value.toString())
        }

        private fun ip(text: String): InetAddress {
            if (':' in text) {
                require('%' !in text && text.all { it in "0123456789abcdefABCDEF:." }) { "无效的 IP 地址：$text" }
                val parsed = InetAddress.getByName(text)
                if (parsed is Inet6Address) return parsed
                val mapped = ByteArray(16)
                mapped[10] = -1
                mapped[11] = -1
                parsed.address.copyInto(mapped, 12)
                return address(mapped)
            }
            val octets = text.split('.')
            require(octets.size == 4 && octets.all { octet ->
                octet.isNotEmpty() && octet.all { it in '0'..'9' } && octet.toIntOrNull() in 0..255
            }) { "无效的 IP 地址：$text" }
            return address(octets.map { it.toInt().toByte() }.toByteArray())
        }

        private fun address(bytes: ByteArray): InetAddress = if (bytes.size == 16) {
            Inet6Address.getByAddress(null, bytes, -1)
        } else InetAddress.getByAddress(bytes)
    }
}
