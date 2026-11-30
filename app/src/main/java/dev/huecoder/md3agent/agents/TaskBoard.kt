package dev.huecoder.md3agent.agents

import dev.huecoder.md3agent.llm.TokenUsage
import dev.huecoder.md3agent.tools.ToolContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class TaskBoard(private val scope: CoroutineScope) {
    enum class Status { RUNNING, DONE, FAILED, CANCELLED }

    data class Task(
        val id: String,
        val agentId: String,
        val agentName: String,
        val description: String,
        val prompt: String,
        val chatId: String,
        val background: Boolean,
        val status: Status = Status.RUNNING,
        val startedAt: Long = System.currentTimeMillis(),
        val finishedAt: Long? = null,
        val summary: String = "",
        val report: String = "",
        val error: String? = null,
        val rounds: Int = 0,
        val usage: TokenUsage? = null,
    ) {
        val reportText: String
            get() = when (status) {
                Status.DONE -> "Background task \"$description\" ($agentName) finished:\n\n$report"
                Status.FAILED -> "Background task \"$description\" ($agentName) failed: ${error ?: "unknown error"}"
                Status.CANCELLED -> "Background task \"$description\" ($agentName) was cancelled."
                Status.RUNNING -> "Background task \"$description\" ($agentName) is still running."
            }
    }

    private val _tasks = MutableStateFlow<List<Task>>(emptyList())
    val tasks: StateFlow<List<Task>> = _tasks.asStateFlow()

    private val _finished = MutableSharedFlow<Task>(extraBufferCapacity = 16)
    val finished: SharedFlow<Task> = _finished.asSharedFlow()

    private val jobs = ConcurrentHashMap<String, Job>()
    private val counter = AtomicLong()

    fun launch(
        runner: AgentRunner,
        spec: SubAgentSpec,
        prompt: String,
        description: String,
        chatId: String,
        context: ToolContext?,
        depth: Int = 1,
    ): String {
        val id = "task-${counter.incrementAndGet()}"
        val task = Task(id, spec.id, spec.name, description.ifBlank { prompt.take(120) }, prompt, chatId, background = true)
        _tasks.update { it + task }
        jobs[id] = scope.launch {
            val result = runCatching { runner.run(spec, prompt, chatId, context, depth = depth, taskId = id) }
                .getOrElse { TaskResult(report = "", error = it.message ?: it.javaClass.simpleName) }
            val wasCancelled = get(id)?.status == Status.CANCELLED
            if (!wasCancelled) {
                update(id) {
                    copy(
                        status = if (result.error == null) Status.DONE else Status.FAILED,
                        report = result.report,
                        error = result.error,
                        rounds = result.rounds,
                        usage = result.usage,
                        summary = result.summaryLine,
                        finishedAt = System.currentTimeMillis(),
                    )
                }?.let { _finished.tryEmit(it) }
            }
            jobs.remove(id)
        }
        return id
    }

    fun touch(id: String, summary: String) = update(id) { copy(summary = summary) }

    fun get(id: String): Task? = _tasks.value.firstOrNull { it.id == id }

    fun cancel(id: String): Task? {
        jobs.remove(id)?.cancel()
        return markCancelled(id)
    }

    private fun markCancelled(id: String): Task? = update(id) {
        copy(status = Status.CANCELLED, summary = "cancelled", finishedAt = System.currentTimeMillis())
    }

    private fun update(id: String, transform: Task.() -> Task): Task? {
        var updated: Task? = null
        _tasks.update { list -> list.map { if (it.id == id) transform(it).also { t -> updated = t } else it } }
        return updated
    }
}

data class TaskResult(
    val report: String,
    val rounds: Int = 0,
    val usage: TokenUsage? = null,
    val error: String? = null,
) {
    val summaryLine: String
        get() = error ?: "rounds=$rounds" + (usage?.let { ", tokens=${it.promptTokens + it.completionTokens}" } ?: "")
}
