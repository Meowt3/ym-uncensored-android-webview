package com.ymuncensored.web.web

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.ymuncensored.web.YmWebApp
import com.ymuncensored.web.media.WebMediaSnapshot
import com.ymuncensored.web.media.WebPlaybackService
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Asynchronous JS <-> Kotlin bridge implementing chrome.runtime & chrome.storage
 * for the verbatim Yandex-Music-UnCensored v0.4.7 scripts, plus MediaSession & LRCLIB lyrics sync.
 */
class YmNativeBridge(
    private val webViewProvider: () -> WebView?,
    private val onOpenSettings: () -> Unit = {},
    private val onRouteChangedCallback: (String) -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lyricsCache = ConcurrentHashMap<String, String>()
    private val lyricsClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    @JavascriptInterface
    fun openSettings() {
        mainHandler.post { onOpenSettings() }
    }

    @JavascriptInterface
    fun onRouteChanged(url: String) {
        mainHandler.post { onRouteChangedCallback(url) }
    }

    @JavascriptInterface
    fun fetchLyrics(reqId: String, title: String, artist: String, durationSec: Int) {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        if (cleanTitle.isEmpty()) {
            resolveJs(reqId, JSONObject().put("ok", false).put("error", "Нет названия трека").toString())
            return
        }
        val cacheKey = "${cleanTitle.lowercase()}|${cleanArtist.lowercase()}|$durationSec"
        lyricsCache[cacheKey]?.let { cached ->
            resolveJs(reqId, cached)
            return
        }
        YmWebApp.instance.appScope.launch {
            val resultJson = try {
                queryLrclib(cleanTitle, cleanArtist, durationSec)
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.message ?: "Ошибка загрузки текста").toString()
            }
            if (JSONObject(resultJson).optBoolean("ok", false)) {
                if (lyricsCache.size > 80) lyricsCache.clear()
                lyricsCache[cacheKey] = resultJson
            }
            resolveJs(reqId, resultJson)
        }
    }

    private fun queryLrclib(title: String, artist: String, durationSec: Int): String {
        val getBuilder = "https://lrclib.net/api/get".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", title)
        if (artist.isNotEmpty()) getBuilder.addQueryParameter("artist_name", artist)
        if (durationSec > 0) getBuilder.addQueryParameter("duration", durationSec.toString())

        val getReq = Request.Builder()
            .url(getBuilder.build())
            .header("User-Agent", "YmUnCensoredWeb/0.4.7 (Android)")
            .build()

        lyricsClient.newCall(getReq).execute().use { resp ->
            if (resp.isSuccessful) {
                val body = resp.body?.string().orEmpty().trim()
                if (body.startsWith("{")) {
                    val obj = JSONObject(body)
                    val synced = obj.optString("syncedLyrics", "").trim()
                    val plain = obj.optString("plainLyrics", "").trim()
                    if (synced.isNotEmpty() || plain.isNotEmpty()) {
                        return JSONObject()
                            .put("ok", true)
                            .put("synced", synced)
                            .put("plain", plain)
                            .put("source", "LRCLIB")
                            .toString()
                    }
                }
            }
        }

        val searchQuery = if (artist.isNotEmpty()) "$title $artist" else title
        val searchUrl = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", searchQuery)
            .build()

        val searchReq = Request.Builder()
            .url(searchUrl)
            .header("User-Agent", "YmUnCensoredWeb/0.4.7 (Android)")
            .build()

        lyricsClient.newCall(searchReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                return JSONObject().put("ok", false).put("error", "Текст не найден (HTTP ${resp.code})").toString()
            }
            val body = resp.body?.string().orEmpty().trim()
            if (!body.startsWith("[")) {
                return JSONObject().put("ok", false).put("error", "Текст для этого трека не найден").toString()
            }
            val arr = JSONArray(body)
            var bestSynced = ""
            var bestPlain = ""
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val synced = item.optString("syncedLyrics", "").trim()
                val plain = item.optString("plainLyrics", "").trim()
                if (synced.isNotEmpty()) {
                    bestSynced = synced
                    bestPlain = plain
                    break
                }
                if (bestPlain.isEmpty() && plain.isNotEmpty()) {
                    bestPlain = plain
                }
            }
            return if (bestSynced.isNotEmpty() || bestPlain.isNotEmpty()) {
                JSONObject()
                    .put("ok", true)
                    .put("synced", bestSynced)
                    .put("plain", bestPlain)
                    .put("source", "LRCLIB")
                    .toString()
            } else {
                JSONObject().put("ok", false).put("error", "Текст для этого трека не найден").toString()
            }
        }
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
