package org.concord.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File

class CoreRpc(private val home: File) {
    private var seq = 0L
    private var mode = "rule"
    var selections = JSONObject()
    var applied = JSONObject()
    lateinit var appliedHost: JSONObject
        private set
    var providers = JSONArray()
    var generatedRule: String? = null
    internal val providerOps = mutableListOf<Pair<String, ResourceKey>>()
    private val listeners = mutableSetOf<(JSONObject) -> Unit>()
    var builds = 0
        private set
    var applications = 0
        private set
    var onApply: (JSONObject) -> Unit = {}

    fun call(method: String, params: JSONObject = JSONObject()): JSONObject = when (method) {
        "profile.inspect" -> {
            val config = profile(params)
            val result = JSONObject().put("proxyGroups", config.optJSONArray("proxy-groups")?.length() ?: 0)
                .put("proxies", config.optJSONArray("proxies")?.length() ?: 0)
                .put("rules", config.optJSONArray("rules")?.length() ?: 0)
            (preservedSections + "rules").forEach(config::remove)
            result.put("config", config)
        }
        "profile.build" -> {
            builds++
            val original = profile(params)
            val overlay = params.getJSONObject("overlay")
            for (key in preservedSections + "rules") original.opt(key)?.let { overlay.put(key, it) }
            val output = File(home, params.getJSONObject("output").getString("file"))
            output.writeText(buildString { yaml(overlay, 0) })
            JSONObject().put("file", output.name)
        }
        "config.validate" -> JSONObject().put("issues", JSONArray().apply {
            if (profile(params).optBoolean("rejectParse")) put(JSONObject().put("message", "invalid fixture YAML"))
        })
        "config.apply" -> {
            val original = if (params.has("profile")) profile(params) else parse(File(home, "config.yaml"))
            val overlay = params.optJSONObject("overlay")
            val config = overlay?.copyProfileJson()?.apply {
                for (key in preservedSections) original.opt(key)?.let { put(key, it) }
                val rules = optJSONArray("rules").resourceValues() + original.optJSONArray("rules").resourceValues()
                if (rules.isNotEmpty()) put("rules", JSONArray(rules))
            } ?: original
            if (overlay != null) File(home, "config.yaml").writeText(config.toString())
            applied = config
            appliedHost = params.getJSONObject("host")
            applications++
            onApply(config)
            if (config.optBoolean("rejectApply")) throw CoreRpcException(JSONObject().put("message", "invalid fixture rules"))
            selections = params.getJSONObject("selection").copyProfileJson()
            mode = config.optString("mode", "rule")
            seq++
            JSONObject()
        }
        "config.patch" -> {
            mode = params.getString("mode")
            seq++
            JSONObject()
        }
        "config.general" -> JSONObject().put("seq", seq).put("mode", mode).put("selections", selections)
        "provider.list" -> JSONObject().put("providers", providers)
        "provider.get" -> {
            val name = params.getString("name")
            val (key, selected) = findProvider(name)
            if (selected.optString("type") == "inline") throw CoreRpcException(JSONObject().put("message", "provider not found"))
            JSONObject().put("type", key.kind).put("name", name)
        }
        "convert.subscription" -> JSONObject().put("proxies", JSONArray().put(JSONObject().put("name", "node")))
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
            else JSONObject(checkNotNull(ProfileYaml.mapping(text)))
        config.apply { if (!has("tun")) put("tun", JSONObject()) }
    } catch (_: Exception) {
        throw CoreRpcException(JSONObject().put("message", "invalid fixture document"))
    }

    private fun StringBuilder.yaml(value: Any, indent: Int, compact: Boolean = false) {
        val space = " ".repeat(indent)
        when (value) {
            is JSONObject -> value.keys().asSequence().forEachIndexed { index, key ->
                if (!compact || index != 0) append(space)
                append(if (key.matches(Regex("[a-zA-Z_-][a-zA-Z0-9_-]*"))) key else JSONObject.quote(key)).append(':')
                yamlChild(value.get(key), indent)
            }
            is JSONArray -> for (index in 0 until value.length()) {
                if (!compact || index != 0) append(space)
                append('-')
                val child = value.get(index)
                if (child is JSONObject && child.length() != 0) {
                    append(' ')
                    yaml(child, indent + 2, compact = true)
                } else if (child is JSONArray && child.length() != 0) {
                    append(' ')
                    yaml(child, indent + 2, compact = true)
                } else yamlChild(child, indent)
            }
        }
    }

    private fun StringBuilder.yamlChild(value: Any, indent: Int) {
        if ((value is JSONObject && value.length() != 0) || (value is JSONArray && value.length() != 0)) {
            append('\n')
            yaml(value, indent + 2)
        } else {
            append(' ').append(if (value is String) JSONObject.quote(value) else value.toString()).append('\n')
        }
    }

    private fun JSONArray?.resourceValues(): List<Any> = if (this == null) emptyList() else (0 until length()).map(::get)

    private companion object {
        val preservedSections = listOf("proxies", "proxy-groups", "sub-rules")
    }
}

class CoreRpcException(val error: JSONObject) : IllegalStateException(error.optString("message"))
