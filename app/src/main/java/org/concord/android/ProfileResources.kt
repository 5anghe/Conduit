package org.concord.android

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal data class ResourceKey(val kind: String, val name: String) {
    fun params(): JSONObject = JSONObject().put("type", if (kind == "geo") name else kind).apply {
        if (kind != "geo") put("name", name)
    }

    fun failure(): String = when (kind) {
        "proxy" -> "代理源更新失败"
        "rule" -> "规则源更新失败"
        else -> "$name 更新失败"
    }

    companion object {
        fun fromArgs(args: JSONObject): ResourceKey = fromRow(args)
            ?: throw ProfileException("请选择有效的更新资源")

        fun fromRow(row: JSONObject): ResourceKey? {
            val kind = row.profileText("kind") ?: return null
            val name = row.profileText("name")?.takeIf(String::isNotEmpty) ?: return null
            return when (kind) {
                "proxy", "rule" -> ResourceKey(kind, name)
                "geo" -> name.takeIf { it in ProfileResources.geoFiles }?.let { ResourceKey(kind, it) }
                else -> null
            }
        }

        fun fromEvent(event: JSONObject): ResourceKey? {
            if (event.optString("type") != "resourceUpdate") return null
            val name = event.profileText("name") ?: return null
            return when (event.optString("kind")) {
                "proxyProvider" -> ResourceKey("proxy", name)
                "ruleProvider" -> ResourceKey("rule", name)
                "geo" -> name.takeIf { it in ProfileResources.geoFiles }?.let { ResourceKey("geo", it) }
                else -> null
            }
        }
    }
}

internal class ProfileResources(private val storage: ProfileStorage) {
    private val home = storage.home
    private var configured: ProfileRevision? = null
    private var providerNames = ProfileProviderNames()
    private var live = emptyMap<ResourceKey, JSONObject>()
    private val phases = mutableMapOf<ResourceKey, JSONObject>()
    private var cachedProfile: ProfileRevision? = null
    private var cached: Status? = null
    private var cachedGeo: Status?
    private var legacy: Pair<ProfileRevision, JSONArray?>? = null

    init {
        storage.migrateResourceStatus()
        cachedGeo = storage.readResourceStatus(null)?.let(::Status)
    }

    fun readLegacy(profile: JSONObject) {
        val current = ProfileRevision.of(profile) ?: return
        if (profile.has("resources") || legacy?.first == current) return
        val declared = runCatching {
            val file = storage.original(current.revision)
            if (file.length() > ProfileYaml.MAX_CODE_POINTS) return@runCatching null
            val yaml = ProfileYaml.mapping(file.readText()) ?: return@runCatching null
            declared(legacyConfig(yaml))
        }.getOrNull()
        legacy = current to declared
    }

    fun configured(profile: JSONObject, names: ProfileProviderNames) {
        configured = ProfileRevision.of(profile)
        providerNames = names
    }

    fun clearConfiguration() {
        configured = null
        providerNames = ProfileProviderNames()
        live = emptyMap()
        phases.keys.removeAll { it.kind != "geo" }
    }

    fun toCore(key: ResourceKey): ResourceKey = providerNames.toCore(key)

    fun eventKey(event: JSONObject): ResourceKey? = ResourceKey.fromEvent(event)?.let(providerNames::fromCore)

    fun sync(profile: JSONObject, providers: JSONArray) {
        if (configured != ProfileRevision.of(profile)) return
        live = providers.resourceRows().mapNotNull { value ->
            val kind = value.profileText("type") ?: return@mapNotNull null
            val name = value.profileText("name") ?: return@mapNotNull null
            val key = providerNames.fromCore(ResourceKey(kind, name)) ?: return@mapNotNull null
            val type = value.optString("vehicleType").lowercase(Locale.ROOT)
            val row = row(key, type)
                .put("count", value.optLong("count"))
                .put("updatedAt", value.opt("updatedAt"))
                .put("behavior", value.profileText("behavior"))
                .setFormat(value.profileText("format"))
            key to row
        }.toMap()
    }

    fun resync() {
        phases.values.removeAll { it.optString("phase") == "updating" }
    }

    fun event(event: JSONObject): Boolean {
        val key = eventKey(event) ?: return false
        if (configured == null && key.kind != "geo") return false
        if (event.profileText("error") == "superseded") return phases.remove(key) != null
        when (val phase = event.optString("phase")) {
            "updating", "updated", "unchanged" -> phases[key] = JSONObject().put("phase", phase)
            "failed" -> fail(key, key.failure())
            else -> return false
        }
        return true
    }

    fun updating(key: ResourceKey) {
        phases[key] = JSONObject().put("phase", "updating")
    }

    fun completed(key: ResourceKey) {
        val phase = phases[key]?.profileText("phase")
        if (phase != "updated" && phase != "unchanged") phases[key] = JSONObject()
    }

