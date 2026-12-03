package com.ymuncensored.core

import java.text.Normalizer
import kotlin.math.abs

/**
 * Fast, normalized track matcher supporting:
 * 1. Exact trackId lookup (if Yandex Music exposes MEDIA_ID or in future LSPatch mode)
 * 2. Normalized Title + Artist lookup (NFKC, lowercase, ё->е, feat./(Explicit) stripping)
 *    with optional duration sanity check (+/- 6s) to avoid false matches on remixes.
 * 3. Free-text search scoring ported 1:1 from extension/core.js.
 */
class TrackMatcher(records: Collection<TrackRecord>) {
    private val byId: Map<String, TrackRecord>
    private val byExactTitleArtist: Map<String, List<TrackRecord>>
    private val byCleanTitle: Map<String, List<TrackRecord>>
    private val allRecords: List<TrackRecord>

    init {
        val idMap = HashMap<String, TrackRecord>(records.size)
        val exactMap = HashMap<String, MutableList<TrackRecord>>(records.size)
        val titleMap = HashMap<String, MutableList<TrackRecord>>(records.size)

        for (r in records) {
            idMap[r.id] = r
            if (r.synthetic || r.title.isEmpty()) continue
            val cleanT = normalizeForMatch(stripNoiseTags(r.title))
            if (cleanT.isEmpty()) continue
            titleMap.getOrPut(cleanT) { ArrayList(2) }.add(r)

            val cleanA = normalizeForMatch(stripFeat(r.artists))
            if (cleanA.isNotEmpty()) {
                val key = "$cleanT|$cleanA"
                exactMap.getOrPut(key) { ArrayList(1) }.add(r)
            }
        }

        byId = idMap
        byExactTitleArtist = exactMap
        byCleanTitle = titleMap
        allRecords = records.toList()
    }

    /**
     * Attempts to match an active Yandex Music MediaMetadata to a native uncensored TrackRecord.
     * Never returns synthetic (6000000xxxxxxxx) records because those are not in Yandex Music's catalog.
     */
    fun matchActiveTrack(
        mediaId: String?,
        title: String?,
        artist: String?,
        durationMs: Long = 0L,
    ): TrackRecord? {
        // 1. Exact ID match if MEDIA_ID contains a numeric Yandex trackId
        val extractedId = extractTrackId(mediaId)
        if (extractedId.isNotEmpty()) {
            val direct = byId[extractedId]
            if (direct != null && !direct.synthetic) return direct
        }

        // 2. Normalized Title + Artist match
        val normTitle = normalizeForMatch(stripNoiseTags(title.orEmpty()))
        if (normTitle.isEmpty()) return null
        val normArtist = normalizeForMatch(stripFeat(artist.orEmpty()))

        if (normArtist.isNotEmpty()) {
            val exact = byExactTitleArtist["$normTitle|$normArtist"]
            if (!exact.isNullOrEmpty()) {
                return pickBestByDuration(exact, durationMs)
            }
        }

        // 3. Relaxed artist token overlap on exact cleaned title
        val candidates = byCleanTitle[normTitle] ?: return null
        if (normArtist.isEmpty()) {
            return if (candidates.size == 1) pickBestByDuration(candidates, durationMs) else null
        }

        val inputArtistTokens = normArtist.split(' ').filter { it.length >= 2 }.toSet()
        if (inputArtistTokens.isEmpty()) return null

        val matched = candidates.filter { rec ->
            val recArtist = normalizeForMatch(stripFeat(rec.artists))
            if (recArtist.isEmpty()) return@filter false
            if (recArtist == normArtist || recArtist.contains(normArtist) || normArtist.contains(recArtist)) {
                return@filter true
            }
            val recTokens = recArtist.split(' ').filter { it.length >= 2 }.toSet()
            if (recTokens.isEmpty()) return@filter false
            val overlap = inputArtistTokens.intersect(recTokens).size
            overlap >= 1 && (overlap.toDouble() / minOf(inputArtistTokens.size, recTokens.size)) >= 0.5
        }

        return if (matched.isNotEmpty()) pickBestByDuration(matched, durationMs) else null
    }

