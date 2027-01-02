package org.concord.android

import org.json.JSONArray
import org.json.JSONObject
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.StreamDataWriter
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.api.lowlevel.Parse
import org.snakeyaml.engine.v2.common.FlowStyle
import org.snakeyaml.engine.v2.common.ScalarStyle
import org.snakeyaml.engine.v2.events.Event
import org.snakeyaml.engine.v2.events.Event.ID
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.NodeTuple
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.SequenceNode
import org.snakeyaml.engine.v2.nodes.Tag
import org.snakeyaml.engine.v2.schema.CoreSchema
import java.io.File
import java.io.OutputStream

internal class RuntimeProfile(val names: ProfileProviderNames, val write: (OutputStream) -> Unit)

// Copy mappings before changing them. A YAML alias can share the same node with another section.
internal fun Node.fields(): MutableMap<String, Node> = (this as MappingNode).value.associate {
    val key = it.keyNode as? ScalarNode ?: throw ProfileException("配置中包含无效的字段名")
    key.value to it.valueNode
}.toMutableMap()

internal fun yamlString(value: String) = ScalarNode(Tag.STR, value, ScalarStyle.DOUBLE_QUOTED)

internal fun yamlMapping(fields: Map<String, Node>) = MappingNode(Tag.MAP, fields.map { (key, value) ->
    NodeTuple(ScalarNode(Tag.STR, key, ScalarStyle.PLAIN), value)
}, FlowStyle.BLOCK)

internal object ProfileYaml {
    private const val MAX_DEPTH = 64
    const val MAX_CODE_POINTS = 3 * 1024 * 1024
    private val settings = LoadSettings.builder().setCodePointLimit(MAX_CODE_POINTS)
        .setMaxAliasesForCollections(16).setAllowDuplicateKeys(false).build()

    // Concord saves the whole file. Controller settings belong only in the host argument.
    private val hostKeys = setOf("external-controller", "secret", "external-controller-cors", "external-ui", "external-ui-name")

    private val profileSettings = LoadSettings.builder().setSchema(CoreSchema()).setUseMarks(false)
        .setMaxAliasesForCollections(1024).setCodePointLimit(Int.MAX_VALUE).build()
    private val providerKeys = setOf("type", "path", "url", "behavior", "format")

    private fun root(file: File): MutableMap<String, Node> {
        if (file.length() == 0L) throw ProfileException("文件没有配置内容")
        try {
            file.inputStream().use { checkDepth(Parse(profileSettings).parseInputStream(it)) }
            return file.inputStream().use { Compose(profileSettings).composeInputStream(it).get().fields() }
        } catch (error: ProfileException) {
            throw error
        } catch (error: MarkedYamlEngineException) {
            // The parser's full error can include credentials from the source line.
            val line = error.problemMark.orElse(null)?.line?.let { " · 第 ${it + 1} 行" }.orEmpty()
            throw ProfileException("无法解析配置文件$line")
        } catch (_: Exception) {
            throw ProfileException("无法解析配置文件")
        }
    }

    fun config(file: File): JSONObject = metadata(root(file))

    // A proxies-only document is provider data. Even an explicit mode: rule makes it a profile.
    fun subscription(file: File): JSONObject? {
        val fields = root(file)
        if (fields.size != 1 || "proxies" !in fields) return metadata(fields)
        val proxies = (fields["proxies"] as? SequenceNode)?.value
        if (proxies.isNullOrEmpty() || proxies.any { it !is MappingNode }) {
            throw ProfileException("文件中没有可用节点")
        }
        return null
    }

