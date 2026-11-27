package org.concord.android

import org.json.JSONArray
import org.json.JSONObject

internal object PanelControls {
    fun execute(core: CoreRpc, action: String, args: JSONObject): JSONObject {
        when (action) {
            "state" -> Unit
            "mode" -> {
                val mode = args.profileText("mode")
                require(mode in setOf("rule", "direct", "global"))
                core.call("config.patch", JSONObject().put("mode", mode))
            }
            "selection" -> {
                val group = args.profileText("group")
                val proxy = args.profileText("proxy")
                require(!group.isNullOrEmpty() && !proxy.isNullOrEmpty())
                val current = groups(core).firstOrNull { it.profileText("name") == group }
                require(current?.profileText("type") == "Selector" && proxy in names(current.optJSONArray("all")))
                core.call("proxy.select", JSONObject().put("group", group).put("proxy", proxy))
            }
            else -> error("Unknown panel action")
        }
        val mode = core.call("config.general").profileText("mode")
        return JSONObject().put("mode", mode).put("groups", JSONArray(groups(core).map { group ->
            JSONObject().put("name", group.profileText("name"))
                .put("current", group.profileText("now"))
                .put("members", JSONArray(names(group.optJSONArray("all"))))
                .put("selectable", group.profileText("type") == "Selector")
        }))
    }

    private fun groups(core: CoreRpc): List<JSONObject> {
        val catalog = core.call("proxy.groups")
        val entries = catalog.getJSONArray("groups")
        val visible = buildMap {
            for (index in 0 until entries.length()) {
                val group = entries.getJSONObject(index)
                if (!group.optBoolean("hidden")) put(group.getString("name"), group)
            }
        }
        return names(catalog.optJSONArray("order")).mapNotNull(visible::get)
    }

    private fun names(array: JSONArray?): List<String> =
        List(array?.length() ?: 0) { array?.opt(it) as? String }.filterNotNull()
}
