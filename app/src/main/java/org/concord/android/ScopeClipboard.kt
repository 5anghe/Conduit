package org.concord.android

import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject

internal object ScopeClipboard {
    // A structured preview can contain package names twice. Leave room in the shared Binder buffer.
    private const val MAX_PACKAGE_BYTES = 64 * 1024
    private const val MAX_YAML_CODE_POINTS = 1024 * 1024
    private val packageName = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)*")

    fun preview(text: String, currentMode: String, packageManager: PackageManager): JSONObject {
        val (scope, explicitMode) = decode(text, currentMode)
        val (installed, uninstalled) = scope.packages.partition { isInstalled(packageManager, it) }
        return scope.json().put("installed", JSONArray(installed)).put("uninstalled", JSONArray(uninstalled))
            .put("canApply", scope.mode != "allow" || installed.isNotEmpty())
            .put("hasExplicitMode", explicitMode)
    }

    fun encode(mode: String, packages: List<String>, withMode: Boolean): String {
        val names = checkedPackages(packages)
        if (!withMode) return names.joinToString("\n")
        if (mode !in setOf("all", "allow", "deny")) throw ProfileException("请选择有效的分应用范围")
        return JSONObject().put("enable", mode != "all")
            .put("mode", if (mode == "allow") "acceptSelected" else "rejectSelected")
            .put("acceptList", JSONArray(if (mode == "allow") names else emptyList()))
            .put("rejectList", JSONArray(if (mode == "deny") names else emptyList())).toString(2)
    }

    internal fun decode(text: String, currentMode: String): Pair<AppScope, Boolean> {
        if (text.length > MAX_YAML_CODE_POINTS) throw ProfileException("剪贴板内容过长")
        val clean = text.removePrefix("\uFEFF").trim()
        if (clean.isEmpty()) throw ProfileException("剪贴板中没有分应用名单")
        val lines = clean.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        if (lines.all(packageName::matches)) {
            val mode = when (currentMode) {
                "allow", "deny" -> currentMode
                else -> "deny"
            }
            return AppScope(mode, checkedPackages(lines)) to false
        }
        val root = try {
            ProfileYaml.mapping(clean)
        } catch (error: ProfileException) {
            throw error
        } catch (_: Exception) {
            throw ProfileException("剪贴板中没有有效的分应用名单")
        } ?: throw ProfileException("剪贴板中没有有效的分应用名单")
        backup(root)?.let { return it to true }
        val tun = root["tun"] as? Map<*, *>
        val topLevel = root.hasScopeKeys()
        if (topLevel && tun?.hasScopeKeys() == true) throw ProfileException("分应用名单同时出现在顶层和 tun 中")
        val section = if (topLevel) root else tun ?: throw ProfileException("配置中没有分应用名单")
        val allow = section.packageList("include-package")
        val deny = section.packageList("exclude-package")
        val scope = scopeFromLists(section["include-package"] != null, section["exclude-package"] != null, allow, deny)
        return scope to true
    }

    private fun backup(root: Map<*, *>): AppScope? {
        val config = root["configMap"] as? Map<*, *>
        val vpn = (config ?: root)["vpnProps"] as? Map<*, *>
        val settings = ((vpn ?: config ?: root)["accessControlProps"] as? Map<*, *>) ?: root
        if (settings.keys.none { it == "acceptList" || it == "rejectList" || it == "enable" && settings.containsKey("mode") }) return null
        val enable = settings["enable"] as? Boolean ?: throw ProfileException("备份缺少有效的分应用开关")
        val mode = when (settings["mode"]) {
            "acceptSelected" -> "allow"
            "rejectSelected" -> "deny"
            else -> throw ProfileException("备份缺少有效的分应用模式")
        }
        val allow = settings.packageList("acceptList")
        val deny = settings.packageList("rejectList")
        return if (enable) AppScope(mode, if (mode == "allow") allow else deny) else AppScope("all", emptyList())
    }

    private fun Map<*, *>.hasScopeKeys(): Boolean = containsKey("include-package") || containsKey("exclude-package")

    private fun Map<*, *>.packageList(key: String): List<String> {
        val value = this[key] ?: return emptyList()
        val list = value as? List<*> ?: throw ProfileException("分应用名单必须是包名列表")
        return checkedPackages(list)
    }

    private fun checkedPackages(values: List<*>): List<String> {
        var size = 0L
        val names = sortedSetOf<String>()
        for (value in values) {
            val text = value as? String ?: throw ProfileException("分应用名单包含无效包名")
            if (!packageName.matches(text)) throw ProfileException("分应用名单包含无效包名")
            if (names.add(text)) size += text.length + 3L
            if (size > MAX_PACKAGE_BYTES) throw ProfileException("分应用名单过长")
        }
        return names.toList()
    }
}
