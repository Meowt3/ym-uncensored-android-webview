package com.ymuncensored.web.web

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.ymuncensored.web.YmWebApp
import com.ymuncensored.web.media.WebMediaSnapshot
import com.ymuncensored.web.media.WebPlaybackService
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Asynchronous JS <-> Kotlin bridge implementing chrome.runtime & chrome.storage
 * for the verbatim Yandex-Music-UnCensored v0.4.7 scripts, plus MediaSession sync.
 */
class YmNativeBridge(
    private val webViewProvider: () -> WebView?,
    private val onOpenSettings: () -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun openSettings() {
        mainHandler.post { onOpenSettings() }
    }

    @JavascriptInterface
    fun sendMessage(reqId: String, payloadJson: String) {
        val app = YmWebApp.instance
        app.appScope.launch {
            val response = try {
                val msg = JSONObject(payloadJson)
                when (msg.optString("type")) {
                    "catalog", "status" -> buildCatalogSummary(app, force = false)
                    "refresh" -> buildCatalogSummary(app, force = true)
                    "toggle" -> {
                        val next = msg.optBoolean("enabled", false)
                        val prev = app.prefs.enabled
                        app.prefs.enabled = next
                        app.updateUiState { it.copy(enabled = next) }
                        notifyStorageChange(mapOf("enabled" to (prev to next)))
                        buildCatalogSummary(app, force = false)
                    }
                    "audio" -> {
                        val id = msg.optString("id", "")
                        val (ok, payload) = app.fetchAudioBase64(id)
                        JSONObject().apply {
                            put("ok", ok)
                            if (ok) {
                                put("base64", payload)
                                put("mime", "audio/mpeg")
                            } else {
                                put("error", payload)
                            }
                        }
                    }
                    "search" -> {
                        val query = msg.optString("query", "")
                        if (!app.prefs.enabled) {
                            JSONObject().put("ok", true).put("enabled", false).put("total", 0).put("results", JSONArray())
                        } else {
                            if (app.catalogRepository.currentSnapshot() == null) {
                                val snap = app.catalogRepository.load(false)
                                app.applySnapshot(snap)
                            }
                            buildSearchJson(app, query)
                        }
                    }
                    "stage-capture-stop" -> JSONObject().put("ok", true)
                    else -> JSONObject().put("ok", false).put("error", "Неизвестный запрос")
                }
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.message ?: "Ошибка")
            }
            resolveJs(reqId, response.toString())
        }
    }

    @JavascriptInterface
    fun storageGet(reqId: String, payloadJson: String) {
        val app = YmWebApp.instance
        val keys = ArrayList<String>()
        runCatching {
            val arr = JSONObject(payloadJson).optJSONArray("keys")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val k = arr.optString(i)
                    if (k.isNotEmpty()) keys.add(k)
                }
            }
        }
        val result = app.prefs.getExtensionStorageJson(keys)
        resolveJs(reqId, result.toString())
    }

    @JavascriptInterface
    fun storageSet(reqId: String, payloadJson: String) {
        val app = YmWebApp.instance
        val changes = LinkedHashMap<String, Pair<Any, Any>>()
        runCatching {
            val obj = JSONObject(payloadJson)
            if (obj.has("enabled")) {
                val old = app.prefs.enabled
                val next = obj.optBoolean("enabled", true)
                app.prefs.enabled = next
                app.updateUiState { it.copy(enabled = next) }
                changes["enabled"] = old to next
            }
            if (obj.has("themeEnabled")) {
                val old = app.prefs.themeEnabled
                val next = obj.optBoolean("themeEnabled", true)
                app.prefs.themeEnabled = next
                app.updateUiState { it.copy(themeEnabled = next) }
                changes["themeEnabled"] = old to next
            }
            if (obj.has("stageMode")) {
                val old = app.prefs.stageMode
                val next = obj.optString("stageMode", "cover")
                app.prefs.stageMode = next
                app.updateUiState { it.copy(stageMode = next) }
                changes["stageMode"] = old to next
            }
            if (obj.has("stageIntensity")) {
                val old = app.prefs.stageIntensity
                val next = obj.optInt("stageIntensity", 65).coerceIn(0, 100)
                app.prefs.stageIntensity = next
                app.updateUiState { it.copy(stageIntensity = next) }
                changes["stageIntensity"] = old to next
            }
            if (obj.has("stageParticles")) {
                val old = app.prefs.stageParticles
                val next = obj.optBoolean("stageParticles", false)
                app.prefs.stageParticles = next
                app.updateUiState { it.copy(stageParticles = next) }
                changes["stageParticles"] = old to next
            }
        }
        if (changes.isNotEmpty()) notifyStorageChange(changes)
        resolveJs(reqId, "{}")
    }

    @JavascriptInterface
    fun onMediaUpdate(metaJson: String) {
        runCatching {
            val o = JSONObject(metaJson)
            val snap = WebMediaSnapshot(
                title = o.optString("title", ""),
                artist = o.optString("artist", ""),
                album = o.optString("album", ""),
                artworkUrl = o.optString("artwork", ""),
                durationMs = o.optLong("durationMs", 0L),
                positionMs = o.optLong("positionMs", 0L),
                playing = o.optBoolean("playing", false),
                liked = o.optBoolean("liked", false),
            )
            WebPlaybackService.activeInstance?.updateMedia(snap)
        }
    }

    fun notifyStorageChange(changes: Map<String, Pair<Any, Any>>) {
        val root = JSONObject()
        for ((k, pair) in changes) {
            root.put(
                k,
                JSONObject().put("oldValue", pair.first).put("newValue", pair.second),
            )
        }
        val quoted = JSONObject.quote(root.toString())
        mainHandler.post {
            webViewProvider()?.evaluateJavascript("window.__ymNativeStorageChanged && window.__ymNativeStorageChanged($quoted);", null)
        }
    }

    fun dispatchExtensionMessage(msg: JSONObject) {
        val quoted = JSONObject.quote(msg.toString())
        mainHandler.post {
            webViewProvider()?.evaluateJavascript("window.__ymNativeDispatchMessage && window.__ymNativeDispatchMessage($quoted);", null)
        }
    }

    fun sendMediaCommand(cmd: String, arg: Long = 0L) {
        val quotedCmd = JSONObject.quote(cmd)
        mainHandler.post {
            webViewProvider()?.evaluateJavascript("window.__ymNativeCommand && window.__ymNativeCommand($quotedCmd, $arg);", null)
        }
    }

    private suspend fun buildCatalogSummary(app: YmWebApp, force: Boolean): JSONObject {
        val enabled = app.prefs.enabled
        val snap = if (enabled) app.catalogRepository.load(force = force) else app.catalogRepository.currentSnapshot()
        val records = snap?.entries?.values?.toList().orEmpty()
        val ids = JSONArray()
        val syntheticIds = JSONArray()
        if (enabled) {
            for (r in records) {
                ids.put(r.id)
                if (r.synthetic) syntheticIds.put(r.id)
            }
        }
        return JSONObject().apply {
            put("ok", true)
            put("enabled", enabled)
            put("count", records.size)
            put("named", records.count { it.title.isNotEmpty() })
            put("restored", records.count { it.synthetic })
            put("updated", snap?.updatedAtMs ?: 0L)
            put("error", snap?.error ?: "")
            put("ids", ids)
            put("syntheticIds", syntheticIds)
        }
    }

    private fun buildSearchJson(app: YmWebApp, query: String): JSONObject {
        val matches = app.trackMatcher.search(query, limit = 40)
        val arr = JSONArray()
        for (r in matches) {
            arr.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("title", r.title)
                    put("artists", r.artists)
                    put("synthetic", r.synthetic)
                    put("durationMs", r.durationMs)
                },
            )
        }
        return JSONObject().apply {
            put("ok", true)
            put("enabled", true)
            put("total", matches.size)
            put("results", arr)
        }
    }

    private fun resolveJs(reqId: String, jsonStr: String) {
        val qId = JSONObject.quote(reqId)
        val qJson = JSONObject.quote(jsonStr)
        mainHandler.post {
            webViewProvider()?.evaluateJavascript("window.__ymNativeResolve && window.__ymNativeResolve($qId, $qJson);", null)
        }
    }
}
