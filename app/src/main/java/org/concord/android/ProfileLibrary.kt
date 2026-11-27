package org.concord.android

import org.json.JSONArray
import org.json.JSONObject

internal class ProfileLibrary(state: JSONObject?, updatedAt: (JSONObject) -> Long) {
    private val records = if (state?.has("profiles") == true) {
        state.getJSONObject("profiles")
    } else JSONObject().apply { state?.let { put(it.getString("id"), it) } }
    val activeId = if (state?.has("profiles") == true) state.profileText("active")?.ifEmpty { null }
        else state?.profileText("id")
    val active: JSONObject? get() = activeId?.let(records::getJSONObject)
    val order: List<String>

    init {
        if ((records.length() != 0 && activeId == null) || (activeId != null && !records.has(activeId))) {
            throw ProfileRecoveryException("无法读取当前配置记录")
        }
        val ids = records.keys().asSequence().toList()
        for (id in ids) {
            val record = records.getJSONObject(id)
            if (record.profileText("id") != id) throw ProfileRecoveryException("配置记录 ID 无效")
            if (!record.has("updatedAt")) record.put("updatedAt", updatedAt(record))
            if (id == activeId && state?.has("profileOrder") != true) record.put("legacyResources", true)
        }
        val stored = state?.optJSONArray("profileOrder").strings().orEmpty()
        order = (stored.filter(records::has) + ids).distinct()
    }

    fun find(id: String): JSONObject? = records.optJSONObject(id)

    fun byRequest(requestId: String): JSONObject? = order.asSequence().map(records::getJSONObject)
        .firstOrNull { it.profileText("addRequestId") == requestId }

    fun includesFile(name: String): Boolean = order.any { id -> records.getJSONObject(id).references(name) }

    fun upsert(profile: JSONObject, activate: Boolean, remove: String? = null): JSONObject {
        val id = profile.getString("id")
        val newOrder = if (records.has(id)) order else order + id
        val updated = records.copyProfileJson().put(id, profile)
        remove?.let(updated::remove)
        return state(updated, if (activate) id else activeId, newOrder.filterNot { it == remove })
    }

    fun delete(id: String): JSONObject = state(records.copyProfileJson().apply { remove(id) },
        activeId?.takeUnless { it == id }, order - id)

    fun reorder(ids: JSONArray?, expected: JSONArray?): JSONObject {
        val requested = orderIds(ids)
        val previous = if (expected == null) order else orderIds(expected)
        val sharedBefore = previous.filter(records::has)
        if (requested.any { it !in previous && !records.has(it) } || !requested.containsAll(sharedBefore)) {
            throw ProfileException("配置列表已变化，请重新排序")
        }
        val retained = requested.filter(records::has)
        val next = retained + order.filterNot(retained::contains)
        if (next != order && sharedBefore != order.filter(previous::contains)) {
            throw ProfileException("配置顺序已更新，请重新排序")
        }
        return state(records, activeId, next)
    }

    private fun orderIds(value: JSONArray?): List<String> {
        val ids = value.strings() ?: throw ProfileException("配置顺序无效")
        if (ids.any(String::isBlank) || ids.toSet().size != ids.size) throw ProfileException("配置顺序无效")
        return ids
    }

    fun snapshot(displayName: (String) -> String): JSONArray = JSONArray(order.map { id ->
        val profile = records.getJSONObject(id)
        JSONObject().put("id", id).put("name", displayName(profile.optString("name")))
            .put("source", source(profile)).put("updatedAt", profile.optLong("updatedAt"))
            .put("hasSubscription", profile.has("url")).put("active", id == activeId)
    })

    private fun state(records: JSONObject, active: String?, order: List<String>): JSONObject = JSONObject()
        .put("active", active ?: JSONObject.NULL).put("profiles", records).put("profileOrder", JSONArray(order))

    companion object {
        private fun JSONObject.references(file: String): Boolean =
            profileText("revision") == file || profileText("documentRevision") == file ||
                optJSONObject("lastGood")?.references(file) == true

        fun source(profile: JSONObject): String = when {
            !profile.has("url") -> "file"
            profile.optBoolean("localVersion") -> "localReplacement"
            else -> "subscription"
        }

        private fun JSONArray?.strings(): List<String>? {
            if (this == null) return null
            return (0 until length()).map { opt(it) as? String ?: return null }
        }
    }
}
