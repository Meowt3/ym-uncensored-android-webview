package com.ymuncensored.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Parses legacy list.json, v2 list_v2.json (with shards _01..99),
 * custom_list.json from user's personal repo, Markdown/HTML README.md tables,
 * and merges catalogs with priority: Custom > v2 > legacy > supplemental.
 */
object CatalogParser {
    private val MD_TRACK = Regex("""\[([^\n]*?)]\(https://music\.yandex\.ru/track/(\d{1,20})\)""")
    private val MD_ARTIST = Regex("""\[([^\n]*?)]\(https://music\.yandex\.ru/artist/\d{1,20}\)""")
    private val HTML_ROW = Regex("""<tr\b[^>]*>([\s\S]*?)</tr>""", RegexOption.IGNORE_CASE)
    private val HTML_TRACK = Regex(
        """<a\s+href="https://music\.yandex\.ru/track/(\d{1,20})"[^>]*>([^<]+)</a>""",
        RegexOption.IGNORE_CASE,
    )
    private val HTML_ARTIST = Regex(
        """<a\s+href="https://music\.yandex\.ru/artist/\d{1,20}"[^>]*>([^<]+)</a>""",
        RegexOption.IGNORE_CASE,
    )
    private val MD_ESCAPE = Regex("""\\([\\\[\]()*_|`])""")
    private val HTML_ENTITY = Regex("""&(?:amp|lt|gt|quot|apos|#39);""")

    fun parseLegacyJson(jsonText: String): Map<String, TrackRecord> {
        val root = JSONObject(jsonText)
        val tracks = root.optJSONObject("tracks") ?: return emptyMap()
        val out = LinkedHashMap<String, TrackRecord>()
        val keys = tracks.keys()
        while (keys.hasNext() && out.size < CatalogAllowlist.MAX_CATALOG_ENTRIES) {
            val rawKey = keys.next()
            val key = CatalogAllowlist.normalizeId(rawKey)
            if (key.isEmpty()) continue
            val value = tracks.opt(rawKey)
            val rawUrl = when (value) {
                is String -> value
                is JSONObject -> value.optString("url", "")
                else -> ""
            }
            val validUrl = CatalogAllowlist.allowedUrl(rawUrl) ?: continue
            if (!CatalogAllowlist.isAllowedAudioUrl(validUrl)) continue
            out[key] = TrackRecord(id = key, url = validUrl)
        }
        return out
    }

    fun parseCustomJson(
        jsonText: String,
        customRepoSlug: String = CatalogAllowlist.DEFAULT_CUSTOM_REPO,
    ): Map<String, TrackRecord> {
        if (!CatalogAllowlist.isValidRepoSlug(customRepoSlug)) return emptyMap()
        val root = JSONObject(jsonText)
        val tracks = root.optJSONObject("tracks") ?: return emptyMap()
        val out = LinkedHashMap<String, TrackRecord>()
        val keys = tracks.keys()
        while (keys.hasNext() && out.size < CatalogAllowlist.MAX_CATALOG_ENTRIES) {
            val rawKey = keys.next()
            val key = CatalogAllowlist.normalizeId(rawKey)
            if (key.isEmpty()) continue
            val value = tracks.opt(rawKey)
            val defaultUrl = "https://raw.githubusercontent.com/$customRepoSlug/refs/heads/main/tracks/$key"
            val rawUrl = when (value) {
                is String -> value.ifBlank { defaultUrl }
                is JSONObject -> value.optString("url", "").ifBlank { defaultUrl }
                else -> defaultUrl
            }
            val validUrl = CatalogAllowlist.allowedUrl(rawUrl, customRepoSlug) ?: continue
            if (!CatalogAllowlist.isAllowedAudioUrl(validUrl, customRepoSlug)) continue
            val obj = value as? JSONObject
            out[key] = TrackRecord(
                id = key,
                url = validUrl,
                title = CatalogAllowlist.cleanText(obj?.optString("title", "")),
                artists = extractArtists(obj?.opt("artists")),
                durationMs = CatalogAllowlist.sanitizeDurationMs(obj?.opt("durationMs") as? Number),
            )
        }
        return out
    }

