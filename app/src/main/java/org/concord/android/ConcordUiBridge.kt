package org.concord.android

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

internal class ConcordUiBridge(private val activity: MainActivity, saved: Bundle?) : EventChannel.StreamHandler {
    private enum class Authorization { VPN, CHECK_NOTIFICATIONS, NOTIFICATIONS, START }

    private var authorization = saved?.getString("vpnAuthorization")?.let(Authorization::valueOf)
    private var startResult: MethodChannel.Result? = null
    private var copyResult: MethodChannel.Result? = null
    private var exitResult: MethodChannel.Result? = null
    private var exitGeneration = 0L
    private var draining = false
    private var drainUnconfirmed = false
    private var drainAttemptFailed = false
    private var exiting = false
    private var started = false
    private var resumed = false
    private var closed = false
    private var ready = false
    private var unavailable = false
    private var proxyToken: String? = null
    private var snapshot = JSONObject()
    private var methods: MethodChannel? = null
    private var events: EventChannel? = null
    private var sink: EventChannel.EventSink? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val documents = DocumentActions(activity, saved, { resumed && authorization == null && !exiting && !closed }, ::submit)
    private val client = UiClient(activity, ::receiveSnapshot, ::bindingUnavailable, ::bindingLost)

    init {
        documents.onPendingWorkChanged = ::reconcileRelease
    }

    fun connect(messenger: BinaryMessenger) {
        methods = MethodChannel(messenger, "org.concord.android/commands").also { it.setMethodCallHandler(::onMethod) }
        events = EventChannel(messenger, "org.concord.android/state").also { it.setStreamHandler(this) }
    }

    fun disconnect() {
        closeProxyPage()
        methods?.setMethodCallHandler(null)
        methods = null
        events?.setStreamHandler(null)
        events = null
        sink = null
        reconcileRelease()
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        sink = events
        emit()
        if (started && !exiting) client.attach()
    }

    override fun onCancel(arguments: Any?) {
        closeProxyPage()
        sink = null
        reconcileRelease()
    }

    fun start() {
        started = true
        reopen()
        if (sink != null) client.attach()
        emit()
    }

    fun reopen() {
        drainAttemptFailed = false
        if (exiting) cancelExit("cancelled", "界面已重新打开")
    }

    fun resume() {
        resumed = true
        advanceStart()
        documents.prompt()
    }

    fun pause() {
        resumed = false
        closeProxyPage()
        documents.pause()
        if (copyResult != null) {
            client.cancelControllerSecretRequest()
            copiedSecret(null)
        }
    }

    fun stop() {
        closeProxyPage()
        started = false
        reconcileRelease()
    }

    fun close() {
        closeProxyPage()
        closed = true
        started = false
        exitResult = null
        exiting = false
        documents.onPendingWorkChanged = null
        documents.close()
        worker.shutdownNow()
        reconcileRelease()
    }

    private fun reconcileRelease() {
        val pending = client.hasPendingCommands
        val needsDrain = pending || drainUnconfirmed
        // The core can retire after delivering the command results, before reading DRAIN.
        if (draining && !needsDrain) {
            client.cancelDrain()
            draining = false
        }
        val waiting = !closed && (authorization != null || documents.hasPendingWork)
        activity.uiWorkChanged(waiting || draining || pending, drainUnconfirmed)
        if (draining) return
        if (exiting) {
            if (!needsDrain) completeExit()
            else if (!drainAttemptFailed) beginDrain()
            return
        }
        if (started && sink != null) return
        if (needsDrain && !drainAttemptFailed) {
            beginDrain()
        } else if (!waiting && !pending) {
            client.detach()
            bindingLost()
        }
    }

    private fun beginDrain() {
        draining = true
        activity.uiWorkChanged(waiting = true, drainUnconfirmed = drainUnconfirmed)
        client.drain { acknowledged ->
            draining = false
            if (acknowledged) {
                drainUnconfirmed = false
            } else {
                drainAttemptFailed = true
                if (exiting && (client.hasPendingCommands || drainUnconfirmed)) {
                    cancelExit("unavailable", "无法确认配置操作已完成，请重试")
                }
            }
            reconcileRelease()
        }
    }

    fun save(out: Bundle) {
        out.putString("vpnAuthorization", authorization?.name)
        documents.save(out)
    }

