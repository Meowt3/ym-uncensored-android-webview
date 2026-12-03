package com.ymuncensored.core

import java.net.URI

/**
 * Strict URL allowlist, ID normalization, and MP3 magic-byte validation
 * ported 1:1 from Yandex-Music-UnCensored v0.4.7 + configurable custom GitHub repo.
 */
object CatalogAllowlist {
    const val DEFAULT_CUSTOM_REPO = "Meowt3/ym-uncensored-custom-db"

    private val ALLOWED_HOSTS = setOf("raw.githubusercontent.com")

    private val ROOT_PATH = Regex(
        """^/(?:Hazzz895/FckCensorData|fcensor-data/FkCensorData(?:_0[1-9]|_[1-9][0-9])?)/"""
    )

    private val AUDIO_PATH = Regex(
        """^/(?:Hazzz895/FckCensorData|fcensor-data/FkCensorData_(?:0[1-9]|[1-9][0-9]))/(?:refs/heads/)?main/tracks/\d{1,20}$"""
    )

    private val EXTRA_AUDIO_PATH = Regex(
        """^/(?:seuyh/FckCensorDataAdditional|kotzillac/FckCensorData|d1343243423234/FckCensorData|S4YN3X/FkCensorData|artikl95-source/FckCensorData)/(?:refs/heads/)?main/tracks/\d{1,20}$"""
    )

    private val SYNTHETIC_ID = Regex("""^6000000\d{8}$""")
    private val NORMALIZE_ID = Regex("""^(\d{1,20})(?::\d{1,20})?$""")
    private val REPO_SLUG = Regex("""^[-A-Za-z0-9_]+/[-A-Za-z0-9_.]+$""")
    private val CONTROL_CHARS = Regex("""[\u0000-\u001F\u007F]+""")
    private val WHITESPACE = Regex("""\s+""")

    const val MAX_CATALOG_ENTRIES = 30_000
    const val MAX_CATALOG_BYTES = 2 * 1024 * 1024L
    const val MAX_AUDIO_BYTES = 24 * 1024 * 1024L
    const val MAX_DURATION_MS = 24L * 60L * 60L * 1000L

    fun isSyntheticId(id: String?): Boolean = id != null && SYNTHETIC_ID.matches(id)

    fun normalizeId(raw: String?): String {
        if (raw == null) return ""
        return NORMALIZE_ID.matchEntire(raw.trim())?.groupValues?.get(1) ?: ""
    }

    fun isValidRepoSlug(repo: String?): Boolean =
        repo != null && REPO_SLUG.matches(repo) && !repo.contains("..")

    fun allowedUrl(raw: String?, customRepoSlug: String? = DEFAULT_CUSTOM_REPO): String? {
        if (raw.isNullOrBlank()) return null
        return try {
            val uri = URI(raw.trim())
            if (uri.scheme != "https") return null
            if (uri.host !in ALLOWED_HOSTS) return null
            if (uri.rawUserInfo != null || uri.port != -1) return null
            val path = uri.rawPath ?: return null
            val matchesCustom = !customRepoSlug.isNullOrBlank() &&
                isValidRepoSlug(customRepoSlug) &&
                path.startsWith("/$customRepoSlug/")
            if (!ROOT_PATH.containsMatchIn(path) && !EXTRA_AUDIO_PATH.matches(path) && !matchesCustom) {
                return null
            }
            uri.toASCIIString()
        } catch (_: Exception) {
            null
        }
    }

    fun isAllowedAudioUrl(raw: String?, customRepoSlug: String? = DEFAULT_CUSTOM_REPO): Boolean {
        val valid = allowedUrl(raw, customRepoSlug) ?: return false
        return try {
            val uri = URI(valid)
            val path = uri.rawPath ?: return false
            val matchesCustomAudio = !customRepoSlug.isNullOrBlank() &&
                isValidRepoSlug(customRepoSlug) &&
                Regex("""^/${Regex.escape(customRepoSlug)}/(?:refs/heads/)?main/tracks/\d{1,20}(?:\.mp3)?$""").matches(path)
            (AUDIO_PATH.matches(path) || EXTRA_AUDIO_PATH.matches(path) || matchesCustomAudio) &&
                uri.rawQuery == null &&
                uri.rawFragment == null
        } catch (_: Exception) {
            false
        }
    }

    fun cleanText(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return raw
            .replace(CONTROL_CHARS, " ")
            .replace(WHITESPACE, " ")
            .trim()
            .take(320)
    }

    fun sanitizeDurationMs(raw: Number?): Long {
        if (raw == null) return 0L
        val d = raw.toDouble()
        if (!d.isFinite() || d <= 0.0 || d > MAX_DURATION_MS) return 0L
        return kotlin.math.round(d).toLong()
    }

    fun isValidMp3Header(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size < 3) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val isId3 = (b0 == 73 && b1 == 68 && b2 == 51)
        val isMpegSync = (b0 == 255 && (b1 and 224) == 224 && (b1 and 6) != 0)
        return isId3 || isMpegSync
    }
}
