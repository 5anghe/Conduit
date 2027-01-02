package org.concord.android

import android.content.Context
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

fun main() {
    sandbox(::migrationAndStreamedExport)
    sandbox(::selectionAndRollback)
    sandbox(::applySourceAndFallback)
    sandbox(::localProfileSettings)
    sandbox(::nodeDocuments)
    sandbox(::mergedProviderSettings)
    sandbox(::externalControllerSettings)
    sandbox(::listenerWarnings)
    sandbox(::listenerDiagnostics)
    sandbox(::pauseBeforeActiveApply)
    sandbox(::conditionalUpdatesAndLastGood)
    sandbox(::providerPathsAndStoppedDeletion)
    sandbox(::resourceStatusIsolation)
    sandbox(::providerNameCollisions)
    sandbox(::resourceStatusMigration)
    sandbox(::ambiguousResourceStatusMigration)
    sandbox(::concurrentOrder)
    resourceStatusPages()
    println("18 profile store tests passed")
}

private fun migrationAndStreamedExport(fixture: Fixture) = with(fixture) {
    val legacyDir = File(coreHome, "android-profiles").apply { mkdirs() }
    val bytes = "\uFEFF{\"mode\": \"rule\", \"secret\": \"embedded\"}\r\n".toByteArray()
    val yaml = File(legacyDir, "candidate-legacy.yaml").apply { writeBytes(bytes) }
    val legacy = JSONObject().put("id", "legacy").put("revision", yaml.name).put("name", "以前的配置")
        .put("source", "https://example.com/secret-path").put("url", "https://example.com/secret-path")
        .put("yamlScope", JSONObject().put("scope", "all"))
        .put("yamlMode", "rule").put("manualMode", "direct")
        .put("selection", JSONObject().put("Pick", "old node"))
    val state = File(coreHome, "android-profile.json").apply { writeText(legacy.toString()) }
    reload()
    check(!state.exists())
    check(store.activeId == "legacy" && summary().getString("mode") == "direct")
    check(order() == listOf("legacy") && summary().getBoolean("hasSubscription"))
    check(!summary().toString().contains("secret-path"))
    check(export("legacy").contentEquals(bytes))
    store.apply(core)
    check(core.selections.getString("Pick") == "old node")
    reload()
    check(export("legacy").contentEquals(bytes) && order() == listOf("legacy"))
}

private fun selectionAndRollback(fixture: Fixture) = with(fixture) {
    val firstDoc = document("{\"mode\":\"rule\"}")
    command("addProfileFile", firstDoc.put("name", "同名.yaml").put("requestId", "first-add"))
    val first = active()
    command("addProfileFile", firstDoc)
    check(order() == listOf(first))
    val secondDoc = document("{\"mode\":\"global\"}")
    command("addProfileFile", secondDoc.put("name", "同名.yaml"), running = true)
    val second = order().last()
    check(first != second && active() == first && core.applications == 1)
    command("mode", id(first).put("mode", "direct"), running = true)
    val scope = command("scope", id(first).put("scope", "deny").put("packages", JSONArray(listOf("org.example.one"))), true)
    check(scope != null)
    store.finishChange(core, true)
    core.selections = JSONObject().put("Pick", "a")

    val proposed = checkNotNull(command("selectProfile", id(second), true))
    check(proposed.getString("mode") == "global" && !proposed.getJSONObject("tun").has("exclude-package"))
    check(core.selections.length() == 0 && active() == first)
    val restored = checkNotNull(store.finishChange(core, false))
    check(active() == first && restored.getJSONObject("tun").has("exclude-package"))
    check(core.selections.getString("Pick") == "a" && summary().getString("mode") == "direct")

    check(command("selectProfile", id(second), true) != null)
    store.finishChange(core, true)
    check(active() == second)
    expectProfileFailure { command("mode", id(first).put("mode", "rule"), true) }
    expectProfileFailure { command("deleteProfile", id(second), true) }
    command("selectProfile", id(first), true)
    store.finishChange(core, true)
    check(active() == first && core.selections.getString("Pick") == "a")

    command("replaceProfileFile", document("{\"mode\":\"rule\",\"revision-marker\":1}").put("profileId", first), true)
    store.finishChange(core, true)
    check(summary().getString("mode") == "direct")
    command("replaceProfileFile", document("{\"mode\":\"global\"}").put("profileId", first), true)
    store.finishChange(core, true)
    check(summary().getString("mode") == "global" && order() == listOf(first, second))
    reload()
    check(active() == first && summary().getString("scope") == "deny")
}

private fun applySourceAndFallback(fixture: Fixture) = with(fixture) {
    val original = """{"mode":"global","proxy-providers":{"x/~1":{"type":"file","path":"nodes.yaml"}}}"""
    command("addProfileFile", document(original))
    val first = active()
    val path = core.applied.getJSONObject("proxy-providers").getJSONObject("x/~1").getString("path")
    check(path.startsWith("android-profile-resources/$first/") && path.endsWith("/nodes.yaml"))
    val working = File(coreHome, "config.yaml").readText()
    check(path in working && export(first).contentEquals(original.toByteArray()))
    store.syncSnapshot(core.call("config.general").put("fellBack", true).put("mode", "rule"))
    check(summary().getString("mode") == "global")
    core.selections = JSONObject().put("Pick", "node")
    command("addProfileFile", document("""{"fallBackOnApply":true}"""), true)
    expectProfileFailure { command("selectProfile", id(order().last()), true) }
    check(active() == first && summary().getString("mode") == "global")
    check(core.selections.getString("Pick") == "node")
    check(core.applied.getJSONObject("proxy-providers").getJSONObject("x/~1").getString("path") == path)
    check(File(coreHome, "config.yaml").readText() == working)
    check(export(first).contentEquals(original.toByteArray()))
}

