package org.concord.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStreamReader
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

class ProfileStore(val context: Context, private val beforeActiveApply: (CoreRpc) -> Unit = {}) {
    private val storage = ProfileStorage(context)
    val home: File = storage.home
    private val scopes = ScopeStore(context)
    private val subscriptions = ProfileSubscription(context)
    private var library = ProfileLibrary(storage.read(), storage::updatedAt)
    private val saved: JSONObject? get() = library.active
    internal val activeId: String? get() = library.activeId
    private var seq = -1L
    private var liveSelection = JSONObject()
    private var activeScope: AppScope? = null
    private var configuredRevision: String? = null
    private var configuredSession: CoreRpc? = null
    private val resourceState = ProfileResources(storage)
    private var pending: Change? = null
    private var lastRefreshAttempt: Pair<String, Long>? = null
    internal var commandNotice: String? = null
        private set
    internal var applySerial = 0L
        private set
    private var secret = ""

    internal val generatedControllerRevision: String?
        get() = saved?.takeIf { it.has("nodeCache") }?.profileText("revision")

    internal fun generatedControllerSecret(revision: String): String? {
        val profile = saved ?: return null
        if (generatedControllerRevision != revision) return null
        return JSONObject(original(profile).readText()).profileText("secret")?.takeIf(String::isNotBlank)
    }

    fun summary(): JSONObject {
        val profile = saved
        profile?.let(resourceState::readLegacy)
        val scope = profile?.let(::desiredScope) ?: AppScope("all", emptyList())
        return scope.json().put("hasProfile", profile != null).put("profileId", library.activeId)
            .put("profiles", library.snapshot { displayName(it, null) }).put("profileOrder", JSONArray(library.order))
            .put("name", profile?.let { displayName(it.optString("name"), null) }.orEmpty())
            .put("source", profile?.let(::sourceLabel).orEmpty()).put("mode", profile?.let(::mode) ?: "rule")
            .put("hasSubscription", profile?.has("url") == true)
            .put("followYaml", profile?.optJSONObject("localScope") == null)
            .put("yamlScope", profile?.optJSONObject("yamlScope")?.copyProfileJson())
            .put("controller", profile?.optString("controller").orEmpty())
            .put("canCopyControllerSecret", generatedControllerRevision != null)
            .put("autoUpdate", profile?.optBoolean("autoUpdate") ?: false)
            .put("warnings", JSONArray(profile?.optJSONArray("warnings")?.toString() ?: "[]"))
            .put("resources", resourceState.snapshot(profile))
    }

    // Engine faults belong to the current snapshot only. Never save them with the profile's warnings.
    internal fun displayWarnings(values: JSONArray?, faults: JSONArray): JSONArray {
        val messages = linkedSetOf<String>()
        for (i in 0 until (values?.length() ?: 0)) {
            val text = when (val warning = values?.opt(i)) {
                is JSONObject -> warning.profileText("message")
                is String -> warning
                else -> null
            }
            if (!text.isNullOrBlank()) messages.add(text)
        }
        for (i in 0 until faults.length()) {
            val fault = faults.optJSONObject(i) ?: continue
            messages.add(listenerWarning(fault))
        }
        return JSONArray(messages)
    }

    internal fun listenerWarning(fault: JSONObject): String {
        fun field(key: String) = fault.profileText(key)?.trim()?.takeIf(String::isNotEmpty)
        val title = when (val service = field("service")) {
            "dns" -> "DNS 监听失败"
            null -> "核心监听未就绪"
            else -> "核心监听未就绪 · $service"
        }
        val reason = when (val code = field("reason")) {
            "address_in_use" -> "监听地址已被占用（$code）"
            "address_not_available" -> "监听地址不可用（$code）"
            "permission_denied" -> "系统拒绝了监听权限（$code）"
            "other" -> "其他错误（$code）"
            else -> code
        }
        val summary = listOfNotNull(title, field("name"), field("address"), reason).joinToString(" · ")
        return sanitize(listOfNotNull(summary, field("message")).joinToString("\n"), secret)
    }

    fun apply(rpc: CoreRpc): JSONObject {
        check(pending == null)
        val profile = requireProfile().copyProfileJson()
        val config = inspect(rpc, original(profile)).getJSONObject("config")
        profile.put("resources", ProfileResources.declared(config)).remove("providers")
        val scope = scopes.effective(desiredScope(profile))
        configure(rpc, config, profile, true)
        commit(profile)
        activeScope = scope
        return effectiveConfig(config, profile, scope)
    }

