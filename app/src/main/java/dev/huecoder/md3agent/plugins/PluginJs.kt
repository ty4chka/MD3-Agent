package dev.huecoder.md3agent.plugins

import kotlinx.serialization.json.JsonObject
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable

object PluginJs {
    fun call(script: String, hook: String, input: JsonObject): String? {
        val cx = Context.enter()
        try {
            cx.optimizationLevel = -1
            cx.languageVersion = Context.VERSION_ES6
            val scope: Scriptable = cx.initStandardObjects()
            val hooks = cx.evaluateString(scope, script, "hooks.js", 1, null)
            scope.put("__hooks", scope, hooks)
            scope.put("__input", scope, input.toString())
            val body = "var fn = __hooks[\"$hook\"]; " +
                "if (typeof fn !== 'function') return null; " +
                "var out = fn(JSON.parse(__input)); " +
                "return (out === undefined || out === null) ? null : JSON.stringify(out);"
            val result = cx.evaluateString(scope, "(function(){ $body })()", "hook:$hook", 1, null)
            return (result as? CharSequence)?.toString()
        } finally {
            Context.exit()
        }
    }
}
