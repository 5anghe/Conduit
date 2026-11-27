package org.concord.android

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject

internal data class AppScope(val mode: String, val packages: List<String>) {
    fun json(): JSONObject = JSONObject().put("scope", mode).put("packages", JSONArray(packages))

    fun putInto(tun: JSONObject) {
        tun.remove("include-package")
        tun.remove("exclude-package")
        when (mode) {
            "allow" -> tun.put("include-package", JSONArray(packages))
            "deny" -> tun.put("exclude-package", JSONArray(packages))
        }
    }

    fun document(): String {
        val key = when (mode) {
            "allow" -> "include-package"
            "deny" -> "exclude-package"
            else -> return "tun: {}\n"
        }
        if (packages.isEmpty()) return "tun:\n  $key: []\n"
        return buildString {
            appendLine("tun:")
            appendLine("  $key:")
            for (name in packages) appendLine("    - ${JSONObject.quote(name)}")
        }
    }
}

internal class ScopeStore(private val context: Context) {
    fun fromArgs(args: JSONObject): AppScope {
        val mode = args.profileText("scope")
        if (mode !in setOf("all", "allow", "deny")) throw ProfileException("请选择有效的分应用范围")
        if (mode != "all" && args.optJSONArray("packages") == null) throw ProfileException("分应用名单必须是包名列表")
        return AppScope(requireNotNull(mode), if (mode == "all") emptyList() else packages(args, "packages"))
    }

    fun fromTun(tun: JSONObject): AppScope {
        val allow = packages(tun, "include-package")
        val deny = packages(tun, "exclude-package")
        return scopeFromLists(!tun.isNull("include-package"), !tun.isNull("exclude-package"), allow, deny)
    }

    fun effective(scope: AppScope): AppScope {
        val installed = scope.packages.filter { isInstalled(context.packageManager, it) }
        if (scope.mode == "allow" && installed.isEmpty()) {
            throw ProfileException("白名单里没有已安装的应用，请调整分应用名单")
        }
        return if (scope.mode == "deny" && installed.isEmpty()) AppScope("all", emptyList())
        else AppScope(scope.mode, installed)
    }

    private fun packages(json: JSONObject, key: String): List<String> {
        if (json.isNull(key)) return emptyList()
        val array = json.optJSONArray(key) ?: throw ProfileException("分应用名单必须是包名列表")
        return (0 until array.length()).map { index ->
            val value = array.opt(index) as? String ?: throw ProfileException("分应用名单包含无效包名")
            if (value.isBlank() || value.any { it.isWhitespace() || it.isISOControl() }) {
                throw ProfileException("分应用名单包含无效包名")
            }
            value
        }.distinct().sorted()
    }

}

internal fun scopeFromLists(hasAllow: Boolean, hasDeny: Boolean, allow: List<String>, deny: List<String>): AppScope {
    if (allow.isNotEmpty() && deny.isNotEmpty()) throw ProfileException("分应用配置同时指定了白名单和黑名单")
    return when {
        deny.isNotEmpty() -> AppScope("deny", deny)
        hasAllow -> AppScope("allow", allow)
        hasDeny -> AppScope("deny", deny)
        else -> AppScope("all", emptyList())
    }
}

@Suppress("DEPRECATION") // The integer overload also works on older Android versions.
internal fun isInstalled(packageManager: PackageManager, packageName: String): Boolean = try {
    packageManager.getApplicationInfo(packageName, 0)
    true
} catch (_: PackageManager.NameNotFoundException) {
    false
}