    fun command(action: String, args: JSONObject, rpc: CoreRpc, running: Boolean): JSONObject? {
        check(pending == null)
        commandNotice = null
        return when (action) {
            "importFile", "addProfileFile" -> if (replayedAdd(args)) null else importFile(rpc, args, null, running)
            "importUrl", "addProfileUrl" -> if (replayedAdd(args)) null else {
                val url = subscriptions.url(args.profileText("url").orEmpty())
                receive(rpc, url, null, running, requestId(args))
            }
            "replaceProfileFile" -> importFile(rpc, args, target(args), running)
            "selectProfile" -> select(rpc, target(args), running)
            "refreshProfile" -> refresh(rpc, if (args.has("profileId")) target(args) else requireProfile(), running)
            "refreshAllProfiles" -> refreshAll(rpc, running)
            "deleteProfile" -> {
                delete(rpc, target(args), running)
                null
            }
            "saveProfileOrder" -> {
                val previousIds = if (args.has("previousIds")) args.optJSONArray("previousIds")
                    ?: throw ProfileException("原配置顺序无效") else null
                save(library.reorder(args.optJSONArray("ids"), previousIds))
                null
            }
            "exportProfile" -> {
                storage.exportDocument(args, document(target(args)))
                null
            }
            "setAutoUpdate" -> {
                val profile = activeTarget(args)
                if (!profile.has("url")) throw ProfileException("当前配置没有订阅链接")
                val enabled = args.opt("enabled") as? Boolean ?: throw ProfileException("缺少自动刷新设置")
                if (enabled && (profile.has("nodeCache") || profile.optBoolean("localVersion"))) {
                    throw ProfileException(if (profile.optBoolean("localVersion")) "当前使用文件替换的版本，请先手动刷新配置" else "节点订阅由代理源自动更新")
                }
                commit(profile.copyProfileJson().put("autoUpdate", enabled))
                null
            }
            "scope" -> {
                activeTarget(args)
                changeScope(rpc, if (args.optBoolean("followYaml")) null else scopes.fromArgs(args), running)
            }
            "importScope" -> {
                activeTarget(args)
                changeScope(rpc, readScope(rpc, args), running)
            }
            "exportScope" -> {
                storage.writeDocument(args, desiredScope(activeTarget(args)).document())
                null
            }
            "providerFile", "providerUpdate" -> {
                val resource = args.copyProfileJson().put("kind", "proxy")
                resourceCommand(if (action == "providerFile") "resourceFile" else "resourceUpdate", resource, rpc, running)
                null
            }
            "resourceUpdate", "resourceUpdateAll", "resourceFile" -> {
                resourceCommand(action, args, rpc, running)
                null
            }
            "mode" -> {
                changeMode(args, rpc, running)
                null
            }
            else -> null
        }
    }

    fun previewScope(rpc: CoreRpc, uri: String): JSONObject = readScope(rpc, JSONObject().put("uri", uri)).json()

    fun syncResources(rpc: CoreRpc) {
        val profile = saved ?: return
        if (hasConfiguration(rpc, profile)) {
            val result = call(rpc, "provider.list", fallback = "无法读取资源", details = false)
            resourceState.sync(profile, result.getJSONArray("providers"))
        }
        resourceState.persist(profile)
    }

    fun onResourceEvent(data: JSONObject): Boolean = resourceState.event(data)

    fun resyncResources() = resourceState.resync()

    fun onCoreState(data: JSONObject) {
        val profile = saved ?: return
        if (data.optString("type") != "stateChanged") return
        val nextSeq = data.optLong("seq", -1L)
        if (nextSeq <= seq) return
        val change = data.optJSONObject("change") ?: return
        val next = profile.copyProfileJson()
        when (change.optString("type")) {
            "selected" -> {
                val group = change.profileText("group") ?: return
                val proxy = change.profileText("proxy") ?: return
                val picks = liveSelection.copyProfileJson()
                if (proxy.isEmpty()) picks.remove(group) else picks.put(group, proxy)
                liveSelection = picks
                if (next.optBoolean("storeSelected", true)) next.put("selection", picks.copyProfileJson())
            }
            "general" -> validMode(change.profileText("mode"))?.let { saveMode(next, it) }
        }
        commit(next)
        seq = nextSeq
    }

    fun syncSnapshot(snapshot: JSONObject) {
        val next = saved?.copyProfileJson() ?: return
        val nextSeq = snapshot.optLong("seq", -1L)
        if (nextSeq < seq) return
        if (snapshot.optBoolean("fellBack")) {
            seq = nextSeq
            return
        }
        adoptSnapshot(next, snapshot)
        commit(next)
        seq = nextSeq
    }

    fun nextAutoRefreshAt(): Long? {
        val profile = saved ?: return null
        if (!profile.optBoolean("autoUpdate") || !profile.has("url") || profile.has("nodeCache") || profile.optBoolean("localVersion")) return null
        val attempted = lastRefreshAttempt?.takeIf { it.first == profile.optString("id") }?.second ?: 0L
        return addInterval(maxOf(profile.optLong("checkedAt"), attempted), interval(profile))
    }

