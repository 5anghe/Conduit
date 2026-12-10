package org.concord.android

import android.annotation.TargetApi
import android.net.InetAddresses
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket

internal object VpnSystemProxy {
    const val HOST = "127.0.0.1"
    private const val PROBE_TIMEOUT_MS = 500
    private val faultServices = setOf("mixed", "http")

    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    data class Endpoint(val port: Int? = null, val reason: String? = null)

    fun listenerFaults(faults: JSONArray): List<String> = (0 until faults.length())
        .mapNotNull(faults::optJSONObject)
        .filter { it.optString("service") in faultServices }
        .map(JSONObject::toString)

    @TargetApi(Build.VERSION_CODES.Q)
    fun select(core: CoreRpc, general: JSONObject, startListeners: Boolean): Endpoint {
        val ports = listOf("mixed" to general.optInt("mixedPort"), "http" to general.optInt("port"))
            .filter { (_, port) -> port in 1..65535 }
        if (ports.isEmpty()) return Endpoint(reason = "当前配置没有启用 HTTP 或 mixed 端口")
        if (general.optBoolean("allowLan") && !acceptsIpv4Loopback(general.optString("bindAddress"))) {
            return Endpoint(reason = "当前监听地址无法确认可通过 127.0.0.1 访问")
        }
        val status = try {
            // Cold start and tun.stop leave the listeners down. Start just the listeners so
            // Android only receives an HTTP proxy after the core has bound its sockets.
            if (startListeners) core.call("engine.start")
            core.snapshot("engine.state")
        } catch (_: Exception) {
            return Endpoint(reason = "无法确认核心 HTTP 监听状态")
        }
        if (status.optString("state") != "running") return Endpoint(reason = "核心 HTTP 监听未启动")
        val faults = status.optJSONArray("faults") ?: JSONArray()
        val failures = linkedSetOf<String>()
        for ((service, port) in ports) {
            val fault = (0 until faults.length()).mapNotNull(faults::optJSONObject)
                .firstOrNull { it.optString("service") == service }
            if (fault != null) {
                failures += when (fault.optString("reason")) {
                    "address_in_use" -> "核心 $service 端口 $port 已被占用"
                    else -> "核心 $service 端口 $port 监听失败"
                }
                continue
            }
            when (probe(port)) {
                400 -> return Endpoint(port)
                407 -> failures += "核心 $service 端口 $port 要求代理认证"
                else -> failures += "无法匿名访问核心 $service 端口 $port，请检查监听地址和 LAN 访问规则"
            }
        }
        return Endpoint(reason = failures.joinToString(" · "))
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun acceptsIpv4Loopback(bindAddress: String): Boolean {
        val address = bindAddress.trim()
        if (address == "*" || address.isEmpty() || address == "localhost") return true
        // Only the core's wildcard listener explicitly requests a dual-stack socket.
        val ip = runCatching { InetAddresses.parseNumericAddress(address.trimStart('[').trimEnd(']')) }.getOrNull()
        return ip is Inet4Address && (ip.isAnyLocalAddress || ip.hostAddress == HOST)
    }

    private fun probe(port: Int): Int? {
        return try {
            Socket(Proxy.NO_PROXY).use { socket ->
                socket.connect(InetSocketAddress(HOST, port), PROBE_TIMEOUT_MS)
                // The core authenticates before rejecting origin-form with 400. The request
                // cannot trigger an outbound dial and exercises the LAN and skip-auth policy.
                socket.getOutputStream().write(
                    "GET / HTTP/1.1\r\nHost: $HOST\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)
                )
                val input = socket.getInputStream()
                val prefix = ByteArray("HTTP/1.1 400".length)
                val deadline = SystemClock.elapsedRealtime() + PROBE_TIMEOUT_MS
                var read = 0
                while (read < prefix.size) {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) return null
                    socket.soTimeout = remaining.toInt()
                    val count = input.read(prefix, read, prefix.size - read)
                    if (count < 0) return null
                    read += count
                }
                val status = prefix.toString(Charsets.US_ASCII)
                status.takeIf { it.startsWith("HTTP/1.1 ") }?.substringAfter(' ')?.toIntOrNull()
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }
}