    fun parseV2Json(jsonText: String): Map<String, TrackRecord> {
        val root = JSONObject(jsonText)
        val sources = root.optJSONArray("sources") ?: return emptyMap()
        val out = LinkedHashMap<String, TrackRecord>()

        val sourceLimit = minOf(sources.length(), 200)
        for (i in 0 until sourceLimit) {
            val src = sources.optJSONObject(i) ?: continue
            val storages = src.optJSONArray("tracksStorages") ?: continue
            val meta = src.optJSONObject("tracks")

            fun add(rawId: String?, rawTarget: String?, urlTemplate: String?, durationMs: Number?) {
                val key = CatalogAllowlist.normalizeId(rawId)
                val target = CatalogAllowlist.normalizeId(rawTarget)
                if (key.isEmpty() || target.isEmpty()) return
                if (out.size >= CatalogAllowlist.MAX_CATALOG_ENTRIES && !out.containsKey(key)) return
                if (urlTemplate == null || countOccurrences(urlTemplate, "%%") != 1) return

                var url = urlTemplate.replace("%%", target)
                if (!url.startsWith("https://")) url = "https://$url"
                val allowed = CatalogAllowlist.allowedUrl(url) ?: return
                if (!CatalogAllowlist.isAllowedAudioUrl(allowed)) return

                val metaObj = meta?.optJSONObject(key)
                val ownTitle = CatalogAllowlist.cleanText(metaObj?.optString("title", ""))
                val ownArtists = extractArtists(metaObj?.opt("artists"))
                val ownDuration = CatalogAllowlist.sanitizeDurationMs(
                    durationMs ?: (metaObj?.opt("durationMs") as? Number),
                )
                val prev = out[key]
                out[key] = TrackRecord(
                    id = key,
                    url = allowed,
                    title = ownTitle.ifEmpty { prev?.title ?: "" },
                    artists = ownArtists.ifEmpty { prev?.artists ?: "" },
                    durationMs = if (ownDuration > 0L) ownDuration else prev?.durationMs ?: 0L,
                )
            }

            val storageLimit = minOf(storages.length(), 512)
            for (j in 0 until storageLimit) {
                val store = storages.optJSONObject(j) ?: continue
                val template = store.optString("urlTemplate", "").ifEmpty { null } ?: continue

                val trackIds = store.optJSONArray("trackIds")
                if (trackIds != null) {
                    for (k in 0 until trackIds.length()) {
                        val item = trackIds.opt(k)
                        if (item is JSONObject) {
                            val idStr = item.opt("id")?.toString()
                            val dur = item.opt("durationMs") as? Number
                            add(idStr, idStr, template, dur)
                        } else if (item != null) {
                            val idStr = item.toString()
                            add(idStr, idStr, template, null)
                        }
                    }
                }

                val storeTracks = store.optJSONObject("tracks")
                if (storeTracks != null) {
                    val tKeys = storeTracks.keys()
                    while (tKeys.hasNext()) {
                        val k = tKeys.next()
                        val v = storeTracks.opt(k)
                        if (v is JSONObject) {
                            val target = v.opt("id")?.toString()
                            val dur = v.opt("durationMs") as? Number
                            add(k, target, template, dur)
                        } else if (v != null) {
                            add(k, v.toString(), template, null)
                        }
                    }
                }
            }
        }
        return out
    }

    fun parseReadmeNames(markdownBody: String): Map<String, TrackNameMeta> {
        val out = LinkedHashMap<String, TrackNameMeta>()
        for (line in markdownBody.lineSequence()) {
            if (!line.startsWith("|")) continue
            val match = MD_TRACK.find(line) ?: continue
            val rawTitle = match.groupValues[1].substringAfterLast('|').trim()
            val title = decodeText(rawTitle)
            if (title.isEmpty()) continue
            val tail = line.substring(match.range.last + 1)
            val artists = MD_ARTIST.findAll(tail)
                .map { decodeText(it.groupValues[1]) }
                .filter { it.isNotEmpty() }
                .joinToString(", ")
            out[match.groupValues[2]] = TrackNameMeta(title = title, artists = CatalogAllowlist.cleanText(artists))
        }
        for (row in HTML_ROW.findAll(markdownBody)) {
            val rowHtml = row.groupValues[1]
            val trackMatch = HTML_TRACK.find(rowHtml) ?: continue
            val trackId = trackMatch.groupValues[1]
            if (out.containsKey(trackId)) continue
            val title = decodeText(trackMatch.groupValues[2])
            if (title.isEmpty()) continue
            val artists = HTML_ARTIST.findAll(rowHtml)
                .map { decodeText(it.groupValues[1]) }
                .filter { it.isNotEmpty() }
                .joinToString(", ")
            out[trackId] = TrackNameMeta(title = title, artists = CatalogAllowlist.cleanText(artists))
        }
        return out
    }