    // Read only Android's settings. Keep rules, groups and proxy definitions in the original file.
    private fun metadata(fields: Map<String, Node>): JSONObject = JSONObject().apply {
        for (key in hostKeys) {
            if (key == "external-controller-cors") continue
            val value = fields[key] ?: continue
            if (value !is ScalarNode) throw ProfileException("配置字段 $key 必须是文本")
            put(key, if (value.tag == Tag.NULL) "" else value.value)
        }
        for (key in listOf("mode", "include-package", "exclude-package")) {
            fields[key]?.let { put(key, it.setting()) }
        }
        put("tun", fields["tun"].settings())
        put("dns", fields["dns"].settings(setOf("enable", "listen")))
        put("profile", fields["profile"].settings(setOf("store-selected")))
        put("external-controller-cors", fields["external-controller-cors"]?.settings(setOf("allow-origins", "allow-private-network")))
        for (section in listOf("proxy-providers", "rule-providers")) {
            val definitions = fields[section] as? MappingNode ?: continue
            val providers = JSONObject()
            for ((name, provider) in definitions.fields()) providers.put(name, provider.settings(providerKeys))
            put(section, providers)
        }
    }

    private fun Node?.settings(keys: Set<String>? = null): JSONObject = JSONObject().apply {
        val mapping = this@settings as? MappingNode ?: return@apply
        for ((key, value) in mapping.fields()) {
            if (keys == null || key in keys) put(key, value.setting())
        }
    }

    private fun Node.setting(): Any = when (this) {
        is ScalarNode -> scalar()
        is SequenceNode -> JSONArray(value.map { (it as? ScalarNode)?.scalar() ?: JSONObject.NULL })
        else -> JSONObject()
    }

    private fun ScalarNode.scalar(): Any = when (tag) {
        Tag.NULL -> JSONObject.NULL
        Tag.BOOL -> value.toBoolean()
        else -> value
    }

    fun runtime(file: File, config: JSONObject, paths: Map<ResourceKey, String>): RuntimeProfile {
        val conflicts = ProfileProviderNames.conflicts(config)
        if (paths.isEmpty() && conflicts.isEmpty() && hostKeys.none(config::has)) {
            return RuntimeProfile(ProfileProviderNames()) { output -> file.inputStream().use { it.copyTo(output) } }
        }
        try {
            val root = root(file)
            hostKeys.forEach(root::remove)
            val names = ProfileProviderRewrite(root).renameConflicts(config, conflicts)
            val remaining = paths.toMutableMap()
            for (kind in listOf("proxy", "rule")) {
                val section = "$kind-providers"
                val providers = root[section]?.fields() ?: continue
                val updated = mutableMapOf<String, Node>()
                for ((name, provider) in providers) {
                    val key = ResourceKey(kind, name)
                    val path = remaining.remove(key)
                    updated[names.toCore(key).name] = if (path == null) provider else {
                        yamlMapping(provider.fields().apply { put("path", yamlString(path)) })
                    }
                }
                root[section] = yamlMapping(updated)
            }
            check(remaining.isEmpty())
            val document = yamlMapping(root)
            return RuntimeProfile(names) { output ->
                val writer = output.bufferedWriter()
                val dump = DumpSettings.builder().setSchema(CoreSchema()).setSplitLines(false).build()
                Dump(dump).dumpNode(document, object : StreamDataWriter {
                    override fun write(str: String) = writer.write(str)
                    override fun write(str: String, off: Int, len: Int) = writer.write(str, off, len)
                })
                writer.flush()
            }
        } catch (_: Exception) {
            throw ProfileException("无法准备运行配置")
        }
    }

    fun mapping(text: String): Map<*, *>? {
        checkDepth(Parse(settings).parseString(text))
        return Load(settings).loadFromString(text) as? Map<*, *>
    }

    private fun checkDepth(events: Iterable<Event>) {
        var depth = 0
        for (event in events) {
            when (event.eventId) {
                ID.MappingStart, ID.SequenceStart -> {
                    if (++depth > MAX_DEPTH) throw ProfileException("配置的嵌套层级过深")
                }
                ID.MappingEnd, ID.SequenceEnd -> depth--
                else -> Unit
            }
        }
    }
}