    fun finishChange(rpc: CoreRpc, success: Boolean): JSONObject? {
        val change = pending ?: return null
        if (success) {
            commit(change.next, true)
            activeScope = change.scope
            pending = null
            discardUnreferenced(change.replaced)
            return null
        }
        val restored = try {
            val previous = change.previous.copyProfileJson()
            val config = inspect(rpc, original(previous)).getJSONObject("config")
            val scope = scopes.effective(desiredScope(previous))
            if (change.previousPicks != null) configure(rpc, config, previous, true, change.previousPicks)
            activeScope = scope
            effectiveConfig(config, previous, scope)
        } catch (_: Exception) {
            throw ProfileRecoveryException("恢复上一版配置失败，请断开 VPN 后重试")
        } finally {
            pending = null
            discardUnreferenced(change.next)
        }
        revertUnverified(change.replaced)
        return restored
    }

    internal fun abandonChange() {
        val change = pending ?: return
        pending = null
        discardUnreferenced(change.next)
    }

    private fun importFile(rpc: CoreRpc, args: JSONObject, previous: JSONObject?, running: Boolean): JSONObject? =
        withStage { file ->
            storage.readDocument(args, file)
            val inspected = inspectSubscription(rpc, file)
            val candidateSecret = inspected?.getJSONObject("config")?.profileText("secret")
            val name = args.profileText("name")?.let { displayName(it, candidateSecret) }?.ifBlank { null }
                ?: previous?.profileText("name") ?: "配置.yaml"
            if (previous != null && previous.profileText("name") == name &&
                (!previous.has("url") || previous.optBoolean("localVersion")) && digest(document(previous)) == digest(file)) {
                return@withStage null
            }
            val next = newRevision(previous, name, if (previous == null) requestId(args) else null)
            if (previous?.has("url") == true) next.put("localVersion", true).put("autoUpdate", false)
            if (inspected == null || subscriptions.isNodeYaml(file, inspected)) {
                installNodeData(rpc, file, next, previous, running)
            } else install(rpc, file, next, inspected, running)
        }

    private fun refresh(rpc: CoreRpc, profile: JSONObject, running: Boolean): JSONObject? {
        val url = subscriptions.url(profile.profileText("url") ?: throw ProfileException("这份配置没有订阅链接"))
        if (isActive(profile)) lastRefreshAttempt = profile.getString("id") to System.currentTimeMillis()
        return receive(rpc, url, profile, running)
    }

    private fun refreshAll(rpc: CoreRpc, running: Boolean): JSONObject? {
        val ids = library.order.filter { library.find(it)?.has("url") == true }
        if (ids.isEmpty()) throw ProfileException("没有可刷新的配置订阅")
        val active = library.activeId
        var changed: JSONObject? = null
        var failures = 0
        for (id in ids.sortedBy { it == active }) {
            try {
                changed = refresh(rpc, checkNotNull(library.find(id)), running) ?: changed
            } catch (failure: ProfileRecoveryException) {
                throw failure
            } catch (_: Exception) {
                failures++
            }
        }
        if (failures > 0) {
            val notice = "$failures 份配置订阅刷新失败，已保留原配置"
            if (changed == null) throw ProfileException(notice)
            commandNotice = notice
        }
        return changed
    }

    private fun canRevalidate(profile: JSONObject): Boolean {
        if (profile.optBoolean("localVersion")) return false
        val cache = profile.profileText("nodeCache") ?: return true
        val documentDigest = profile.profileText("bodyDigest") ?: return false
        return profile.has("documentRevision") &&
            runCatching { storage.providerCache(cache)?.let(::digest) == documentDigest }.getOrDefault(false)
    }

    private fun receive(rpc: CoreRpc, url: URL, previous: JSONObject?, running: Boolean, requestId: String? = null): JSONObject? =
        withStage { downloaded ->
            val conditional = previous != null && canRevalidate(previous)
            val response = subscriptions.download(url, downloaded,
                previous?.profileText("etag")?.takeIf { conditional },
                previous?.profileText("lastModified")?.takeIf { conditional })
            val checkedAt = System.currentTimeMillis()
            val bodyDigest = if (response.changed) digest(downloaded) else null
            val sameBody = conditional && previous.profileText("bodyDigest") == bodyDigest
            if ((!response.changed || sameBody) && previous != null) {
                commit(recordCheck(previous.copyProfileJson(), response, checkedAt))
                return@withStage null
            }
            val next = recordCheck(newRevision(previous, previous?.profileText("name") ?: url.host, requestId), response, checkedAt)
                .put("url", url.toExternalForm()).put("localVersion", false).put("bodyDigest", bodyDigest)
            val inspected = inspectSubscription(rpc, downloaded)
            if (inspected == null || subscriptions.isNodeYaml(downloaded, inspected)) {
                installNodeData(rpc, downloaded, next, previous, running, url)
            } else install(rpc, downloaded, next, inspected, running)
        }

