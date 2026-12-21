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
    private var fellBack = false
    var previews = 0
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
        "profile.preview" -> {
            previews++
            check(params.getBoolean("document"))
            val original = parse(File(params.getJSONObject("compose").getJSONObject("source").getString("path")))
            JSONObject().put("document", buildString { yaml(original, 0) })
        }
        "config.validate" -> JSONObject().put("issues", JSONArray().apply {
            if (profile(params).optBoolean("rejectParse")) put(JSONObject().put("message", "invalid fixture YAML"))
        })
        "config.apply" -> {
            val source = params.getJSONObject("source")
            check(params.length() == 1 && source.length() == 1)
            val setup = source.optJSONObject("whole") ?: source.getJSONObject("compose")
            val recipe = if (source.has("compose")) setup.getJSONObject("compose") else null
            val file = File((recipe?.getJSONObject("source") ?: setup).getString("path"))
            check(file == File(home, "config.yaml").absoluteFile)
            val config = parse(file)
            if (recipe != null) {
                val patch = recipe.getJSONArray("patch")
                check(patch.length() > 0)
                for (entry in patch.resourceRows()) applyPatch(config, entry)
            }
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

    private fun applyPatch(config: JSONObject, entry: JSONObject) {
        val path = entry.getString("path")
        check(path.startsWith('/'))
        val parts = path.drop(1).split('/').map { it.replace("~1", "/").replace("~0", "~") }
        var parent: Any = config
        for (key in parts.dropLast(1)) {
            parent = when (parent) {
                is JSONArray -> parent.get(key.toInt())
                is JSONObject -> parent.get(key)
                else -> error("Invalid patch path $path")
            }
        }
        val key = parts.last()
        when (entry.getString("op")) {
            "delete" -> check((parent as JSONObject).remove(key) != null)
            "replace" -> when (parent) {
                is JSONObject -> parent.put(key, entry.get("value"))
                is JSONArray -> parent.put(key.toInt(), entry.get("value"))
                else -> error("Invalid patch path $path")
            }
            else -> error("Unexpected patch $entry")
        }
    }

    private companion object {
        val preservedSections = listOf("proxies", "proxy-groups", "sub-rules")
    }
}

class CoreRpcException(val error: JSONObject) : IllegalStateException(error.optString("message"))
