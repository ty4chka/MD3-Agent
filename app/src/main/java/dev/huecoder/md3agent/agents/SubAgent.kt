package dev.huecoder.md3agent.agents

import dev.huecoder.md3agent.data.settings.ToolPermission
import dev.huecoder.md3agent.data.settings.ToolSettings
import dev.huecoder.md3agent.tools.TaskStatusTool
import dev.huecoder.md3agent.tools.TaskTool

enum class SubAgentSource { BUILTIN, FILE }

data class SubAgentSpec(
    val id: String,
    val name: String,
    val description: String,
    val systemPrompt: String,
    val model: String? = null,
    val toolPermissions: Map<String, ToolPermission> = emptyMap(),
    val allowTools: Regex? = null,
    val denyTools: Regex? = null,
    val allowAsk: Boolean = false,
    val allowNested: Boolean = false,
    val maxRounds: Int = DEFAULT_MAX_ROUNDS,
    val source: SubAgentSource = SubAgentSource.BUILTIN,
) {
    fun settings(base: ToolSettings): ToolSettings {
        val orchestration = mapOf(
            TaskTool.NAME to if (allowNested) ToolPermission.AUTO else ToolPermission.OFF,
            TaskStatusTool.NAME to if (allowNested) ToolPermission.AUTO else ToolPermission.OFF,
        )
        return base.copy(permissions = base.permissions + toolPermissions + orchestration)
    }

    companion object {
        const val DEFAULT_MAX_ROUNDS = 12
        const val MIN_ROUNDS = 2
        const val MAX_ROUNDS_LIMIT = 40
    }
}
