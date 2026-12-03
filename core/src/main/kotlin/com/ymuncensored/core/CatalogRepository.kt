package com.ymuncensored.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Loads, merges, and caches:
 * - Hazzz895/FckCensorData (legacy)
 * - fcensor-data/FkCensorData (v2 + shards _01..99)
 * - SupplementalCatalog (33 embedded entries)
 * - User's personal repo (default: Meowt3/ym-uncensored-custom-db/custom_list.json, highest priority)
 */
class CatalogRepository(
    private val cacheFile: File,
    private val customRepoProvider: () -> String = { CatalogAllowlist.DEFAULT_CUSTOM_REPO },
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()
    private val extras: Map<String, TrackRecord> = SupplementalCatalog.toMap()

    @Volatile
    private var snapshot: CatalogSnapshot? = null
    private var lastAttemptMs: Long = 0L

    fun currentSnapshot(): CatalogSnapshot? = snapshot

    suspend fun load(force: Boolean = false): CatalogSnapshot = mutex.withLock {
        val customSlug = customRepoProvider().trim().ifEmpty { CatalogAllowlist.DEFAULT_CUSTOM_REPO }
        if (snapshot == null) {
            snapshot = readCacheFromDisk(customSlug)
        }
        val now = clockMs()
        val current = snapshot
        if (!force && current != null) {
            val ttl = if (current.partial) PARTIAL_TTL_MS else FULL_TTL_MS
            if (now - current.updatedAtMs < ttl) return current
        }
        if (!force && now - lastAttemptMs < RETRY_COOLDOWN_MS) {
            return current ?: CatalogSnapshot(
                entries = extras,
                updatedAtMs = 0L,
                error = "Повторная попытка через минуту",
                partial = true,
            )
        }
        lastAttemptMs = now

        val fetched = fetchAllSources(customSlug)
        val legacyResult = fetched.legacy
        val v2Result = fetched.v2
        val legacyNamesResult = fetched.legacyNames
        val v2NamesResult = fetched.v2Names
        val customResult = fetched.custom

        if (legacyResult == null && v2Result == null && customResult == null) {
            val fallback = CatalogSnapshot(
                entries = current?.entries ?: extras,
                updatedAtMs = current?.updatedAtMs ?: 0L,
                error = "Не удалось загрузить каталоги; используется сохранённая база",
                partial = true,
            )
            snapshot = fallback
            return fallback
        }

        val legacy = legacyResult ?: previousSource(current, "https://raw.githubusercontent.com/Hazzz895/")
        val v2 = v2Result ?: previousSource(current, "https://raw.githubusercontent.com/fcensor-data/")
        val custom = customResult ?: previousSource(current, "https://raw.githubusercontent.com/$customSlug/")

        val allNames = LinkedHashMap<String, TrackNameMeta>()
        current?.entries?.forEach { (id, rec) ->
            if (rec.title.isNotEmpty()) allNames[id] = TrackNameMeta(rec.title, rec.artists)
        }
        legacyNamesResult?.let { allNames.putAll(it) }
        v2NamesResult?.let { allNames.putAll(it) }

        val merged = CatalogParser.mergeCatalog(
            legacy = legacy,
            v2 = v2,
            names = allNames,
            extras = extras,
            custom = custom,
            customRepoSlug = customSlug,
        )
        val partial = legacyResult == null || v2Result == null || legacyNamesResult == null || v2NamesResult == null
        val updated = CatalogSnapshot(
            entries = merged,
            updatedAtMs = clockMs(),
            error = if (partial) "Некоторые источники недоступны; база загружена частично" else "",
            partial = partial,
        )
        snapshot = updated
        writeCacheToDisk(updated)
        return updated
    }

    private data class FetchedSources(
        val legacy: Map<String, TrackRecord>?,
        val v2: Map<String, TrackRecord>?,
        val legacyNames: Map<String, TrackNameMeta>?,
        val v2Names: Map<String, TrackNameMeta>?,
        val custom: Map<String, TrackRecord>?,
    )

    private suspend fun fetchAllSources(customSlug: String): FetchedSources = coroutineScope {
        val dLegacy = async(Dispatchers.IO) {
            runCatching {
                val body = fetchBoundedText(LEGACY_BASE + "list.json", customSlug)
                CatalogParser.parseLegacyJson(body).takeIf { it.isNotEmpty() }
            }.getOrNull()
        }
        val dV2 = async(Dispatchers.IO) {
            runCatching {
                val body = fetchBoundedText(V2_BASE + "list_v2.json", customSlug)
                CatalogParser.parseV2Json(body).takeIf { it.isNotEmpty() }
            }.getOrNull()
        }
        val dLegacyNames = async(Dispatchers.IO) {
            runCatching {
                val body = fetchBoundedText(LEGACY_BASE + "README.md", customSlug)
                CatalogParser.parseReadmeNames(body).takeIf { it.isNotEmpty() }
            }.getOrNull()
        }
        val dV2Names = async(Dispatchers.IO) {
            runCatching {
                val body = fetchBoundedText(V2_BASE + "README.md", customSlug)
                CatalogParser.parseReadmeNames(body).takeIf { it.isNotEmpty() }
            }.getOrNull()
        }
        val dCustom = async(Dispatchers.IO) {
            if (!CatalogAllowlist.isValidRepoSlug(customSlug)) return@async null
            runCatching {
                val url = "https://raw.githubusercontent.com/$customSlug/refs/heads/main/custom_list.json"
                val body = fetchBoundedText(url, customSlug)
                CatalogParser.parseCustomJson(body, customSlug)
            }.getOrNull()
        }
        FetchedSources(
            legacy = dLegacy.await(),
            v2 = dV2.await(),
            legacyNames = dLegacyNames.await(),
            v2Names = dV2Names.await(),
            custom = dCustom.await(),
        )
    }

    private fun fetchBoundedText(rawUrl: String, customSlug: String): String {
        val valid = CatalogAllowlist.allowedUrl(rawUrl, customSlug) ?: throw IOException("Источник не разрешён")
        val request = Request.Builder()
            .url(valid)
            .header("Cache-Control", "no-cache")
            .get()
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            if (CatalogAllowlist.allowedUrl(response.request.url.toString(), customSlug) != valid) {
                throw IOException("Недопустимый редирект")
            }
            val body = response.body ?: throw IOException("Пустой ответ")
            val contentLength = body.contentLength()
            if (contentLength > CatalogAllowlist.MAX_CATALOG_BYTES) {
                throw IOException("Каталог слишком большой")
            }
            val stream = body.byteStream()
            val buf = ByteArray(16 * 1024)
            val out = java.io.ByteArrayOutputStream()
            var total = 0L
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
                if (total > CatalogAllowlist.MAX_CATALOG_BYTES) {
                    throw IOException("Каталог превысил лимит 2 МБ")
                }
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    private fun previousSource(current: CatalogSnapshot?, prefix: String): Map<String, TrackRecord> =
        current?.entries?.filterValues { it.url.startsWith(prefix) } ?: emptyMap()

    private suspend fun readCacheFromDisk(customSlug: String): CatalogSnapshot? = withContext(Dispatchers.IO) {
        if (!cacheFile.exists()) return@withContext null
        runCatching {
            val root = JSONObject(cacheFile.readText(Charsets.UTF_8))
            val version = root.optInt("version", 0)
            val updatedAt = root.optLong("updated", 0L)
            val error = root.optString("error", "")
            val partial = root.optBoolean("partial", false)
            val entriesObj = root.optJSONObject("entries") ?: return@runCatching null

            val saved = LinkedHashMap<String, TrackRecord>()
            val keys = entriesObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val o = entriesObj.optJSONObject(k) ?: continue
                val url = o.optString("url", "")
                if (!CatalogAllowlist.isAllowedAudioUrl(url, customSlug)) continue
                saved[k] = TrackRecord(
                    id = k,
                    url = url,
                    title = o.optString("title", ""),
                    artists = o.optString("artists", ""),
                    durationMs = o.optLong("durationMs", 0L),
                )
            }
            val merged = CatalogParser.mergeCatalog(saved, emptyMap(), emptyMap(), extras, emptyMap(), customSlug)
            CatalogSnapshot(
                entries = merged,
                updatedAtMs = if (version == CACHE_SCHEMA_VERSION) updatedAt else 0L,
                error = error,
                partial = partial,
            )
        }.getOrNull()
    }

    private suspend fun writeCacheToDisk(data: CatalogSnapshot) = withContext(Dispatchers.IO) {
        runCatching {
            cacheFile.parentFile?.mkdirs()
            val entriesObj = JSONObject()
            for ((k, v) in data.entries) {
                entriesObj.put(
                    k,
                    JSONObject().apply {
                        put("url", v.url)
                        put("title", v.title)
                        put("artists", v.artists)
                        put("durationMs", v.durationMs)
                    },
                )
            }
            val root = JSONObject().apply {
                put("version", CACHE_SCHEMA_VERSION)
                put("updated", data.updatedAtMs)
                put("error", data.error)
                put("partial", data.partial)
                put("entries", entriesObj)
            }
            val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(cacheFile)) {
                tmp.copyTo(cacheFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        const val LEGACY_BASE = "https://raw.githubusercontent.com/Hazzz895/FckCensorData/refs/heads/main/"
        const val V2_BASE = "https://raw.githubusercontent.com/fcensor-data/FkCensorData/refs/heads/main/"
        const val FULL_TTL_MS = 6L * 60L * 60L * 1000L
        const val PARTIAL_TTL_MS = 5L * 60L * 1000L
        const val RETRY_COOLDOWN_MS = 60_000L
        const val CACHE_SCHEMA_VERSION = 5

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
