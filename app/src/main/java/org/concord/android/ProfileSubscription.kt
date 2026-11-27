package org.concord.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

internal const val SUBSCRIPTION_PROVIDER = "订阅节点"
private const val NODE_GROUP = "节点选择"

internal data class SubscriptionResponse(
    val changed: Boolean,
    val etag: String?,
    val lastModified: String?,
    val interval: Long?,
)

internal class ProfileSubscription(private val context: Context) {
    val defaultInterval = TimeUnit.DAYS.toMillis(1)

    fun url(text: String): URL {
        val url = try { URL(text.trim().substringBefore('#')) } catch (_: Exception) { null }
        if (url == null || url.protocol !in listOf("http", "https") || url.host.isBlank()) {
            throw ProfileException("请输入有效的 HTTP 或 HTTPS 订阅链接")
        }
        return url
    }

    fun download(url: URL, target: File, etag: String?, lastModified: String?): SubscriptionResponse {
        try {
            val connection = connection(url)
            try {
                // Match mihomo's provider HTTP timeout and the core's default provider user agent.
                connection.connectTimeout = TimeUnit.SECONDS.toMillis(20).toInt()
                connection.readTimeout = connection.connectTimeout
                connection.setRequestProperty("User-Agent", "clash.meta/1.10.0")
                etag?.let { connection.setRequestProperty("If-None-Match", it) }
                lastModified?.let { connection.setRequestProperty("If-Modified-Since", it) }
                val status = connection.responseCode
                val changed = status != HttpURLConnection.HTTP_NOT_MODIFIED
                if (changed && status !in 200..299) throw ProfileException("订阅下载失败（HTTP $status）")
                if (!changed && etag == null && lastModified == null) throw ProfileException("订阅服务器没有返回配置正文")
                if (changed) connection.inputStream.use { input -> target.outputStream().use { input.copyTo(it) } }
                return SubscriptionResponse(
                    changed,
                    connection.getHeaderField("ETag") ?: if (changed) null else etag,
                    connection.getHeaderField("Last-Modified") ?: if (changed) null else lastModified,
                    hours(connection.getHeaderField("Profile-Update-Interval")),
                )
            } finally {
                connection.disconnect()
            }
        } catch (e: ProfileException) {
            throw e
        } catch (_: Exception) {
            throw ProfileException("无法下载订阅，请检查网络或链接后重试")
        }
    }

    fun nodeConfig(url: URL?, cache: String, oldSecret: String?): String {
        val secret = oldSecret?.takeIf(String::isNotEmpty) ?: ByteArray(32).also(SecureRandom()::nextBytes)
            .joinToString("") { "%02x".format(it) }
        val provider = JSONObject().put("path", cache)
        if (url == null) provider.put("type", "file") else provider.put("type", "http").put("url", url.toExternalForm())
            .put("interval", TimeUnit.MILLISECONDS.toSeconds(defaultInterval))
        val nodes = JSONObject().put("name", NODE_GROUP).put("type", "select")
            .put("use", JSONArray(listOf(SUBSCRIPTION_PROVIDER))).put("empty-fallback", "REJECT")
        val global = JSONObject().put("name", "GLOBAL").put("type", "select")
            .put("proxies", JSONArray(listOf(NODE_GROUP)))
        return JSONObject().put("external-controller", "127.0.0.1:9090").put("secret", secret)
            .put("proxy-providers", JSONObject().put(SUBSCRIPTION_PROVIDER, provider))
            .put("proxy-groups", JSONArray(listOf(nodes, global))).put("rules", JSONArray(listOf("MATCH,$NODE_GROUP")))
            .toString(2) + "\n"
    }

    // The core has already parsed this file. Match just a proxies-only root without treating an
    // explicitly written default (for example mode: rule) as absent from a full profile.
    fun isNodeYaml(file: File, inspected: JSONObject): Boolean {
        if (inspected.optInt("proxyGroups") != 0 || inspected.optInt("rules") != 0) return false
        return file.bufferedReader().useLines { lines ->
            val content = lines.map { it.removePrefix("\uFEFF") }.filter { line ->
                val value = line.trim()
                value.isNotEmpty() && !value.startsWith('#') && !value.startsWith('%') &&
                    value != "---" && value != "..." && !value.startsWith("--- #") && !value.startsWith("... #")
            }.iterator()
            if (!content.hasNext()) return@useLines false
            val header = content.next()
            val root = header.trimStart()
            if (root.startsWith('{')) return@useLines try {
                JSONObject(file.readText().trimStart('\uFEFF')).let { it.length() == 1 && it.has("proxies") }
            } catch (_: Exception) { false }
            if (!proxyHeader.matches(root)) return@useLines false
            val indent = header.length - root.length
            content.asSequence().all { line ->
                val item = line.trimStart()
                line.length - item.length > indent || item == "-" || item.startsWith("- ") || item.startsWith("-\t")
            }
        }
    }

    @Suppress("DEPRECATION") // The VPN may be the active network for this process.
    private fun connection(url: URL): HttpURLConnection {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val active = manager?.activeNetwork
        val capabilities = active?.let { manager.getNetworkCapabilities(it) }
        val network = if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
            manager.allNetworks.firstOrNull {
                manager.getNetworkCapabilities(it)?.let { caps ->
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                } == true
            } ?: throw ProfileException("找不到可下载订阅的底层网络")
        } else active
        return (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
    }

    private fun hours(header: String?): Long? = header?.trim()?.toLongOrNull()?.takeIf {
        it > 0 && it <= Long.MAX_VALUE / TimeUnit.HOURS.toMillis(1)
    }?.let(TimeUnit.HOURS::toMillis)

    private companion object {
        val proxyHeader = Regex("""^(?:proxies|'proxies'|"proxies")\s*:.*$""")
    }
}
