package org.concord.android

import org.json.JSONArray
import org.json.JSONObject
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.nodes.MappingNode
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

internal class ProfileProviderRewrite(source: String) {
    // profile.preview emits top-level keys on their own lines, with expanded aliases and merge keys.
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

    fun rewrite(config: JSONObject, conflicts: Set<String>, patch: ProfilePatch): ProfileProviderNames {
        val providers = config.getJSONObject("proxy-providers")
        val names = providers.keys().asSequence().toList()
        val reserved = names.toMutableSet()
        config.getJSONObject("rule-providers").keys().forEachRemaining(reserved::add)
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
        for ((name, alias) in aliases) {
            patch.replace(providers.get(name), "proxy-providers", alias)
            patch.delete("proxy-providers", name)
        }
        val ordered = names.sortedWith(coreOrder).map { aliases[it] ?: it }
        val useAll = ordered.takeUnless { it == it.sortedWith(coreOrder) }?.let { JSONArray(it) }
        for ((index, group) in groups.withIndex()) {
            fun key(name: String) = (group.field(name)?.keyNode as? ScalarNode)?.value ?: name
            fun set(name: String, value: Any) = patch.replace(value, "proxy-groups", index.toString(), key(name))
            val all = group.field("include-all").isTrue()
            val allProviders = group.field("include-all-providers")
            val use = group.field("use")?.valueNode
            if (useAll != null && (all || allProviders.isTrue())) {
                set("use", useAll)
                if (all) {
                    set("include-all", false)
                    set("include-all-proxies", true)
                }
                if (allProviders != null) set("include-all-providers", false)
            } else if (use is SequenceNode) {
                for ((itemIndex, item) in use.value.withIndex()) {
                    val name = (item as? ScalarNode)?.providerName() ?: continue
                    val alias = aliases[name] ?: continue
                    patch.replace(alias, "proxy-groups", index.toString(), key("use"), itemIndex.toString())
                }
            } else if (use is ScalarNode) {
                aliases[use.providerName()]?.let { set("use", it) }
            }
            val positions = group.field("use-position")?.valueNode as? MappingNode ?: continue
            for (position in positions.value) {
                val name = (position.keyNode as ScalarNode).value
                val alias = aliases[name] ?: continue
                val value = (position.valueNode as ScalarNode).value
                patch.replace(value.toIntOrNull() ?: value, "proxy-groups", index.toString(), key("use-position"), alias)
                patch.delete("proxy-groups", index.toString(), key("use-position"), name)
            }
        }
        return ProfileProviderNames(aliases)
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

    companion object {
        private val coreOrder = compareBy<String> { String(it.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1) }
    }
}