    private fun installNodeData(rpc: CoreRpc, document: File, next: JSONObject,
                                previous: JSONObject?, running: Boolean, url: URL? = null): JSONObject? = withStage { template ->
        val converted = call(rpc, "convert.subscription", fileParams(document), "文件中没有可用节点", details = false)
        if ((converted.optJSONArray("proxies")?.length() ?: 0) == 0) throw ProfileException("文件中没有可用节点")
        val cache = storage.nodeCache(template)
        val oldSecret = previous?.takeIf { it.has("nodeCache") }?.let {
            inspect(rpc, original(it)).getJSONObject("config").profileText("secret")
        }
        template.writeText(subscriptions.nodeConfig(url, cache, oldSecret))
        storage.sync(document)
        next.put("nodeCache", cache).put("documentRevision", document.name).put("autoUpdate", false)
        storage.seedProvider(cache, document)
        try {
            install(rpc, template, next, inspect(rpc, template), running, document)
        } catch (failure: Exception) {
            storage.discard(template.name, cache)
            throw failure
        }
    }

    private fun recordCheck(profile: JSONObject, response: SubscriptionResponse, checkedAt: Long): JSONObject {
        profile.put("checkedAt", checkedAt).put("etag", response.etag).put("lastModified", response.lastModified)
        response.interval?.let { profile.put("interval", it) }
        return profile
    }

