package org.concord.android

import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Parse
import org.snakeyaml.engine.v2.events.Event.ID

internal object ProfileYaml {
    private const val MAX_DEPTH = 64
    const val MAX_CODE_POINTS = 3 * 1024 * 1024
    private val settings = LoadSettings.builder().setCodePointLimit(MAX_CODE_POINTS)
        .setMaxAliasesForCollections(16).setAllowDuplicateKeys(false).build()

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
