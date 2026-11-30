package dev.huecoder.md3agent.agents

import java.io.File

class SubAgents(private val filesDir: File) {
    fun all(): List<SubAgentSpec> = BUILTIN + files()

    fun find(id: String): SubAgentSpec? = all().firstOrNull { it.id == id }

    fun resolve(idOrName: String): SubAgentSpec? =
        all().firstOrNull { it.id == idOrName } ?: all().firstOrNull { it.name.lowercase() == idOrName.lowercase() }

    private fun files(): List<SubAgentSpec> =
        File(filesDir, DIRECTORY).listFiles { file -> file.isFile && file.extension == "md" }
            .orEmpty().mapNotNull(SubAgentFiles::parse).sortedBy { it.id }

    companion object {
        const val DIRECTORY = "agents"

        val BUILTIN = listOf(
            SubAgentSpec(
                id = "general",
                name = "General",
                description = "Universal sub-agent for any delegated job; sees every tool the main agent has",
                systemPrompt = "You are a capable general-purpose assistant working on the user's Android device. " +
                    "Complete the assigned task end to end, verify your work and return a clear, structured report.",
            ),
            SubAgentSpec(
                id = "researcher",
                name = "Researcher",
                description = "Web-only research: searches and reads pages, never touches the device",
                systemPrompt = "You are a web research sub-agent. Find, cross-check and summarize information for the task. " +
                    "Cite sources as URLs, separate facts from inference and keep the report dense.",
                allowTools = Regex("^(web_|read_web|fetch|search_|use_skill)"),
            ),
            SubAgentSpec(
                id = "device_operator",
                name = "Device Operator",
                description = "Drives the phone UI: reads the screen, taps and types inside apps",
                systemPrompt = "You are a device-operation sub-agent. You see the screen through tools and control the phone. " +
                    "Work step by step, verify each action against a fresh screenshot and report exactly what you did and what is on screen now.",
                allowTools = Regex("^(phone_|screen|device|apps_|clipboard|key_)"),
            ),
        )
    }
}