private fun localProfileSettings(fixture: Fixture) = with(fixture) {
    val original = """
        ---
        mode: direct
        profile: {store-selected: false}
        dns: {enable: true, listen: '127.0.0.1:1053'}
        tun:
          mtu: 1432
          auto-route: false
          dns-hijack: ['any:53']
          route-address: [192.0.2.0/24]
          exclude-package: [org.example.one]
        rules: ["MATCH,DIRECT"]
    """.trimIndent()
    command("addProfileFile", document(original))
    reload()
    val effective = store.apply(core)
    val tun = effective.getJSONObject("tun")
    check(tun.getInt("mtu") == 1432 && !tun.getBoolean("auto-route"))
    check(tun.getJSONArray("dns-hijack").getString(0) == "any:53")
    check(tun.getJSONArray("route-address").getString(0) == "192.0.2.0/24")
    check(tun.getJSONArray("exclude-package").getString(0) == "org.example.one")
    check(effective.getJSONObject("dns").getString("listen") == "127.0.0.1:1053")
    check(!effective.getJSONObject("profile").getBoolean("store-selected"))
    check(!effective.has("rules") && core.applied.getJSONArray("rules").getString(0) == "MATCH,DIRECT")
    val scope = store.previewScope(document("include-package: [org.example.one]").getString("uri"))
    check(scope.getString("scope") == "allow")
    expectProfileFailure { store.previewScope(document("tun: {exclude-package: [a]}\ninclude-package: [b]").getString("uri")) }
    check(export(active()).contentEquals(original.toByteArray()))
}

private fun nodeDocuments(fixture: Fixture) = with(fixture) {
    val nodes = "---\nproxies: [{name: local, type: direct}]\n"
    command("addProfileFile", document(nodes))
    val first = active()
    check(core.applied.getJSONObject("proxy-providers").has(SUBSCRIPTION_PROVIDER))
    check(export(first).contentEquals(nodes.toByteArray()))
    command("replaceProfileFile", document(nodes + "mode: rule\n").put("profileId", first))
    check(core.applied.has("proxies") && !core.applied.has("proxy-providers"))
    check(core.decodedInputs.isEmpty())

    val links = "ss://YWVzLTI1Ni1nY206dGVzdA@example.com:443#one\nss://YWVzLTI1Ni1nY206dGVzdA@example.org:443#two"
    command("replaceProfileFile", document(links).put("profileId", first))
    check(core.decodedInputs.single() == links)
    check(core.applied.getJSONObject("proxy-providers").has(SUBSCRIPTION_PROVIDER))
    for (invalid in listOf("proxies: []", "proxies: [bad]", "unknown://bad", "proxies: [")) {
        expectProfileFailure { command("replaceProfileFile", document(invalid).put("profileId", first)) }
    }
    check(export(first).contentEquals(links.toByteArray()))
}

private fun mergedProviderSettings(fixture: Fixture) = with(fixture) {
    val original = """
        defaults: &defaults {type: file, path: nodes.yaml}
        proxy-providers:
          Shared: *defaults
          Other: {<<: *defaults, path: other.yaml}
        rule-providers:
          Shared: {<<: *defaults, behavior: domain}
        group: &group {type: select, use: [Shared, Other]}
        proxy-groups:
          - {<<: *group, name: Pick}
        rules: ["RULE-SET,Shared,Pick", "MATCH,DIRECT"]
    """.trimIndent()
    command("addProfileFile", document(original))
    val applied = core.applied
    val providers = applied.getJSONObject("proxy-providers")
    val alias = providers.keys().asSequence().single { it != "Other" }
    check(alias != "Shared" && providers.getJSONObject(alias).getString("path").endsWith("/nodes.yaml"))
    check(providers.getJSONObject("Other").getString("path").endsWith("/other.yaml"))
    check(applied.getJSONObject("rule-providers").getJSONObject("Shared").getString("path").endsWith("/nodes.yaml"))
    check(applied.getJSONObject("defaults").getString("path") == "nodes.yaml")
    check(applied.getJSONObject("group").getJSONArray("use").getString(0) == "Shared")
    val use = applied.getJSONArray("proxy-groups").getJSONObject(0).getJSONArray("use")
    check(use.getString(0) == alias && use.getString(1) == "Other")
    check(applied.getJSONArray("rules").getString(0) == "RULE-SET,Shared,Pick")
    check(export(active()).contentEquals(original.toByteArray()))
}

private fun externalControllerSettings(fixture: Fixture) = with(fixture) {
    val address = "127.0.0.1:9191"
    val secret = "fixture-controller-secret"
    val origin = "https://dashboard.example"
    command("addProfileFile", document("""
        external-controller: "$address"
        secret: "$secret"
        external-controller-cors:
          allow-origins: ["$origin"]
          allow-private-network: false
    """.trimIndent()))
    check(summary().getString("controller") == address && secret !in summary().toString())
    check(core.appliedHost.getString("externalController").isEmpty())
    check(core.appliedHost.getString("secret").isEmpty() && core.appliedHost.getJSONObject("externalControllerCors").length() == 0)

    store.apply(core)
    check(core.appliedHost.getString("externalController") == address && core.appliedHost.getString("secret") == secret)
    check(!core.applied.has("secret") && !core.applied.has("external-controller") && !core.applied.has("external-controller-cors"))
    check(secret !in File(coreHome, "config.yaml").readText())
    val cors = core.appliedHost.getJSONObject("externalControllerCors")
    val origins = cors.getJSONArray("allowOrigins")
    check(origins.length() == 1 && origins.getString(0) == origin)
    check(!cors.getBoolean("allowPrivateNetwork"))

    command("replaceProfileFile", document("external-controller: $address\nsecret: null\n").put("profileId", active()))
    store.apply(core)
    check(core.appliedHost.getString("secret").isEmpty() && !core.applied.has("secret"))
}

