package org.concord.android

import android.content.res.AssetManager
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class LocalPanelServer private constructor(
    private val server: ServerSocket,
    private val assets: Map<String, PanelResponse>,
    private val appName: String,
    private val onCommand: (String, JSONObject) -> JSONObject?,
) : Closeable {
    private val host = "127.0.0.1:${server.localPort}"
    private val origin = "http://$host"
    private val launchToken = token()
    private val launchDeadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(1)
    private val sessionToken = token()
    private var activated = false
    val launchUrl = "$origin/#$launchToken"

    private val connections = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, SynchronousQueue()) {
        Thread(it, "Concord panel request")
    }

    private fun start() {
        Thread(::acceptConnections, "Concord panel listener").start()
    }

    private fun acceptConnections() {
        try {
            while (!server.isClosed) {
                val socket = server.accept()
                connections.add(socket)
                try {
                    workers.execute {
                        try {
                            socket.use(::serve)
                        } catch (_: IOException) {
                        } finally {
                            connections.remove(socket)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    connections.remove(socket)
                    socket.close()
                }
            }
        } catch (_: IOException) {
            close()
        }
    }

    private fun serve(socket: Socket) {
        if (!socket.inetAddress.isLoopbackAddress || server.isClosed) return
        socket.soTimeout = REQUEST_TIMEOUT_MS
        val response = try {
            val request = PanelRequest.read(PanelHttpInput(socket.getInputStream().buffered(), REQUEST_TIMEOUT_MS))
            respond(request)
        } catch (_: BadPanelRequest) {
            PanelResponse.error(400, "请求无效")
        } catch (_: org.json.JSONException) {
            PanelResponse.error(400, "请求无效")
        } catch (_: IOException) {
            return
        } catch (_: Exception) {
            PanelResponse.error(503, "当前无法读取或修改配置，请刷新后重试")
        }
        response.write(socket.getOutputStream())
    }

    private fun respond(request: PanelRequest): PanelResponse {
        if (request.headers["host"] != host) return forbidden()
        if (request.method == "GET" && request.length == 0) {
            return assets[request.path] ?: PanelResponse.error(404, "页面不存在")
        }
        if (request.method != "POST" || request.headers["origin"] != origin ||
            request.headers["sec-fetch-site"]?.let { it != "same-origin" } == true) return forbidden()
        if (request.path == "/session" && request.length == 0) {
            return authorize(request.headers["authorization"])
        }
        if (!hasToken(request.headers["authorization"], sessionToken)) return forbidden()
        val action = when (request.path) {
            "/state" -> "state"
            "/mode" -> "mode"
            "/selection" -> "selection"
            else -> return PanelResponse.error(404, "页面不存在")
        }
        val args = if (action == "state" && request.length == 0) JSONObject() else request.jsonBody()
        return onCommand(action, args)?.let(PanelResponse::json)
            ?: PanelResponse.error(410, "面板会话已结束，请从 $appName 首页重新打开")
    }

    private fun forbidden() = PanelResponse.error(403, "面板授权无效，请从 $appName 首页重新打开")

    @Synchronized
    private fun authorize(header: String?): PanelResponse {
        if (activated || System.nanoTime() - launchDeadline >= 0 || !hasToken(header, launchToken)) return forbidden()
        activated = true
        return PanelResponse.json(JSONObject().put("session", sessionToken))
    }

    override fun close() {
        runCatching { server.close() }
        workers.shutdownNow()
        for (socket in connections) runCatching { socket.close() }
    }

    companion object {
        fun open(assets: AssetManager, appName: String, onCommand: (String, JSONObject) -> JSONObject?): LocalPanelServer {
            val resources = mapOf(
                "/" to asset(assets, "index.html", "text/html"),
                "/panel.css" to asset(assets, "panel.css", "text/css"),
                "/panel.js" to asset(assets, "panel.js", "text/javascript"),
            )
            val server = ServerSocket()
            try {
                server.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0))
                return LocalPanelServer(server, resources, appName, onCommand).also { it.start() }
            } catch (error: Exception) {
                server.close()
                throw error
            }
        }

        private fun asset(assets: AssetManager, file: String, mediaType: String) =
            PanelResponse(200, mediaType, assets.open("panel/$file").use { it.readBytes() })

        private val random = SecureRandom()

        private fun token(): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(32).also(random::nextBytes))

        private fun hasToken(header: String?, token: String): Boolean = header?.let {
            MessageDigest.isEqual("Bearer $token".toByteArray(Charsets.UTF_8), it.toByteArray(Charsets.UTF_8))
        } ?: false
    }
}

