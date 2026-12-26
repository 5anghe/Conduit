package org.concord.android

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
import org.snakeyaml.engine.v2.events.Event.ID
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.NodeTuple
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.Tag
import org.snakeyaml.engine.v2.schema.CoreSchema
import java.io.File
import java.io.OutputStream

internal class RuntimeProfile(val names: ProfileProviderNames, val write: (OutputStream) -> Unit)

// Copy mappings before changing them. A YAML alias can share the same node with another section.
internal fun Node.fields(): MutableMap<String, Node> = (this as MappingNode).value.associate {
    (it.keyNode as ScalarNode).value to it.valueNode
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

    fun runtime(file: File, config: JSONObject, paths: Map<ResourceKey, String>): RuntimeProfile {
        val conflicts = ProfileProviderNames.conflicts(config)
        if (paths.isEmpty() && conflicts.isEmpty() && hostKeys.none { config.optString(it).isNotEmpty() }) {
            return RuntimeProfile(ProfileProviderNames()) { output -> file.inputStream().use { it.copyTo(output) } }
        }
        try {
            // profile.inspect omits groups, rules and proxies. Keep the original YAML nodes for
            // those sections and resolve merge keys before overriding individual provider paths.
            val load = LoadSettings.builder().setSchema(CoreSchema()).setUseMarks(false)
                .setMaxAliasesForCollections(1024).setCodePointLimit(Int.MAX_VALUE).build()
            val root = file.inputStream().use { Compose(load).composeInputStream(it).get().fields() }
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
        var depth = 0
        for (event in Parse(settings).parseString(text)) {
            when (event.eventId) {
                ID.MappingStart, ID.SequenceStart -> {
                    if (++depth > MAX_DEPTH) throw ProfileException("配置的嵌套层级过深")
                }
                ID.MappingEnd, ID.SequenceEnd -> depth--
                else -> Unit
            }
        }
        return Load(settings).loadFromString(text) as? Map<*, *>
    }
}
