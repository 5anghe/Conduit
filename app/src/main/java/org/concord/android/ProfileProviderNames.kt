package org.concord.android

import org.json.JSONObject
import org.snakeyaml.engine.v2.common.FlowStyle
import org.snakeyaml.engine.v2.common.ScalarStyle
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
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

// Rewrite only the groups that reference providers. The original provider ordering matters
// for include-all, since the core enumerates providers in UTF-8 name order.
internal class ProfileProviderRewrite(private val root: MutableMap<String, Node>) {
    fun renameConflicts(config: JSONObject, conflicts: Set<String>): ProfileProviderNames {
        if (conflicts.isEmpty()) return ProfileProviderNames()
        val groups = (root["proxy-groups"] as? SequenceNode)?.value.orEmpty().map { it.fields() }
        val providers = config.getJSONObject("proxy-providers")
        val names = providers.keys().asSequence().toList()
        val reserved = names.toMutableSet()
        config.getJSONObject("rule-providers").keys().forEachRemaining(reserved::add)
        for (group in groups) {
            (group[group.key("name")] as? ScalarNode)?.providerName()?.let(reserved::add)
            group[group.key("use-position")]?.fields()?.keys?.let(reserved::addAll)
        }
        val aliases = conflicts.sorted().associateWith { name ->
            val prefix = "android-proxy-${profileHash("SHA-256", name)}"
            generateSequence(0) { it + 1 }.map { if (it == 0) prefix else "$prefix-$it" }.first(reserved::add)
        }
        val ordered = names.sortedWith(coreOrder).map { aliases[it] ?: it }
        val useAll = ordered.takeUnless { it == it.sortedWith(coreOrder) }
        for (group in groups) {
            val all = group.key("include-all")
            val allProviders = group.key("include-all-providers")
            val use = group.key("use")
            fun renamed(item: Node): Node = (item as? ScalarNode)?.providerName()?.let(aliases::get)?.let(::yamlString) ?: item
            if (useAll != null && (group[all].isTrue() || group[allProviders].isTrue())) {
                group[use] = SequenceNode(Tag.SEQ, useAll.map(::yamlString), FlowStyle.BLOCK)
                if (group[all].isTrue()) {
                    group[all] = ScalarNode(Tag.BOOL, "false", ScalarStyle.PLAIN)
                    group[group.key("include-all-proxies")] = ScalarNode(Tag.BOOL, "true", ScalarStyle.PLAIN)
                }
                if (allProviders in group) group[allProviders] = ScalarNode(Tag.BOOL, "false", ScalarStyle.PLAIN)
            } else when (val value = group[use]) {
                is SequenceNode -> group[use] = SequenceNode(Tag.SEQ, value.value.map(::renamed), value.flowStyle)
                is ScalarNode -> group[use] = renamed(value)
            }
            val positions = group.key("use-position")
            val values = group[positions] as? MappingNode ?: continue
            group[positions] = yamlMapping(values.fields().mapKeys { (key, _) -> aliases[key] ?: key })
        }
        if (groups.isNotEmpty()) root["proxy-groups"] = SequenceNode(Tag.SEQ, groups.map(::yamlMapping), FlowStyle.BLOCK)
        return ProfileProviderNames(aliases)
    }

    private fun Map<String, Node>.key(name: String) = keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: name

    private fun Node?.isTrue(): Boolean {
        val scalar = this as? ScalarNode ?: return false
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

    companion object {
        private val coreOrder = compareBy<String> { String(it.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1) }
    }
}