private fun listenerWarnings(fixture: Fixture) = with(fixture) {
    val secret = "fixture-controller-secret"
    command("addProfileFile", document("external-controller: 127.0.0.1:9191\nsecret: $secret"))
    store.apply(core)
    val profile = JSONArray().put(JSONObject().put("message", "配置提示")).put("配置提示")
    val error = "Start DNS server error: Address already in use (os error 98)"
    val dns = JSONObject().put("service", "dns").put("address", "0.0.0.0:1053")
        .put("reason", "address_in_use").put("message", error)
    val faults = JSONArray().put(dns).put(dns)
    val warnings = store.displayWarnings(profile, faults)
    check(warnings.length() == 2 && warnings.getString(0) == "配置提示")
    val detail = warnings.getString(1)
    check("DNS 监听失败" in detail && "0.0.0.0:1053" in detail)
    check("已被占用" in detail && "address_in_use" in detail && error in detail)
    check(store.displayWarnings(profile, JSONArray()).toString() == JSONArray().put("配置提示").toString())
    check("1053" !in summary().getJSONArray("warnings").toString())

    dns.put("reason", "permission_denied").put("message", "Permission denied (os error 13)")
    val denied = store.displayWarnings(null, faults).getString(0)
    check("权限" in denied && "os error 13" in denied && "占用" !in denied)
    val named = JSONObject().put("service", "listener").put("name", "local").put("reason", "new_reason")
        .put("message", "failed $secret token=private-value https://example.com/private-link")
    val safe = store.displayWarnings(null, JSONArray().put(named)).getString(0)
    check("local" in safe && "new_reason" in safe && "failed" in safe)
    check(secret !in safe && "private-value" !in safe && "private-link" !in safe)
    val minimal = JSONArray().put(JSONObject().put("service", "dns").put("address", JSONObject.NULL))
    check(store.displayWarnings(null, minimal).getString(0) == "DNS 监听失败")
}

private fun listenerDiagnostics(fixture: Fixture) = with(fixture) {
    var saved = "[]"
    var writes = 0
    fun journal() = ListenerDiagnostics(saved, store::listenerWarning) {
        saved = it
        writes++
        true
    }
    val config = JSONObject().put("dns", JSONObject().put("enable", true).put("listen", "0.0.0.0:1053"))
    val general = JSONObject().put("mixedPort", 7890).put("port", 0).put("socksPort", 7891)
    val status = JSONObject().put("state", "configured")
    val fault = JSONObject().put("service", "dns").put("address", "0.0.0.0:1053")
        .put("reason", "address_in_use").put("message", "os error 98 token=private-value")
    status.put("faults", JSONArray().put(fault))
    val diagnostics = journal()
    diagnostics.configure(config, general)
    diagnostics.update(status, 1000)
    diagnostics.update(status, 1200)
    check(writes == 1 && "private-value" !in saved && "os error 98" in saved)
    check(diagnostics.scheduleDnsRetry() && !diagnostics.scheduleDnsRetry())
    val first = diagnostics.snapshot("starting")
    check(first.getBoolean("retrying") && first.getJSONArray("failures").length() == 1)
    check(diagnostics.finishRetryWait() && !diagnostics.scheduleDnsRetry())
    val running = JSONObject().put("state", "running")
    diagnostics.update(running, 2000)
    val healthy = diagnostics.snapshot("running")
    check(healthy.getJSONArray("failures").length() == 0 && writes == 2)
    val services = healthy.getJSONArray("services")
    check(services.getJSONObject(0).getInt("port") == 1053 && services.getJSONObject(0).getString("status") == "configured")
    check(services.getJSONObject(1).getInt("port") == 7890 && services.getJSONObject(2).getString("status") == "disabled")
    check(services.getJSONObject(3).getInt("port") == 7891)
    check(!first.getJSONArray("history").getJSONObject(0).has("recoveredAt"))
    val restored = journal().snapshot("stopped")
    val old = restored.getJSONArray("history").getJSONObject(0)
    check(old.getLong("at") == 1000L && old.getLong("recoveredAt") == 2000L)
    check(restored.getJSONArray("failures").length() == 0)

    diagnostics.reset()
    diagnostics.configure(config, general)
    fault.put("reason", "permission_denied")
    diagnostics.update(status, 3000)
    check(!diagnostics.scheduleDnsRetry())
    fault.put("reason", "address_not_available")
    diagnostics.update(status, 4000)
    check(diagnostics.scheduleDnsRetry())
    diagnostics.update(JSONObject().put("state", "configured"), 4100)
    check(!diagnostics.finishRetryWait())
    diagnostics.reset()
    diagnostics.configure(config, general)
    diagnostics.update(status.put("state", "running"), 5000)
    check(!diagnostics.scheduleDnsRetry())
    diagnostics.clearHistory()
    check(saved == "[]" && diagnostics.snapshot("running").getJSONArray("failures").length() == 1)
    diagnostics.update(running, 5100)
    check(saved == "[]")
    repeat(25) {
        diagnostics.update(status, 6000L + it)
        diagnostics.reset()
    }
    val limited = journal().snapshot("stopped").getJSONArray("history")
    check(limited.length() == 20 && limited.getJSONObject(0).getLong("at") == 6024L)
    check(!limited.getJSONObject(0).has("recoveredAt"))
    val broken = ListenerDiagnostics("{bad", store::listenerWarning) { false }
    broken.update(status)
    check(broken.snapshot("running").getBoolean("saveFailed"))
}