    fun receive(intent: Intent) {
        if (!exiting) documents.receive(intent)
    }

    fun activityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (exiting) return
        when (requestCode) {
            DocumentActions.PICK -> documents.picked(resultCode, data)
            VPN_REQUEST -> if (authorization == Authorization.VPN) {
                if (resultCode == Activity.RESULT_OK) {
                    authorization = Authorization.CHECK_NOTIFICATIONS
                    advanceStart()
                } else finishStart("系统未授权 VPN")
            }
        }
    }

    fun permissionsResult(requestCode: Int) {
        if (!exiting && requestCode == NOTIFICATION_REQUEST && authorization == Authorization.NOTIFICATIONS) {
            authorization = Authorization.START
            advanceStart()
        }
    }

    private fun receiveSnapshot(value: JSONObject) {
        if (exiting || closed) return
        snapshot = value
        ready = true
        unavailable = false
        if (started) emit()
        advanceStart()
        if (!exiting) documents.dispatch()
    }

    private fun bindingUnavailable() {
        closeProxyPage()
        ready = false
        unavailable = true
        emit()
    }

    private fun bindingLost() {
        closeProxyPage()
        ready = false
        unavailable = false
        emit()
    }

    private fun emit() {
        sink?.success(mapOf(
            "ready" to ready,
            "binding" to when {
                ready -> "ready"
                unavailable -> "unavailable"
                else -> "connecting"
            },
            "state" to snapshot.channelValue(),
        ))
    }

    private fun onMethod(call: MethodCall, result: MethodChannel.Result) {
        try {
            if (exiting || closed) throw UiFailure("closed", "界面正在退出")
            val args = call.arguments as? Map<*, *> ?: emptyMap<String, Any?>()
            when (call.method) {
                "retry" -> {
                    bindingLost()
                    client.retry()
                    result.success(null)
                }
                "start" -> requestStart(result)
                "stop" -> {
                    requireReady()
                    if (authorization != null) throw UiFailure("busy", "请先完成系统授权")
                    androidAction("无法停止 VPN") { client.stop() }
                    result.success(null)
                }
                "exitUi" -> exit(result)
                "readScopeDraft" -> UiScopeDrafts.read(activity, args.text("profileId"), result)
                "writeScopeDraft" -> UiScopeDrafts.write(activity, args.text("profileId"),
                    args["draft"] as? String, args["expected"] as? String, result)
                "readScopeRoute" -> UiScopeDrafts.readRoute(activity, result)
                "writeScopeRoute" -> UiScopeDrafts.writeRoute(activity, args["active"] == true, result)
                "readProxyStyle" -> UiScopeDrafts.readProxyPreference(activity, "proxy-style", result)
                "writeProxyStyle" -> UiScopeDrafts.writeProxyPreference(activity, "proxy-style", args.text("value"), result)
                "readProxyView" -> UiScopeDrafts.readProxyPreference(activity, "proxy-view.${args.text("profileId")}", result)
                "writeProxyView" -> UiScopeDrafts.writeProxyPreference(activity, "proxy-view.${args.text("profileId")}", args.text("value"), result)
                "command" -> handleCommand(args, result)
                "resourcesPage" -> requestResourcesPage(args, result)
                "proxyVisibility" -> proxyVisibility(args, result)
                "proxyPage", "proxyStates", "proxySelect", "proxyTest" -> proxyCommand(call.method, args, result)
                "pickProfile" -> {
                    requireForeground()
                    documents.pickProfile(args.optionalProfileText("profileId"), result)
                }
                "exportProfile" -> {
                    requireForeground()
                    documents.exportProfile(args.text("profileId"), args.optionalProfileText("name"), result)
                }
                "pickResourceFile" -> {
                    requireForeground()
                    requireReady()
                    val requested = args.optionalProfileText("profileId")
                    val current = snapshot.profileText("profileId")
                    if (requested != null && requested != current) {
                        throw UiFailure("stale_profile", ACTIVE_PROFILE_CHANGED)
                    }
                    val profileId = requested ?: current ?: throw UiFailure("no_profile", "请先导入配置")
                    documents.pickResource(profileId, args.resourceKind(), args.text("name"), result)
                }
                "copyControllerAddress" -> {
                    requireReady()
                    val address = snapshot.optString("controller")
                    if (address.isBlank()) throw UiFailure("unavailable", "当前没有外部控制器地址")
                    copy("外部控制器", address)
                    result.success(null)
                }
                "copyControllerSecret" -> requestSecret(result)
                "installedApps" -> background(result, "无法读取应用列表") { installedApps(activity.packageManager) }
                "smartScopePackages" -> SmartScopePackages.handle(activity, args, result)
                "appIcon" -> {
                    val packageName = args.text("package")
                    background(result, "无法读取应用图标") { appIcon(activity, packageName) }
                }
                "previewScopeClipboard" -> {
                    requireForeground()
                    val scope = args.scope()
                    val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
                    background(result, "无法读取剪贴板中的名单") {
                        ScopeClipboard.preview(text, scope, activity.packageManager).channelValue()
                    }
                }
                "copyScope" -> {
                    val text = ScopeClipboard.encode(args.scope(), args.packages(), args["withMode"] == true)
                    copy("分应用名单", text)
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        } catch (e: UiFailure) {
            result.error(e.code, e.message, null)
        } catch (e: ProfileException) {
            result.error("invalid_argument", e.message, null)
        } catch (_: RuntimeException) {
            result.error("android_error", "无法完成 Android 操作", null)
        }
    }

    private fun handleCommand(values: Map<*, *>, result: MethodChannel.Result) {
        val action = values.text("action")
        val args = values["args"] as? Map<*, *> ?: emptyMap<String, Any?>()
        val payload = JSONObject()
        when (action) {
            "addProfileUrl" -> {
                val url = subscriptionUri(args.text("url")) ?: throw UiFailure("invalid_argument", "请输入完整的 HTTP 或 HTTPS 链接")
                payload.put("url", url.toString()).put("requestId", UUID.randomUUID().toString())
            }
            "selectProfile", "refreshProfile", "deleteProfile" -> payload.put("profileId", args.text("profileId"))
            "refreshAllProfiles" -> Unit
            "resourceUpdateAll" -> payload.put("profileId", args.optionalProfileText("profileId"))
            "saveProfileOrder" -> {
                val ids = args["ids"] as? List<*> ?: throw UiFailure("invalid_argument", "缺少配置顺序")
                payload.put("ids", JSONArray(ids.map { id ->
                    (id as? String)?.takeIf(String::isNotBlank) ?: throw UiFailure("invalid_argument", "配置 ID 无效")
                }))
            }
            "setAutoUpdate" -> {
                payload.put("enabled", args["enabled"] as? Boolean ?: throw UiFailure("invalid_argument", "缺少自动刷新设置"))
                args.optionalProfileText("profileId")?.let { payload.put("profileId", it) }
            }
            "clearListenerHistory" -> requireForeground()
            "setSystemProxy" -> {
                requireForeground()
                payload.put("enabled", args["enabled"] as? Boolean ?: throw UiFailure("invalid_argument", "缺少系统代理设置"))
            }
            "mode" -> payload.put("mode", args.text("mode"))
                .put("profileId", args.optionalProfileText("profileId"))
            "scope" -> {
                (args["profileId"] as? String)?.let { payload.put("profileId", it) }
                if (args["followYaml"] == true) payload.put("followYaml", true)
                else payload.put("scope", args.scope()).put("packages", JSONArray(args.packages()))
            }
            "resourceUpdate" -> payload.put("kind", args.resourceKind()).put("name", args.text("name"))
                .put("profileId", args.optionalProfileText("profileId"))
            else -> throw UiFailure("invalid_argument", "未知的配置操作")
        }
        requestCommand(action, payload, result)
    }

    private fun requestResourcesPage(args: Map<*, *>, result: MethodChannel.Result) {
        val version = args.integer("resourceVersion")
        val offset = args.integer("offset")
        if (offset !in 0..Int.MAX_VALUE.toLong()) throw UiFailure("invalid_argument", "资源分页偏移无效")
        val payload = JSONObject().put("resourceVersion", version).put("offset", offset.toInt())
            .put("profileId", args.optionalProfileText("profileId"))
        requestCommand("resourcesPage", payload, result, expectsJson = true)
    }

    private fun proxyVisibility(args: Map<*, *>, result: MethodChannel.Result) {
        val token = args.text("token")
        if (token.length > 128) throw UiFailure("invalid_argument", "代理页面标识无效")
        if (args["visible"] != true) {
            if (proxyToken == token) closeProxyPage()
            result.success(null)
            return
        }
        requireForeground()
        requireReady()
        if (!started || sink == null) throw UiFailure("unavailable", "代理页面不可见")
        if (proxyToken != token) closeProxyPage()
        proxyToken = token
        val payload = JSONObject().put("token", token).put("visible", true)
        val sent = client.viewCommand("proxyVisibility", payload) { reply ->
            if (proxyToken != token) result.error("closed", "代理页面已关闭", null)
            else reply.fold(onSuccess = { result.success(null) }, onFailure = {
                closeProxyPage()
                result.error("unavailable", it.message, null)
            })
        }
        if (!sent) {
            closeProxyPage()
            throw UiFailure("unavailable", "无法连接代理页面，请重试")
        }
    }

    private fun closeProxyPage() {
        val token = proxyToken ?: return
        proxyToken = null
        client.proxyHidden(token)
    }

    private fun proxyCommand(action: String, args: Map<*, *>, result: MethodChannel.Result) {
        requireForeground()
        requireReady()
        val token = args.text("token")
        val epoch = snapshot.optLong("proxyEpoch", -1L)
        if (proxyToken != token) throw UiFailure("closed", "代理页面已关闭")
        if (epoch < 0) throw UiFailure("unavailable", "请先连接 VPN")
        val payload = JSONObject().put("token", token)
        if (action == "proxyPage") {
            val offset = args.integer("offset")
            if (offset !in 0..Int.MAX_VALUE.toLong()) throw UiFailure("invalid_argument", "代理列表分页偏移无效")
            payload.put("offset", offset.toInt())
            if (args["version"] != null) payload.put("version", args.integer("version"))
        } else {
            if (args.integer("epoch") != epoch) throw UiFailure("stale_profile", ACTIVE_PROFILE_CHANGED)
            payload.put("epoch", epoch).put("group", args.text("group"))
            when (action) {
                "proxyStates" -> {
                    val names = args["names"] as? List<*> ?: throw UiFailure("invalid_argument", "缺少节点名称")
                    if (names.size > 32 || names.any { it !is String }) {
                        throw UiFailure("invalid_argument", "节点名称列表无效")
                    }
                    payload.put("names", JSONArray(names))
                }
                "proxySelect" -> payload.put("proxy", args["proxy"] as? String
                    ?: throw UiFailure("invalid_argument", "缺少节点名称"))
                "proxyTest" -> {
                    payload.put("proxy", args.optionalProfileText("proxy"))
                    payload.put("query", args["query"] as? String)
                }
            }
        }
        // The request and state response both contain the names. Bound their UTF-16 size before Binder.
        if (payload.toString().length > 32 * 1024) throw UiFailure("invalid_argument", "节点名称超过传输上限")
        val receive: (Result<String?>) -> Unit = { reply ->
            if (proxyToken != token) result.error("closed", "代理页面已关闭", null)
            else if (snapshot.optLong("proxyEpoch", -1L) != epoch) result.error("stale_profile", ACTIVE_PROFILE_CHANGED, null)
            else reply.fold(onSuccess = { json ->
                val page = json?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (page == null) result.error("android_error", "未收到有效的代理数据", null)
                else if (action == "proxyPage" && page.optLong("epoch", -1L) != epoch) {
                    result.error("stale_profile", ACTIVE_PROFILE_CHANGED, null)
                } else result.success(page.channelValue())
            }, onFailure = {
                result.error((it as? CommandFailure)?.code ?: "command_failed", it.message, null)
            })
        }
        val sent = if (action == "proxySelect") submit(action, payload, receive)
            else client.viewCommand(action, payload, receive)
        if (!sent) throw UiFailure("unavailable", "无法读取代理数据，请重试")
    }

    private fun requestCommand(action: String, args: JSONObject, result: MethodChannel.Result, expectsJson: Boolean = false) {
        requireReady()
        val sent = submit(action, args) { reply ->
            reply.fold(onSuccess = { json ->
                if (!expectsJson) result.success(null)
                else {
                    val page = json?.let { runCatching { JSONObject(it).channelValue() }.getOrNull() }
                    if (page == null) result.error("android_error", "未收到有效的资源分页", null)
                    else result.success(page)
                }
            }, onFailure = { error ->
                result.error((error as? CommandFailure)?.code ?: "command_failed", error.message, null)
            })
        }
        if (!sent) throw UiFailure("unavailable", "无法发送配置操作，请重试")
    }

    private fun submit(action: String, args: JSONObject, onResult: (Result<String?>) -> Unit): Boolean {
        if (!ready || exiting || closed) return false
        when (action) {
            "mode", "resourceUpdate", "resourceUpdateAll", "resourceFile" -> {
                val profileId = args.profileText("profileId")
                if (profileId != null && profileId != snapshot.profileText("profileId")) {
                    onResult(Result.failure(CommandFailure("stale_profile", ACTIVE_PROFILE_CHANGED)))
                    return true
                }
            }
        }
        val sent = client.command(action, args) { reply ->
            if ((reply.exceptionOrNull() as? CommandFailure)?.code == "unavailable") {
                drainUnconfirmed = true
            }
            onResult(reply)
            if (!started || exiting || draining) reconcileRelease()
        }
        if (sent && !started) reconcileRelease()
        return sent
    }

    private fun requireReady() {
        if (!ready) throw UiFailure("unavailable", "服务正在重新连接，请重试")
    }

    private fun requireForeground() {
        if (!resumed) {
            throw UiFailure("unavailable", activity.getString(R.string.return_to_app, activity.getString(R.string.app_name)))
        }
    }

    @Suppress("DEPRECATION")
    private fun requestStart(result: MethodChannel.Result) {
        requireReady()
        requireForeground()
        if (authorization != null) throw UiFailure("busy", "请先完成系统授权")
        if (!snapshot.optBoolean("hasProfile")) throw UiFailure("no_profile", "请先导入配置")
        if (snapshot.optBoolean("running") || snapshot.optString("phase") == "starting") {
            result.success(null)
            return
        }
        startResult = result
        try {
            val permission = VpnService.prepare(activity)
            if (permission == null) {
                authorization = Authorization.CHECK_NOTIFICATIONS
                advanceStart()
            } else {
                authorization = Authorization.VPN
                activity.startActivityForResult(permission, VPN_REQUEST)
            }
        } catch (_: RuntimeException) {
            finishStart("无法请求系统 VPN 授权")
        }
    }

    private fun advanceStart() {
        if (!resumed || !ready || exiting) return
        when (authorization) {
            Authorization.CHECK_NOTIFICATIONS -> requestNotifications()
            Authorization.START -> {
                try {
                    if (VpnService.prepare(activity) != null) finishStart("系统 VPN 授权已失效，请重新开启")
                    else if (!snapshot.optBoolean("hasProfile")) finishStart("请先导入配置")
                    else {
                        if (!snapshot.optBoolean("running") && snapshot.optString("phase") != "starting") client.start()
                        finishStart()
                    }
                } catch (_: RuntimeException) {
                    finishStart("无法启动 VPN")
                }
            }
            else -> Unit
        }
    }

    private fun requestNotifications() {
        val prefs = activity.getSharedPreferences("ui-permissions", Activity.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("asked", false)) {
            authorization = Authorization.NOTIFICATIONS
            prefs.edit().putBoolean("asked", true).apply()
            try {
                activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_REQUEST)
                return
            } catch (_: RuntimeException) {
                // Android permits foreground VPN operation without notification permission.
            }
        }
        authorization = Authorization.START
        advanceStart()
    }

    private fun finishStart(error: String? = null) {
        authorization = null
        val result = startResult
        startResult = null
        if (error == null) result?.success(null)
        else result?.error("vpn", error, null)
        if (!exiting) documents.prompt()
        reconcileRelease()
    }

    private fun requestSecret(result: MethodChannel.Result) {
        requireReady()
        requireForeground()
        if (copyResult != null) throw UiFailure("busy", "请等待当前复制完成")
        if (!snapshot.optBoolean("canCopyControllerSecret")) throw UiFailure("unavailable", "当前没有可复制的控制器密钥")
        copyResult = result
        client.requestControllerSecret(::copiedSecret)
    }

    private fun copiedSecret(secret: String?) {
        val result = copyResult ?: return
        copyResult = null
        if (secret == null || !resumed || exiting) {
            result.error("unavailable", "无法复制控制器密钥，请重试", null)
            return
        }
        try {
            copy("控制器密钥", secret, sensitive = true)
            result.success(null)
        } catch (_: RuntimeException) {
            result.error("android_error", "无法复制控制器密钥，请重试", null)
        }
    }

    private val clipboard get() = activity.getSystemService(ClipboardManager::class.java)

    private fun copy(label: String, value: String, sensitive: Boolean = false) {
        requireForeground()
        val clip = ClipData.newPlainText(label, value)
        if (sensitive) clip.description.extras = PersistableBundle().apply {
            // ClipDescription.EXTRA_IS_SENSITIVE became a public constant on API 33.
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        clipboard.setPrimaryClip(clip)
    }

    private fun exit(result: MethodChannel.Result) {
        requireForeground()
        if (authorization != null || documents.hasPendingWork) {
            throw UiFailure("busy", "请先完成当前系统授权或文件操作")
        }
        exiting = true
        closeProxyPage()
        exitResult = result
        exitGeneration = UiProcessRelease.foregroundGeneration
        documents.pause()
        client.cancelControllerSecretRequest()
        if (copyResult != null) copiedSecret(null)
        drainAttemptFailed = false
        reconcileRelease()
    }

    private fun completeExit() {
        if (exitGeneration != UiProcessRelease.foregroundGeneration) {
            cancelExit("cancelled", "界面已重新打开")
            reconcileRelease()
            return
        }
        exitResult?.success(null)
        exitResult = null
        activity.finishAndReleaseUi()
    }

    private fun cancelExit(code: String, message: String) {
        exiting = false
        exitResult?.error(code, message, null)
        exitResult = null
    }

    private fun background(result: MethodChannel.Result, fallback: String, action: () -> Any?) {
        worker.execute {
            try {
                val value = action()
                activity.runOnUiThread { if (!closed) result.success(value) }
            } catch (e: ProfileException) {
                activity.runOnUiThread { if (!closed) result.error("invalid_argument", e.message, null) }
            } catch (_: RuntimeException) {
                activity.runOnUiThread { if (!closed) result.error("android_error", fallback, null) }
            }
        }
    }

    private companion object {
        const val VPN_REQUEST = 2302
        const val NOTIFICATION_REQUEST = 2303
        const val ACTIVE_PROFILE_CHANGED = "当前配置已切换，请重新打开配置操作"
    }
}

private class UiFailure(val code: String, override val message: String) : RuntimeException(message)

private fun Map<*, *>.text(key: String): String = (this[key] as? String)?.takeIf(String::isNotBlank)
    ?: throw UiFailure("invalid_argument", "缺少参数 $key")

private fun Map<*, *>.optionalProfileText(key: String): String? = if (this[key] == null) null else text(key)

private fun Map<*, *>.integer(key: String): Long = when (val value = this[key]) {
    is Int -> value.toLong()
    is Long -> value
    else -> throw UiFailure("invalid_argument", "参数 $key 必须是整数")
}

private fun Map<*, *>.resourceKind() = text("kind").takeIf { it in setOf("proxy", "rule", "geo") }
    ?: throw UiFailure("invalid_argument", "未知的资源类型")

private fun Map<*, *>.scope() = text("scope").takeIf { it in setOf("all", "allow", "deny") }
    ?: throw UiFailure("invalid_argument", "未知的分应用模式")

private fun Map<*, *>.packages(): List<String> = (this["packages"] as? List<*>)?.map {
    it as? String ?: throw UiFailure("invalid_argument", "分应用名单必须是包名列表")
} ?: throw UiFailure("invalid_argument", "缺少分应用名单")

private inline fun androidAction(message: String, action: () -> Unit) {
    try {
        action()
    } catch (_: RuntimeException) {
        throw UiFailure("android_error", message)
    }
}

private fun Any?.channelValue(): Any? = when (this) {
    null, JSONObject.NULL -> null
    is JSONObject -> keys().asSequence().associateWith { opt(it).channelValue() }
    is JSONArray -> List(length()) { opt(it).channelValue() }
    else -> this
}