    fun getById(rawId: String?): TrackRecord? {
        val id = CatalogAllowlist.normalizeId(rawId)
        return if (id.isEmpty()) null else byId[id]
    }

    /**
     * Ported 1:1 from searchIndex() in extension/core.js.
     */
    fun search(query: String, limit: Int = 40): List<TrackRecord> {
        val q = searchNorm(query)
        val terms = q.split(' ').filter { it.isNotEmpty() }

        val scored = ArrayList<Pair<TrackRecord, Int>>()
        for (r in allRecords) {
            if (q.isEmpty()) {
                if (r.synthetic && r.title.isNotEmpty()) scored.add(r to 1)
                continue
            }
            if (r.id == q) {
                scored.add(r to 10_000)
                continue
            }
            if (r.title.isEmpty()) continue
            val title = searchNorm(r.title)
            val artist = searchNorm(r.artists)
            val full = "$title $artist"
            if (!terms.all { full.contains(it) }) continue

            var score = when {
                title == q -> 1000
                title.startsWith(q) -> 300
                title.contains(q) -> 100
                else -> 0
            }
            score += when {
                artist == q -> 180
                artist.contains(q) -> 70
                else -> 0
            }
            for (t in terms) {
                if (title.contains(t)) score += 10
            }
            if (r.synthetic) score += 4
            scored.add(r to score)
        }

        scored.sortWith(
            compareByDescending<Pair<TrackRecord, Int>> { it.second }
                .thenBy { it.first.title.lowercase() }
                .thenBy { it.first.id },
        )
        return scored.take(limit).map { it.first }
    }

    private fun pickBestByDuration(candidates: List<TrackRecord>, durationMs: Long): TrackRecord? {
        if (durationMs <= 0L) return candidates.firstOrNull()
        val withDuration = candidates.filter { it.durationMs > 0L }
        if (withDuration.isEmpty()) return candidates.firstOrNull()
        val closest = withDuration.minByOrNull { abs(it.durationMs - durationMs) }
        return if (closest != null && abs(closest.durationMs - durationMs) <= DURATION_TOLERANCE_MS) {
            closest
        } else {
            // If catalog record has no duration, prefer it over a mismatched-duration record
            candidates.firstOrNull { it.durationMs == 0L }
        }
    }

    companion object {
        private const val DURATION_TOLERANCE_MS = 6_000L
        private val NON_ALNUM = Regex("""[^\p{L}\p{N}]+""")
        private val FEAT_PATTERN = Regex("""\b(?:feat\.?|ft\.?|featuring|при уч\.?)\b.*$""", RegexOption.IGNORE_CASE)
        private val NOISE_PARENS = Regex(
            """[\(\[](?:explicit|clean|censored|uncensored|feat\.?[^\)\]]*|ft\.?[^\)\]]*|prod\.?[^\)\]]*)[\)\]]""",
            RegexOption.IGNORE_CASE,
        )
        private val TRACK_ID_IN_TEXT = Regex("""(?:^|[:/])(\d{5,20})(?:$|[:/])""")

        fun extractTrackId(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val direct = CatalogAllowlist.normalizeId(raw)
            if (direct.isNotEmpty()) return direct
            return TRACK_ID_IN_TEXT.find(raw.trim())?.groupValues?.get(1) ?: ""
        }

        fun searchNorm(raw: String): String {
            return Normalizer.normalize(raw, Normalizer.Form.NFKC)
                .lowercase()
                .replace('ё', 'е')
                .replace(NON_ALNUM, " ")
                .trim()
                .take(320)
        }

        private fun stripNoiseTags(title: String): String =
            title.replace(NOISE_PARENS, " ").replace(FEAT_PATTERN, " ")

        private fun stripFeat(artists: String): String =
            artists.replace(FEAT_PATTERN, " ")

        private fun normalizeForMatch(raw: String): String = searchNorm(raw)
    }
}