    /**
     * Merges legacy, v2, README names, supplemental, and user custom entries.
     * Priority: Custom > v2 > legacy > supplemental.
     */
    fun mergeCatalog(
        legacy: Map<String, TrackRecord>,
        v2: Map<String, TrackRecord>,
        names: Map<String, TrackNameMeta> = emptyMap(),
        extras: Map<String, TrackRecord> = emptyMap(),
        custom: Map<String, TrackRecord> = emptyMap(),
        customRepoSlug: String = CatalogAllowlist.DEFAULT_CUSTOM_REPO,
    ): Map<String, TrackRecord> {
        val out = LinkedHashMap<String, TrackRecord>()

        for ((key, value) in legacy) {
            val validUrl = CatalogAllowlist.allowedUrl(value.url, customRepoSlug) ?: continue
            if (!CatalogAllowlist.isAllowedAudioUrl(validUrl, customRepoSlug)) continue
            out[key] = value.copy(url = validUrl)
        }

        for ((key, value) in v2) {
            val validUrl = CatalogAllowlist.allowedUrl(value.url, customRepoSlug) ?: continue
            if (!CatalogAllowlist.isAllowedAudioUrl(validUrl, customRepoSlug)) continue
            val prev = out[key]
            out[key] = TrackRecord(
                id = key,
                url = validUrl,
                title = value.title.ifEmpty { prev?.title ?: "" },
                artists = value.artists.ifEmpty { prev?.artists ?: "" },
                durationMs = if (value.durationMs > 0L) value.durationMs else prev?.durationMs ?: 0L,
            )
        }

        for ((key, value) in extras) {
            if (out.containsKey(key)) continue
            val validUrl = CatalogAllowlist.allowedUrl(value.url, customRepoSlug) ?: continue
            if (!CatalogAllowlist.isAllowedAudioUrl(validUrl, customRepoSlug)) continue
            out[key] = value.copy(url = validUrl)
        }

        // Custom repo overrides everything on conflict
        for ((key, value) in custom) {
            val validUrl = CatalogAllowlist.allowedUrl(value.url, customRepoSlug) ?: continue
            if (!CatalogAllowlist.isAllowedAudioUrl(validUrl, customRepoSlug)) continue
            val prev = out[key]
            out[key] = TrackRecord(
                id = key,
                url = validUrl,
                title = value.title.ifEmpty { prev?.title ?: "" },
                artists = value.artists.ifEmpty { prev?.artists ?: "" },
                durationMs = if (value.durationMs > 0L) value.durationMs else prev?.durationMs ?: 0L,
            )
        }

        for ((key, value) in out.toList()) {
            val name = names[key]
            val extra = extras[key]
            val mergedTitle = value.title
                .ifEmpty { name?.title.orEmpty() }
                .ifEmpty { extra?.title.orEmpty() }
            val mergedArtists = value.artists
                .ifEmpty { name?.artists.orEmpty() }
                .ifEmpty { extra?.artists.orEmpty() }
            if (mergedTitle != value.title || mergedArtists != value.artists) {
                out[key] = value.copy(
                    title = CatalogAllowlist.cleanText(mergedTitle),
                    artists = CatalogAllowlist.cleanText(mergedArtists),
                )
            }
        }

        return out
    }

    private fun decodeText(raw: String): String {
        val unescaped = raw.replace(MD_ESCAPE, "$1").replace(HTML_ENTITY) { m ->
            when (m.value) {
                "&amp;" -> "&"
                "&lt;" -> "<"
                "&gt;" -> ">"
                "&quot;" -> "\""
                "&apos;", "&#39;" -> "'"
                else -> m.value
            }
        }
        return CatalogAllowlist.cleanText(unescaped)
    }

    private fun extractArtists(raw: Any?): String = when (raw) {
        is String -> CatalogAllowlist.cleanText(raw)
        is JSONArray -> {
            val list = ArrayList<String>(raw.length())
            for (i in 0 until raw.length()) {
                val item = raw.opt(i)
                val name = when (item) {
                    is String -> item
                    is JSONObject -> item.optString("name", "")
                    else -> ""
                }
                if (name.isNotBlank()) list.add(name)
            }
            CatalogAllowlist.cleanText(list.joinToString(", "))
        }
        else -> ""
    }

    private fun countOccurrences(text: String, needle: String): Int {
        var count = 0
        var idx = 0
        while (true) {
            idx = text.indexOf(needle, idx)
            if (idx == -1) return count
            count++
            idx += needle.length
        }
    }
}