private fun pauseBeforeActiveApply(fixture: Fixture) = with(fixture) {
    val events = mutableListOf<String>()
    val firstDoc = "{\"revision-marker\":\"first\"}"
    command("addProfileFile", document(firstDoc))
    val first = active()
    beforeActiveApply = {
        check(File(coreHome, "config.yaml").readText() == firstDoc)
        events += "pause"
    }
    core.onApply = { events += it.getString("revision-marker") }
    val bad = document("{\"revision-marker\":\"bad\",\"rejectApply\":true}")
    command("addProfileFile", bad, true)
    val second = order().last()
    command("selectProfile", id(first), true)
    command("mode", id(first).put("mode", "direct"), true)
    command("scope", id(first).put("scope", "deny").put("packages", JSONArray(listOf("org.example.one"))), true)
    store.finishChange(core, true)
    check(events.isEmpty())

    expectProfileFailure { command("selectProfile", id(second), true) }
    check(active() == first && events == listOf("pause", "bad", "first"))
    events.clear()

    val good = document("{\"revision-marker\":\"second\"}")
    command("replaceProfileFile", good.put("profileId", second), true)
    beforeActiveApply = { throw ProfileException("pause failed") }
    expectProfileFailure { command("selectProfile", id(second), true) }
    check(active() == first && events.isEmpty() && File(coreHome, "config.yaml").readText() == firstDoc)
    beforeActiveApply = { events += "pause" }
    command("selectProfile", id(second), true)
    check(active() == first && events == listOf("pause", "second"))
    store.finishChange(core, false)
    check(active() == first && events == listOf("pause", "second", "first"))
}

private fun conditionalUpdatesAndLastGood(fixture: Fixture) = with(fixture) {
    val responses = ConcurrentHashMap<String, Pair<String, String>>()
    val sent = ConcurrentHashMap<String, String>()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange ->
        exchange.use {
            val path = exchange.requestURI.path
            val (tag, body) = checkNotNull(responses[path])
            exchange.responseHeaders.add("ETag", tag)
            val conditional = exchange.requestHeaders.getFirst("If-None-Match").orEmpty()
            sent[path] = conditional
            if (conditional == tag) exchange.sendResponseHeaders(304, -1)
            else {
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            }
        }
    }
    server.start()
    try {
        fun url(path: String) = JSONObject().put("url", "http://127.0.0.1:${server.address.port}$path?token=private")
        val firstBody = "{\"mode\":\"rule\",\"rules\":[\"MATCH,DIRECT\"]}\r\n"
        responses["/a"] = "a1" to firstBody
        val secondBody = "{\"mode\":\"global\",\"rules\":[\"MATCH,DIRECT\"]}"
        responses["/b"] = "b1" to secondBody
        val nodeBody = java.util.Base64.getEncoder().encodeToString("ss://YWVzLTI1Ni1nY206dGVzdA@example.com:443#node".toByteArray()) + "\r\n"
        responses["/node"] = "n1" to nodeBody
        command("addProfileUrl", url("/a"))
        val first = active()
        command("addProfileUrl", url("/b"), true)
        val second = order().last()
        command("addProfileUrl", url("/node"), true)
        check(core.decodedInputs.single() == nodeBody)
        val nodes = order().last()
        check(active() == first && core.applications == 1)
        check(export(nodes).contentEquals(nodeBody.toByteArray()))
        command("addProfileFile", document(export(nodes).decodeToString()), true)
        val importedNodes = order().last()
        command("selectProfile", id(importedNodes), true)
        val localProvider = core.applied.getJSONObject("proxy-providers").getJSONObject(SUBSCRIPTION_PROVIDER)
        check(localProvider.getString("type") == "file" && !localProvider.has("url"))
        store.finishChange(core, false)
        check(active() == first && export(importedNodes).contentEquals(nodeBody.toByteArray()))
        check(!summary().toString().contains("token=private"))
        val appliedBeforeRefresh = core.applications
        var paused = 0
        beforeActiveApply = { paused++ }
        command("refreshAllProfiles", JSONObject(), true)
        check(sent["/a"] == "a1" && sent["/b"] == "b1" && sent["/node"] == "n1")
        check(core.applications == appliedBeforeRefresh && paused == 0)
        command("selectProfile", id(nodes), true)
        store.finishChange(core, true)
        val cache = core.applied.getJSONObject("proxy-providers").getJSONObject(SUBSCRIPTION_PROVIDER).getString("path")
        command("selectProfile", id(first), true)
        store.finishChange(core, true)
        File(coreHome, cache).writeText("temporarily side-loaded nodes")
        val beforeNodeRefresh = core.applications
        command("refreshProfile", id(nodes), true)
        check(sent["/node"] == "" && core.applications == beforeNodeRefresh && active() == first)
        check(export(nodes).contentEquals(nodeBody.toByteArray()))
        command("selectProfile", id(second), true)
        store.finishChange(core, true)
        command("selectProfile", id(first), true)
        store.finishChange(core, true)

        val before = core.applications
        responses["/b"] = "b2" to "{\"mode\":\"rule\",\"rejectApply\":true}"
        command("refreshProfile", id(second), true)
        check(active() == first && core.applications == before)
        reload()
        expectProfileFailure { command("selectProfile", id(second), true) }
        check(active() == first && export(second).contentEquals(secondBody.toByteArray()))
        responses["/a"] = "a2" to "{\"rejectParse\":true}"
        expectProfileFailure { command("refreshProfile", id(first), true) }
        check(export(first).contentEquals(firstBody.toByteArray()))
        responses["/b"] = "b3" to "{\"mode\":\"direct\"}"
        expectProfileFailure { command("refreshAllProfiles", JSONObject(), true) }
        check(active() == first && export(second).decodeToString() == "{\"mode\":\"direct\"}")
    } finally {
        server.stop(0)
    }
}

