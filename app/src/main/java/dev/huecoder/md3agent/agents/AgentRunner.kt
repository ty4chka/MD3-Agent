package dev.huecoder.md3agent.agents

import android.util.Log
import dev.huecoder.md3agent.data.settings.AppSettings
import dev.huecoder.md3agent.data.settings.ProviderProfile
import dev.huecoder.md3agent.data.settings.SettingsRepository
import dev.huecoder.md3agent.data.settings.ToolPermission
import dev.huecoder.md3agent.llm.ChatCompletionClient
import dev.huecoder.md3agent.llm.ChatTurn
import dev.huecoder.md3agent.llm.CompletionEvent
import dev.huecoder.md3agent.llm.CompletionOptions
import dev.huecoder.md3agent.llm.ToolCall
import dev.huecoder.md3agent.llm.ToolCallAccumulator
import dev.huecoder.md3agent.llm.TokenUsage
import dev.huecoder.md3agent.llm.models.ReasoningEffort
import dev.huecoder.md3agent.tools.ToolContext
import dev.huecoder.md3agent.tools.ToolOutcome
import dev.huecoder.md3agent.tools.ToolRegistry
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Nesting level of the running sub-agent; lets the task tool compute the depth of nested launches. */
class SubAgentDepth(val depth: Int) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SubAgentDepth>
}