    fun fail(key: ResourceKey, message: String) {
        phases[key] = JSONObject().put("phase", "failed").put("lastError", message)
    }

    fun snapshot(profile: JSONObject?): JSONArray = snapshot(profile, includeProgress = true)

    private fun snapshot(profile: JSONObject?, includeProgress: Boolean): JSONArray {
        val current = profile?.let(ProfileRevision::of)
        if (cachedProfile != current) {
            cachedProfile = current
            cached = current?.let { storage.readResourceStatus(it.id) }?.let(::Status)
        }
        if (profile == null || current == null) return JSONArray()
        val rows = declarations(profile, current).associateByTo(linkedMapOf(), ResourceKey::fromRow)
        val cachedRows = cached?.takeIf { current.revision == it.revision }?.rows.orEmpty()
        val liveRows = if (current == configured) live else emptyMap()
        rows.putAll(liveRows)
        val homeFiles = home.listFiles()?.filter(File::isFile)?.sortedBy(File::getName).orEmpty()
        for ((name, filenames) in geoFiles) {
            val key = ResourceKey("geo", name)
            rows[key] = row(key, "geo").apply {
                homeFiles.firstOrNull { file -> filenames.any { it.equals(file.name, ignoreCase = true) } }
                    ?.lastModified()?.takeIf { it > 0L }?.let { put("updatedAt", it) }
            }
        }
        return JSONArray().apply {
            for ((key, value) in rows) {
                if (key == null) continue
                val entry = value.copyProfileJson()
                val geo = key.kind == "geo"
                val previous = if (geo) cachedGeo?.rows?.get(key) else cachedRows[key]
                if (!geo && previous != null) {
                    if (key !in liveRows) {
                        previous.profileText("behavior")?.let { entry.put("behavior", it) }
                        previous.profileText("format")?.let { entry.setFormat(it) }
                    }
                    if (key !in liveRows || entry.optLong("updatedAt") < previous.optLong("updatedAt")) {
                        entry.put("count", previous.opt("count"))
                        entry.put("updatedAt", previous.opt("updatedAt"))
                    }
                }
                val phase = phases[key]?.takeIf {
                    (geo || current == configured) && (includeProgress || it.optString("phase") != "updating")
                }
                val status = phase ?: previous?.takeIf { it.optLong("updatedAt") >= entry.optLong("updatedAt") }
                entry.put("phase", status?.profileText("phase")).put("lastError", status?.profileText("lastError"))
                put(entry)
            }
        }
    }

    fun persist(profile: JSONObject?) {
        val current = profile?.let(ProfileRevision::of) ?: return
        val (geo, providers) = snapshot(profile, includeProgress = false).resourceRows()
            .partition { it.optString("kind") == "geo" }
        val state = JSONObject().put("revision", current.revision).put("resources", JSONArray(providers))
        cached = persistStatus(current.id, state, cached)
        cachedGeo = persistStatus(null, JSONObject().put("resources", JSONArray(geo)), cachedGeo)
    }

    private fun persistStatus(id: String?, state: JSONObject, previous: Status?): Status? {
        if (state.toString() == previous?.encoded) return previous
        return runCatching {
            storage.saveResourceStatus(id, state)
            Status(state)
        }.getOrDefault(previous)
    }

    private fun declarations(profile: JSONObject, current: ProfileRevision): List<JSONObject> {
        val known = profile.optJSONArray("resources") ?: legacy?.takeIf { it.first == current }?.second
        return known?.resourceRows() ?: profile.optJSONArray("providers").resourceRows().mapNotNull {
            val name = it.profileText("name") ?: return@mapNotNull null
            row(ResourceKey("proxy", name), it.optString("kind"))
        }
    }

    private class Status(state: JSONObject) {
        val encoded = state.toString()
        val revision = state.profileText("revision")
        val rows = state.optJSONArray("resources").resourceRows().mapNotNull { row ->
            ResourceKey.fromRow(row)?.let { it to row }
        }.toMap()
    }

    private data class ProfileRevision(val id: String, val revision: String) {
        companion object {
            fun of(profile: JSONObject): ProfileRevision? {
                val id = profile.profileText("id") ?: return null
                val revision = profile.profileText("revision") ?: return null
                return ProfileRevision(id, revision)
            }
        }
    }

