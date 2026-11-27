package org.concord.android

import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

internal fun profileHash(algorithm: String, value: String): String = MessageDigest.getInstance(algorithm)
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

internal fun profileProviderOverlay(config: JSONObject, profile: JSONObject,
                                   isolate: (id: String, path: String, url: String?, legacy: Boolean) -> String): JSONObject? {
    val id = profile.getString("id")
    val legacy = profile.optBoolean("legacyResources")
    val overlay = config.copyProfileJson()
    var changed = false
    for ((section, cache) in listOf("proxy-providers" to "proxies", "rule-providers" to "rules")) {
        val providers = overlay.optJSONObject(section) ?: continue
        for (name in providers.keys()) {
            val provider = providers.optJSONObject(name) ?: continue
            val type = provider.optString("type").lowercase(Locale.ROOT)
            if (type != "http" && type != "file") continue
            val url = provider.profileText("url")?.takeIf { type == "http" }
            val path = provider.profileText("path")?.takeIf(String::isNotEmpty)
                ?: url?.let { "$cache/${profileHash("MD5", it)}" } ?: continue
            if (section == "proxy-providers" && name == SUBSCRIPTION_PROVIDER && path == profile.profileText("nodeCache")) continue
            provider.put("path", isolate(id, path, url, legacy))
            changed = true
        }
    }
    if (!changed) return null
    // profile.inspect omits these sections. The core keeps them from the original during the merge.
    for (key in listOf("proxies", "proxy-groups", "sub-rules", "rule")) overlay.remove(key)
    return overlay
}