private fun providerPathsAndStoppedDeletion(fixture: Fixture) = with(fixture) {
    val legacyFiles = File(coreHome, "android-profiles").apply { mkdirs() }
    val legacyCache = File(coreHome, "providers/x.yaml").apply {
        parentFile.mkdirs()
        writeText("old source")
    }
    val profile = "{\"proxy-providers\":{\"P\":{\"type\":\"file\",\"path\":\"./providers/x.yaml\"}}}"
    val raw = File(legacyFiles, "candidate-resource.yaml").apply { writeText(profile) }
    File(coreHome, "android-profile.json").writeText(JSONObject().put("id", "old").put("revision", raw.name)
        .put("yamlScope", JSONObject().put("scope", "all")).put("yamlMode", "rule").toString())
    reload()
    store.apply(core)
    fun provider() = core.applied.getJSONObject("proxy-providers").getJSONObject("P").getString("path")
    val firstPath = provider()
    check(File(coreHome, firstPath).readText() == "old source")
    command("addProfileFile", document(profile))
    val second = order().last()
    command("selectProfile", id(second), true)
    val secondPath = provider()
    check(firstPath != secondPath && !File(coreHome, secondPath).exists())
    File(coreHome, secondPath).apply { parentFile.mkdirs(); writeText("new source") }
    store.finishChange(core, false)
    check(provider() == firstPath && File(coreHome, firstPath).readText() == "old source")
    check(legacyCache.readText() == "old source" && active() == "old")

    val bad = document("{\"rejectApply\":true}").put("profileId", second)
    command("replaceProfileFile", bad)
    expectProfileFailure { command("deleteProfile", id("old")) }
    check(active() == "old" && order() == listOf("old", second))
    command("replaceProfileFile", document(profile).put("profileId", second))
    command("deleteProfile", id("old"))
    check(active() == second && order() == listOf(second) && provider() == secondPath)
    check(File(coreHome, secondPath).readText() == "new source")
    command("deleteProfile", id(second))
    reload()
    check(!summary().getBoolean("hasProfile") && order().isEmpty())
    expectProfileFailure { command("deleteProfile", id(second)) }
}

private const val SHARED_PROVIDERS = """{"proxy-providers":{"Shared":{"type":"file","path":"proxy.yaml"}},"rule-providers":{"Shared":{"type":"file","path":"rule.yaml","behavior":"domain"}}}"""

private fun resourceStatusIsolation(fixture: Fixture) = with(fixture) {
    command("addProfileFile", document(SHARED_PROVIDERS).put("name", "同名.yaml"))
    val a = active()
    command("addProfileFile", document(SHARED_PROVIDERS).put("name", "同名.yaml"))
    val b = order().last()
    check(a != b)
    val geo = File(coreHome, "Country.mmdb").apply { writeText("geo") }.lastModified()
    fun proxyName() = core.applied.getJSONObject("proxy-providers").keys().next()
    fun proxy(count: Int, updatedAt: Long?) = provider("proxy", count, updatedAt, proxyName())
    fun proxyEvent(phase: String) = resourceEvent("proxyProvider", phase, proxyName())

    core.providers = JSONArray(listOf(proxy(11, 1000),
        provider("rule", 12, 1001).put("behavior", "domain").put("format", "mrs")))
    store.onResourceEvent(proxyEvent("failed"))
    store.onResourceEvent(resourceEvent("ruleProvider", "updated"))
    store.onResourceEvent(resourceEvent("geo", "failed", "MMDB"))
    store.syncResources(core)
    store.onResourceEvent(proxyEvent("updating"))
    store.syncResources(core)
    check(resource("proxy").getString("phase") == "updating")

    command("selectProfile", id(b), true)
    store.onResourceEvent(resourceEvent("ruleProvider", "failed"))
    check(active() == a && resource("rule").getString("phase") == "updated")
    store.finishChange(core, true)
    check(!resource("proxy").has("lastError") && !resource("proxy").has("count"))
    expectProfileFailure {
        command("resourceFile", document("[]").put("profileId", a).put("kind", "proxy").put("name", "Shared"))
    }
    expectProfileFailure { command("resourceUpdateAll", id(a)) }
    core.providers = JSONArray()
    command("resourceFile", document("[]").put("kind", "proxy").put("name", "Shared"))
    core.providers = JSONArray(listOf(proxy(21, 2000), provider("rule", 22, 2001)))
    store.onResourceEvent(proxyEvent("updated"))
    store.onResourceEvent(resourceEvent("ruleProvider", "failed"))
    store.syncResources(core)

    reload()
    check(active() == b)
    checkResource("proxy", 21, 2000, "updated")
    checkResource("rule", 22, 2001, "failed")
    check(resource("geo", "MMDB").getLong("updatedAt") == geo)
    check(resource("geo", "MMDB").getString("phase") == "failed")

    command("selectProfile", id(a))
    core.providers = JSONArray(listOf(proxy(0, null)))
    store.syncResources(core)
    checkResource("proxy", 11, 1000, "failed")
    check(resource("proxy").getString("lastError") == "代理源更新失败")
    checkResource("rule", 12, 1001, "updated")
    val rule = resource("rule")
    check(rule.getString("behavior") == "domain" && rule.getString("format") == "mrs" && !rule.getBoolean("canSideLoad"))
    command("selectProfile", id(b))
    checkResource("proxy", 21, 2000, "updated")
    checkResource("rule", 22, 2001, "failed")

    command("replaceProfileFile", document(SHARED_PROVIDERS.dropLast(1) + ",\"mode\":\"direct\"}").put("profileId", a))
    command("selectProfile", id(a))
    check(!resource("proxy").has("lastError") && !resource("proxy").has("count"))
    check(!resource("rule").has("phase") && !resource("rule").has("updatedAt"))
    core.providers = JSONArray(listOf(proxy(31, 3000)))
    store.syncResources(core)
    check(resource("proxy").getLong("updatedAt") == 3000L)
    command("deleteProfile", id(b))
    check(storage.readResourceStatus(b) == null && storage.readResourceStatus(a) != null)
    command("deleteProfile", id(a))
    reload()
    check(storage.readResourceStatus(a) == null && storage.readResourceStatus(null) != null)
    check(File(coreHome, "Country.mmdb").isFile)
}