    private fun digest(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        java.security.DigestInputStream(file.inputStream(), digest).use { stream ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (stream.read(buffer) != -1) Unit
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun inspectSubscription(rpc: CoreRpc, file: File): JSONObject? {
        try {
            return inspect(rpc, file)
        } catch (invalid: ProfileException) {
            val first = file.bufferedReader().useLines { lines -> lines.firstOrNull { it.isNotBlank() } }.orEmpty().trim()
            if (!LINK_LINE.matches(first) && !BASE64_LINE.matches(first)) throw invalid
            return null
        }
    }

    private fun install(rpc: CoreRpc, file: File, next: JSONObject, result: JSONObject, running: Boolean,
                        nodeContent: File? = null): JSONObject? {
        val config = result.getJSONObject("config")
        val validation = call(rpc, "config.validate", fileParams(file), "配置校验失败", config.profileText("secret"))
        validation.optJSONArray("issues")?.optJSONObject(0)?.let { throw issue(it, "配置校验失败", config.profileText("secret")) }
        storage.sync(file)
        val remembered = library.find(next.getString("id"))
        val yamlMode = validMode(config.profileText("mode")) ?: "rule"
        next.put("revision", file.name).put("updatedAt", System.currentTimeMillis())
            .put("yamlMode", yamlMode).put("yamlScope", scopes.fromTun(config.getJSONObject("tun")).json())
            .put("controller", controllerLabel(config)).put("resources", ProfileResources.declared(config))
            .put("storeSelected", config.optJSONObject("profile")?.optBoolean("store-selected", true) ?: true)
            .put("selection", remembered?.optJSONObject("selection") ?: JSONObject())
        next.remove("providers")
        next.put("manualMode", remembered?.takeIf { it.optString("yamlMode") == yamlMode }?.profileText("manualMode"))
        if (saved == null || isActive(next)) return activate(rpc, config, next, running, nodeContent)
        ProfilePatch().isolateProviders(config, next, ProfileProviderNames()) { id, path, url, _ ->
            storage.isolatedProviderPath(id, path, url, false)
        }
        if (!next.optBoolean("storeSelected")) next.put("selection", JSONObject())
        // config.validate only parses YAML. The shared engine completes validation on activation.
        val lastGood = if (remembered?.optBoolean("unverified") == true) remembered.optJSONObject("lastGood") else remembered
        next.put("unverified", true).put("lastGood", lastGood)
        commit(next)
        discardUnreferenced(remembered)
        return null
    }

    private fun select(rpc: CoreRpc, target: JSONObject, running: Boolean, deleting: String? = null): JSONObject? {
        if (isActive(target)) return null
        val next = target.copyProfileJson()
        val appliedBefore = applySerial
        return try {
            val config = inspect(rpc, original(next)).getJSONObject("config")
            activate(rpc, config, next, running, deleting = deleting)
        } catch (failure: ProfileRecoveryException) {
            throw failure
        } catch (failure: Exception) {
            if (applySerial != appliedBefore && revertUnverified(target)) {
                throw ProfileException("${failure.message.orEmpty()} · 已恢复该配置的上一个有效版本")
            }
            throw failure
        }
    }

    private fun activate(rpc: CoreRpc, config: JSONObject, next: JSONObject, running: Boolean,
                         nodeContent: File? = null, deleting: String? = null): JSONObject? {
        if (running) syncSnapshot(call(rpc, "config.general", fallback = "无法读取当前运行配置"))
        val previous = saved
        val replaced = library.find(next.getString("id"))
        val previousPicks = liveSelection.copyProfileJson()
        val selection = if (running && isActive(next)) previousPicks else savedPicks(next)
        val scope = scopes.effective(desiredScope(next))
        val effective = if (running) effectiveConfig(config, next, scope) else null
        val appliedBefore = applySerial
        try {
            configure(rpc, config, next, running, selection, nodeContent, pauseBeforeApply = running)
            next.remove("unverified")
            next.remove("lastGood")
            if (running) {
                pending = Change(next, checkNotNull(previous), replaced, previousPicks, scope)
            } else {
                commit(next, true, deleting)
                activeScope = scope
                discardUnreferenced(replaced)
            }
        } catch (failure: Exception) {
            if (applySerial != appliedBefore) restore(rpc, previous, running, previousPicks)
            throw failure
        }
        return effective
    }

    private fun restore(rpc: CoreRpc, previous: JSONObject?, running: Boolean, previousPicks: JSONObject) {
        try {
            if (previous == null) {
                storage.clearWorking()
            } else {
                val copy = previous.copyProfileJson()
                val config = inspect(rpc, original(copy)).getJSONObject("config")
                configure(rpc, config, copy, running, if (running) previousPicks else savedPicks(copy))
            }
        } catch (_: Exception) {
            throw ProfileRecoveryException("恢复上一版配置失败，请断开 VPN 后重试")
        }
    }

    private fun savedPicks(profile: JSONObject): JSONObject = if (profile.optBoolean("storeSelected", true)) {
        profile.optJSONObject("selection") ?: JSONObject()
    } else JSONObject()

    private fun configure(rpc: CoreRpc, config: JSONObject, profile: JSONObject, controller: Boolean,
                          selection: JSONObject = savedPicks(profile), nodeContent: File? = null,
                          pauseBeforeApply: Boolean = false) {
        val original = original(profile)
        val conflicts = ProfileProviderNames.conflicts(config)
        val patch = ProfilePatch()
        val names = if (conflicts.isEmpty()) ProfileProviderNames() else {
            val fallback = "无法准备同名资源的运行配置"
            try {
                val preview = JSONObject().put("compose", recipe(original)).put("document", true)
                val document = call(rpc, "profile.preview", preview, fallback, details = false).getString("document")
                ProfileProviderRewrite(document).rewrite(config, conflicts, patch)
            } catch (_: Exception) {
                throw ProfileException(fallback)
            }
        }
        patch.isolateProviders(config, profile, names, storage::isolatedProviderPath)
        val oldSecret = secret
        val nextSecret = if (controller) config.optString("secret") else ""
        val cors = JSONObject()
        if (controller) config.optJSONObject("external-controller-cors")?.let {
            cors.put("allowOrigins", it.optJSONArray("allow-origins"))
            if (it.opt("allow-private-network") is Boolean) cors.put("allowPrivateNetwork", it.getBoolean("allow-private-network"))
        }
        val host = JSONObject().put("externalController", if (controller) config.optString("external-controller") else "")
            .put("secret", nextSecret).put("externalControllerCors", cors)
        val setup = JSONObject().put("host", host).put("selection", selection)
        val pause = if (pauseBeforeApply) ({ beforeActiveApply(rpc) }) else null
        val working = storage.activate(original, pause)
        val source = if (patch.entries.length() == 0) {
            JSONObject().put("whole", setup.put("path", working.absolutePath))
        } else {
            val compose = recipe(working).put("patch", patch.entries)
            JSONObject().put("compose", setup.put("compose", compose))
        }
        configuredSession = null
        resourceState.clearConfiguration()
        applySerial++
        val result = call(rpc, "config.apply", JSONObject().put("source", source), "核心无法应用配置", config.profileText("secret"))
        val applied = appliedSnapshot(rpc)
        secret = nextSecret
        configuredSession = rpc
        configuredRevision = profile.profileText("revision")
        resourceState.configured(profile, names)
        if (nodeContent != null) sideLoad(rpc, ResourceKey("proxy", SUBSCRIPTION_PROVIDER), nodeContent)
        val desired = mode(profile)
        val restoreMode = desired != profile.optString("yamlMode")
        if (restoreMode) {
            call(rpc, "config.patch", JSONObject().put("mode", desired), "无法恢复出站模式")
        }
        val snapshot = if (nodeContent != null || restoreMode) appliedSnapshot(rpc) else applied
        liveSelection = selection.copyProfileJson()
        adoptSnapshot(profile, snapshot)
        seq = snapshot.optLong("seq", -1L)
        profile.put("warnings", warnings(result.optJSONArray("warnings"), names, oldSecret, config.profileText("secret")))
        profile.remove("legacyResources")
    }

    private fun appliedSnapshot(rpc: CoreRpc): JSONObject {
        val snapshot = call(rpc, "config.general", fallback = "无法读取已应用的配置")
        if (snapshot.optBoolean("fellBack")) {
            seq = snapshot.optLong("seq", -1L)
            throw ProfileException("核心拒绝了配置，已回退到默认配置")
        }
        return snapshot
    }

    private fun recipe(file: File) = JSONObject().put("source", JSONObject().put("path", file.absolutePath))

    private fun readScope(rpc: CoreRpc, args: JSONObject): AppScope = withStage { file ->
        storage.readDocument(args, file)
        val config = inspect(rpc, file).getJSONObject("config")
        val keys = listOf("include-package", "exclude-package")
        val fragment = keys.filter { config.has(it) }
        val tun = config.getJSONObject("tun")
        if (fragment.isEmpty()) return@withStage scopes.fromTun(tun)
        if (keys.any { tun.has(it) }) throw ProfileException("分应用名单同时出现在顶层和 tun 中")
        scopes.fromTun(JSONObject().apply { for (key in fragment) put(key, config.get(key)) })
    }

    private fun changeScope(rpc: CoreRpc, scope: AppScope?, running: Boolean): JSONObject? {
        val before = requireProfile()
        val next = before.copyProfileJson().put("localScope", scope?.json())
        val selected = scopes.effective(desiredScope(next))
        val effective = if (running && activeScope != selected) {
            effectiveConfig(inspect(rpc, original(before)).getJSONObject("config"), next, selected)
        } else null
        if (effective == null) commit(next) else pending = Change(next, before, null, null, selected)
        return effective
    }

    private fun changeMode(args: JSONObject, rpc: CoreRpc, running: Boolean) {
        activeTarget(args)
        val requested = validMode(args.profileText("mode")) ?: throw ProfileException("请选择规则、直连或全局模式")
        if (!running) {
            val next = requireProfile().copyProfileJson()
            saveMode(next, requested)
            commit(next)
            return
        }
        syncSnapshot(call(rpc, "config.general", fallback = "无法读取当前出站模式"))
        val previous = mode(requireProfile())
        call(rpc, "config.patch", JSONObject().put("mode", requested), "无法切换出站模式")
        try {
            syncSnapshot(call(rpc, "config.general", fallback = "无法确认出站模式"))
        } catch (failure: Exception) {
            try {
                call(rpc, "config.patch", JSONObject().put("mode", previous), "无法恢复出站模式")
            } catch (_: Exception) {
                throw ProfileRecoveryException("恢复上一版出站模式失败，请断开 VPN 后重试")
            }
            throw failure
        }
    }

    private fun resourceCommand(action: String, args: JSONObject, rpc: CoreRpc, running: Boolean) {
        val profile = activeTarget(args)
        var events: ResourceEvents? = null
        try {
            prepareResources(rpc, profile, running)
            if (!running) events = ResourceEvents(rpc)
            val rows = resourceState.snapshot(requireProfile()).resourceRows()
            val selected = if (action == "resourceUpdateAll") {
                rows.filter { it.optBoolean("canUpdate") && it.optString("type") in setOf("http", "geo") }
                    .mapNotNull(ResourceKey::fromRow).sortedBy { it.kind != "geo" }
            } else {
                val key = ResourceKey.fromArgs(args)
                val row = rows.firstOrNull { ResourceKey.fromRow(it) == key }
                val capability = if (action == "resourceFile") "canSideLoad" else "canUpdate"
                if (row?.optBoolean(capability) != true) throw ProfileException("此资源不支持该操作")
                listOf(key)
            }
            val failures = linkedMapOf<ResourceKey, String>()
            val pendingGeo = mutableSetOf<ResourceKey>()
            for (key in selected) {
                try {
                    updateResource(action, args, rpc, key)
                    if (key.kind == "geo") {
                        resourceState.updating(key)
                        pendingGeo.add(key)
                    }
                } catch (failure: Exception) {
                    failures[key] = failure.message ?: key.failure()
                }
            }
            if (events != null) {
                failures.putAll(events.consume(resourceState, pendingGeo))
                selected.filter { it.kind != "geo" && it !in failures }.forEach(resourceState::completed)
            }
            for ((key, error) in failures) resourceState.fail(key, error)
            if (failures.isNotEmpty()) throw ProfileException(
                if (selected.size == 1) failures.values.first() else "${failures.size} 项资源更新失败"
            )
        } finally {
            events?.close()
            runCatching { syncResources(rpc) }
        }
    }

    private fun prepareResources(rpc: CoreRpc, profile: JSONObject, running: Boolean) {
        if (running && !hasConfiguration(rpc, profile)) throw ProfileException("当前配置尚未应用，请重新连接 VPN")
        if (profile.has("resources") && hasConfiguration(rpc, profile)) return
        val config = inspect(rpc, original(profile)).getJSONObject("config")
        val next = profile.copyProfileJson().put("resources", ProfileResources.declared(config))
        next.remove("providers")
        if (!running && !hasConfiguration(rpc, next)) configure(rpc, config, next, false)
        commit(next)
    }

    private fun hasConfiguration(rpc: CoreRpc, profile: JSONObject): Boolean =
        configuredSession === rpc && configuredRevision == profile.profileText("revision")

    private fun updateResource(action: String, args: JSONObject, rpc: CoreRpc, key: ResourceKey) {
        if (action == "resourceFile") {
            withStage { file ->
                storage.readDocument(args, file)
                sideLoad(rpc, key, file)
            }
        } else {
            val method = if (key.kind == "geo") "geo.update" else "provider.update"
            val params = resourceParams(rpc, key)
            try {
                rpc.call(method, params)
            } catch (error: CoreRpcException) {
                val updating = error.error.optJSONObject("data")?.profileText("state") == "updating"
                if (!updating || key.kind != "geo") {
                    throw ProfileException(if (updating) "此资源正在更新" else key.failure())
                }
            } catch (_: Exception) {
                throw ProfileException(key.failure())
            }
        }
    }

    private fun sideLoad(rpc: CoreRpc, key: ResourceKey, file: File) {
        val text = try { InputStreamReader(file.inputStream(), Charsets.UTF_8.newDecoder()).use { it.readText() } }
        catch (_: Exception) { throw ProfileException("资源文件必须使用 UTF-8 编码") }
        call(rpc, "provider.sideLoad", resourceParams(rpc, key).put("data", text), key.failure(), details = false)
    }

    private fun resourceParams(rpc: CoreRpc, key: ResourceKey): JSONObject {
        val target = resourceState.toCore(key)
        val params = target.params()
        // The core synthesizes these rule provider names from MITM modules at apply time.
        if (target.kind == "proxy" && MODULE_PROVIDER_NAME.matches(target.name)) {
            val message = "无法确认代理源的更新目标"
            val provider = call(rpc, "provider.get", params, message, details = false)
            if (provider.profileText("type") != target.kind) throw ProfileException(message)
        }
        return params
    }

    private fun adoptSnapshot(profile: JSONObject, snapshot: JSONObject) {
        snapshot.optJSONObject("selections")?.let { liveSelection = it.copyProfileJson() }
        profile.put("selection", if (profile.optBoolean("storeSelected", true)) liveSelection.copyProfileJson() else JSONObject())
        validMode(snapshot.profileText("mode"))?.let { saveMode(profile, it) }
    }

    private fun effectiveConfig(config: JSONObject, profile: JSONObject, scope: AppScope): JSONObject =
        config.copyProfileJson().apply {
            remove("secret")
            put("mode", mode(profile))
            scope.putInto(getJSONObject("tun"))
        }

    private fun inspect(rpc: CoreRpc, file: File): JSONObject {
        if (file.length() == 0L) throw ProfileException("文件没有配置内容")
        return call(rpc, "profile.inspect", fileParams(file), "无法解析配置文件")
    }

    private fun original(profile: JSONObject): File = storage.original(profile.getString("revision"))

    private fun document(profile: JSONObject): File = profile.profileText("documentRevision")?.let(storage::original)
        ?: original(profile)

    private fun requireProfile(): JSONObject = saved ?: throw ProfileException("请先导入配置")

    private fun target(args: JSONObject): JSONObject = args.profileText("profileId")?.let(library::find)
        ?: throw ProfileException("这份配置已不存在，请刷新列表")

    private fun activeTarget(args: JSONObject): JSONObject {
        val current = requireProfile()
        if (args.has("profileId") && args.profileText("profileId") != library.activeId) {
            throw ProfileException("当前配置已切换，请重新打开配置操作")
        }
        return current
    }

    private fun isActive(profile: JSONObject): Boolean = library.activeId == profile.getString("id")

    private fun requestId(args: JSONObject): String? = args.profileText("requestId")?.takeIf {
        it.matches(Regex("[A-Za-z0-9_-]{1,36}"))
    }

    private fun replayedAdd(args: JSONObject): Boolean = requestId(args)?.let(library::byRequest) != null

    private fun newRevision(previous: JSONObject?, name: String, requestId: String?): JSONObject =
        (previous?.copyProfileJson() ?: JSONObject().put("id", UUID.randomUUID().toString()).put("addRequestId", requestId)).apply {
            put("name", name)
            remove("nodeCache")
            remove("documentRevision")
        }

    private fun delete(rpc: CoreRpc, profile: JSONObject, running: Boolean) {
        val id = profile.getString("id")
        if (isActive(profile)) {
            if (running) throw ProfileException("请先切换配置或断开 VPN，再删除当前配置")
            val successor = library.order.firstOrNull { it != id }?.let(library::find)
            if (successor != null) {
                select(rpc, successor, false, deleting = id)
            } else {
                storage.clearWorking()
                save(library.delete(id))
            }
        } else save(library.delete(id))
        discardUnreferenced(profile)
        storage.discardResources(id)
    }

    private fun commit(profile: JSONObject, activate: Boolean = false, deleting: String? = null) {
        if (deleting == null && (!activate || isActive(profile)) &&
            library.find(profile.getString("id"))?.toString() == profile.toString()) return
        save(library.upsert(profile, activate, deleting))
    }

    private fun save(state: JSONObject) {
        val next = ProfileLibrary(state, storage::updatedAt)
        storage.save(state)
        library = next
    }

    private fun sourceLabel(profile: JSONObject): String = when (ProfileLibrary.source(profile)) {
        "subscription" -> "订阅链接"
        "localReplacement" -> "订阅 · 本地替换"
        else -> "本地文件"
    }

    private fun desiredScope(profile: JSONObject): AppScope = scopes.fromArgs(profile.optJSONObject("localScope") ?: profile.getJSONObject("yamlScope"))

    private fun mode(profile: JSONObject): String = profile.profileText("manualMode") ?: profile.optString("yamlMode", "rule")

    private fun saveMode(profile: JSONObject, mode: String) {
        profile.put("manualMode", mode.takeUnless { it == profile.optString("yamlMode") })
    }

    private fun interval(profile: JSONObject): Long = profile.optLong("interval", subscriptions.defaultInterval)

    private fun addInterval(time: Long, interval: Long): Long = time.coerceAtMost(Long.MAX_VALUE - interval) + interval

    private inline fun <T> withStage(action: (File) -> T): T {
        val file = storage.stage()
        try {
            return action(file)
        } finally {
            if (!library.includesFile(file.name) && !references(pending?.next, file.name)) file.delete()
        }
    }

    private fun references(profile: JSONObject?, revision: String): Boolean =
        profile?.profileText("revision") == revision || profile?.profileText("documentRevision") == revision

    private fun discardUnreferenced(profile: JSONObject?) {
        if (profile == null) return
        val revision = profile.getString("revision")
        if (!library.includesFile(revision)) storage.discard(revision, profile.profileText("nodeCache"))
        profile.profileText("documentRevision")?.takeUnless(library::includesFile)?.let { storage.discard(it, null) }
        discardUnreferenced(profile.optJSONObject("lastGood"))
    }

    private fun revertUnverified(profile: JSONObject?): Boolean {
        val lastGood = profile?.optJSONObject("lastGood") ?: return false
        return runCatching {
            commit(lastGood)
            discardUnreferenced(profile)
        }.isSuccess
    }

    private data class Change(val next: JSONObject, val previous: JSONObject, val replaced: JSONObject?,
                              val previousPicks: JSONObject?, val scope: AppScope)

    private fun fileParams(file: File) = JSONObject().put("profile", JSONObject().put("path", file.absolutePath))

    private fun controllerLabel(config: JSONObject): String {
        val address = config.profileText("external-controller").orEmpty()
        return address.takeIf { Regex("^(?:\\[[0-9a-fA-F:%._-]+\\]|[a-zA-Z0-9_.-]*):[0-9]+$").matches(it) }.orEmpty()
    }

    private fun call(rpc: CoreRpc, method: String, params: JSONObject = JSONObject(), fallback: String,
                     candidateSecret: String? = null, details: Boolean = true): JSONObject = try {
        rpc.call(method, params)
    } catch (failure: CoreRpcException) {
        val coreIssue = failure.error.optJSONObject("data")?.optJSONArray("issues")?.optJSONObject(0)
        if (!details) throw ProfileException(fallback)
        if (coreIssue != null) throw issue(coreIssue, fallback, candidateSecret)
        val text = failure.message?.let { sanitize(it, secret, candidateSecret) }.orEmpty()
        throw ProfileException(listOf(fallback, text).filter(String::isNotBlank).joinToString(" · "))
    } catch (_: Exception) {
        throw ProfileException(fallback)
    }

    private fun issue(value: JSONObject, fallback: String, candidateSecret: String?): ProfileException {
        val line = value.optInt("line").takeIf { it > 0 }?.let { "第 $it 行" }.orEmpty()
        val text = sanitize(value.optString("message"), secret, candidateSecret)
        return ProfileException(listOf(fallback, line, text).filter(String::isNotBlank).joinToString(" · "))
    }

    private fun warnings(values: JSONArray?, names: ProfileProviderNames, vararg secrets: String?): JSONArray = JSONArray().apply {
        if (values != null) for (index in 0 until values.length()) {
            val warning = values.optJSONObject(index) ?: continue
            put(JSONObject().put("level", warning.optString("level")).put("code", warning.optString("code"))
                .put("path", sanitize(names.restoreText(warning.optString("path")), *secrets))
                .put("message", sanitize(names.restoreText(warning.optString("message")), *secrets)))
        }
    }

    private fun displayName(value: String, candidateSecret: String?): String =
        sanitize(value, secret, candidateSecret).substringAfterLast('\\').substringAfterLast('/')

    private fun sanitize(text: String, vararg secrets: String?): String {
        var result = text.replace(URL_IN_TEXT, "[链接]").replace(SECRET_IN_TEXT, "凭据: [已隐藏]")
        for (value in secrets.filterNotNull().filter(String::isNotEmpty).sortedByDescending(String::length)) {
            result = result.replace(value, "[已隐藏]")
        }
        return result
    }

    companion object {
        private val LINK_LINE = Regex("[a-zA-Z][a-zA-Z0-9+.-]*://.+")
        private val BASE64_LINE = Regex("[A-Za-z0-9_+/=-]+")
        private val MODULE_PROVIDER_NAME = Regex("mitm-[0-9a-f]{12}")
        private val URL_IN_TEXT = Regex("(?i)[a-z][a-z0-9+.-]*://[^\\s<>'\"]+")
        private val SECRET_IN_TEXT = Regex("""(?i)["']?(?:host\.)?(?:secret|password|token|private-key|uuid)["']?\s*[:=]\s*(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,}]+)""")

        private fun validMode(value: String?): String? = value?.lowercase(Locale.ROOT)?.takeIf { it in listOf("rule", "direct", "global") }
    }
}
