package dev.huecoder.md3agent.tools

import dev.huecoder.md3agent.agents.TaskBoard
import dev.huecoder.md3agent.data.settings.ToolSettings
import dev.huecoder.md3agent.llm.ToolSpec
import kotlinx.serialization.json.JsonObject

class TaskStatusTool(private val board: TaskBoard) : ContextualTool {
    override val spec = ToolSpec(
        name = NAME,
        description = "Shows background sub-agent tasks: status, progress and final reports. Can also cancel one.",
        parameters = objectSchema(required = emptyList()) {
            stringProperty("id", "Task id; omit to list all tasks")
            booleanProperty("cancel", "true to cancel the task with this id")
        },
    )

    override suspend fun execute(arguments: JsonObject, settings: ToolSettings, context: ToolContext): ToolOutcome {
        val id = arguments.optionalString("id")
        if (arguments.optionalBoolean("cancel") == true) {
            val target = id ?: return ToolOutcome.error("Parameter 'id' is required to cancel a task")
            val task = board.cancel(target) ?: return ToolOutcome.error("No task \"$target\"")
            return ToolOutcome("Cancelled \"${task.description}\" ($target).")
        }
        val tasks = if (id == null) board.tasks.value else listOf(board.get(id) ?: return ToolOutcome.error(
            "No task \"$id\". Known tasks: ${board.tasks.value.joinToString { it.id }.ifEmpty { "none" }}.",
        ))
        if (tasks.isEmpty()) return ToolOutcome("No background tasks yet.")
        return ToolOutcome(tasks.joinToString("\n\n") { task ->
            buildString {
                append("${task.id} · ${task.status} · agent \"${task.agentId}\" · \"${task.description}\"")
                task.summary.takeIf { it.isNotEmpty() }?.let { append(" · ").append(it) }
                task.report.takeIf { it.isNotEmpty() }?.let { append("\nreport: ").append(it.take(REPORT_PREVIEW)) }
                task.error?.let { append("\nerror: ").append(it) }
            }
        })
    }

    companion object {
        const val NAME = "task_status"
        private const val REPORT_PREVIEW = 4_000
    }
}
