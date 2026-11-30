package dev.huecoder.md3agent.plugins

import android.content.Context
import android.util.Log
import dev.huecoder.md3agent.net.HttpClientProvider
import dev.huecoder.md3agent.tools.Tool
import dev.huecoder.md3agent.tools.ToolSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

class PluginHost(private val appContext: Context, private val httpClients: HttpClientProvider) : ToolSource {
    class LoadedPlugin internal constructor(
        val manifest: PluginManifest,
        val dir: File,
        private val settings: Map<String, String>,
        private val hooksScript: String?,
    ) {
        internal fun settingValue(key: String): String? = settings[key] ?: manifest.settings[key]?.default

        internal val hookScript: String? get() = hooksScript
    }

    sealed interface ToolHookResult {
        data class Proceed(val input: JsonObject) : ToolHookResult
        data class Blocked(val reason: String) : ToolHookResult
    }

    private val json = Json { ignoreUnknownKeys = true }
    private var loaded: List<LoadedPlugin> = emptyList()

    init {
        reload()
    }

    @Synchronized
    fun reload() {
        loaded = File(appContext.filesDir, DIRECTORY).listFiles { file -> file.isDirectory }
            .orEmpty().mapNotNull(::load).filter { it.manifest.enabled }
        Log.i(TAG, "loaded ${loaded.size} plugin(s): ${loaded.joinToString { it.manifest.id }}")
    }

    fun all(): List<LoadedPlugin> = loaded

    private fun load(dir: File): LoadedPlugin? {
        val manifestFile = File(dir, MANIFEST_FILE)
        if (!manifestFile.isFile) return null
        val manifest = runCatching { json.decodeFromString(PluginManifest.serializer(), manifestFile.readText()) }
            .getOrElse { e ->
                Log.w(TAG, "plugin ${dir.name}: bad manifest: ${e.message}")
                return null
            }
        val settings = runCatching {
            val text = File(dir, SETTINGS_FILE).takeIf(File::isFile)?.readText().orEmpty()
            if (text.isBlank()) emptyMap() else json.parseToJsonElement(text).jsonObject
                .mapValues { (_, value) -> (value as? JsonPrimitive)?.contentOrNull.orEmpty() }
        }.getOrElse { emptyMap() }
        val hooksScript = manifest.hooks?.takeIf { it.isNotBlank() }
            ?.let { name -> File(dir, name).takeIf(File::isFile)?.readText() }
        return LoadedPlugin(manifest, dir, settings, hooksScript)
    }

    override fun tools(): List<Tool> = loaded.flatMap { plugin -> plugin.manifest.tools.map { PluginTool(plugin, it, httpClients) } }

    override suspend fun awaitReady() = Unit

    fun beforeToolCall(tool: String, input: JsonObject): ToolHookResult {
        forHook(HOOK_BEFORE, hookInput(tool, input)) { raw ->
            (raw["block"] as? JsonPrimitive)?.contentOrNull?.let { return ToolHookResult.Blocked(it) }
            (raw["input"] as? JsonObject)?.let { return ToolHookResult.Proceed(it) }
        }
        return ToolHookResult.Proceed(input)
    }

    fun afterToolCall(tool: String, input: JsonObject, content: String, isError: Boolean): String {
        var output = content
        forHook(HOOK_AFTER, hookInput(tool, input).put2("output", content).put2("is_error", isError)) { raw ->
            (raw["output"] as? JsonPrimitive)?.contentOrNull?.let { output = it }
        }
        return output
    }

    fun permissionDecision(tool: String, rawArguments: String): Boolean? {
        var decision: Boolean? = null
        val input = runCatching { json.parseToJsonElement(rawArguments.ifBlank { "{}" }).jsonObject }.getOrNull() ?: JsonObject(emptyMap())
        forHook(HOOK_PERMISSION, hookInput(tool, input)) { raw ->
            (raw["allow"] as? JsonPrimitive)?.contentOrNull?.let { decision = it == "true" }
        }
        return decision
    }

    fun chatPromptAdditions(): List<String> {
        val additions = mutableListOf<String>()
        loaded.filter { it.hookScript != null }.forEach { plugin ->
            runCatching {
                PluginJs.call(plugin.hookScript!!, HOOK_CHAT, JsonObject(mutableMapOf("plugin" to JsonPrimitive(plugin.manifest.id))))
            }.getOrNull()?.let { raw ->
                parse(raw)?.get("system_prompt_append")?.let { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotEmpty) }
                    ?.let(additions::add)
            }
        }
        return additions
    }

    fun emit(type: String, payload: JsonObject = JsonObject(emptyMap())) {
        loaded.filter { it.hookScript != null }.forEach { plugin ->
            runCatching { PluginJs.call(plugin.hookScript!!, HOOK_EVENT, buildJsonObject(plugin, type, payload)) }
                .onFailure { Log.w(TAG, "plugin ${plugin.manifest.id} event hook failed: ${it.message}") }
        }
    }

    private inline fun forHook(hook: String, input: JsonObject, consume: (JsonObject) -> Unit): Boolean {
        var called = false
        loaded.filter { it.hookScript != null }.forEach { plugin ->
            val raw = runCatching { PluginJs.call(plugin.hookScript!!, hook, input) }.getOrElse { e ->
                Log.w(TAG, "plugin ${plugin.manifest.id} hook \"$hook\" failed: ${e.message}")
                return@forEach
            }
            parse(raw)?.let { consume(it); called = true }
        }
        return called
    }

    private fun hookInput(tool: String, input: JsonObject): JsonObject =
        JsonObject(mutableMapOf("tool" to JsonPrimitive(tool), "input" to input))

    private fun buildJsonObject(plugin: LoadedPlugin, type: String, payload: JsonObject): JsonObject {
        val map = mutableMapOf<String, kotlinx.serialization.json.JsonElement>(
            "plugin" to JsonPrimitive(plugin.manifest.id),
            "type" to JsonPrimitive(type),
            "payload" to payload,
        )
        return JsonObject(map)
    }

    private fun parse(raw: String?): JsonObject? = raw?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }

    private fun JsonObject.put2(key: String, value: String): JsonObject = JsonObject(this + (key to JsonPrimitive(value)))
    private fun JsonObject.put2(key: String, value: Boolean): JsonObject = JsonObject(this + (key to JsonPrimitive(value)))

    companion object {
        const val DIRECTORY = "plugins"
        const val MANIFEST_FILE = "plugin.json"
        const val SETTINGS_FILE = "settings.json"
        const val HOOK_BEFORE = "tool.execute.before"
        const val HOOK_AFTER = "tool.execute.after"
        const val HOOK_PERMISSION = "permission.ask"
        const val HOOK_CHAT = "chat.params"
        const val HOOK_EVENT = "event"
        private const val TAG = "PluginHost"
    }
}