private fun providerNameCollisions(fixture: Fixture) = with(fixture) {
    val url = "https://example.com/share?token=private"
    val document = """
        {
          "secret": "original-secret",
          "proxy-providers": {
            "Shared": {"type":"http", "url":"$url", "filter":"Shared"},
            "Hidden": {"type":"file", "path":"hidden.yaml"},
            "ZZZ": {"type":"file", "path":"other.yaml"},
            "42": {"type":"file", "path":"number.yaml"}
          },
          "rule-providers": {
            "Shared": {"type":"http", "url":"$url", "behavior":"domain"},
            "Hidden": {"type":"inline", "behavior":"domain", "payload":["example.com"]},
            "42": {"type":"inline", "behavior":"domain", "payload":["example.com"]}
          },
          "proxy-groups": [
            {"name":"Pick 🧭", "type":"select", "Use":"Shared", "icon":"Hidden", "use-position":{"Shared":2}},
            {"name":"List", "type":"select", "use":["ZZZ","Hidden",42.0], "filter":"Shared"},
            {"name":"All", "type":"select", "Include-All":"yes", "use":["Shared"], "include-all-proxies":false},
            {"name":"Providers", "type":"select", "include-all-providers":1, "include-all-proxies":false}
          ],
          "proxies": [{"name":"Shared","type":"direct"}],
          "sub-rules": {"extra":["RULE-SET,Shared,Pick 🧭"]},
          "rules": ["RULE-SET,Hidden,Pick 🧭", "RULE-SET,Shared,List", "MATCH,All"]
        }
    """.trimIndent().replace("\n", "\r\n")
    val original = JSONObject(document)
    val proxyDefault = "proxies/${profileHash("MD5", url)}"
    val ruleDefault = "rules/${profileHash("MD5", url)}"
    fun cache(relative: String): File = File(coreHome, relative).apply { parentFile.mkdirs() }
    cache(proxyDefault).writeText("old proxy")
    cache("$proxyDefault.subscription-info").writeText("old info")
    cache(ruleDefault).writeText("old rule")
    val oldHome = File(coreHome, "android-profiles").apply { mkdirs() }
    val revision = "candidate-collision.yaml"
    File(oldHome, revision).writeText("\uFEFF$document")
    File(coreHome, "android-profile.json").writeText(legacyProfile("old", revision)
        .put("yamlScope", JSONObject().put("scope", "all")).put("yamlMode", "rule")
        .put("selection", JSONObject().put("Pick 🧭", "saved node")).toString())
    reload()
    store.apply(core)

    val applied = core.applied
    val proxies = applied.getJSONObject("proxy-providers")
    val rules = applied.getJSONObject("rule-providers")
    val alias = proxies.keys().asSequence().single { proxies.getJSONObject(it).optString("filter") == "Shared" }
    val hidden = proxies.keys().asSequence().single { proxies.getJSONObject(it).optString("path").endsWith("/hidden.yaml") }
    val numeric = proxies.keys().asSequence().single { proxies.getJSONObject(it).optString("path").endsWith("/number.yaml") }
    check(!proxies.has("Shared") && !proxies.has("Hidden") && !proxies.has("42"))
    check(rules.has("Shared") && rules.has("Hidden") && rules.has("42"))
    val proxyPath = proxies.getJSONObject(alias).getString("path")
    val rulePath = rules.getJSONObject("Shared").getString("path")
    check(proxyPath.endsWith("/$proxyDefault") && rulePath.endsWith("/$ruleDefault"))
    check(cache(proxyPath).readText() == "old proxy" && cache(rulePath).readText() == "old rule")
    check(cache("$proxyPath.subscription-info").readText() == "old info")
    val groups = applied.getJSONArray("proxy-groups").resourceRows()
    check(groups[0].getString("Use") == alias && groups[0].getJSONObject("use-position").getInt(alias) == 2)
    check(groups[0].getString("icon") == "Hidden" && groups[0].getString("name") == "Pick 🧭")
    check(groups[1].getJSONArray("use").toString() == JSONArray(listOf("ZZZ", hidden, numeric)).toString())
    check(groups[1].getString("filter") == "Shared")
    for (index in listOf(2, 3)) {
        check(groups[index].getJSONArray("use").toString() == JSONArray(listOf(numeric, hidden, alias, "ZZZ")).toString())
    }
    check(!groups[2].getBoolean("Include-All") && groups[2].getBoolean("include-all-proxies"))
    check(!groups[3].getBoolean("include-all-providers") && !groups[3].getBoolean("include-all-proxies"))
    for (key in listOf("rules", "sub-rules", "proxies")) check(applied.get(key).toString() == original.get(key).toString())
    check(core.selections.getString("Pick 🧭") == "saved node")
    check(export("old").contentEquals("\uFEFF$document".toByteArray()))
    check(coreHome.listFiles().orEmpty().none { it.name.startsWith("android-runtime-") })

    fun resourceArgs(kind: String, name: String, args: JSONObject = id("old")) = args.put("kind", kind).put("name", name)
    core.providers = JSONArray(listOf(provider("proxy", 7, 777, alias).put("vehicleType", "Http"),
        provider("rule", 9, 999).put("vehicleType", "Http")))
    store.syncResources(core)
    check(resource("proxy").getLong("count") == 7L && resource("rule").getLong("count") == 9L)
    check(!resource("rule", "Hidden").getBoolean("canSideLoad"))
    check(!summary().toString().contains(alias) && !summary().toString().contains("original-secret") && !summary().toString().contains("token=private"))
    command("resourceFile", resourceArgs("proxy", "Shared", document("proxy data")))
    check(cache(proxyPath).readText() == "proxy data" && cache(rulePath).readText() == "old rule")
    command("resourceFile", resourceArgs("rule", "Shared", document("rule data")))
    check(cache(proxyPath).readText() == "proxy data" && cache(rulePath).readText() == "rule data")
    command("resourceFile", resourceArgs("proxy", "Hidden", document("hidden proxy data")))
    check(cache(proxies.getJSONObject(hidden).getString("path")).readText() == "hidden proxy data")
    command("resourceUpdate", resourceArgs("proxy", "Hidden"), running = true)
    check(core.providerOps.last() == "provider.update" to ResourceKey("proxy", hidden))
    core.providerOps.clear()
    command("resourceUpdateAll", id("old"))
    check(core.providerOps.filter { it.first == "provider.update" }.map { it.second }.toSet() ==
        setOf(ResourceKey("proxy", alias), ResourceKey("rule", "Shared")))
    check(store.onResourceEvent(resourceEvent("proxyProvider", "failed", alias)))
    check(!store.onResourceEvent(resourceEvent("proxyProvider", "updated", "Shared")))
    store.syncResources(core)
    check(resource("proxy").getString("phase") == "failed" && resource("rule").getString("phase") == "updated")

    val moduleName = "mitm-0123456789ab"
    val normal = document("""{"proxy-providers":{"Shared":{"type":"file","path":"shared.yaml"}, "$moduleName":{"type":"file","path":"module-name.yaml"}}}""")
    command("addProfileFile", normal)
    val other = order().last()
    command("selectProfile", id(other), running = true)
    check(core.applied.getJSONObject("proxy-providers").has("Shared"))
    store.finishChange(core, false)
    check(core.applied.getJSONObject("proxy-providers").has(alias))
    check(core.selections.getString("Pick 🧭") == "saved node" && active() == "old")
    reload()
    check(resource("proxy").getString("phase") == "failed")
    command("resourceUpdate", resourceArgs("proxy", "Shared"))
    check(core.providerOps.last() == "provider.update" to ResourceKey("proxy", alias))
    command("selectProfile", id(other))
    command("resourceUpdate", resourceArgs("proxy", "Shared", id(other)))
    check(core.providerOps.last() == "provider.update" to ResourceKey("proxy", "Shared"))
    command("resourceUpdate", resourceArgs("proxy", moduleName, id(other)))
    check(core.providerOps.last() == "provider.update" to ResourceKey("proxy", moduleName))
    core.generatedRule = moduleName
    val before = core.providerOps.size
    expectProfileFailure { command("resourceUpdate", resourceArgs("proxy", moduleName, id(other))) }
    check(core.providerOps.size == before)
}

