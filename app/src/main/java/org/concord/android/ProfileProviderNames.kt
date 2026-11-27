package org.concord.android

import org.json.JSONArray
import org.json.JSONObject
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.NodeTuple
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.SequenceNode
import org.snakeyaml.engine.v2.nodes.Tag
import java.math.BigDecimal
import java.util.Locale

internal class ProfileProviderNames(private val aliases: Map<String, String> = emptyMap()) {
    private val originals = aliases.entries.associate { (original, alias) -> alias to original }

    fun toCore(key: ResourceKey): ResourceKey = rename(key, aliases)
    fun fromCore(key: ResourceKey): ResourceKey? =
        if (key.kind == "proxy" && key.name in aliases) null else rename(key, originals)

    fun restoreText(text: String): String = originals.entries.fold(text) { value, (alias, original) ->
        value.replace(alias, original)
    }

    private fun rename(key: ResourceKey, names: Map<String, String>): ResourceKey =
        if (key.kind == "proxy") names[key.name]?.let { key.copy(name = it) } ?: key else key

    companion object {
        fun conflicts(config: JSONObject): Set<String> {
            val rules = config.optJSONObject("rule-providers") ?: return emptySet()
            val proxies = config.optJSONObject("proxy-providers") ?: return emptySet()
            return proxies.keys().asSequence().filter { name ->
                if (name.isEmpty() || !rules.has(name)) return@filter false
                val provider = proxies.optJSONObject(name) ?: return@filter false
                val type = provider.keys().asSequence().firstOrNull { it.lowercase(Locale.ROOT) == "type" }
                type?.let(provider::profileText) in setOf("http", "file")
            }.toSet()
        }
    }
}

internal class ProfileProviderRewrite(private val source: String) {
    // profile.build emits top-level keys on their own lines, with expanded aliases and merge keys.
    private val section = Regex("(?m)^proxy-groups:(?: |\\n|$)").find(source)?.range?.first
    private val end = section?.let { start ->
        val nextLine = source.indexOf('\n', start)
        if (nextLine < 0) null else Regex("(?m)^\\S").find(source, nextLine + 1)?.range?.first
    } ?: source.length
    private val text = section?.let { source.substring(it, end) }.orEmpty()
    private val groups: List<MappingNode> = if (section == null) emptyList() else {
        val root = Compose(LoadSettings.builder().setCodePointLimit(Int.MAX_VALUE).build())
            .composeString(text).get() as MappingNode
        val value = root.value.single().valueNode
        if (value is SequenceNode) value.value.map { it as MappingNode } else emptyList()
    }

    fun rewrite(overlay: JSONObject, conflicts: Set<String>): Pair<String, ProfileProviderNames> {
        val providers = overlay.getJSONObject("proxy-providers")
        val names = providers.keys().asSequence().toList()
        val reserved = names.toMutableSet()
        overlay.getJSONObject("rule-providers").keys().forEachRemaining(reserved::add)
        for (group in groups) {
            group.field("name")?.valueNode?.let { it as? ScalarNode }?.providerName()?.let(reserved::add)
            (group.field("use-position")?.valueNode as? MappingNode)?.value?.forEach {
                reserved.add((it.keyNode as ScalarNode).value)
            }
        }
        val aliases = conflicts.sorted().associateWith { name ->
            val prefix = "android-proxy-${profileHash("SHA-256", name)}"
            generateSequence(0) { it + 1 }.map { if (it == 0) prefix else "$prefix-$it" }.first(reserved::add)
        }
        overlay.put("proxy-providers", JSONObject().apply {
            for (name in names) put(aliases[name] ?: name, providers.get(name))
        })
        val start = section ?: return source to ProfileProviderNames(aliases)
        val ordered = names.sortedWith(coreOrder).map { aliases[it] ?: it }
        val useAll = ordered.takeUnless { it == it.sortedWith(coreOrder) }?.let { JSONArray(it).toString() }
        val edits = mutableListOf<Edit>()
        for (group in groups) {
            val all = group.field("include-all").isTrue()
            val allProviders = group.field("include-all-providers")
            val use = group.field("use")
            if (useAll != null && (all || allProviders.isTrue())) {
                val additions = mutableListOf<String>()
                edits.setField(use, "use", useAll, additions)
                if (all) {
                    edits.setField(group.field("include-all"), "include-all", "false", additions)
                    edits.setField(group.field("include-all-proxies"), "include-all-proxies", "true", additions)
                }
                if (allProviders != null) edits.setField(allProviders, "include-all-providers", "false", additions)
                if (additions.isNotEmpty()) {
                    val first = group.value.first().keyNode.startMark.get()
                    val indent = " ".repeat(first.column)
                    edits.add(Edit(first.index, first.index, additions.joinToString("\n$indent", postfix = "\n$indent")))
                }
            } else {
                val value = use?.valueNode
                val items = if (value is SequenceNode) value.value else listOfNotNull(value)
                for (item in items.filterIsInstance<ScalarNode>()) {
                    aliases[item.providerName()]?.let { edits.replace(item, it) }
                }
            }
            (group.field("use-position")?.valueNode as? MappingNode)?.value?.forEach { position ->
                val key = position.keyNode as ScalarNode
                aliases[key.value]?.let { edits.replace(key, it) }
            }
        }
        val updated = StringBuilder(source)
        var position = text.codePointCount(0, text.length)
        var offset = text.length
        for (edit in edits.sortedWith(compareByDescending<Edit> { it.start }.thenByDescending { it.end })) {
            offset = text.offsetByCodePoints(offset, edit.end - position)
            val left = text.offsetByCodePoints(offset, edit.start - edit.end)
            updated.replace(start + left, start + offset, edit.text)
            position = edit.start
            offset = left
        }
        return updated.toString() to ProfileProviderNames(aliases)
    }

    private fun MappingNode.field(name: String): NodeTuple? = value.firstOrNull {
        (it.keyNode as ScalarNode).value.lowercase(Locale.ROOT) == name
    }

    private fun NodeTuple?.isTrue(): Boolean {
        val scalar = this?.valueNode as? ScalarNode ?: return false
        if (scalar.tag == Tag.INT || scalar.tag == Tag.FLOAT) return scalar.value.toDoubleOrNull()?.let { it != 0.0 } == true
        return scalar.value.trim().lowercase(Locale.ROOT) in setOf("true", "t", "1", "yes", "y", "on")
    }

    private fun ScalarNode.providerName(): String? = when (tag) {
        Tag.NULL -> null
        Tag.FLOAT -> BigDecimal(value).let { number ->
            if (number.signum() == 0 && value.startsWith('-')) "-0" else number.stripTrailingZeros().toPlainString()
        }
        else -> value
    }

    private fun MutableList<Edit>.replace(node: Node, value: String) {
        add(Edit(node.startMark.get().index, node.endMark.get().index, value))
    }

    private fun MutableList<Edit>.setField(field: NodeTuple?, name: String, value: String, additions: MutableList<String>) {
        if (field == null) {
            additions.add("$name: $value")
        } else {
            val key = field.keyNode
            add(Edit(key.endMark.get().index, field.valueNode.contentEnd(), ": $value"))
        }
    }

    private fun Node.contentEnd(): Int = when (this) {
        is SequenceNode -> value.lastOrNull()?.contentEnd() ?: endMark.get().index
        is MappingNode -> value.lastOrNull()?.valueNode?.contentEnd() ?: endMark.get().index
        else -> endMark.get().index
    }

    private data class Edit(val start: Int, val end: Int, val text: String)

    companion object {
        private val coreOrder = compareBy<String> { String(it.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1) }
    }
}
