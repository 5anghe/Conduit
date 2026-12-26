package org.concord.android

import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

internal fun profileHash(algorithm: String, value: String): String = MessageDigest.getInstance(algorithm)
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

internal fun isolatedProviderPaths(config: JSONObject, profile: JSONObject,
                                  isolate: (id: String, path: String, url: String?, legacy: Boolean) -> String): Map<ResourceKey, String> {
    val paths = mutableMapOf<ResourceKey, String>()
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
            val kind = if (section == "proxy-providers") "proxy" else "rule"
            paths[ResourceKey(kind, name)] = isolate(id, path, url, legacy)
        }
    }
    return paths
}
