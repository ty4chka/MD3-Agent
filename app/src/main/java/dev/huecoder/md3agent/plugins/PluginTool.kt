package dev.huecoder.md3agent.plugins

import dev.huecoder.md3agent.data.settings.ToolSettings
import dev.huecoder.md3agent.llm.ToolSpec
import dev.huecoder.md3agent.net.HttpClientProvider
import dev.huecoder.md3agent.tools.Tool
import dev.huecoder.md3agent.tools.ToolArgumentException
import dev.huecoder.md3agent.tools.ToolOutcome
import dev.huecoder.md3agent.tools.booleanProperty
import dev.huecoder.md3agent.tools.objectSchema
import dev.huecoder.md3agent.tools.optionalString
import dev.huecoder.md3agent.tools.stringProperty
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class PluginTool(
    private val plugin: PluginHost.LoadedPlugin,
    private val toolSpec: PluginToolSpec,
    private val httpClients: HttpClientProvider,
) : Tool {
    private val json = Json { ignoreUnknownKeys = true }

    override val spec = ToolSpec(
        name = toolSpec.name,
        description = toolSpec.description.ifBlank { "Tool \"${toolSpec.name}\" of the \"${plugin.manifest.name}\" plugin" },
        parameters = buildSchema(),
    )
    override val defaultPermission = toolSpec.defaultPermission
    override val timeoutMs = toolSpec.timeoutMs

    override suspend fun execute(arguments: JsonObject, settings: ToolSettings): ToolOutcome = withContext(Dispatchers.IO) {
        val missing = toolSpec.params.filter { it.value.required && arguments.optionalString(it.key) == null }.keys
        if (missing.isNotEmpty()) throw ToolArgumentException("Missing parameter(s): ${missing.joinToString()}")
        val url = substitute(toolSpec.url, arguments)
        val method = toolSpec.method.uppercase()
        val bodyText = substitute(toolSpec.body, arguments).takeIf { it.isNotBlank() && method != "GET" }
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val requestBody = bodyText?.toRequestBody(mediaType)
            ?: "".toRequestBody(mediaType).takeIf { method in BODY_METHODS }
        val builder = Request.Builder().url(url).method(method, requestBody)
        toolSpec.headers.filter { it.name.isNotBlank() }.forEach { builder.header(substitute(it.name, arguments), substitute(it.value, arguments)) }
        val response = httpClients.current().newCall(builder.build()).execute()
        response.use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) return@withContext ToolOutcome.error("HTTP ${resp.code}: ${text.take(ERROR_PREVIEW_CHARS)}")
            ToolOutcome(extract(text).take(toolSpec.maxChars.coerceAtLeast(200)))
        }
    }

    private fun extract(text: String): String {
        if (toolSpec.resultPath.isBlank()) return text
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() ?: return text
        var node = root
        for (segment in toolSpec.resultPath.split('.').map { it.trim() }.filter { it.isNotEmpty() }) {
            node = when (node) {
                is JsonObject -> node[segment] ?: return text
                is JsonArray -> node.getOrNull(segment.toIntOrNull() ?: return text) ?: return text
                else -> return text
            }
        }
        return when (node) {
            is JsonPrimitive -> node.contentOrNull ?: node.toString()
            else -> node.toString()
        }
    }

    private fun substitute(template: String, arguments: JsonObject): String =
        PLACEHOLDER.replace(template) { match ->
            val key = match.groupValues[1]
            arguments.optionalString(key)
                ?: plugin.settingValue(key)
                ?: match.value
        }

    private fun buildSchema() = objectSchema(required = toolSpec.params.filter { it.value.required }.keys.toList()) {
        toolSpec.params.forEach { (name, param) ->
            when (param.type.lowercase()) {
                "boolean" -> booleanProperty(name, param.description)
                "integer", "number" -> stringProperty(name, param.description.ifBlank { "integer value" })
                else -> stringProperty(name, param.description)
            }
        }
    }

    companion object {
        private val PLACEHOLDER = Regex("\\{([A-Za-z0-9_.]+)\\}")
        private const val ERROR_PREVIEW_CHARS = 300
        private val BODY_METHODS = setOf("POST", "PUT", "PATCH")
    }
}