class AgentRunner(
    private val completions: ChatCompletionClient,
    private val subAgents: SubAgents,
    private val board: TaskBoard,
    private val settings: SettingsRepository,
) {
    @Volatile
    var registry: ToolRegistry? = null

    suspend fun run(
        spec: SubAgentSpec,
        task: String,
        parentChatId: String,
        parentContext: ToolContext?,
        depth: Int,
        taskId: String? = null,
    ): TaskResult = withContext(SubAgentDepth(depth)) {
        runLoop(spec, task, parentChatId, parentContext, depth, taskId)
    }

    private suspend fun runLoop(
        spec: SubAgentSpec,
        task: String,
        parentChatId: String,
        parentContext: ToolContext?,
        depth: Int,
        taskId: String?,
    ): TaskResult {
        val tools = registry ?: return TaskResult("", error = "Orchestrator is not wired to a tool registry")
        if (depth > MAX_DEPTH) return TaskResult("", error = "Sub-agent nesting is deeper than $MAX_DEPTH levels")
        val current = settings.current()
        val model = resolveModel(spec, current)
            ?: return TaskResult("", error = "No model for sub-agent \"${spec.id}\"; add a provider or set model: provider/model in its definition")
        val subSettings = spec.settings(current.tools)
        val context = parentContext?.copy(chatId = parentChatId) ?: ToolContext(parentChatId)

        val turns = mutableListOf(
            ChatTurn(ChatTurn.Role.SYSTEM, systemPrompt(spec, tools, subSettings, depth)),
            ChatTurn(ChatTurn.Role.USER, task),
        )
        var usage: TokenUsage? = null
        var rounds = 0
        while (rounds < spec.maxRounds) {
            rounds++
            taskId?.let { board.touch(it, "round $rounds/${spec.maxRounds}") }
            val accumulator = ToolCallAccumulator()
            val content = StringBuilder()
            completions.stream(
                model.provider, model.modelId, turns, specs(spec, tools, subSettings),
                CompletionOptions(reasoningEffort = model.reasoningEffort),
            ).collect { event ->
                when (event) {
                    is CompletionEvent.ContentDelta -> content.append(event.text)
                    is CompletionEvent.ToolCallDelta -> accumulator.add(event)
                    is CompletionEvent.Usage -> usage = usage?.plus(event.usage) ?: event.usage
                    else -> Unit
                }
            }
            val calls = accumulator.calls()
            if (calls.isEmpty()) return TaskResult(content.toString().ifBlank { NO_REPORT }, rounds, usage)
            turns += ChatTurn(ChatTurn.Role.ASSISTANT, content.toString(), toolCalls = calls)
            for (call in calls) {
                val outcome = executeGated(spec, call, tools, subSettings, context)
                turns += ChatTurn(ChatTurn.Role.TOOL, outcome.content, toolCallId = call.id)
            }
        }
        turns += ChatTurn(ChatTurn.Role.USER, LIMIT_NOTE)
        val summary = StringBuilder()
        completions.stream(
            model.provider, model.modelId, turns, emptyList(),
            CompletionOptions(reasoningEffort = model.reasoningEffort),
        ).collect { event -> if (event is CompletionEvent.ContentDelta) summary.append(event.text) }
        return TaskResult(summary.toString().ifBlank { NO_REPORT }, rounds, usage)
    }

    private suspend fun executeGated(
        spec: SubAgentSpec,
        call: ToolCall,
        tools: ToolRegistry,
        subSettings: dev.huecoder.md3agent.data.settings.ToolSettings,
        context: ToolContext,
    ): ToolOutcome {
        gateFor(spec, call.name, tools, subSettings)?.let { return ToolOutcome.error(it) }
        return tools.run(call, subSettings, context)
    }

    private fun gateFor(
        spec: SubAgentSpec,
        name: String,
        tools: ToolRegistry,
        subSettings: dev.huecoder.md3agent.data.settings.ToolSettings,
    ): String? {
        if (spec.denyTools?.matches(name) == true) return "Tool \"$name\" is denied for this sub-agent by its definition."
        if (spec.allowTools != null && !spec.allowTools.matches(name)) return "Tool \"$name\" is not in this sub-agent's allow list."
        return when (tools.permission(name, subSettings)) {
            ToolPermission.OFF -> "Tool \"$name\" is off for this sub-agent. Available: ${availableTools(spec, tools, subSettings)}."
            ToolPermission.ASK ->
                if (spec.allowAsk) null
                else "Tool \"$name\" needs user approval and is unavailable inside a sub-agent. Report what is missing instead; the main agent can run it."
            ToolPermission.AUTO -> null
        }
    }

    private fun specs(
        spec: SubAgentSpec,
        tools: ToolRegistry,
        subSettings: dev.huecoder.md3agent.data.settings.ToolSettings,
    ) = tools.specs(subSettings).filter { gateFor(spec, it.name, tools, subSettings) == null }

    private fun availableTools(
        spec: SubAgentSpec,
        tools: ToolRegistry,
        subSettings: dev.huecoder.md3agent.data.settings.ToolSettings,
    ) = specs(spec, tools, subSettings).joinToString { it.name }.ifEmpty { "none" }

    private fun systemPrompt(spec: SubAgentSpec, tools: ToolRegistry, subSettings: dev.huecoder.md3agent.data.settings.ToolSettings, depth: Int): String =
        buildString {
            append(spec.systemPrompt.trim())
            append("\n\nYou are the sub-agent \"${spec.name}\" (id \"${spec.id}\"), launched by the main assistant. ")
            append("Your report goes to the main agent, not to the user: be complete, factual and self-contained; no greetings, no questions back. ")
            append("Finish with a final text report; if the task is impossible, say exactly why. ")
            append("You have at most ${spec.maxRounds} tool rounds.")
            if (spec.allowNested) append(" You may launch your own sub-agents with the task tool (nesting level $depth).")
            append("\n\nToday is ${dateNow()}.")
            tools.promptNotes(subSettings).takeIf { it.isNotEmpty() }?.let { notes ->
                append("\n\nEnvironment notes:\n")
                notes.forEach { append("- ").append(it).append('\n') }
            }
            if (spec.allowNested) {
                val siblings = subAgents.all().filter { it.id != spec.id }
                if (siblings.isNotEmpty()) append("\nSub-agents you can launch: ").append(siblings.joinToString("; ") { "${it.id} — ${it.description}" }).append(".\n")
            }
        }.take(MAX_PROMPT_CHARS)

    private fun resolveModel(spec: SubAgentSpec, current: AppSettings): SubModel? {
        spec.model?.takeIf { '/' in it }?.let { override ->
            val providerId = override.substringBefore('/')
            val modelId = override.substringAfter('/')
            current.provider(providerId)?.let { return SubModel(it, modelId, null) }
            Log.w(TAG, "sub-agent ${spec.id}: provider \"$providerId\" not found, falling back to the active model")
        }
        val selection = current.activeSelection ?: return null
        val provider = current.provider(selection.providerId) ?: return null
        return SubModel(provider, selection.modelId, selection.reasoningEffort)
    }

    private fun dateNow(): String {
        val format = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.US)
        return format.format(Date()) + " (" + TimeZone.getDefault().id + ")"
    }

    private data class SubModel(val provider: ProviderProfile, val modelId: String, val reasoningEffort: ReasoningEffort?)

    private companion object {
        const val TAG = "AgentRunner"
        const val MAX_DEPTH = 3
        const val MAX_PROMPT_CHARS = 16_000
        const val NO_REPORT = "The sub-agent finished without a report."
        const val LIMIT_NOTE = "You reached the tool-round limit. Write your final report now from what you have."
    }
}
