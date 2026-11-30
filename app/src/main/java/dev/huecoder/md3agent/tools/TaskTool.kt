package dev.huecoder.md3agent.tools

import dev.huecoder.md3agent.agents.AgentRunner
import dev.huecoder.md3agent.agents.SubAgentDepth
import dev.huecoder.md3agent.agents.SubAgents
import dev.huecoder.md3agent.agents.TaskBoard
import dev.huecoder.md3agent.data.settings.ToolSettings
import dev.huecoder.md3agent.llm.ToolSpec
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.coroutineContext

class TaskTool(
    private val runner: AgentRunner,
    private val board: TaskBoard,
    private val subAgents: SubAgents,
) : ContextualTool {
    override val spec = ToolSpec(
        name = NAME,
        description = "Launches a named sub-agent for a self-contained job and returns its final report. " +
            "Delegate research, long multi-step work or anything you would rather keep out of this conversation. " +
            "mode \"sync\" blocks until the report is ready; mode \"background\" returns immediately and the report " +
            "arrives in this chat when the sub-agent finishes (track it with $TASK_STATUS_NAME).",
        parameters = objectSchema(required = listOf("agent", "task")) {
            stringProperty("agent", "Sub-agent id exactly as listed in the system prompt")
            stringProperty("task", "Full self-contained brief: goal, constraints, expected report format")
            stringProperty("mode", "\"sync\" (default) or \"background\"")
            stringProperty("description", "Short label for background tasks, shown by task_status")
        },
    )

    override val timeoutMs = SYNC_TIMEOUT_MS

    override fun promptNote(settings: ToolSettings): String? =
        subAgents.all().takeIf { it.isNotEmpty() }
            ?.joinToString(prefix = "Sub-agents you can delegate to with the task tool: ", separator = "; ") { "${it.id} — ${it.description}" }

    override suspend fun execute(arguments: JsonObject, settings: ToolSettings, context: ToolContext): ToolOutcome {
        val agentId = arguments.requireString("agent")
        val task = arguments.requireString("task")
        val spec = subAgents.resolve(agentId) ?: return ToolOutcome.error(
            "No sub-agent named \"$agentId\". Available: ${subAgents.all().joinToString { it.id }}.",
        )
        val depth = (coroutineContext[SubAgentDepth]?.depth ?: 0) + 1
        return when (arguments.optionalString("mode") ?: MODE_SYNC) {
            MODE_SYNC -> {
                val result = runner.run(spec, task, context.chatId, context, depth = depth)
                result.error?.let { return ToolOutcome.error("Sub-agent \"${spec.id}\" failed: $it") }
                ToolOutcome(reportOf(spec, result))
            }
            MODE_BACKGROUND -> {
                val id = board.launch(runner, spec, task, arguments.optionalString("description").orEmpty(), context.chatId, context, depth)
                ToolOutcome("Started background task $id with sub-agent \"${spec.id}\". " +
                    "Its report will arrive in this chat when finished; check progress with $TASK_STATUS_NAME.")
            }
            else -> ToolOutcome.error("Unknown mode; use \"$MODE_SYNC\" or \"$MODE_BACKGROUND\".")
        }
    }

    private fun reportOf(spec: dev.huecoder.md3agent.agents.SubAgentSpec, result: dev.huecoder.md3agent.agents.TaskResult): String =
        buildString {
            append(result.report.take(MAX_REPORT_CHARS))
            append("\n\n[sub-agent ${spec.id} · ${result.rounds} rounds")
            result.usage?.let { append(" · ${it.promptTokens + it.completionTokens} tokens") }
            append("]")
        }

    companion object {
        const val NAME = "task"
        const val MODE_SYNC = "sync"
        const val MODE_BACKGROUND = "background"
        const val TASK_STATUS_NAME = TaskStatusTool.NAME
        private const val SYNC_TIMEOUT_MS = 300_000L
        private const val MAX_REPORT_CHARS = 30_000
    }
}
