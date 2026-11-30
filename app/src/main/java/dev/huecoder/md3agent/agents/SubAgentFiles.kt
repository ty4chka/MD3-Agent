package dev.huecoder.md3agent.agents

import dev.huecoder.md3agent.data.settings.ToolPermission
import java.io.File

object SubAgentFiles {
    private const val DELIMITER = "---"
    private val KEY_LINE = Regex("^([A-Za-z0-9_-]+):\\s*(.*)$")

    fun parse(file: File): SubAgentSpec? {
        val raw = runCatching { file.readText() }.getOrNull() ?: return null
        val lines = raw.removePrefix("\uFEFF").replace("\r\n", "\n").lines()
        if (lines.firstOrNull()?.trim() != DELIMITER) return null
        val closing = lines.drop(1).indexOfFirst { it.trim() == DELIMITER }
        if (closing < 0) return null
        val fields = fieldsOf(lines.subList(1, closing + 1))
        val id = file.nameWithoutExtension.trim()
        val description = fields["description"].orEmpty().trim()
        val body = lines.drop(closing + 2).joinToString("\n").trim()
        if (id.isEmpty() || description.isEmpty() || body.isEmpty()) return null
        return SubAgentSpec(
            id = id,
            name = fields["name"]?.trim()?.takeIf { it.isNotEmpty() } ?: id,
            description = description.take(300),
            systemPrompt = body,
            model = fields["model"]?.trim()?.takeIf { it.isNotEmpty() },
            toolPermissions = permissionsOf(fields),
            allowTools = regexOf(fields, "tools_allow"),
            denyTools = regexOf(fields, "tools_deny"),
            allowAsk = flag(fields, "allow_ask"),
            allowNested = flag(fields, "allow_nested"),
            maxRounds = fields["max_rounds"]?.trim()?.toIntOrNull()
                ?.coerceIn(SubAgentSpec.MIN_ROUNDS, SubAgentSpec.MAX_ROUNDS_LIMIT) ?: SubAgentSpec.DEFAULT_MAX_ROUNDS,
            source = SubAgentSource.FILE,
        )
    }

    private fun fieldsOf(lines: List<String>): Map<String, String> {
        val fields = mutableMapOf<String, String>()
        var index = 0
        while (index < lines.size) {
            val match = KEY_LINE.matchEntire(lines[index])
            index++
            if (match == null) continue
            val continuation = mutableListOf<String>()
            while (index < lines.size && (lines[index].isBlank() || lines[index].first().isWhitespace())) {
                continuation += lines[index].trim()
                index++
            }
            fields[match.groupValues[1]] = scalar(match.groupValues[2].trim(), continuation)
        }
        return fields
    }

    private fun scalar(inline: String, continuation: List<String>): String = when {
        inline.startsWith(">") || inline.isEmpty() -> continuation.filter(String::isNotEmpty).joinToString(" ")
        inline.startsWith("|") -> continuation.joinToString("\n").trim()
        else -> (listOf(unquoted(inline)) + continuation.filter(String::isNotEmpty)).joinToString(" ")
    }

    private fun unquoted(value: String): String {
        val quoted = value.length >= 2 && value.first() == value.last() && value.first() in QUOTES
        return if (quoted) value.substring(1, value.length - 1) else value
    }

    private fun permissionsOf(fields: Map<String, String>): Map<String, ToolPermission> = buildMap {
        putAll(listOf("tools_off", "tools_ask", "tools_auto").flatMap { key ->
            val permission = when (key) {
                "tools_off" -> ToolPermission.OFF
                "tools_ask" -> ToolPermission.ASK
                else -> ToolPermission.AUTO
            }
            fields[key].orEmpty().split(',').mapNotNull { it.trim().takeIf(String::isNotEmpty) }.map { it to permission }
        })
    }

    private fun regexOf(fields: Map<String, String>, key: String): Regex? =
        fields[key]?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { Regex(it) }.getOrNull() }

    private fun flag(fields: Map<String, String>, key: String): Boolean = fields[key]?.trim()?.lowercase() == "true"

    private val QUOTES = setOf('"', '\'')
}
