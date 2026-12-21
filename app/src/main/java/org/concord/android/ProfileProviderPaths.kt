package org.concord.android

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

internal fun profileHash(algorithm: String, value: String): String = MessageDigest.getInstance(algorithm)
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

// Compose uses RFC 6901 paths. Provider names are single keys even when they contain '/' or '~'.
internal class ProfilePatch {
    val entries = JSONArray()

    fun replace(value: Any, vararg keys: String) {
        entries.put(JSONObject().put("op", "replace").put("path", pointer(keys)).put("value", value))
    }

    fun delete(vararg keys: String) {
        entries.put(JSONObject().put("op", "delete").put("path", pointer(keys)))
    }

    private fun pointer(keys: Array<out String>) = keys.joinToString("/", prefix = "/") {
        it.replace("~", "~0").replace("/", "~1")
    }
}

internal fun ProfilePatch.isolateProviders(config: JSONObject, profile: JSONObject, names: ProfileProviderNames,
                                          isolate: (id: String, path: String, url: String?, legacy: Boolean) -> String) {
    val id = profile.getString("id")
    val legacy = profile.optBoolean("legacyResources")
    for ((section, cache) in listOf("proxy-providers" to "proxies", "rule-providers" to "rules")) {
        val providers = config.optJSONObject(section) ?: continue
        for (name in providers.keys()) {
            val provider = providers.optJSONObject(name) ?: continue
            val type = provider.optString("type").lowercase(Locale.ROOT)
            if (type != "http" && type != "file") continue
            val url = provider.profileText("url")?.takeIf { type == "http" }
            val path = provider.profileText("path")?.takeIf(String::isNotEmpty)
                ?: url?.let { "$cache/${profileHash("MD5", it)}" } ?: continue
            if (section == "proxy-providers" && name == SUBSCRIPTION_PROVIDER && path == profile.profileText("nodeCache")) continue
            val target = if (section == "proxy-providers") names.toCore(ResourceKey("proxy", name)).name else name
            replace(isolate(id, path, url, legacy), section, target, "path")
        }
    }
}
