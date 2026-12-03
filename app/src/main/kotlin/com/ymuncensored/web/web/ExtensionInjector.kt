package com.ymuncensored.web.web

import android.content.Context
import org.json.JSONObject

/**
 * Packages the verbatim files from Iakovyt/Yandex-Music-UnCensored (v0.4.7):
 * - document_start: media-bridge.js, core.js, chrome-shim.js, player.js, bridge.js (hooks MediaSession, HTMLMediaElement & webpack before bundle init)
 * - DOMContentLoaded: CSS + settings-entry.js + search.js (with floating launcher hidden) + visual scripts
 */
object ExtensionInjector {
    private val CSS_FILES = listOf(
        "extension/theme.css",
        "extension/wave-decoration.css",
        "extension/native-visual.css",
    )

    private val EARLY_JS_FILES = listOf(
        "shim/media-bridge.js",
        "extension/core.js",
        "shim/chrome-shim.js",
        "extension/player.js",
        "extension/bridge.js",
    )

    private val DOM_JS_FILES = listOf(
        "shim/settings-entry.js",
        "extension/search.js",
        "extension/theme.js",
        "extension/wave-decoration.js",
        "extension/stage-visual.js",
        "extension/native-visual.js",
        "extension/audio-router.js",
    )

    fun buildDocumentStartScript(context: Context): String {
        val sb = StringBuilder(230_000)

        // 1. Early scripts (must run at document_start before Yandex Music webpack executes)
        for (path in EARLY_JS_FILES) {
            val code = context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
            sb.append("\n/* === EARLY ").append(path).append(" === */\n")
            sb.append("try {\n").append(code).append("\n} catch (__e) { console.error('[YM-Early]', ")
                .append(JSONObject.quote(path)).append(", __e); }\n")
        }

        // 2. DOM + visual scripts (run after DOMContentLoaded so Next.js hydration is never disrupted)
        val combinedCss = CSS_FILES.joinToString("\n\n") { path ->
            context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        val escapedCss = JSONObject.quote(combinedCss)

        sb.append("\n(function(){\n")
        sb.append("  function runDomModules(){\n")
        sb.append("    if (window.__ymDomModulesLoaded) return;\n")
        sb.append("    window.__ymDomModulesLoaded = true;\n")
        sb.append("    var cssText = ").append(escapedCss).append(";\n")
        sb.append("    if (!document.getElementById('ym-uncensored-ext-css')) {\n")
        sb.append("      var st = document.createElement('style');\n")
        sb.append("      st.id = 'ym-uncensored-ext-css';\n")
        sb.append("      st.textContent = cssText;\n")
        sb.append("      (document.head || document.documentElement).appendChild(st);\n")
        sb.append("    }\n")

        for (path in DOM_JS_FILES) {
            var code = context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
            // Keep search.js 100% intact for App Shortcut 'open-restored', only hide its floating launcher pill
            if (path == "extension/search.js") {
                code = code.replace(
                    ".launcher{",
                    ".launcher{display:none!important;",
                )
            }
            sb.append("\n    /* === DOM ").append(path).append(" === */\n")
            sb.append("    try {\n").append(code).append("\n    } catch (__e) { console.error('[YM-Dom]', ")
                .append(JSONObject.quote(path)).append(", __e); }\n")
        }

        sb.append("  }\n")
        sb.append("  if (document.readyState === 'loading') {\n")
        sb.append("    document.addEventListener('DOMContentLoaded', function(){ setTimeout(runDomModules, 250); }, { once: true });\n")
        sb.append("  } else {\n")
        sb.append("    setTimeout(runDomModules, 250);\n")
        sb.append("  }\n")
        sb.append("})();\n")

        return sb.toString()
    }
}
