package org.concord.android

import org.json.JSONArray
import org.json.JSONObject
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.schema.CoreSchema
import java.io.Closeable
import java.io.File

class CoreRpc(private val home: File) {
    private var seq = 0L
    private var mode = "rule"
    var selections = JSONObject()
    var applied = JSONObject()
    lateinit var appliedHost: JSONObject
        private set
    val decodedInputs = mutableListOf<String>()
    var providers = JSONArray()
    var generatedRule: String? = null
    internal val providerOps = mutableListOf<Pair<String, ResourceKey>>()
    private val listeners = mutableSetOf<(JSONObject) -> Unit>()
    private var fellBack = false
    var applications = 0
        private set
    var onApply: (JSONObject) -> Unit = {}

    fun call(method: String, params: JSONObject = JSONObject()): JSONObject = when (method) {
        "config.validate" -> JSONObject().put("issues", JSONArray().apply {
            if (profile(params).optBoolean("rejectParse")) put(JSONObject().put("message", "invalid fixture YAML"))
        })
        "config.apply" -> {
            val source = params.getJSONObject("source")
            check(params.length() == 1 && source.length() == 1)
            val setup = source.getJSONObject("whole")
            val file = File(setup.getString("path"))
            check(file == File(home, "config.yaml").absoluteFile)
            val config = parse(file)
            applied = config
            appliedHost = setup.getJSONObject("host")
            applications++
            onApply(config)
            if (config.optBoolean("rejectApply")) throw CoreRpcException(JSONObject().put("message", "invalid fixture rules"))
            fellBack = config.optBoolean("fallBackOnApply")
            selections = if (fellBack) JSONObject() else setup.getJSONObject("selection").copyProfileJson()
            mode = if (fellBack) "rule" else config.optString("mode", "rule")
            seq++
            JSONObject()
        }
        "config.patch" -> {
            mode = params.getString("mode")
            seq++
            JSONObject()
        }
        "config.general" -> JSONObject().put("seq", seq).put("mode", mode).put("selections", selections)
            .put("fellBack", fellBack)
        "provider.list" -> JSONObject().put("providers", providers)
        "provider.get" -> {
            val name = params.getString("name")
            val (key, selected) = findProvider(name)
            if (selected.optString("type") == "inline") throw CoreRpcException(JSONObject().put("message", "provider not found"))
            JSONObject().put("type", key.kind).put("name", name)
        }
        "convert.decodeLinks" -> {
            val input = params.getJSONArray("lines")
            check(params.length() == 1 && input.length() == 1)
            val text = input.getString(0)
            decodedInputs.add(text)
            val links = if ("://" in text) text else runCatching {
                java.util.Base64.getMimeDecoder().decode(text).decodeToString()
            }.getOrDefault("")
            val nodes = JSONArray()
            for (link in links.lineSequence()) {
                if (link.startsWith("ss://")) nodes.put(JSONObject().put("name", link.substringAfter('#')))
            }
            JSONObject().put("results", JSONArray().put(nodes))
        }
        "provider.update", "provider.sideLoad" -> providerOperation(method, params)
        "geo.update" -> {
            val key = ResourceKey("geo", params.getString("type"))
            providerOps.add(method to key)
            emit(key, "updated")
            JSONObject()
        }
        else -> error("Unexpected RPC method $method")
    }

    @Suppress("UNUSED_PARAMETER")
    fun watch(method: String, params: JSONObject, listener: (JSONObject) -> Unit): Closeable {
        listeners.add(listener)
        return Closeable { listeners.remove(listener) }
    }

    private fun findProvider(name: String): Pair<ResourceKey, JSONObject> {
        // 382aeab drops the type param and looks in rules first, including unlisted inline ones.
        val rule = applied.optJSONObject("rule-providers")?.optJSONObject(name)
            ?: if (name == generatedRule) JSONObject().put("type", "inline") else null
        if (rule != null) return ResourceKey("rule", name) to rule
        val proxy = applied.optJSONObject("proxy-providers")?.optJSONObject(name)
            ?: throw CoreRpcException(JSONObject().put("message", "provider not found"))
        return ResourceKey("proxy", name) to proxy
    }

    private fun providerOperation(method: String, params: JSONObject): JSONObject {
        val (key, selected) = findProvider(params.getString("name"))
        providerOps.add(method to key)
        if (method == "provider.sideLoad") {
            val path = selected.profileText("path") ?: throw CoreRpcException(JSONObject().put("message", "not external provider"))
            File(home, path).apply { parentFile.mkdirs(); writeText(params.getString("data")) }
        }
        emit(key, "updated")
        return JSONObject()
    }

    private fun emit(key: ResourceKey, phase: String) {
        val kind = when (key.kind) {
            "proxy" -> "proxyProvider"
            "rule" -> "ruleProvider"
            else -> "geo"
        }
        val event = JSONObject().put("type", "resourceUpdate").put("kind", kind).put("name", key.name).put("phase", phase)
        listeners.forEach { it(event) }
    }

    private fun profile(params: JSONObject): JSONObject = parse(File(params.getJSONObject("profile").getString("path")))

    private fun parse(file: File): JSONObject = try {
        val text = file.readText().trimStart('\uFEFF')
        val config = if (text.isBlank()) JSONObject() else if (text.trimStart().startsWith('{')) JSONObject(text)
            else JSONObject(Load(LoadSettings.builder().setSchema(CoreSchema()).build()).loadFromString(text) as Map<*, *>)
        config.apply { if (!has("tun")) put("tun", JSONObject()) }
    } catch (_: Exception) {
        throw CoreRpcException(JSONObject().put("message", "invalid fixture document"))
    }
}

class CoreRpcException(val error: JSONObject) : IllegalStateException(error.optString("message"))
