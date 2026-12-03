package com.ymuncensored.web

import android.app.Application
import android.content.Context
import android.util.Base64
import com.ymuncensored.core.CatalogAllowlist
import com.ymuncensored.core.CatalogRepository
import com.ymuncensored.core.CatalogSnapshot
import com.ymuncensored.core.TrackMatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class WebUiState(
    val enabled: Boolean = true,
    val themeEnabled: Boolean = false,
    val desktopMode: Boolean = false,
    val stageMode: String = "cover",
    val stageIntensity: Int = 65,
    val stageParticles: Boolean = false,
    val customRepo: String = CatalogAllowlist.DEFAULT_CUSTOM_REPO,
    val refreshing: Boolean = false,
    val totalCount: Int = 0,
    val restoredCount: Int = 0,
    val catalogError: String = "",
    val currentUrl: String = "",
)

class WebPrefs(context: Context) {
    private val sp = context.getSharedPreferences("ym_web_prefs", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = sp.getBoolean("enabled", true)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    var themeEnabled: Boolean
        get() = sp.getBoolean("themeEnabled", false)
        set(v) = sp.edit().putBoolean("themeEnabled", v).apply()

    var desktopMode: Boolean
        get() = sp.getBoolean("desktopMode", false)
        set(v) = sp.edit().putBoolean("desktopMode", v).apply()

    var stageMode: String
        get() = sp.getString("stageMode", "cover") ?: "cover"
        set(v) = sp.edit().putString("stageMode", v).apply()

    var stageIntensity: Int
        get() = sp.getInt("stageIntensity", 65).coerceIn(0, 100)
        set(v) = sp.edit().putInt("stageIntensity", v.coerceIn(0, 100)).apply()

    var stageParticles: Boolean
        get() = sp.getBoolean("stageParticles", false)
        set(v) = sp.edit().putBoolean("stageParticles", v).apply()

    var customRepo: String
        get() = sp.getString("customRepo", CatalogAllowlist.DEFAULT_CUSTOM_REPO)
            ?: CatalogAllowlist.DEFAULT_CUSTOM_REPO
        set(v) = sp.edit().putString("customRepo", v.trim()).apply()

    fun getExtensionStorageJson(keys: List<String>): JSONObject {
        val out = JSONObject()
        val all = mapOf<String, Any>(
            "enabled" to enabled,
            "themeEnabled" to themeEnabled,
            "stageMode" to stageMode,
            "stageIntensity" to stageIntensity,
            "stageParticles" to stageParticles,
        )
        val targets = if (keys.isEmpty()) all.keys else keys
        for (k in targets) {
            all[k]?.let { out.put(k, it) }
        }
        return out
    }
}

class YmWebApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var prefs: WebPrefs
        private set

    lateinit var catalogRepository: CatalogRepository
        private set

    @Volatile
    var trackMatcher: TrackMatcher = TrackMatcher(emptyList())
        private set

    private val _uiState = MutableStateFlow(WebUiState())
    val uiState: StateFlow<WebUiState> = _uiState.asStateFlow()

    private val audioClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val audioCacheDir: File by lazy { File(cacheDir, "mp3_cache").apply { mkdirs() } }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = WebPrefs(this)
        _uiState.value = WebUiState(
            enabled = prefs.enabled,
            themeEnabled = prefs.themeEnabled,
            desktopMode = prefs.desktopMode,
            stageMode = prefs.stageMode,
            stageIntensity = prefs.stageIntensity,
            stageParticles = prefs.stageParticles,
            customRepo = prefs.customRepo,
        )

        catalogRepository = CatalogRepository(
            cacheFile = File(filesDir, "catalog_web_v5.json"),
            customRepoProvider = { prefs.customRepo },
        )
        refreshCatalog(force = false)
    }

    fun refreshCatalog(force: Boolean = false, onDone: ((CatalogSnapshot) -> Unit)? = null) {
        appScope.launch {
            _uiState.update { it.copy(refreshing = true) }
            val snap = catalogRepository.load(force = force)
            trackMatcher = TrackMatcher(snap.entries.values)
            _uiState.update {
                it.copy(
                    refreshing = false,
                    totalCount = snap.totalCount,
                    restoredCount = snap.restoredCount,
                    catalogError = snap.error,
                )
            }
            onDone?.invoke(snap)
        }
    }

    fun updateUiState(block: (WebUiState) -> WebUiState) {
        _uiState.update(block)
    }

    suspend fun fetchAudioBase64(rawTrackId: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!prefs.enabled) return@withContext false to "Выключено"
        val id = CatalogAllowlist.normalizeId(rawTrackId)
        if (id.isEmpty()) return@withContext false to "Некорректный ID"

        val cached = File(audioCacheDir, "$id.mp3")
        if (cached.exists() && cached.length() >= 128L) {
            cached.setLastModified(System.currentTimeMillis())
            val bytes = runCatching { cached.readBytes() }.getOrNull()
            if (bytes != null && CatalogAllowlist.isValidMp3Header(bytes)) {
                return@withContext true to Base64.encodeToString(bytes, Base64.NO_WRAP)
            }
        }

        val snap = catalogRepository.currentSnapshot() ?: catalogRepository.load(false)
        val url = snap.anyTrackUrl(id)
        val customSlug = prefs.customRepo
        if (url == null || !CatalogAllowlist.isAllowedAudioUrl(url, customSlug)) {
            return@withContext false to "Нет в базе"
        }

        try {
            val req = Request.Builder().url(url).get().build()
            audioClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext false to "HTTP ${resp.code}"
                if (CatalogAllowlist.allowedUrl(resp.request.url.toString(), customSlug) != url) {
                    return@withContext false to "Недопустимый редирект"
                }
                val body = resp.body ?: return@withContext false to "Пустой ответ"
                if (body.contentLength() > CatalogAllowlist.MAX_AUDIO_BYTES) {
                    return@withContext false to "Файл слишком большой"
                }
                val stream = body.byteStream()
                val buf = ByteArray(16 * 1024)
                val out = java.io.ByteArrayOutputStream()
                var total = 0L
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > CatalogAllowlist.MAX_AUDIO_BYTES) throw IOException("Файл > 24 МБ")
                    out.write(buf, 0, n)
                }
                val bytes = out.toByteArray()
                if (bytes.size < 128 || !CatalogAllowlist.isValidMp3Header(bytes)) {
                    return@withContext false to "Не MP3"
                }
                runCatching {
                    val tmp = File(audioCacheDir, "$id.${System.nanoTime()}.tmp")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(cached)) {
                        tmp.copyTo(cached, overwrite = true)
                        tmp.delete()
                    }
                    pruneCache()
                }
                true to Base64.encodeToString(bytes, Base64.NO_WRAP)
            }
        } catch (e: Exception) {
            false to (e.message ?: "Ошибка сети")
        }
    }

    fun cacheSizeBytes(): Long = audioCacheDir.listFiles()?.sumOf { it.length() } ?: 0L

    fun clearCache() {
        audioCacheDir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    private fun pruneCache(maxBytes: Long = 180L * 1024L * 1024L) {
        val files = audioCacheDir.listFiles { f -> f.isFile && f.name.endsWith(".mp3") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    companion object {
        @Volatile
        lateinit var instance: YmWebApp
            private set
    }
}