    companion object {
        private val sections = listOf("proxy" to "proxy-providers", "rule" to "rule-providers")

        // Lookup order follows GeoStore::path in crates/rules/src/geo/mod.rs.
        val geoFiles = linkedMapOf(
            "MMDB" to listOf("Country.mmdb", "geoip.db", "geoip.metadb", "GEOIP.metadb"),
            "ASN" to listOf("ASN.mmdb"),
            "GEOSITE" to listOf("GeoSite.dat", "GEOSITE.dat")
        )

        fun declared(config: JSONObject): JSONArray = JSONArray().apply {
            for ((kind, section) in sections) {
                val definitions = config.optJSONObject(section) ?: continue
                for (name in definitions.keys().asSequence().sorted()) {
                    val definition = definitions.optJSONObject(name) ?: continue
                    put(row(ResourceKey(kind, name), definition.optString("type").lowercase(Locale.ROOT))
                        .put("behavior", definition.profileText("behavior")).setFormat(definition.profileText("format")))
                }
            }
        }

        private fun legacyConfig(yaml: Map<*, *>): JSONObject = JSONObject().apply {
            for ((_, section) in sections) {
                val source = yaml[section] as? Map<*, *> ?: continue
                val definitions = JSONObject()
                for ((name, value) in source) {
                    val provider = value as? Map<*, *> ?: continue
                    if (name is String) definitions.put(name, JSONObject()
                        .put("type", provider["type"] as? String)
                        .put("behavior", provider["behavior"] as? String)
                        .put("format", provider["format"] as? String))
                }
                put(section, definitions)
            }
        }

        private fun row(key: ResourceKey, type: String): JSONObject = JSONObject()
            .put("kind", key.kind).put("name", key.name).put("type", type)
            .put("canUpdate", type in setOf("http", "file", "geo"))
            .put("canSideLoad", type in setOf("http", "file"))

        private fun JSONObject.setFormat(value: String?): JSONObject {
            val format = value?.lowercase(Locale.ROOT)
            if (format == "mrs") put("canSideLoad", false)
            return put("format", format)
        }
    }
}

internal class ResourceEvents(rpc: CoreRpc) : Closeable {
    private val queue = LinkedBlockingQueue<JSONObject>()
    private val watch = rpc.watch("events.watch", JSONObject()) { event ->
        if (ResourceKey.fromEvent(event) != null || event.optBoolean("resync")) queue.add(event)
    }

    fun consume(state: ProfileResources, scheduledGeo: Set<ResourceKey>): Map<ResourceKey, String> {
        val pending = scheduledGeo.toMutableSet()
        val failed = linkedMapOf<ResourceKey, String>()
        // The core gives a geo download 90 seconds. Parsing and writing follow that download.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
        while (true) {
            val event = if (pending.isEmpty()) queue.poll() else {
                queue.poll((deadline - System.nanoTime()).coerceAtLeast(0L), TimeUnit.NANOSECONDS)
            } ?: break
            if (event.optBoolean("resync")) break
            val key = state.eventKey(event) ?: continue
            state.event(event)
            when (event.optString("phase")) {
                "updating" -> continue
                "failed" -> if (key in scheduledGeo) failed[key] = key.failure()
                else -> failed.remove(key)
            }
            pending.remove(key)
        }
        for (key in pending) failed[key] = "未收到 ${key.name} 的更新结果"
        return failed
    }

    override fun close() = watch.close()
}

internal class ResourcePages {
    private var version = SystemClock.elapsedRealtimeNanos()
    private var profileId: String? = null
    private var previous = "[]"
    private var rows = emptyList<String>()

    fun first(id: String?, resources: JSONArray): JSONObject {
        val contents = resources.toString()
        if (profileId != id || previous != contents) {
            profileId = id
            previous = contents
            version = maxOf(version + 1, SystemClock.elapsedRealtimeNanos())
            rows = resources.resourceRows().map { row ->
                val encoded = row.toString()
                if (encoded.length <= PAGE_CHARS) encoded else JSONObject()
                    .put("kind", row.optString("kind")).put("type", row.optString("type"))
                    .put("name", row.optString("name").take(256) + "…")
                    .put("lastError", "资源名称过长").put("nameTruncated", true)
                    .put("canUpdate", false).put("canSideLoad", false).toString()
            }
        }
        return page(version, 0)
    }

    fun page(requestedVersion: Long, offset: Int, requestedProfileId: String? = null): JSONObject {
        val result = JSONObject().put("resourceVersion", version).put("profileId", profileId)
        val entries = JSONArray()
        result.put("resources", entries)
        if (requestedVersion != version || offset !in 0..rows.size ||
            (requestedProfileId != null && requestedProfileId != profileId)) return result.put("stale", true)
        var next = offset
        var chars = 0
        while (next < rows.size) {
            val row = rows[next]
            if (next > offset && chars + row.length + 1 > PAGE_CHARS) break
            entries.put(JSONObject(row))
            chars += row.length + 1
            next++
        }
        if (next < rows.size) result.put("resourcesNextOffset", next)
        return result
    }

    companion object {
        // Messenger writes JSON as UTF-16. Each page uses at most 1/8 of the shared 1 MiB Binder buffer.
        private const val PAGE_CHARS = 64 * 1024 - 256
    }
}

internal fun JSONArray?.resourceRows(): List<JSONObject> = this?.let { rows ->
    (0 until rows.length()).mapNotNull(rows::optJSONObject)
}.orEmpty()