private fun resourceStatusMigration(fixture: Fixture) = with(fixture) {
    val oldHome = File(coreHome, "android-profiles").apply { mkdirs() }
    val revision = "candidate-previous.yaml"
    File(oldHome, revision).writeText(SHARED_PROVIDERS)
    File(coreHome, "android-profile.json").writeText(legacyProfile("old", revision).toString())
    val oldStatus = legacyResourceStatus(revision)
    reload()
    check(!oldStatus.exists())
    checkResource("proxy", 8, 600, "failed")
    checkResource("rule", 9, 601, "updated")
    command("addProfileFile", document(SHARED_PROVIDERS))
    val newId = order().last()
    command("selectProfile", id(newId))
    check(!resource("proxy").has("lastError") && !resource("rule").has("count"))
    check(resource("geo", "MMDB").getString("phase") == "failed")
    reload()
    command("selectProfile", id("old"))
    checkResource("proxy", 8, 600, "failed")
    checkResource("rule", 9, 601, "updated")

    command("selectProfile", id(newId))
    storage.discardResources("old")
    legacyResourceStatus(revision, count = 777)
    reload()
    check(!resource("proxy").has("lastError"))
    command("selectProfile", id("old"))
    checkResource("proxy", 777, 600, "failed")

    legacyResourceStatus(revision, count = 999)
    reload()
    checkResource("proxy", 777, 600, "failed")
}

private fun ambiguousResourceStatusMigration(fixture: Fixture) = with(fixture) {
    val revision = "candidate-shared.yaml"
    val a = legacyProfile("a", revision)
    val b = legacyProfile("b", revision)
    File(coreHome.parentFile, "concord-profiles/originals/$revision").writeText(SHARED_PROVIDERS)
    storage.save(JSONObject().put("active", "a").put("profiles", JSONObject().put("a", a).put("b", b)))
    val oldStatus = legacyResourceStatus(revision)
    reload()
    check(storage.readResourceStatus("a") == null && storage.readResourceStatus("b") == null)
    check(!oldStatus.exists() && !resource("proxy").has("lastError"))
    check(resource("geo", "MMDB").getString("phase") == "failed")
    command("deleteProfile", id("b"))
    reload()
    check(!resource("proxy").has("lastError"))
    legacyResourceStatus("candidate-unmatched.yaml")
    reload()
    check(!oldStatus.exists() && storage.readResourceStatus("a") == null)
}