// One request per socket. The HTTP/1.1 header and form budgets keep loopback peers from holding resources indefinitely.
private const val REQUEST_TIMEOUT_MS = 5_000
private const val MAX_HEADER_BYTES = 16_384
private const val MAX_BODY_BYTES = 65_536

private class BadPanelRequest : Exception()

private class PanelRequest private constructor(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val length: Int,
    private val input: PanelHttpInput,
) {
    fun jsonBody(): JSONObject {
        if (length == 0 || headers["content-type"] != "application/json") throw BadPanelRequest()
        val bytes = input.body(length)
        return JSONObject(Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString())
    }

    companion object {
        fun read(input: PanelHttpInput): PanelRequest {
            val start = input.line().split(' ')
            if (start.size != 3 || start[2] != "HTTP/1.1") throw BadPanelRequest()
            val headers = input.headers()
            if (headers.containsKey("transfer-encoding")) throw BadPanelRequest()
            val length = headers["content-length"]?.let { value ->
                if (value.any { it !in '0'..'9' }) throw BadPanelRequest()
                value.toIntOrNull()?.takeIf { it in 0..MAX_BODY_BYTES } ?: throw BadPanelRequest()
            } ?: 0
            return PanelRequest(start[0], start[1], headers, length, input)
        }
    }
}

internal class PanelHttpInput(private val source: InputStream, timeoutMs: Int) {
    private var remaining = MAX_HEADER_BYTES
    private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())

    fun line(): String = buildString {
        while (true) {
            if (--remaining < 0 || System.nanoTime() - deadline >= 0) throw BadPanelRequest()
            val byte = source.read()
            if (byte == '\r'.code) {
                if (--remaining < 0 || source.read() != '\n'.code) throw BadPanelRequest()
                break
            }
            if (byte != '\t'.code && byte !in 32..126) throw BadPanelRequest()
            append(byte.toChar())
        }
    }

    fun headers(): Map<String, String> = buildMap {
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            val colon = header.indexOf(':')
            if (colon <= 0) throw BadPanelRequest()
            val name = header.substring(0, colon).lowercase(Locale.ROOT)
            if (name.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' } || name in this) throw BadPanelRequest()
            put(name, header.substring(colon + 1).trim(' ', '\t'))
        }
    }

    fun body(length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            if (System.nanoTime() - deadline >= 0) throw BadPanelRequest()
            val count = source.read(bytes, offset, length - offset)
            if (count < 0) throw BadPanelRequest()
            offset += count
        }
        return bytes
    }
}

private class PanelResponse(private val status: Int, private val type: String, private val bytes: ByteArray) {
    fun write(output: java.io.OutputStream) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            410 -> "Gone"
            else -> "Service Unavailable"
        }
        val fields = listOf(
            "HTTP/1.1 $status $reason",
            "Content-Type: $type; charset=utf-8",
            "Content-Length: ${bytes.size}",
            "Connection: close",
            "Cache-Control: no-store",
            "Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; " +
                "base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
            "Cross-Origin-Opener-Policy: same-origin",
            "Cross-Origin-Resource-Policy: same-origin",
            "Referrer-Policy: no-referrer",
            "X-Content-Type-Options: nosniff",
            "X-Frame-Options: DENY",
        ).joinToString("\r\n", postfix = "\r\n\r\n")
        output.write(fields.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    companion object {
        fun json(value: JSONObject) = PanelResponse(200, "application/json", value.toString().toByteArray(Charsets.UTF_8))

        fun error(status: Int, message: String) =
            PanelResponse(status, "application/json", JSONObject().put("message", message).toString().toByteArray(Charsets.UTF_8))
    }
}
