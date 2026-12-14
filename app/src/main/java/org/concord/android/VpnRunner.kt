package org.concord.android

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class VpnRunner : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    private val inbox = Messenger(Handler(main.looper, ::receive))
    private val observers = linkedMapOf<IBinder, Messenger>()
    private val prefs by lazy { getSharedPreferences(INTENT_PREFS, MODE_PRIVATE) }
    private val profiles by lazy { ProfileStore(this, ::pauseProfileForwarding) }
    private val notification by lazy { VpnNotification(this, ::refreshNotification) }
    private val dedicated by lazy {
        val name = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName()
            else File("/proc/self/cmdline").readText().substringBefore('\u0000')
        name == "$packageName:core"
    }

    @Volatile private var requested = RunIntent(false)
    @Volatile private var network: VpnNetwork? = null
    @Volatile private var tunnelRunning = false
    private var lastStartId = 0
    private var work = 0
    private var destroyed = false
    private var retiring = false
    private var retireRequested = false
    private var systemStarted = false
    private var lastState: JSONObject? = null
    private var controllerRevision: String? = null
    private var controllerVersion = 0
    private var trafficWanted = false
    private var rates: Pair<Long, Long>? = null
    private var refreshAt: Long? = null
    private val refresh = Runnable {
        refreshAt = null
        if (requested.running) submit { autoRefresh() }
    }

    // The worker owns the native session and the persisted profile state.
    private var nativeTouched = false
    private var rpc: CoreRpc? = null
    private var sessionTag: Any? = null
    private var eventWatch: Closeable? = null
    private var eventTag: Any? = null
    private var engineWatch: Closeable? = null
    private var trafficWatch: Closeable? = null
    @Volatile private var trafficTag: Any? = null
    private var lastNetwork: VpnNetwork.State? = null
    private var seq = -1L
    private var effective: JSONObject? = null
    private var device: VpnTun? = null
    private var plan: VpnTun.Plan? = null
    private var profileTransition: VpnTun.Plan? = null
    private var profileRecoveryBlocked = false
    private var phase = "stopped"
    private var since = 0L
    private var message = ""
    private val resourcePages = ResourcePages()
    private val proxyPage = ProxyPage()
    private val systemProxyEnabled: Boolean
        get() = VpnSystemProxy.supported && prefs.getBoolean(SYSTEM_PROXY_PREF, true)
    private var systemProxyReason: String? = null
    @Volatile private var offlineResourceCommand = false
    private val diagnostics by lazy {
        val journal = getSharedPreferences("listener_diagnostics", MODE_PRIVATE)
        ListenerDiagnostics(journal.getString("history", null), profiles::listenerWarning) { history ->
            // Stopping the dedicated process must not discard a pending journal write.
            journal.edit().putString("history", history).commit()
        }
    }
    private var attemptedRefresh: Long? = null

    override fun onCreate() {
        super.onCreate()
        owner = this
        val savedError = prefs.getString("error", "").orEmpty()
        submit {
            phase = if (savedError.isEmpty()) "stopped" else "error"
            message = savedError.ifEmpty { prefs.getString("notice", "").orEmpty() }
            publish()
        }
    }

    override fun onBind(intent: Intent): IBinder? = when (intent.action) {
        SERVICE_INTERFACE -> super.onBind(intent)
        VpnIpc.BIND -> inbox.binder
        else -> null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            VpnIpc.START -> startRequested()
            VpnIpc.STOP -> stopRequested()
            SERVICE_INTERFACE -> {
                systemStarted = true
                startRequested()
            }
            null -> if (intent != null || prefs.getBoolean("running", false)) {
                systemStarted = intent != null || prefs.getBoolean("systemStarted", false)
                startRequested()
            } else {
                retireRequested = true
                maybeRetire()
            }
            else -> if (!requested.running) {
                retireRequested = true
                maybeRetire()
            }
        }
        return if (requested.running) START_STICKY else START_NOT_STICKY
    }

    override fun onRevoke() {
        val revoked = requested
        main.post {
            if (!destroyed && (requested === revoked || prepare(this) != null)) {
                stopRequested("系统已撤销 VPN 授权", force = true)
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        requested = RunIntent(false)
        refreshTile()
        main.removeCallbacks(refresh)
        observers.clear()
        proxyPage.close()
        closeForeground()
        if (!retiring) {
            worker.execute {
                stopForwarding()
                closeSession()
                main.post {
                    if (owner === this) {
                        refreshTile()
                        owner = null
                        if (nativeTouched && dedicated) Process.killProcess(Process.myPid())
                    }
                }
            }
        }
        super.onDestroy()
    }

    private fun receive(msg: Message): Boolean {
        if (msg.sendingUid != Process.myUid() || destroyed || retiring) return true
        val client = msg.replyTo ?: return true
        when (msg.what) {
            VpnIpc.OBSERVE -> {
                observers[client.binder] = client
                lastState?.let { send(client, it.toString()) }
                refreshNotification()
            }
            VpnIpc.UNOBSERVE -> {
                observers.remove(client.binder)
                proxyPage.detach(client.binder)
            }
            VpnIpc.STOP_REQUEST -> stopRequested()
            VpnIpc.COPY_CONTROLLER_SECRET -> requestControllerSecret(client, msg.arg1, msg.arg2)
            VpnIpc.DRAIN -> drain(client, msg.arg1)
            VpnIpc.COMMAND -> {
                val id = msg.arg1
                val action = msg.data.getString("action")
                val args = runCatching { JSONObject(msg.data.getString("args") ?: "{}") }.getOrNull()
                when {
                    action == "proxyVisibility" && args != null -> replyCommand(client, id, proxyPage.visibility(client.binder, args))
                    action.isNullOrBlank() || args == null -> replyCommand(client, id, "无效的配置操作")
                    action == "previewScope" && id == 0 -> submit { previewScope(client, args.optString("uri")) }
                    else -> submit { executeCommand(client, id, action, args) }
                }
            }
        }
        return true
    }

    private fun executeCommand(client: Messenger, id: Int, action: String, args: JSONObject) {
        var json: String? = null
        val error = try {
            when (action) {
                "resourcesPage" -> {
                    json = resourcesPage(args).toString()
                    null
                }
                "clearListenerHistory" -> {
                    diagnostics.clearHistory()
                    publish()
                    null
                }
                "setSystemProxy" -> setSystemProxy(args)
                in ProxyPage.commands -> {
                    val core = rpc?.takeIf { proxyPageAvailable() }
                    json = proxyPage.command(
                        client.binder, action, args, core, profiles.summary().optString("mode"),
                        { session -> profiles.syncSnapshot(session.call("config.general")) },
                    ).toString()
                    null
                }
                else -> command(action, args)
            }
        } catch (e: Exception) {
            failure(e, "无法完成配置操作")
        } catch (_: LinkageError) {
            "无法加载 Concord 核心库"
        }
        if (id != 0) main.post { replyCommand(client, id, error, json) }
    }

    private fun replyCommand(client: Messenger, id: Int, error: String?, json: String? = null) {
        if (id == 0 || destroyed || retiring) return
        try {
            client.send(VpnIpc.commandResult(id, error, json))
        } catch (_: RemoteException) {
            observers.remove(client.binder)
            proxyPage.detach(client.binder)
        }
    }

    private fun startRequested() {
        if (destroyed || retiring || requested.running) return
        val turn = RunIntent(true)
        requested = turn
        retireRequested = false
        try {
            check(dedicated) { "VPN 服务必须运行在专用核心进程" }
            check(prepare(this) == null) {
                getString(R.string.vpn_permission_required, getString(R.string.app_name))
            }
            check(prefs.edit().putBoolean("running", true).putBoolean("systemStarted", systemStarted)
                .remove("error").remove("notice").commit()) {
                "无法保存 VPN 启动状态"
            }
            notification.start()
            if (network == null) network = VpnNetwork(this, main, ::networkChanged)
        } catch (e: Exception) {
            stopRequested(failure(e, "无法启动 VPN"), force = true)
            return
        }
        refreshTile()
        submit { if (requested === turn) startVpn(turn) }
    }

    @SuppressLint("ApplySharedPref") // The stopped intent must survive exiting the core process.
    private fun stopRequested(error: String = "", force: Boolean = false) {
        if (destroyed || retiring) return
        if (!force && alwaysOn()) {
            submit {
                message = "请在系统 VPN 设置中关闭始终开启的 VPN"
                publish()
            }
            return
        }
        val turn = RunIntent(false)
        requested = turn
        prefs.edit().putBoolean("running", false).remove("systemStarted").remove("notice").apply {
            if (error.isEmpty()) remove("error") else putString("error", error)
        }.commit()
        systemStarted = false
        retireRequested = true
        refreshTile()
        main.removeCallbacks(refresh)
        submit {
            if (requested !== turn) return@submit
            stopForwarding()
            if (requested !== turn) return@submit
            phase = if (error.isEmpty()) "stopped" else "error"
            message = error
            publish()
        }
    }

    private fun submit(task: () -> Unit) {
        work++
        worker.execute {
            try {
                task()
            } finally {
                main.post {
                    work--
                    maybeRetire()
                }
            }
        }
    }

    private fun maybeRetire() {
        if (requested.running || destroyed || retiring || work != 0 || !retireRequested) return
        // An explicit start still in ActivityManager's queue wins before the old process can exit.
        if (lastStartId != 0 && !stopSelfResult(lastStartId)) return
        retiring = true
        closeForeground()
        closeSession()
        // updateTile reaches SystemUI synchronously while its passive tile is listening.
        refreshTile()
        if (nativeTouched && owner === this && dedicated) {
            // Closing FFI sessions leaves provider tasks alive. Android rebinds surviving UI clients.
            Process.killProcess(Process.myPid())
        } else {
            retiring = false
            retireRequested = false
            lastStartId = 0
        }
    }

    private fun startVpn(turn: RunIntent, retry: Boolean = false) {
        if (!retry) diagnostics.reset()
        phase = "starting"
        message = ""
        attemptedRefresh = null
        publish()
        try {
            val core = openSession()
            if (requested !== turn) return
            updateNetwork(core)
            if (effective != null) syncSnapshot(core)
            if (requested !== turn) return
            val config = if (retry) {
                val current = readEngineState(core)
                val stillFailed = diagnostics.finishRetryWait()
                if (requested !== turn) return
                if (current && stillFailed) profiles.apply(core) else checkNotNull(effective)
            } else profiles.apply(core)
            effective = config
            val general = syncSnapshot(core)
            if (requested !== turn) return
            // DNS is opened by config.apply, not engine.start. Retry only before the TUN exists.
            if (!retry && device == null && readEngineState(core) && diagnostics.scheduleDnsRetry()) {
                val serial = profiles.applySerial
                publish()
                main.postDelayed({
                    if (!destroyed && !retiring && requested === turn) submit {
                        if (requested === turn && rpc === core && phase == "starting" && device == null) {
                            if (profiles.applySerial == serial) startVpn(turn, retry = true)
                            else startVpn(turn)
                        }
                    }
                }, DNS_RETRY_DELAY_MS)
                return
            }
            val next = VpnTun.plan(config, general.optBoolean("ipv6", true), packageManager)
            if (requested !== turn) return
            installWithSystemProxy(core, next, general, startListeners = true)
            if (requested !== turn) return
            since = System.currentTimeMillis()
            phase = "running"
            readEngineState(core)
            readResources(core)
            publish()
        } catch (e: Exception) {
            terminal(turn, failure(e, "无法建立 VPN"))
        } catch (_: LinkageError) {
            terminal(turn, "无法加载 Concord 核心库")
        }
    }

    private fun readEngineState(core: CoreRpc): Boolean {
        val status = runCatching { core.snapshot("engine.state") }.getOrNull() ?: return false
        diagnostics.update(status)
        return true
    }

    private fun watchEngine(core: CoreRpc) {
        val previous = engineWatch
        engineWatch = core.watch("engine.state", JSONObject()) { data ->
            dispatchCore {
                if (rpc !== core) return@dispatchCore
                if (data.optBoolean("resync")) {
                    watchEngine(core)
                    return@dispatchCore
                }
                if (effective == null || phase != "running") return@dispatchCore
                // Events can queue behind a profile switch or a DNS retry. Read the current result.
                val before = VpnSystemProxy.listenerFaults(diagnostics.faults)
                if (!readEngineState(core)) diagnostics.update(data)
                if (systemProxyEnabled && plan != null && before != VpnSystemProxy.listenerFaults(diagnostics.faults)) {
                    applyGeneral(core, core.call("config.general"))
                }
                publish()
            }
        }
        previous?.close()
    }

    private fun openSession(): CoreRpc {
        rpc?.let { return it }
        check(dedicated) { "VPN 服务必须运行在专用核心进程" }
        nativeTouched = true
        val tag = Any()
        try {
            sessionTag = tag
            val core = CoreRpc(this, onUnexpectedClose = { sessionLost(tag) })
            rpc = core
            val hello = core.call("core.hello", JSONObject()
                .put("protocol", JSONObject().put("min", 1).put("max", 1))
                .put("client", JSONObject().put("name", "Concord Android").put("version", "1.0")))
            check(hello.optInt("protocol") == 1) { "Concord 核心协议版本不匹配" }
            core.call("core.init", JSONObject().put("home", profiles.home.absolutePath).put("sdkInt", Build.VERSION.SDK_INT))
            subscribeEvents(core)
            watchEngine(core)
            return core
        } catch (e: Throwable) {
            closeSession()
            throw e
        }
    }

    private fun sessionLost(tag: Any) {
        main.post {
            if (destroyed || retiring) return@post
            submit {
                if (sessionTag !== tag) return@submit
                val turn = requested
                if (turn.running && (profileRecoveryBlocked || profileTransition != null)) {
                    closeSession()
                    if (!profileRecoveryBlocked) holdProfileError("与 Concord 核心的连接已中断")
                } else {
                    stopForwarding(persist = false)
                    closeSession()
                    if (turn.running) terminal(turn, "与 Concord 核心的连接已中断")
                }
            }
        }
    }

    private fun subscribeEvents(core: CoreRpc) {
        val previous = eventWatch
        val tag = Any()
        eventWatch = core.watch("events.watch", JSONObject().put("state", true)) { data ->
            dispatchCore { if (eventTag === tag && rpc === core) handleEvent(core, data) }
        }
        eventTag = tag
        previous?.close()
    }

    private fun dispatchCore(action: () -> Unit) {
        // An offline command consumes its own events while the worker waits for geo downloads.
        if (offlineResourceCommand) return
        val consumed = CountDownLatch(1)
        main.post {
            val turn = requested
            if (destroyed || retiring || !turn.running || offlineResourceCommand) consumed.countDown()
            else submit {
                try {
                    if (requested === turn) action()
                } catch (e: Exception) {
                    terminal(turn, failure(e, "无法同步核心状态"))
                } finally {
                    consumed.countDown()
                }
            }
        }
        try {
            consumed.await()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun handleEvent(core: CoreRpc, data: JSONObject) {
        if (data.optBoolean("resync")) {
            subscribeEvents(core)
            if (effective != null) {
                proxyPage.invalidate()
                applyGeneral(core, syncSnapshot(core))
                profiles.resyncResources()
                readResources(core)
                publish()
            }
            return
        }
        if (effective == null || !requested.running) return
        when (data.optString("type")) {
            "stateChanged" -> {
                val next = data.getLong("seq")
                if (next <= seq) return
                val change = data.getJSONObject("change")
                if (change.optString("type") == "applied") {
                    proxyPage.invalidate()
                    applyGeneral(core, syncSnapshot(core))
                } else {
                    profiles.onCoreState(data)
                    seq = next
                    if (change.has("ipv6") || change.has("mixedPort") || change.has("allowLan") ||
                        change.has("authentication")) {
                        applyGeneral(core, syncSnapshot(core))
                    }
                }
            }
            "resourceUpdate" -> {
                if (!profiles.onResourceEvent(data)) return
                if (data.optString("phase") != "updating") readResources(core)
            }
            else -> return
        }
        publish()
    }

    private fun syncSnapshot(core: CoreRpc): JSONObject = core.call("config.general").also {
        effective?.let { config -> diagnostics.configure(config, it) }
        profiles.syncSnapshot(it)
        seq = it.getLong("seq")
    }

    private fun applyGeneral(core: CoreRpc, general: JSONObject) {
        val current = plan ?: return
        val config = effective ?: return
        val ipv6 = general.optBoolean("ipv6", true)
        val previousIpv6 = current.settings.addresses.any { it.ip.address.size == 16 }
        if (ipv6 == previousIpv6 && !systemProxyEnabled && current.settings.httpProxyPort == null) return
        try {
            val next = if (ipv6 == previousIpv6) current else VpnTun.plan(config, ipv6, packageManager)
            installWithSystemProxy(core, next, general)
        } catch (e: Exception) {
            if (ipv6 != previousIpv6) {
                core.call("config.patch", JSONObject().put("ipv6", previousIpv6))
                installWithSystemProxy(core, current, syncSnapshot(core), announce = false)
                message = "无法修改 VPN 的 IPv6 设置，已恢复原设置"
            } else {
                recoverProxyChange(core, current)
                systemProxyReason = "无法更新 Android VPN 的系统代理"
            }
        }
        phase = "running"
    }

    private fun installWithSystemProxy(
        core: CoreRpc,
        base: VpnTun.Plan,
        general: JSONObject,
        enabled: Boolean = systemProxyEnabled,
        startListeners: Boolean = false,
        announce: Boolean = true,
    ) {
        val endpoint = if (enabled) VpnSystemProxy.select(core, general, startListeners)
            else VpnSystemProxy.Endpoint()
        val port = endpoint.port
        if (port != null) {
            try {
                install(core, base.withHttpProxy(port), announce)
                systemProxyReason = null
                return
            } catch (_: Exception) {
                install(core, base.withHttpProxy(null), announce)
                systemProxyReason = "Android 未能应用系统代理，VPN 已继续运行"
                return
            }
        }
        install(core, base.withHttpProxy(null), announce)
        systemProxyReason = endpoint.reason
    }

    private fun recoverProxyChange(core: CoreRpc, previous: VpnTun.Plan) {
        try {
            install(core, previous, announce = false)
        } catch (_: Exception) {
            install(core, previous.withHttpProxy(null), announce = false)
        }
    }

    @SuppressLint("ApplySharedPref") // The offline preference must survive core process exit.
    private fun setSystemProxy(args: JSONObject): String? {
        if (!VpnSystemProxy.supported) return "Android 10 以下不支持 VPN 系统代理"
        val enabled = args.opt("enabled") as? Boolean ?: return "无效的系统代理设置"
        val before = systemProxyEnabled
        val previousReason = systemProxyReason
        val turn = requested
        val current = plan?.takeIf { turn.running && phase == "running" }
        val core = rpc
        try {
            if (current != null && core != null) {
                if (enabled || before) {
                    val general = if (enabled) core.call("config.general") else JSONObject()
                    installWithSystemProxy(core, current, general, enabled = enabled)
                }
                phase = "running"
            }
            if (enabled != before && !prefs.edit().putBoolean(SYSTEM_PROXY_PREF, enabled).commit()) {
                prefs.edit().putBoolean(SYSTEM_PROXY_PREF, before).commit()
                throw IllegalStateException("无法保存系统代理设置")
            }
        } catch (e: Exception) {
            if (current != null && core != null) {
                try {
                    recoverProxyChange(core, current)
                    phase = "running"
                    systemProxyReason = if (plan == current) previousReason else "VPN 已恢复，无法恢复原系统代理"
                } catch (_: Exception) {
                    terminal(turn, "无法恢复原 VPN 接口")
                    return "无法恢复原 VPN 接口"
                }
            }
            publish()
            return failure(e, "无法更新 Android VPN 的系统代理")
        }
        publish()
        return null
    }

    private fun systemProxyState(): JSONObject {
        val enabled = systemProxyEnabled
        val running = requested.running && phase == "running" && profileTransition == null
        val reason = when {
            !VpnSystemProxy.supported -> "Android 10 以下不支持 VPN 系统代理"
            running && enabled -> systemProxyReason
            else -> null
        }
        val port = plan?.settings?.httpProxyPort?.takeIf { running && enabled && reason == null }
        return JSONObject().put("supported", VpnSystemProxy.supported).put("enabled", enabled)
            .put("active", port != null).put("port", port ?: JSONObject.NULL).put("reason", reason ?: JSONObject.NULL)
    }

    private fun install(core: CoreRpc, next: VpnTun.Plan, announce: Boolean = true) {
        if (next == plan && profileTransition == null) return
        if (announce && since != 0L && phase != "starting") {
            phase = "starting"
            publish()
        }
        establishDevice(next)
        plan = null
        checkNotNull(device).start(core, next)
        plan = next
        tunnelChanged(true)
    }

    private fun establishDevice(next: VpnTun.Plan) {
        if (device?.settings == next.settings) return
        val previous = device
        device = next.establish(this)
        plan = null
        tunnelChanged(false)
        runCatching { previous?.close() }
    }

    @SuppressLint("ApplySharedPref") // Offline feedback stays available on the next bind after process exit.
    private fun command(action: String, args: JSONObject): String? {
        val turn = requested
        if (turn.running && profileRecoveryBlocked) return message
        val transitioning = turn.running || device != null || phase == "starting"
        if (!turn.running && device != null) stopForwarding()
        val running = device != null && plan != null
        var configuredBefore: Long? = null
        message = ""
        if (action != "refreshProfile" || !args.optBoolean("automatic")) attemptedRefresh = null
        offlineResourceCommand = !running && action in setOf(
            "resourceUpdate", "resourceUpdateAll", "resourceFile", "providerUpdate", "providerFile"
        )
        try {
            configuredBefore = profiles.applySerial
            if (action == "deleteProfile" && (transitioning || requested.running) &&
                args.profileText("profileId") == profiles.activeId) {
                throw ProfileException("VPN 运行或启停时无法删除当前配置，请先切换或断开 VPN")
            }
            val core = openSession()
            if (running) syncSnapshot(core)
            val changed = profiles.command(action, args, core, running)
            if (running) {
                if (requested.running) {
                    if (changed == null) applyGeneral(core, syncSnapshot(core)) else finishChange(core, changed)
                } else if (changed != null) {
                    try {
                        profiles.finishChange(core, true)
                    } catch (failure: Exception) {
                        profiles.finishChange(core, false)
                        throw failure
                    }
                }
            }
            profiles.commandNotice?.let { message = listOf(message, it).filter(String::isNotBlank).joinToString(" · ") }
            readResources(core)
            if (!running && phase == "error") phase = "stopped"
        } catch (e: ProfileRecoveryException) {
            if (profileTransition != null && requested.running) return holdProfileError(failure(e, "恢复配置失败"))
            stopForwarding(persist = false)
            val error = failure(e, "恢复配置失败，VPN 已关闭")
            terminal(turn, error)
            return error
        } catch (e: Exception) {
            val previous = profileTransition
            if (previous != null && requested.running) {
                try {
                    val core = checkNotNull(rpc)
                    installWithSystemProxy(core, previous, syncSnapshot(core), startListeners = true, announce = false)
                    profileTransition = null
                } catch (_: Exception) {
                    return holdProfileError("无法恢复原 VPN 接口")
                }
            }
            message = failure(e, "无法完成配置操作")
        } catch (_: LinkageError) {
            if (profileTransition != null && requested.running) return holdProfileError("无法加载 Concord 核心库")
            message = "无法加载 Concord 核心库"
        } finally {
            offlineResourceCommand = false
            if (running && effective != null && configuredBefore != null &&
                configuredBefore != profiles.applySerial && requested.running) {
                // A provider event has a name but carries no profile identifier.
                runCatching { rpc?.let(::subscribeEvents) }
            }
        }
        publish()
        if (!running) {
            val notice = message
            val clearError = phase == "stopped"
            main.post {
                if (!requested.running) {
                    prefs.edit().putString("notice", notice).apply { if (clearError) remove("error") }.commit()
                    retireRequested = true
                }
            }
        }
        return message.ifEmpty { null }
    }

    private fun resourcesPage(args: JSONObject): JSONObject = resourcePages.page(
        args.optLong("resourceVersion", -1), args.optInt("offset", -1), args.profileText("profileId")
    )

    private fun previewScope(client: Messenger, uri: String) {
        var preview: JSONObject? = null
        var error = ""
        try {
            preview = profiles.previewScope(openSession(), uri)
        } catch (e: Exception) {
            error = failure(e, "无法预览分应用名单")
        } catch (_: LinkageError) {
            error = "无法加载 Concord 核心库"
        }
        main.post {
            val state = JSONObject(lastState?.toString() ?: "{}")
                .put("scopePreviewUri", uri)
                .put("scopePreview", preview ?: JSONObject.NULL)
                .put("message", error)
            send(client, state.toString())
            if (!requested.running) retireRequested = true
        }
    }

    private fun drain(client: Messenger, id: Int) {
        submit {
            main.post {
                if (!destroyed && !retiring) {
                    try {
                        client.send(Message.obtain(null, VpnIpc.DRAINED, id, 0))
                    } catch (_: RemoteException) {
                        observers.remove(client.binder)
                        proxyPage.detach(client.binder)
                    }
                }
            }
        }
    }

    private fun requestControllerSecret(client: Messenger, version: Int, id: Int) {
        val revision = controllerRevision
        if (revision == null || version != controllerVersion) {
            replyControllerSecret(client, id, null)
            return
        }
        submit {
            val secret = runCatching { profiles.generatedControllerSecret(revision) }.getOrNull()
            main.post {
                if (!destroyed && !retiring) {
                    replyControllerSecret(client, id, secret.takeIf { version == controllerVersion })
                }
            }
        }
    }

    private fun replyControllerSecret(client: Messenger, id: Int, secret: String?) {
        val reply = Message.obtain(null, VpnIpc.CONTROLLER_SECRET_RESULT, id, 0).apply {
            if (secret != null) data.putString("secret", secret)
        }
        try {
            client.send(reply)
        } catch (_: RemoteException) {
            observers.remove(client.binder)
            proxyPage.detach(client.binder)
        }
    }

    private fun pauseProfileForwarding(core: CoreRpc) {
        proxyPage.invalidate()
        profileTransition = checkNotNull(plan)
        publish()
        try {
            core.call("tun.stop")
        } catch (_: Exception) {
            throw ProfileException("无法暂停 VPN 转发，已保留当前配置")
        }
    }

    private fun holdProfileError(error: String): String {
        runCatching { rpc?.call("tun.stop") }
        runCatching { profileTransition?.withHttpProxy(null)?.let(::establishDevice) }
        profiles.abandonChange()
        effective = null
        diagnostics.reset()
        profileRecoveryBlocked = true
        tunnelChanged(device != null)
        phase = "error"
        message = "$error · VPN 仍接管流量，请关闭 VPN 后重试"
        publish()
        return message
    }

    private fun finishChange(core: CoreRpc, changed: JSONObject) {
        val previous = checkNotNull(plan)
        val previousId = profiles.activeId
        val (appliedGeneral, appliedSeq) = try {
            val general = core.call("config.general")
            val nextSeq = general.getLong("seq")
            val next = VpnTun.plan(changed, general.optBoolean("ipv6", true), packageManager)
            installWithSystemProxy(core, next, general, startListeners = profileTransition != null, announce = false)
            profiles.finishChange(core, true)
            general to nextSeq
        } catch (e: Exception) {
            try {
                if (profileTransition != null) {
                    core.call("tun.stop")
                    establishDevice(previous.withHttpProxy(null))
                }
                val restored = checkNotNull(profiles.finishChange(core, false))
                installWithSystemProxy(core, previous, syncSnapshot(core), startListeners = profileTransition != null, announce = false)
                effective = restored
                profileTransition = null
                phase = "running"
                message = failure(e, "无法更新 VPN 接口，已恢复原配置")
                return
            } catch (_: Exception) {
                throw ProfileRecoveryException("无法恢复原 VPN 配置")
            }
        }
        profileTransition = null
        effective = changed
        phase = "running"
        seq = appliedSeq
        if (profiles.activeId != previousId) diagnostics.reset()
        diagnostics.configure(changed, appliedGeneral)
        readEngineState(core)
    }

    private fun autoRefresh() {
        if (phase != "running" || !requested.running) return
        val due = profiles.nextAutoRefreshAt() ?: return
        if (due == attemptedRefresh) return
        if (due <= System.currentTimeMillis()) {
            attemptedRefresh = due
            command("refreshProfile", JSONObject().put("automatic", true))
        } else publish()
    }

    private fun networkChanged() {
        val turn = requested
        if (network == null || !turn.running) return
        submit {
            if (requested === turn && !profileRecoveryBlocked) rpc?.let { core ->
                try {
                    updateNetwork(core)
                } catch (e: Exception) {
                    terminal(turn, failure(e, "无法同步系统网络"))
                }
            }
        }
    }

    private fun updateNetwork(core: CoreRpc) {
        val current = network?.state ?: return
        if (current != lastNetwork) {
            core.call("network.update", current.params(lastNetwork))
            lastNetwork = current
        }
    }

    private fun readResources(core: CoreRpc) {
        runCatching { profiles.syncResources(core) }
    }

    private fun stopForwarding(persist: Boolean = true) {
        proxyPage.invalidate()
        systemProxyReason = null
        val core = rpc
        trafficTag = null
        runCatching { trafficWatch?.close() }
        trafficWatch = null
        if (core != null) {
            runCatching { core.call("config.patch", JSONObject().put("externalController", "")) }
            runCatching { core.call("tun.stop") }
        }
        runCatching { device?.close() }
        tunnelChanged(false)
        if (persist && core != null && effective != null) runCatching { syncSnapshot(core) }
        if (profileTransition != null) profiles.abandonChange()
        device = null
        plan = null
        profileTransition = null
        profileRecoveryBlocked = false
        since = 0L
        effective = null
        diagnostics.reset()
        attemptedRefresh = null
    }

    private fun closeSession() {
        proxyPage.invalidate()
        sessionTag = null
        runCatching { eventWatch?.close() }
        runCatching { engineWatch?.close() }
        runCatching { rpc?.close() }
        eventWatch = null
        eventTag = null
        engineWatch = null
        rpc = null
    }

    private fun closeForeground() {
        runCatching { network?.close() }
        network = null
        runCatching { notification.close() }
        trafficWanted = false
        rates = null
    }

    private fun tunnelChanged(running: Boolean) {
        if (tunnelRunning == running) return
        tunnelRunning = running
        main.post {
            refreshTile()
            if (!destroyed && !retiring) refreshNotification()
        }
    }

    private fun refreshTile() {
        if (owner === this) ConcordTile.updateListeningTile()
    }

    private fun refreshNotification() {
        val state = lastState ?: return
        val current = when {
            !requested.running -> "stopped"
            tunnelRunning && state.optString("phase") == "running" -> "running"
            else -> "starting"
        }
        val visible = requested.running && current == "running" && notification.visible()
        if (trafficWanted != visible) {
            trafficWanted = visible
            if (!visible) rates = null
            submit { updateTrafficWatch(visible) }
        }
        notification.update(current, state.optString("mode"), if (visible) rates else null)
    }

    private fun updateTrafficWatch(visible: Boolean) {
        if (!visible) {
            trafficTag = null
            trafficWatch?.close()
            trafficWatch = null
            return
        }
        val core = rpc ?: return
        if (trafficWatch != null || phase != "running" || !requested.running) return
        val tag = Any()
        trafficTag = tag
        trafficWatch = runCatching {
            core.watch("traffic.watch", JSONObject()) { data ->
                main.post {
                    if (trafficTag !== tag || destroyed || retiring) return@post
                    rates = data.optLong("up") to data.optLong("down")
                    refreshNotification()
                }
            }
        }.getOrNull()
    }

    private fun alwaysOn(): Boolean = if (Build.VERSION.SDK_INT >= 29) isAlwaysOn else systemStarted

    private fun proxyPageAvailable() = requested.running && phase == "running" &&
        rpc != null && plan != null && effective != null && profileTransition == null

    private fun publish() {
        val state = runCatching { profiles.summary() }.getOrElse { JSONObject().put("hasProfile", false) }
        val warnings = profiles.displayWarnings(state.optJSONArray("warnings"), diagnostics.faults)
        val resources = resourcePages.first(state.profileText("profileId"), state.optJSONArray("resources") ?: JSONArray())
        state.put("running", phase == "running" || profileRecoveryBlocked).put("phase", phase).put("message", message)
            .put("warnings", warnings).put("since", since)
            .put("listeners", diagnostics.snapshot(phase))
        state.put("systemProxy", systemProxyState())
        state.put("proxyEpoch", proxyPage.epoch(state.optString("mode"), proxyPageAvailable()))
        for (key in resources.keys()) state.put(key, resources.get(key))
        val due = if (phase == "running") profiles.nextAutoRefreshAt()?.takeUnless { it == attemptedRefresh } else null
        val revision = if (state.optBoolean("canCopyControllerSecret")) profiles.generatedControllerRevision else null
        main.post { if (!destroyed && !retiring) deliver(state, due, revision) }
    }

    private fun deliver(state: JSONObject, due: Long?, revision: String?) {
        val old = lastState
        val revisionChanged = revision != controllerRevision
        if (revisionChanged) {
            // A switch can leave the visible summary identical. Only send a serial over Binder.
            controllerRevision = revision
            controllerVersion++
        }
        state.put("alwaysOn", alwaysOn())
        if (revisionChanged || state.toString() != old?.toString()) {
            lastState = state
            val json = state.toString()
            observers.values.toList().forEach { send(it, json) }
        }
        if (due != refreshAt) {
            refreshAt = due
            main.removeCallbacks(refresh)
            if (due != null && requested.running) main.postDelayed(refresh, (due - System.currentTimeMillis()).coerceAtLeast(0L))
        }
        refreshNotification()
    }

    private fun send(client: Messenger, json: String) {
        try {
            client.send(VpnIpc.state(json, controllerVersion))
        } catch (_: RemoteException) {
            observers.remove(client.binder)
            proxyPage.detach(client.binder)
        }
    }

    private fun terminal(turn: RunIntent, error: String) {
        main.post { if (requested === turn) stopRequested(error, force = true) }
    }

    private fun failure(e: Exception, fallback: String): String = when (e) {
        is ProfileException, is ProfileRecoveryException, is IllegalStateException, is IllegalArgumentException -> e.message ?: fallback
        else -> fallback
    }

    private class RunIntent(val running: Boolean)

    companion object {
        // One short grace period for another process to release a port, without delaying healthy starts.
        private const val DNS_RETRY_DELAY_MS = 1_000L
        private const val INTENT_PREFS = "vpn_intent"
        private const val SYSTEM_PROXY_PREF = "systemProxyEnabled"
        private val worker = Executors.newSingleThreadExecutor { Thread(it, "Concord VPN") }
        private var owner: VpnRunner? = null

        internal fun tileStatus(context: Context): ConcordTile.Status {
            val runner = owner
            val startingOrRunning = runner?.requested?.running == true
            return when {
                runner?.tunnelRunning == true -> if (startingOrRunning) ConcordTile.Status.RUNNING else ConcordTile.Status.STOPPING
                startingOrRunning -> ConcordTile.Status.STARTING
                !context.getSharedPreferences(INTENT_PREFS, MODE_PRIVATE).getString("error", "").isNullOrEmpty() -> ConcordTile.Status.ERROR
                else -> ConcordTile.Status.STOPPED
            }
        }

        internal fun stopFromTile(openSettings: () -> Unit): Boolean {
            val runner = owner ?: return false
            if (!runner.requested.running || runner.destroyed || runner.retiring) return false
            if (runner.alwaysOn()) openSettings() else runner.stopRequested()
            return true
        }

        internal fun checkTileProfile(context: Context, onReady: (Boolean) -> Unit) {
            val runner = owner?.takeUnless { it.destroyed || it.retiring }
            val main = Handler(Looper.getMainLooper())
            val checkProfile: () -> Unit = {
                val ready = runCatching {
                    val profiles = runner?.profiles ?: ProfileStore(context.applicationContext)
                    profiles.summary().optBoolean("hasProfile")
                }.getOrDefault(false)
                main.post { onReady(ready) }
            }
            if (runner == null) worker.execute(checkProfile) else runner.submit(checkProfile)
        }
    }
}