private fun Fixture.legacyResourceStatus(revision: String, count: Long = 8): File {
    val rows = JSONArray().put(status("proxy", "Shared", count, 600, "failed"))
        .put(status("rule", "Shared", 9, 601, "updated"))
        .put(status("geo", "MMDB", 0, 0, "failed"))
    return File(coreHome.parentFile, "concord-profiles/resources.json").apply {
        writeText(JSONObject().put("revision", revision).put("resources", rows).toString())
    }
}

private fun legacyProfile(id: String, revision: String) = JSONObject().put("id", id).put("revision", revision)
    .put("name", "同名").put("yamlScope", JSONObject().put("scope", "all")).put("yamlMode", "rule")

private fun status(kind: String, name: String, count: Long, updatedAt: Long, phase: String) = JSONObject()
    .put("kind", kind).put("name", name).put("count", count).put("updatedAt", updatedAt).put("phase", phase)
    .put("lastError", "legacy error".takeIf { phase == "failed" })

private fun provider(type: String, count: Int, updatedAt: Long?, name: String = "Shared") = JSONObject().put("name", name)
    .put("type", type).put("vehicleType", "File").put("count", count).put("updatedAt", updatedAt ?: JSONObject.NULL)

private fun resourceEvent(kind: String, phase: String, name: String = "Shared") = JSONObject()
    .put("type", "resourceUpdate").put("kind", kind).put("name", name).put("phase", phase)

private fun Fixture.resource(kind: String, name: String = "Shared") = summary().getJSONArray("resources").resourceRows()
    .single { it.getString("kind") == kind && it.getString("name") == name }

private fun Fixture.checkResource(kind: String, count: Long, updatedAt: Long, phase: String) {
    val row = resource(kind)
    check(row.getLong("count") == count && row.getLong("updatedAt") == updatedAt && row.getString("phase") == phase) {
        "Unexpected $kind resource: $row"
    }
}

private fun resourceStatusPages() {
    val rows = JSONArray((0 until 150).map { i -> status("rule", "$i-${"r".repeat(600)}", 0, 0, "failed") })
    val pages = ResourcePages()
    val a = pages.first("a", rows)
    val aVersion = a.getLong("resourceVersion")
    val offset = a.getInt("resourcesNextOffset")
    val rest = pages.page(aVersion, offset, "a")
    check(a.getJSONArray("resources").length() + rest.getJSONArray("resources").length() == rows.length())
    check(pages.page(aVersion, offset).toString() == rest.toString())
    val b = pages.first("b", rows)
    val bVersion = b.getLong("resourceVersion")
    check(bVersion != aVersion && pages.page(aVersion, offset).getBoolean("stale"))
    val wrongProfile = pages.page(bVersion, offset, "a")
    check(wrongProfile.getBoolean("stale") && wrongProfile.getJSONArray("resources").length() == 0)
}

private fun concurrentOrder(fixture: Fixture) = with(fixture) {
    repeat(4) { command("addProfileFile", document("{\"name\":$it}")) }
    val (a, b, c, d) = order()
    command("deleteProfile", id(b))
    command("addProfileFile", document("{}"))
    val e = order().last()
    val drawer = listOf(a, b, c, d)
    val reordered = listOf(d, b, a, c)
    command("saveProfileOrder", ordering(reordered, drawer))
    check(order() == listOf(d, a, c, e))
    command("saveProfileOrder", ordering(reordered, drawer))
    expectProfileFailure { command("saveProfileOrder", ordering(listOf(c, b, d, a), drawer)) }
    expectProfileFailure { command("saveProfileOrder", ordering(listOf(d, a, a, c), drawer)) }
    expectProfileFailure { command("saveProfileOrder", ordering(listOf(d, a, c, "unknown"), drawer)) }
    expectProfileFailure { command("saveProfileOrder", ordering(listOf(d, a), drawer)) }
    reload()
    check(order() == listOf(d, a, c, e) && active() == a)
}

private fun ordering(next: List<String>, previous: List<String>) = JSONObject()
    .put("ids", JSONArray(next)).put("previousIds", JSONArray(previous))

private fun id(id: String) = JSONObject().put("profileId", id)

private fun expectProfileFailure(action: () -> Unit) {
    val error = runCatching(action).exceptionOrNull()
    check(error is ProfileException && error !is ProfileRecoveryException) { "Expected command failure but got $error" }
}

private inline fun sandbox(test: (Fixture) -> Unit) {
    val dir = Files.createTempDirectory("profile-store-test-").toFile()
    try {
        test(Fixture(dir))
    } finally {
        dir.deleteRecursively()
    }
}

private class Fixture(dir: File) {
    private val context = Context(dir)
    val storage = ProfileStorage(context)
    private val documents = File(dir, "documents").apply { mkdirs() }
    val coreHome = File(dir, "concord")
    val core = CoreRpc(coreHome)
    var beforeActiveApply: () -> Unit = {}
    var store = newStore()
        private set

    private fun newStore() = ProfileStore(context) { beforeActiveApply() }

    fun reload() { store = newStore() }

    fun summary() = store.summary()

    fun order(): List<String> = summary().getJSONArray("profileOrder").let { order ->
        (0 until order.length()).map(order::getString)
    }

    fun active(): String = checkNotNull(store.activeId)

    fun command(action: String, args: JSONObject, running: Boolean = false) = store.command(action, args, core, running)

    fun document(text: String): JSONObject = register(File.createTempFile("fixture-", ".yaml", documents).apply { writeText(text) })

    fun export(id: String): ByteArray {
        val file = File.createTempFile("export-", ".yaml", documents).apply { writeText("will be truncated") }
        command("exportProfile", register(file).put("profileId", id))
        return file.readBytes()
    }

    private fun register(file: File): JSONObject {
        val uri = "content://profiles.test/${file.name}"
        context.contentResolver.files[uri] = file
        return JSONObject().put("uri", uri)
    }
}
