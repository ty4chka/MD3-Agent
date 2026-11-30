package dev.huecoder.md3agent.plugins

import dev.huecoder.md3agent.data.settings.HeaderEntry
import dev.huecoder.md3agent.data.settings.ToolPermission
import kotlinx.serialization.Serializable

@Serializable
data class PluginManifest(
    val id: String,
    val name: String,
    val version: String = "1.0",
    val description: String = "",
    val enabled: Boolean = true,
    val tools: List<PluginToolSpec> = emptyList(),
    val hooks: String? = null,
    val settings: Map<String, PluginSettingSpec> = emptyMap(),
) {
    init {
        require(id.isNotBlank()) { "plugin id is required" }
        val names = tools.map { it.name }
        require(names.size == names.toSet().size) { "plugin \"$id\" declares duplicate tool names" }
    }
}

@Serializable
data class PluginToolSpec(
    val name: String,
    val description: String = "",
    val defaultPermission: ToolPermission = ToolPermission.ASK,
    val timeoutMs: Long = 30_000,
    val url: String,
    val method: String = "GET",
    val headers: List<HeaderEntry> = emptyList(),
    val body: String = "",
    val params: Map<String, PluginParam> = emptyMap(),
    val resultPath: String = "",
    val maxChars: Int = 8_000,
)

@Serializable
data class PluginParam(
    val type: String = "string",
    val description: String = "",
    val required: Boolean = false,
)

@Serializable
data class PluginSettingSpec(
    val title: String,
    val secret: Boolean = false,
    val default: String = "",
)
