package org.concord.android

import org.json.JSONArray
import org.json.JSONObject

/** Owned by VpnRunner's worker. Only redacted display text and timestamps enter the journal. */
internal class ListenerDiagnostics(
    saved: String?,
    private val format: (JSONObject) -> String,
    private val save: (String) -> Boolean,
) {
    private data class Incident(val service: String, val endpoint: String?, val row: JSONObject)

    private val history = mutableListOf<JSONObject>()
    private val active = linkedMapOf<String, Incident>()
    private val endpoints = linkedMapOf<String, String>()
    private var engineState = ""
    private var saveFailed = false
    private var retryUsed = false
    var retrying = false
        private set
    var faults = JSONArray()
        private set

    init {
        val entries = runCatching { JSONArray(saved ?: "[]") }.getOrNull()
        if (entries != null) for (i in 0 until minOf(entries.length(), HISTORY_LIMIT)) {
            val row = entries.optJSONObject(i) ?: continue
            if (row.optLong("at") > 0 && !row.profileText("message").isNullOrBlank()) history.add(row)
        }
    }

    fun reset() {
        retrying = false
        retryUsed = false
        active.clear()
        endpoints.clear()
        faults = JSONArray()
        engineState = ""
    }

    fun configure(config: JSONObject, general: JSONObject) {
        endpoints.clear()
        val dns = config.optJSONObject("dns")
        if (dns != null && dns.optBoolean("enable")) {
            val address = dns.profileText("listen")?.trim().orEmpty()
            if (address.isNotEmpty()) endpoints["dns"] = address
        }
        for ((service, key) in PORTS) {
            val port = general.optInt(key)
            if (port in 1..65535) endpoints[service] = port.toString()
        }
    }

    fun update(status: JSONObject, now: Long = System.currentTimeMillis()) {
        val state = status.profileText("state") ?: return
        engineState = state
        faults = status.optJSONArray("faults") ?: JSONArray()
        val latest = linkedMapOf<String, Incident>()
        var changed = false
        for (i in 0 until faults.length()) {
            val fault = faults.optJSONObject(i) ?: continue
            val text = format(fault)
            if (text in latest) continue
            val service = fault.optString("service")
            val incident = active[text] ?: run {
                val row = JSONObject().put("at", now).put("message", text.take(MAX_DETAIL))
                history.add(0, row)
                if (history.size > HISTORY_LIMIT) history.removeAt(history.lastIndex)
                changed = true
                Incident(service, endpoints[service], row)
            }
            latest[text] = incident
        }
        // A stop, a different endpoint or a changed error is not evidence of recovery.
        for ((text, old) in active) {
            if (text in latest || old.endpoint == null || old.endpoint != endpoints[old.service]) continue
            if (state != "running" && !(old.service == "dns" && state == "configured")) continue
            if (latest.values.any { it.service == old.service }) continue
            val index = history.indexOf(old.row)
            if (index < 0) continue
            history[index] = JSONObject(old.row.toString()).put("recoveredAt", now)
            changed = true
        }
        active.clear()
        active.putAll(latest)
        if (changed) persist()
    }

    fun scheduleDnsRetry(): Boolean {
        if (retryUsed || !canRetryDns()) return false
        retryUsed = true
        retrying = true
        return true
    }

    fun finishRetryWait(): Boolean {
        val retry = retrying && canRetryDns()
        retrying = false
        return retry
    }

    private fun canRetryDns(): Boolean {
        if (engineState != "configured") return false
        val address = endpoints["dns"] ?: return false
        return (0 until faults.length()).any { i ->
            val fault = faults.optJSONObject(i) ?: return@any false
            fault.optString("service") == "dns" && fault.optString("address") == address &&
                when (fault.optString("reason")) {
                    "address_in_use", "address_not_available" -> true
                    else -> false
                }
        }
    }

    fun clearHistory() {
        history.clear()
        persist()
    }

    private fun persist() {
        saveFailed = !runCatching { save(JSONArray(history).toString()) }.getOrDefault(false)
    }

    fun snapshot(phase: String): JSONObject {
        val rows = JSONArray()
        for (service in listOf("dns") + PORTS.keys) {
            val endpoint = endpoints[service]
            val status = when {
                active.values.any { it.service == service } -> "failed"
                phase == "stopped" -> "stopped"
                phase == "starting" -> "starting"
                phase != "running" || engineState != "running" -> "unknown"
                endpoint == null -> "disabled"
                else -> "configured"
            }
            val row = JSONObject().put("service", service).put("status", status)
            if (endpoint != null) {
                // Do not send arbitrary profile text over Binder. Only the port is needed here.
                endpoint.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 }?.let { row.put("port", it) }
            }
            rows.put(row)
        }
        return JSONObject().put("services", rows).put("failures", JSONArray(active.keys))
            .put("retrying", retrying)
            .put("history", JSONArray(history)).put("saveFailed", saveFailed)
    }

    private companion object {
        // History travels with the small status snapshot, separately from paged provider data.
        const val HISTORY_LIMIT = 20
        const val MAX_DETAIL = 512
        val PORTS = mapOf("mixed" to "mixedPort", "http" to "port", "socks" to "socksPort")
    }
}
